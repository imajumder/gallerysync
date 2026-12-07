package com.galleriesync.work

/**
 * The buffer guard from the brief: 1 GB of file storage on the Free plan, a
 * warning at 70 % and a stop at 90 %. Stopping early is deliberate - the last
 * 10 % is what the photos already queued need in order to drain.
 */
object Quota {

    /** Supabase Free: 1 GB of file storage. */
    const val CAPACITY = 1024L * 1024 * 1024

    enum class Level { OK, WARN, PAUSE }

    fun levelFor(usageBytes: Long): Level = when {
        usageBytes >= CAPACITY * 90 / 100 -> Level.PAUSE
        usageBytes >= CAPACITY * 70 / 100 -> Level.WARN
        else -> Level.OK
    }

    fun percent(usageBytes: Long): Long = (usageBytes * 100 / CAPACITY).coerceIn(0, 100)
}
