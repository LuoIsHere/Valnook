package dev.valnook.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.*
import dev.valnook.app.di.AppSessionManager
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import dev.valnook.feature.cash.*
import dev.valnook.feature.investments.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import javax.inject.Inject

/** Account page sections rendered on their own: closed positions, deposit actions, and cash in large text. */
@HiltAndroidTest
class AccountSectionsUiTest {
    @get:Rule(order=0)val hilt=HiltAndroidRule(this)
    @get:Rule(order=1)val rule=createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions:AppSessionManager
    private val graph get()=sessions.session.value.graph
    @Before fun prepare(){hilt.inject();rule.useAppWindow();rule.waitForIdle()}
    private fun label(id:Int)=rule.activity.getString(id)
    private fun capture(name:String) {
        if (!TestShots.enabled) { rule.waitForIdle(); return }
        rule.waitForIdle()
        val bitmap=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()!!
        PlatformTestStorageRegistry.getInstance().openOutputFile("refresh-$name.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
    }
    @Test fun closed_positions_are_scoped_to_parent_and_exclude_untraded_positions() {
        val snapshot=runBlocking{graph.overview.snapshot()}
        fun position(id:Long,parent:Long,name:String,closed:Boolean)=Investment(id,parent,1,"Type",name,"TEST",Currency.of("USD"),0,100000000,0,isClosed=closed)
        val fixture=snapshot.copy(positions=listOf(position(1,10,"This account closed",true),position(2,20,"Other account closed",true),position(3,10,"Never traded",false)))
        val repository=object:OverviewRepository {
            override fun observeSnapshot()=flowOf(fixture)
            override suspend fun snapshot()=fixture
        }
        val vm=PortfolioViewModel(repository);var opened=0L
        rule.runOnUiThread { rule.activity.setContent { ValnookTheme(dark_theme=true) { Surface(Modifier.safeDrawingPadding()) { AccountInvestments(vm,10,true,{opened=it},{},{}) } } } }
        rule.waitUntil(10000){rule.onAllNodesWithText("This account closed").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithText("Other account closed").assertDoesNotExist();rule.onNodeWithText("Never traded").assertDoesNotExist()
        capture("closed-positions-dark")
        rule.onNodeWithText("This account closed").performClick();assertEquals(1L,opened)
    }
    @Test fun deposit_actions_sit_in_the_header_and_the_card_and_large_text_cash_remains_readable() {
        val open=label(dev.valnook.core.designsystem.R.string.open_deposit)
        val settled=label(dev.valnook.core.designsystem.R.string.settled_deposits)
        var opened=0;var archived=0
        rule.runOnUiThread {rule.activity.setContent {ValnookTheme {Surface(Modifier.safeDrawingPadding()) {
            dev.valnook.feature.deposits.DepositsContent(emptyList(),0,{opened++},{},on_archive={archived++})
        }}}}
        rule.onAllNodesWithText(open).assertCountEquals(1)
        // The settled list is beside the section's name; opening one is the card's last row, under it.
        val header=rule.onNodeWithTag("deposit-header").fetchSemanticsNode().boundsInRoot
        val archive=rule.onNodeWithTag("deposit-settled-open").fetchSemanticsNode().boundsInRoot
        val add=rule.onNodeWithTag("deposit-open").fetchSemanticsNode().boundsInRoot
        assertEquals(header.right,archive.right,4f)
        assertTrue(add.top>=header.bottom)
        rule.onNodeWithTag("deposit-card").assert(hasAnyDescendant(hasTestTag("deposit-open")))
        rule.onNodeWithText(settled).performClick();rule.onNodeWithTag("deposit-open").performClick()
        assertEquals(1,archived);assertEquals(1,opened);capture("deposit-actions")
        rule.runOnUiThread{rule.activity.setContent {ValnookTheme(dark_theme=true) {
            val density=LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density,1.5f)){Surface(Modifier.safeDrawingPadding()) {
                CashContent(listOf(CashAccount(1,Currency.of("CNY"),438898,1,1,"Long subaccount name for layout verification")),on_open={})
            }}
        }}}
        rule.onNodeWithText("4 388.98 CNY").assertExists();capture("cash-large-text-dark")
    }
}
