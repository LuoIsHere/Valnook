package dev.valnook.app.navigation

import android.content.Context
import androidx.core.content.edit
import dev.valnook.domain.calculation.PriceRange
import dev.valnook.feature.investments.PriceRangeMemory

/**
 * Each instrument's last chosen price-trend range, on this device only: outside the database, so never in a backup,
 * and kept through clearing the data. An entry left by a deleted instrument, or read by another one with its id
 * later, only changes which range the trend opens at.
 */
internal class PriceRangePreferences private constructor(context: Context) : PriceRangeMemory {
    private val preferences = context.applicationContext.getSharedPreferences("price_trend_ranges", Context.MODE_PRIVATE)

    override fun read(instrumentId: Long): PriceRange? =
        preferences.getString(instrumentId.toString(), null)?.let { name -> PriceRange.entries.firstOrNull { it.name == name } }

    override fun write(instrumentId: Long, range: PriceRange) {
        preferences.edit { putString(instrumentId.toString(), range.name) }
    }

    companion object {
        @Volatile private var instance: PriceRangePreferences? = null
        fun of(context: Context): PriceRangePreferences =
            instance ?: synchronized(this) { instance ?: PriceRangePreferences(context).also { instance = it } }
    }
}
