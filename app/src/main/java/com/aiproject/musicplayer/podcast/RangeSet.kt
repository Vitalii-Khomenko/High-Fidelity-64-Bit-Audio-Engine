package com.aiproject.musicplayer.podcast

/** Which bytes of a file are there: disjoint, merged [from, to) ranges. Thread-safe. */
class RangeSet {
    private val ranges = java.util.TreeMap<Long, Long>()

    @Synchronized
    fun add(from: Long, to: Long) {
        if (to <= from) return
        var start = from
        var end = to
        ranges.floorEntry(from)?.let { if (it.value >= from) start = it.key }
        while (true) {
            val next = ranges.ceilingEntry(start) ?: break
            if (next.key > end) break
            end = maxOf(end, next.value)
            ranges.remove(next.key)
        }
        ranges[start] = end
    }

    /** End of the present bytes that begin at [at]; [at] itself when that byte is missing. */
    @Synchronized
    fun endFrom(at: Long): Long = ranges.floorEntry(at)?.value?.takeIf { it > at } ?: at

    /** First missing byte at or after [at], else the first missing one of the file; null when [size] bytes are complete. */
    @Synchronized
    fun nextGap(at: Long, size: Long): Long? {
        val after = endFrom(at)
        if (after < size) return after
        return endFrom(0L).takeIf { it < size }
    }

    /** Start of the next present range after [at], or [size]. */
    @Synchronized
    fun nextStart(at: Long, size: Long): Long = ranges.higherKey(at) ?: size

    val total: Long @Synchronized get() = ranges.entries.sumOf { it.value - it.key }
}
