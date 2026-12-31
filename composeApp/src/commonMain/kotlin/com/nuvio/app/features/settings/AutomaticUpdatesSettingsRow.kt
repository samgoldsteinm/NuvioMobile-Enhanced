package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.nuvio.app.features.updater.AppUpdaterPlatform
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_automatic_description
import nuvio.composeapp.generated.resources.updates_automatic_permission
import nuvio.composeapp.generated.resources.updates_automatic_title
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun AutomaticUpdatesSettingsRow(isTablet: Boolean) {
    var enabled by remember { mutableStateOf(AppUpdaterPlatform.automaticUpdates) }
    var allowed by remember { mutableStateOf(AppUpdaterPlatform.canRequestPackageInstalls()) }
    // The permission is given on a page of the system settings.
    LifecycleResumeEffect(Unit) {
        allowed = AppUpdaterPlatform.canRequestPackageInstalls()
        onPauseOrDispose {}
    }
    SettingsSwitchRow(
        title = stringResource(Res.string.updates_automatic_title),
        description = stringResource(
            if (allowed) Res.string.updates_automatic_description else Res.string.updates_automatic_permission,
        ),
        checked = enabled && allowed,
        isTablet = isTablet,
        onCheckedChange = { checked ->
            enabled = checked
            AppUpdaterPlatform.automaticUpdates = checked
            if (checked && !allowed) AppUpdaterPlatform.openUnknownSourcesSettings()
        },
    )
}
