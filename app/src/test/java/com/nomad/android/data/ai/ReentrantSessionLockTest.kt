package com.nomad.android.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Collections

class ReentrantSessionLockTest {

    @Test
    fun `nested withLock in the same coroutine does not deadlock`() = runBlocking {
        val lock = ReentrantSessionLock()
        val r = withTimeout(2_000) {
            lock.withLock { withContext(Dispatchers.IO) { lock.withLock { lock.withLock { 42 } } } }
        }
        assertEquals(42, r)
    }

    @Test
    fun `withLock excludes other coroutines until the holder finishes`() = runBlocking {
        val lock = ReentrantSessionLock()
        val log = Collections.synchronizedList(mutableListOf<String>())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val holder = launch(Dispatchers.Default) {
            lock.withLock {
                log += "holder-start"
                entered.complete(Unit)
                release.await()
                log += "holder-end"
            }
        }
        entered.await()
        val other = async(Dispatchers.Default) { lock.withLock { log += "other" } }
        kotlinx.coroutines.delay(100)
        assertEquals(listOf("holder-start"), log.toList())
        release.complete(Unit)
        withTimeout(2_000) { holder.join(); other.await() }
        assertEquals(listOf("holder-start", "holder-end", "other"), log.toList())
    }

    @Test
    fun `lock is released when the block throws`() = runBlocking {
        val lock = ReentrantSessionLock()
        runCatching { lock.withLock { error("boom") } }
        assertEquals(1, withTimeout(2_000) { lock.withLock { 1 } })
    }
}
