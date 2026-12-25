package com.aiproject.musicplayer.playback

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock

/**
 * Keeps the processor and Wi-Fi awake while radio or a podcast plays with the
 * screen off. Playing audio alone does that only while sound comes out, not
 * while a station connects or the next episode opens.
 */
class NetworkLocks(context: Context) {
    private val app = context.applicationContext
    private val wake = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hifi:stream").apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")   // the replacement (low latency) only works with the screen on
    private val wifi = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "hifi:stream")?.apply { setReferenceCounted(false) }
    private var renewedAt = 0L

    /** Call regularly while [needed]: the wake lock ends by itself if the app stops doing so. */
    fun hold(needed: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (needed) {
            if (wake.isHeld && now - renewedAt < RENEW_MS) return
            renewedAt = now
            runCatching { wake.acquire(TIMEOUT_MS) }
            runCatching { wifi?.acquire() }
        } else {
            if (wake.isHeld) runCatching { wake.release() }
            if (wifi?.isHeld == true) runCatching { wifi?.release() }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10 * 60_000L
        const val RENEW_MS = 5 * 60_000L
    }
}
