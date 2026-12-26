package com.boogie.agent

import android.app.Application

class NiobiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NiobiCrashReporter.install(this)
    }
}
