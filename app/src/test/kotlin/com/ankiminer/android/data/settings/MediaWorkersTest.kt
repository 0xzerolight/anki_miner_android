package com.ankiminer.android.data.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaWorkersTest {
    @Test
    fun `one worker per online core, capped as the engine's default_media_workers is`() {
        assertEquals(4, MediaWorkers.defaultFor(onlineCpus = 4))
        assertEquals(12, MediaWorkers.defaultFor(onlineCpus = 12))
        assertEquals(12, MediaWorkers.defaultFor(onlineCpus = 16))
    }

    @Test
    fun `a count sysconf cannot give is one worker, as os_cpu_count() or 1`() {
        assertEquals(1, MediaWorkers.defaultFor(onlineCpus = -1))
        assertEquals(1, MediaWorkers.defaultFor(onlineCpus = 0))
    }
}
