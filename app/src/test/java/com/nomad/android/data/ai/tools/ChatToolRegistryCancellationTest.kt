package com.nomad.android.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression: [ChatToolRegistry.execute] used to swallow a plain
 * [CancellationException] into a [ToolResult.Err] (via `catch (e: Exception)`),
 * breaking structured concurrency — a cancelled chat turn kept running.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatToolRegistryCancellationTest {

    private class Tool(private val body: suspend () -> ToolResult) : ChatTool {
        override val name = "t"
        override val description = "test tool"
        override val parameters = JSONObject()
        override suspend fun execute(args: JSONObject): ToolResult = body()
    }

    @Test
    fun `execute rethrows CancellationException instead of mapping it to Err`() = runTest {
        val registry = ChatToolRegistry(listOf(Tool { throw CancellationException("turn cancelled") }))
        try {
            val r = registry.execute("t", "{}")
            fail("expected CancellationException, got $r")
        } catch (e: CancellationException) {
            assertEquals("turn cancelled", e.message)
        }
    }

    @Test
    fun `execute still maps tool timeouts to Err`() = runTest {
        val registry = ChatToolRegistry(
            listOf(Tool { kotlinx.coroutines.delay(ChatToolRegistry.TIMEOUT_MS * 2); ToolResult.Ok("late") }),
        )
        val r = registry.execute("t", "{}")
        assertTrue(r is ToolResult.Err && r.message.contains("timed out"))
    }

    @Test
    fun `execute still maps ordinary exceptions to Err`() = runTest {
        val registry = ChatToolRegistry(listOf(Tool { throw IllegalStateException("boom") }))
        val r = registry.execute("t", "{}")
        assertTrue(r is ToolResult.Err && r.message.contains("boom"))
    }
}
