package com.aiproject.musicplayer.radio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Favourite stations and, per station, the address that worked last. */
class RadioStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("radio", Context.MODE_PRIVATE)
    private val _favourites = MutableStateFlow(prefs.getStringSet(KEY_FAVOURITES, emptySet()).orEmpty().toSet())
    val favourites: StateFlow<Set<String>> = _favourites.asStateFlow()

    fun toggleFavourite(id: String) {
        val now = _favourites.value.let { if (id in it) it - id else it + id }
        _favourites.value = now
        prefs.edit().putStringSet(KEY_FAVOURITES, HashSet(now)).apply()
    }

    /** The station's addresses, the one that worked last first. */
    fun urls(station: RadioStation): List<String> {
        val last = prefs.getString(KEY_URL + station.id, null)
        return if (last != null && last in station.urls) listOf(last) + (station.urls - last) else station.urls
    }

    fun rememberUrl(station: RadioStation, url: String) {
        if (station.urls.size > 1) prefs.edit().putString(KEY_URL + station.id, url).apply()
    }

    companion object {
        private const val KEY_FAVOURITES = "favourites"
        private const val KEY_URL = "url_"

        @Volatile private var instance: RadioStore? = null

        fun get(context: Context): RadioStore =
            instance ?: synchronized(this) { instance ?: RadioStore(context.applicationContext).also { instance = it } }
    }
}
