package br.com.projetoia.app.data.ai.tools.local

import android.content.Context
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderManager
import br.com.projetoia.app.data.ai.ProbeScheduler
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.data.event.AppEventBus
import br.com.projetoia.app.data.repository.WorkspaceRepository
import br.com.projetoia.app.utils.UpdateChecker
import me.rerere.tts.provider.TTSManager

class LocalTools internal constructor(
    private val context: Context,
    private val eventBus: AppEventBus,
    private val ttsManager: TTSManager,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager? = null,
    private val workspaceRepository: WorkspaceRepository? = null,
    private val updateChecker: UpdateChecker? = null,
    private val probeScheduler: ProbeScheduler? = null,
) {
    val javascriptTool by lazy { buildJavascriptTool() }

    val timeTool by lazy { buildTimeInfoTool() }

    val clipboardTool by lazy { buildClipboardTool(context) }

    val ttsTool by lazy { buildTextToSpeechTool(eventBus, ttsManager, settingsStore) }

    val askUserTool by lazy { buildAskUserTool() }

    val screenTimeTool by lazy { buildScreenTimeTool(context, eventBus) }

    val calendarQueryTool by lazy { buildCalendarQueryTool(context) }

    val calendarCreateTool by lazy { buildCalendarCreateTool(context) }

    val chartDisplayTool by lazy { buildChartDisplayTool() }

    val openApiKeyVaultTool by lazy { buildOpenApiKeyVaultTool() }

    val listProvidersTool by lazy { buildListProvidersTool(settingsStore) }

    val refreshProviderTool by lazy {
        providerManager?.let { buildRefreshProviderTool(settingsStore, it, probeScheduler) }
    }

    val selectActiveModelTool by lazy { buildSelectActiveModelTool(settingsStore) }

    val manageProjectsTool by lazy { workspaceRepository?.let { buildManageProjectsTool(it) } }

    val checkAppUpdatesTool by lazy { updateChecker?.let { buildCheckAppUpdatesTool(it) } }

    fun getTools(options: List<LocalToolOption>): List<Tool> {
        val tools = mutableListOf<Tool>()
        if (options.contains(LocalToolOption.JavascriptEngine)) {
            tools.add(javascriptTool)
        }
        if (options.contains(LocalToolOption.TimeInfo)) {
            tools.add(timeTool)
        }
        if (options.contains(LocalToolOption.Clipboard)) {
            tools.add(clipboardTool)
        }
        if (options.contains(LocalToolOption.Tts)) {
            tools.add(ttsTool)
        }
        if (options.contains(LocalToolOption.AskUser)) {
            tools.add(askUserTool)
        }
        if (options.contains(LocalToolOption.ScreenTime)) {
            tools.add(screenTimeTool)
        }
        if (options.contains(LocalToolOption.Calendar)) {
            tools.add(calendarQueryTool)
            tools.add(calendarCreateTool)
        }
        if (options.contains(LocalToolOption.ChartDisplay)) {
            tools.add(chartDisplayTool)
        }
        if (options.contains(LocalToolOption.RenManager)) {
            tools.add(openApiKeyVaultTool)
            tools.add(listProvidersTool)
            refreshProviderTool?.let(tools::add)
            tools.add(selectActiveModelTool)
            manageProjectsTool?.let(tools::add)
            checkAppUpdatesTool?.let(tools::add)
        }
        return tools
    }
}
