package com.nozzleitall.companion

import android.app.Application
import android.os.Looper
import com.nozzleitall.companion.jobs.SendThread

class CompanionApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before any screen or service exists: from here on the owner of sends refuses the thread that draws the screen.
        SendThread.isScreenThread = { Looper.myLooper() == Looper.getMainLooper() }
    }
}
