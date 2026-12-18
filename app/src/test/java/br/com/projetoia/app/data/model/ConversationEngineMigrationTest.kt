package br.com.projetoia.app.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import br.com.projetoia.app.data.ai.programmingClaudeCodeEnabled
import br.com.projetoia.app.data.ai.programmingOpenCodeEnabled
import br.com.projetoia.app.data.ai.withProgrammingEngine
import br.com.projetoia.app.data.ai.ProgrammingEngine
import br.com.projetoia.app.data.ai.voiceModeAllowed
import kotlin.uuid.Uuid

class ConversationEngineMigrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `configs saved by alpha15 keep their engine and default to no OpenCode`() {
        val stored = """{"workspaceId":"${Uuid.random()}","programmingMode":true,"programmingClaudeCode":true}"""
        val config = json.decodeFromString(ConversationConfig.serializer(), stored)
        assertTrue(config.programmingClaudeCode)
        assertFalse(config.programmingOpenCode)
    }

    @Test
    fun `choosing an engine turns the other one off`() {
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = emptyList(),
            config = ConversationConfig(workspaceId = Uuid.random(), programmingMode = true, programmingClaudeCode = true),
        )
        val openCode = conversation.withProgrammingEngine(ProgrammingEngine.OPENCODE)
        assertTrue(openCode.programmingOpenCodeEnabled)
        assertFalse(openCode.programmingClaudeCodeEnabled)
        val claude = openCode.withProgrammingEngine(ProgrammingEngine.CLAUDE_CODE)
        assertTrue(claude.programmingClaudeCodeEnabled)
        assertFalse(claude.programmingOpenCodeEnabled)
        val native = claude.withProgrammingEngine(ProgrammingEngine.NATIVE)
        assertFalse(native.programmingClaudeCodeEnabled || native.programmingOpenCodeEnabled)
    }

    @Test
    fun `voice mode is available in normal chats and in programming only with OpenCode`() {
        val plain = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        assertTrue(plain.voiceModeAllowed)
        val project = plain.copy(config = ConversationConfig(workspaceId = Uuid.random(), programmingMode = true))
        assertFalse(project.voiceModeAllowed)
        assertFalse(project.withProgrammingEngine(ProgrammingEngine.CLAUDE_CODE).voiceModeAllowed)
        assertTrue(project.withProgrammingEngine(ProgrammingEngine.OPENCODE).voiceModeAllowed)
    }
}
