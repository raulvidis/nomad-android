package com.nomad.android.data.ai

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Regression: switchModel() held a blocking ReentrantReadWriteLock write lock
 * across the suspending `unloadModel()`. While unload waited (e.g. for an in-flight
 * generation), every getModelName()/getDeviceInfo() caller — including the main
 * thread — blocked, and the write lock could be released from a different thread
 * than acquired it (IllegalMonitorStateException).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AIEngineManagerTest {

    private fun inferenceMutexOf(manager: AIEngineManager): Mutex {
        val engineField = AIEngineManager::class.java.getDeclaredField("currentEngine").apply { isAccessible = true }
        val engine = engineField.get(manager) as LlamaCppEngine
        val mutexField = LlamaCppEngine::class.java.getDeclaredField("inferenceMutex").apply { isAccessible = true }
        return mutexField.get(engine) as Mutex
    }

    @Test
    fun `getModelName does not block while switchModel waits on an in-flight generation`() = runBlocking {
        val manager = AIEngineManager(
            ApplicationProvider.getApplicationContext(),
            4096,
            LlamaCppEngine.ModelVariant.MINICPM5_1B,
            FallbackEngine(),
        )
        val busy = inferenceMutexOf(manager)
        busy.lock() // simulate a generation holding the old engine

        val switch = launch(Dispatchers.Default) {
            manager.switchModel(LlamaCppEngine.ModelVariant.QWEN3_5_0_8B)
        }
        delay(200) // let switchModel suspend inside unloadModel()

        val pool = Executors.newSingleThreadExecutor()
        try {
            val name = pool.submit<String> { manager.getModelName() }.get(2, TimeUnit.SECONDS)
            assertEquals("MiniCPM5 1B", name)
        } finally {
            busy.unlock()
            withTimeout(5_000) { switch.join() }
            pool.shutdownNow()
        }
        assertEquals(LlamaCppEngine.ModelVariant.QWEN3_5_0_8B, manager.activeVariant.value)
        assertEquals("Qwen3.5 0.8B", manager.getModelName())
    }
}
