package br.com.projetoia.app.data.ai.agent

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Clock

/**
 * An external agent turn that ended without finishing (cancelled, app closed, process died): tools that never
 * reported a result are closed with a visible note, and pending approvals become denied, so nothing can be
 * approved later for a process that no longer exists.
 */
internal fun interruptedAgentMessage(message: UIMessage): UIMessage = message.copy(parts = message.parts.map {
    if (it is UIMessagePart.Tool && !it.isExecuted) it.copy(
        output = listOf(
            UIMessagePart.Text("Execução interrompida antes de confirmar o resultado. Confira os arquivos antes de repetir o comando.")
        ),
        approvalState = if (it.isPending) ToolApprovalState.Denied("Execução interrompida") else it.approvalState,
        finishedAt = Clock.System.now(),
    ) else it
})
