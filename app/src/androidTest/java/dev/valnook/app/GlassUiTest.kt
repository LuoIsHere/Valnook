package dev.valnook.app

import android.graphics.Bitmap
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.designsystem.*
import dev.valnook.domain.calculation.AssetValuation
import dev.valnook.domain.model.*
import dev.valnook.feature.accounts.AccountsContent
import dev.valnook.app.di.DemoDataSeeder
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.domain.model.AppearanceSettings
import javax.inject.Inject
import dev.valnook.domain.repository.CashBalanceChange
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveBill
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@HiltAndroidTest
class GlassUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Inject lateinit var db: dev.valnook.data.database.ValnookDatabase
    @Before fun prepare() { hilt.inject(); rule.useAppWindow() }

    /** A scrolled root page folds the bar to one tab; open it before choosing another page, as a person would. */
    private fun openNavigation() {
        if (rule.onAllNodesWithTag("navigation-expand").fetchSemanticsNodes().isEmpty()) return
        rule.onNodeWithTag("navigation-expand").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("navigation-expand").fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
    }
    private fun scene(content: @Composable () -> Unit) {
        rule.runOnUiThread { rule.activity.setContent(content = content) }
        rule.waitForIdle()
    }

    private fun save(name: String, bitmap: Bitmap) {
        if (!TestShots.enabled) return
        PlatformTestStorageRegistry.getInstance().openOutputFile("$name.png").use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun root_glass_gallery_preserves_readable_overlays_in_both_themes() {
        val activity = rule.activity
        val graph = sessions.session.value.graph
        runBlocking { DemoDataSeeder(graph, graph.clock).seed() }
        for (dark in listOf(false, true)) {
            val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
            }
            scene {
                CompositionLocalProvider(LocalConfiguration provides configuration) {
                    key(dark) { ValnookRoot(sessions, webAdmin) }
                }
            }
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("accounts-month-trend").fetchSemanticsNodes().isNotEmpty() }
            val theme = if (dark) "dark" else "light"
            rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
            save("root-$theme-accounts", rule.onRoot().captureToImage().asAndroidBitmap())
            val page = rule.onNodeWithTag("accounts-list").fetchSemanticsNode().boundsInWindow
            val toolbar = rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInWindow
            val capsule = rule.onNodeWithTag("root-capsule").fetchSemanticsNode().boundsInWindow
            assertTrue("Viewport must extend behind both overlays", page.top < toolbar.bottom && page.bottom > capsule.bottom)
            rule.onNodeWithTag("accounts-list").performTouchInput { swipeUp(durationMillis = 450) }
            rule.mainClock.advanceTimeBy(500)
            rule.onNodeWithTag("root-toolbar-background").assertExists()
            assertEquals(toolbar, rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInWindow)
            save("root-$theme-scrolled", rule.onRoot().captureToImage().asAndroidBitmap())
            openNavigation()
            rule.onNodeWithTag("nav-investments").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("investment-month-trend").fetchSemanticsNodes().isNotEmpty() }
            rule.mainClock.advanceTimeBy(200)
            rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
            save("root-$theme-investments", rule.onRoot().captureToImage().asAndroidBitmap())
            rule.onNodeWithTag("nav-accounts").performClick()
            rule.mainClock.advanceTimeBy(200)
            rule.onNodeWithTag("root-toolbar-background").assertExists()
            repeat(4) { rule.onNodeWithTag("accounts-list").performTouchInput {
                // The viewport extends behind the toolbar: start below its hit area.
                swipe(Offset(center.x, height * .35f), Offset(center.x, height * .85f), 200)
            } }
            rule.mainClock.advanceTimeBy(500)
            rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
            rule.onNodeWithTag("nav-settings").performClick()
            save("root-$theme-settings", rule.onRoot().captureToImage().asAndroidBitmap())
        }
    }

    @Test fun the_bills_filter_bar_takes_the_title_bar_background_while_the_list_scrolls() =
        filterBarMatchesTitleBar(AppearanceSettings.Classic, tolerance = 2)

    /**
     * Under liquid glass the Bills filter bar is promoted into the progressive gradient top bar: bills glide behind
     * both bars with a smooth transition across the toolbar-to-filter boundary and no flat opaque band.
     */
    @Test fun under_liquid_glass_the_bills_filter_bar_stays_close_to_the_title_bar() {
        val graph = sessions.session.value.graph
        runBlocking {
            val account = graph.commands.execute(SaveAccount(java.util.UUID.randomUUID().toString(), null, null,
                "Synthetic Bank", "", listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Synthetic card")))).id
            val cash = db.cash().accountIds(account).single()
            val food = graph.bills!!.observeCategories().first().single { it.builtinKey == "food" }.id
            repeat(40) { index ->
                graph.commands.execute(SaveBill(java.util.UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                    graph.clock.millis() - index * 60_000L, 1_000, "CNY", 0, cash, 1_000, categoryId = food)))
            }
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveNavigationConfiguration(settings.revision,
                NavigationConfiguration(NavigationItemId.entries, setOf(NavigationItemId.BILLS, NavigationItemId.ACCOUNTS,
                    NavigationItemId.SETTINGS))))
        }
        scene { ValnookRoot(sessions, webAdmin, AppearanceSettings()) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("nav-bills").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("nav-bills").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("bills-filter-bar").fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(500)
        scrollListSlowly("bills-list")
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertExists()
        val bar = rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInWindow
        val filters = rule.onNodeWithTag("bills-filter-bar").fetchSemanticsNode().boundsInWindow
        val listBounds = rule.onNodeWithTag("bills-list").fetchSemanticsNode().boundsInWindow
        assertTrue("Bills list must extend behind promoted filter bar", listBounds.top < filters.bottom)
        assertTrue("Promoted filter bar must sit directly under toolbar", filters.top >= bar.bottom - 2f)
        val image = rule.onRoot().captureToImage().asAndroidBitmap()
        try {
            val x = image.width / 2
            val barBottom = image.getPixel(x, (bar.bottom.toInt() - 2).coerceIn(0, image.height - 1))
            val filterTop = image.getPixel(x, ((bar.bottom + filters.top) / 2f).toInt().coerceIn(0, image.height - 1))
            val distance = listOf(16, 8, 0).maxOf { shift ->
                kotlin.math.abs((barBottom shr shift and 0xFF) - (filterTop shr shift and 0xFF))
            }
            val hex = { color: Int -> Integer.toHexString(color) }
            assertTrue("Progressive scrim seam must stay smooth: bar=${hex(barBottom)} filter=${hex(filterTop)} dist=$distance",
                distance <= 24)
        } finally {
            image.recycle()
        }
    }

    /**
     * Leaving or re-entering Bills under liquid glass must keep the month summary at the exact same vertical offset
     * on every frame of the transition, without flashing upward while the promoted filter bar changes.
     */
    @Test fun leaving_bills_under_liquid_glass_keeps_summary_position_steady() {
        val graph = sessions.session.value.graph
        runBlocking {
            val account = graph.commands.execute(SaveAccount(java.util.UUID.randomUUID().toString(), null, null,
                "Synthetic Bank", "", listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Synthetic card")))).id
            val cash = db.cash().accountIds(account).single()
            val food = graph.bills!!.observeCategories().first().single { it.builtinKey == "food" }.id
            repeat(5) { index ->
                graph.commands.execute(SaveBill(java.util.UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                    graph.clock.millis() - index * 60_000L, 1_000, "CNY", 0, cash, 1_000, categoryId = food)))
            }
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveNavigationConfiguration(settings.revision,
                NavigationConfiguration(NavigationItemId.entries, setOf(NavigationItemId.BILLS, NavigationItemId.ACCOUNTS,
                    NavigationItemId.SETTINGS))))
        }
        scene { ValnookRoot(sessions, webAdmin, AppearanceSettings()) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("nav-bills").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("nav-bills").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag("bills-filter-bar").fetchSemanticsNodes().isNotEmpty() &&
                rule.onAllNodesWithTag("bills-month-summary").fetchSemanticsNodes().isNotEmpty()
        }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
        val beforeTop = rule.onNodeWithTag("bills-month-summary").fetchSemanticsNode().boundsInWindow.top

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("nav-accounts").performClick()
            repeat(6) { frame ->
                rule.mainClock.advanceTimeBy(16)
                val nodes = rule.onAllNodesWithTag("bills-month-summary").fetchSemanticsNodes()
                if (nodes.isNotEmpty()) {
                    val top = nodes.first().boundsInWindow.top
                    assertTrue("Exit frame $frame shifted bills-month-summary: before=$beforeTop now=$top",
                        kotlin.math.abs(top - beforeTop) <= 2f)
                }
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("accounts-list").fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(500)

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("nav-bills").performClick()
            repeat(10) { frame ->
                rule.mainClock.advanceTimeBy(16)
                val nodes = rule.onAllNodesWithTag("bills-month-summary").fetchSemanticsNodes()
                if (nodes.isNotEmpty()) {
                    val top = nodes.first().boundsInWindow.top
                    assertTrue("Enter frame $frame shifted bills-month-summary: before=$beforeTop now=$top",
                        kotlin.math.abs(top - beforeTop) <= 2f)
                }
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    private fun scrollListSlowly(tag: String) {
        rule.onNodeWithTag(tag).performTouchInput {
            val start = Offset(center.x, height * 0.78f)
            val end = Offset(center.x, height * 0.35f)
            down(start)
            for (step in 1..12) {
                moveTo(start + (end - start) * (step / 12f), delayMillis = 20)
            }
            advanceEventTime(120)
            up()
        }
    }

    private fun filterBarMatchesTitleBar(appearance: AppearanceSettings, tolerance: Int) {
        val graph = sessions.session.value.graph
        runBlocking {
            // Enough bills today for the list to scroll.
            val account = graph.commands.execute(SaveAccount(java.util.UUID.randomUUID().toString(), null, null,
                "Synthetic Bank", "", listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Synthetic card")))).id
            val cash = db.cash().accountIds(account).single()
            val food = graph.bills!!.observeCategories().first().single { it.builtinKey == "food" }.id
            repeat(40) { index ->
                graph.commands.execute(SaveBill(java.util.UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                    graph.clock.millis() - index * 60_000L, 1_000, "CNY", 0, cash, 1_000, categoryId = food)))
            }
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveNavigationConfiguration(settings.revision,
                NavigationConfiguration(NavigationItemId.entries, setOf(NavigationItemId.BILLS, NavigationItemId.ACCOUNTS,
                    NavigationItemId.SETTINGS))))
        }
        scene { ValnookRoot(sessions, webAdmin, appearance) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("nav-bills").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("nav-bills").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("bills-filter-bar").fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(500)
        // One pixel of the bar just above its edge, one in the gap between the bar and the filter chips: no text there.
        fun pixels(): Pair<Int, Int> {
            val bar = rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInWindow
            val filters = rule.onNodeWithTag("bills-filter-bar").fetchSemanticsNode().boundsInWindow
            val image = rule.onRoot().captureToImage().asAndroidBitmap()
            val x = image.width / 2
            return image.getPixel(x, bar.bottom.toInt() - 2) to image.getPixel(x, ((bar.bottom + filters.top) / 2).toInt())
        }
        fun distance(a: Int, b: Int) =
            listOf(16, 8, 0).maxOf { shift -> kotlin.math.abs((a shr shift and 0xFF) - (b shr shift and 0xFF)) }
        fun near(a: Int, b: Int, within: Int) = distance(a, b) <= within
        val before = pixels().second
        rule.onNodeWithTag("bills-list").performTouchInput { swipeUp(durationMillis = 450) }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertExists()
        val (bar, header) = pixels()
        val hex = { color: Int -> Integer.toHexString(color) }
        // Clear glass tints the page only a little, so the header moves only a few steps: towards the bar.
        assertTrue("The header must take the bar's background: ${hex(before)} -> ${hex(header)}, bar ${hex(bar)}",
            distance(header, bar) < distance(before, bar))
        assertTrue("Bar ${hex(bar)} and header ${hex(header)} must read as one", near(bar, header, tolerance))
    }

    /**
     * The glowing page shows its three lights where the page itself shows (left, right and bottom edges, outside the
     * cards, and behind the clear title bar), and turns back to the plain colour when the glow is off.
     */
    @Test fun a_glowing_page_shows_its_lights_and_turns_plain_without_them() {
        val appearance = mutableStateOf(AppearanceSettings(pageGlow = true))
        scene { ValnookRoot(sessions, webAdmin, appearance.value) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("root-capsule").fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(500)
        val plain = rule.activity.window.decorView.let { view ->
            val night = view.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
            if (night == android.content.res.Configuration.UI_MODE_NIGHT_YES) 0xFF111113.toInt() else 0xFFF2F2F4.toInt()
        }
        fun spots(): List<Int> {
            val image = rule.onRoot().captureToImage().asAndroidBitmap()
            val w = image.width
            val h = image.height
            return listOf(image.getPixel(2, (h * .06f).toInt()), image.getPixel(w - 3, (h * .44f).toInt()),
                image.getPixel(2, (h * .97f).toInt())).also {
                save("glow-${if (appearance.value.pageGlow) "on" else "off"}", image)
                image.recycle()
            }
        }
        fun distance(a: Int, b: Int) = listOf(16, 8, 0).maxOf { kotlin.math.abs((a shr it and 0xFF) - (b shr it and 0xFF)) }
        spots().forEachIndexed { index, pixel ->
            assertTrue("Light $index must show: ${Integer.toHexString(pixel)}", distance(pixel, plain) >= 10)
        }
        rule.runOnIdle { appearance.value = AppearanceSettings(pageGlow = false) }
        rule.mainClock.advanceTimeBy(500)
        spots().forEachIndexed { index, pixel ->
            assertTrue("Spot $index must be plain: ${Integer.toHexString(pixel)}", distance(pixel, plain) <= 2)
        }
    }

    /**
     * Every page but the three whose balance moves into it runs under the glass title bar: at rest its first content
     * starts below the bar, with the bar clear. Content scrolled under it bringing the bar's background in is checked
     * on the account form below.
     */
    @Test fun sub_pages_start_below_the_glass_title_bar() {
        scene { ValnookRoot(sessions, webAdmin, AppearanceSettings()) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("nav-settings").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("nav-settings").performClick()
        val back = rule.activity.getString(R.string.nav_back)
        for (entry in listOf("settings-appearance", "settings-quick-entry", "settings-fx", "settings-about")) {
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("settings-list").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("settings-list").performScrollToNode(hasTestTag(entry))
            rule.onNodeWithTag(entry).performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("settings-list").fetchSemanticsNodes().isEmpty() }
            rule.mainClock.advanceTimeBy(600)
            rule.waitForIdle()
            val bar = rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInWindow
            val page = rule.onNodeWithTag("page-viewport").fetchSemanticsNode().boundsInWindow
            assertTrue("$entry: the page runs under the bar", page.top < bar.bottom)
            val scroller = rule.onAllNodes(hasScrollAction()).onFirst()
            val first = scroller.onChildren().onFirst().fetchSemanticsNode().boundsInWindow
            assertTrue("$entry: the first content $first starts below the bar $bar", first.top >= bar.bottom - 1)
            rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
            save("subpage-$entry", rule.onRoot().captureToImage().asAndroidBitmap())
            rule.onNodeWithContentDescription(back).performClick()
            rule.mainClock.advanceTimeBy(600)
        }
    }

    /**
     * A page's prominent card is a liquid card under the liquid glass: in the same place on a glowing page it shows the
     * light under it more clearly than an ordinary card does, and casts a shadow just under its edge (checked on the
     * light page: on the dark one so faint a shadow is within a step or two).
     */
    @Test fun a_prominent_card_shows_the_page_light_more_clearly_than_an_ordinary_one() {
        for (dark in listOf(false, true)) {
            fun card(prominent: Boolean): Pair<Int, Int> {
                scene {
                    ValnookTheme(dark_theme = dark, glassStyle = GlassStyle.Liquid, pageGlow = true) {
                        GlassPage(null, Modifier.fillMaxSize().testTag("page")) {
                            GlassCard(Modifier.padding(start = 16.dp, top = 48.dp, end = 120.dp).height(140.dp)
                                .testTag("card"), prominent = prominent) {}
                        }
                    }
                }
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
                val bounds = rule.onNodeWithTag("card").fetchSemanticsNode().boundsInRoot
                val image = rule.onNodeWithTag("page").captureToImage().asAndroidBitmap()
                save("card-${if (dark) "dark" else "light"}-${if (prominent) "liquid" else "ordinary"}", image)
                val inside = image.getPixel(bounds.center.x.toInt(), (bounds.top + bounds.height * .7f).toInt())
                val below = image.getPixel(bounds.center.x.toInt(), (bounds.bottom + with(rule.density) { 2.dp.toPx() }).toInt())
                val far = image.getPixel(bounds.center.x.toInt(), (bounds.bottom + with(rule.density) { 40.dp.toPx() }).toInt())
                image.recycle()
                fun luma(pixel: Int) = 0.2126 * android.graphics.Color.red(pixel) + 0.7152 * android.graphics.Color.green(pixel) +
                    0.0722 * android.graphics.Color.blue(pixel)
                return inside to (luma(far) - luma(below)).toInt()
            }
            // The light at the top left is blue in both themes: how far blue leads red tells how much of it shows.
            fun hue(pixel: Int) = android.graphics.Color.blue(pixel) - android.graphics.Color.red(pixel)
            val (liquid, shadow) = card(prominent = true)
            val (ordinary, noShadow) = card(prominent = false)
            val theme = if (dark) "dark" else "light"
            assertTrue("$theme: liquid ${Integer.toHexString(liquid)} vs ordinary ${Integer.toHexString(ordinary)}",
                hue(liquid) > hue(ordinary))
            if (!dark) assertTrue("$theme: the liquid card casts a shadow ($shadow vs $noShadow)", shadow > noShadow)
        }
    }

    /**
     * The liquid glass shows the page under it, colours included, and still keeps the theme's text readable however
     * dark, bright or vivid that page is: the shader's limits hold on the device, not only in the unit test's copy.
     */
    @Test fun liquid_glass_shows_the_page_and_keeps_text_readable_over_any_page() {
        val pages = listOf(Color.Black, Color.White, Color(0xFFD02020), Color(0xFF3070E0))
        fun luminance(color: Int): Double {
            fun channel(value: Int) = (value / 255.0).let { if (it <= 0.04045) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
            return 0.2126 * channel(android.graphics.Color.red(color)) + 0.7152 * channel(android.graphics.Color.green(color)) +
                0.0722 * channel(android.graphics.Color.blue(color))
        }
        for (dark in listOf(false, true)) for (page in pages) {
            var text = Color.Unspecified
            scene {
                ValnookTheme(dark_theme = dark, glassStyle = GlassStyle.Liquid) {
                    text = MaterialTheme.colorScheme.onSurface
                    val backdrop = rememberGlassBackdrop()
                    Box(Modifier.fillMaxSize()) {
                        Canvas(Modifier.fillMaxSize().glassSource(backdrop)) { drawRect(page) }
                        GlassSurface(Modifier.align(Alignment.Center).size(220.dp, 120.dp).testTag("liquid-sample"),
                            androidx.compose.foundation.shape.RoundedCornerShape(60.dp), backdrop) {}
                    }
                }
            }
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            val image = rule.onNodeWithTag("liquid-sample").captureToImage().asAndroidBitmap()
            val glass = image.getPixel(image.width / 2, image.height / 2)
            val name = "${if (dark) "dark" else "light"} over ${Integer.toHexString(page.hashCode())}"
            save("liquid-${if (dark) "dark" else "light"}-${pages.indexOf(page)}", image)
            image.recycle()
            val onGlass = luminance(glass)
            val onText = luminance(android.graphics.Color.argb(255, (text.red * 255).toInt(), (text.green * 255).toInt(),
                (text.blue * 255).toInt()))
            val contrast = (maxOf(onGlass, onText) + 0.05) / (minOf(onGlass, onText) + 0.05)
            assertTrue("Text on $name must keep 4.5:1, got $contrast (${Integer.toHexString(glass)})", contrast >= 4.4)
            if (page == pages[2]) {
                val red = android.graphics.Color.red(glass)
                val green = android.graphics.Color.green(glass)
                assertTrue("Glass on $name must show the page's colour: ${Integer.toHexString(glass)}", red - green > 30)
            }
        }
    }

    @Test fun form_toolbar_background_follows_scroll_and_resets_when_reopened() {
        val activity = rule.activity
        scene { ValnookRoot(sessions, webAdmin) }
        val addAccount = activity.getString(R.string.nav_add_account)
        rule.waitUntil(10_000) { rule.onAllNodesWithContentDescription(addAccount).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription(addAccount).performClick()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
        // A new account fits on screen; unsaved rows make it scroll. Each new row opens its panel, closed here.
        repeat(8) {
            rule.onNodeWithTag("account-add-row").performScrollTo().performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("subaccount-sheet-done").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("subaccount-sheet-done").performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("subaccount-sheet").fetchSemanticsNodes().isEmpty() }
        }
        // The form runs under the title bar: a pull starts below the bar's hit area.
        fun pullDown(node: SemanticsNodeInteraction) = node.performTouchInput {
            swipe(Offset(center.x, height * .35f), Offset(center.x, height * .85f), 150)
        }
        repeat(4) { pullDown(rule.onNode(hasScrollAction())) }
        rule.mainClock.advanceTimeBy(500)
        val scroll = rule.onNode(hasScrollAction())
        scroll.performTouchInput { swipeUp(durationMillis = 400) }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertExists()
        save("toolbar-form-scrolled", rule.onRoot().captureToImage().asAndroidBitmap())
        repeat(4) { pullDown(scroll) }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
        scroll.performTouchInput { swipeUp(durationMillis = 400) }
        rule.onNodeWithContentDescription(activity.getString(R.string.nav_back)).performClick()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
        rule.onNodeWithContentDescription(addAccount).performClick()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
    }

    @Test fun glass_blurs_background_tracks_updates_and_keeps_foreground_sharp() {
        val alternate = mutableStateOf(false)
        val sourceDraws = AtomicInteger()
        scene {
            ValnookTheme(dark_theme = true) {
                val backdrop = rememberGlassBackdrop()
                Box(Modifier.fillMaxSize()) {
                    Canvas(Modifier.fillMaxSize().glassSource(backdrop)) {
                        sourceDraws.incrementAndGet()
                        val stripe = 6.dp.toPx()
                        var x = 0f
                        var index = 0
                        while (x < size.width) {
                            val color = if (alternate.value) {
                                if (index % 2 == 0) Color.Green else Color.Yellow
                            } else if (index % 2 == 0) Color.Red else Color.Blue
                            drawRect(color, Offset(x, 0f), Size(stripe, size.height))
                            index++; x += stripe
                        }
                    }
                    GlassSurface(Modifier.align(Alignment.Center).size(240.dp, 160.dp).testTag("glass-sample"),
                        backdrop = backdrop) {
                        Text("128,640.28", Modifier.align(Alignment.BottomCenter).padding(20.dp),
                            color = Color.White, style = MaterialTheme.typography.headlineSmall)
                    }
                }
            }
        }
        val first = rule.onNodeWithTag("glass-sample").captureToImage().asAndroidBitmap()
        save("glass-blur-before", first)
        fun samples(bitmap: Bitmap): List<Int> {
            val y = bitmap.height / 3
            return (bitmap.width / 4 until bitmap.width * 3 / 4).map { bitmap.getPixel(it, y) }
        }
        val reds = samples(first).map { android.graphics.Color.red(it) }
        assertTrue("Blur must suppress stripe edges, spread=${reds.max()-reds.min()}", reds.max() - reds.min() < 10)
        val lowerPixels = (first.height / 2 until first.height * 9 / 10).flatMap { y ->
            (first.width / 5 until first.width * 4 / 5).map { x -> android.graphics.Color.red(first.getPixel(x, y)) }
        }
        assertTrue("Foreground text must stay bright and sharp", lowerPixels.max() > 235)
        rule.runOnIdle { alternate.value = true }
        val second = rule.onNodeWithTag("glass-sample").captureToImage().asAndroidBitmap()
        save("glass-blur-after", second)
        val greenBefore = samples(first).map { android.graphics.Color.green(it) }.average()
        val greenAfter = samples(second).map { android.graphics.Color.green(it) }.average()
        assertTrue("Glass must sample updated content, before=$greenBefore after=$greenAfter", greenAfter - greenBefore > 20)
        val settled = sourceDraws.get()
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertTrue("Idle blur must not continuously redraw the source", sourceDraws.get() - settled < 5)
        first.recycle(); second.recycle()
    }

    @Test fun currency_popup_blur_is_scoped_to_popup_and_selection_is_single() {
        var selections = 0
        val selected = mutableStateOf("CNY")
        scene {
            ValnookTheme(dark_theme = true) {
                Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Text("128,640.28", style = MaterialTheme.typography.headlineMedium)
                    CurrencyChoice(selected.value, { selected.value = it; selections++ },
                        options = listOf("CNY" to "人民币", "USD" to "美元", "EUR" to "欧元"))
                }
            }
        }
        val currencyLabel = rule.activity.getString(dev.valnook.core.designsystem.R.string.currency)
        rule.onNodeWithContentDescription("$currencyLabel: CNY").performClick()
        rule.onNodeWithTag("currency-list").assertIsDisplayed()
        rule.waitForIdle()
        val blurEnabled = rule.runOnUiThread {
            rule.activity.getSystemService(WindowManager::class.java).isCrossWindowBlurEnabled
        }
        val radii = rule.runOnUiThread { WindowInspector.getGlobalWindowViews().mapNotNull {
            (it.layoutParams as? WindowManager.LayoutParams)?.blurBehindRadius
        } }
        if (blurEnabled) assertTrue("Dialog must request window blur: $radii", radii.any { it > 0 })
        save("glass-currency-popup", requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()))
        rule.onNode(hasText("USD") and hasAnyAncestor(hasTestTag("currency-list"))).performClick()
        rule.onNodeWithTag("currency-list").assertDoesNotExist()
        assertEquals("USD", selected.value)
        assertEquals(1, selections)
        rule.onNodeWithContentDescription("$currencyLabel: USD").performClick()
        rule.onNodeWithText(rule.activity.getString(dev.valnook.core.designsystem.R.string.cancel)).performClick()
        assertEquals(1, selections)
        rule.waitForIdle()
        val remaining = rule.runOnUiThread { WindowInspector.getGlobalWindowViews().mapNotNull {
            (it.layoutParams as? WindowManager.LayoutParams)?.blurBehindRadius
        } }
        assertTrue("Dismissed popup must not leave blur on the Activity: $remaining", remaining.all { it == 0 })
        PlatformTestStorageRegistry.getInstance().openOutputFile("popup-blur-capability.txt").use {
            it.write("crossWindowBlurEnabled=$blurEnabled; openRadii=$radii; closedRadii=$remaining".toByteArray())
        }
    }

    @Test fun account_expand_and_details_are_separate_and_cancelled_press_does_not_open() {
        val snapshot = AssetSnapshot(listOf(SavingsAccount(7, "示例账户", "展示数据", 1)),
            listOf(CashAccount(7, Currency.of("CNY"), 125000, 1, id = 11, name = "人民币现金")),
            emptyList(), emptyList(), emptyList(), AppSettings(baseCurrency = Currency.of("CNY")))
        val overview = AssetValuation.calculate(snapshot)
        var opens = 0
        scene { ValnookTheme { AccountsContent(overview, { opens++ }, snapshot) } }
        rule.onNodeWithTag("account-total-7").performClick()
        assertEquals(1, opens)
        rule.onNodeWithTag("account-cash-11").assertDoesNotExist()
        rule.onNodeWithTag("account-toggle-7").performClick()
        rule.onNodeWithTag("account-cash-11").assertIsDisplayed()
        assertEquals(1, opens)
        rule.onNodeWithTag("account-total-7").performTouchInput {
            down(center)
            moveTo(Offset(center.x, -100f), delayMillis = 200)
            up()
        }
        assertEquals(1, opens)
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
        save("glass-accounts-expanded", rule.onRoot().captureToImage().asAndroidBitmap())
    }

    @Test fun liquid_drop_refracts_and_tints_icons_as_it_moves() {
        val cases = listOf(
            Triple(true, GlassTuning.STANDARD, "dark"),
            Triple(false, GlassTuning.STANDARD, "light"),
            Triple(true, GlassTuning.STRONG, "dark-strong"),
        )
        for ((dark, tuning, mode) in cases) {
            verifyDropScenario(dark, tuning, mode, saveRest = mode != "dark-strong")
        }
    }

    private fun verifyDropScenario(dark: Boolean, tuning: GlassTuning, mode: String, saveRest: Boolean) {
        val items = listOf(0, 1, 2, 3)
        val icons = listOf(FaIcons.wallet, FaIcons.chartLine, FaIcons.receipt, FaIcons.gear)
        val labels = listOf("账户", "投资", "账单", "设置")
        val chosen = mutableStateOf(1)
        scene {
            ValnookTheme(dark_theme = dark, glassStyle = GlassStyle.Liquid, pageGlow = false, glassTuning = tuning) {
                val backdrop = rememberGlassBackdrop()
                Box(Modifier.fillMaxSize()) {
                    GlassPage(backdrop, Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Spacer(Modifier.height(120.dp))
                            GlassCard {
                                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("账户余额", style = MaterialTheme.typography.titleMedium)
                                    Text("98,420.15", style = MaterialTheme.typography.headlineLarge)
                                    Text("合成背景  数据预览", style = MaterialTheme.typography.titleLarge)
                                }
                            }
                            GlassCard {
                                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("资产合计", style = MaterialTheme.typography.titleMedium)
                                    Text("128,640.28", style = MaterialTheme.typography.headlineLarge)
                                    Text("今日变动 +2,140.50", style = MaterialTheme.typography.bodyLarge)
                                }
                            }
                        }
                    }
                    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = 208.dp, start = 16.dp, end = 16.dp)) {
                        NavigationCapsule(items, chosen.value, { chosen.value = it }, { icons[it] },
                            { labels[it] }, backdrop = backdrop, optionModifier = { Modifier.testTag("drop-tab-$it") },
                            slots = items.size)
                    }
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        if (saveRest) TestShots.capture(rule.onRoot(), "drop-shots", "drop-$mode-rest")
        val restBitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        try {
            val restSelected = strongBlueCount(restBitmap, sampleBounds("drop-tab-1"))
            val restOther = strongBlueCount(restBitmap, sampleBounds("drop-tab-3"))
            assertTrue("$mode rest: selected tab must be tinted blue ($restSelected)", restSelected > 20)
            assertTrue("$mode rest: unselected tab must stay neutral ($restOther)", restOther < 10)
            val capsule = sampleBounds("navigation-capsule")
            val tabs = sampleBounds("navigation-tabs")
            val midFrom = sampleBounds("capsule-indicator").center - tabs.topLeft
            val midTarget = midFrom + ((sampleBounds("drop-tab-2").center - tabs.topLeft) - midFrom) * 0.5f
            holdAndDragDrop(midFrom, midTarget, "drop-$mode-drag") { dragBitmap ->
                val midRect = sampleBounds("capsule-indicator")
                val dragBlue = strongBlueCount(dragBitmap, midRect)
                val topOverflow = overflowDiffCount(restBitmap, dragBitmap, capsule, midRect.center.x, side = 0, dark)
                val bottomOverflow = overflowDiffCount(restBitmap, dragBitmap, capsule, midRect.center.x, side = 1, dark)
                assertTrue("$mode drag: drop covering tabs must show blue tint ($dragBlue)", dragBlue > 20)
                assertTrue("$mode drag: drop must overflow above bar ($topOverflow px)", topOverflow > 0)
                assertTrue("$mode drag: drop must overflow below bar ($bottomOverflow px)", bottomOverflow > 0)
            }
            val past = with(rule.density) { 16.dp.toPx() }
            val leftFrom = sampleBounds("capsule-indicator").center - tabs.topLeft
            val leftShot = if (mode == "dark") "drop-dark-left-drag" else null
            holdAndDragDrop(leftFrom, Offset(-past, leftFrom.y), leftShot) { dragBitmap ->
                val leftOverflow = overflowDiffCount(restBitmap, dragBitmap, capsule, capsule.center.y, side = 2, dark)
                assertTrue("$mode left drag: drop must overflow left of bar ($leftOverflow px)", leftOverflow > 0)
            }
            val rightFrom = sampleBounds("capsule-indicator").center - tabs.topLeft
            val rightShot = if (mode == "dark") "drop-dark-right-drag" else null
            holdAndDragDrop(rightFrom, Offset(tabs.width + past, rightFrom.y), rightShot) { dragBitmap ->
                val rightOverflow = overflowDiffCount(restBitmap, dragBitmap, capsule, capsule.center.y, side = 3, dark)
                assertTrue("$mode right drag: drop must overflow right of bar ($rightOverflow px)", rightOverflow > 0)
            }
        } finally {
            restBitmap.recycle()
        }
    }

    private fun holdAndDragDrop(from: Offset, to: Offset, shotName: String?, check: (Bitmap) -> Unit) {
        try {
            rule.mainClock.autoAdvance = false
            rule.onNodeWithTag("navigation-tabs").performTouchInput {
                down(from)
                for (step in 1..10) moveTo(from + (to - from) * (step / 10f), delayMillis = 16)
            }
            rule.mainClock.advanceTimeBy(160)
            rule.mainClock.advanceTimeByFrame()
            if (shotName != null) TestShots.capture(rule.onRoot(), "drop-shots", shotName)
            val dragBitmap = rule.onRoot().captureToImage().asAndroidBitmap()
            try {
                check(dragBitmap)
            } finally {
                dragBitmap.recycle()
            }
            rule.onNodeWithTag("navigation-tabs").performTouchInput { up() }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
    }

    private fun sampleBounds(tag: String) =
        rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun strongBlueCount(bitmap: Bitmap, rect: androidx.compose.ui.geometry.Rect): Int {
        val l = rect.left.toInt().coerceIn(0, bitmap.width - 1)
        val r = rect.right.toInt().coerceIn(l + 1, bitmap.width)
        val t = rect.top.toInt().coerceIn(0, bitmap.height - 1)
        val b = rect.bottom.toInt().coerceIn(t + 1, bitmap.height)
        var count = 0
        for (y in t until b step 2) for (x in l until r step 2) {
            val p = bitmap.getPixel(x, y)
            if (android.graphics.Color.blue(p) - android.graphics.Color.red(p) > 40) count++
        }
        return count
    }

    /** Counts changed pixels just outside [capsule]: [side] 0=top, 1=bottom, 2=left, 3=right. */
    private fun overflowDiffCount(rest: Bitmap, drag: Bitmap, capsule: androidx.compose.ui.geometry.Rect,
        anchor: Float, side: Int, dark: Boolean): Int {
        val threshold = if (dark) 10 else 3
        val near = with(rule.density) { 2.dp.toPx() }.toInt()
        val far = with(rule.density) { if (side < 2) 4.dp.toPx() else 6.dp.toPx() }.toInt()
        val halfSpan = with(rule.density) { if (side < 2) 18.dp.toPx() else 12.dp.toPx() }.toInt()
        val xs = when (side) {
            2 -> (capsule.left.toInt() - far)..(capsule.left.toInt() - near)
            3 -> (capsule.right.toInt() + near)..(capsule.right.toInt() + far)
            else -> (anchor.toInt() - halfSpan)..(anchor.toInt() + halfSpan)
        }
        val ys = when (side) {
            0 -> (capsule.top.toInt() - far)..(capsule.top.toInt() - near)
            1 -> (capsule.bottom.toInt() + near)..(capsule.bottom.toInt() + far)
            else -> (anchor.toInt() - halfSpan)..(anchor.toInt() + halfSpan)
        }
        var changed = 0
        for (y in ys) if (y in 0 until drag.height) for (x in xs) if (x in 0 until drag.width) {
            val a = rest.getPixel(x, y)
            val b = drag.getPixel(x, y)
            val diff = maxOf(
                kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)),
                kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)),
                kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)),
            )
            if (diff > threshold) changed++
        }
        return changed
    }

    /**
     * In liquid glass mode, the Bills filter bar is promoted into the root progressive gradient top bar: bills scroll
     * underneath it with a smooth bottom-to-top veil (no hard seam), and the type capsule drags with the blue optical
     * drop lens. Saves dark and light screenshots for visual inspection.
     */
    @Test fun liquid_top_bar_fades_gradually_and_bills_type_bar_drags_with_drop_lens() {
        val graph = sessions.session.value.graph
        runBlocking {
            val account = graph.commands.execute(SaveAccount(java.util.UUID.randomUUID().toString(), null, null,
                "Synthetic Bank", "", listOf(CashBalanceChange("CNY", 1_000_000, null, name = "Synthetic card")))).id
            val cash = db.cash().accountIds(account).single()
            val food = graph.bills!!.observeCategories().first().single { it.builtinKey == "food" }.id
            repeat(40) { index ->
                graph.commands.execute(SaveBill(java.util.UUID.randomUUID().toString(), null, null, BillDraft(BillType.EXPENSE,
                    graph.clock.millis() - index * 60_000L, 2_500, "CNY", 0, cash, 2_500, categoryId = food,
                    note = "Lunch ${index + 1}")))
            }
            val settings = graph.settings.observeSettings().first()
            graph.settingsWriter.applyChange(dev.valnook.domain.repository.SaveNavigationConfiguration(settings.revision,
                NavigationConfiguration(NavigationItemId.entries, setOf(NavigationItemId.BILLS, NavigationItemId.ACCOUNTS,
                    NavigationItemId.SETTINGS))))
        }
        val activity = rule.activity
        for (dark in listOf(true, false)) {
            val mode = if (dark) "dark" else "light"
            val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
            }
            scene {
                CompositionLocalProvider(LocalConfiguration provides configuration) {
                    key(dark) { ValnookRoot(sessions, webAdmin, AppearanceSettings(liquidGlass = true)) }
                }
            }
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("nav-bills").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("nav-bills").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("bills-filter-bar").fetchSemanticsNodes().isNotEmpty() }
            rule.mainClock.advanceTimeBy(500)
            verifyBillsTopBarScenario(mode)
        }
    }

    private fun verifyBillsTopBarScenario(mode: String) {
        scrollListSlowly("bills-list")
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("root-toolbar-background").assertExists()
        val bar = rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInWindow
        val filters = rule.onNodeWithTag("bills-filter-bar").fetchSemanticsNode().boundsInWindow
        val listBounds = rule.onNodeWithTag("bills-list").fetchSemanticsNode().boundsInWindow
        assertTrue("$mode: bills list must extend behind promoted filter bar", listBounds.top < filters.bottom)
        assertTrue("$mode: promoted filter bar must sit immediately under toolbar", filters.top >= bar.bottom - 2f)
        TestShots.capture(rule.onRoot(), "topbar-shots", "bills-topbar-$mode-scrolled")
        val typeRow = sampleBounds("bills-type-ALL")
        val toNode = sampleBounds("bills-type-EXPENSE")
        val dragFrom = typeRow.center
        val dragTo = toNode.center
        try {
            rule.mainClock.autoAdvance = false
            rule.onRoot().performTouchInput {
                down(dragFrom)
                for (step in 1..10) moveTo(dragFrom + (dragTo - dragFrom) * (step / 10f), delayMillis = 16)
            }
            rule.mainClock.advanceTimeBy(160)
            rule.mainClock.advanceTimeByFrame()
            TestShots.capture(rule.onRoot(), "topbar-shots", "bills-topbar-$mode-drag")
            val dragBitmap = rule.onRoot().captureToImage().asAndroidBitmap()
            try {
                val blue = strongBlueCount(dragBitmap, androidx.compose.ui.geometry.Rect(
                    dragTo.x - 40f, dragTo.y - 30f, dragTo.x + 40f, dragTo.y + 30f))
                assertTrue("$mode: dragged bills type drop must tint active option blue ($blue)", blue > 10)
            } finally {
                dragBitmap.recycle()
            }
            rule.onRoot().performTouchInput { up() }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
    }
}
