package com.grab

import android.app.Application

class GrabApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Analytics.install(this)
    }
}
