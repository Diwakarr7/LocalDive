package com.localdive.app

import android.app.Application
import com.localdive.app.agent.AgentController
import com.localdive.app.core.AppSettings
import com.localdive.app.core.NativeCore

class LocalDiveApp : Application() {

    lateinit var settings: AppSettings
        private set

    lateinit var controller: AgentController
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Touch NativeCore early so JNI library loads on app start
        NativeCore.version()
        settings = AppSettings(this)
        controller = AgentController(this, settings)
    }

    override fun onTerminate() {
        controller.shutdown()
        super.onTerminate()
    }

    companion object {
        @Volatile
        lateinit var instance: LocalDiveApp
            private set
    }
}
