package com.boogie.agent

import android.app.Activity
import android.app.Application
import android.os.Bundle

class NiobiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NiobiCrashReporter.install(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {
                ChatNotificationManager.onActivityResumed(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                ChatNotificationManager.onActivityPaused(activity)
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
