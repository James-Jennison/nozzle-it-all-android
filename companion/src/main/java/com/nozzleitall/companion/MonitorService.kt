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
import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.jamesjennison.klippercompanion.PrinterService

/**
 * Watches the saved printers while the app is not on screen and tells the person when a print starts, pauses, finishes,
 * is cancelled or fails, or when a printer that was printing stops answering. Off until the person turns it on. It only
 * reads printers: it never sends one a command.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val status = status("Watching your printers.")
        // The intent is not used, so a restart by the system with none is the same as a start. If the system will not let
        // the service come to the foreground now (it was restarted with the app out of sight), it stops and runs again the
        // next time the app is opened; it never runs as a hidden background service.
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(STATUS_ID, status, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(STATUS_ID, status)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!started) { started = true; scope.launch { watch() } }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        PrintersWidget.refresh(applicationContext)
        // At once, not when the loop gets round to it: the progress this service kept up is no longer kept up.
        try { val manager = getSystemService(NotificationManager::class.java); for (n in manager.activeNotifications) if (n.id == PROGRESS_ID && n.tag != null) manager.cancel(n.tag, n.id) } catch (_: Exception) { }
        super.onDestroy()
    }

    private suspend fun watch() {
        val store = PrinterStore(File(filesDir, "printers.json"), KeystoreSealer())
        val known = HashMap<String, Watched?>()
        val services = HashMap<String, Pair<SavedPrinter, PrinterService>>()
        val readings = HashMap<String, Reading>()
        val manager = getSystemService(NotificationManager::class.java)
        try {
            while (scope.isActive) {
                // Notifications were turned off for the app after watching was turned on: there is nothing this can tell
                // anyone, so it stops and the switch in the app shows off.
                if (!canNotify(this)) { getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", false).apply(); stopSelf(); return }
                val mark = PrintersWidget.mark()
                val printers = (store.load() as? StoreRead.Loaded)?.printers
                if (printers != null) {
                    // A removed printer's id is kept only until the saved list no longer has it.
                    forgotten.removeAll { id -> printers.none { it.id == id } }
                    // A printer that was removed or edited gets a new client; nothing is remembered about it.
                    for (id in services.keys.toList()) if (printers.none { it == services[id]?.first }) { closeQuietly(services.remove(id)?.second); known.remove(id); clearProgress(manager, id) }
                    // A printer that is no longer saved, whether or not it was ever reached, keeps no progress standing.
                    for (id in progressShown.toList()) if (printers.none { it.id == id }) clearProgress(manager, id)
                    for (p in printers) {
                        val service = services[p.id]?.second ?: try { serviceFor(p).also { services[p.id] = p to it } } catch (e: IllegalArgumentException) { null } ?: continue
                        var why: String? = null
                        val snapshot = try { service.snapshot() } catch (e: Exception) { why = plainError(e); null }
                        readings[p.id] = if (snapshot != null) Reading(snapshot) else Reading(error = why)
                        val (next, notice) = watchStep(p.label, known[p.id], snapshot)
                        known[p.id] = next
                        // One slot per printer: a print's notices replace each other. A pause the printer gives a reason
                        // for is told with that reason, once, and is taken down when the print goes on.
                        val told = alertStep(pauses, p.id, p.label, snapshot, notice, tellsPauseReason(this), multiTool(p.kind), SystemClock.elapsedRealtime())
                        // The tag is the printer's whole id, so no two printers share a notification.
                        slots.publish(p.id, told, removed = { p.id in forgotten },
                            post = { say, quiet -> manager.notify(p.id, ALERT_ID, if (told.isReason) pauseAlert(say, p.id, quiet) else alert(say)) },
                            cancel = { manager.cancel(p.id, ALERT_ID) })
                        // While a print runs, its progress stays where the lock screen shows it. A printer that has
                        // stopped answering keeps the last progress it gave until the person has been told so, then none.
                        val going = progressOf(p.label, snapshot)
                        // Not after the watching has been stopped: the read above can outlast the stop by a few seconds.
                        if (going != null) { if (scope.isActive && p.id !in forgotten) { manager.notify(p.id, PROGRESS_ID, progress(going)); progressShown += p.id } }
                        else if (snapshot != null || next?.toldOffline == true) clearProgress(manager, p.id)
                    }
                    // The widget on the home screen is kept in step with what was just read, at no further cost to the printers.
                    PrintersWidget.show(this@MonitorService, printers.map { p -> WidgetRow(p.label, tileOf(readings[p.id])) }, mark)
                    manager.notify(STATUS_ID, status(if (printers.isEmpty()) "No printers to watch." else if (printers.size == 1) "Watching 1 printer." else "Watching ${printers.size} printers."))
                } else manager.notify(STATUS_ID, status("Your saved printers could not be read. Open the app."))
                delay(PERIOD_MS)
            }
        } finally {
            services.values.forEach { closeQuietly(it.second) }
            // Nothing is watching any more, so no progress is left standing as if it were still being kept up.
            for (id in progressShown.toList()) clearProgress(manager, id)
        }
    }

    private val progressShown = HashSet<String>()
    private fun clearProgress(manager: NotificationManager, id: String) { if (progressShown.remove(id)) manager.cancel(id, PROGRESS_ID) }

    /**
     * The progress of one print. It is quiet (it never sounds or buzzes), shown in full on the lock screen, and on
     * Android 16 and later it asks to be shown as a live update, the way a timer or a delivery is.
     */
    private fun progress(p: PrintProgress): Notification {
        val builder = Notification.Builder(this, CHANNEL_PROGRESS).setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(p.title).setContentText(p.text).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open())
            .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setStyle(Notification.ProgressStyle().setProgress(p.percent)).setShortCriticalText("${p.percent}%")
            // The request to be shown as a live update. Android 16's first SDK (36.0) has no name for this key; it is
            // the one the system reads ("android.requestPromotedOngoing"). Whether the system grants it is its own call
            // and the person's: without it this is an ordinary progress notice, which is all it was before.
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
        } else builder.setProgress(100, p.percent, false)
        return builder.build()
    }

    /** Why the printer paused: a tap opens that printer's screen. It only shows; it has no button that sends anything. */
    private fun pauseAlert(notice: Notice, printerId: String, quiet: Boolean): Notification = Notification.Builder(this, CHANNEL_ALERTS).setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setContentTitle(notice.title).setContentText(notice.text).setStyle(Notification.BigTextStyle().bigText(notice.text)).setAutoCancel(true)
        .setOnlyAlertOnce(quiet).setContentIntent(MainActivity.openPrinter(this, printerId)).build()

    private fun closeQuietly(service: PrinterService?) { try { service?.close() } catch (_: Exception) { } }

    private fun open(): PendingIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun status(text: String): Notification = Notification.Builder(this, CHANNEL_STATUS).setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setContentTitle("Nozzle It All").setContentText(text).setOngoing(true).setContentIntent(open()).build()

    private fun alert(notice: Notice): Notification = Notification.Builder(this, CHANNEL_ALERTS).setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setContentTitle(notice.title).setContentText(notice.text).setStyle(Notification.BigTextStyle().bigText(notice.text)).setAutoCancel(true).setContentIntent(open()).build()

    companion object {
        /**
         * A printer was removed: its progress and any pause notice go now, not at the next reading, and a reading already under way does
         * not put it back. The id is dropped once a reading finds the saved list without it.
         */
        private val forgotten: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        // Kept as long as the app's process, so that watching turned off and on again does not tell a pause twice.
        private val pauses = PauseEvents()
        private val slots = PauseSlots()
        private const val PAUSE_REASON = "pauseReason"
        /** The person's switch for notices that say why a printer paused a print. On until they turn it off. */
        fun tellsPauseReason(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PAUSE_REASON, true)
        fun setTellsPauseReason(context: Context, on: Boolean) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PAUSE_REASON, on).apply() }
        fun forget(context: Context, printerId: String) {
            forgotten += printerId
            try {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.cancel(printerId, PROGRESS_ID)
                slots.forget(printerId) { manager.cancel(printerId, ALERT_ID) }
            } catch (_: Exception) { }
        }
        private const val CHANNEL_STATUS = "monitor-status"
        private const val CHANNEL_PROGRESS = "print-progress"
        // Every printer's notifications are tagged with its id: one slot for its alerts and one for its progress.
        private const val ALERT_ID = 2
        private const val PROGRESS_ID = 3
        internal const val CHANNEL_ALERTS = "print-alerts"
        private const val STATUS_ID = 1
        private const val PERIOD_MS = 15_000L
        private const val PREFS = "monitor"

        fun channels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, "Print alerts", NotificationManager.IMPORTANCE_DEFAULT))
            manager.createNotificationChannel(NotificationChannel(CHANNEL_STATUS, "Background watching", NotificationManager.IMPORTANCE_MIN))
            manager.createNotificationChannel(NotificationChannel(CHANNEL_PROGRESS, "Print progress", NotificationManager.IMPORTANCE_LOW).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC; setShowBadge(false) })
        }
        fun canNotify(context: Context): Boolean = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        fun wanted(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", false)
        fun set(context: Context, on: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", on).apply()
            val intent = Intent(context, MonitorService::class.java)
            if (on) context.startForegroundService(intent) else context.stopService(intent)
        }
    }
}
