package dev.valnook.feature.ai

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.valnook.designsystem.GuideBody
import dev.valnook.designsystem.GuideLink
import dev.valnook.designsystem.GuidePager
import dev.valnook.designsystem.GuidePoints
import dev.valnook.designsystem.GuideSmall
import dev.valnook.designsystem.GuideTitle
import dev.valnook.designsystem.GuideValue
import dev.valnook.designsystem.PrimaryButton
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The example in the quick start: DeepSeek's values and pages as its documentation gave them on [CHECKED]. Only data:
 * when DeepSeek changes a name or an address, this is the one place to change. Filling it in is the same as typing it.
 */
internal object AiGuideExample {
    val CHECKED: LocalDate = LocalDate.of(2026, 12, 8)
    const val BASE_URL = "https://api.deepseek.com"
    const val MODEL = "deepseek-flash"
    const val EXTRA_PARAMS = ""
    const val THINKING_OFF_PARAMS = """{"thinking": {"type": "disabled"}}"""
    const val THINKING_ON_PARAMS = """{"thinking": {"type": "enabled"}}"""
    const val PLATFORM = "https://platform.deepseek.com/"
    const val API_KEYS = "https://platform.deepseek.com/api_keys"
    private const val DOCS = "https://api-docs.deepseek.com/"

    fun docs(chinese: Boolean) = DOCS + if (chinese) "zh-cn/" else ""
    fun pricing(chinese: Boolean) = docs(chinese) + "quick_start/pricing"
    fun thinking(chinese: Boolean) = docs(chinese) + "guides/thinking_mode"

    /** The form with the example in place of the address, model and parameters; the key is left as it is. */
    fun fill(form: AiConnectionForm) = form.copy(baseUrl = BASE_URL, model = MODEL, extraParams = EXTRA_PARAMS,
        thinkingOffParams = THINKING_OFF_PARAMS, thinkingOnParams = THINKING_ON_PARAMS)

    /** Whether filling it in would replace something already typed: an address, model or parameters of another value. */
    fun replaces(form: AiConnectionForm): Boolean {
        fun differs(typed: String, example: String) = typed.isNotBlank() && typed.trim() != example
        return differs(form.baseUrl, BASE_URL) || differs(form.model, MODEL) || differs(form.extraParams, EXTRA_PARAMS) ||
            differs(form.thinkingOffParams, THINKING_OFF_PARAMS) || differs(form.thinkingOnParams, THINKING_ON_PARAMS)
    }
}

private const val PAGES = 8

/**
 * Settings → AI → Quick start: one card per step, the notice first and the quick setup last. [onFill] asks the AI
 * settings to take the example; nothing is saved from here.
 */
@Composable
fun AiGuideScreen(onFill: () -> Unit) {
    val chinese = LocalConfiguration.current.locales[0].language == "zh"
    GuidePager(PAGES, "ai-guide") { page ->
        when (page) {
            0 -> NoticePage()
            1 -> PreparePage()
            2 -> KeyPage()
            3 -> UrlPage(chinese)
            4 -> ModelPage(chinese)
            5 -> ParamsPage(chinese)
            6 -> CheckPage()
            else -> FillPage(onFill)
        }
    }
}

@Composable
private fun NoticePage() {
    val date = AiGuideExample.CHECKED.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)
        .withLocale(LocalConfiguration.current.locales[0]))
    GuideTitle(stringResource(R.string.ai_guide_notice_title))
    GuidePoints(listOf(stringResource(R.string.ai_guide_notice_service), stringResource(R.string.ai_guide_notice_example),
        stringResource(R.string.ai_guide_notice_checked, date), stringResource(R.string.ai_guide_notice_links),
        stringResource(R.string.ai_guide_notice_costs), stringResource(R.string.ai_guide_notice_key)))
}

@Composable
private fun PreparePage() {
    GuideTitle(stringResource(R.string.ai_guide_prepare_title))
    GuideBody(stringResource(R.string.ai_guide_prepare_body))
    GuidePoints(listOf(stringResource(R.string.ai_guide_prepare_url), stringResource(R.string.ai_guide_prepare_key),
        stringResource(R.string.ai_guide_prepare_model)))
    GuideSmall(stringResource(R.string.ai_guide_prepare_more))
}

@Composable
private fun KeyPage() {
    GuideTitle(stringResource(R.string.ai_guide_key_title))
    GuidePoints(listOf(stringResource(R.string.ai_guide_key_step_1), stringResource(R.string.ai_guide_key_step_2),
        stringResource(R.string.ai_guide_key_step_3), stringResource(R.string.ai_guide_key_step_4)), numbered = true)
    GuideSmall(stringResource(R.string.ai_guide_key_note))
    GuideLink(stringResource(R.string.ai_guide_link_platform), AiGuideExample.PLATFORM, "ai-guide-link-platform")
    GuideLink(stringResource(R.string.ai_guide_link_api_keys), AiGuideExample.API_KEYS, "ai-guide-link-api-keys")
}

@Composable
private fun UrlPage(chinese: Boolean) {
    GuideTitle(stringResource(R.string.ai_guide_url_title))
    GuideBody(stringResource(R.string.ai_guide_url_body))
    GuideValue(null, AiGuideExample.BASE_URL, "ai-guide-value-url")
    GuideSmall(stringResource(R.string.ai_guide_url_note))
    GuideSmall(stringResource(R.string.ai_guide_url_cleartext))
    GuideLink(stringResource(R.string.ai_guide_link_docs), AiGuideExample.docs(chinese), "ai-guide-link-docs")
}

@Composable
private fun ModelPage(chinese: Boolean) {
    GuideTitle(stringResource(R.string.ai_guide_model_title))
    GuideBody(stringResource(R.string.ai_guide_model_body))
    GuideValue(stringResource(R.string.ai_guide_model_example), AiGuideExample.MODEL, "ai-guide-value-model")
    GuideSmall(stringResource(R.string.ai_guide_model_note))
    GuideLink(stringResource(R.string.ai_guide_link_pricing), AiGuideExample.pricing(chinese), "ai-guide-link-pricing")
}

@Composable
private fun ParamsPage(chinese: Boolean) {
    GuideTitle(stringResource(R.string.ai_guide_params_title))
    GuideBody(stringResource(R.string.ai_guide_params_body))
    GuideBody(stringResource(R.string.ai_guide_params_extra))
    GuideBody(stringResource(R.string.ai_guide_params_off))
    GuideValue(null, AiGuideExample.THINKING_OFF_PARAMS, "ai-guide-value-thinking-off")
    GuideBody(stringResource(R.string.ai_guide_params_on))
    GuideValue(null, AiGuideExample.THINKING_ON_PARAMS, "ai-guide-value-thinking-on")
    GuideSmall(stringResource(R.string.ai_guide_params_note))
    GuideLink(stringResource(R.string.ai_guide_link_thinking), AiGuideExample.thinking(chinese), "ai-guide-link-thinking")
}

@Composable
private fun CheckPage() {
    GuideTitle(stringResource(R.string.ai_guide_check_title))
    GuideBody(stringResource(R.string.ai_guide_check_body))
    GuidePoints(listOf(stringResource(R.string.ai_guide_check_required), stringResource(R.string.ai_guide_check_optional)))
    GuideSmall(stringResource(R.string.ai_guide_check_fail))
    GuideSmall(stringResource(R.string.ai_guide_check_enable))
}

@Composable
private fun FillPage(onFill: () -> Unit) {
    GuideTitle(stringResource(R.string.ai_guide_fill_title))
    GuideBody(stringResource(R.string.ai_guide_fill_body))
    GuideValue(stringResource(R.string.ai_base_url), AiGuideExample.BASE_URL, "ai-guide-fill-url")
    GuideValue(stringResource(R.string.ai_model), AiGuideExample.MODEL, "ai-guide-fill-model")
    GuideValue(stringResource(R.string.ai_extra_params), AiGuideExample.EXTRA_PARAMS, "ai-guide-fill-extra")
    GuideValue(stringResource(R.string.ai_thinking_off_params), AiGuideExample.THINKING_OFF_PARAMS, "ai-guide-fill-thinking-off")
    GuideValue(stringResource(R.string.ai_thinking_on_params), AiGuideExample.THINKING_ON_PARAMS, "ai-guide-fill-thinking-on")
    GuideSmall(stringResource(R.string.ai_guide_fill_after))
    PrimaryButton(stringResource(R.string.ai_guide_fill), onFill, Modifier.fillMaxWidth().testTag("ai-guide-fill"))
    GuideLink(stringResource(R.string.ai_guide_link_platform), AiGuideExample.PLATFORM, "ai-guide-fill-platform")
}
