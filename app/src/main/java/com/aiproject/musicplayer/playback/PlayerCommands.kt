package com.aiproject.musicplayer.playback

import com.aiproject.musicplayer.radio.RadioStation

/** Commands the UI sends to playback. Implemented by [PlaybackService]. */
interface PlayerCommands {
    fun playIndex(index: Int)
    fun togglePlayPause()
    fun next()
    fun previous()
    fun stop()
    fun seekTo(positionMs: Long)

    /** Jumps within the track (podcasts: -15 s, +30 s). */
    fun skipBy(deltaMs: Long)

    /** Plays a radio station; next / previous walk [stations] (the visible list). */
    fun playRadio(stations: List<RadioStation>, index: Int)

    /** Plays [episode] now: in its place if it is queued, else after the current one. */
    fun playEpisode(episode: Track)

    /** Plays [episodes] as the new podcast queue. */
    fun playEpisodes(episodes: List<Track>)

    /** Adds to the end of the podcast queue; false when it is already there. */
    fun queueEpisode(episode: Track): Boolean
    fun removeEpisode(index: Int)
    fun moveEpisode(from: Int, to: Int)
    fun clearEpisodes()

    /** Shows (without playing) the queue of [source]; what plays now pauses. */
    fun switchSource(source: Source)
    fun setShuffle(enabled: Boolean)
    fun cycleRepeat()
    fun setVolume(volume: Float)
    fun setSpeed(speed: Float)
    fun setSpeedMode(mode: SpeedMode)
    fun setEq(eq: EqSettings)
    fun setReplayGain(mode: ReplayGainMode)
    fun setCrossfeed(mode: CrossfeedMode)
    fun setLimiter(enabled: Boolean)

    /** Bit-perfect output to a USB DAC through Android 14's mixer attributes. */
    fun setBitPerfect(enabled: Boolean)

    /** The app's own USB Audio Class driver: plays to a USB DAC past Android's audio entirely. */
    fun setOwnUsbDriver(enabled: Boolean)
    fun setAutoAnalyze(enabled: Boolean)

    /** Measures every library track without ReplayGain tags (EBU R128), in the background. */
    fun analyzeLibrary()
    fun cancelAnalysis()

    /** Shows this phone to DLNA control points as a player (Wi-Fi). */
    fun setRenderer(enabled: Boolean)
    fun setContentMode(mode: ContentMode)
    fun startSleepTimer(durationMs: Long)
    fun cancelSleepTimer()
    fun setQueue(tracks: List<Track>, startIndex: Int = 0, play: Boolean = true)
    fun addTracks(tracks: List<Track>): Int
    fun removeAt(index: Int)
    fun clearQueue()
    fun sortQueue(mode: SortMode)
    fun clearPlayedMarks()
    fun readSpectrum(bands: FloatArray)

    /**
     * Scans a SAF folder (all subfolders) in the background and adds the tracks,
     * or replaces the queue and plays when [play] is true. Survives the UI going away.
     */
    fun importFolder(treeUri: String, documentId: String?, label: String, play: Boolean)

    /** Adds every playable file MediaStore knows about. */
    fun importDeviceLibrary()

    /** Re-reads the saved folders into the library index (incremental, in the background). */
    fun updateLibrary()

    /** Drops a removed folder from the library index. */
    fun forgetLibraryFolder(treeUri: String)
}
