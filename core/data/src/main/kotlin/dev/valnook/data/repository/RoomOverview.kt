package dev.valnook.data.repository

import androidx.room.withTransaction
import dev.valnook.data.audit.AuditRecorder
import dev.valnook.data.database.*
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import java.time.Clock

class RoomOverview(private val db: ValnookDatabase) : OverviewRepository {
    override fun observeSnapshot(): Flow<AssetSnapshot> = db.invalidationTracker.createFlow(
        "savings_accounts", "cash_accounts", "credit_account_profiles", "term_deposits", "investments", "instruments",
        "asset_types", "app_settings", "fx_rates", "account_groups", "fx_rate_history", "fx_local_state",
        "quote_local_state"
    ).map { snapshot() }.flowOn(Dispatchers.IO)

    override fun observeFxContext(): Flow<dev.valnook.domain.fx.FxContext> = db.invalidationTracker.createFlow(
        "app_settings", "fx_rate_history", "fx_local_state"
    ).map { db.withTransaction { db.fxContext(db.fx().baseCurrency()) } }.flowOn(Dispatchers.IO)

    override suspend fun accountIconImage(id: String): ByteArray? = db.accounts().iconImage(id)

    override suspend fun snapshot(): AssetSnapshot = db.withTransaction {
        val rows = db.overview().snapshot()
        val fx = db.fxContext(rows.settings?.base_currency)
        val profiles = rows.creditProfiles.associateBy { it.account_id }
        AssetSnapshot(rows.accounts.map { SavingsAccount(it.id, it.name, it.note, it.revision, AccountIcon(AccountIconType.valueOf(it.icon_type), it.icon_value), it.show_deposit_summary, it.show_investment_summary, it.group_id) },
            rows.cash.map { CashAccount(it.savings_account_id, Currency.of(it.currency_code), it.balance_minor, it.revision,
                it.id, it.name, it.note, it.currency_locked, profiles[it.id]?.toModel(), it.include_in_available_cash, it.show_on_accounts_page) },
            rows.deposits.map { it.toModel() }, rows.positions.map { it.toModel() },
            rows.instruments.map { it.toModel() }, settingsModel(rows.settings, rows.rates), accountGroups(rows.groups), fx)
    }
}

/** The switch and each currency's latest stored day under [base], for [dev.valnook.domain.fx.FxRateResolver]. */
internal suspend fun ValnookDatabase.fxContext(base: String?): dev.valnook.domain.fx.FxContext =
    dev.valnook.domain.fx.FxContext(fx().localState()?.auto_enabled == true,
        if (base == null) emptyMap() else fx().latestHistoryPerQuote(base).associate {
            it.quote_currency to dev.valnook.domain.fx.FxHistoryRate(java.math.BigDecimal(it.rate),
                java.time.LocalDate.ofEpochDay(it.source_date))
        })

/** Databases created without the seed callback (some tests) have no default row; present one anyway. */
private fun accountGroups(rows: List<AccountGroupEntity>): List<AccountGroup> {
    val groups = rows.map { it.toModel() }
    return if (groups.any { it.isDefault }) groups else listOf(AccountGroup(AccountGroup.DEFAULT_ID, "", 0)) + groups
}

/**
 * [systemLanguage] is the device's language, which "System" means. The app passes it in: `Locale.getDefault()`
 * follows the app's own choice, so right after leaving English for "System" it still says English.
 */
class RoomSettings(private val db: ValnookDatabase, private val clock: Clock,
    private val systemLanguage: () -> String = { java.util.Locale.getDefault().language }) : SettingsRepository, SettingsWriter {
    private val audit = AuditRecorder(db, clock)
    override fun observeSettings(): Flow<AppSettings> = db.invalidationTracker.createFlow("app_settings", "fx_rates")
        .map { val (settings, rates) = db.overview().settingsSnapshot()
            settingsModel(settings, rates) }
        .flowOn(Dispatchers.IO)

    override suspend fun applyChange(change: SettingsChange): AppSettings {
        // Settings and pairs share one revision and transaction, avoiding mixed-base snapshots.
        return db.withTransaction {
            val dao = db.overview()
            val auditBefore = audit.settingsJson()
            val previous = dao.settings()
            if ((previous?.revision ?: 0) != change.expectedRevision) throw DomainException(ErrorCode.STALE_RECORD)
            val current = settingsModel(previous, dao.rates())
            val settings = when (change) {
                is SaveFinancialSettings -> current.copy(baseCurrency = change.baseCurrency, rates = change.rates)
                is SaveLanguage -> current.copy(language = change.language)
                is SaveGainLossColors -> current.copy(gainLossColors = change.colors)
                is SaveNavigationConfiguration -> current.copy(navigation = change.configuration)
                is SaveLedgerTimeZone -> {
                    val raw = change.ledgerTimeZone.trim()
                    val canonical = try {
                        if (raw.isEmpty()) throw DomainException(ErrorCode.FORMAT)
                        dev.valnook.data.time.canonicalZoneId(java.time.ZoneId.of(raw).id)
                    } catch (_: java.time.DateTimeException) {
                        throw DomainException(ErrorCode.FORMAT)
                    }
                    current.copy(ledgerTimeZone = canonical)
                }
            }
            settings.baseCurrency?.let { Currency.of(it.code) }
            if (settings.rates.distinctBy { it.sourceCurrency.code to it.targetCurrency.code }.size != settings.rates.size) {
                throw DomainException(ErrorCode.DUPLICATE_CURRENCY)
            }
            settings.rates.forEach {
                Currency.of(it.sourceCurrency.code)
                Currency.of(it.targetCurrency.code)
                if (it.rate.signum() <= 0) throw DomainException(ErrorCode.POSITIVE)
                if (it.rate.stripTrailingZeros().scale() > 12) throw DomainException(ErrorCode.PRECISION)
                if (it.rate.precision() > 40) throw DomainException(ErrorCode.OVERFLOW)
            }
            val zone = settings.ledgerTimeZone.ifBlank {
                if (previous == null) dev.valnook.data.time.canonicalDeviceZoneId() else previous.ledger_time_zone
            }
            val value = SettingsEntity(base_currency = settings.baseCurrency?.code,
                revision = dev.valnook.domain.money.DecimalRules.add(change.expectedRevision, 1),
                language = settings.language.name, gain_loss_scheme = settings.gainLossColors.name,
                navigation_order = settings.navigation.order.joinToString(",") { it.name },
                navigation_visible = settings.navigation.visibleInOrder.joinToString(",") { it.name },
                ledger_time_zone = zone)
            if (previous == null) dao.insertSettings(value) else if (dao.updateSettings(value) != 1)
                throw DomainException(ErrorCode.STALE_RECORD)
            if (change is SaveLanguage) {
                val english = change.language == AppLanguage.ENGLISH ||
                    (change.language == AppLanguage.SYSTEM && systemLanguage() != "zh")
                dao.localizeAccountNames(english)
                dao.localizeAccountNotes(english)
                dao.localizeCashNames(english)
                dao.localizeTypes(english)
                dao.localizeInstruments(english)
                dao.localizeCashNotes(english)
                dao.localizeEntryNotes(english)
                dao.localizeBillNotes(english)
                dao.localizeBillCounterparties(english)
                dao.localizeRecurringBills(english)
                dao.localizeGroups(english)
                dao.localizeWalletCards(english)
                dao.localizeWalletFaces(english)
            }
            if (change is SaveFinancialSettings) {
                // History is per base and never converted across bases; a new base starts over.
                val base = settings.baseCurrency?.code
                if (base != previous?.base_currency) {
                    if (base == null) db.fx().clearHistory() else db.fx().deleteHistoryOutside(base)
                    db.fx().clearSyncRecord()
                }
                dao.clearRates()
                dao.insertRates(settings.rates.map { FxRateEntity(it.sourceCurrency.code, it.targetCurrency.code,
                    it.rate.stripTrailingZeros().toPlainString(), clock.millis()) })
                val state = db.statistics().state()
                if (state != null) {
                    val day = java.time.Instant.ofEpochMilli(state.baseline_at_ms)
                        .atZone(clock.zone).toLocalDate().toEpochDay()
                    db.statistics().invalidate(day)
                }
            }
            audit.recordSetting(change, auditBefore, audit.settingsJson(), clock.millis())
            settings.copy(revision = value.revision, ledgerTimeZone = zone)
        }
    }
}
