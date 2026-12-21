package dev.valnook.data.repository

import dev.valnook.data.database.*
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.PriceSource

internal fun InvestmentWithType.toModel(): Investment {
    val position = asset
    return Investment(position.id, position.savings_account_id, asset_type_id, type_name, name, symbol,
        Currency.of(currency_code), position.holding_quantity_e8,
        DecimalRules.exact_long(java.math.BigDecimal.valueOf(current_price_e5).multiply(java.math.BigDecimal("1000"))),
        price_updated_at_ms, position.revision, position.last_activity_at_ms,
        position.instrument_id, position.remaining_cost, position.realized_profit,
        position.chronology_valid, position.algorithm_version, position.position_state == "CLOSED")
}
internal fun TradeEntity.toModel(): Trade = Trade(id, investment_id, Direction.valueOf(direction),
    quantity_e8, execution_price_e8, amount_minor, Currency.of(currency_code), cash_linked, occurred_at_ms, revision,
    cash_account_id, fee_minor)

internal fun CreditAccountProfileEntity.toModel(): CreditAccountProfile = CreditAccountProfile(
    credit_limit_minor, statement_day,
    when (due_rule_type) {
        "AFTER_STATEMENT_DAYS" -> CreditDueRule.AfterStatementDays(due_rule_value)
        "FIXED_DAY_OF_MONTH" -> CreditDueRule.FixedDayOfMonth(due_rule_value)
        else -> throw DomainException(ErrorCode.INVALID_DUE_RULE)
    }, limit_source_account_id, statement_day_included, limit_ratio_e8,
    temp_limit_delta_minor, temp_limit_end_epoch_day)

internal fun BalanceAccountRow.toModel(): CashAccount {
    val value = account
    val profile = profile_account_id?.let {
        CreditAccountProfileEntity(it, credit_limit_minor, requireNotNull(statement_day),
            requireNotNull(due_rule_type), requireNotNull(due_rule_value), limit_source_account_id,
            statement_day_included ?: true, limit_ratio_e8,
            temp_limit_delta_minor, temp_limit_end_epoch_day).toModel()
    }
    return CashAccount(value.savings_account_id, Currency.of(value.currency_code), value.balance_minor,
        value.revision, value.id, value.name, value.note, value.currency_locked, profile, value.include_in_available_cash, value.show_on_accounts_page)
}

internal fun InstrumentWithType.toModel(): Instrument {
    val value = instrument
    return Instrument(value.id, value.name, value.symbol, value.asset_type_id, type_name,
        Currency.of(value.currency_code), value.current_price_e5, value.currency_locked, value.revision,
        value.price_updated_at_ms, value.symbol_locked,
        // A link row always names a code; one that somehow does not reads as no link rather than failing the list.
        quote_auto_update?.let { auto ->
            runCatching { InstrumentQuoteLink(quote_eodhd_symbol, quote_finnhub_symbol, auto, quote_eodhd_currency) }.getOrNull()
        },
        latest_price_source?.let(::priceSource) ?: PriceSource.MANUAL, price_synced)
}

internal fun settingsModel(settings: SettingsEntity?, rates: List<FxRateEntity>): AppSettings = AppSettings(
    settings?.base_currency?.let(Currency::of), rates.map {
        FxRate(Currency.of(it.source_currency), Currency.of(it.target_currency), it.rate.toBigDecimal())
    }, settings?.revision ?: 0,
    settings?.language?.let(AppLanguage::valueOf) ?: AppLanguage.SYSTEM,
    settings?.gain_loss_scheme?.let(GainLossColorScheme::valueOf) ?: GainLossColorScheme.GREEN_GAIN,
    parseNavigation(settings),
    settings?.ledger_time_zone.orEmpty()
)

private fun parseNavigation(settings: SettingsEntity?): NavigationConfiguration =
    NavigationConfiguration.restore(settings?.navigation_order, settings?.navigation_visible)
