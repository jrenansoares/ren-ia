package br.com.projetoia.app.security

import br.com.projetoia.app.data.ai.ModelCheck
import br.com.projetoia.app.data.ai.ModelCheckStatus
import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.grantConsent
import br.com.projetoia.app.data.ai.grantConsentToCredentials
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.ai.modelCheckFingerprint
import br.com.projetoia.app.data.ai.recordModelCheck
import br.com.projetoia.app.data.ai.resolveAuxiliaryRoute
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.sanitizeSharedStreamUri
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AuditSecurityFixesTest {
    @Test
    fun `auxiliary route blocks paid OpenRouter fast model when free router is enabled`() {
        val paid = Model(modelId = "anthropic/claude-sonnet-4.6", chatSupported = true)
        val free = Model(modelId = "qwen/qwen3-coder:free", chatSupported = true, abilities = listOf(ModelAbility.TOOL), pricing = me.rerere.ai.provider.ModelPricing(prompt = "0", completion = "0"))
        val openRouter = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "test-key",
            models = listOf(paid, free),
        )
        val settings = Settings(
            providers = listOf(openRouter),
            fastModelId = paid.id,
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = listOf(free.id),
            ),
        ).recordModelCheck(
            ModelCheck(openRouter.id, free.id, modelCheckFingerprint(openRouter, free), 1L, 1L, ModelCheckStatus.OK, toolsVerified = true)
        )

        val resolved = settings.resolveAuxiliaryRoute(settings.fastModelId, enforceFreePolicy = true)
        assertEquals(free.id, resolved?.second?.id)
    }

    @Test
    fun `auxiliary route returns null instead of spending when no free route is available`() {
        val paid = Model(modelId = "vendor/paid-model", chatSupported = true)
        val openRouter = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "test-key",
            models = listOf(paid),
        )
        val settings = Settings(
            providers = listOf(openRouter),
            fastModelId = paid.id,
            freeRouter = FreeRouterSettings(enabled = true),
        )

        assertNull(settings.resolveAuxiliaryRoute(settings.fastModelId, enforceFreePolicy = true))
    }

    @Test
    fun `auxiliary route preserves explicitly configured model when free router is disabled`() {
        val model = Model(modelId = "vendor/custom", chatSupported = true)
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://example.test/v1",
            apiKey = "test-key",
            models = listOf(model),
        )
        val settings = Settings(
            providers = listOf(provider),
            fastModelId = model.id,
            freeRouter = FreeRouterSettings(enabled = false),
        )

        val resolved = settings.resolveAuxiliaryRoute(settings.fastModelId)
        assertEquals(model.id, resolved?.second?.id)
    }

    @Test
    fun `auxiliary route honors vision requirement and cost acknowledgement`() {
        val textOnly = Model(modelId = "llama-3", chatSupported = true, inputModalities = listOf(Modality.TEXT))
        val vision = Model(modelId = "llama-vision", chatSupported = true, inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://api.groq.com/openai/v1",
            apiKey = "test-key",
            models = listOf(textOnly, vision),
        )
        val settings = Settings(
            providers = listOf(provider),
            ocrModelId = textOnly.id,
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = listOf(textOnly.id, vision.id),
            ),
        ).grantConsent(provider, listOf(vision), setOf(ConsentScope.PROBE, ConsentScope.CHAT))
            .recordModelCheck(
            ModelCheck(provider.id, vision.id, modelCheckFingerprint(provider, vision), 1L, 1L, ModelCheckStatus.OK)
        )

        val resolved = settings.resolveAuxiliaryRoute(settings.ocrModelId, requireVision = true)
        assertEquals(vision.id, resolved?.second?.id)
    }

    @Test
    fun `auxiliary route executes only the consented credential`() {
        val model = Model(modelId = "vendor/model", chatSupported = true, abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://example.test/v1",
            apiKey = "fake-key-one, fake-key-two",
            models = listOf(model),
        )
        val second = provider.resolvedCredentials()[1]
        val settings = Settings(
            providers = listOf(provider),
            fastModelId = model.id,
            freeRouter = FreeRouterSettings(enabled = true),
        ).grantConsentToCredentials(provider, setOf(second.credentialId), listOf(model), setOf(ConsentScope.CHAT))
        val resolved = settings.resolveAuxiliaryRoute(settings.fastModelId, enforceFreePolicy = true, requireTools = true)
        assertEquals("fake-key-two", (resolved?.first as ProviderSetting.OpenAI).apiKey)
    }

    @Test
    fun `sanitizeSharedStreamUri rejects file URIs and internal documents or private fileprovider paths`() {
        val pkg = "br.com.projetoia.app"
        assertNull(sanitizeSharedStreamUri("file:///data/data/$pkg/files/datastore/settings.preferences_pb", pkg))
        assertNull(sanitizeSharedStreamUri("https://example.com/evil.png", pkg))
        assertNull(sanitizeSharedStreamUri("content://$pkg.documents/document/ws/secret", pkg))
        assertNull(sanitizeSharedStreamUri("content://$pkg.fileprovider/upload/private.pdf", pkg))
        assertEquals(
            "content://$pkg.fileprovider/cache/shortcut_camera_image.jpg",
            sanitizeSharedStreamUri("content://$pkg.fileprovider/cache/shortcut_camera_image.jpg", pkg),
        )
        assertEquals(
            "content://com.android.providers.media.documents/document/image%3A42",
            sanitizeSharedStreamUri("content://com.android.providers.media.documents/document/image%3A42", pkg),
        )
    }
}
