package dev.agyremote.app

import android.app.Application

class AgyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RemoteHost.init(this)
    }
}
