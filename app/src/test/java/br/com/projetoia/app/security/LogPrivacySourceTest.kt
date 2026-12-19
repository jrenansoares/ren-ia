package br.com.projetoia.app.security

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression guard: these paths handled prompts, document text, server error bodies or provider payloads
 * and wrote them to logcat/System.err. Gradle runs unit tests from the module directory (app/).
 */
class LogPrivacySourceTest {
    private fun source(path: String): String {
        val file = listOf(File(path), File("app", path), File("..", path)).first { it.isFile }
        return file.readText()
    }

    private fun assertAbsent(path: String, vararg patterns: Regex) {
        val text = source(path)
        patterns.forEach { pattern ->
            assertTrue("$path still matches ${pattern.pattern}", pattern.find(text) == null)
        }
    }

    @Test
    fun `ocr result text is never logged`() = assertAbsent(
        "src/main/java/br/com/projetoia/app/data/ai/transformers/OcrTransformer.kt",
        Regex("""Log\.[a-z]\([^\n]*\${'$'}content"""),
        Regex("""Log\.[a-z]\([^\n]*part\.url"""),
    )

    @Test
    fun `webdav error bodies and urls are never logged`() = assertAbsent(
        "src/main/java/br/com/projetoia/app/data/sync/webdav/WebDavClient.kt",
        Regex("""Log\.[a-z]\([^\n]*errorBody"""),
        Regex("""Log\.[a-z]\([^\n]*\${'$'}url"""),
    )

    @Test
    fun `provider model listing does not print exceptions`() = assertAbsent(
        "src/main/java/br/com/projetoia/app/ui/pages/setting/SettingProviderDetailPage.kt",
        Regex("""printStackTrace\(\)"""),
        Regex("""println\("loading models"""),
    )

    @Test
    fun `mcp failures log no server messages`() {
        assertAbsent(
            "src/main/java/br/com/projetoia/app/data/ai/mcp/McpOAuthCoordinator.kt",
            Regex("""Log\.[a-z]\([^\n]*\$\{it\.message\}"""),
        )
        assertAbsent(
            "src/main/java/br/com/projetoia/app/data/ai/mcp/McpSessionRegistry.kt",
            Regex("""Log\.[a-z]\([^\n]*\$\{error\.message\}"""),
        )
    }

    @Test
    fun `provider adapters neither print stack traces nor build payload log strings`() {
        val base = "../ai/src/main/java/me/rerere/ai/provider/providers"
        assertAbsent("$base/openai/ChatCompletionsAPI.kt", Regex("""printStackTrace\(\)"""))
        assertAbsent(
            "$base/openai/ResponseAPI.kt",
            Regex("""printStackTrace\(\)"""),
            Regex("""Log\.[a-z]\([^\n]*\${'$'}bodyStr"""),
            Regex("""Log\.[a-z]\([^\n]*\${'$'}data"""),
        )
        assertAbsent("$base/google/InteractionsAPI.kt", Regex("""Log\.[a-z]\([^\n]*encodeToString\(requestBody\)"""), Regex("""\${'$'}bodyRaw"""))
        assertAbsent("$base/claude/ClaudeProvider.kt", Regex("""Log\.i\(TAG, "streamText: \${'$'}it"\)"""))
        assertAbsent("$base/openai/OpenAIProvider.kt", Regex("""Log\.[a-z]\([^\n]*\${'$'}requestBody"""))
    }

    @Test
    fun `chat service does not dump full provider exceptions or stack traces to logs`() = assertAbsent(
        "src/main/java/br/com/projetoia/app/service/ChatService.kt",
        Regex("""Logging\.log\(TAG, "runTurn: \${'$'}e"\)"""),
        Regex("""Logging\.log\(TAG, e\.stackTraceToString\(\)\)"""),
    )
}
