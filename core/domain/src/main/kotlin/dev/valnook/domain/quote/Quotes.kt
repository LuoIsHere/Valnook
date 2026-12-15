package dev.valnook.domain.quote

/** The two price data services. EODHD gives history and other markets, on request only; Finnhub gives US closes daily. */
enum class QuoteProviderId { EODHD, FINNHUB }

/**
 * Where a recorded price came from; stored by name with each price. [MANUAL] is typed by hand (and every price from
 * before sources were recorded), [TRADE] is a trade's price set as the current one, the others came from a service.
 */
enum class PriceSource {
    MANUAL, TRADE, EODHD, FINNHUB;

    companion object {
        fun of(provider: QuoteProviderId): PriceSource = when (provider) {
            QuoteProviderId.EODHD -> EODHD
            QuoteProviderId.FINNHUB -> FINNHUB
        }
    }
}

/**
 * Which codes an instrument has at the price services: [eodhdSymbol] as EODHD writes it ("SPY.US", "600519.SHG"),
 * [finnhubSymbol] as Finnhub writes it ("SPY"). [autoUpdate] fetches Finnhub's close every trading day, so it needs a
 * Finnhub code; an instrument with neither code has no link at all, not an empty one. [eodhdCurrency] is the currency
 * EODHD prices its code in, as it writes it ("USD", "GBX" for pence); null when it was never told. Finnhub's is always
 * [QuoteRules.FINNHUB_CURRENCY].
 */
data class InstrumentQuoteLink(val eodhdSymbol: String?, val finnhubSymbol: String?, val autoUpdate: Boolean,
    val eodhdCurrency: String? = null) {
    init {
        require(eodhdSymbol != null || finnhubSymbol != null) { "a link names at least one code" }
        require(!autoUpdate || finnhubSymbol != null) { "daily updates come from Finnhub" }
        require(listOfNotNull(eodhdSymbol, finnhubSymbol).all(QuoteRules::isSymbol)) { "a code a service could have" }
        require(eodhdCurrency == null || (eodhdSymbol != null && QuoteRules.isCurrency(eodhdCurrency))) {
            "a currency belongs to EODHD's code"
        }
    }
}

/** One market close: the trading day, counted in days from 1970-01-01, and the price with five decimals. */
data class QuotedClose(val epochDay: Long, val priceE5: Long)
