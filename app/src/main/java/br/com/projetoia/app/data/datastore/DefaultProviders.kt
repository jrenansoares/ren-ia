package br.com.projetoia.app.data.datastore

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

val DEFAULT_AUTO_MODEL_ID = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08")
val DEFAULT_STARTER_PROVIDER_ID = Uuid.parse("7f3b9a2e-6d41-4c88-9e12-5a7b8c9d0e11")
val DEFAULT_STARTER_MODEL_ID = Uuid.parse("8e4c0b3f-7e52-4d99-af23-6b8c9d0e1f22")
val DEFAULT_PROVIDERS = listOf(
    ProviderSetting.OpenAI(
        id = DEFAULT_STARTER_PROVIDER_ID,
        name = "Ren Inicial (Sem chave)",
        baseUrl = "https://text.pollinations.ai/openai/v1",
        apiKey = "",
        builtIn = true,
        models = listOf(
            Model(
                id = DEFAULT_STARTER_MODEL_ID,
                modelId = "openai-fast",
                displayName = "Ren Inicial (Gratuita · Pollinations)",
                chatSupported = true,
                abilities = listOf(ModelAbility.TOOL),
                // Opaque keyless alias: context stays unknown, never invented.
            )
        ),
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("1eeea727-9ee5-4cae-93e6-6fb01a4d051e"),
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKey = "",
        builtIn = true,
        models = listOf(
            Model(
                id = DEFAULT_AUTO_MODEL_ID,
                modelId = "openrouter/free",
                displayName = "OpenRouter gratuito",
                abilities = listOf(ModelAbility.TOOL),
                // Opaque alias: context stays unknown, never invented.
            )
        ),
    ),
    ProviderSetting.Google(
        id = Uuid.parse("6ab18148-c138-4394-a46f-1cd8c8ceaa6d"),
        name = "Google AI Studio",
        apiKey = "",
        builtIn = true
    ),
    ProviderSetting.OpenAI(name = "Groq", baseUrl = "https://api.groq.com/openai/v1", apiKey = ""),
    ProviderSetting.OpenAI(name = "NVIDIA NIM", baseUrl = "https://integrate.api.nvidia.com/v1", apiKey = ""),
)
