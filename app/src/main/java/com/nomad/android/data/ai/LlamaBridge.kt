package com.nomad.android.data.ai

import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

/**
 * Kotlin facade over the libnomad_llm.so JNI bridge. Single-instance:
 * llama.cpp keeps a global model+context, so all operations are serialized
 * through a coroutine-scoped reentrant [ReentrantSessionLock] (backed by a
 * Kotlin `Mutex`) and paired with `g_engine_mutex` in native code.
 */
object LlamaBridge {

    private const val TAG = "LlamaBridge"

    private val available: Boolean = try {
        System.loadLibrary("nomad_llm")
        nativeInit()
        true
    } catch (e: Throwable) {
        Log.e(TAG, "native library not available", e)
        false
    }

    private val lock = ReentrantSessionLock()
    @Volatile private var loadedPath: String? = null

    val isAvailable: Boolean get() = available

    /**
     * Hold exclusive access to the bridge across a multi-step session (such as
     * a full [ChatAgent] turn) so [unload] / model switches cannot interleave.
     */
    suspend fun <T> withSession(block: suspend () -> T): T = lock.withLock(block)

    /**
     * Returns true if a model is loaded in native memory. When [file] is
     * provided, also verifies that the currently loaded model matches [file].
     */
    suspend fun isLoaded(file: File? = null): Boolean = lock.withFlowSafeLock {
        if (!available) return@withFlowSafeLock false
        val loaded = withContext(Dispatchers.IO) { nativeIsLoaded() }
        loaded && (file == null || loadedPath == file.absolutePath)
    }

    suspend fun isModelLoaded(): Boolean = isLoaded(null)

    /**
     * Validates the file's GGUF header against an architecture check, then
     * hands it to llama_model_load_from_file.
     */
    suspend fun loadModel(file: File, contextSize: Int = 0): Result<Unit> = withContext(Dispatchers.IO) {
        if (!available) {
            return@withContext Result.failure(IllegalStateException(
                "Native library libnomad_llm.so failed to load on this device."))
        }
        if (!file.exists()) {
            return@withContext Result.failure(IllegalStateException("Model file not found: ${file.absolutePath}"))
        }
        if (file.length() < 1024) {
            return@withContext Result.failure(IllegalStateException("Model file is too small to be a valid GGUF."))
        }

        val header = GgufMetadata.read(file)
            ?: return@withContext Result.failure(IllegalStateException(
                "File doesn't parse as a GGUF (magic mismatch or truncated header)."))

        when (val v = GgufMetadata.verdict(header)) {
            is GgufMetadata.Verdict.Reject -> {
                Log.w(TAG, "rejecting ${file.name}: ${v.reason}")
                return@withContext Result.failure(IllegalStateException(v.reason))
            }
            GgufMetadata.Verdict.Ok -> Unit
        }

        lock.withFlowSafeLock {
            val ok = nativeLoadModel(file.absolutePath, contextSize)
            if (!ok) {
                loadedPath = null
                val err = lastError("llama_model_load_from_file returned NULL")
                Result.failure(IllegalStateException(err))
            } else {
                loadedPath = file.absolutePath
                Log.i(TAG, "loaded ${file.name}")
                Result.success(Unit)
            }
        }
    }

    suspend fun unload() {
        lock.withFlowSafeLock {
            if (available) {
                withContext(Dispatchers.IO) { nativeUnloadModel() }
                loadedPath = null
            }
        }
    }

    /** Reset the per-conversation state (clears KV cache and chat history). */
    suspend fun resetConversation() {
        lock.withFlowSafeLock {
            if (available) {
                withContext(Dispatchers.IO) {
                    if (nativeIsLoaded()) nativeResetConversation()
                }
            }
        }
    }

    /**
     * Set (or clear, with the empty string) the system prompt prepended
     * on every conversation render. Persistent across resetConversation
     * — only nativeUnloadModel / shutdown clears it.
     */
    suspend fun setSystemPrompt(prompt: String) {
        lock.withFlowSafeLock {
            if (available) {
                withContext(Dispatchers.IO) { nativeSetSystemPrompt(prompt) }
            }
        }
    }

    /**
     * Submit a user prompt and stream the assistant's response token-by-token.
     * [onChunk] runs in the caller's coroutine context so `flow { emit(...) }`
     * collectors do not violate Flow context invariants.
     */
    suspend fun chat(
        prompt: String,
        onChunk: suspend (String) -> Unit,
    ): Result<Unit> = lock.withFlowSafeLock {
        if (!available) return@withFlowSafeLock Result.failure(IllegalStateException("Native library unavailable"))
        if (!withContext(Dispatchers.IO) { nativeIsLoaded() }) {
            return@withFlowSafeLock Result.failure(IllegalStateException("No model loaded"))
        }
        withAbortOnCancel {
            val submitted = withContext(Dispatchers.IO) { nativeSubmitUserPrompt(prompt) }
            coroutineContext.ensureActive()
            if (!submitted) {
                val err = withContext(Dispatchers.IO) { lastError("Failed to submit prompt") }
                return@withAbortOnCancel Result.failure(IllegalStateException(err))
            }
            while (true) {
                coroutineContext.ensureActive()
                val bytes = withContext(Dispatchers.IO) { nativeNextToken() } ?: break
                coroutineContext.ensureActive()
                if (bytes.isNotEmpty()) onChunk(String(bytes, Charsets.UTF_8))
            }
            Result.success(Unit)
        }
    }

    /**
     * Submit one model iteration in the tool-call flow.
     *
     * - If [prompt] is non-empty: append a user message + an inline
     *   "[attachments: ...]" suffix when [attachmentsJson] describes any.
     * - If [prompt] is empty: skip the user-append and re-render. This
     *   is how we continue after appendToolResult().
     */
    suspend fun submitTurn(
        prompt: String,
        attachmentsJson: String,
        toolsJson: String,
    ): Result<Unit> = lock.withFlowSafeLock {
        if (!available || !withContext(Dispatchers.IO) { nativeIsLoaded() }) {
            return@withFlowSafeLock Result.failure(IllegalStateException("No model loaded"))
        }
        withAbortOnCancel {
            val submitted = withContext(Dispatchers.IO) {
                nativeSubmitTurn(prompt, attachmentsJson, toolsJson)
            }
            coroutineContext.ensureActive()
            if (!submitted) {
                val err = withContext(Dispatchers.IO) { lastError("Failed to submit turn") }
                Result.failure(IllegalStateException(err))
            } else {
                Result.success(Unit)
            }
        }
    }

    /**
     * Stream tokens for the most recent submit. Calls [onChunk] for each
     * decoded UTF-8 chunk; returns when the model emits EOG.
     */
    suspend fun streamTokens(
        onChunk: suspend (String) -> Unit,
    ): Result<Unit> = lock.withFlowSafeLock {
        if (!available || !withContext(Dispatchers.IO) { nativeIsLoaded() }) {
            return@withFlowSafeLock Result.failure(IllegalStateException("No model loaded"))
        }
        withAbortOnCancel {
            while (true) {
                coroutineContext.ensureActive()
                val bytes = withContext(Dispatchers.IO) { nativeNextToken() } ?: break
                coroutineContext.ensureActive()
                if (bytes.isNotEmpty()) onChunk(String(bytes, Charsets.UTF_8))
            }
            Result.success(Unit)
        }
    }

    /** Result of parsing one assistant turn. */
    data class ParsedTurn(
        val content: String,
        val toolCalls: List<ParsedToolCall>,
    )

    data class ParsedToolCall(
        val id: String,
        val name: String,
        val arguments: String,
    )

    /**
     * Parse the just-completed assistant turn into prose content + a list
     * of structured tool calls (possibly empty). Replaces the raw
     * assistant message in the native history with the structured one,
     * so the next [submitTurn] renders it correctly.
     */
    suspend fun finishTurnAndParse(): ParsedTurn = lock.withFlowSafeLock {
        if (!available || !withContext(Dispatchers.IO) { nativeIsLoaded() }) {
            return@withFlowSafeLock ParsedTurn("", emptyList())
        }
        val rawBytes = withContext(Dispatchers.IO) { nativeFinishTurnAndParse() }
        val raw = String(rawBytes, Charsets.UTF_8)
        try {
            val o = JSONObject(raw)
            val content = o.optString("content", "")
            val arr = o.optJSONArray("tool_calls")
            val calls = if (arr == null) emptyList() else List(arr.length()) { i ->
                val c = arr.getJSONObject(i)
                ParsedToolCall(
                    id = c.optString("id", i.toString()),
                    name = c.optString("name", ""),
                    arguments = c.optString("arguments", ""),
                )
            }
            ParsedTurn(content, calls)
        } catch (e: Exception) {
            Log.w(TAG, "finishTurnAndParse: bad JSON from native (${e.message}); raw=$raw")
            ParsedTurn(raw, emptyList())
        }
    }

    /**
     * Append a tool result message to the conversation, to be rendered
     * on the next [submitTurn] call. Safe to call multiple times in a
     * row (one per tool call).
     */
    suspend fun appendToolResult(callId: String, name: String, content: String) {
        lock.withFlowSafeLock {
            if (available) {
                withContext(Dispatchers.IO) {
                    if (nativeIsLoaded()) nativeAppendToolResult(callId, name, content)
                }
            }
        }
    }

    private suspend fun <T> withAbortOnCancel(block: suspend () -> T): T {
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException && available) {
                nativeRequestAbort()
            }
        }
        return try {
            block()
        } catch (e: CancellationException) {
            if (available) {
                nativeRequestAbort()
                withContext(NonCancellable + Dispatchers.IO) {
                    nativeClearStreamingState()
                }
            }
            throw e
        } finally {
            handle?.dispose()
        }
    }

    private fun lastError(fallback: String): String =
        String(nativeGetLastError(), Charsets.UTF_8).ifBlank { fallback }

    // ── Native bindings (implemented in cpp/llama-jni.cpp) ──────────────

    @JvmStatic private external fun nativeInit()
    @JvmStatic private external fun nativeShutdown()
    @JvmStatic private external fun nativeGetLastError(): ByteArray
    @JvmStatic private external fun nativeRequestAbort()
    @JvmStatic private external fun nativeClearStreamingState()
    @JvmStatic private external fun nativeLoadModel(path: String, nCtx: Int): Boolean
    @JvmStatic private external fun nativeUnloadModel()
    @JvmStatic private external fun nativeIsLoaded(): Boolean
    @JvmStatic private external fun nativeSubmitUserPrompt(prompt: String): Boolean
    @JvmStatic private external fun nativeNextToken(): ByteArray?
    @JvmStatic private external fun nativeResetConversation()
    @JvmStatic private external fun nativeSetSystemPrompt(prompt: String)

    // Tool-calling additions (Phase 4 JNI surface).
    @JvmStatic private external fun nativeSubmitTurn(
        prompt: String,
        attachmentsJson: String,
        toolsJson: String,
    ): Boolean
    @JvmStatic private external fun nativeFinishTurnAndParse(): ByteArray
    @JvmStatic private external fun nativeAppendToolResult(
        callId: String,
        name: String,
        content: String,
    )
}
