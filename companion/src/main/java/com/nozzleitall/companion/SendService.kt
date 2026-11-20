package com.nozzleitall.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.nozzleitall.companion.jobs.Job
import com.nozzleitall.companion.jobs.SendOwner
import com.nozzleitall.companion.jobs.SendRequest
import com.nozzleitall.companion.jobs.StartOptions
import com.nozzleitall.companion.jobs.U1HttpLink
import com.nozzleitall.companion.jobs.androidDirectorySync
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What one piece of work for [SendService] came to. [id] is the number its asker was given. */
class SendReport(val id: Long, val ok: Boolean, val sentence: String, val job: Job? = null, val settled: List<Job> = emptyList())

/** One piece of work, read out of the intent that asked for it. Null fields are not possible: a bad intent is no work. */
internal sealed interface SendWork {
    val id: Long
    val address: String
    class Settle(override val id: Long, override val address: String) : SendWork
    class Send(override val id: Long, override val address: String, val label: String, val fileName: String, val path: String,
        val start: Boolean, val options: StartOptions) : SendWork
}

/** Why a file may not be sent, or null. Only a file inside this app's own storage is sent: nothing else is this app's to read. */
internal fun fileRefusal(path: String, ownFolders: List<File>): String? {
    val file = try { File(path).canonicalFile } catch (e: Exception) { return "The file's place on this phone could not be read." }
    val inside = ownFolders.any { root -> val r = try { root.canonicalPath } catch (e: Exception) { return@any false }; file.path.startsWith(r + File.separator) }
    if (!inside) return "The file is not in this app's own storage."
    if (!file.isFile) return "The file is no longer on this phone."
    return null
}

/**
 * The one place in the app where a file is sent to a printer and a print is started. Everything else asks here.
 *
 * It runs in the foreground, with a notice the person can see, so the system does not stop the app part-way through a
 * send. The work runs on one thread of its own, one piece after another, never on the thread that draws the screen.
 *
 * If the app is stopped while a send is under way, the send is NOT taken up again: the system is told not to hand the
 * request back (START_NOT_STICKY). A start may have reached the printer, and sending it a second time could start a
 * second print. What happened is settled from the printer's own state the next time, and nothing is sent to do that.
 *
 * Only the Snapmaker U1 for now: it is the only printer whose start from the phone has been built and checked.
 */
class SendService : Service() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val work = intent?.let { read(it) }
        try {
            val notice = status(if (work is SendWork.Send) "Sending ${work.fileName} to ${work.label}." else "Checking what the printer is doing.")
            if (Build.VERSION.SDK_INT >= 34) startForeground(STATUS_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(STATUS_ID, notice)
        } catch (e: Exception) {
            // The system will not let this run in the foreground now. A send is never made from a hidden background
            // service that the system may stop at any moment, so nothing is sent.
            if (work != null) publish(SendReport(work.id, false, "The phone did not let the app work in the background just now. Nothing was sent to the printer."))
            stopSelf(startId); return START_NOT_STICKY
        }
        if (work == null) { stopSelf(startId); return START_NOT_STICKY }
        worker.execute {
            val report = try { run(work) } catch (e: Throwable) {
                SendReport(work.id, false, "The app stopped on a fault of its own part-way through. The job list shows what is known; nothing is sent again by itself.")
            }
            publish(report)
            if (work is SendWork.Send) getSystemService(NotificationManager::class.java).notify(RESULT_BASE + (work.id % 1000).toInt(), result(work, report))
            // Stops only if no later request has arrived; the work runs in the order it was asked for.
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    /** The system's limit on this kind of foreground work was reached. Nothing is sent again; the next launch settles it. */
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() { worker.shutdown(); super.onDestroy() }

    private fun run(work: SendWork): SendReport {
        val owner = SendOwner.get(File(filesDir, JOBS), androidDirectorySync)
        val link = U1HttpLink(work.address)
        return when (work) {
            is SendWork.Settle -> {
                val changed = owner.settle(link) ?: return SendReport(work.id, false, "A job is being sent to this printer just now.")
                SendReport(work.id, true, if (changed.isEmpty()) "Nothing was waiting to be settled." else "Settled from what the printer shows.", settled = changed)
            }
            is SendWork.Send -> {
                fileRefusal(work.path, listOf(filesDir, cacheDir))?.let { return SendReport(work.id, false, "$it Nothing was sent to the printer.") }
                // Before anything is sent to this printer: whatever an interrupted send left behind is settled first.
                owner.settle(link)
                val result = owner.send(link, SendRequest(work.fileName, File(work.path), work.start, work.options))
                SendReport(work.id, result.ok, result.sentence, result.job)
            }
        }
    }

    private fun read(intent: Intent): SendWork? {
        val id = intent.getLongExtra(X_ID, 0L); val address = intent.getStringExtra(X_ADDRESS) ?: return null
        if (id == 0L || intent.getStringExtra(X_KIND) != KIND_U1) return null
        return when (intent.action) {
            ACTION_SETTLE -> SendWork.Settle(id, address)
            ACTION_SEND -> {
                val fileName = intent.getStringExtra(X_FILE_NAME) ?: return null; val path = intent.getStringExtra(X_PATH) ?: return null
                fun flag(key: String): Boolean? = if (intent.hasExtra(key)) intent.getBooleanExtra(key, false) else null
                val options = StartOptions(intent.getIntArrayExtra(X_TOOLHEADS)?.toList() ?: emptyList(), flag(X_BED_LEVEL), flag(X_FLOW), flag(X_SHAPER), flag(X_TIME_LAPSE))
                SendWork.Send(id, address, intent.getStringExtra(X_LABEL) ?: "the printer", fileName, path, intent.getBooleanExtra(X_START, false), options)
            }
            else -> null
        }
    }

    private fun open(): PendingIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun status(text: String): Notification = Notification.Builder(this, CHANNEL_SENDING).setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setContentTitle("Nozzle It All").setContentText(text).setOngoing(true).setContentIntent(open()).build()

    private fun result(work: SendWork.Send, report: SendReport): Notification {
        val title = if (!report.ok) "${work.fileName} was not started" else if (work.start) "${work.fileName} is printing" else "${work.fileName} is on the printer"
        return Notification.Builder(this, MonitorService.CHANNEL_ALERTS).setSmallIcon(R.drawable.ic_launcher_monochrome).setContentTitle(title)
            .setContentText(report.sentence).setStyle(Notification.BigTextStyle().bigText(report.sentence)).setAutoCancel(true).setContentIntent(open()).build()
    }

    companion object {
        /** The folder, in the app's own storage, that holds the job records. There is one, and [SendOwner] owns it. */
        const val JOBS = "jobs"
        const val KIND_U1 = "snapmaker-u1"
        private const val CHANNEL_SENDING = "sending"
        private const val STATUS_ID = 2
        private const val RESULT_BASE = 10_000
        private const val ACTION_SEND = "com.nozzleitall.companion.SEND"
        private const val ACTION_SETTLE = "com.nozzleitall.companion.SETTLE"
        private const val X_ID = "id"; private const val X_ADDRESS = "address"; private const val X_KIND = "kind"; private const val X_LABEL = "label"
        private const val X_FILE_NAME = "fileName"; private const val X_PATH = "path"; private const val X_START = "start"; private const val X_TOOLHEADS = "toolheads"
        private const val X_BED_LEVEL = "bedLevel"; private const val X_FLOW = "flowCalibrate"; private const val X_SHAPER = "shaperCalibrate"; private const val X_TIME_LAPSE = "timeLapse"

        private val newest = MutableStateFlow<SendReport?>(null)
        /** The report of the piece of work that ended last. The job records, not this, are what is true after a relaunch. */
        val latest: StateFlow<SendReport?> get() = newest
        private fun publish(report: SendReport) { newest.value = report }
        private val ids = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

        fun channels(context: Context) {
            MonitorService.channels(context)
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL_SENDING, "Sending to a printer", NotificationManager.IMPORTANCE_LOW))
        }

        /**
         * Asks for [file] to be sent to the U1 at [address] and, with [start], started. Returns the number its report
         * will carry. Call it only while the app is on screen: the system refuses foreground work asked for from behind.
         */
        fun send(context: Context, address: String, label: String, fileName: String, file: File, start: Boolean, options: StartOptions): Long {
            val id = ids.incrementAndGet()
            val intent = base(context, ACTION_SEND, id, address).putExtra(X_LABEL, label).putExtra(X_FILE_NAME, fileName).putExtra(X_PATH, file.path).putExtra(X_START, start)
                .putExtra(X_TOOLHEADS, options.toolheadMap.toIntArray())
            options.bedLevel?.let { intent.putExtra(X_BED_LEVEL, it) }; options.flowCalibrate?.let { intent.putExtra(X_FLOW, it) }
            options.shaperCalibrate?.let { intent.putExtra(X_SHAPER, it) }; options.timeLapse?.let { intent.putExtra(X_TIME_LAPSE, it) }
            context.startForegroundService(intent); return id
        }

        /** Asks for what an interrupted send left behind for the U1 at [address] to be settled from the printer. Nothing is sent. */
        fun settle(context: Context, address: String): Long {
            val id = ids.incrementAndGet(); context.startForegroundService(base(context, ACTION_SETTLE, id, address)); return id
        }

        private fun base(context: Context, action: String, id: Long, address: String): Intent =
            Intent(context, SendService::class.java).setAction(action).putExtra(X_ID, id).putExtra(X_ADDRESS, address).putExtra(X_KIND, KIND_U1)
    }
}
