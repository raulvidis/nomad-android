package com.nomad.android.data.ai

import javax.inject.Inject

/**
 * Thin seam over the [LlamaBridge] singleton so the agent loop can be driven by a
 * fake in unit tests. Mirrors exactly the bridge methods [ChatAgent] needs; the
 * default implementation delegates straight through.
 */
interface LlamaBridgeHandle {
    suspend fun <T> withSession(block: suspend () -> T): T
    suspend fun isModelLoaded(): Boolean
    suspend fun resetConversation()
    suspend fun setSystemPrompt(prompt: String)
    suspend fun submitTurn(prompt: String, attachmentsJson: String, toolsJson: String): Result<Unit>
    suspend fun streamTokens(onChunk: suspend (String) -> Unit): Result<Unit>
    suspend fun finishTurnAndParse(): LlamaBridge.ParsedTurn
    suspend fun appendToolResult(callId: String, name: String, content: String)
}

class DefaultLlamaBridgeHandle @Inject constructor() : LlamaBridgeHandle {
    override suspend fun <T> withSession(block: suspend () -> T): T = LlamaBridge.withSession(block)
    override suspend fun isModelLoaded(): Boolean = LlamaBridge.isModelLoaded()
    override suspend fun resetConversation() = LlamaBridge.resetConversation()
    override suspend fun setSystemPrompt(prompt: String) = LlamaBridge.setSystemPrompt(prompt)
    override suspend fun submitTurn(prompt: String, attachmentsJson: String, toolsJson: String) =
        LlamaBridge.submitTurn(prompt, attachmentsJson, toolsJson)
    override suspend fun streamTokens(onChunk: suspend (String) -> Unit) =
        LlamaBridge.streamTokens(onChunk)
    override suspend fun finishTurnAndParse(): LlamaBridge.ParsedTurn = LlamaBridge.finishTurnAndParse()
    override suspend fun appendToolResult(callId: String, name: String, content: String) =
        LlamaBridge.appendToolResult(callId, name, content)
}
