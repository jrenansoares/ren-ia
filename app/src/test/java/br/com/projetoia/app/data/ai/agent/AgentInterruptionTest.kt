package br.com.projetoia.app.data.ai.agent

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentInterruptionTest {
    @Test fun interruptedCallsAreFinishedWithoutInventingExecutionSuccess() {
        val completed = UIMessagePart.Tool("done", "read", "{}", output = listOf(UIMessagePart.Text("result")))
        val pending = UIMessagePart.Tool("pending", "bash", "{}", approvalState = ToolApprovalState.Pending)
        val stopped = interruptedAgentMessage(UIMessage.assistant("").copy(parts = listOf(completed, pending)))
        assertEquals(completed, stopped.getTools().first())
        assertFalse(stopped.getTools().last().isPending)
        assertTrue(stopped.getTools().last().isExecuted)
        assertTrue(stopped.getTools().last().output.filterIsInstance<UIMessagePart.Text>().single().text.contains("antes de confirmar"))
    }
}
