package com.aiproject.musicplayer

import android.app.Application
import com.aiproject.musicplayer.diag.ErrorLog

class HiFiApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ErrorLog.init(this)   // first: catches crashes from everything that follows
    }
}
