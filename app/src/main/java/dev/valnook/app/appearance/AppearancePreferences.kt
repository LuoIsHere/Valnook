package dev.valnook.app.appearance

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import dev.valnook.feature.settings.AppThemeMode
import dev.valnook.feature.settings.AppearanceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The device's [AppearanceSettings]. Separate from financial backups and database replacement. */
internal class AppearancePreferences(context: Context) {
    private val preferences = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)

    /** Never saved yet: the defaults of [AppearanceSettings]. */
    fun read(): AppearanceSettings {
        val defaults = AppearanceSettings()
        return AppearanceSettings(
            theme = AppThemeMode.entries.firstOrNull { it.name == preferences.getString(THEME, null) } ?: defaults.theme,
            liquidGlass = preferences.getBoolean(LIQUID_GLASS, defaults.liquidGlass),
            pageGlow = preferences.getBoolean(PAGE_GLOW, defaults.pageGlow),
            classicOnPowerSave = preferences.getBoolean(CLASSIC_ON_POWER_SAVE, defaults.classicOnPowerSave),
        )
    }

    @SuppressLint("UseKtx") // The Boolean commit result controls whether the Activity may apply the choice.
    suspend fun save(settings: AppearanceSettings): Boolean = withContext(Dispatchers.IO) {
        preferences.edit().putString(THEME, settings.theme.name).putBoolean(LIQUID_GLASS, settings.liquidGlass)
            .putBoolean(PAGE_GLOW, settings.pageGlow).putBoolean(CLASSIC_ON_POWER_SAVE, settings.classicOnPowerSave)
            .commit()
    }

    private companion object {
        const val THEME = "theme"
        const val LIQUID_GLASS = "liquid_glass"
        const val PAGE_GLOW = "page_glow"
        const val CLASSIC_ON_POWER_SAVE = "classic_on_power_save"
    }
}

/**
 * Applies the saved theme to an activity from its attachBaseContext, after super: before resources or views are
 * created, so native date and time dialogs follow it too.
 */
internal fun ContextThemeWrapper.applySavedTheme(base: Context) {
    AppearancePreferences(base).read().theme.configurationOverride()?.let(::applyOverrideConfiguration)
}

private fun AppThemeMode.configurationOverride(): Configuration? = when (this) {
    AppThemeMode.SYSTEM -> null
    AppThemeMode.DARK -> Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_YES }
    AppThemeMode.LIGHT -> Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_NO }
}
