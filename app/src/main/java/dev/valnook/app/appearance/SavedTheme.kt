package dev.valnook.app.appearance

import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import dev.valnook.data.appearance.DeviceAppearanceStore
import dev.valnook.domain.model.AppThemeMode

/**
 * Applies the saved theme to an activity from its attachBaseContext, after super: before resources or views are
 * created, so native date and time dialogs follow it too.
 */
internal fun ContextThemeWrapper.applySavedTheme(base: Context) {
    DeviceAppearanceStore.of(base).settings.value.theme.configurationOverride()?.let(::applyOverrideConfiguration)
}

private fun AppThemeMode.configurationOverride(): Configuration? = when (this) {
    AppThemeMode.SYSTEM -> null
    AppThemeMode.DARK -> Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_YES }
    AppThemeMode.LIGHT -> Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_NO }
}
