package br.com.projetoia.app.emulator

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import br.com.projetoia.app.RouteActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Scripted exploratory session: Muse "uses" the app on the emulator and
 * leaves readable evidence per screen — numbered screenshot + visible-text
 * dump — so each CI run can be reconstructed and reported to Renan as what
 * was SEEN, not only pass/fail. Best-effort navigation: a screen that cannot
 * be reached is recorded as such in its dump, never hidden, and does not
 * abort the rest of the session. Assertions live in RenEmulatorSmokeTest.
 *
 * Artifacts (pulled by the CI job into emulator-evidencia/):
 *   01-abertura, 02-seletor-modelo, 03-menu, 04-provedores-ou-config,
 *   05-conversa-antes, 06-apos-primeira-mensagem, 07-apos-segunda-mensagem
 * each as .png + .txt (visible texts, one per line).
 */
@RunWith(AndroidJUnit4::class)
class RenExploratorySessionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<RouteActivity>()

    private val device: UiDevice
        get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun exploratorySession() {
        step("01-abertura") {
            composeRule.waitUntil(timeoutMillis = 60_000) {
                composeRule.onAllNodes(hasTestTag("chat_input"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }

        step("02-seletor-modelo") {
            runCatching {
                composeRule.onNodeWithTag("model_selector_button").performClick()
                composeRule.waitForIdle()
            }.onFailure { note("seletor de modelo não clicável: ${it.message}") }
            Thread.sleep(1_500)
        }
        back()

        step("03-menu") {
            clickContentDescription("Conversas", "Conversations")
            Thread.sleep(1_500)
        }

        step("04-provedores-ou-config") {
            // In the drawer, Settings is an icon with contentDescription.
            if (!clickContentDescription("Configurações", "Settings") &&
                !clickTextContaining("Provedores")
            ) {
                note("nenhum item Configurações/Provedores alcançável no menu")
            }
            Thread.sleep(1_500)
            clickTextContaining("Provedores")
            Thread.sleep(1_500)
        }
        backToChat()

        step("05-conversa-antes") {
            composeRule.waitUntil(timeoutMillis = 30_000) {
                composeRule.onAllNodes(hasTestTag("chat_input"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }

        step("06-apos-primeira-mensagem") {
            send("Oi, responda só: pronto")
            awaitSettled()
        }

        step("07-apos-segunda-mensagem") {
            send("E agora, qual modelo você é?")
            awaitSettled()
        }
    }

    // -- evidence ------------------------------------------------------------

    private var pendingNotes = mutableListOf<String>()

    private fun note(text: String) {
        pendingNotes += text
        Log.i(TAG, text)
    }

    private fun step(name: String, block: () -> Unit) {
        pendingNotes = mutableListOf()
        runCatching(block).onFailure {
            note("PASSO FALHOU: ${it.javaClass.simpleName}: ${it.message}")
        }
        runCatching { composeRule.waitForIdle() }
        Thread.sleep(800)
        val dir = evidenceDir()
        runCatching {
            val bitmap: Bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
            FileOutputStream(File(dir, "$name.png")).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
        }.onFailure { note("screenshot falhou: ${it.message}") }
        val dump = buildString {
            appendLine("== $name ==")
            pendingNotes.forEach { appendLine("NOTA: $it") }
            appendLine("-- textos visíveis --")
            allTexts().forEach { appendLine(it) }
            appendLine("-- descrições de ícones/botões --")
            contentDescriptions().forEach { appendLine("[$it]") }
        }
        File(dir, "$name.txt").writeText(dump)
        Log.i(TAG, dump)
    }

    private fun evidenceDir(): File {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
            .getExternalFilesDir(null) ?: File("/data/local/tmp")
        return File(base, "emulator-evidencia").apply { mkdirs() }
    }

    private fun allTexts(): List<String> =
        composeRule.onAllNodes(hasText("", substring = true))
            .fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text)
                    ?.map { it.text } ?: emptyList()
            }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun contentDescriptions(): List<String> =
        composeRule.onAllNodes(hasContentDescription("", substring = true))
            .fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()
            }
            .distinct()

    // -- navigation ----------------------------------------------------------

    private fun clickTextContaining(fragment: String): Boolean {
        val nodes = composeRule.onAllNodes(hasText(fragment, substring = true))
            .fetchSemanticsNodes()
        if (nodes.isEmpty()) return false
        return runCatching {
            composeRule.onAllNodes(hasText(fragment, substring = true))[0].performClick()
            composeRule.waitForIdle()
            true
        }.getOrDefault(false)
    }

    private fun clickContentDescription(vararg descriptions: String): Boolean {
        for (description in descriptions) {
            val nodes = composeRule.onAllNodes(hasContentDescription(description))
                .fetchSemanticsNodes()
            if (nodes.isNotEmpty()) {
                val ok = runCatching {
                    composeRule.onAllNodes(hasContentDescription(description))[0]
                        .performClick()
                    composeRule.waitForIdle()
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
        }
        note("ícone ${descriptions.joinToString("/")} não encontrado")
        return false
    }

    private fun back() {
        runCatching { device.pressBack() }
        Thread.sleep(800)
    }

    /** Back only while chat is not visible; never exits the app. */
    private fun backToChat() {
        repeat(4) {
            val inChat = composeRule.onAllNodes(hasTestTag("chat_input"))
                .fetchSemanticsNodes().isNotEmpty()
            if (inChat) return
            back()
        }
    }

    private fun send(message: String) {
        composeRule.onNodeWithTag("chat_input").performClick()
        composeRule.onNodeWithTag("chat_input").performTextInput(message)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_send_button").performClick()
    }

    /** Waits until visible texts stop changing (response done or error shown). */
    private fun awaitSettled(timeoutMs: Long = 150_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: List<String> = emptyList()
        var stableSince = 0L
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(1_000)
            val texts = allTexts()
            val generating = contentDescriptions().any { it == "Parar" || it == "Stop" }
            if (texts == last && texts.isNotEmpty() && !generating) {
                if (stableSince == 0L) stableSince = System.currentTimeMillis()
                if (System.currentTimeMillis() - stableSince >= 6_000) {
                    val joined = texts.joinToString("\n")
                    note(
                        when {
                            listOf("demoraram demais", "limite de uso", "erro do servidor",
                                "responderam vazio", "sem créditos")
                                .any { joined.contains(it, true) } -> "desfecho: ERRO NOMEADO na tela"
                            listOf("Falha ao gerar a resposta", "Message generation failed",
                                "Nenhum modelo disponível conseguiu responder agora")
                                .any { joined.contains(it, true) } -> "desfecho: ERRO GENÉRICO na tela"
                            else -> "desfecho: tela estabilizou (ver textos acima)"
                        }
                    )
                    return
                }
            } else {
                stableSince = 0L
                last = texts
            }
        }
        note("tela não estabilizou em ${timeoutMs / 1000}s (geração travada ou streaming longo)")
    }

    private companion object {
        const val TAG = "RenExploratory"
    }
}
