package br.com.projetoia.app.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import br.com.projetoia.app.R
import br.com.projetoia.app.data.ai.ConnectionService
import br.com.projetoia.app.data.ai.ProviderCatalogManager
import br.com.projetoia.app.data.ai.conversationalCatalog
import br.com.projetoia.app.data.ai.mergeProviderCatalog
import br.com.projetoia.app.data.ai.routingFailureCode
import br.com.projetoia.app.data.ai.saveConnection
import br.com.projetoia.app.data.ai.tools.local.ASK_USER_TOOL_NAME
import br.com.projetoia.app.data.ai.tools.local.VAULT_API_KEY_TOOL_NAME
import br.com.projetoia.app.data.ai.tools.local.resolveConnectionService
import br.com.projetoia.app.data.ai.applyChatTrustChoice
import br.com.projetoia.app.data.ai.hasChatTrust
import br.com.projetoia.app.data.ai.trustCheckboxOnKeyChange
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.utils.openUrl
import org.koin.compose.koinInject
import br.com.projetoia.app.data.model.Assistant
import br.com.projetoia.app.ui.components.message.tools.DefaultToolPreview
import br.com.projetoia.app.ui.components.message.tools.ToolUIContext
import br.com.projetoia.app.ui.components.message.tools.ToolUIRegistry
import br.com.projetoia.app.ui.components.richtext.ZoomableAsyncImage
import br.com.projetoia.app.ui.components.ui.ChainOfThoughtScope
import br.com.projetoia.app.ui.modifier.shimmer
import br.com.projetoia.app.utils.JsonInstant
import me.rerere.ui.components.DotLoading
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

@Composable
fun ChainOfThoughtScope.ChatMessageServerToolStep(tool: UIMessagePart.ServerTool) {
    val loading = !tool.isFinished
    ChainOfThoughtStep(
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.Tools,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = LocalContentColor.current.copy(alpha = 0.7f),
                )
            }
        },
        label = {
            Text(
                text = stringResource(R.string.chat_message_tool_call_generic, tool.toolName),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@Composable
fun ChainOfThoughtScope.ChatMessageToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean = false,
    assistant: Assistant? = null,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
) {
    // ask_user 是交互式问答流程, 不走注册式渲染框架
    if (tool.toolName == ASK_USER_TOOL_NAME) {
        AskUserToolStep(tool = tool, loading = loading, onToolAnswer = onToolAnswer)
        return
    }
    if (tool.toolName == VAULT_API_KEY_TOOL_NAME) {
        ApiKeyVaultToolStep(tool = tool, loading = loading, onToolAnswer = onToolAnswer)
        return
    }

    val renderer = remember(tool.toolName) { ToolUIRegistry.resolve(tool.toolName) }
    val outputJson = remember(tool) {
        if (tool.isExecuted) {
            runCatching {
                JsonInstant.parseToJsonElement(
                    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                )
            }.getOrNull()
        } else {
            null
        }
    }
    // 输出不是 JSON (例如超长被截断后只剩文本预览) 时, 定制渲染器读不到任何字段, 详情改用默认渲染展示原文
    val outputUnparsable = tool.isExecuted && outputJson == null
    val context = remember(tool, loading, assistant) {
        ToolUIContext(
            tool = tool,
            arguments = tool.inputAsJson(),
            content = if (tool.isExecuted) outputJson ?: JsonObject(emptyMap()) else null,
            loading = loading,
            assistant = assistant,
        )
    }

    var showResult by remember { mutableStateOf(false) }
    var showDenyDialog by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(true) }
    val isPending = tool.isPending
    val isDenied = tool.approvalState is ToolApprovalState.Denied
    val images = tool.output.filterIsInstance<UIMessagePart.Image>()
    val duration = rememberToolDuration(tool, loading)

    // 摘要由注册的渲染器决定; 图片输出、待审批操作与拒绝原因为所有工具通用
    val hasExtraContent = renderer.hasSummary(context) || (isPending && onToolApproval != null) || isDenied || images.isNotEmpty()

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        icon = {
            if (loading) {
                DotLoading(
                    size = 10.dp
                )
            } else {
                Icon(
                    imageVector = renderer.icon(context),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = LocalContentColor.current.copy(alpha = 0.7f)
                )
            }
        },
        label = {
            Text(
                text = renderer.title(context),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        extra = if (duration != null && duration >= 100.milliseconds) {
            {
                Text(
                    text = duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
        } else {
            null
        },
        onClick = { showResult = true },
        content = if (hasExtraContent) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    renderer.Summary(context)
                    if (isPending && onToolApproval != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = { onToolApproval(tool.toolCallId, true, "") },
                                modifier = Modifier.weight(1f),
                                shape = CircleShape,
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Tick01,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = stringResource(R.string.chat_message_tool_approve),
                                    modifier = Modifier.padding(start = 6.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FilledTonalButton(
                                onClick = { showDenyDialog = true },
                                shape = CircleShape,
                            ) {
                                Text(
                                    text = stringResource(R.string.chat_message_tool_deny),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    if (images.isNotEmpty()) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.wrapContentWidth(),
                        ) {
                            items(images) { image ->
                                ZoomableAsyncImage(
                                    model = image.url,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .height(64.dp)
                                        .wrapContentWidth(),
                                )
                            }
                        }
                    }
                    if (isDenied) {
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        Text(
                            text = stringResource(R.string.chat_message_tool_denied) +
                                if (reason.isNotBlank()) ": $reason" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        } else {
            null
        },
    )

    if (showDenyDialog && onToolApproval != null) {
        ToolDenyReasonDialog(
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(tool.toolCallId, false, reason)
            }
        )
    }

    if (showResult) {
        ModalBottomSheet(
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
            ),
            onDismissRequest = { showResult = false },
            content = {
                if (outputUnparsable) {
                    DefaultToolPreview(context = context)
                } else {
                    renderer.Preview(
                        context = context,
                        onDismissRequest = { showResult = false },
                    )
                }
            },
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        )
    }
}

/**
 * 工具执行耗时；执行中随时间刷新，没有计时（拒绝、问答、旧消息）时为 null
 */
@Composable
private fun rememberToolDuration(tool: UIMessagePart.Tool, loading: Boolean): Duration? {
    val startedAt = tool.startedAt
    val finishedAt = tool.finishedAt
    val running = loading && startedAt != null && finishedAt == null
    val now by produceState(Clock.System.now(), running) {
        while (running) {
            value = Clock.System.now()
            delay(100)
        }
    }
    return when {
        startedAt == null -> null
        finishedAt != null -> finishedAt - startedAt
        running -> now - startedAt
        else -> null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainOfThoughtScope.AskUserToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)?,
) {
    val isPending = tool.isPending
    val isAnswered = tool.approvalState is ToolApprovalState.Answered
    val arguments = tool.inputAsJson()

    // Parse questions from arguments
    val questions = remember(arguments) {
        runCatching {
            arguments.jsonObject["questions"]?.jsonArray?.map { q ->
                val obj = q.jsonObject
                AskUserQuestion(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    question = obj["question"]?.jsonPrimitive?.contentOrNull ?: "",
                    options = obj["options"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    selectionType = obj["selection_type"]?.jsonPrimitive?.contentOrNull ?: "text"
                )
            } ?: emptyList()
        }.getOrElse { emptyList() }
    }

    // Track answers for text/single questions
    val answers = remember { mutableStateMapOf<String, String>() }
    // Track selected options for multi questions
    val multiAnswers = remember { mutableStateMapOf<String, Set<String>>() }

    val firstQuestion = questions.firstOrNull()?.question ?: "..."

    var expanded by remember { mutableStateOf(true) }

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.BubbleChatQuestion,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = LocalContentColor.current.copy(alpha = 0.7f)
                )
            }
        },
        label = {
            Text(
                text = if (questions.size <= 1) firstQuestion else stringResource(
                    R.string.chat_message_tool_ask_questions,
                    questions.size
                ),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                questions.forEach { q ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = q.question,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (isPending && onToolAnswer != null) {
                            if (q.options.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    q.options.forEach { option ->
                                        val selectedOptions = multiAnswers[q.id] ?: emptySet()
                                        FilterChip(
                                            selected = if (q.selectionType == "multi") {
                                                option in selectedOptions
                                            } else {
                                                answers[q.id] == option
                                            },
                                            onClick = {
                                                if (q.selectionType == "multi") {
                                                    multiAnswers[q.id] = if (option in selectedOptions) {
                                                        selectedOptions - option
                                                    } else {
                                                        selectedOptions + option
                                                    }
                                                } else {
                                                    answers[q.id] = option
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = option,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            },
                                            elevation = null,
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = answers[q.id] ?: "",
                                onValueChange = { answers[q.id] = it },
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = MaterialTheme.typography.bodySmall,
                                singleLine = false,
                                minLines = 1,
                                maxLines = 3,
                            )
                        } else if (isAnswered) {
                            // Show the user's answer
                            val answeredState = tool.approvalState as ToolApprovalState.Answered
                            val answerJson = runCatching {
                                JsonInstant.parseToJsonElement(answeredState.answer)
                            }.getOrNull()
                            val answerText = answerJson?.jsonObject?.get("answers")
                                ?.jsonObject?.get(q.id)?.jsonPrimitive?.contentOrNull
                                ?: answeredState.answer
                            Text(
                                text = answerText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                // Submit button
                if (isPending && onToolAnswer != null) {
                    FilledTonalButton(
                        onClick = {
                            val answerPayload = buildJsonObject {
                                put("answers", buildJsonObject {
                                    questions.forEach { q ->
                                        when (q.selectionType) {
                                            "multi" -> put(q.id, JsonPrimitive(
                                                (multiAnswers[q.id].orEmpty().toList() +
                                                    listOfNotNull(answers[q.id]?.takeIf { it.isNotBlank() }))
                                                    .joinToString(", ")
                                            ))
                                            else -> put(q.id, JsonPrimitive(answers[q.id] ?: ""))
                                        }
                                    }
                                })
                            }
                            onToolAnswer(tool.toolCallId, answerPayload.toString())
                        },
                        enabled = questions.all { q ->
                            when (q.selectionType) {
                                "multi" -> !multiAnswers[q.id].isNullOrEmpty() || !answers[q.id].isNullOrBlank()
                                else -> !answers[q.id].isNullOrBlank()
                            }
                        },
                        modifier = Modifier.align(Alignment.End),
                        shape = CircleShape,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.chat_message_tool_submit),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        },
    )
}

private data class AskUserQuestion(
    val id: String,
    val question: String,
    val options: List<String>,
    val selectionType: String = "text", // "text" | "single" | "multi"
)

private val QUICK_VAULT_SERVICES = listOf(
    ConnectionService.GOOGLE,
    ConnectionService.NVIDIA,
    ConnectionService.GROQ,
    ConnectionService.OPENROUTER,
    ConnectionService.DEEPSEEK,
    ConnectionService.CEREBRAS,
    ConnectionService.MISTRAL,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainOfThoughtScope.ApiKeyVaultToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)?,
) {
    val store = koinInject<SettingsStore>()
    val providerManager = koinInject<ProviderManager>()
    val catalogManager = koinInject<ProviderCatalogManager>()
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    val isPending = tool.isPending
    val isAnswered = tool.approvalState is ToolApprovalState.Answered
    val arguments = tool.inputAsJson()
    val requestedProvider = remember(arguments) {
        runCatching { arguments.jsonObject["provider"]?.jsonPrimitive?.contentOrNull }.getOrNull()
    }
    val reasonText = remember(arguments) {
        runCatching { arguments.jsonObject["reason"]?.jsonPrimitive?.contentOrNull }.getOrNull()
    }
    val initialService = remember(requestedProvider) {
        resolveConnectionService(requestedProvider) ?: ConnectionService.NVIDIA
    }

    var selectedService by remember(tool.toolCallId, initialService) { mutableStateOf(initialService) }
    var apiKey by remember(tool.toolCallId) { mutableStateOf("") }
    // One explicit trust confirmation when saving a key in the vault. The
    // checkbox reflects the saved key's current trust once the typed key
    // matches it, so re-saving the same key never revokes trust silently;
    // a different key starts unchecked (see trustCheckboxOnKeyChange).
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    fun savedTrust(service: ConnectionService): Pair<String?, Boolean> {
        val existing = settings.providers.firstOrNull { service.matches(it) } as? ProviderSetting.ApiKey
        return existing?.apiKey to (existing != null && settings.hasChatTrust(existing))
    }
    var trustChat by remember(tool.toolCallId) { mutableStateOf(false) }
    var busy by remember(tool.toolCallId) { mutableStateOf(false) }
    var errorMsg by remember(tool.toolCallId) { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(true) }

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        icon = {
            if (loading || busy) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.Key01,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
        label = {
            Text(
                text = stringResource(R.string.ren_vault_card_title, selectedService.title),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = reasonText?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.ren_vault_card_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (isPending && onToolAnswer != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val choices = remember(initialService) {
                                    (listOf(initialService) + QUICK_VAULT_SERVICES).distinct()
                                }
                                choices.forEach { service ->
                                    FilterChip(
                                        selected = selectedService == service,
                                        enabled = !busy,
                                        onClick = {
                                            selectedService = service
                                            val (savedKey, currentlyTrusted) = savedTrust(service)
                                            trustChat = trustCheckboxOnKeyChange(savedKey, apiKey, currentlyTrusted)
                                            errorMsg = null
                                        },
                                        label = {
                                            Text(service.title, style = MaterialTheme.typography.labelSmall)
                                        },
                                        elevation = null,
                                    )
                                }
                            }

                            OutlinedTextField(
                                value = apiKey,
                                onValueChange = {
                                    apiKey = it
                                    val (savedKey, currentlyTrusted) = savedTrust(selectedService)
                                    trustChat = trustCheckboxOnKeyChange(savedKey, it, currentlyTrusted)
                                    errorMsg = null
                                },
                                enabled = !busy,
                                label = { Text(stringResource(R.string.projeto_connection_key)) },
                                placeholder = { Text(stringResource(R.string.ren_vault_key_placeholder)) },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Text(
                                text = stringResource(R.string.ren_vault_zero_exposure_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Checkbox(
                                    checked = trustChat,
                                    enabled = !busy,
                                    onCheckedChange = { trustChat = it },
                                )
                                Text(
                                    text = stringResource(R.string.ren_trust_chat_checkbox),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            errorMsg?.let { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { context.openUrl(selectedService.keyUrl) },
                                ) {
                                    Text(stringResource(R.string.projeto_connection_get_key))
                                }
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        apiKey = ""
                                        val cancelledJson = buildJsonObject {
                                            put("saved", false)
                                            put("cancelled", true)
                                            put("provider", selectedService.title)
                                            put("secret_exposed_to_ai", false)
                                        }.toString()
                                        onToolAnswer(tool.toolCallId, cancelledJson)
                                    },
                                ) {
                                    Text(stringResource(R.string.cancel))
                                }
                                Button(
                                    enabled = !busy && apiKey.isNotBlank(),
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val secretInput = apiKey
                                        scope.launch {
                                            busy = true
                                            errorMsg = null
                                            try {
                                                val currentSettings = store.awaitLoaded()
                                                val existing = currentSettings.providers
                                                    .firstOrNull { selectedService.matches(it) } as? ProviderSetting.ApiKey
                                                val configured = selectedService.configure(secretInput, existing)
                                                val listed = providerManager.getProviderByType(configured).listModels(configured)
                                                val compatible = conversationalCatalog(listed)
                                                val extras = configured.models.filter { it.modelId == "openrouter/free" }
                                                var savedProviderId: kotlin.uuid.Uuid? = null
                                                store.update { latest ->
                                                    var next = latest.saveConnection(selectedService, secretInput, listed + extras)
                                                    val saved = next.providers.first { selectedService.matches(it) }
                                                    savedProviderId = saved.id
                                                    next = next.mergeProviderCatalog(saved, listed, System.currentTimeMillis())
                                                    next = next.applyChatTrustChoice(
                                                        provider = saved,
                                                        savedKey = existing?.apiKey,
                                                        typedKey = secretInput,
                                                        currentlyTrusted = existing != null &&
                                                            currentSettings.hasChatTrust(existing),
                                                        trustChecked = trustChat,
                                                    )
                                                    next
                                                }
                                                apiKey = ""
                                                val probeStarted = true
                                                if (probeStarted) {
                                                    savedProviderId?.let { catalogManager.start(force = true, providerId = it) }
                                                }
                                                val redactedPayload = buildJsonObject {
                                                    put("saved", true)
                                                    put("provider", selectedService.title)
                                                    put("encrypted_in_android_keystore", true)
                                                    put("secret_exposed_to_ai", false)
                                                    put("models_discovered", compatible.size)
                                                    put("auto_probe_started", probeStarted)
                                                    put("chat_trusted", trustChat)
                                                    putJsonArray("sample_models") {
                                                        compatible.take(12).forEach { add(JsonPrimitive(it.modelId)) }
                                                    }
                                                }.toString()
                                                onToolAnswer(tool.toolCallId, redactedPayload)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                errorMsg = resources.getString(
                                                    when {
                                                        failure is IllegalArgumentException -> R.string.projeto_connection_invalid_key
                                                        routingFailureCode(failure) in listOf(401, 403) -> R.string.projeto_connection_auth_error
                                                        routingFailureCode(failure) == 429 -> R.string.projeto_connection_quota_error
                                                        else -> R.string.projeto_connection_network_error
                                                    }
                                                )
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                ) {
                                    if (busy) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Text(
                                            text = stringResource(R.string.ren_vault_save_button),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (isAnswered) {
                    val answeredState = tool.approvalState as ToolApprovalState.Answered
                    val parsed = remember(answeredState.answer) {
                        runCatching { JsonInstant.parseToJsonElement(answeredState.answer).jsonObject }.getOrNull()
                    }
                    val saved = parsed?.get("saved")?.jsonPrimitive?.booleanOrNull == true
                    val providerLabel = parsed?.get("provider")?.jsonPrimitive?.contentOrNull ?: selectedService.title
                    val discovered = parsed?.get("models_discovered")?.jsonPrimitive?.intOrNull ?: 0
                    Text(
                        text = if (saved) {
                            stringResource(R.string.ren_vault_saved_summary, providerLabel, discovered)
                        } else {
                            stringResource(R.string.ren_vault_cancelled_summary)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

@Composable
private fun ToolDenyReasonDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var reason by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.chat_message_tool_deny_dialog_title))
        },
        text = {
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it },
                label = { Text(stringResource(R.string.chat_message_tool_deny_dialog_hint)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(reason) }) {
                Text(stringResource(R.string.chat_message_tool_deny))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}
