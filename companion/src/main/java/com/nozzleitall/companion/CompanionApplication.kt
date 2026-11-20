package com.nozzleitall.companion

import android.app.Application
import android.os.Looper
import com.nozzleitall.companion.jobs.SendThread

/**
 * The app itself, before any screen. Named apart from the screen's root, the function CompanionApp: a class of that
 * name is what `CompanionApp()` would make, and the screen would draw nothing.
 */
class CompanionApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before any screen or service exists: from here on the owner of sends refuses the thread that draws the screen.
        SendThread.isScreenThread = { Looper.myLooper() == Looper.getMainLooper() }
    }
}
