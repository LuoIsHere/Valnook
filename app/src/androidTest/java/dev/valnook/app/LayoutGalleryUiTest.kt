package dev.valnook.app

import androidx.compose.ui.test.*
import androidx.compose.ui.Modifier
import androidx.test.platform.io.PlatformTestStorageRegistry
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import org.junit.*
import org.junit.Assert.*
import kotlinx.coroutines.runBlocking
import dev.valnook.app.di.AppSessionManager
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.designsystem.*
import dev.valnook.feature.accounts.AccountsContent
import dev.valnook.feature.cash.CashContent
import dev.valnook.feature.cash.CashEntryDetailContent
import dev.valnook.feature.deposits.DepositsContent
import dev.valnook.feature.deposits.DepositDetailContent
import dev.valnook.feature.investments.HoldingRow
import dev.valnook.feature.investments.TradeDetailContent
import java.time.LocalDate
import java.util.UUID
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.core.designsystem.R as DesignR

/**
 * Screens and components rendered on their own at narrow and wide widths, light and dark, and with large text: nothing
 * is cut off, misaligned or out of reach.
 */
@HiltAndroidTest
class LayoutGalleryUiTest {
    @get:Rule(order=0) val hilt=HiltAndroidRule(this)
    @get:Rule(order=1) val rule=createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions:AppSessionManager
    private val graph get()=sessions.session.value.graph
    @Before fun prepare(){hilt.inject();rule.useAppWindow()}
    private fun show_scene(name:String,content:@Composable ()->Unit) {
        rule.runOnUiThread {rule.activity.setContent {key(name){content()}}}
    }
    private fun shot(name:String,tag:String?=null,expected_width:Int?=null) {
        rule.waitForIdle()
        if(expected_width==null&&!TestShots.enabled)return
        val node=if(tag==null)rule.onRoot() else rule.onNodeWithTag(tag)
        var captured:Bitmap?=null
        repeat(3) {attempt->
            if(captured==null) {
                rule.waitForIdle()
                try {captured=node.captureToImage().asAndroidBitmap()}
                catch(error:AssertionError) {
                    if(error.message!="Failed waiting for PixelCopy!" || attempt==2)throw error
                }
            }
        }
        val bitmap=requireNotNull(captured)
        if(TestShots.enabled)PlatformTestStorageRegistry.getInstance().openOutputFile("$name.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        assertTrue(bitmap.width>0&&bitmap.height>0)
        if(expected_width!=null)assertEquals(expected_width,bitmap.width)
    }
    /**
     * The scrolling list on screen. Swipeable tabs keep the pages beside the shown one composed, off to the side, so
     * a page can hold more than one list: the one whose left edge is on screen is the one showing.
     */
    private fun shownList(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val width = rule.onAllNodes(androidx.compose.ui.test.isRoot()).onFirst().fetchSemanticsNode().size.width
        val shown = rule.onAllNodes(matcher).fetchSemanticsNodes().firstOrNull {
            it.boundsInRoot.width > 0f && it.boundsInRoot.left >= 0f && it.boundsInRoot.left < width
        } ?: return rule.onNode(matcher)
        return rule.onNode(SemanticsMatcher("node ${shown.id}") { it.id == shown.id })
    }
    @Test fun synthetic_gallery_light_dark_narrow_wide_and_large_text() {
        val a=listOf(SavingsAccount(1,"合成账户 · 很长的账户名称与备注","当前持有的多币种资产"))
        val balances=listOf(
            CashBalance(1,Currency.of("CNY"),Long.MAX_VALUE,1,id=1,name="合成人民币"),
            CashBalance(1,Currency.of("JPY"),0,1,id=2,name="合成日元")
        )
        val deposits=listOf(TermDeposit(1,1,Currency.of("CNY"),1000000,R.parse_e8("3"),
            LocalDate.parse("2026-01-01").toEpochDay(),LocalDate.parse("2026-04-01").toEpochDay(),7397,false,true,null))
        val asset=Investment(1,1,1,"合成基金","一项名称非常长的合成投资资产","TEST-VERY-LONG-SYMBOL-1234567890123456789012345678901234567890",Currency.of("USD"),R.parse_e8("38.991"),R.parse_e8("26.1161"),0,remainingCost="1000",realizedProfit="0")
        // The narrowest and widest at large text (where the actions must still be reachable) and the width whose symbol
        // must ellipsize; theme changes nothing measured here, so the dark one is a single extra scene.
        for((dark,size,scale) in listOf(Triple(false,320 to 720,2f),Triple(false,420 to 900,1f),Triple(false,840 to 360,2f),
            Triple(true,320 to 720,2f))) {
            val (width,height)=size
            val density=if(width<=420)2f else 1f
            val name="gallery-${if(dark)"dark" else "light"}-$width-$scale"
            show_scene(name) {
                CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                    ValnookTheme(dark) {
                        Box(Modifier.fillMaxSize()) {
                        Box(Modifier.width(width.dp).height(height.dp).testTag("gallery")) {
                            androidx.compose.foundation.lazy.LazyColumn(contentPadding=PaddingValues(Space.md)) {
                                item{androidx.compose.material3.Text(a.first().name,style=androidx.compose.material3.MaterialTheme.typography.titleLarge)}
                                item{androidx.compose.material3.Text(a.first().note)}
                                item{AmountText(R.format_display(balances.first().balance_minor,2),"CNY")}
                                item{HoldingRow(asset,{})}
                                item{EmptyState("合成空状态")}
                            }
                        }
                        }
                    }
                }
            }
            val codeLayouts = mutableListOf<TextLayoutResult>()
            val symbolNode = rule.onNodeWithTag("holding-symbol-1", useUnmergedTree = true)
            symbolNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(codeLayouts)) }
            assertEquals(1, codeLayouts.single().lineCount)
            if (width == 420 && scale == 1f) assertTrue(codeLayouts.single().isLineEllipsized(0))
            val codeBounds = symbolNode.fetchSemanticsNode().boundsInRoot
            val currencyNode = rule.onNodeWithTag("holding-currency-1", useUnmergedTree = true).assertTextEquals("USD")
            val currencyBounds = currencyNode.fetchSemanticsNode().boundsInRoot
            assertEquals(codeBounds.top, currencyBounds.top, 1f)
            assertTrue(codeBounds.right <= currencyBounds.left)
            shot(name,"gallery",(width*density).toInt())
            show_scene("accounts-$name") {
                CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                    ValnookTheme(dark) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.width(width.dp).height(height.dp).testTag("account-cards")) {
                                val snapshot = AssetSnapshot(a, balances, emptyList(), emptyList(), emptyList(), AppSettings(Currency.of("CNY")))
                                AccountsContent(dev.valnook.domain.calculation.AssetValuation.calculate(snapshot), {})
                            }
                        }
                    }
                }
            }
            shot("account-cards-${if(dark)"dark" else "light"}-$width-$scale", "account-cards", (width*density).toInt())
            show_scene("cash-$name") {
                CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                    ValnookTheme(dark) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.width(width.dp).height(height.dp).testTag("cash-cards")) {
                                CashContent(balances,on_open={})
                            }
                        }
                    }
                }
            }
            shot("cash-cards-${if(dark)"dark" else "light"}-$width-$scale","cash-cards",(width*density).toInt())
            show_scene("detail-$name") {
                CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                    ValnookTheme(dark) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.width(width.dp).height(height.dp).testTag("cash-detail")) {
                                CashEntryDetailContent(CashEntry(1,1,Currency.of("USD"),-123456789,graph.clock.millis(),
                                    CashSource.CASH_SET,null,null,"一条较长的备注，用于验证窄屏和大字体下的信息完整显示。",1),a.first().name,on_edit={})
                            }
                        }
                    }
                }
            }
            shot("cash-detail-${if(dark)"dark" else "light"}-$width-$scale","cash-detail",(width*density).toInt())
            val editCash = rule.activity.getString(dev.valnook.core.designsystem.R.string.edit_cash_change)
            shownList(hasScrollAction()).performScrollToNode(hasText(editCash))
            rule.onNodeWithText(editCash).assertIsDisplayed()
            if(width in listOf(320,840)&&scale==2f) {
                show_scene("trade-detail-$name") {
                    CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                        ValnookTheme(dark) {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.width(width.dp).height(height.dp).testTag("trade-detail")) {
                                    TradeDetailContent(asset,Trade(1,1,Direction.BUY,R.parse_e8("10000"),R.parse_e8("120"),
                                        120000000,Currency.of("USD"),true,graph.clock.millis()),a.first().name,{},{})
                                }
                            }
                        }
                    }
                }
                shot("trade-detail-${if(dark)"dark" else "light"}-$width-$scale","trade-detail",(width*density).toInt())
                for(label in listOf(
                    rule.activity.getString(dev.valnook.core.designsystem.R.string.edit_trade),
                    rule.activity.getString(dev.valnook.core.designsystem.R.string.delete_trade)
                )) {
                    shownList(hasScrollAction()).performScrollToNode(hasText(label))
                    rule.onNodeWithText(label).assertIsDisplayed()
                }
                show_scene("deposit-detail-$name") {
                    CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                        ValnookTheme(dark) {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.width(width.dp).height(height.dp).testTag("deposit-detail")) {
                                    DepositDetailContent(TermDeposit(1,1,Currency.of("CNY"),123456789,R.parse_e8("3"),
                                        LocalDate.parse("2026-01-01").toEpochDay(),LocalDate.parse("2026-04-01").toEpochDay(),913242,false,true,null),
                                        LocalDate.parse("2026-09-30").toEpochDay(),a.first().name,{},{})
                                }
                            }
                        }
                    }
                }
                shot("deposit-detail-${if(dark)"dark" else "light"}-$width-$scale","deposit-detail",(width*density).toInt())
                for(label in listOf(
                    rule.activity.getString(dev.valnook.core.designsystem.R.string.edit_deposit),
                    rule.activity.getString(dev.valnook.core.designsystem.R.string.close_deposit)
                )) {
                    shownList(hasScrollAction()).performScrollToNode(hasText(label))
                    rule.onNodeWithText(label).assertIsDisplayed()
                }
            }
        }
        show_scene("accounts-empty"){ValnookTheme{AccountsContent(dev.valnook.domain.calculation.AssetValuation.calculate(AssetSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), AppSettings())), {})}};shot("accounts-empty")
        show_scene("deposits-gallery"){ValnookTheme{DepositsContent(deposits,LocalDate.parse("2026-04-01").toEpochDay(),{},{})}};shot("deposits-gallery")
    }

    @Test fun account_detail_tabs_fit_narrow_dark_layout_with_large_text() {
        val account_id=runBlocking{graph.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"合成账户 A","仅测试数据",emptyList())).id}
        val vm = dev.valnook.feature.accounts.AccountsViewModel(graph.overview)
        rule.runOnUiThread {
            rule.activity.setContent {
                ValnookTheme(dark_theme = true) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                        Box(Modifier.fillMaxSize()) {
                        Box(Modifier.width(320.dp).fillMaxHeight().testTag("narrow-account-detail")) {
                            dev.valnook.feature.accounts.AccountDetailScreen(vm, account_id,
                                dev.valnook.feature.accounts.AccountDetailSection.ACCOUNTS,
                                cashContent = { androidx.compose.material3.Text("Cash content") },
                                depositContent = { androidx.compose.material3.Text("Deposit content") },
                                investmentContent = { androidx.compose.material3.Text("Investment content") })
                        }
                        }
                    }
                }
            }
        }
        rule.waitUntil(5000) { rule.onAllNodesWithTag("account-detail-tabs").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(320f * rule.activity.resources.displayMetrics.density,
            rule.onNodeWithTag("narrow-account-detail").fetchSemanticsNode().boundsInRoot.width, 0.1f)
        listOf("ACCOUNTS", "DEPOSITS", "INVESTMENTS").forEach {
            rule.onNodeWithTag("account-section-$it").assertIsDisplayed().performClick().assertIsSelected()
        }
        shot("account-detail-narrow-dark-large-text", "narrow-account-detail")
        val englishConfig = android.content.res.Configuration(rule.activity.resources.configuration).apply {
            setLocale(java.util.Locale.ENGLISH)
        }
        val englishContext = rule.activity.createConfigurationContext(englishConfig)
        rule.runOnUiThread {
            rule.activity.setContent {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides englishContext,
                    androidx.compose.ui.platform.LocalConfiguration provides englishConfig,
                    LocalDensity provides Density(rule.activity.resources.displayMetrics.density, 1.3f)) {
                    ValnookTheme(dark_theme = false) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.width(320.dp).fillMaxHeight().testTag("english-account-detail")) {
                                dev.valnook.feature.accounts.AccountDetailScreen(vm, account_id,
                                    dev.valnook.feature.accounts.AccountDetailSection.ACCOUNTS,
                                    cashContent = { androidx.compose.material3.Text("Cash content") },
                                    depositContent = { androidx.compose.material3.Text("Deposit content") },
                                    investmentContent = { androidx.compose.material3.Text("Investment content") })
                            }
                        }
                    }
                }
            }
        }
        listOf("Accounts", "Deposits", "Investments").forEach { label ->
            val layouts = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText(label, substring = true).assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse("Tab label should fit at 320dp: $label", layouts.single().multiParagraph.didExceedMaxLines)
        }
        rule.onNodeWithTag("account-section-DEPOSITS").performClick().assertIsSelected()
        shot("account-detail-narrow-english-light-large-text", "english-account-detail")
    }

    @Test fun long_reorder_list_auto_scrolls_while_dragging_without_losing_items() {
        val initial = (1..30).map { it.toString() }
        val ordered = androidx.compose.runtime.mutableStateOf(initial)
        var commits = 0
        rule.runOnUiThread {
            rule.activity.setContent {
                ValnookTheme {
                    Box(Modifier.fillMaxSize()) {
                    Box(Modifier.width(320.dp).height(420.dp).padding(top = 40.dp)) {
                        ReorderList(ordered.value.map { ReorderItem(it, "Account $it") }, { commits++; ordered.value = it },
                            "Reorder", "Move up", "Move down", Modifier.fillMaxSize().testTag("long-sort-list"))
                    }
                    }
                }
            }
        }
        rule.waitForIdle()
        val from = rule.onNodeWithTag("sort-handle-1").fetchSemanticsNode().boundsInRoot.center
        val bottom = rule.onNodeWithTag("long-sort-list").fetchSemanticsNode().boundsInRoot.bottom - 30f
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("sort-handle-1").performTouchInput {
                down(center)
                moveTo(center + androidx.compose.ui.geometry.Offset(0f, bottom - from.y))
            }
            repeat(180) {
                rule.mainClock.advanceTimeByFrame()
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            }
        } finally {
            rule.onNodeWithTag("long-sort-list").performTouchInput { up() }
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertEquals(initial.toSet(), ordered.value.toSet())
        assertEquals(initial.size, ordered.value.size)
        shot("account-sort-long-list", "long-sort-list")
        assertTrue("Dragged row should move beyond the initially visible rows (commits=$commits): ${ordered.value}", ordered.value.indexOf("1") > 7)
    }

    @Test fun input_outlines_align_with_large_fonts_at_two_widths() {
        for((width,height) in listOf(320 to 720,840 to 360))for(scale in listOf(1f,2f)) {
            val density=if(width<=420)2f else 1f
            show_scene("inputs-$width-$scale") {
                CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                    ValnookTheme {
                        Box(Modifier.fillMaxSize()) {
                        Box(Modifier.width(width.dp).height(height.dp).testTag("inputs")) {
                            FormLayout("参数输入",false,true,{}) {
                                CurrencyChoice("USD",{},options=Currency.supported.map{it.code to it.name})
                                Field("当前余额","1234567.89",{})
                                DateField("记账日期","2026-09-01",{})
                                TimeField("记账时间","15:30",{})
                                CheckboxRow("联动该账户现金",true,{})
                            }
                        }
                        }
                    }
                }
            }
            val currency=rule.onNodeWithTag("input-币种").getUnclippedBoundsInRoot()
            val amount=rule.onNodeWithTag("input-当前余额").getUnclippedBoundsInRoot()
            assertEquals(currency.left.value,amount.left.value,0.1f)
            assertEquals(currency.right.value-currency.left.value,amount.right.value-amount.left.value,0.1f)
            assertEquals(currency.bottom.value-currency.top.value,amount.bottom.value-amount.top.value,0.1f)
            shot("inputs-$width-$scale","inputs",(width*density).toInt())
            rule.onNodeWithTag("checkbox-label-联动该账户现金", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            val checkbox = rule.onNodeWithTag("checkbox-control-联动该账户现金", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val checkboxLabel = rule.onNodeWithTag("checkbox-label-联动该账户现金", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(checkbox.center.y, checkboxLabel.center.y, 1f)
            if (width in listOf(320,840) && scale == 2f) shot("checkbox-alignment-$width", "inputs", (width*density).toInt())
            rule.onNodeWithText(rule.activity.getString(DesignR.string.save)).performScrollTo().assertIsDisplayed()
        }
    }
}
