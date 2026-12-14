package dev.valnook.app.navigation

import dev.valnook.designsystem.CurrencyPickerRates
import dev.valnook.domain.fx.FxContext
import dev.valnook.domain.fx.FxRateResolver
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.Currency

/**
 * What the currency picker shows: the base currency and today's rate of each currency to it, the current rate, else
 * the latest stored day. Every root that hosts pages with a currency picker provides it, the app's and the page a share
 * or a shortcut opens alike; a picker without it says the base currency is not set.
 */
internal fun currencyPickerRates(settings: AppSettings, fx: FxContext): CurrencyPickerRates {
    val rates = FxRateResolver(settings, fx)
    return CurrencyPickerRates(settings.baseCurrency?.code, Currency.supported
        .mapNotNull { currency -> rates.display(currency.code)?.let { currency.code to it.toPlainString() } }.toMap())
}
