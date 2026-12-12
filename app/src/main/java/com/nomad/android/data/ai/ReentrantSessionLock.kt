package com.nomad.android.data.ai

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Coroutine-scoped reentrant lock backed by Kotlin's [Mutex].
 *
 * Allows a multi-step session (such as [ChatAgent.run]) to hold exclusive
 * access to [LlamaBridge] across `resetConversation` -> `submitTurn` ->
 * `streamTokens` -> `finishTurnAndParse` -> `appendToolResult`, while each
 * individual bridge method also acquires the same lock without deadlocking.
 */
internal class ReentrantSessionLock {
    private val mutex = Mutex()
    private val key = object : CoroutineContext.Key<HoldElement> {}

    private class HoldElement(
        override val key: CoroutineContext.Key<HoldElement>,
    ) : AbstractCoroutineContextElement(key)

    /** Acquire the lock reentrantly for this coroutine and any nested calls. */
    suspend fun <T> withLock(block: suspend () -> T): T {
        if (coroutineContext[key] != null) return block()
        return mutex.withLock {
            withContext(HoldElement(key)) { block() }
        }
    }

    /**
     * Acquire the lock without adding a [CoroutineContext.Element]. Use for
     * callbacks that may call `FlowCollector.emit()` (which enforces an exact
     * coroutine-context match via `SafeCollector`).
     */
    suspend fun <T> withFlowSafeLock(block: suspend () -> T): T {
        if (coroutineContext[key] != null) return block()
        return mutex.withLock { block() }
    }
}
