package dev.valnook.app

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.domain.model.*
import dev.valnook.domain.repository.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Deleting an account from its own page in the running app returns to the account list, with no route left behind. */
@HiltAndroidTest
class AccountDeletionFlowUiTest {
    @get:Rule(order=0) val hilt=HiltAndroidRule(this)
    @get:Rule(order=1) val rule=createAndroidComposeRule<MainActivity>()
    @Before fun prepare(){hilt.inject()}
    private fun image(name:String){
        if (!TestShots.enabled) { rule.waitForIdle(); return }
        val node=if(rule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()) rule.onNode(isDialog()) else rule.onRoot()
        val bitmap=node.captureToImage().asAndroidBitmap()
        PlatformTestStorageRegistry.getInstance().openOutputFile("$name.png").use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
        bitmap.recycle()
    }
    @Test fun main_account_toolbar_deletes_and_returns_to_accounts_without_stale_routes(){
        val graph=rule.activity.sessions.session.value.graph
        val parent=runBlocking{graph.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"Delete parent","",listOf(CashBalanceChange("CNY",10000,null,name="Cash")))).id}
        rule.waitUntil(10000){rule.onAllNodesWithTag("account-total-$parent").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("account-total-$parent").performClick()
        val edit=rule.activity.getString(dev.valnook.app.R.string.nav_edit)
        // Edit is an icon button: find it by its description.
        rule.waitUntil(10000){rule.onAllNodesWithContentDescription(edit).fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription(edit).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("account-delete-open").fetchSemanticsNodes().any{!it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)}}
        rule.onNodeWithTag("account-delete-open")
            .assertContentDescriptionEquals(rule.activity.getString(dev.valnook.feature.accounts.R.string.account_delete_account)).performClick()
        val prefix=rule.activity.getString(dev.valnook.feature.accounts.R.string.account_delete_code,"")
        try { rule.waitUntil(10000){rule.onAllNodesWithText(prefix,substring=true).fetchSemanticsNodes().isNotEmpty()} }
        catch(failure:Throwable) {
            image("account-delete-navigation-failure")
            PlatformTestStorageRegistry.getInstance().openOutputFile("account-delete-navigation-tree.txt").use {
                it.write(rule.onAllNodes(isRoot()).printToString().toByteArray())
            }
            throw failure
        }
        rule.onNodeWithText(rule.activity.getString(dev.valnook.feature.accounts.R.string.account_delete_title)).assertExists()
        val text=rule.onNodeWithText(prefix,substring=true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString{it.text}
        val code=Regex("[0-9]{6}").find(text)!!.value
        rule.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performScrollTo().performTextInput(code)
        rule.onNodeWithTag("account-delete-confirm").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("accounts-list").fetchSemanticsNodes().isNotEmpty()}
        assertTrue(runBlocking{graph.overview.snapshot().accounts.none{it.id==parent}})
        rule.onNodeWithTag("account-delete-open").assertDoesNotExist()
    }
}
