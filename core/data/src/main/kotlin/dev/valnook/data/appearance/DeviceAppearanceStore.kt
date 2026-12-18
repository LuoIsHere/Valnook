package dev.valnook.data.appearance

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import dev.valnook.domain.model.AppearanceSettings
import dev.valnook.domain.model.AppearanceStore
import dev.valnook.domain.model.GlassParameter
import dev.valnook.domain.model.GlassStrength
import dev.valnook.domain.model.GlassTuning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * This device's [AppearanceSettings], in its own preferences file: apart from every ledger, so the demo never changes
 * them, and readable before any database opens, as the theme must be when a screen starts. Clearing the app's data
 * from its own settings leaves them as they are.
 */
class DeviceAppearanceStore private constructor(context: Context) : AppearanceStore {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read(preferences))
    private val writing = Mutex()

    override val settings: StateFlow<AppearanceSettings> = state.asStateFlow()

    @SuppressLint("UseKtx") // The Boolean commit result says whether the settings were saved.
    override suspend fun save(next: AppearanceSettings): Boolean = writing.withLock {
        val saved = withContext(Dispatchers.IO) {
            preferences.edit().apply {
                putString(THEME, next.theme.name)
                putBoolean(LIQUID_GLASS, next.liquidGlass)
                putBoolean(PAGE_GLOW, next.pageGlow)
                putBoolean(CLASSIC_ON_POWER_SAVE, next.classicOnPowerSave)
                putString(GLASS_STRENGTH, next.glassStrength.name)
                GlassParameter.entries.forEach { parameter ->
                    val custom = next.customGlass
                    if (custom == null) remove(CUSTOM_PREFIX + parameter.key)
                    else putFloat(CUSTOM_PREFIX + parameter.key, custom[parameter])
                }
            }.commit()
        }
        if (saved) state.value = next
        saved
    }

    /** Reads the file again, for tests that write it directly. */
    @VisibleForTesting
    suspend fun reload() = writing.withLock { state.value = withContext(Dispatchers.IO) { read(preferences) } }

    companion object {
        private const val FILE = "appearance"
        private const val THEME = "theme"
        private const val LIQUID_GLASS = "liquid_glass"
        private const val PAGE_GLOW = "page_glow"
        private const val CLASSIC_ON_POWER_SAVE = "classic_on_power_save"
        private const val GLASS_STRENGTH = "glass_strength"
        private const val CUSTOM_PREFIX = "custom_glass_"

        @Volatile private var shared: DeviceAppearanceStore? = null

        /** One per process, so a save on the settings page, a restore and the next backup all see the same settings. */
        fun of(context: Context): DeviceAppearanceStore =
            shared ?: synchronized(this) { shared ?: DeviceAppearanceStore(context).also { shared = it } }

        /**
         * Never saved yet: the defaults. A value that cannot be read takes its default; custom values saved before a
         * parameter existed take the standard one for it.
         */
        private fun read(preferences: SharedPreferences): AppearanceSettings {
            val defaults = AppearanceSettings()
            val custom = GlassParameter.entries.any { preferences.contains(CUSTOM_PREFIX + it.key) }
            return AppearanceSettings(
                theme = enumOf(preferences.getString(THEME, null), defaults.theme),
                liquidGlass = preferences.getBoolean(LIQUID_GLASS, defaults.liquidGlass),
                pageGlow = preferences.getBoolean(PAGE_GLOW, defaults.pageGlow),
                classicOnPowerSave = preferences.getBoolean(CLASSIC_ON_POWER_SAVE, defaults.classicOnPowerSave),
                glassStrength = enumOf(preferences.getString(GLASS_STRENGTH, null), defaults.glassStrength),
                customGlass = if (!custom) null else GlassTuning.of { parameter ->
                    val key = CUSTOM_PREFIX + parameter.key
                    if (preferences.contains(key)) runCatching { preferences.getFloat(key, 0f) }.getOrNull() else null
                },
            )
        }

        private inline fun <reified T : Enum<T>> enumOf(name: String?, default: T): T =
            enumValues<T>().firstOrNull { it.name == name } ?: default
    }
}

/**
 * The appearance a demo or test session works with: a copy of this device's, which backups made there carry, and
 * which a restore there changes without touching the device's own.
 */
class SessionAppearanceStore(initial: AppearanceSettings) : AppearanceStore {
    private val state = MutableStateFlow(initial)
    override val settings: StateFlow<AppearanceSettings> = state.asStateFlow()
    override suspend fun save(next: AppearanceSettings): Boolean {
        state.value = next
        return true
    }
}
