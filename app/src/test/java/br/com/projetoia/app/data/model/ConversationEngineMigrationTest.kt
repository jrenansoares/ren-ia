package br.com.projetoia.app.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import br.com.projetoia.app.data.ai.programmingOpenCodeEnabled
import br.com.projetoia.app.data.ai.withProgrammingEngine
import br.com.projetoia.app.data.ai.ProgrammingEngine
import br.com.projetoia.app.data.ai.voiceModeAllowed
import kotlin.uuid.Uuid

class ConversationEngineMigrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `alpha15 Claude Code conversations still decode and fall back to the native agent`() {
        val stored = """{"workspaceId":"${Uuid.random()}","programmingMode":true,"programmingClaudeCode":true,"programmingConsultants":true}"""
        val config = json.decodeFromString(ConversationConfig.serializer(), stored)
        assertFalse(config.programmingOpenCode)
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(), config = config)
        assertFalse(conversation.programmingOpenCodeEnabled)
        // Not OpenCode, so voice stays off in that programming chat, exactly as for the native agent.
        assertFalse(conversation.voiceModeAllowed)
    }

    @Test
    fun `choosing an engine clears the removed Claude Code flags`() {
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = emptyList(),
            config = ConversationConfig(workspaceId = Uuid.random(), programmingMode = true, programmingClaudeCode = true, programmingConsultants = true),
        )
        val openCode = conversation.withProgrammingEngine(ProgrammingEngine.OPENCODE)
        assertTrue(openCode.programmingOpenCodeEnabled)
        assertFalse(openCode.config!!.programmingClaudeCode || openCode.config!!.programmingConsultants)
        val native = openCode.withProgrammingEngine(ProgrammingEngine.NATIVE)
        assertFalse(native.programmingOpenCodeEnabled)
        assertFalse(native.config!!.programmingClaudeCode)
    }

    @Test
    fun `voice mode is available in normal chats and in programming only with OpenCode`() {
        val plain = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        assertTrue(plain.voiceModeAllowed)
        val project = plain.copy(config = ConversationConfig(workspaceId = Uuid.random(), programmingMode = true))
        assertFalse(project.voiceModeAllowed)
        assertFalse(project.withProgrammingEngine(ProgrammingEngine.NATIVE).voiceModeAllowed)
        assertTrue(project.withProgrammingEngine(ProgrammingEngine.OPENCODE).voiceModeAllowed)
    }
}
