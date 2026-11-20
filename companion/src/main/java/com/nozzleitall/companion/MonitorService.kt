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

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private suspend fun watch() {
        val store = PrinterStore(File(filesDir, "printers.json"), KeystoreSealer())
        val known = HashMap<String, Watched?>()
        val services = HashMap<String, Pair<SavedPrinter, PrinterService>>()
        val manager = getSystemService(NotificationManager::class.java)
        try {
            while (scope.isActive) {
                // Notifications were turned off for the app after watching was turned on: there is nothing this can tell
                // anyone, so it stops and the switch in the app shows off.
                if (!canNotify(this)) { getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", false).apply(); stopSelf(); return }
                val printers = (store.load() as? StoreRead.Loaded)?.printers
                if (printers != null) {
                    // A printer that was removed or edited gets a new client; nothing is remembered about it.
                    for (id in services.keys.toList()) if (printers.none { it == services[id]?.first }) { closeQuietly(services.remove(id)?.second); known.remove(id) }
                    for (p in printers) {
                        val service = services[p.id]?.second ?: try { serviceFor(p).also { services[p.id] = p to it } } catch (e: IllegalArgumentException) { null } ?: continue
                        val snapshot = try { service.snapshot() } catch (e: Exception) { null }
                        val (next, notice) = watchStep(p.label, known[p.id], snapshot)
                        known[p.id] = next
                        if (notice != null) manager.notify(p.id.hashCode(), alert(notice))
                    }
                    manager.notify(STATUS_ID, status(if (printers.isEmpty()) "No printers to watch." else if (printers.size == 1) "Watching 1 printer." else "Watching ${printers.size} printers."))
                } else manager.notify(STATUS_ID, status("Your saved printers could not be read. Open the app."))
                delay(PERIOD_MS)
            }
        } finally { services.values.forEach { closeQuietly(it.second) } }
    }

    private fun closeQuietly(service: PrinterService?) { try { service?.close() } catch (_: Exception) { } }

    private fun open(): PendingIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun status(text: String): Notification = Notification.Builder(this, CHANNEL_STATUS).setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setContentTitle("Nozzle It All").setContentText(text).setOngoing(true).setContentIntent(open()).build()

    private fun alert(notice: Notice): Notification = Notification.Builder(this, CHANNEL_ALERTS).setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setContentTitle(notice.title).setContentText(notice.text).setStyle(Notification.BigTextStyle().bigText(notice.text)).setAutoCancel(true).setContentIntent(open()).build()

    companion object {
        private const val CHANNEL_STATUS = "monitor-status"
        internal const val CHANNEL_ALERTS = "print-alerts"
        private const val STATUS_ID = 1
        private const val PERIOD_MS = 15_000L
        private const val PREFS = "monitor"

        fun channels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, "Print alerts", NotificationManager.IMPORTANCE_DEFAULT))
            manager.createNotificationChannel(NotificationChannel(CHANNEL_STATUS, "Background watching", NotificationManager.IMPORTANCE_MIN))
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
