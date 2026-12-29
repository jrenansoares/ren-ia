package br.com.projetoia.app.ui.pages.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ui.toast.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MessageAdd01
import br.com.projetoia.app.R
import br.com.projetoia.app.Screen
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.chatSelectorMode
import br.com.projetoia.app.data.ai.isAutomaticModeSelected
import br.com.projetoia.app.data.ai.keylessNoticePending
import br.com.projetoia.app.data.ai.needsManualCostWarning
import br.com.projetoia.app.data.ai.programmingRoutes
import br.com.projetoia.app.data.ai.voiceModeAllowed
import br.com.projetoia.app.data.ai.withAutomaticChatMode
import br.com.projetoia.app.data.ai.evaluateAutomaticRoutes
import br.com.projetoia.app.data.ai.RouteHardFilterSpec
import br.com.projetoia.app.data.ai.providerFallbackPriority
import br.com.projetoia.app.ui.pages.projeto.ProgrammingModePanel
import br.com.projetoia.app.data.model.isAwaitingToolApproval
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.data.datastore.findProvider
import br.com.projetoia.app.data.files.FilesManager
import br.com.projetoia.app.data.model.Assistant
import br.com.projetoia.app.data.model.Conversation
import br.com.projetoia.app.data.repository.WorkspaceRepository
import br.com.projetoia.app.service.ChatError
import br.com.projetoia.app.ui.components.ai.ChatAttachmentPickerActions
import br.com.projetoia.app.ui.components.ai.ChatInput
import br.com.projetoia.app.ui.components.ai.FilesPicker
import br.com.projetoia.app.ui.components.ai.SearchMode
import br.com.projetoia.app.ui.components.ai.completion.WorkspaceCompletionProvider
import br.com.projetoia.app.ui.components.ai.rememberChatAttachmentPickerActions
import br.com.projetoia.app.ui.context.LocalNavController
import br.com.projetoia.app.ui.context.LocalToaster
import br.com.projetoia.app.ui.context.Navigator
import br.com.projetoia.app.ui.hooks.ChatInputState
import br.com.projetoia.app.ui.hooks.EditStateContent
import br.com.projetoia.app.ui.hooks.useEditState
import br.com.projetoia.app.utils.base64Decode
import br.com.projetoia.app.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

@Composable
fun ChatPage(id: Uuid, text: String?, files: List<Uri>, nodeId: Uuid? = null, programmingSetup: Boolean = false) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString())
        }
    )
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val loadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()

    // 新会话发出第一条消息前，跟随抽屉当前选中的文件夹（#2133）
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = checkNotNull(LocalActivity.current as? ComponentActivity))
    val selectedFolderId by drawerVm.selectedFolderId.collectAsStateWithLifecycle()
    LaunchedEffect(selectedFolderId) {
        vm.updateDraftFolder(selectedFolderId)
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // Handle back press when drawer is open
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // Clear input focus so popup transitions cannot reopen the keyboard.
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    val startVoiceMode = rememberVoiceModeStarter(vm, setting)
    LaunchedEffect(conversation.config?.programmingMode) {
        if (conversation.config?.programmingMode == true) vm.voiceSession.stop()
    }

    val inputState = vm.inputState

    // 初始化输入状态（处理传入的 files 和 text 参数）
    LaunchedEffect(files, text) {
        if (files.isNotEmpty()) {
            val localFiles = filesManager.createChatFilesByContents(files)
            val contentTypes = files.mapNotNull { file ->
                filesManager.getFileMimeType(file)
            }
            val parts = buildList {
                localFiles.forEachIndexed { index, file ->
                    val type = contentTypes.getOrNull(index)
                    if (type?.startsWith("image/") == true) {
                        add(UIMessagePart.Image(url = file.toString()))
                    } else if (type?.startsWith("video/") == true) {
                        add(UIMessagePart.Video(url = file.toString()))
                    } else if (type?.startsWith("audio/") == true) {
                        add(UIMessagePart.Audio(url = file.toString()))
                    }
                }
            }
            inputState.messageContent = parts
        }
        text?.base64Decode()?.let { decodedText ->
            if (decodedText.isNotEmpty()) {
                inputState.setMessageText(decodedText)
            }
        }
    }

    val chatListState = rememberLazyListState()
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                val index = conversation.messageNodes.indexOfFirst { it.id == nodeId }
                if (index >= 0) {
                    chatListState.scrollToItem(index)
                }
            } else {
                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    when {
        isBigScreen -> {
            PermanentNavigationDrawer(
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    assistant = assistant,
                    currentChatModel = currentChatModel,
                    bigScreen = true,
                    programmingSetup = programmingSetup,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                )
            }
        }

        else -> {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    assistant = assistant,
                    currentChatModel = currentChatModel,
                    bigScreen = false,
                    programmingSetup = programmingSetup,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                )
            }
            BackHandler(drawerState.isOpen) {
                scope.launch { drawerState.close() }
            }
        }
    }
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: () -> Unit,
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    assistant: Assistant,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    programmingSetup: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val workspaceRepository: WorkspaceRepository = koinInject()

    var previewMode by rememberSaveable { mutableStateOf(false) }
    val hazeState = rememberHazeState()
    var showFilesSheet by remember { mutableStateOf(false) }
    var programmingOpenRequest by remember { mutableStateOf(0) }
    val allowAudioVideoAttachments =
        currentChatModel?.findProvider(setting.providers) is ProviderSetting.Google
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        allowVideoAttachments = (conversation.config?.programmingMode == true && conversation.config.workspaceId != null) || allowAudioVideoAttachments,
        onAttachmentAdded = { showFilesSheet = false },
    )

    val completionProviders = remember(assistant.workspaceId, conversation.workspaceCwd, workspaceRepository) {
        assistant.workspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                )
            )
        }.orEmpty()
    }
    // Programming picker stays restricted to eligible code routes. Chat
    // picker shows every model: the selected one is the manual model
    // (pinned, or visible fallback in Automatic), warned on unknown cost.
    // programmingRoutes() walks the whole catalog; computing it in
    // remember{} ran it on main every settings change. Compute on Default
    // and keep the previous set while recomputing, so the programming
    // picker never flashes ineligible models.
    var routeModelIds by remember { mutableStateOf<Set<kotlin.uuid.Uuid>?>(null) }
    LaunchedEffect(setting, conversation.config?.programmingMode, currentChatModel?.id) {
        routeModelIds = if (conversation.config?.programmingMode == true) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                setting.programmingRoutes(preferredModelId = currentChatModel?.id).mapTo(HashSet()) { it.model.id }
            }
        } else {
            null
        }
    }
    val pickerRouteModelIds = routeModelIds
    val modelPickerProviders = remember(setting.providers, pickerRouteModelIds) {
        if (pickerRouteModelIds == null) {
            setting.providers.sortedBy(::providerFallbackPriority)
        } else {
            setting.providers.sortedBy(::providerFallbackPriority).map { provider ->
                provider.copyProvider(models = provider.models.filter { it.id in pickerRouteModelIds })
            }
        }
    }
    val settingsStore: SettingsStore = koinInject()
    var pendingManualModel by remember { mutableStateOf<Model?>(null) }

    pendingManualModel?.let { model ->
        val provider = model.findProvider(setting.providers)
        AlertDialog(
            onDismissRequest = { pendingManualModel = null },
            title = { Text(stringResource(R.string.ren_manual_cost_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.ren_manual_cost_body,
                        provider?.name.orEmpty(),
                        model.displayName.ifBlank { model.modelId },
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingManualModel = null
                    vm.setChatModel(model)
                }) { Text(stringResource(R.string.ren_manual_cost_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingManualModel = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
        AssistantBackground(setting = setting, modifier = Modifier.hazeSource(hazeState))
        Scaffold(
            topBar = {
                TopBar(
                    settings = setting,
                    assistant = assistant,
                    chatModel = currentChatModel,
                    conversation = conversation,
                    bigScreen = bigScreen,
                    drawerState = drawerState,
                    previewMode = previewMode,
                    onNewChat = {
                        navigateToChatPage(navController)
                    },
                    onClickMenu = {
                        previewMode = !previewMode
                    },
                    onUpdateTitle = {
                        vm.updateTitle(it)
                    }
                )
            },
            bottomBar = {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(modifier = Modifier.fillMaxWidth().widthIn(max = 768.dp)) {
                        if (setting.keylessNoticePending()) {
                            // First use: honest keyless notice. No keyless
                            // provider is contacted (boot probes or the
                            // first automatic message) until dismissed.
                            Surface(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                shape = MaterialTheme.shapes.medium,
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.ren_keyless_notice_title),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        stringResource(R.string.ren_keyless_notice_body),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = {
                                            scope.launch {
                                                settingsStore.update { latest ->
                                                    latest.copy(
                                                        freeRouter = latest.freeRouter.copy(
                                                            keylessNoticeDismissed = true,
                                                        ),
                                                    )
                                                }
                                            }
                                        }) { Text(stringResource(R.string.ren_keyless_notice_dismiss)) }
                                        TextButton(onClick = {
                                            scope.launch {
                                                settingsStore.update { latest ->
                                                    latest.copy(
                                                        freeRouter = latest.freeRouter.copy(
                                                            keylessNoticeDismissed = true,
                                                            keylessStartersEnabled = false,
                                                        ),
                                                    )
                                                }
                                            }
                                        }) { Text(stringResource(R.string.ren_keyless_notice_turn_off)) }
                                    }
                                }
                            }
                        }
                        if (setting.freeRouter.providerTrustNoticePending) {
                            Surface(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                shape = MaterialTheme.shapes.medium,
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.ren_migration_notice_title),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        stringResource(R.string.ren_migration_notice_body),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = {
                                            scope.launch {
                                                settingsStore.update { latest ->
                                                    latest.copy(
                                                        freeRouter = latest.freeRouter.copy(
                                                            providerTrustNoticePending = false,
                                                        ),
                                                    )
                                                }
                                            }
                                            navController.navigate(Screen.FreeRouter)
                                        }) { Text(stringResource(R.string.ren_migration_notice_open)) }
                                        TextButton(onClick = {
                                            scope.launch {
                                                settingsStore.update { latest ->
                                                    latest.copy(
                                                        freeRouter = latest.freeRouter.copy(
                                                            providerTrustNoticePending = false,
                                                        ),
                                                    )
                                                }
                                            }
                                        }) { Text(stringResource(R.string.ren_migration_notice_dismiss)) }
                                    }
                                }
                            }
                        }
                        ProgrammingModePanel(
                        conversation = conversation,
                        settings = setting,
                        executing = loadingJob != null || conversation.isAwaitingToolApproval || voiceState.isActive,
                        openInitially = programmingSetup,
                        openRequestKey = programmingOpenRequest,
                    )
                    ChatInput(
                        onStartVoiceMode = onStartVoiceMode.takeIf { conversation.voiceModeAllowed },
                    voiceState = voiceState,
                    onStopVoiceMode = vm.voiceSession::stop,
                    state = inputState,
                    messageQueue = messageQueue,
                    onRemoveQueuedMessage = vm::removeQueuedMessage,
                    onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                    onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                    onResumeMessageQueue = vm::resumeMessageQueue,
                    loading = loadingJob != null,
                    settings = setting,
                    assistant = assistant,
                    chatModel = currentChatModel,
                    modelPickerProviders = modelPickerProviders,
                    showModelName = true,
                    hazeState = hazeState,
                    completionProviders = completionProviders,
                    onCancelClick = {
                        vm.stopGeneration()
                    },
                    onSendClick = {
                        if (currentChatModel == null && !setting.freeRouter.enabled && conversation.config?.programmingMode != true) {
                            toaster.show(resources.getString(R.string.chat_page_select_model_first), type = ToastType.Error)
                            return@ChatInput
                        }
                        if (inputState.isEditing()) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                messageId = inputState.editingMessage!!,
                            )
                        } else {
                            vm.handleMessageSend(inputState.getContents())
                            scope.launch {
                                delay(100.milliseconds)
                                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
                            }
                        }
                        inputState.clearInput()
                    },
                    onLongSendClick = {
                        if (inputState.isEditing()) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                messageId = inputState.editingMessage!!,
                            )
                        } else {
                            vm.handleMessageSend(content = inputState.getContents(), answer = false)
                            scope.launch {
                                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
                            }
                        }
                        inputState.clearInput()
                    },
                    onUpdateChatModel = { model ->
                        val provider = model.findProvider(setting.providers)
                        val warnCost = conversation.config?.programmingMode != true &&
                            provider != null &&
                            setting.needsManualCostWarning(provider, model)
                        if (warnCost) pendingManualModel = model else vm.setChatModel(model)
                    },
                    automaticSelected = setting.isAutomaticModeSelected(),
                    onSelectAutomatic = if (conversation.config?.programmingMode == true) {
                        null
                    } else {
                        {
                            scope.launch {
                                settingsStore.update { latest -> latest.withAutomaticChatMode() }
                            }
                        }
                    },
                    selectorMode = setting.chatSelectorMode(
                        programmingConversation = conversation.config?.programmingMode == true,
                    ),
                    onOpenProgramming = if (conversation.config?.programmingMode == true) {
                        null
                    } else {
                        { programmingOpenRequest++ }
                    },
                    onUpdateAssistant = vm::updateAssistant,
                    onMoreClick = {
                        showFilesSheet = true
                    },
                    )
                    }
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(modifier = Modifier.fillMaxSize().widthIn(max = 768.dp)) {
                    ChatList(
                innerPadding = innerPadding,
                conversation = conversation,
                state = chatListState,
                loading = loadingJob != null,
                processingStatus = processingStatus,
                previewMode = previewMode,
                settings = setting,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = {
                    vm.regenerateAtMessage(it)
                },
                onEdit = {
                    inputState.editingMessage = it.id
                    inputState.setContents(it.parts)
                },
                onForkMessage = {
                    scope.launch {
                        val fork = vm.forkMessage(message = it)
                        navigateToChatPage(navController, chatId = fork.id)
                    }
                },
                onDelete = {
                    if (loadingJob != null) {
                        vm.showDeleteBlockedWhileGeneratingError()
                    } else {
                        vm.deleteMessage(it)
                    }
                },
                onUpdateMessage = { newNode ->
                    vm.selectMessageNode(newNode.id, newNode.selectIndex)
                },
                onClickSuggestion = { suggestion ->
                    inputState.editingMessage = null
                    inputState.setMessageText(suggestion)
                },
                onTranslate = { message, locale ->
                    vm.translateMessage(message, locale)
                },
                onClearTranslation = { message ->
                    vm.clearTranslationField(message.id)
                },
                onJumpToMessage = { index ->
                    previewMode = false
                    scope.launch {
                        chatListState.requestScrollToItem(index)
                    }
                },
                onToolApproval = { toolCallId, approved, reason ->
                    vm.handleToolApproval(toolCallId, approved, reason)
                },
                onToolAnswer = { toolCallId, answer ->
                    vm.handleToolAnswer(toolCallId, answer)
                },
                onToggleFavorite = { node ->
                    vm.toggleMessageFavorite(node)
                },
                onConversationSystemPromptChange = { newPrompt ->
                    vm.updateConversationSystemPrompt(newPrompt)
                },

                    )
                }
            }
        }

        if (showFilesSheet) {
            ChatFilesPickerSheet(
                inputState = inputState,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                chatModel = currentChatModel,
                vm = vm,
                attachmentPickerActions = attachmentPickerActions,
                onOpenProgramming = {
                    showFilesSheet = false
                    programmingOpenRequest++
                },
                onDismiss = { showFilesSheet = false },
            )
        }
    }
}

@Composable
private fun ChatFilesPickerSheet(
    inputState: ChatInputState,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    chatModel: Model?,
    vm: ChatVM,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onOpenProgramming: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showCompressDialog by remember { mutableStateOf(false) }

    fun dismissAll() {
        showCompressDialog = false
        onDismiss()
    }

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = { dismissAll() },
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        FilesPicker(
            conversation = conversation,
            state = inputState,
            assistant = assistant,
            chatModel = chatModel,
            mcpManager = vm.mcpManager,
            onCompressContext = vm::handleCompressContext,
            onUpdateAssistant = vm::updateAssistant,
            onUpdateWorkspaceCwd = vm::updateWorkspaceCwd,
            onUpdateSearchMode = { mode ->
                vm.updateSearch(
                    enableWebSearch = mode == SearchMode.LOCAL,
                    builtInSearch = mode == SearchMode.BUILT_IN,
                )
            },
            onUpdateSearchService = { index ->
                vm.updateSettings { it.copy(searchServiceSelected = index) }
            },
            showCompressDialog = showCompressDialog,
            onShowCompressDialogChange = { showCompressDialog = it },
            onDismiss = { dismissAll() },
            onTakePic = attachmentPickerActions.onTakePicture,
            onPickImage = attachmentPickerActions.onPickImage,
            onPickVideo = attachmentPickerActions.onPickVideo,
            onPickAudio = attachmentPickerActions.onPickAudio,
            onPickFile = attachmentPickerActions.onPickFile,
            onSketch = attachmentPickerActions.onSketch,
            onOpenProgramming = {
                dismissAll()
                onOpenProgramming()
            },
        )
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    assistant: Assistant,
    chatModel: Model?,
    conversation: Conversation,
    drawerState: DrawerState,
    bigScreen: Boolean,
    previewMode: Boolean,
    onClickMenu: () -> Unit,
    onNewChat: () -> Unit,
    onUpdateTitle: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val titleState = useEditState<String> {
        onUpdateTitle(it)
    }
    val pillContainer = if (br.com.projetoia.app.ui.theme.LocalDarkMode.current) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest
    }
    val pillBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

    androidx.compose.material3.CenterAlignedTopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            if (!bigScreen) {
                Surface(
                    onClick = { scope.launch { drawerState.open() } },
                    modifier = Modifier
                        .padding(start = 12.dp)
                        .size(42.dp),
                    shape = CircleShape,
                    color = pillContainer,
                    border = pillBorder,
                    shadowElevation = 3.dp,
                ) {
                    androidx.compose.foundation.layout.Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = HugeIcons.Menu03,
                            contentDescription = stringResource(R.string.projeto_drawer_conversations),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        },
        title = {
            val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
            val provider = chatModel?.findProvider(providers = settings.providers, checkOverwrite = false)
            val subtitleText = when {
                conversation.config?.programmingMode == true ->
                    stringResource(R.string.ren_mode_programming)
                settings.freeRouter.selectionMode == ModelSelectionMode.PINNED && chatModel != null ->
                    stringResource(R.string.ren_mode_pinned) + " · " + chatModel.displayName
                settings.freeRouter.enabled -> {
                    // Pool evaluation over real data is heavy; never on main.
                    val readyCount by produceState(-1, settings) {
                        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            settings.evaluateAutomaticRoutes(RouteHardFilterSpec())
                                .eligible.map { it.model.id }.distinct().size
                        }
                    }
                    if (readyCount >= 0) {
                        pluralStringResource(
                            R.plurals.ren_mode_automatic_ready_plural,
                            readyCount,
                            readyCount,
                        )
                    } else {
                        stringResource(R.string.ren_mode_automatic)
                    }
                }
                chatModel != null && provider != null -> chatModel.displayName
                else -> null
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                        if (conversation.messageNodes.isNotEmpty()) {
                            titleState.open(conversation.title)
                        } else {
                            toaster.show(editTitleWarning, type = ToastType.Warning)
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            ) {
                Text(
                    text = conversation.title.ifBlank { stringResource(R.string.projeto_brand) },
                    maxLines = 1,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitleText != null) {
                    Surface(
                        shape = CircleShape,
                        color = pillContainer.copy(alpha = 0.92f),
                        border = pillBorder,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            androidx.compose.foundation.layout.Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (conversation.config?.programmingMode == true) {
                                            br.com.projetoia.app.ui.theme.RenOrbColors.Lavender
                                        } else {
                                            br.com.projetoia.app.ui.theme.RenOrbColors.Sky
                                        }
                                    )
                            )
                            Text(
                                text = subtitleText,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        },
        actions = {
            Surface(
                modifier = Modifier.padding(end = 12.dp),
                shape = CircleShape,
                color = pillContainer,
                border = pillBorder,
                shadowElevation = 3.dp,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 2.dp),
                ) {
                    IconButton(
                        onClick = onNewChat,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.MessageAdd01,
                            contentDescription = stringResource(R.string.chat_page_new_chat),
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    IconButton(
                        onClick = onClickMenu,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = if (previewMode) HugeIcons.Cancel01 else HugeIcons.LeftToRightListBullet,
                            contentDescription = stringResource(R.string.chat_page_options),
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        },
    )
    titleState.EditStateContent { title, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                titleState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_title))
            },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        titleState.confirm()
                    },
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        titleState.dismiss()
                    },
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}
