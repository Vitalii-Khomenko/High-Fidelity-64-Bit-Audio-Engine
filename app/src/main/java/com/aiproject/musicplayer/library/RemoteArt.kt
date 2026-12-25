package com.aiproject.musicplayer.library

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.aiproject.musicplayer.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** Podcast pictures from the web: scaled, cached on disk (40 MiB) and in memory. */
object RemoteArt {
    private const val MAX_SOURCE_BYTES = 8 shl 20
    private const val MAX_CACHE_BYTES = 40L shl 20
    private const val RETRY_MS = 5 * 60_000L

    private val memory = object : LruCache<String, Bitmap>(12 shl 20) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val requests = Semaphore(4)
    private val failedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The picture scaled to at most [px] pixels, or null when it cannot be had now. */
    suspend fun load(context: Context, url: String, px: Int): Bitmap? {
        if (!Http.isWeb(url)) return null
        val key = CoverArt.sha1(url)
        val memoryKey = "$key@$px"
        memory.get(memoryKey)?.let { return it }
        return withContext(Dispatchers.IO) {
            val file = File(File(context.cacheDir, "covers/web").apply { mkdirs() }, "$key.jpg")
            if (!file.isFile && !fetch(url, file)) return@withContext null
            file.setLastModified(System.currentTimeMillis())
            CoverArt.decodeFile(file, px)?.also { memory.put(memoryKey, it) }
        }
    }

    private suspend fun fetch(url: String, file: File): Boolean = requests.withPermit {
        if (file.isFile) return@withPermit true   // loaded while waiting
        val now = System.currentTimeMillis()
        if (now - (failedAt[url] ?: 0L) in 0 until RETRY_MS) return@withPermit false
        try {
            val bitmap = CoverArt.decodeBytes(Http.bytes(url, MAX_SOURCE_BYTES), CoverArt.MAX_PX)
                ?: throw java.io.IOException("not a picture")
            val tmp = File(file.path + ".${System.nanoTime()}.tmp")
            tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (!tmp.renameTo(file)) tmp.delete()
            prune(file.parentFile!!)
            file.isFile
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failedAt[url] = now
            false
        }
    }

    private fun prune(folder: File) {
        val files = folder.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES * 3 / 4) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }
}
