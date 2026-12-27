package br.com.projetoia.app.emulator

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import br.com.projetoia.app.RouteActivity
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Emulator smoke tests (GitHub Actions, x86_64). No user key: a fresh install
 * must answer through the keyless starter, or fail with a NAMED reason.
 * Silence and generic banners are failures, by design — that is the exact
 * defect Renan reported on device (first message answers, second dies).
 *
 * Since the modelos-v2 correction (remote 41b9d5f), "Automático" is the
 * first option in the selector sheet and the top shows
 * "Automático · N modelos prontos". [automaticModeIsVisible] requires one
 * of those real surfaces; do not weaken it to green.
 */
@RunWith(AndroidJUnit4::class)
class RenEmulatorSmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<RouteActivity>()

    @Test
    fun appOpensWithoutCrash() {
        waitForChatInput()
        screenshot("01-app-aberto")
    }

    @Test
    fun automaticModeIsVisible() {
        waitForChatInput()
        if (exactText("Automático") || exactText("Automatic") ||
            allTexts().any { it.matches(Regex("""(Automático|Automatic) · \d+ .*""")) }
        ) {
            screenshot("02-automatico-visivel")
            return
        }
        // Open the model selector: Automático must be a clear first option.
        val selector = composeRule.onAllNodes(
            androidx.compose.ui.test.hasTestTag("model_selector_button")
        ).fetchSemanticsNodes()
        if (selector.isNotEmpty()) {
            composeRule.onNodeWithTag("model_selector_button").performClick()
            composeRule.waitForIdle()
            Thread.sleep(1_500)
            if (exactText("Automático") || exactText("Automatic")) {
                screenshot("02-automatico-no-seletor")
                return
            }
        }
        screenshot("02-automatico-AUSENTE")
        fail(
            "DEFEITO (apontado por Renan em 27/12/2026): modo Automático não está " +
                "visível nem como opção clara no seletor de modelo. Textos na tela: " +
                allTexts().take(40).joinToString(" | ")
        )
    }

    @Test
    fun firstAndSecondMessageAnswerOrNamedError() {
        waitForChatInput()
        sendAndAwaitOutcome("Oi, responda só: pronto", "primeira")
        screenshot("03-primeira-mensagem")
        sendAndAwaitOutcome("E agora, qual modelo você é?", "segunda")
        screenshot("04-segunda-mensagem")
    }

    // -- helpers -------------------------------------------------------------

    private fun waitForChatInput() {
        composeRule.waitUntil(timeoutMillis = 60_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("chat_input")
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun allTexts(): List<String> =
        composeRule.onAllNodes(androidx.compose.ui.test.hasText("", substring = true))
            .fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text)
                    ?.map { it.text } ?: emptyList()
            }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun exactText(text: String): Boolean =
        allTexts().any { it.equals(text, ignoreCase = true) }

    private fun contentDescriptions(): List<String> =
        composeRule.onAllNodes(androidx.compose.ui.test.hasContentDescription("", substring = true))
            .fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()
            }

    private fun generating(): Boolean =
        contentDescriptions().any { it == "Parar" || it == "Stop" }

    private fun sendAndAwaitOutcome(message: String, label: String) {
        val baseline = allTexts().toSet()
        composeRule.onNodeWithTag("chat_input").performClick()
        composeRule.onNodeWithTag("chat_input").performTextInput(message)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_send_button").performClick()

        val deadline = System.currentTimeMillis() + 150_000
        var lastNewTexts: List<String> = emptyList()
        var stableSince = 0L
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(1_000)
            val texts = allTexts()
            // Only NEW texts count: a leftover error card from the previous
            // message must never pass this one. Error cards auto-dismiss in
            // ~5s, so classify the moment a new one appears.
            val newJoined = texts.filter { it !in baseline }.joinToString("\n")
            val named = NAMED_ERROR_FRAGMENTS.firstOrNull {
                newJoined.contains(it, ignoreCase = true)
            }
            if (named != null) {
                Log.i(TAG, "DESFECHO $label mensagem: ERRO NOMEADO: $named")
                return
            }
            if (GENERIC_ERROR_FRAGMENTS.any { newJoined.contains(it, true) }) {
                screenshot("falha-$label-generico")
                fail(
                    "DEFEITO: $label mensagem morreu com erro genérico sem motivo " +
                        "nomeado. Textos novos: " +
                        texts.filter { it !in baseline }.take(20).joinToString(" | ")
                )
            }
            val newTexts = texts.filter { it !in baseline && it != message }
                .filterNot { it in CHROME_EXACT }
                .filterNot { text -> STATUS_FRAGMENTS.any { text.contains(it, true) } }
                .filterNot { it.matches(Regex("""[\d.,\s]+(tok/s|ctx|tokens?)?""")) }
                // Top bar "Automático · N modelos prontos": count may change
                // mid-turn; it is chrome, never an answer.
                .filterNot { it.matches(Regex("""(Automático|Automatic) · \d+ .*""")) }
            if (newTexts.isNotEmpty() && newTexts == lastNewTexts && !generating()) {
                if (stableSince == 0L) stableSince = System.currentTimeMillis()
                if (System.currentTimeMillis() - stableSince >= 5_000) {
                    Log.i(TAG, "DESFECHO $label mensagem: RESPOSTA: ${newTexts.first()}")
                    return
                }
            } else {
                stableSince = 0L
                lastNewTexts = newTexts
            }
        }
        screenshot("falha-$label-mensagem")
        fail(
            "DEFEITO: $label mensagem ficou em silêncio por 150s (sem resposta, " +
                "sem erro nomeado). Textos: " + allTexts().take(40).joinToString(" | ")
        )
    }

    private fun screenshot(name: String) {
        runCatching {
            val bitmap: Bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
            val dir = InstrumentationRegistry.getInstrumentation().targetContext
                .getExternalFilesDir(null) ?: return
            val out = File(dir, "emulator-screenshots").apply { mkdirs() }
            FileOutputStream(File(out, "$name.png")).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            Log.i(TAG, "screenshot salvo: $name.png")
        }.onFailure { Log.w(TAG, "screenshot falhou ($name): ${it.message}") }
    }

    private companion object {
        const val TAG = "RenEmulatorSmoke"

        // Reasons the app itself names (FreeModelRouting.exhaustedRoutesMessage
        // + ChatFailureMessage). Presence = the failure explained itself.
        val NAMED_ERROR_FRAGMENTS = listOf(
            "atingiram o limite de uso",
            "demoraram demais para responder",
            "retornaram erro do servidor",
            "conexão com os provedores falhou",
            "responderam vazio",
            "chave dos provedores",
            "sem créditos",
            "hit their limit",
            "rate limit",
        )

        // Generic shrugs that must never be the whole story.
        val GENERIC_ERROR_FRAGMENTS = listOf(
            "Nenhum modelo disponível conseguiu responder agora",
            "Message generation failed",
            "Falha ao gerar a resposta",
        )

        // Exact-match chrome only: substring filtering once discarded a
        // real answer containing "Ren".
        val CHROME_EXACT = setOf(
            "Automático", "Automatic", "Enviar", "Send", "Parar", "Stop",
            "Ren Inicial (Gratuita · Pollinations)",
        )

        // Transient generation status is not an answer.
        val STATUS_FRAGMENTS = listOf(
            "Retrying", "Tentando novamente", "timed out", "tempo esgotado",
            "Connecting", "Conectando", "Thinking", "Pensando",
        )
    }
}
