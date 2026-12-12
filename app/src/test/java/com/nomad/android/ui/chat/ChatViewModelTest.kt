package com.nomad.android.ui.chat

import com.nomad.android.data.Result
import com.nomad.android.data.ai.AIEngine
import com.nomad.android.data.ai.AgentEvent
import com.nomad.android.data.ai.ChatAgent
import com.nomad.android.data.local.entity.ChatMessageEntity
import com.nomad.android.data.repository.ChatRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun createViewModel(
        agentEvents: List<AgentEvent> = listOf(
            AgentEvent.TurnStarted,
            AgentEvent.AnswerDelta("ok"),
            AgentEvent.Finished(thinking = "", answer = "ok"),
        ),
        initialMessages: List<ChatMessageEntity> = emptyList(),
    ): ChatViewModel {
        val repo = mock<ChatRepository>()
        runBlocking {
            whenever(repo.getRecentSessions(any())).thenReturn(flowOf(Result.success(emptyList())))
            whenever(repo.getMessagesBySession(any())).thenReturn(flowOf(Result.success(initialMessages)))
            whenever(repo.insertSession(any())).thenReturn(Result.success(Unit))
            whenever(repo.insertMessage(any())).thenReturn(Result.success(Unit))
            whenever(repo.updateSession(any())).thenReturn(Result.success(Unit))
            whenever(repo.replaceMessagesForSession(any(), any())).thenReturn(Result.success(Unit))
        }
        val agent = mock<ChatAgent>()
        whenever(agent.run(any())).thenReturn(flowOf(*agentEvents.toTypedArray()))
        return ChatViewModel(repo, mock<AIEngine>(), agent)
    }

    @Test
    fun sendMessage_assignsUniqueTransientIdsToConsecutiveUserMessages() = runTest(dispatcher) {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.sendMessage("first")
        advanceUntilIdle()
        vm.sendMessage("second")
        advanceUntilIdle()

        val msgs = vm.uiState.value.data.messages
        val userMsgs = msgs.filter { it.role == "user" }
        assertEquals(2, userMsgs.size)
        assertTrue("user message IDs must be non-zero transient IDs", userMsgs.all { it.id < 0L })
        assertEquals("all message IDs must be unique for LazyColumn keys", msgs.size, msgs.map { it.id }.toSet().size)
    }

    @Test
    fun compactContext_assignsTransientNonZeroIdToSyntheticMessage() = runTest(dispatcher) {
        val initial = (1L..6L).map { idx ->
            ChatMessageEntity(
                id = idx,
                sessionId = "s1",
                role = if (idx % 2 == 1L) "user" else "assistant",
                content = "msg $idx",
                timestamp = idx * 1000L,
            )
        }
        val vm = createViewModel(initialMessages = initial)
        vm.loadSession("s1")
        advanceUntilIdle()

        vm.compactContext()
        advanceUntilIdle()

        val msgs = vm.uiState.value.data.messages
        assertEquals(5, msgs.size)
        val synthetic = msgs[1]
        assertTrue("synthetic message id must be transient (< 0), was ${synthetic.id}", synthetic.id < 0L)
        assertEquals(msgs.size, msgs.map { it.id }.toSet().size)
    }

    @Test
    fun showSessionList_resetsCurrentSessionAndClearErrorDismissesError() = runTest(dispatcher) {
        val vm = createViewModel(
            agentEvents = listOf(AgentEvent.Error("boom"))
        )
        advanceUntilIdle()

        vm.sendMessage("trigger error")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.error?.contains("boom") == true)

        vm.clearError()
        assertNull(vm.uiState.value.error)

        vm.showSessionList()
        assertNull(vm.uiState.value.data.currentSessionId)
        assertTrue(vm.uiState.value.data.messages.isEmpty())
    }
}
