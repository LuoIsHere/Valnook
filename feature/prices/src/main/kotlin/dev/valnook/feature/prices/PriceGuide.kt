package dev.valnook.feature.prices

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit
import dev.valnook.designsystem.GuideBody
import dev.valnook.designsystem.GuideLink
import dev.valnook.designsystem.GuidePager
import dev.valnook.designsystem.GuidePoints
import dev.valnook.designsystem.GuideSmall
import dev.valnook.designsystem.GuideTitle
import dev.valnook.designsystem.EODHD_RESET_UTC_HOUR
import dev.valnook.designsystem.PrimaryButton
import dev.valnook.designsystem.utcHourText

/** Whether the price data guide has opened once on this device; the settings page opens it by itself the first time. */
object PriceGuidePrefs {
    private const val FILE = "price_guide"
    private const val SEEN = "seen"

    fun seen(context: Context): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(SEEN, false)

    fun markSeen(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit { putBoolean(SEEN, true) }
    }
}

/** The services' sign-up pages, where the keys come from. */
internal object PriceGuideLinks {
    const val EODHD = "https://eodhd.com/"
    const val FINNHUB = "https://finnhub.io/"
}

private const val PAGES = 4

/** Settings -> Automatic price updates -> Quick start: what to know first, each service's key, then linking instruments. */
@Composable
fun PriceGuideScreen(onDone: () -> Unit) {
    GuidePager(PAGES, "price-guide") { page ->
        when (page) {
            0 -> NoticePage()
            // The free calls start again at 00:00 UTC, named on this device's clock.
            1 -> ServicePage(R.string.prices_guide_eodhd_title, R.string.prices_guide_eodhd_body,
                listOf(R.string.prices_guide_eodhd_step_1, R.string.prices_guide_eodhd_step_2,
                    R.string.prices_guide_step_paste),
                stringResource(R.string.prices_guide_eodhd_free, utcHourText(EODHD_RESET_UTC_HOUR)),
                PriceGuideLinks.EODHD, "price-guide-link-eodhd")
            2 -> ServicePage(R.string.prices_guide_finnhub_title, R.string.prices_guide_finnhub_body,
                listOf(R.string.prices_guide_finnhub_step_1, R.string.prices_guide_finnhub_step_2,
                    R.string.prices_guide_step_paste), stringResource(R.string.prices_guide_finnhub_free),
                PriceGuideLinks.FINNHUB, "price-guide-link-finnhub")
            else -> LinkPage(onDone)
        }
    }
}

@Composable
private fun NoticePage() {
    GuideTitle(stringResource(R.string.prices_guide_notice_title))
    GuidePoints(listOf(R.string.prices_guide_notice_closes, R.string.prices_guide_notice_keys,
        R.string.prices_guide_notice_funds, R.string.prices_guide_notice_personal,
        R.string.prices_guide_notice_affiliation, R.string.prices_guide_notice_storage,
        R.string.prices_guide_notice_network).map { stringResource(it) })
}

@Composable
private fun ServicePage(title: Int, body: Int, steps: List<Int>, free: String, link: String, linkTag: String) {
    GuideTitle(stringResource(title))
    GuideBody(stringResource(body))
    GuidePoints(steps.map { stringResource(it) }, numbered = true)
    GuideSmall(free)
    GuideLink(link.removePrefix("https://").removeSuffix("/"), link, linkTag)
}

@Composable
private fun LinkPage(onDone: () -> Unit) {
    GuideTitle(stringResource(R.string.prices_guide_link_title))
    GuideBody(stringResource(R.string.prices_guide_link_body))
    GuidePoints(listOf(stringResource(R.string.prices_guide_link_auto), stringResource(R.string.prices_guide_link_history)))
    GuideSmall(stringResource(R.string.prices_guide_link_note))
    PrimaryButton(stringResource(R.string.prices_guide_done), onDone, Modifier.fillMaxWidth().testTag("price-guide-done"))
}
