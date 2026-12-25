package com.aiproject.musicplayer

/**
 * What the engine can play while it is still arriving:
 *
 * - downloads (DLNA tracks, podcast episodes): the downloader reports what is
 *   there; decoders reading past it wait;
 * - live streams (radio): the app pushes the bytes, nothing is stored.
 */
object NativeStreams {
    init {
        System.loadLibrary("audioengine")
    }

    /** Registers a download of [totalBytes]; returns its id. */
    @JvmStatic external fun create(totalBytes: Long): Long

    /** status: 0 downloading, 1 complete, 2 failed. */
    @JvmStatic external fun progress(id: Long, availableBytes: Long, status: Int)

    @JvmStatic external fun release(id: Long)

    /** Sparse download: bytes [from, to) are in the file. */
    @JvmStatic external fun addRange(id: Long, from: Long, to: Long)

    /** How long a reader waits without new data before it treats the file as ended (20 s by default). */
    @JvmStatic external fun setStallSeconds(id: Long, seconds: Int)

    /** First missing byte a reader is waiting for, or -1 when none waits. */
    @JvmStatic external fun wanted(id: Long): Long

    /** A live stream; playback starts (and resumes after running dry) with [prebufferBytes] buffered. */
    @JvmStatic external fun liveCreate(prebufferBytes: Int): Long

    /** Returns the number of bytes taken (waits up to [timeoutMs] for room), -1 when the stream was closed. */
    @JvmStatic external fun livePush(id: Long, data: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    @JvmStatic external fun liveClose(id: Long, discard: Boolean)
}
