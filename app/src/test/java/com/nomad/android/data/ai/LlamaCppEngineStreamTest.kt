package com.nomad.android.data.ai

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression: generateStream() was a `callbackFlow { ...; awaitClose {} }` that
 * never closed its channel, so collectors hung forever after the last chunk (here:
 * the "native engine unavailable" error, since libnomad_llm.so isn't on the JVM).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LlamaCppEngineStreamTest {

    private fun engine() = LlamaCppEngine(
        ApplicationProvider.getApplicationContext(),
        LlamaCppEngine.ModelVariant.MINICPM5_1B,
    )

    @Test
    fun `generateStream completes after emitting the error message`() = runBlocking {
        val chunks = withTimeout(5_000) { engine().generateStream("hi", emptyList(), null).toList() }
        assertEquals(1, chunks.size)
        assertTrue(chunks[0].contains("Native AI engine failed"))
    }

    @Test
    fun `generateStream can be collected twice in a row (mutex released)`() = runBlocking {
        val e = engine()
        withTimeout(5_000) {
            e.generateStream("a", emptyList(), null).toList()
            e.generateStream("b", emptyList(), null).toList()
        }
        Unit
    }
}
