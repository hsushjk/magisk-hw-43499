package com.topjohnwu.magisk.ui.settings

import android.webkit.URLUtil
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import com.topjohnwu.magisk.core.utils.LocaleSetting
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.ui.component.AdaptiveColumns
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.component.SettingsArrow
import com.topjohnwu.magisk.ui.component.SettingsDropdown
import com.topjohnwu.magisk.ui.component.SettingsSwitch
import com.topjohnwu.magisk.ui.component.SmallTitle
import com.topjohnwu.magisk.ui.component.onlyHorizontal
import com.topjohnwu.magisk.ui.component.rememberBiometricAuth
import com.topjohnwu.magisk.ui.component.rememberNotificationPermissionLauncher
import com.topjohnwu.magisk.ui.component.verticalScrollbar
import com.topjohnwu.magisk.core.R as CoreR

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val requireAuth = rememberBiometricAuth()
    val enableCheckUpdate = rememberNotificationPermissionLauncher { viewModel.setCheckUpdate(true) }

    LifecycleResumeEffect(viewModel) {
        viewModel.refreshEnvironment()
        onPauseOrDispose {}
    }

    SettingsContent(
        uiState = uiState,
        onOpenSystemLocale = {
            context.startActivity(LocaleSetting.localeSettingsIntent)
        },
        onLanguageSelected = viewModel::setLanguage,
        onColorModeSelected = viewModel::setColorMode,
        onUpdateChannelSelected = viewModel::setUpdateChannel,
        onOpenCustomUrlDialog = viewModel::openCustomChannelUrlDialog,
        onSaveCustomUrl = viewModel::saveCustomChannelUrl,
        onToggleDoh = viewModel::setDoh,
        // Update notifications need the notification permission
        onToggleCheckUpdate = { enabled ->
            if (enabled) enableCheckUpdate() else viewModel.setCheckUpdate(false)
        },
        onOpenDownloadPathDialog = viewModel::openDownloadPathDialog,
        onSaveDownloadPath = viewModel::saveDownloadPath,
        onToggleRandomPackageName = viewModel::setRandomPackageName,
        onCreateHosts = viewModel::createHosts,
        onToggleDenyList = viewModel::toggleDenyList,
        // Drop taps while a screen transition runs, so a quick second tap can't push again
        onNavigateToDenyList = dropUnlessResumed { viewModel.navigateToDenyList() },
        onToggleSuAuth = { newValue ->
            requireAuth(force = true) {
                viewModel.setSuAuth(newValue)
            }
        },
        onMultiuserModeSelected = viewModel::setMultiuserMode,
        onNamespaceModeSelected = viewModel::setNamespaceMode,
        onNotificationModeSelected = viewModel::setNotificationMode,
        onToggleSuRestrict = viewModel::setSuRestrict,
        onRunLayer = { level ->
            val msg = if (HwLayers.run(context, level)) context.getString(CoreR.string.hw_layers_started)
                      else context.getString(CoreR.string.hw_layers_start_failed)
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
        },
        onDismissDialog = viewModel::dismissDialog,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsContent(
    uiState: SettingsUiState,
    onOpenSystemLocale: () -> Unit,
    onLanguageSelected: (Int) -> Unit,
    onColorModeSelected: (Int) -> Unit,
    onUpdateChannelSelected: (Int) -> Unit,
    onOpenCustomUrlDialog: () -> Unit,
    onSaveCustomUrl: (String) -> Unit,
    onToggleDoh: (Boolean) -> Unit,
    onToggleCheckUpdate: (Boolean) -> Unit,
    onOpenDownloadPathDialog: () -> Unit,
    onSaveDownloadPath: (String) -> Unit,
    onToggleRandomPackageName: (Boolean) -> Unit,
    onCreateHosts: () -> Unit,
    onToggleDenyList: (Boolean) -> Unit,
    onNavigateToDenyList: () -> Unit,
    onToggleSuAuth: (Boolean) -> Unit,
    onMultiuserModeSelected: (Int) -> Unit,
    onNamespaceModeSelected: (Int) -> Unit,
    onNotificationModeSelected: (Int) -> Unit,
    onToggleSuRestrict: (Boolean) -> Unit,
    onRunLayer: (String) -> Unit,
    onDismissDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scrollState = rememberScrollState()
    val context = LocalContext.current

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(CoreR.string.settings)) },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        // Each section emits a title and a card; wrap them in a Column so a section never
        // splits across the two adaptive columns.
        AdaptiveColumns(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .consumeWindowInsets(padding)
                .padding(padding.onlyHorizontal())
                .verticalScrollbar(
                    scrollState,
                    contentPadding = PaddingValues(
                        top = padding.calculateTopPadding() + 12.dp,
                        bottom = padding.calculateBottomPadding() + 12.dp,
                    ),
                )
                .verticalScroll(scrollState)
                .padding(
                    start = 16.dp,
                    top = padding.calculateTopPadding() + 12.dp,
                    end = 16.dp,
                    bottom = padding.calculateBottomPadding() + 12.dp,
                ),
            spacing = 16.dp,
            first = {
                if (uiState.hasRootSections) {
                    Column {
                        HwLayersSection(onRunLayer = onRunLayer)
                    }
                }
                Column {
                    CustomizationSection(
                        uiState = uiState,
                        onOpenSystemLocale = onOpenSystemLocale,
                        onLanguageSelected = onLanguageSelected,
                        onColorModeSelected = onColorModeSelected,
                    )
                }
            },
            second = {
                if (uiState.isMagiskInstalled) {
                    Column {
                        MagiskSection(
                            uiState = uiState,
                            onCreateHosts = onCreateHosts,
                            onToggleDenyList = onToggleDenyList,
                            onNavigateToDenyList = onNavigateToDenyList,
                        )
                    }
                }
                if (uiState.isSuperUserAvailable) {
                    Column {
                        SuperuserSection(
                            uiState = uiState,
                            onToggleSuAuth = onToggleSuAuth,
                            onMultiuserModeSelected = onMultiuserModeSelected,
                            onNamespaceModeSelected = onNamespaceModeSelected,
                            onNotificationModeSelected = onNotificationModeSelected,
                            onToggleSuRestrict = onToggleSuRestrict,
                        )
                    }
                }
                Column {
                    DiagnosticsSection(onCollect = { CrashReport.collect(context) })
                }
            },
        )
    }

    // The update channel and download path dialogs went away with the App section, so
    // there is nothing left to render here.
    when (uiState.activeDialog) {
        null, is SettingsDialog.CustomChannelUrl, is SettingsDialog.DownloadPath -> Unit
    }
}

// --- Customization ---

@Composable
private fun CustomizationSection(
    uiState: SettingsUiState,
    onOpenSystemLocale: () -> Unit,
    onLanguageSelected: (Int) -> Unit,
    onColorModeSelected: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.settings_customization))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        if (uiState.useLocaleManager) {
            val appLocale = LocaleSetting.instance.appLocale
            SettingsArrow(
                title = stringResource(CoreR.string.language),
                summary = appLocale?.getDisplayName(appLocale)
                    ?: stringResource(CoreR.string.system_default),
                onClick = onOpenSystemLocale
            )
        } else {
            SettingsDropdown(
                title = stringResource(CoreR.string.language),
                items = uiState.availableLanguages,
                selectedIndex = uiState.selectedLanguageIndex,
                onSelectedIndexChange = onLanguageSelected
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Color Mode
        val colorModes = stringArrayResource(CoreR.array.color_mode).asList()
        SettingsDropdown(
            title = stringResource(CoreR.string.settings_color_mode),
            items = if (uiState.isDynamicColorSupported) colorModes else colorModes.drop(3),
            selectedIndex = uiState.selectedColorModeIndex,
            onSelectedIndexChange = onColorModeSelected
        )
    }
}

// --- Magisk ---

@Composable
private fun HwLayersSection(
    onRunLayer: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.hw_layers_title))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        SettingsArrow(
            title = stringResource(CoreR.string.hw_layers_zygisk_title),
            summary = stringResource(CoreR.string.hw_layers_zygisk_summary),
            onClick = { onRunLayer(HwLayers.ZYGISK) }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        SettingsArrow(
            title = stringResource(CoreR.string.hw_layers_xposed_title),
            summary = stringResource(CoreR.string.hw_layers_xposed_summary),
            onClick = { onRunLayer(HwLayers.XPOSED) }
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        SettingsArrow(
            title = stringResource(CoreR.string.hw_layers_stop_title),
            summary = stringResource(CoreR.string.hw_layers_stop_summary),
            onClick = { onRunLayer(HwLayers.STOP) }
        )
    }
}

@Composable
private fun MagiskSection(
    uiState: SettingsUiState,
    onCreateHosts: () -> Unit,
    onToggleDenyList: (Boolean) -> Unit,
    onNavigateToDenyList: () -> Unit,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.magisk))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        // Systemless Hosts
        SettingsArrow(
            title = stringResource(CoreR.string.settings_hosts_title),
            summary = stringResource(CoreR.string.settings_hosts_summary),
            onClick = onCreateHosts
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // DenyList. The stock Zygisk switch is intentionally absent: Zygisk comes from
        // Zygisk Next, started from the layer section above.
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_denylist_title),
            summary = stringResource(CoreR.string.settings_denylist_summary),
            checked = uiState.denyListEnabled,
            onCheckedChange = onToggleDenyList
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // DenyList Config
        SettingsArrow(
            title = stringResource(CoreR.string.settings_denylist_config_title),
            summary = stringResource(CoreR.string.settings_denylist_config_summary),
            onClick = onNavigateToDenyList
        )
    }
}

// --- Superuser ---

@Composable
private fun SuperuserSection(
    uiState: SettingsUiState,
    onToggleSuAuth: (Boolean) -> Unit,
    onMultiuserModeSelected: (Int) -> Unit,
    onNamespaceModeSelected: (Int) -> Unit,
    onNotificationModeSelected: (Int) -> Unit,
    onToggleSuRestrict: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.superuser))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        // Authentication
        SettingsSwitch(
            title = stringResource(CoreR.string.settings_su_auth_title),
            summary = stringResource(
                if (uiState.isDeviceSecure) CoreR.string.settings_su_auth_summary
                else CoreR.string.settings_su_auth_insecure
            ),
            checked = uiState.suAuthEnabled,
            enabled = uiState.isDeviceSecure,
            onCheckedChange = onToggleSuAuth
        )

        if (uiState.isMultiuserSupported) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            // Multiuser Mode
            val multiuserSummaries = stringArrayResource(CoreR.array.multiuser_summary)
            SettingsDropdown(
                title = stringResource(CoreR.string.multiuser_mode),
                summary = multiuserSummaries.getOrElse(uiState.selectedMultiuserModeIndex) { "" },
                items = stringArrayResource(CoreR.array.multiuser_mode).asList(),
                selectedIndex = uiState.selectedMultiuserModeIndex,
                enabled = uiState.isMultiuserEditable,
                onSelectedIndexChange = onMultiuserModeSelected
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // Mount Namespace Mode
        val namespaceSummaries = stringArrayResource(CoreR.array.namespace_summary)
        SettingsDropdown(
            title = stringResource(CoreR.string.mount_namespace_mode),
            summary = namespaceSummaries.getOrElse(uiState.selectedNamespaceModeIndex) { "" },
            items = stringArrayResource(CoreR.array.namespace).asList(),
            selectedIndex = uiState.selectedNamespaceModeIndex,
            onSelectedIndexChange = onNamespaceModeSelected
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )

        // SU Notification
        SettingsDropdown(
            title = stringResource(CoreR.string.superuser_notification),
            items = stringArrayResource(CoreR.array.su_notification).asList(),
            selectedIndex = uiState.selectedNotificationModeIndex,
            onSelectedIndexChange = onNotificationModeSelected
        )

        // Restrict (version >= 30.1)
        if (uiState.isSuRestrictSupported) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
            SettingsSwitch(
                title = stringResource(CoreR.string.settings_su_restrict_title),
                summary = stringResource(CoreR.string.settings_su_restrict_summary),
                checked = uiState.suRestrictEnabled,
                onCheckedChange = onToggleSuRestrict
            )
        }
    }
}

// --- Diagnostics ---

@Composable
private fun DiagnosticsSection(
    onCollect: () -> Unit,
    modifier: Modifier = Modifier
) {
    SmallTitle(text = stringResource(CoreR.string.settings_help_title))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        SettingsArrow(
            title = stringResource(CoreR.string.settings_crash_collect_title),
            summary = stringResource(CoreR.string.settings_crash_collect_summary),
            onClick = onCollect
        )
    }
}
