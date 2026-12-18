package br.com.projetoia.app.data.ai.agent

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal data class AgentDecision(val approved: Boolean, val reason: String = "")

/** Live native decisions must resume stdin, never start another generation or replay a tool. */
class AgentApprovals {
    private data class Key(val conversation: Uuid, val tool: String)
    private val pending = ConcurrentHashMap<Key, CompletableDeferred<AgentDecision>>()
    private val running = ConcurrentHashMap.newKeySet<Uuid>()

    internal fun start(conversation: Uuid) {
        check(running.add(conversation)) { "An agent is already running in this conversation" }
    }
    fun isRunning(conversation: Uuid): Boolean = conversation in running
    internal fun claim(
        conversation: Uuid,
        tool: String
    ): CompletableDeferred<AgentDecision>? = pending.remove(Key(conversation, tool))

    internal fun register(conversation: Uuid, tool: String): CompletableDeferred<AgentDecision> {
        val value = CompletableDeferred<AgentDecision>()
        check(pending.putIfAbsent(Key(conversation, tool), value) == null) { "Duplicate native approval" }
        return value
    }

    fun contains(conversation: Uuid, tool: String): Boolean = pending.containsKey(Key(conversation, tool))

    fun resolve(conversation: Uuid, tool: String, approved: Boolean, reason: String): Boolean =
        pending.remove(Key(conversation, tool))?.complete(AgentDecision(approved, reason)) == true

    internal fun cancel(conversation: Uuid) {
        running.remove(conversation)
        pending.keys.filter { it.conversation == conversation }.forEach {
            pending.remove(it)?.cancel()
        }
    }
}
