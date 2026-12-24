package br.com.projetoia.app.ui.pages.projeto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import br.com.projetoia.app.R
import br.com.projetoia.app.Screen
import br.com.projetoia.app.ui.components.ui.CardGroup
import br.com.projetoia.app.ui.components.ui.CardGroupIcon
import br.com.projetoia.app.ui.components.ui.MuseOrb
import br.com.projetoia.app.ui.context.LocalNavController
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Voice
import kotlin.uuid.Uuid

@Composable
fun ProjetoHomePage() {
    val nav = LocalNavController.current
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = padding.calculateTopPadding() + 20.dp,
                bottom = padding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        MuseOrb(size = 48.dp, active = false)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.projeto_brand),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = stringResource(R.string.projeto_heading),
                                style = MaterialTheme.typography.headlineSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.projeto_intro),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item {
                CardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(
                        onClick = { nav.navigate(Screen.Chat(Uuid.random().toString())) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Message01,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        },
                        headlineContent = { Text(stringResource(R.string.projeto_new_chat)) },
                        supportingContent = { Text(stringResource(R.string.projeto_new_chat_desc)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.Chat(Uuid.random().toString(), programmingSetup = true)) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Codesandbox,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        },
                        headlineContent = { Text(stringResource(R.string.programming_title)) },
                        supportingContent = { Text(stringResource(R.string.programming_intro)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.History) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.TransactionHistory) },
                        headlineContent = { Text(stringResource(R.string.projeto_continue)) },
                        supportingContent = { Text(stringResource(R.string.projeto_continue_desc)) },
                    )
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.projeto_workspace)) }) {
                    item(
                        onClick = { nav.navigate(Screen.SharedLinux) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.ComputerTerminal01) },
                        headlineContent = { Text(stringResource(R.string.linux_page_title)) },
                        supportingContent = { Text(stringResource(R.string.linux_page_intro)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.Workspaces) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.Folder01) },
                        headlineContent = { Text(stringResource(R.string.projeto_projects)) },
                        supportingContent = { Text(stringResource(R.string.projeto_projects_desc)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.Repositories) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.GitFork) },
                        headlineContent = { Text(stringResource(R.string.projeto_repositories_title)) },
                        supportingContent = { Text(stringResource(R.string.projeto_repositories_intro)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.Connections) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.Key01) },
                        headlineContent = { Text(stringResource(R.string.projeto_connections)) },
                        supportingContent = { Text(stringResource(R.string.projeto_connections_desc)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.FreeRouter) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.Sparkles) },
                        headlineContent = { Text(stringResource(R.string.projeto_router)) },
                        supportingContent = { Text(stringResource(R.string.projeto_router_desc)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingModels) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.Sparkles) },
                        headlineContent = { Text(stringResource(R.string.projeto_models)) },
                        supportingContent = { Text(stringResource(R.string.projeto_models_desc)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingSpeech) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.Voice) },
                        headlineContent = { Text(stringResource(R.string.projeto_voice)) },
                        supportingContent = { Text(stringResource(R.string.projeto_voice_desc)) },
                    )
                }
            }
            item {
                CardGroup {
                    item(
                        onClick = { nav.navigate(Screen.Setting) },
                        leadingContent = { CardGroupIcon(icon = HugeIcons.Settings03) },
                        headlineContent = { Text(stringResource(R.string.projeto_settings)) },
                        supportingContent = { Text(stringResource(R.string.projeto_settings_desc)) },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingAbout) },
                        headlineContent = { Text(stringResource(R.string.projeto_about)) },
                        supportingContent = { Text(stringResource(R.string.projeto_about_desc)) },
                    )
                }
            }
        }
    }
}
