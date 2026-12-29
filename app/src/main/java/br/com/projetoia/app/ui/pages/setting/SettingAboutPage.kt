package br.com.projetoia.app.ui.pages.setting

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.SmartPhone01
import br.com.projetoia.app.BuildConfig
import br.com.projetoia.app.R
import br.com.projetoia.app.Screen
import br.com.projetoia.app.ui.components.nav.BackButton
import br.com.projetoia.app.ui.components.ui.CardGroup
import br.com.projetoia.app.ui.components.ui.CardGroupIcon
import br.com.projetoia.app.ui.components.ui.UpdateDetailSheet
import br.com.projetoia.app.ui.components.ui.drawAppLogo
import br.com.projetoia.app.ui.components.ui.rememberAppLogoLayers
import br.com.projetoia.app.ui.context.LocalNavController
import br.com.projetoia.app.ui.theme.CustomColors
import br.com.projetoia.app.utils.REN_RELEASES_WEB_URL
import br.com.projetoia.app.utils.UiState
import br.com.projetoia.app.utils.UpdateChecker
import br.com.projetoia.app.utils.UpdateInfo
import br.com.projetoia.app.utils.UpdateRateLimitException
import br.com.projetoia.app.utils.Version
import br.com.projetoia.app.utils.openUrl
import br.com.projetoia.app.utils.plus
import org.koin.compose.koinInject

@Composable
fun SettingAboutPage() {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val context = LocalContext.current
    val navController = LocalNavController.current
    val updateChecker: UpdateChecker = koinInject()
    val updateState by updateChecker.updateState.collectAsStateWithLifecycle()
    var showLicenseNotice by remember { mutableStateOf(false) }
    var showUpdateSheet by remember { mutableStateOf<UpdateInfo?>(null) }
    val logoLayers = rememberAppLogoLayers()
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.about_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, end = 8.dp, bottom = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(136.dp)
                                .semantics { contentDescription = "Logo" }
                                .drawAppLogo(logoLayers)
                        )

                        Text(
                            text = "Ren",
                            style = MaterialTheme.typography.headlineLargeEmphasized.copy(
                                fontWeight = FontWeight.Black,
                            ),
                        )
                        Text(
                            text = stringResource(R.string.about_page_credit),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                item {
                    val containerColor = MaterialTheme.colorScheme.primaryContainer
                    val contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    val currentVersion = remember { Version(BuildConfig.VERSION_NAME) }
                    val latestInfo = (updateState as? UiState.Success)?.data
                    val hasUpdate = latestInfo != null && Version(latestInfo.version) > currentVersion
                    val updateSubtitleText = when (val s = updateState) {
                        UiState.Idle -> stringResource(R.string.update_check_tap_hint)
                        UiState.Loading -> stringResource(R.string.update_checking)
                        is UiState.Success -> {
                            if (hasUpdate) {
                                stringResource(R.string.update_card_new_version_found, s.data.version)
                            } else {
                                stringResource(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
                            }
                        }
                        is UiState.Error -> {
                            if (s.error is UpdateRateLimitException) {
                                stringResource(R.string.update_error_rate_limit)
                            } else {
                                stringResource(R.string.update_card_check_failed)
                            }
                        }
                    }
                    CardGroup {
                        item(
                            modifier = Modifier.combinedClickable(
                                onClick = {},
                                onLongClick = { navController.navigate(Screen.Debug) },
                            ),
                            leadingContent = { CardGroupIcon(HugeIcons.Code, containerColor = containerColor, contentColor = contentColor) },
                            supportingContent = {
                                Text("${BuildConfig.VERSION_NAME} / ${BuildConfig.VERSION_CODE}")
                            },
                            headlineContent = { Text(stringResource(R.string.about_page_version)) },
                        )
                        if (!BuildConfig.IS_PLAY_STORE) {
                            item(
                                onClick = {
                                    when (val s = updateState) {
                                        is UiState.Success -> {
                                            if (Version(s.data.version) > currentVersion) {
                                                showUpdateSheet = s.data
                                            } else {
                                                updateChecker.checkForUpdates(force = true)
                                            }
                                        }
                                        is UiState.Error -> {
                                            if (s.error is UpdateRateLimitException) {
                                                context.openUrl(REN_RELEASES_WEB_URL)
                                            } else {
                                                updateChecker.checkForUpdates(force = true)
                                            }
                                        }
                                        UiState.Idle -> updateChecker.checkForUpdates(force = true)
                                        UiState.Loading -> Unit
                                    }
                                },
                                leadingContent = {
                                    CardGroupIcon(
                                        HugeIcons.Download01,
                                        containerColor = containerColor,
                                        contentColor = contentColor,
                                    )
                                },
                                headlineContent = { Text(stringResource(R.string.update_check_title)) },
                                supportingContent = {
                                    Text(
                                        text = updateSubtitleText,
                                        color = if (hasUpdate) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                },
                                trailingContent = if (updateState is UiState.Loading) {
                                    { CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp) }
                                } else null,
                            )
                        }
                        item(
                            leadingContent = { CardGroupIcon(HugeIcons.SmartPhone01, containerColor = containerColor, contentColor = contentColor) },
                            supportingContent = {
                                Text("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE} / SDK ${android.os.Build.VERSION.SDK_INT}")
                            },
                            headlineContent = { Text(stringResource(R.string.about_page_system)) },
                        )
                    }
                }

                item {
                    val containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    val contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                    CardGroup {
                        item(
                            onClick = { showLicenseNotice = true },
                            leadingContent = { CardGroupIcon(HugeIcons.File02, containerColor = containerColor, contentColor = contentColor) },
                            supportingContent = { Text(stringResource(R.string.about_page_license_desc)) },
                            headlineContent = { Text(stringResource(R.string.about_page_license)) },
                        )
                    }
                }
            }
        }
    }
    showUpdateSheet?.let { info ->
        UpdateDetailSheet(
            info = info,
            updateChecker = updateChecker,
            onDismiss = { showUpdateSheet = null },
        )
    }
    if (showLicenseNotice) {
        AlertDialog(
            onDismissRequest = { showLicenseNotice = false },
            title = { Text(stringResource(R.string.about_page_license_notice_title)) },
            text = { Text(stringResource(R.string.about_page_license_notice_body)) },
            confirmButton = {
                TextButton(onClick = { showLicenseNotice = false }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { context.openUrl("https://github.com/rikkahub/rikkahub") }) {
                    Text(stringResource(R.string.about_page_source_credit))
                }
            },
        )
    }
}
