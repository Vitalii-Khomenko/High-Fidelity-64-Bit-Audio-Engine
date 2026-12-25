package com.aiproject.musicplayer.playback

import com.aiproject.musicplayer.StreamFormat
import com.aiproject.musicplayer.library.LibraryIndex

/** Everything the UI renders, published by PlaybackService as a StateFlow. */
data class PlayerState(
    /** Where [tracks] (the queue being played) comes from. */
    val source: Source = Source.MUSIC,
    val tracks: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val shuffle: Boolean = false,
    val settings: PlayerSettings = PlayerSettings(),
    /** Speed of the current source: podcasts have their own, radio is always 1x. */
    val speed: Float = settings.speed,
    /** Radio: what the station says it is playing, "" when it does not. */
    val streamTitle: String = "",
    /** Playing, but waiting for the network. */
    val isBuffering: Boolean = false,
    /** The podcast queue, also while something else plays. */
    val podcastQueue: List<Track> = emptyList(),
    val format: StreamFormat? = null,
    /** Where the audio goes (bit-perfect, direct but processed, or the system mixer); null when idle. */
    val signalPath: SignalPath? = null,
    /** Android 14+ and a connected USB DAC that offers bit-perfect formats. */
    val bitPerfectAvailable: Boolean = false,
    /** The own USB driver: off, looking for a DAC, waiting for permission, or playing through one. */
    val usbDriver: UsbDriverState = UsbDriverState.Off,
    val playedUris: Set<String> = emptySet(),
    /** SystemClock.elapsedRealtime() at which the sleep timer pauses, 0 when off. */
    val sleepTimerEndsAt: Long = 0L,
    /** Label of the folder or source being scanned, null when idle. */
    val importing: String? = null,
    /** Library index update in progress (folder and tracks seen so far), null when idle. */
    val libraryUpdate: LibraryIndex.Progress? = null,
    /** Loudness analysis of the library: tracks done and total, null when idle. */
    val analysis: Pair<Int, Int>? = null,
    /** Name the renderer is visible under, null when it is off. */
    val rendererName: String? = null,
) {
    val current: Track? get() = tracks.getOrNull(currentIndex)
    val totalDurationMs: Long get() = tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
}

/** Updated several times per second; kept apart so the queue does not recompose. */
data class PlaybackPosition(val positionMs: Long = 0L, val durationMs: Long = 0L)
