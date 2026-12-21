package dev.valnook.domain.model

import dev.valnook.domain.quote.InstrumentQuoteLink
import dev.valnook.domain.quote.PriceSource
import java.math.BigDecimal

/** [quoteLink]: its codes at the price services, or null when its price is only typed by hand. */
data class Instrument(val id: Long, val name: String, val symbol: String, val typeId: Long,
    val typeName: String, val currency: Currency, val currentPriceE5: Long,
    val currencyLocked: Boolean, val revision: Long, val priceUpdatedAtMs: Long,
    val symbolLocked: Boolean = false, val quoteLink: InstrumentQuoteLink? = null,
    /** Where the newest price came from; a close's date is the trading day, [priceUpdatedAtMs] its start here. */
    val priceSource: PriceSource = PriceSource.MANUAL,
    /**
     * Its price updates daily from Finnhub, so it cannot be set by hand: its own daily update and this device's switch
     * are both on. With the switch off, [quoteLink] still says what the instrument is set to.
     */
    val priceSynced: Boolean = false)

data class FxRate(val sourceCurrency: Currency, val targetCurrency: Currency, val rate: BigDecimal)
enum class AppLanguage { SYSTEM, ZH_HANS, ENGLISH }
enum class GainLossColorScheme { GREEN_GAIN, RED_GAIN }
enum class NavigationItemId { BILLS, ACCOUNTS, WALLET, INVESTMENTS, STATISTICS, CALENDAR, SETTINGS }

data class NavigationConfiguration(
    val order: List<NavigationItemId> = NavigationItemId.entries,
    /** A new install leaves statistics and calendar off the bar so five pages fit; both stay a tap away in settings. */
    val visible: Set<NavigationItemId> =
        NavigationItemId.entries.toSet() - NavigationItemId.STATISTICS - NavigationItemId.CALENDAR
) {
    init {
        require(order.size == NavigationItemId.entries.size && order.toSet() == NavigationItemId.entries.toSet())
        require(NavigationItemId.SETTINGS in visible)
        require(visible.size <= MAX_VISIBLE)
    }

    /** Whether one more page fits on the bar. */
    val canShowMore: Boolean get() = canShowMore(visible.size)

    companion object {
        /** The bar holds at most this many pages, so it never gets crowded as pages are added. */
        const val MAX_VISIBLE = 5

        fun canShowMore(visibleCount: Int, limit: Int = MAX_VISIBLE): Boolean = visibleCount < limit

        fun restore(orderRaw: String?, visibleRaw: String?): NavigationConfiguration {
            fun parse(raw: String?) = raw.orEmpty().split(",").mapNotNull {
                runCatching { NavigationItemId.valueOf(it) }.getOrNull()
            }.distinct()
            val order = parse(orderRaw).toMutableList()
            if (order.isEmpty()) return NavigationConfiguration()
            val visible = parse(visibleRaw).toMutableSet()
            if (NavigationItemId.WALLET !in order) {
                order.add((order.indexOf(NavigationItemId.ACCOUNTS) + 1).coerceAtLeast(0), NavigationItemId.WALLET)
                visible.add(NavigationItemId.WALLET)
            }
            // Bills arrive first on the bar. Only a bar that was full gives up statistics for it; one the user had
            // already thinned keeps statistics where they put it.
            if (NavigationItemId.BILLS !in order) {
                order.add(0, NavigationItemId.BILLS)
                visible.add(NavigationItemId.BILLS)
                if (visible.size > MAX_VISIBLE) visible.remove(NavigationItemId.STATISTICS)
            }
            if (NavigationItemId.CALENDAR !in order) {
                val statsIndex = order.indexOf(NavigationItemId.STATISTICS)
                val settingsIndex = order.indexOf(NavigationItemId.SETTINGS)
                val insertAt = when {
                    statsIndex >= 0 -> statsIndex + 1
                    settingsIndex >= 0 -> settingsIndex
                    else -> order.size
                }
                order.add(insertAt, NavigationItemId.CALENDAR)
            }
            NavigationItemId.entries.filterNot(order::contains).forEach(order::add)
            visible.add(NavigationItemId.SETTINGS)
            return NavigationConfiguration(order,visible)
        }
    }
    val visibleInOrder: List<NavigationItemId> get() = order.filter(visible::contains)
    val hiddenInOrder: List<NavigationItemId> get() = order.filterNot(visible::contains)
}

data class AppSettings(val baseCurrency: Currency? = null, val rates: List<FxRate> = emptyList(), val revision: Long = 0,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val gainLossColors: GainLossColorScheme = GainLossColorScheme.GREEN_GAIN,
    val navigation: NavigationConfiguration = NavigationConfiguration(),
    val ledgerTimeZone: String = "")

/** One transactional snapshot. Totals include all accounts, independently of visible pages. */
data class AssetSnapshot(val accounts: List<SavingsAccount>, val cash: List<CashAccount>,
    val deposits: List<TermDeposit>, val positions: List<Investment>,
    val instruments: List<Instrument>, val settings: AppSettings,
    /** In display order; always contains the default group when read from the database. */
    val groups: List<AccountGroup> = emptyList(),
    val fx: dev.valnook.domain.fx.FxContext = dev.valnook.domain.fx.FxContext())

enum class MissingKind { BASE_CURRENCY, EXCHANGE_RATE, CURRENT_COST, HISTORICAL_COST, INVALID_HISTORY }
data class MissingAmount(val kind: MissingKind, val currencyCode: String? = null, val positionId: Long? = null)
data class ConvertedTotal(val amount: BigDecimal, val currency: Currency?, val missing: Set<MissingAmount>) {
    val complete: Boolean get() = missing.isEmpty()
}
data class AccountAssets(val account: SavingsAccount, val total: ConvertedTotal, val cash: ConvertedTotal,
    val creditBalance: ConvertedTotal, val depositValue: ConvertedTotal, val investmentValue: ConvertedTotal,
    val floating: ConvertedTotal, val realized: ConvertedTotal, val availableCash: ConvertedTotal = cash)
data class AssetOverview(val accounts: List<AccountAssets>, val total: ConvertedTotal, val cash: ConvertedTotal,
    val creditBalance: ConvertedTotal, val depositValue: ConvertedTotal, val investmentValue: ConvertedTotal,
    val floating: ConvertedTotal, val realized: ConvertedTotal, val availableCash: ConvertedTotal = cash)

data class InstrumentAssets(val instrument: Instrument, val marketValue: BigDecimal,
    val floating: BigDecimal?, val realized: BigDecimal?)
