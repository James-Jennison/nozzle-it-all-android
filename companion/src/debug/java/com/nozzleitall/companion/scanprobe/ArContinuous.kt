package com.nozzleitall.companion.scanprobe

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.ar.core.ArCoreApk
import kotlinx.coroutines.delay
import org.json.JSONObject

// The Continuous mode's way to ARCore. The screen makes a [ContinuousController] only while Continuous is chosen, so
// that the Turntable mode loads no ARCore class, asks ARCore nothing and shows none of its notices.

internal const val ARCORE_NOTICE = "This application runs on Google Play Services for AR (ARCore), which is provided by Google and governed by the Google Privacy Policy."

internal class ContinuousController(private val app: Context, private val log: ScanLog) {
    val session = ArProbeSession(app, log)
    var availability by mutableStateOf("checking")
        private set
    var problem by mutableStateOf<String?>(null)

    val installed: Boolean get() = availability == ArCoreApk.Availability.SUPPORTED_INSTALLED.name

    suspend fun check() {
        val apk = ArCoreApk.getInstance()
        var a = apk.checkAvailability(app)
        repeat(50) { if (a.isTransient) { delay(200); a = apk.checkAvailability(app) } }
        availability = a.name
        log.write("availability", JSONObject().put("arcore", a.name).put("phone", android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE))
    }

    /** Opens the session; the camera permission must have been given. Google's install screen is offered when needed. */
    fun open(activity: Activity) {
        try {
            problem = null
            if (ArCoreApk.getInstance().requestInstall(activity, true) == ArCoreApk.InstallStatus.INSTALL_REQUESTED)
                problem = "Google Play Services for AR is being installed or updated. Tap the button again afterwards."
            else session.open()
        } catch (e: Exception) { problem = "ARCore could not be used: ${e.javaClass.simpleName}" }
        problem?.let { log.write("problem", JSONObject().put("words", it)) }
    }

    fun close() = session.close()
}
