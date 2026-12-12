package com.nomad.android.data.ai

import app.cash.turbine.test
import com.nomad.android.data.ai.tools.ChatToolRegistry
import com.nomad.android.data.ai.tools.SearchKnowledgeBaseTool
import com.nomad.android.data.ai.tools.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * Drives [ChatAgent] with a scripted fake bridge: iteration 1 emits a tool call,
 * iteration 2 emits the final answer. Asserts the agent (a) streams the answer,
 * (b) runs the tool and feeds its result back to the bridge, and (c) finishes with
 * the model's final answer. Robolectric for `org.json` used by the registry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatAgentTest {

    private val knowledgeBase = KnowledgeBase(
        listOf(
            KnowledgeEntry("1", "First Aid", "Treating burns", "Cool the burn under running water.", "bundled"),
        ),
    )
    private val registry = ChatToolRegistry(listOf(SearchKnowledgeBaseTool(knowledgeBase)))

    private class FakeBridge(
        private val turns: List<Turn>,
        private val loaded: Boolean = true,
        private val sessionLock: ReentrantSessionLock = ReentrantSessionLock(),
        private val onStreamStart: (suspend () -> Unit)? = null,
    ) : LlamaBridgeHandle {
        data class Turn(val tokens: List<String>, val parsed: LlamaBridge.ParsedTurn)

        var iter = 0
        val appended = mutableListOf<Triple<String, String, String>>()
        val events = Collections.synchronizedList(mutableListOf<String>())

        override suspend fun <T> withSession(block: suspend () -> T): T = sessionLock.withLock(block)
        override suspend fun isModelLoaded(): Boolean = sessionLock.withFlowSafeLock { loaded }
        override suspend fun resetConversation() = sessionLock.withFlowSafeLock { events += "reset" }
        override suspend fun setSystemPrompt(prompt: String) = sessionLock.withFlowSafeLock { events += "sys" }
        override suspend fun submitTurn(prompt: String, attachmentsJson: String, toolsJson: String) =
            sessionLock.withFlowSafeLock {
                events += "submit"
                Result.success(Unit)
            }

        override suspend fun streamTokens(onChunk: suspend (String) -> Unit): Result<Unit> =
            sessionLock.withFlowSafeLock {
                events += "stream-start"
                onStreamStart?.invoke()
                turns[iter].tokens.forEach { onChunk(it) }
                events += "stream-end"
                Result.success(Unit)
            }

        override suspend fun finishTurnAndParse(): LlamaBridge.ParsedTurn =
            sessionLock.withFlowSafeLock {
                events += "finish"
                turns[iter++].parsed
            }

        override suspend fun appendToolResult(callId: String, name: String, content: String) {
            sessionLock.withFlowSafeLock {
                events += "tool-result"
                appended.add(Triple(callId, name, content))
            }
        }

        suspend fun simulateUnload() = sessionLock.withFlowSafeLock {
            events += "unload"
        }
    }

    @Test
    fun `agent calls the tool then finishes with the model answer`() = runTest {
        val bridge = FakeBridge(
            listOf(
                FakeBridge.Turn(
                    tokens = listOf("Let me check the knowledge base."),
                    parsed = LlamaBridge.ParsedTurn(
                        content = "",
                        toolCalls = listOf(
                            LlamaBridge.ParsedToolCall("c1", "search_knowledge_base", "{\"query\":\"burns\"}"),
                        ),
                    ),
                ),
                FakeBridge.Turn(
                    tokens = listOf("Cool the burn under running water."),
                    parsed = LlamaBridge.ParsedTurn("Cool the burn under running water.", emptyList()),
                ),
            ),
        )
        val agent = ChatAgent(bridge, registry)

        agent.run("how do I treat a burn?").test {
            assertTrue(awaitItem() is AgentEvent.TurnStarted)
            assertEquals("Let me check the knowledge base.", (awaitItem() as AgentEvent.AnswerDelta).answer)

            val started = awaitItem() as AgentEvent.ToolCallStarted
            assertEquals("search_knowledge_base", started.name)

            val finishedCall = awaitItem() as AgentEvent.ToolCallFinished
            assertTrue(finishedCall.result is ToolResult.Ok)
            assertTrue((finishedCall.result as ToolResult.Ok).text.contains("Cool the burn"))

            assertTrue(awaitItem() is AgentEvent.TurnStarted)
            assertEquals("Cool the burn under running water.", (awaitItem() as AgentEvent.AnswerDelta).answer)

            val finished = awaitItem() as AgentEvent.Finished
            assertEquals("Cool the burn under running water.", finished.answer)
            awaitComplete()
        }

        assertEquals(1, bridge.appended.size)
        assertEquals("search_knowledge_base", bridge.appended[0].second)
        assertTrue(bridge.appended[0].third.contains("Cool the burn"))
    }

    @Test
    fun `agent reports model unavailable when no model is loaded`() = runTest {
        val bridge = FakeBridge(emptyList(), loaded = false)
        val agent = ChatAgent(bridge, registry)
        agent.run("hello").test {
            assertTrue(awaitItem() is AgentEvent.ModelUnavailable)
            awaitComplete()
        }
    }

    @Test
    fun `agent holds session lock across turn so unload cannot interleave`() = runBlocking {
        val inTurn = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val bridge = FakeBridge(
            turns = listOf(
                FakeBridge.Turn(
                    tokens = listOf("Answer."),
                    parsed = LlamaBridge.ParsedTurn("Answer.", emptyList()),
                ),
            ),
            onStreamStart = {
                inTurn.complete(Unit)
                allowFinish.await()
            },
        )
        val agent = ChatAgent(bridge, registry)

        val turnJob = launch(Dispatchers.Default) { agent.run("hi").toList() }
        inTurn.await()

        val unloadJob = launch(Dispatchers.Default) { bridge.simulateUnload() }
        delay(100)
        // unload must not have run while the agent turn is mid-flight
        assertTrue("unload interleaved mid-turn: ${bridge.events}", "unload" !in bridge.events)

        allowFinish.complete(Unit)
        withTimeout(5_000) {
            turnJob.join()
            unloadJob.join()
        }
        assertEquals("unload", bridge.events.last())
    }
}
