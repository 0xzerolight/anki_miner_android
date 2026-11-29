package com.ankiminer.android.data.settings

import android.system.Os
import android.system.OsConstants

/**
 * The engine's `max_parallel_workers` default, which desktop 3.14.0 computes instead of fixing:
 * `default_media_workers()`, one ffmpeg per online core and at most [CAP]. CPython's
 * `os.cpu_count()` reads `sysconf(_SC_NPROCESSORS_ONLN)`, so [device] reads the same.
 */
internal object MediaWorkers {
    /** The engine's `MEDIA_WORKERS_CAP`. */
    const val CAP: Int = 12

    /** `min(os.cpu_count() or 1, CAP)`: a count below one is no count. */
    fun defaultFor(onlineCpus: Long): Int = onlineCpus.coerceIn(1L, CAP.toLong()).toInt()

    fun device(): Int = defaultFor(Os.sysconf(OsConstants._SC_NPROCESSORS_ONLN))
}
