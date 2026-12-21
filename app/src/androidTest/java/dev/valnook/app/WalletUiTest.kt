package dev.valnook.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.io.PlatformTestStorageRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dev.valnook.app.di.AppSessionManager
import dev.valnook.app.navigation.ValnookRoot
import dev.valnook.app.navigation.walletCashSlots
import dev.valnook.app.webadmin.AppWebAdminCoordinator
import dev.valnook.designsystem.ReducedMotion
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.model.WalletFaceBackground
import dev.valnook.domain.model.WalletFaceGeometry
import dev.valnook.domain.model.WalletFaceStyle
import dev.valnook.domain.model.WalletRules
import dev.valnook.domain.repository.*
import dev.valnook.feature.wallet.*
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.*
import org.junit.Assert.*
import java.util.UUID
import java.time.YearMonth

@HiltAndroidTest
class WalletUiTest {
    @get:Rule(order=0)val hilt=HiltAndroidRule(this)
    @get:Rule(order=1)val rule=createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var sessions: AppSessionManager
    @Inject lateinit var webAdmin: AppWebAdminCoordinator
    @Before fun prepare(){hilt.inject(); rule.useAppWindow();rule.waitForIdle()}
    private val graph get()=sessions.session.value.graph
    private val wallet get()=requireNotNull(graph.wallet)
    private fun switchDemo(enabled:Boolean) {
        // Match the UI's main-thread lifecycle scope; never replace the composition
        // while a session change is still delivering its initial settings snapshot.
        val change=rule.runOnUiThread { rule.activity.lifecycleScope.async {
            if(enabled)sessions.enterDemo() else sessions.exitDemo()
        } }
        rule.waitUntil(20000){change.isCompleted}
        runBlocking{change.await()}
        rule.waitForIdle()
    }
    /** Always captures, since a capture draws the frame that later pixel reads look at; the file only with shots on. */
    private fun save(name:String) {
        rule.waitForIdle()
        // Capture all windows: root ordering is not stable while glass dialogs animate.
        val bitmap=if(name.startsWith("wallet-selection-")||name.startsWith("wallet-return-"))
            rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
        else requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        if(TestShots.enabled)PlatformTestStorageRegistry.getInstance().openOutputFile("$name.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        bitmap.recycle()
    }
    /** Whether two colours differ by at most [tolerance] in each of red, green and blue. */
    private fun near(a:Int,b:Int,tolerance:Int)=listOf(android.graphics.Color::red,android.graphics.Color::green,
        android.graphics.Color::blue).all{channel->kotlin.math.abs(channel(a)-channel(b))<=tolerance}
    private val copied=java.util.concurrent.atomic.AtomicReference<android.content.ClipData?>()
    private fun root(feedback:androidx.compose.ui.hapticfeedback.HapticFeedback?=null){
        rule.runOnUiThread{rule.activity.setContent{
            // A visible emulator's host clipboard sync replaces system clips within milliseconds, so record the app's clip itself.
            CompositionLocalProvider(LocalWalletClipboard provides {_,clip->copied.set(clip)}) {
                if(feedback==null)ValnookRoot(sessions,webAdmin)
                else CompositionLocalProvider(androidx.compose.ui.platform.LocalHapticFeedback provides feedback){ValnookRoot(sessions,webAdmin)}
            }
        }};rule.waitForIdle()
        rule.waitUntil(15000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
    }
    /** Saves a card whose face is [color], or [color] on its left half and [right] on its right half. */
    private fun card(name:String,bound:Long?=null,color:Int=0xff566775.toInt(),right:Int=color):Long=runBlocking{
        val bitmap=Bitmap.createBitmap(1000,631,Bitmap.Config.ARGB_8888);bitmap.eraseColor(color)
        val half=android.graphics.Paint().apply{this.color=right}
        if(right!=color)android.graphics.Canvas(bitmap).drawRect(500f,0f,1000f,631f,half)
        val image=WalletImageCodec.encode(bitmap,1f,0f,0f);bitmap.recycle()
        wallet.save(null,null,name,bound,image.key,image)
    }
    private fun openPrivateCard():Long {
        val id=card("Private card")
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick();rule.waitForIdle()
        rule.onNodeWithTag("wallet-flip").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-edit",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        return id
    }
    private fun copiedClip(tag:String):android.content.ClipData {
        // Check the clip the app hands to the clipboard; the emulator's host sync would replace a system clip before it can be read.
        // 核验应用交给剪贴板的内容；可见模拟器的主机剪贴板同步会在读取前替换系统剪贴板。
        copied.set(null)
        rule.onNodeWithTag(tag,useUnmergedTree=true).performClick()
        rule.waitUntil(5000){copied.get()!=null}
        return copied.get()!!.also{assertEquals("Valnook",it.description.label)}
    }
    @Test fun private_back_edits_encrypts_formats_and_returns_without_extra_toolbar() {
        val id=openPrivateCard()
        rule.onAllNodesWithTag("root-toolbar").assertCountEquals(1)
        assertTrue(rule.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE !=0)
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithText("Android Keystore",substring=true).assertExists()
        rule.onNodeWithText("AES-GCM",substring=true).assertExists()
        rule.onNodeWithTag("wallet-private-warning-confirm").performClick()
        rule.onNodeWithTag("wallet-private-number").performScrollTo().performTextInput("0000****----1234")
        rule.onNodeWithTag("wallet-private-expiry").performScrollTo().performTextInput("01/29")
        rule.onNodeWithTag("wallet-private-cvv1").performScrollTo().performTextInput("001")
        rule.onNodeWithTag("wallet-private-cvv2").performScrollTo().performTextInput("002")
        rule.onNodeWithTag("wallet-private-save").performClick()
        rule.waitUntil(10000){runBlocking{graph.walletPrivate!!.read(id)}.revision==1L}
        val actual=runBlocking{graph.walletPrivate!!.read(id)}
        assertEquals("0000****----1234",actual.number);assertEquals("001",actual.cvv1)
        rule.onNodeWithText("0000 **** ---- 1234",useUnmergedTree=true).assertExists()
        listOf("number" to actual.number,"expiry" to actual.expiry,"cvv1" to actual.cvv1,"cvv2" to actual.cvv2).forEach{(field,value)->
            val clip=copiedClip("wallet-copy-$field")
            rule.onNodeWithTag("wallet-copy-notice").assert(hasText("Copied") or hasText("已复制"))
            assertEquals(value,clip.getItemAt(0).text.toString())
            assertTrue(clip.description.extras!!.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE))
        }
        rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(width*.9f,height*.15f))}
        rule.onNodeWithTag("wallet-detail").assertExists()
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).assertExists()
        rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true).captureToImage().asAndroidBitmap().let { bitmap->
            PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-private-back.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        }
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithTag("wallet-private-warning-confirm").assertExists()
        // Close this dialog explicitly: a global Back may be consumed by Android's clipboard overlay.
        // 明确取消应用提示；系统复制浮层可能先消费全局返回，不能据此假定应用弹窗已关闭。
        rule.onNode(hasText("Cancel") or hasText("取消")).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-warning-confirm").fetchSemanticsNodes().isEmpty()}
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.nav_back)).assertIsEnabled().performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isEmpty()}
        assertFalse(rule.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE !=0)
        rule.onNodeWithTag("wallet-stack").assertExists()
    }
    @Test fun private_spacing_optional_fields_and_four_digit_cvv_follow_saved_preferences() {
        val id=openPrivateCard()
        rule.onNodeWithText("VALID THRU",useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithText("CVV1",useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithText("CVV2",useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithTag("wallet-private-warning-confirm").performClick()
        rule.onNodeWithTag("wallet-private-number").performScrollTo().performTextInput("0000****----1234")
        rule.onNodeWithTag("wallet-private-spacing").performScrollTo().assertIsOn().performClick()
        rule.onNodeWithTag("wallet-private-spacing").assertIsOff()
        val cvv=rule.onNodeWithTag("wallet-private-cvv2")
        cvv.performScrollTo().performTextReplacement("0004")
        cvv.performTextReplacement("12345");cvv.assertTextContains("0004")
        cvv.performTextReplacement("a12");cvv.assertTextContains("0004")
        rule.onNodeWithTag("wallet-private-save").performClick()
        rule.waitUntil(10000){runBlocking{graph.walletPrivate!!.read(id)}.revision==1L}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-number").fetchSemanticsNodes().isEmpty()}
        assertFalse(runBlocking{graph.walletPrivate!!.read(id)}.showNumberSpacing)
        rule.onNodeWithText("0000****----1234",useUnmergedTree=true).assertExists()
        rule.onNodeWithText("VALID THRU",useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithText("CVV1",useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithText("CVV2",useUnmergedTree=true).assertExists()
        rule.onNodeWithTag("wallet-copy-cvv1",useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithTag("wallet-copy-cvv2",useUnmergedTree=true).assertExists()
        val copied=copiedClip("wallet-copy-number")
        rule.onNodeWithTag("wallet-copy-notice").assert(hasText("Copied") or hasText("已复制"))
        rule.onNodeWithTag("wallet-copy-notice").captureToImage().asAndroidBitmap().let { bitmap->
            PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-copy-feedback.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        }
        assertEquals("0000****----1234",copied.getItemAt(0).text.toString())
        assertTrue(copied.description.extras!!.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE))
        rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true).captureToImage().asAndroidBitmap().let { bitmap->
            PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-private-single-cvv.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        }
        rule.onNodeWithTag("wallet-flip").performClick();rule.waitForIdle()
        rule.onNodeWithTag("wallet-copy-notice").assertDoesNotExist()
        rule.onNodeWithTag("wallet-flip").performClick();rule.waitForIdle()
        rule.onNodeWithText("0000****----1234",useUnmergedTree=true).assertExists()
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithTag("wallet-private-warning-confirm").performClick()
        rule.onNodeWithTag("wallet-private-spacing").performScrollTo().assertIsOff().performClick()
        cvv.performScrollTo().performTextReplacement("")
        rule.onNodeWithTag("wallet-private-save").performClick()
        rule.waitUntil(10000){runBlocking{graph.walletPrivate!!.read(id)}.revision==2L}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-number").fetchSemanticsNodes().isEmpty()}
        rule.onNodeWithText("0000 **** ---- 1234",useUnmergedTree=true).assertExists()
        rule.onNodeWithText("CVV2",useUnmergedTree=true).assertDoesNotExist()
    }
    @Test fun private_palette_cancel_opt_out_and_reentry_preserve_saved_values() {
        val id=openPrivateCard()
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithTag("wallet-private-warning-skip").performClick()
        rule.onNodeWithTag("wallet-private-warning-confirm").performClick()
        rule.onNodeWithTag("wallet-private-number").performScrollTo().performClick().assertIsFocused()
        rule.onNodeWithTag("wallet-private-palette").performClick()
        // The palette button must clear focus inside the editor dialog window, not the activity window.
        rule.onNodeWithTag("wallet-private-number").assertIsNotFocused()
        rule.onNodeWithTag("wallet-private-color").performScrollTo().performTextReplacement("556677")
        rule.onNodeWithTag("wallet-private-save").performClick()
        rule.waitUntil(10000){runBlocking{graph.walletPrivate!!.read(id)}.revision==1L}
        assertEquals(0xff556677L,runBlocking{graph.walletPrivate!!.read(id)}.backColor)
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-number").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-private-warning-confirm").assertDoesNotExist()
        rule.onNodeWithTag("wallet-private-number").performScrollTo().performTextInput("DISCARD")
        rule.onNodeWithTag("wallet-private-cancel").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-discard").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-private-discard").performClick()
        assertEquals("",runBlocking{graph.walletPrivate!!.read(id)}.number)
    }
    @Test fun private_back_is_concealed_after_background_and_reloads_only_on_flip() {
        val id=openPrivateCard()
        runBlocking{graph.walletPrivate!!.save(id,WalletPrivateContent(number="TEST-ONLY"))}
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true).assertDoesNotExist()
        assertFalse(rule.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE !=0)
        rule.onNodeWithTag("wallet-flip").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithText("TEST-O NLY",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
    }
    @Test fun leaving_the_app_while_the_back_turns_round_for_the_overview_still_returns() {
        val id=openPrivateCard()
        // Back from the back side first turns the card to its front; the app is left before that turn ends.
        rule.runOnUiThread{rule.activity.onBackPressedDispatcher.onBackPressed()}
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        rule.waitUntil(10000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
        // The overview works again: the same card opens.
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-flip").fetchSemanticsNodes().isNotEmpty()}
    }
    @Test fun private_back_38_characters_fit_narrow_large_type_in_both_themes_and_chinese_notice() {
        val id=card("Private layout")
        val content=WalletPrivateContent(number="12345678901234567890123456789012345678",expiry="01/29",cvv1="001",cvv2="002")
        runBlocking{graph.walletPrivate!!.save(id,content)}
        val vm=rule.runOnUiThread{WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle(),privateRepository=graph.walletPrivate)}
        rule.runOnUiThread{vm.select(id)}
        for(dark in listOf(false,true)) {
            var toolbar:WalletToolbar?=null
            rule.runOnUiThread { rule.activity.setContent {
                // Each visual fixture is a fresh visit; do not retain the previous fixture's toolbar callback.
                key(dark) {
                val configuration=android.content.res.Configuration(androidx.compose.ui.platform.LocalConfiguration.current).apply{setLocale(java.util.Locale.SIMPLIFIED_CHINESE)}
                val density=LocalDensity.current
                CompositionLocalProvider(androidx.compose.ui.platform.LocalConfiguration provides configuration,
                    LocalDensity provides Density(density.density,1.5f)) {
                    ValnookTheme(dark_theme=dark){Box(Modifier.width(320.dp).height(660.dp)) {
                        WalletScreen(vm,{toolbar=it},{_,_,_->},{_,_->},walletCashSlots)
                    }}
                }
                }
            } }
            rule.waitUntil(10000){toolbar?.flip!=null}
            rule.runOnUiThread{toolbar!!.flip!!.invoke()}
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-edit",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
            val face=rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true)
            val bounds=face.fetchSemanticsNode().boundsInRoot
            walletNumberLines(content.number).forEachIndexed { index,line->
                val text=rule.onNodeWithText(line,useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
                assertTrue(bounds.contains(text.topLeft));assertTrue(bounds.contains(text.bottomRight))
                rule.onNodeWithTag("wallet-private-number-line-$index",useUnmergedTree=true)
                    .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult){action->
                        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        assertTrue(action(layouts))
                        val layout=layouts.single()
                        assertFalse("Card layout overflow: width=${layout.didOverflowWidth}, height=${layout.didOverflowHeight}, size=${layout.size}, right=${layout.getLineRight(0)}, constraints=${layout.layoutInput.constraints}, font=${layout.layoutInput.style.fontSize}",layout.hasVisualOverflow)
                    }
            }
            face.captureToImage().asAndroidBitmap().let { bitmap->
                PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-private-38-${if(dark)"dark" else "light"}.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
        }
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithText("Android Keystore",substring=true).assertExists()
        val liability = dev.valnook.feature.wallet.R.string.wallet_fullest_extent_permitted_by_applicable
        rule.onNodeWithText(rule.activity.getString(liability)).assertExists()
        rule.onNodeWithTag("wallet-private-warning-confirm").performClick()
        rule.onNodeWithTag("wallet-private-number").performScrollTo().assertExists()
    }
    @Test fun private_holder_sits_bottom_left_and_lifts_other_fields_on_a_narrow_large_type_card() {
        val id=card("Private holder")
        val holder="ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val content=WalletPrivateContent(number="12345678901234567890123456789012345678",expiry="01/29",cvv1="001",cvv2="002",holder=holder)
        runBlocking{graph.walletPrivate!!.save(id,content)}
        val vm=rule.runOnUiThread{WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle(),privateRepository=graph.walletPrivate)}
        rule.runOnUiThread{vm.select(id)}
        for(dark in listOf(false,true)) {
            var toolbar:WalletToolbar?=null
            rule.runOnUiThread { rule.activity.setContent { key(dark) {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,1.5f)) {
                    ValnookTheme(dark_theme=dark){Box(Modifier.width(320.dp).height(660.dp)) {
                        WalletScreen(vm,{toolbar=it},{_,_,_->},{_,_->},walletCashSlots)
                    }}
                }
            } } }
            rule.waitUntil(10000){toolbar?.flip!=null}
            rule.runOnUiThread{toolbar!!.flip!!.invoke()}
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-edit",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
            val face=rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            fun bounds(text:String)=rule.onNodeWithText(text,useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            fun assertFits(node:androidx.compose.ui.test.SemanticsNodeInteraction)=node.performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult){action->
                val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                assertTrue(action(layouts));assertFalse("Card text overflows",layouts.single().hasVisualOverflow)
            }
            val name=bounds(holder);val expiry=bounds("01/29");val edit=rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            val number=walletNumberLines(content.number).mapIndexed { index,line->
                assertFits(rule.onNodeWithTag("wallet-private-number-line-$index",useUnmergedTree=true));bounds(line)
            }
            rule.onNodeWithTag("wallet-card-back",useUnmergedTree=true).captureToImage().asAndroidBitmap().let { bitmap->
                PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-private-holder-${if(dark)"dark" else "light"}.png").use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
            assertFits(rule.onNodeWithText(holder,useUnmergedTree=true))
            (number+listOf(name,expiry)).forEach { assertTrue("$it outside $face",face.contains(it.topLeft)&&face.contains(it.bottomRight)) }
            // Bottom-left holder, then the lifted fields, then the number, which stays clear of the edit button.
            assertTrue("holder $name in $face",name.left<face.center.x&&name.bottom>face.bottom-face.height/4)
            // A field's value sits right under its label; the copy button must not push them apart.
            val label=bounds("CARDHOLDER")
            assertTrue("label $label far from value $name",name.top-label.bottom<=with(rule.density){4.dp.toPx()})
            assertTrue("fields $expiry above holder $name",expiry.bottom<=name.top)
            assertTrue("number ${number.last()} above fields $expiry",number.last().bottom<=expiry.top)
            assertTrue("edit $edit above number ${number.first()}",edit.bottom<=number.first().top)
            // Each copy button follows its text closely, not the far edge of the field or the card.
            fun copyButton(field:String)=rule.onNodeWithTag("wallet-copy-$field",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            val near=with(rule.density){4.dp.toPx()}
            listOf("holder" to maxOf(name.right,label.right),"expiry" to maxOf(expiry.right,bounds("VALID THRU").right),
                "number" to number.maxOf{it.right}).forEach { (field,textRight)->
                val button=copyButton(field)
                assertTrue("$field button $button far from text ending at $textRight",button.left>=textRight-1f&&button.left-textRight<=near)
            }
        }
    }
    @Test fun private_holder_is_limited_to_26_characters_saved_encrypted_and_copyable() {
        val id=openPrivateCard()
        rule.onNodeWithTag("wallet-private-edit",useUnmergedTree=true).performClick()
        rule.onNodeWithTag("wallet-private-warning-confirm").performClick()
        val input=rule.onNodeWithTag("wallet-private-holder").performScrollTo()
        input.performTextInput("A".repeat(27)) // Rejected as a whole: the field stays empty.
        input.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText,
            androidx.compose.ui.text.AnnotatedString("")))
        input.performTextInput("LI LEI")
        rule.onNodeWithTag("wallet-private-save").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-private-holder").fetchSemanticsNodes().isEmpty()}
        rule.onNodeWithText("LI LEI",useUnmergedTree=true).assertExists()
        rule.onNodeWithText("CARDHOLDER",useUnmergedTree=true).assertExists()
        rule.onNodeWithTag("wallet-copy-holder",useUnmergedTree=true).assertExists()
        assertEquals("LI LEI",runBlocking{graph.walletPrivate!!.read(id)}.holder)
    }
    @Test fun demo_has_no_flip_capability_and_previous_private_session_is_revoked() {
        val old=graph.walletPrivate!!;val id=card("Local private")
        runBlocking{old.save(id,WalletPrivateContent(number="TEST-ONLY"))}
        switchDemo(true)
        assertNull(graph.walletPrivate)
        assertTrue(runCatching{runBlocking{old.read(id)}}.isFailure)
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        val first=runBlocking{wallet.observeCards().first()}.last().id
        rule.onNodeWithTag("wallet-card-$first",useUnmergedTree=true).performClick();rule.waitForIdle()
        rule.onNodeWithTag("wallet-flip").assertDoesNotExist()
        switchDemo(false)
        assertEquals("TEST-ONLY",runBlocking{graph.walletPrivate!!.read(id)}.number)
    }
    @Test fun empty_create_edit_and_return_use_one_toolbar_and_hide_capsule_in_detail() {
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-add-empty").fetchSemanticsNodes().isNotEmpty()}
        save("wallet-empty")
        rule.onNodeWithTag("wallet-add-empty").performClick()
        rule.onNodeWithTag("wallet-name").performTextInput("Collection")
        rule.onNodeWithTag("wallet-save").performClick()
        rule.waitUntil(10000){runBlocking{wallet.observeCards().first()}.size==1}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        rule.onAllNodesWithTag("root-toolbar").assertCountEquals(1)
        rule.onNodeWithTag("root-capsule").assertDoesNotExist()
        rule.onNodeWithTag("wallet-switch").assertDoesNotExist()
        rule.onNodeWithTag("wallet-collapse").assertDoesNotExist()
        save("wallet-unbound")
        val toolbar=rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInRoot
        val edit=rule.onNodeWithTag("wallet-edit").fetchSemanticsNode().boundsInRoot
        val delete=rule.onNodeWithTag("wallet-delete").fetchSemanticsNode().boundsInRoot
        assertTrue(toolbar.contains(edit.center));assertTrue(toolbar.contains(delete.center));assertTrue(delete.center.x>edit.center.x)
        rule.onNodeWithTag("wallet-edit").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-name").fetchSemanticsNodes().size==1};rule.waitForIdle()
        rule.onNodeWithTag("wallet-name").performClick().assertIsFocused()
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-name").performTextReplacement("Renamed")
        rule.onNodeWithTag("wallet-save").performClick()
        rule.waitUntil(10000){runBlocking{wallet.observeCards().first()}.single().name=="Renamed"}
        rule.onNodeWithContentDescription(rule.activity.getString(dev.valnook.app.R.string.nav_back)).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-stack").assertExists()
        rule.onNodeWithTag("root-capsule").assertExists()
        save("wallet-single")
    }
    @Test fun artwork_options_hint_scroll_and_reveal_selection_in_chinese() = verifyArtworkPeek(false)
    @Test fun artwork_options_hint_scroll_with_large_english_text() = verifyArtworkPeek(true)

    private var artworkConfiguration:android.content.res.Configuration?=null
    @After fun restoreArtworkConfiguration() {
        artworkConfiguration?.let { original -> rule.runOnUiThread {
            @Suppress("DEPRECATION")
            rule.activity.resources.updateConfiguration(original,rule.activity.resources.displayMetrics)
        } }
    }

    private fun verifyArtworkPeek(largeEnglish:Boolean) {
        artworkConfiguration=android.content.res.Configuration(rule.activity.resources.configuration)
        val config=android.content.res.Configuration(rule.activity.resources.configuration).apply {
            setLocales(android.os.LocaleList(if(largeEnglish)java.util.Locale.US else java.util.Locale.SIMPLIFIED_CHINESE))
            fontScale=if(largeEnglish)1.5f else 1f
        }
        val vm=rule.runOnUiThread { WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle()) }
        rule.runOnUiThread {
            // Dialogs read their window Context's resources; a root-only local override does not cover them.
            // 只修改测试 Activity 的资源并在测试后恢复，不更改设备语言、字体或模拟器配置。
            @Suppress("DEPRECATION")
            rule.activity.resources.updateConfiguration(config,rule.activity.resources.displayMetrics)
            rule.activity.setContent {
                ValnookTheme(dark_theme=largeEnglish) { WalletScreen(vm,{}, {_,_,_->},{_,_->},walletCashSlots) }
            }
        }
        rule.runOnUiThread {
            vm.edit()
            vm.draft.value=vm.draft.value!!.copy(faceStyle=dev.valnook.domain.model.WalletFaceStyle())
        }
        rule.waitForIdle()
        val row=rule.onNodeWithTag("wallet-face-geometry")
        row.performScrollTo()
        rule.onNodeWithText(if(largeEnglish)"Rings" else "圆环").assertExists()
        val firstWidth=rule.onNodeWithTag("wallet-face-geometry-0").fetchSemanticsNode().boundsInRoot.width
        val partial=(1..5).first { index ->
            rule.onAllNodesWithTag("wallet-face-geometry-$index").fetchSemanticsNodes().firstOrNull()
                ?.boundsInRoot?.width?.let { it>0f&&it<firstWidth-2f }==true
        }
        val fragment=rule.onNodeWithTag("wallet-face-geometry-$partial").fetchSemanticsNode().boundsInRoot
        val density=rule.activity.resources.displayMetrics.density
        assertTrue("Next option should visibly peek out",fragment.width/density in 20f..28f)
        save(if(largeEnglish)"wallet-picker-peek-en-large" else "wallet-picker-peek-zh")
        val rowBounds=row.fetchSemanticsNode().boundsInRoot
        row.performTouchInput { click(fragment.center-rowBounds.topLeft) }
        rule.waitForIdle()
        assertEquals(partial,vm.draft.value!!.faceStyle!!.geometry.ordinal)
        assertTrue(rule.onNodeWithTag("wallet-face-geometry-$partial").fetchSemanticsNode().boundsInRoot.width>=firstWidth-2f)
        row.performTouchInput { swipeLeft() }
        row.performScrollToIndex(5)
        rule.onNodeWithTag("wallet-face-geometry-5").performClick()
        rule.waitForIdle()
        assertEquals(dev.valnook.domain.model.WalletFaceGeometry.BLOCKS,vm.draft.value!!.faceStyle!!.geometry)
        val draft=vm.draft.value
        rule.runOnUiThread { vm.draft.value=null };rule.waitForIdle()
        rule.runOnUiThread { vm.draft.value=draft };rule.waitForIdle()
        row.performScrollTo()
        assertTrue("Reopened selection should be fully visible",rule.onNodeWithTag("wallet-face-geometry-5").fetchSemanticsNode().boundsInRoot.width>=firstWidth-2f)
        save(if(largeEnglish)"wallet-picker-selected-en-large" else "wallet-picker-selected-zh")
        rule.runOnUiThread { vm.draft.value=null }
    }
    @Test fun built_in_front_editor_persists_through_session_wrapper() {
        fun waitTag(tag:String)=rule.waitUntil(15000){rule.onAllNodesWithTag(tag,useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        val id=runBlocking{wallet.save(null,null,"Geometry card",null,null,faceStyle=WalletFaceStyle())}
        root();rule.onNodeWithTag("nav-wallet").performClick();waitTag("wallet-card-$id")
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick();waitTag("wallet-edit")
        rule.onNodeWithTag("wallet-edit").performClick();waitTag("wallet-name")
        val zh=rule.activity.resources.configuration.locales[0].language=="zh"
        // Option rows are lazy: off-screen chips are not composed until the row itself scrolls to them.
        fun chooseFace(row:String,label:String) {
            rule.onNodeWithTag(row).performScrollTo().performScrollToNode(hasText(label))
            rule.onNodeWithText(label).performClick()
        }
        chooseFace("wallet-face-background",if(zh)"柔光"else"Glow")
        chooseFace("wallet-face-geometry",if(zh)"方块"else"Blocks")
        save("wallet-style-editor")
        rule.onNodeWithTag("wallet-save").performClick()
        rule.waitUntil(15000){rule.onAllNodesWithTag("wallet-save").fetchSemanticsNodes().isEmpty()}
        runBlocking { val card=wallet.observeCards().first().single()
            assertEquals(WalletFaceBackground.RADIAL,card.faceStyle!!.background)
            assertEquals(WalletFaceGeometry.BLOCKS,card.faceStyle!!.geometry);assertNull(card.imageKey)
        }
        save("wallet-style-saved")
    }
    @Test fun stack_selection_month_switch_and_return_preserve_reading_state() {
        val cash=runBlocking{
            graph.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"Wallet bank","",listOf(CashBalanceChange("USD",123450,null,name="Everyday account"))))
            graph.overview.snapshot().cash.single()
        }
        val first=card("Mist",cash.id);card("Sandstone",color=0xff877e73.toInt());card("Dusk",color=0xff363a42.toInt())
        val vm=rule.runOnUiThread{WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle())}
        rule.runOnUiThread{rule.activity.setContent{ValnookTheme(dark_theme=true){WalletScreen(vm,{}, {_,_,_->},{_,_->},walletCashSlots)}}}
        rule.waitUntil(10000){vm.cards.value?.size==3};rule.waitForIdle();save("wallet-stack-dark")
        rule.onNodeWithTag("wallet-card-$first",useUnmergedTree=true).performClick()
        rule.waitUntil(10000){!vm.ledger.value.loading&&vm.selected.value==first}
        assertEquals(YearMonth.of(2026,10),vm.ledger.value.month)
        rule.onNodeWithTag("wallet-month").performScrollTo();save("wallet-detail-dark")
        rule.runOnUiThread{vm.month(YearMonth.of(2026,9))}
        rule.waitUntil(10000){!vm.ledger.value.loading};assertTrue(vm.ledger.value.rows.isEmpty());save("wallet-empty-month")
        rule.runOnUiThread{vm.month(YearMonth.of(2026,10))}
        rule.waitUntil(10000){!vm.ledger.value.loading};assertEquals(1,vm.ledger.value.rows.size)
        rule.runOnUiThread{vm.select(null)};rule.waitForIdle();rule.onNodeWithTag("wallet-stack").assertExists()
        rule.runOnUiThread{rule.activity.setContent{ValnookTheme(dark_theme=false){WalletScreen(vm,{}, {_,_,_->},{_,_->},walletCashSlots)}}}
        rule.waitForIdle();save("wallet-stack-light")
    }
    // Saving an order is WalletDataTest's; here fifty cards scroll end to end with no sorting menu.
    @Test fun fifty_cards_scroll_end_to_end_without_a_sorting_menu() {
        (1..50).forEach{card("Card $it",color=0xff000000.toInt() or ((70+it)*0x010101))}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-stack").performScrollToIndex(0)
        save("wallet-fifty-back")
        rule.onNodeWithTag("wallet-stack").performScrollToIndex(49)
        save("wallet-fifty-front")
        rule.onNodeWithTag("wallet-manage").assertDoesNotExist()
    }
    @Test fun long_press_drag_saves_once_and_returns_to_overview() {
        val ids=(1..5).map{card("Card $it",color=0xff000000.toInt() or ((60+it*22)*0x010101))}
        val middle=ids[2]
        val signals=mutableListOf<androidx.compose.ui.hapticfeedback.HapticFeedbackType>()
        val feedback=object:androidx.compose.ui.hapticfeedback.HapticFeedback {override fun performHapticFeedback(hapticFeedbackType:androidx.compose.ui.hapticfeedback.HapticFeedbackType){signals+=hapticFeedbackType}}
        root(feedback);rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        val original=runBlocking{wallet.observeCards().first()}.map{it.id}
        fun top(id:Long)=rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
        val backSpacing=top(ids[3])-top(ids[4]);val frontSpacing=top(ids[0])-top(ids[1])
        rule.onNodeWithTag("wallet-card-$middle",useUnmergedTree=true).performTouchInput {
            down(androidx.compose.ui.geometry.Offset(center.x,20f));advanceEventTime(700);moveBy(androidx.compose.ui.geometry.Offset(0f,1f))
        }
        rule.waitForIdle();save("wallet-drag-held")
        assertEquals(backSpacing,top(ids[3])-top(ids[4]),2f)
        assertEquals(frontSpacing,top(ids[0])-top(ids[1]),2f)
        assertEquals(original,runBlocking{wallet.observeCards().first()}.map{it.id})
        assertEquals(1,signals.size)
        rule.mainClock.autoAdvance=false
        try {
            repeat(8) {
                val previousTop=top(middle)
                rule.onNodeWithTag("wallet-card-$middle",useUnmergedTree=true).performTouchInput {
                    moveBy(androidx.compose.ui.geometry.Offset(0f,-25f),16)
                }
                rule.mainClock.advanceTimeByFrame();rule.waitForIdle()
                assertEquals("Dragged card must follow the finger across a slot change",previousTop-25f,top(middle),2f)
            }
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle();save("wallet-drag-moving")
        val crossings=signals.size
        rule.mainClock.advanceTimeBy(160);rule.waitForIdle()
        assertEquals(crossings,signals.size)
        rule.onNodeWithTag("wallet-card-$middle",useUnmergedTree=true).performTouchInput {up()}
        rule.waitUntil(10000){runBlocking{wallet.observeCards().first()}.map{it.id}!=original}
        assertEquals(1,signals.count{it==androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress})
        assertTrue(signals.any{it==androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick})
        rule.onNodeWithTag("wallet-sort-done").assertDoesNotExist()
        rule.waitForIdle();save("wallet-sorting")
        assertEquals(original.toSet(),runBlocking{wallet.observeCards().first()}.map{it.id}.toSet())
        rule.onNodeWithTag("wallet-card-$middle",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
    }
    @Test fun a_flicked_card_runs_past_its_slot_and_settles() {
        val ids=(1..5).map{card("Card $it",color=0xff000000.toInt() or ((60+it*22)*0x010101))}
        val middle=ids[2]
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        val original=runBlocking{wallet.observeCards().first()}.map{it.id}
        val saved=java.util.Collections.synchronizedList(mutableListOf<List<Long>>())
        val watcher=CoroutineScope(Dispatchers.Default).launch {
            wallet.observeCards().map{cards->cards.map{it.id}}.distinctUntilChanged().collect{saved+=it}
        }
        try {
            rule.waitUntil(5000){saved.isNotEmpty()}
            fun top()=rule.onNodeWithTag("wallet-card-$middle",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
            val peek=with(rule.density){60.dp.toPx()}
            // Moved up by one slot, the finger lifts right over the card's new place, so any run past it comes from
            // the speed alone.
            val slotTop=top()-peek
            fun drag(block:TouchInjectionScope.()->Unit)=
                rule.onNodeWithTag("wallet-card-$middle",useUnmergedTree=true).performTouchInput(block)
            drag{down(androidx.compose.ui.geometry.Offset(center.x,20f));advanceEventTime(700);moveBy(androidx.compose.ui.geometry.Offset(0f,1f))}
            rule.waitForIdle()
            val tops=mutableListOf<Float>()
            rule.mainClock.autoAdvance=false
            try {
                repeat(3) {
                    drag{moveBy(androidx.compose.ui.geometry.Offset(0f,-peek/4f),16)}
                    rule.mainClock.advanceTimeByFrame();rule.waitForIdle()
                }
                drag{moveBy(androidx.compose.ui.geometry.Offset(0f,-peek/4f),16);up()}
                repeat(60){rule.mainClock.advanceTimeByFrame();rule.waitForIdle();tops+=top()}
            }finally{rule.mainClock.autoAdvance=true}
            assertTrue("A flicked card must run past its slot: ${tops.min()} vs $slotTop",tops.min()<slotTop-4f)
            assertEquals("The card must settle on its slot",slotTop,tops.last(),2f)
            val shown=original.reversed().toMutableList().apply{add(1,removeAt(2))}
            rule.waitUntil(5000){saved.size>1}
            rule.mainClock.advanceTimeBy(500);rule.waitForIdle()
            assertEquals("The new order must be saved once",listOf(original,shown.reversed()),saved.toList())
        }finally{watcher.cancel()}
    }
    @Test fun a_drag_after_the_cards_change_elsewhere_saves_the_new_order() {
        val ids=(1..4).map{card("Change $it",color=0xff000000.toInt() or ((60+it*30)*0x010101))}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val moved=ids[1]
        val peek=with(rule.density){60.dp.toPx()}
        fun drag(block:TouchInjectionScope.()->Unit)=
            rule.onNodeWithTag("wallet-card-$moved",useUnmergedTree=true).performTouchInput(block)
        // Picked up and put back in its place: nothing to save, but the card has now handled a touch.
        drag{down(androidx.compose.ui.geometry.Offset(center.x,20f));advanceEventTime(700);moveBy(androidx.compose.ui.geometry.Offset(0f,1f));up()}
        rule.waitForIdle()
        // A card stored outside the stack's own saving, so the stack only sees its cards change, as after a save that
        // ends before the stack ever shows it busy.
        val added=card("Change new",color=0xff8a3b2f.toInt())
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-card-$added",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val before=runBlocking{wallet.observeCards().first()}.map{it.id}
        drag{down(androidx.compose.ui.geometry.Offset(center.x,20f));advanceEventTime(700);moveBy(androidx.compose.ui.geometry.Offset(0f,-1f))}
        repeat(10){drag{moveBy(androidx.compose.ui.geometry.Offset(0f,-peek/8f),16)}}
        drag{up()}
        val ok=rule.activity.getString(dev.valnook.feature.wallet.R.string.wallet_ok_2)
        fun failed()=rule.onAllNodesWithText(ok).fetchSemanticsNodes().isNotEmpty()
        rule.waitUntil(5000){failed()||runBlocking{wallet.observeCards().first()}.map{it.id}!=before}
        rule.waitForIdle()
        assertFalse("Saving the new order must not fail",failed())
        assertEquals("The moved card swaps with the card stored after it",
            before.toMutableList().apply{add(indexOf(moved)+1,removeAt(indexOf(moved)))},runBlocking{wallet.observeCards().first()}.map{it.id})
    }
    @Test fun a_held_card_slides_under_the_card_below_it_and_over_the_card_above_it() {
        val colors=listOf(0xffb0ac7a.toInt(),0xff2754b8.toInt(),0xff406658.toInt(),0xff86543a.toInt(),0xff635680.toInt())
        val ids=colors.mapIndexed{index,color->card("Hold $index",color=color)}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        // The stack draws the last stored card at the top, so the card after the held one is the one stored before it.
        val held=ids[2];val after=ids[1];val before=ids[3];val last=ids[0]
        val peek=with(rule.density){60.dp.toPx()}
        fun top(id:Long)=rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
        val x=rule.onNodeWithTag("wallet-card-$held",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.center.x.toInt()
        fun pixel(y:Float):Int {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try{return bitmap.getPixel(x,y.toInt())}finally{bitmap.recycle()}
        }
        // Low on the held card's lip: the card after it covers this first as the held card moves down under it.
        fun lip()=pixel(top(held)+peek*.8f)
        /** How many rows of the card after the held one show below the held card's top, and the last card's lip. */
        fun passing():Pair<Int,Int> {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try {
                val rows=(top(held).toInt() until top(last).toInt()).count{near(bitmap.getPixel(x,it),colors[1],12)}
                return rows to bitmap.getPixel(x,(top(last)+peek*.5f).toInt())
            } finally{bitmap.recycle()}
        }
        /** The middle of each neighbour's lip shows that neighbour. */
        fun neighbours(moment:String) {
            assertTrue("The card before keeps its lip $moment",near(pixel(top(before)+peek*.5f),colors[3],12))
            assertTrue("The card after keeps its lip $moment",near(pixel(top(after)+peek*.5f),colors[1],12))
        }
        assertTrue("The held card shows its lip at rest",near(lip(),colors[2],12))
        neighbours("at rest")
        val start=top(held)
        fun drag(block:TouchInjectionScope.()->Unit)=
            rule.onNodeWithTag("wallet-card-$held",useUnmergedTree=true).performTouchInput(block)
        drag{down(androidx.compose.ui.geometry.Offset(center.x,20f));advanceEventTime(700);moveBy(androidx.compose.ui.geometry.Offset(0f,1f))}
        rule.waitForIdle()
        assertTrue("The held card shows its lip once picked up",near(lip(),colors[2],12))
        neighbours("once the held card is picked up")
        val way=mutableListOf<Int>()
        val shown=mutableListOf(passing())
        rule.mainClock.autoAdvance=false
        try {
            // Down past the card after it, a little at a time, then let go: the held card lands one place lower.
            repeat(10) {
                drag{moveBy(androidx.compose.ui.geometry.Offset(0f,peek/8f),16)}
                rule.mainClock.advanceTimeByFrame();rule.waitForIdle();way+=lip();shown+=passing()
            }
            drag{up()}
            repeat(60){rule.mainClock.advanceTimeByFrame();rule.waitForIdle();way+=lip();shown+=passing()}
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        // The held card moves as a whole under the card after it, which covers more of it the further it goes.
        assertTrue("The held card slides under the card after it: ${way.map(Integer::toHexString)}",
            way.any{near(it,colors[1],12)})
        // The cards after it stay over it all the way, so the last card always shows its lip.
        assertTrue("The last card keeps its lip: ${shown.map{Integer.toHexString(it.second)}}",
            shown.all{near(it.second,colors[0],12)})
        // The card after it shows its whole lip until the two change places, and goes under the held card then.
        val rows=shown.map{it.first}
        val swap=rows.indexOfFirst{it<peek*.9f}
        assertTrue("The card after it shows its whole lip until the two change places: $rows",swap>3)
        assertTrue("The card after it goes under the held card as the two change places: $rows",
            rows.drop(swap).all{it<=2})
        assertEquals("The held card lands one place lower",start+peek,top(held),2f)
        assertTrue("The card after it moved up over the held card's place",top(after)<top(held))
        assertTrue("The held card shows its lip once landed",near(lip(),colors[2],12))
        assertTrue("The card now before it keeps its lip",near(pixel(top(after)+peek*.5f),colors[1],12))
        /** Rows of the passed card just above the held card's top, and below it. */
        fun sides():Pair<Int,Int> {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try {
                val edge=top(held).toInt()
                fun count(rows:IntRange)=rows.count{near(bitmap.getPixel(x,it),colors[1],12)}
                return count((edge-peek*1.5f).toInt() until edge) to count(edge until top(last).toInt())
            } finally{bitmap.recycle()}
        }
        drag{down(androidx.compose.ui.geometry.Offset(center.x,20f));advanceEventTime(700);moveBy(androidx.compose.ui.geometry.Offset(0f,-1f))}
        rule.waitForIdle()
        val back=mutableListOf<Pair<Int,Int>>()
        rule.mainClock.autoAdvance=false
        try {
            // Back up past the same card, which then slides down under the held card to its place below it.
            repeat(10) {
                drag{moveBy(androidx.compose.ui.geometry.Offset(0f,-peek/8f),16)}
                rule.mainClock.advanceTimeByFrame();rule.waitForIdle();back+=sides()
            }
            drag{up()}
            repeat(60){rule.mainClock.advanceTimeByFrame();rule.waitForIdle();back+=sides()}
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        assertTrue("The passed card is never above and below the held card at once: $back",back.none{(up,down)->up>2&&down>2})
        assertEquals("The held card is back in its place: $back",start,top(held),2f)
        assertTrue("The card after it shows its lip again",near(pixel(top(after)+peek*.5f),colors[1],12))
    }

    @Test fun pulled_past_its_ends_the_stack_fans_out_or_moves_up_and_settles_without_bouncing() {
        // Five cards fit on the screen, so the stack is at its top and its bottom at once.
        (1..5).forEach{card("Pull $it",color=0xff000000.toInt() or ((60+it*22)*0x010101))}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val stack=runBlocking{wallet.observeCards().first()}.map{it.id}.reversed()
        // Not boundsInRoot: the list clips it.
        fun tops()=stack.map{rule.onNodeWithTag("wallet-card-$it",useUnmergedTree=true).fetchSemanticsNode().positionInRoot.y}
        val rest=tops()
        val pull=with(rule.density){86.dp.toPx()}
        fun pullAndLetGo(down:Boolean,check:(List<Float>)->Unit) {
            val step=if(down)pull/15f else -pull/15f
            rule.onNodeWithTag("wallet-stack").performTouchInput{down(center);repeat(15){moveBy(androidx.compose.ui.geometry.Offset(0f,step),16)}}
            rule.waitForIdle()
            check(tops().zip(rest){top,start->top-start})
            val way=mutableListOf<List<Float>>()
            rule.mainClock.autoAdvance=false
            try {
                rule.onNodeWithTag("wallet-stack").performTouchInput{up()}
                repeat(40){rule.mainClock.advanceTimeByFrame();way+=tops().zip(rest){top,start->top-start}}
            }finally{rule.mainClock.autoAdvance=true}
            rule.waitForIdle()
            // Straight back to rest: no card runs past its place on the way.
            val sign=if(down)1f else -1f
            assertTrue("The stack must spring back without passing its end: $way",way.all{shifts->shifts.all{it*sign>=-1f}})
            tops().zip(rest).forEach{(top,start)->assertEquals(start,top,1f)}
        }
        pullAndLetGo(true) { shifts ->
            // The finger moves the stack less than itself, and each card further down drops more.
            assertTrue("Pulled down: $shifts",shifts[0]>pull*.15f&&shifts[0]<pull*.55f)
            shifts.zipWithNext().forEach{(upper,lower)->assertEquals("Fanned out: $shifts",shifts[0]*.25f,lower-upper,3f)}
        }
        pullAndLetGo(false) { shifts ->
            // The top card stays at the edge; the cards below carry on up over it.
            assertEquals("Pulled up: $shifts",0f,shifts[0],1f)
            assertTrue("Pulled up: $shifts",shifts.last()<-pull*.15f&&shifts.last()>-pull*.55f)
        }
    }
    @Test fun scrolled_cards_hold_under_the_toolbar_and_the_held_card_opens() {
        // Enough cards for the stack to scroll on a phone-sized screen. The card that ends up held has a colour of its
        // own, so its way back can be followed on the screen.
        val heldColor=0xff2754b8.toInt()
        (1..16).forEach{card("Card $it",color=if(it==15)heldColor else 0xff000000.toInt() or ((40+it*10)*0x010101))}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        // The overview draws the last stored card at the top of the stack.
        val stack=runBlocking{wallet.observeCards().first()}.map{it.id}.reversed()
        fun top(id:Long)=rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
        val peek=with(rule.density){60.dp.toPx()}
        val edge=top(stack[0])
        assertTrue(rule.onNodeWithTag("root-toolbar").fetchSemanticsNode().boundsInRoot.bottom<=edge)
        rule.onNodeWithTag("wallet-stack").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy){it(0f,peek*1.5f)}
        rule.waitForIdle();save("wallet-stack-held")
        assertEquals(edge,top(stack[0]),2f)
        assertEquals(edge,top(stack[1]),2f)
        assertEquals(edge+peek*.5f,top(stack[2]),2f)
        // Only the held card's exposed lip sits above the next card.
        rule.onNodeWithTag("wallet-card-${stack[1]}",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,peek*.25f))}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        val held=runBlocking{wallet.observeCards().first()}.first{it.id==stack[1]}.name
        rule.onNode(hasText(held) and hasAnyAncestor(hasTestTag("root-toolbar"))).assertExists()
        rule.waitForIdle()
        val x=rule.onNodeWithTag("wallet-scene").fetchSemanticsNode().boundsInRoot.center.x.toInt()
        /** The held card's top edge down the middle of the scene, below the toolbar. */
        fun heldTop():Int? {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try{return (edge.toInt()-40 until bitmap.height).firstOrNull{near(bitmap.getPixel(x,it),heldColor,12)}}
            finally{bitmap.recycle()}
        }
        val way=mutableListOf<Int?>()
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithContentDescription(rule.activity.getString(dev.valnook.app.R.string.nav_back)).performClick()
            repeat(150){if(rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()){rule.mainClock.advanceTimeByFrame();way+=heldTop()}}
            repeat(4){rule.mainClock.advanceTimeByFrame();way+=heldTop()}
        }finally{rule.mainClock.autoAdvance=true}
        // The card stays in sight all the way back: the cards held behind it at the edge never come over it.
        assertTrue("The held card must stay in sight: $way",way.all{it!=null})
        // It comes back onto the edge where it is held and stays there: it never lands lower and then jumps up.
        assertTrue("The held card must land on the edge: $edge $way",way.takeLast(12).all{it!=null&&kotlin.math.abs(it-edge)<=4f})
        rule.onNodeWithTag("wallet-detail").assertDoesNotExist()
        rule.waitForIdle()
        assertEquals(edge,top(stack[1]),2f)
        assertEquals(edge+peek*.5f,top(stack[2]),2f)
    }
    @Test fun a_returned_card_keeps_its_top_edge_once_the_stack_takes_it_back() {
        val colors=listOf(0xff3060c0.toInt(),0xff30a060.toInt(),0xffc03040.toInt(),0xff806020.toInt(),
            0xff208080.toInt(),0xff6040a0.toInt(),0xff505050.toInt(),0xffa05080.toInt(),
            0xff40a0c0.toInt(),0xff909030.toInt())
        val ids=colors.mapIndexed{index,color->card("Edge $index",color=color)}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        // The stack draws the last stored card at the top, so this is the eighth card down, seven cards behind it:
        // a long way back, so the scene can let it go while its bounds still settle.
        val selected=2
        val id=ids[selected]
        val slot=rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
        val x=rule.onNodeWithTag("wallet-scene").fetchSemanticsNode().boundsInRoot.center.x.toInt()
        // Within the 2dp that the lip of the card behind reaches under this card's top edge.
        val inside=slot+with(rule.density){1.dp.toPx()}
        fun shown():Int {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try{return bitmap.getPixel(x,inside.toInt())}finally{bitmap.recycle()}
        }
        assertTrue("The card shows its top edge at rest",near(shown(),colors[selected],12))
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val way=mutableListOf<Int>()
        var gone=-1
        rule.mainClock.autoAdvance=false
        try {
            rule.onNode(hasTestTag("wallet-card-$id") and hasAnyAncestor(hasTestTag("wallet-detail")),useUnmergedTree=true).performClick()
            while(way.size<200&&(gone<0||way.size<gone+8)) {
                rule.mainClock.advanceTimeByFrame();way+=shown()
                if(gone<0&&rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isEmpty())gone=way.lastIndex
            }
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        assertTrue("The return ends",gone>=0)
        // By the last frames of the scene the card has landed; only the cards in front are still settling. Its bounds
        // can finish before them, so the stack draws it again while the scene still holds it, and the transition can
        // end a few frames after the scene lets it go. Through all of that the card behind it stays behind it: its lip
        // never covers the top edge of the card just handed back.
        val landed=way.drop(gone-4)
        assertTrue("The returned card keeps its top edge: ${landed.map(Integer::toHexString)}",
            landed.all{near(it,colors[selected],12)})
        assertTrue("The returned card keeps its top edge at rest",near(shown(),colors[selected],12))
    }
    @Test fun a_one_line_title_replacing_a_two_line_one_stays_centred() {
        val cash=runBlocking {
            graph.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"Example bank","",
                listOf(CashBalanceChange("CNY",100_000,null,name="Daily"))))
            graph.overview.snapshot().cash.single()
        }
        val id=card("Synthetic travel rewards platinum card",cash.id)
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-cash-summary").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val inTitle=hasAnyAncestor(hasTestTag("wallet-title"))
        fun titleBox(text:String)=rule.onAllNodes(hasText(text,substring=true) and inTitle,useUnmergedTree=true)
            .fetchSemanticsNodes().singleOrNull()?.boundsInRoot
        val cardTitle=titleBox("Synthetic travel")!!
        val centres=mutableListOf<Float>()
        rule.mainClock.autoAdvance=false
        try {
            val ledger=rule.onNodeWithTag("wallet-ledger")
            ledger.performTouchInput{down(center)}
            // A slow finger: the title changes half way and its fade runs while the header keeps moving.
            repeat(60){
                ledger.performTouchInput{moveBy(androidx.compose.ui.geometry.Offset(0f,-12f))}
                rule.mainClock.advanceTimeByFrame()
                titleBox("Daily")?.let{centres+=it.center.y}
            }
            ledger.performTouchInput{up()}
            rule.mainClock.advanceTimeBy(1000)
        } finally { rule.mainClock.autoAdvance=true }
        rule.waitForIdle()
        val settled=titleBox("Daily")!!
        assertTrue("The card's name took two lines: ${cardTitle.height} vs ${settled.height}",cardTitle.height>settled.height*1.5f)
        assertTrue("The sub-account's name came in while sliding",centres.size>3)
        centres.forEach{assertEquals("Each frame keeps the new title centred",settled.center.y,it,2f)}
        save("wallet-title-one-line")
    }
    @Test fun navigation_bar_slides_out_and_back_with_the_card_detail() {
        val id=card("Detail card")
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        fun capsuleTop()=rule.onAllNodesWithTag("root-capsule").fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.top
        val rest=capsuleTop()!!
        val height=rule.onNodeWithTag("root-capsule").fetchSemanticsNode().boundsInRoot.height
        fun advanceUntil(what:String,condition:()->Boolean) {
            repeat(90){ if(condition())return; rule.mainClock.advanceTimeByFrame() }
            fail("Navigation bar never $what")
        }
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick()
            advanceUntil("slid out"){capsuleTop()?.let{it>rest+1f}==true}
            advanceUntil("left"){capsuleTop()==null}
            rule.mainClock.autoAdvance=true
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
            rule.waitForIdle()
            rule.onNodeWithTag("root-capsule").assertDoesNotExist()
            rule.mainClock.autoAdvance=false
            rule.onNodeWithContentDescription(rule.activity.getString(R.string.nav_back)).performClick()
            // The bar is more than halfway back while the card is still returning, not after it.
            advanceUntil("slid in"){capsuleTop()?.let{it>rest+1f&&it<rest+height/2f}==true}
            rule.onNodeWithTag("wallet-detail").assertExists()
            save("wallet-navigation-returning")
            rule.onNodeWithTag("nav-settings").performClick()
            rule.mainClock.advanceTimeBy(1500)
        } finally { rule.mainClock.autoAdvance=true }
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isEmpty()}
        rule.waitForIdle()
        assertEquals(rest,capsuleTop()!!,1f)
        // A tap during the return must not leave Wallet.
        rule.onNodeWithTag("wallet-stack").assertExists()
    }
    @Test fun toolbar_title_returns_with_the_card_detail() {
        val id = card("Sync title card")
        val overviewTitle = rule.activity.getString(R.string.nav_wallet)
        root()
        rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("wallet-card-$id", useUnmergedTree = true).performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-title").assertTextContains("Sync title card", substring = true)

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithContentDescription(rule.activity.getString(R.string.nav_back)).performClick()
            repeat(5) { rule.mainClock.advanceTimeByFrame() }
            // The overview title enters right away while the detail card is still returning.
            rule.onNodeWithTag("wallet-detail").assertExists()
            rule.onNodeWithTag("wallet-title").assertTextContains(overviewTitle, substring = true)
            rule.onNodeWithTag("nav-settings").performClick()
            rule.mainClock.advanceTimeBy(1500)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitUntil(10000) { rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-title").assertTextContains(overviewTitle, substring = true)
        rule.onNodeWithTag("wallet-stack").assertExists()
    }
    @Test fun detail_panel_covers_the_card_with_its_rounded_top_and_no_square_shadow() {
        // One strong colour tells any card pixel from the page at a glance.
        val id=runBlocking{
            val bitmap=Bitmap.createBitmap(1000,631,Bitmap.Config.ARGB_8888);bitmap.eraseColor(0xffd02828.toInt())
            val image=WalletImageCodec.encode(bitmap,1f,0f,0f);bitmap.recycle()
            wallet.save(null,null,"Cover",null,image.key,image)
        }
        val vm=rule.runOnUiThread{WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle(),null,graph.walletPrivate)}
        fun dp(value:Float)=with(rule.density){value.dp.toPx()}
        for(dark in listOf(false,true)) {
            rule.runOnUiThread{vm.select(null);rule.activity.setContent{key(dark){ValnookTheme(dark_theme=dark){WalletScreen(vm,{}, {_,_,_->},{_,_->},walletCashSlots)}}}}
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
            rule.waitForIdle()
            rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick()
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-ledger").fetchSemanticsNodes().isNotEmpty()}
            rule.waitForIdle()
            val scene=rule.onNodeWithTag("wallet-scene").fetchSemanticsNode().boundsInRoot
            fun panel()=rule.onNodeWithTag("wallet-ledger").fetchSemanticsNode().boundsInRoot
            val restTop=panel().top
            // The overview's copy of the card stays composed underneath; the detail's sits right above the panel.
            val card=rule.onAllNodesWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNodes().map{it.boundsInRoot}
                .minBy{kotlin.math.abs(restTop-it.bottom-dp(24f))}
            val header=restTop-card.top
            fun pixel(x:Float,y:Float)=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
                .let{shot->shot.getPixel((x-scene.left).toInt(),(y-scene.top).toInt()).also{shot.recycle()}}
            fun distance(a:Int,b:Int)=maxOf(kotlin.math.abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),
                kotlin.math.abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)),
                kotlin.math.abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
            val page=pixel(scene.left+dp(4f),scene.bottom-dp(4f))
            val up={distance:Float->rule.onNodeWithTag("wallet-ledger").performTouchInput{moveBy(androidx.compose.ui.geometry.Offset(0f,-distance))}
                repeat(2){rule.mainClock.advanceTimeByFrame()}}
            rule.mainClock.autoAdvance=false
            try {
                rule.onNodeWithTag("wallet-ledger").performTouchInput{down(center)}
                up(dp(12f))
                val slopTop=panel().top
                // Just past the glow's fade, while the card's bottom corners still clear the panel: only a shadow could show here.
                up(header*.11f-(restTop-slopTop))
                val fraction=(restTop-panel().top)/header
                assertTrue("Collapse should sit between the glow's fade and the panel: $fraction",fraction>.1f&&fraction<.12f)
                // 4.2dp in on the diagonal is about 1.5dp outside the card's 18dp corner, where a shadow is strongest.
                val corner=pixel(card.left+dp(4.2f),card.bottom-header*fraction*.25f-dp(4.2f))
                assertTrue("dark=$dark: the card's rounded corner shows the page, not a square shadow: ${Integer.toHexString(corner)} vs ${Integer.toHexString(page)}",distance(corner,page)<=4)
                // Further up the card's bottom edge is well under the panel: past the panel's rounded corner the card must still show.
                up(header*.45f-(restTop-panel().top))
                val top=panel().top;val x=card.left+dp(1.5f)
                val above=pixel(x,top-dp(6f));val beside=pixel(x,top+dp(2f))
                assertTrue("dark=$dark: the card is visible above the panel: ${Integer.toHexString(above)}",distance(above,page)>40)
                assertTrue("dark=$dark: the card runs on behind the panel's rounded corner: ${Integer.toHexString(beside)} vs ${Integer.toHexString(above)}",distance(beside,above)<=16)
                rule.onNodeWithTag("wallet-ledger").performTouchInput{up()}
                rule.mainClock.advanceTimeByFrame()
            } finally { rule.mainClock.autoAdvance=true }
        }
    }

    @Test fun detail_glow_spreads_the_edge_colour_and_follows_the_card_in_and_out() {
        // Red left half, blue right half: each side of the card must glow in its own edge colour.
        val id=runBlocking{
            val bitmap=Bitmap.createBitmap(1000,631,Bitmap.Config.ARGB_8888);bitmap.eraseColor(0xffd02828.toInt())
            android.graphics.Canvas(bitmap).drawRect(500f,0f,1000f,631f,android.graphics.Paint().apply{color=0xff2848d0.toInt()})
            val image=WalletImageCodec.encode(bitmap,1f,0f,0f);bitmap.recycle()
            wallet.save(null,null,"Glow",null,image.key,image)
        }
        val vm=rule.runOnUiThread{WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle(),null,graph.walletPrivate)}
        val gap=with(rule.density){10.dp.toPx()}
        var toolbar:WalletToolbar?=null
        // The last pass collapses the detail header first: its glow fades, and the returning card must not flash it back.
        for((theme,dark,collapsed) in listOf(Triple("light",false,false),Triple("dark",true,false),Triple("collapsed",false,true))) {
            rule.runOnUiThread{rule.activity.setContent{key(dark){ValnookTheme(dark_theme=dark){WalletScreen(vm,{toolbar=it}, {_,_,_->},{_,_->},walletCashSlots)}}}}
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
            rule.waitForIdle()
            val bounds=rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            val x=(bounds.left-gap).toInt();val right=(bounds.right+gap).toInt();val y=bounds.center.y.toInt()
            // Draw the scene itself: the private back sets FLAG_SECURE, which blanks system screenshots.
            val scene=rule.onNodeWithTag("wallet-scene").fetchSemanticsNode().boundsInRoot
            fun pixel(px:Int,py:Int)=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
                .let{shot->shot.getPixel(px-scene.left.toInt(),py-scene.top.toInt()).also{shot.recycle()}}
            fun tone(c:Int,channel:(Int)->Int)=channel(c)-(android.graphics.Color.red(c)+android.graphics.Color.green(c)+android.graphics.Color.blue(c)-channel(c))/2f
            // Red light just outside the card's left edge, measured on screen against the page background.
            fun redness()=tone(pixel(x,y),android.graphics.Color::red)
            fun blueness()=tone(pixel(right,y),android.graphics.Color::blue)
            val base=redness();val baseBlue=blueness()
            fun sample(count:Int)=List(count){ repeat(2){rule.mainClock.advanceTimeByFrame()};redness()-base }
            rule.mainClock.autoAdvance=false
            val enter:List<Float>;val leave:List<Float>
            try {
                rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick()
                enter=sample(24)
                save("wallet-glow-detail-$theme")
                val blue=blueness()-baseBlue
                assertTrue("The right side glows blue, not red: $theme blue=$blue",blue>8f)
                if(theme=="light") {
                    // Flipping hands the face glow to the back's edge-colour glow while the card is edge-on.
                    // A fixed point sees the glow sweep past with the turning card, so check the hand-over instead.
                    rule.runOnUiThread{requireNotNull(requireNotNull(toolbar).flip)()}
                    val turning=sample(3)
                    rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap().let { shot->
                        PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-glow-flip-turning.png").use{shot.compress(Bitmap.CompressFormat.PNG,100,it)};shot.recycle()
                    }
                    val toBack=turning+sample(27)
                    rule.runOnUiThread{requireNotNull(requireNotNull(toolbar).flip)()}
                    val toFront=sample(30)
                    val flip="toBack=$toBack toFront=$toFront"
                    android.util.Log.i("WalletGlowTest",flip)
                    assertTrue("The face glow leaves only while the card is edge-on: $flip",toBack.any{kotlin.math.abs(it)<=1f})
                    assertTrue("The back keeps no face glow: $flip",toBack.last()<=2f)
                    assertTrue("The face glow returns only while the card is edge-on: $flip",toFront.any{kotlin.math.abs(it)<=1f})
                    assertEquals(enter.last(),toFront.last(),6f)
                    // A small scroll starts collapsing the header: the glow fades, but is never cut to the card's rectangle.
                    val slop=with(rule.density){12.dp.toPx()};val step=with(rule.density){10.dp.toPx()}
                    rule.onNodeWithTag("wallet-ledger").performTouchInput{down(center);moveBy(androidx.compose.ui.geometry.Offset(0f,-slop))}
                    repeat(2){rule.mainClock.advanceTimeByFrame()}
                    val atSlop=redness()-base
                    rule.onNodeWithTag("wallet-ledger").performTouchInput{moveBy(androidx.compose.ui.geometry.Offset(0f,-step))}
                    repeat(2){rule.mainClock.advanceTimeByFrame()}
                    val scrolled=redness()-base
                    rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap().let { shot->
                        PlatformTestStorageRegistry.getInstance().openOutputFile("wallet-glow-scrolling.png").use{shot.compress(Bitmap.CompressFormat.PNG,100,it)};shot.recycle()
                    }
                    rule.onNodeWithTag("wallet-ledger").performTouchInput{moveBy(androidx.compose.ui.geometry.Offset(0f,step+slop));up()}
                    repeat(30){rule.mainClock.advanceTimeByFrame()}
                    val restored=redness()-base
                    val scroll="atSlop=$atSlop scrolled=$scrolled restored=$restored peak=${enter.last()}"
                    android.util.Log.i("WalletGlowTest",scroll)
                    assertTrue("A slight collapse dims the glow without cutting it off: $scroll",scrolled>enter.last()*.15f&&scrolled<enter.last())
                    assertEquals("Scrolling back restores the glow: $scroll",enter.last(),restored,6f)
                }
                if(collapsed) {
                    rule.mainClock.autoAdvance=true
                    rule.onNodeWithTag("wallet-ledger").performTouchInput{swipeUp()};rule.waitForIdle()
                    rule.mainClock.autoAdvance=false
                }
                rule.runOnUiThread{requireNotNull(toolbar).back()}
                leave=listOf(redness()-base)+sample(30)
            } finally { rule.mainClock.autoAdvance=true }
            rule.waitUntil(10000){vm.selected.value==null}
            val peak=enter.last()
            val trace="$theme enter=$enter leave=$leave"
            android.util.Log.i("WalletGlowTest",trace)
            if(collapsed) {
                assertTrue("The detail card should glow before collapsing: $trace",peak>8f)
                assertTrue("A collapsed header keeps the glow off through the return: $trace",leave.all{it<=6f})
                continue
            }
            assertTrue("The detail card should glow: $trace",peak>8f)
            assertTrue("The glow rises with the card: $trace",enter.zipWithNext().all{(a,b)->b>=a-4f})
            assertTrue("The glow fades with the card: $trace",leave.zipWithNext().all{(a,b)->b<=a+4f})
            // Continuous from the stack, through the hand-over to the returning card, back to the stack.
            (listOf(0f)+enter+leave).zipWithNext().forEach{(a,b)->
                assertTrue("The glow must not jump: $trace",kotlin.math.abs(b-a)<=peak*.4f)
            }
            assertTrue("The stack card has no glow: $trace",leave.last()<=4f)
        }
    }
    @Test fun photo_crop_rotate_save_survives_source_removal() {
        val file=java.io.File(rule.activity.cacheDir,"wallet-fixture-${UUID.randomUUID()}.png")
        val source=Bitmap.createBitmap(900,600,Bitmap.Config.ARGB_8888);source.eraseColor(0xff69818b.toInt())
        file.outputStream().use{source.compress(Bitmap.CompressFormat.PNG,100,it)};source.recycle()
        val registry=object:androidx.activity.result.ActivityResultRegistry(){
            override fun <I,O> onLaunch(requestCode:Int,contract:androidx.activity.result.contract.ActivityResultContract<I,O>,input:I,options:androidx.core.app.ActivityOptionsCompat?) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    dispatchResult(requestCode,android.app.Activity.RESULT_OK,android.content.Intent().setData(android.net.Uri.fromFile(file)))
                }
            }
        }
        val owner=object:androidx.activity.result.ActivityResultRegistryOwner{override val activityResultRegistry=registry}
        val vm=rule.runOnUiThread{WalletViewModel(graph.sessionId,wallet,graph.overview,graph.cashPages,graph.clock,SavedStateHandle())}
        try {
            rule.runOnUiThread{rule.activity.setContent{CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner){ValnookTheme(dark_theme=true){WalletScreen(vm,{}, {_,_,_->},{_,_->},walletCashSlots)}}}}
            rule.waitUntil(10000){vm.cards.value!=null};rule.runOnUiThread{vm.edit()}
            rule.onNodeWithTag("wallet-name").performTextInput("Imported face")
            rule.onNodeWithTag("wallet-photo").performScrollTo().performClick()
            try { rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-crop").fetchSemanticsNodes().isNotEmpty()} }
            catch(error:AssertionError){save("wallet-crop-failure");throw error}
            rule.onNodeWithTag("wallet-rotate").performClick();rule.waitForIdle();save("wallet-crop-dark")
            rule.onNodeWithTag("wallet-crop-confirm").performClick()
            rule.waitUntil(10000){vm.draft.value?.image!=null}
            rule.onNodeWithTag("wallet-save").performClick()
            rule.waitUntil(10000){vm.draft.value==null&&vm.cards.value?.size==1}
            assertTrue(file.delete())
            val card=runBlocking{wallet.observeCards().first()}.single()
            assertNotNull(runBlocking{wallet.image(requireNotNull(card.imageKey))})
            save("wallet-imported-face")
        }finally{file.delete()}
    }
    private fun faceImage(color:Int):dev.valnook.domain.model.WalletImage {
        val bitmap=Bitmap.createBitmap(1000,631,Bitmap.Config.ARGB_8888);bitmap.eraseColor(color)
        return WalletImageCodec.encode(bitmap,1f,0f,0f).also{bitmap.recycle()}
    }
    @Test fun face_library_uploads_with_a_name_saves_the_file_and_deletes_only_unused_faces() {
        val used=card("Daily card",color=0xff3d5a6c.toInt())
        val usedKey=requireNotNull(runBlocking{wallet.observeCards().first()}.single{it.id==used}.imageKey)
        val source=java.io.File(rule.activity.cacheDir,"face-fixture-${UUID.randomUUID()}.png")
        val exported=java.io.File(rule.activity.cacheDir,"face-export-${UUID.randomUUID()}.webp")
        Bitmap.createBitmap(900,600,Bitmap.Config.ARGB_8888).apply{eraseColor(0xff8a6d3b.toInt());source.outputStream().use{compress(Bitmap.CompressFormat.PNG,100,it)};recycle()}
        val registry=object:androidx.activity.result.ActivityResultRegistry(){
            override fun <I,O> onLaunch(requestCode:Int,contract:androidx.activity.result.contract.ActivityResultContract<I,O>,input:I,options:androidx.core.app.ActivityOptionsCompat?) {
                val target=if(contract is androidx.activity.result.contract.ActivityResultContracts.CreateDocument)exported else source
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    dispatchResult(requestCode,android.app.Activity.RESULT_OK,android.content.Intent().setData(android.net.Uri.fromFile(target)))
                }
            }
        }
        val owner=object:androidx.activity.result.ActivityResultRegistryOwner{override val activityResultRegistry=registry}
        val vm=rule.runOnUiThread{WalletFaceLibraryViewModel(wallet)}
        try {
            rule.runOnUiThread{rule.activity.setContent{CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner){ValnookTheme{
                var toolbar by remember{mutableStateOf<WalletFaceLibraryToolbar?>(null)}
                Column(Modifier.fillMaxSize().systemBarsPadding()){Row{WalletFaceLibraryActions(toolbar)}
                    Box(Modifier.weight(1f)){WalletFaceLibraryScreen(vm,WalletImageCache(wallet)){toolbar=it}}}
            }}}}
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-$usedKey").fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithTag("wallet-face-library-counts").assertTextContains("1 / ${WalletRules.MAX_CARDS}",substring=true)
                .assertTextContains("1 / ${WalletRules.MAX_FACES}",substring=true)
            rule.onNodeWithTag("wallet-face-delete-$usedKey").assertIsNotEnabled()
            rule.onNodeWithTag("wallet-face-add").performClick()
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-crop").fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithTag("wallet-crop-confirm").performClick()
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-name").fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithTag("wallet-face-save").assertIsNotEnabled()
            rule.onNodeWithTag("wallet-face-name").performTextInput("  Travel  ")
            save("wallet-face-name")
            rule.onNodeWithTag("wallet-face-save").performClick()
            rule.waitUntil(10000){runBlocking{wallet.observeFaces().first()}.size==2}
            val added=runBlocking{wallet.observeFaces().first()}.single{it.key!=usedKey}
            assertEquals("Travel",added.label);assertFalse(added.inUse)
            assertEquals(listOf("Daily card"),runBlocking{wallet.observeFaces().first()}.single{it.key==usedKey}.cardNames)
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-name").fetchSemanticsNodes().isEmpty()}
            rule.onNodeWithTag("wallet-face-${added.key}").assertExists()
            rule.onNodeWithTag("wallet-face-library-counts").assertTextContains("1 / ${WalletRules.MAX_CARDS}",substring=true)
                .assertTextContains("2 / ${WalletRules.MAX_FACES}",substring=true)
            save("wallet-face-library")
            rule.onNodeWithTag("wallet-face-export-${added.key}").performClick()
            rule.waitUntil(10000){exported.length()>0L&&!vm.busy.value}
            assertArrayEquals(runBlocking{wallet.image(added.key)}!!.bytes,exported.readBytes())
            rule.onNodeWithTag("wallet-face-delete-${added.key}").assertIsEnabled().performClick()
            rule.onNodeWithTag("wallet-face-delete-confirm").performClick()
            rule.waitUntil(10000){runBlocking{wallet.observeFaces().first()}.size==1}
            assertNull(runBlocking{wallet.image(added.key)})
            assertNotNull(runBlocking{wallet.image(usedKey)})
        } finally { source.delete();exported.delete() }
    }
    @Test fun settings_opens_the_face_library_and_the_editor_applies_a_library_face() {
        val id=card("Swap card",color=0xff2f4f4f.toInt())
        val oldKey=requireNotNull(runBlocking{wallet.observeCards().first()}.single().imageKey)
        val spare=faceImage(0xffa0522d.toInt());runBlocking{wallet.addFace("Spare face",spare)}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-card-$id",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick();rule.waitForIdle()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-edit").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-library-pick").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-face-library-pick").performScrollTo().performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-pick-${spare.key}").fetchSemanticsNodes().isNotEmpty()}
        save("wallet-face-picker")
        rule.onNodeWithTag("wallet-face-pick-${spare.key}").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-pick-${spare.key}").fetchSemanticsNodes().isEmpty()}
        rule.onNodeWithTag("wallet-save").performClick()
        rule.waitUntil(10000){runBlocking{wallet.observeCards().first()}.single().imageKey==spare.key}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-name").fetchSemanticsNodes().isEmpty()}
        rule.onNodeWithContentDescription(rule.activity.getString(dev.valnook.app.R.string.nav_back)).performClick()
        rule.waitUntil(10000){
            rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isEmpty() &&
                rule.onAllNodesWithTag("nav-settings").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("nav-settings").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("settings-list").fetchSemanticsNodes().isNotEmpty()}
        val settingsList=rule.onNodeWithTag("settings-list")
        settingsList.performScrollToNode(hasTestTag("settings-card-faces"))
        val cardFaces=rule.onNodeWithTag("settings-card-faces")
        val bars=rule.onAllNodesWithTag("navigation-capsule").fetchSemanticsNodes()
        if(bars.isNotEmpty()){
            val under=cardFaces.fetchSemanticsNode().boundsInRoot.bottom-bars.first().boundsInRoot.top
            if(under>0f)settingsList.performSemanticsAction(SemanticsActions.ScrollBy){it(0f,under+16f)}
        }
        cardFaces.performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-face-$oldKey").fetchSemanticsNodes().isNotEmpty()}
        rule.onAllNodesWithTag("root-toolbar").assertCountEquals(1)
        rule.onNode(hasTestTag("root-toolbar") and hasAnyDescendant(hasTestTag("wallet-face-add"))).assertExists()
        rule.onNodeWithTag("wallet-face-delete-$oldKey").assertIsEnabled()
        rule.onNodeWithTag("wallet-face-delete-${spare.key}").assertIsNotEnabled()
        save("wallet-face-library-settings")
    }
    @Test fun bundled_demo_has_cards_and_rejects_expired_session_writes() {
        val original=wallet;card("Real collection")
        root();switchDemo(true)
        val demo=wallet;val cards=runBlocking{demo.observeCards().first()}
        assertEquals(16,cards.size);assertTrue(cards.any{it.boundCashAccountId==null})
        // Drawn faces in every geometry, photo faces (one shared by two cards) and a card whose account was deleted.
        assertEquals(6,cards.mapNotNull{it.faceStyle?.geometry}.distinct().size)
        assertEquals(4,cards.count{it.imageKey!=null});assertEquals(3,cards.mapNotNull{it.imageKey}.distinct().size)
        assertEquals(1,cards.count{it.bindingLost})
        assertTrue(runBlocking{runCatching{original.save(null,null,"Stale",null,null)}}.isFailure)
        rule.waitUntil(15000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        save("wallet-demo-overview")
        rule.onNodeWithTag("wallet-card-${cards.last().id}",useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithTag("wallet-stack").performScrollToIndex(cards.lastIndex)
        rule.onNodeWithTag("wallet-card-${cards.first().id}",useUnmergedTree=true).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        save("wallet-demo-detail")
        switchDemo(false)
        assertEquals("Real collection",runBlocking{wallet.observeCards().first()}.single().name)
        assertTrue(runBlocking{runCatching{demo.save(null,null,"Expired",null,null)}}.isFailure)
    }
    @Test fun overview_starts_at_top_and_restores_scroll_between_tabs_and_details() {
        val ids=(1..15).map{card("Position $it",color=when(it){8->0xff2754b8.toInt();7->0xffb0ac7a.toInt();else->0xff406658.toInt()})}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-card-${ids.last()}",useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
        rule.onNodeWithTag("wallet-stack").performScrollToIndex(7)
        rule.waitForIdle();rule.onNodeWithTag("root-toolbar-background").assertExists()
        val visible=ids.reversed()[7]
        val before=rule.onNodeWithTag("wallet-card-$visible",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
        rule.onNodeWithTag("nav-accounts").performClick()
        rule.waitUntil(15000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitForIdle()
        assertEquals(before,rule.onNodeWithTag("wallet-card-$visible",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top,2f)
        val frontBounds=rule.onNodeWithTag("wallet-card-${ids[6]}",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        fun frontPixel(bounds:androidx.compose.ui.geometry.Rect=frontBounds):Int {
            val bitmap=requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            return bitmap.getPixel(bounds.center.x.toInt(),(bounds.top+30f).toInt()).also{bitmap.recycle()}
        }
        val coveredPixel=frontPixel()
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithTag("wallet-card-$visible",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
            rule.mainClock.advanceTimeBy(16);save("wallet-selection-016ms")
            rule.mainClock.advanceTimeBy(80);save("wallet-selection-096ms")
            rule.mainClock.advanceTimeBy(144);save("wallet-selection-240ms")
            rule.mainClock.advanceTimeBy(256);save("wallet-selection-496ms")
            rule.mainClock.advanceTimeBy(304);save("wallet-selection-800ms")
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle();rule.onNodeWithTag("root-toolbar-background").assertDoesNotExist()
        rule.mainClock.autoAdvance=false
        try {
            rule.onNode(hasTestTag("wallet-card-$visible") and hasAnyAncestor(hasTestTag("wallet-detail")),useUnmergedTree=true).performClick()
            rule.mainClock.advanceTimeBy(16);save("wallet-return-016ms")
            rule.mainClock.advanceTimeBy(224);save("wallet-return-240ms")
            rule.mainClock.advanceTimeBy(128);save("wallet-return-368ms")
            // Bounds are clipped to the card's slot in the list, so they read as empty while the card is still more
            // than a card's height below it; by now it is within that, still on its way up.
            rule.mainClock.advanceTimeBy(112);save("wallet-return-480ms")
            val rising=rule.onNodeWithTag("wallet-card-${ids[6]}",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            assertTrue("Foreground must still be rising from below: $rising, at rest $frontBounds",rising.top>frontBounds.top+20f)
            assertEquals("Moving foreground must retain its fully opaque face",coveredPixel,frontPixel(rising))
            rule.mainClock.advanceTimeBy(128);save("wallet-return-608ms")
            rule.mainClock.advanceTimeBy(1200);save("wallet-return-1808ms")
            assertEquals(coveredPixel,frontPixel())
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        assertEquals(before,rule.onNodeWithTag("wallet-card-$visible",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top,2f)
        save("wallet-scroll-restored")
    }
    @Test fun upper_cards_fold_behind_the_selected_card_and_unfold_on_return() {
        val colors=listOf(0xffb0ac7a.toInt(),0xff2754b8.toInt(),0xff406658.toInt(),0xff86543a.toInt(),0xff635680.toInt())
        val ids=colors.mapIndexed{index,color->card("Fold $index",color=color)}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val selected=ids[1];val back=ids[2]
        val selectedBounds=rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        val backBounds=rule.onNodeWithTag("wallet-card-$back",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        val baseline=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
        val x=selectedBounds.center.x.toInt()
        val selectedColor=baseline.getPixel(x,(selectedBounds.top+30f).toInt())
        val backColor=baseline.getPixel(x,(backBounds.top+30f).toInt())
        baseline.recycle()
        val originalGap=selectedBounds.top-backBounds.top
        fun visibleGap(bitmap:Bitmap):Float {
            // Early in the return the card's fading glow still tints the lips a few levels; the five faces differ
            // by 40 or more in some channel.
            fun first(color:Int)=(0 until bitmap.height).firstOrNull{near(bitmap.getPixel(x,it),color,12)}
                ?: throw AssertionError("Opaque card face disappeared instead of being occluded")
            return (first(selectedColor)-first(backColor)).toFloat()
        }
        fun visibleGap():Float {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            return try {visibleGap(bitmap)} finally {bitmap.recycle()}
        }
        /**
         * Rows between the top card and the selected one that are lighter than the cards on both sides: the page
         * showing through where one card's edge meets the next. The faces are flat, so a strip is one shade until its
         * edge. The selected card's own edge row is left out: drawn in the transition overlay between pixels, its
         * anti-aliased edge comes out a shade light whatever lies behind it.
         */
        fun seams(bitmap:Bitmap):List<Int> {
            fun light(y:Int)=bitmap.getPixel(x,y).let{
                .3f*android.graphics.Color.red(it)+.59f*android.graphics.Color.green(it)+.11f*android.graphics.Color.blue(it)}
            val column=0 until bitmap.height
            val top=column.first{y->colors.any{near(bitmap.getPixel(x,y),it,12)}}
            val bottom=column.first{near(bitmap.getPixel(x,it),selectedColor,12)}
            return (top+3 until bottom-1).filter{light(it)>maxOf(light(it-3),light(it+3))+12f}.onEach{y->
                android.util.Log.i("WalletSeamTest","top=$top selected=$bottom row=$y "+
                    (y-6..y+6).joinToString{Integer.toHexString(bitmap.getPixel(x,it))})
            }
        }
        fun seams():List<Int> {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            return try {seams(bitmap)} finally {bitmap.recycle()}
        }
        assertEquals("No seams in the resting stack",emptyList<Int>(),seams())
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
            rule.mainClock.advanceTimeBy(128);save("wallet-selection-fold-128ms")
            val midFrame=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            val folded=try {
                assertEquals("No light line between the folding cards",emptyList<Int>(),seams(midFrame))
                visibleGap(midFrame)
            }finally{midFrame.recycle()}
            assertTrue("Upper card lips must converge behind selection",folded>0f&&folded<originalGap*.85f)
            rule.mainClock.advanceTimeBy(1000)
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        val detailTop=rule.onNode(hasTestTag("wallet-card-$selected") and hasAnyAncestor(hasTestTag("wallet-detail")),useUnmergedTree=true)
            .fetchSemanticsNode().boundsInRoot.top
        val travel=selectedBounds.top-detailTop
        val detail=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
        try {assertFalse("No upper card face may remain exposed in detail",(0 until detail.height).any{detail.getPixel(x,it)==backColor})}
        finally{detail.recycle()}
        rule.mainClock.autoAdvance=false
        try {
            rule.onNode(hasTestTag("wallet-card-$selected") and hasAnyAncestor(hasTestTag("wallet-detail")),useUnmergedTree=true).performClick()
            rule.mainClock.advanceTimeBy(96);save("wallet-return-unfold-096ms")
            assertEquals("No light line between the unfolding cards",emptyList<Int>(),seams())
            val early=visibleGap()
            rule.mainClock.advanceTimeBy(80);save("wallet-return-unfold-176ms")
            assertEquals("No light line between the unfolding cards",emptyList<Int>(),seams())
            val later=visibleGap()
            assertTrue("Upper cards must spread with the returning selection",early>0f&&later>early&&later<originalGap)
            // The card runs a little past its slot and comes back, while the card behind it covers the way.
            rule.mainClock.advanceTimeBy(176)
            val bounce=(0..16).map{if(it>0)rule.mainClock.advanceTimeBy(16);visibleGap()}
            assertTrue("The returning card must bounce past its slot: $bounce of $originalGap",bounce.any{it>originalGap+2f})
            assertTrue("The bounce stays small: $bounce of $originalGap over $travel",bounce.all{it<=originalGap+travel*.12f})
            rule.mainClock.advanceTimeBy(800)
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        assertEquals(originalGap,visibleGap(),2f)
    }
    @Test fun back_while_a_card_is_opening_returns_it_from_where_it_is() {
        // Enough cards that the selected one sits low and runs a long way: the longer the run, the later its shared
        // bounds come to rest after the scene.
        val colors=listOf(0xffb0ac7a.toInt(),0xff2754b8.toInt(),0xff406658.toInt(),0xff86543a.toInt(),0xff635680.toInt(),
            0xff9c3d5c.toInt(),0xff3f8f99.toInt(),0xffc27c2c.toInt())
        val ids=colors.mapIndexed{index,color->card("Turn $index",color=color)}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val selected=ids[1]
        val bounds=rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        val x=bounds.center.x.toInt()
        val baseline=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
        val color=baseline.getPixel(x,(bounds.top+30f).toInt())
        baseline.recycle()
        /** The selected card's top edge down the middle of the scene. */
        fun top():Int {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try {return requireNotNull((0 until bitmap.height).firstOrNull{near(bitmap.getPixel(x,it),color,12)})}
            finally{bitmap.recycle()}
        }
        val inStack=top()
        fun pixel(y:Int):Int {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try{return bitmap.getPixel(x,y)}finally{bitmap.recycle()}
        }
        // A point on the card in front of the selected one, below the selected card's lip.
        val coverY=inStack+(80*rule.density.density).toInt()
        val cover=pixel(coverY)
        assertFalse("A card must lie in front of the selected one",near(cover,color,12))
        val tops=mutableListOf<Int>()
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
            repeat(8){rule.mainClock.advanceTimeByFrame();tops+=top()}
            rule.runOnUiThread{rule.activity.onBackPressedDispatcher.onBackPressed()}
            repeat(12){rule.mainClock.advanceTimeByFrame();tops+=top();if(it==0)rule.onNodeWithTag("wallet-detail").assertExists()}
            android.util.Log.i("WalletReturnTest","stack=$inStack tops=$tops")
            assertTrue("The card must be well on its way when going back: $inStack then $tops",inStack-tops[7]>40)
            // Turning round, the card never moves faster than it already was, and it carries on up for a moment first.
            val steps=tops.zipWithNext{a,b->kotlin.math.abs(b-a)}
            assertTrue("No jump when the card turns round: $tops",steps.drop(7).all{it<=steps.take(7).max()+4})
            assertTrue("The card keeps its speed into the turn: $tops",tops.drop(8).min()<tops[7])
            // Let go, the card lands behind the cards in front of it and is never drawn over them, even for a frame.
            repeat(150){if(rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty())rule.mainClock.advanceTimeByFrame()}
            val landing=List(6){pixel(coverY).also{rule.mainClock.advanceTimeByFrame()}}
            assertTrue("The card in front stays on top: ${landing.map(Integer::toHexString)}",landing.all{near(it,cover,12)})
            rule.mainClock.advanceTimeBy(1500)
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-detail").assertDoesNotExist()
        assertEquals(inStack.toFloat(),top().toFloat(),2f)
    }
    @Test fun moving_cards_blur_and_are_sharp_again_once_they_stop() {
        // Each face is dark on its left half and light on its right; a blur shows as in-between colours at the seam.
        val lefts=listOf(0xff283040.toInt(),0xff402830.toInt(),0xff304028.toInt(),0xff383818.toInt(),0xff182838.toInt())
        val light=0xffd8d0c0.toInt()
        val ids=lefts.mapIndexed{index,color->card("Blur $index",color=color,right=light)}
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val selected=ids[1];val back=ids[2]
        val selectedBounds=rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        val backBounds=rule.onNodeWithTag("wallet-card-$back",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        val dp=rule.density.density
        // The back card folds about the scene's middle, so its seam stays there; a quarter in, its left half shows.
        val seam=selectedBounds.center.x.toInt()
        val quarter=(selectedBounds.left+selectedBounds.width/4f).toInt()
        val baseline=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
        val selectedLeft=baseline.getPixel(quarter,(selectedBounds.top+30f).toInt())
        val backLeft=baseline.getPixel(quarter,(backBounds.top+30f).toInt())
        val backRight=baseline.getPixel(seam+(selectedBounds.width/4f).toInt(),(backBounds.top+30f).toInt())
        /** How many pixels of [row] around the seam are neither the back card's left nor its right colour. */
        fun blended(bitmap:Bitmap,row:Int)=((seam-40*dp).toInt()..(seam+40*dp).toInt()).count {
            val pixel=bitmap.getPixel(it,row);!near(pixel,backLeft,40)&&!near(pixel,backRight,40)
        }
        /** The same count halfway down the back card's lip, or null once too little of the lip shows. */
        fun blendedInLip():Int? {
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try {
                fun first(color:Int)=(0 until bitmap.height).firstOrNull{near(bitmap.getPixel(quarter,it),color,12)}
                val lip=first(backLeft)?:return null
                val front=first(selectedLeft)?:return null
                return if(front-lip<8)null else blended(bitmap,(lip+front)/2)
            }finally{bitmap.recycle()}
        }
        val still=try{blended(baseline,(backBounds.top+30f).toInt())}finally{baseline.recycle()}
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
            // The blur grows as the cards fold; the most of it shows just before they are hidden.
            rule.mainClock.advanceTimeBy(80)
            val samples=(0..8).mapNotNull{if(it>0)rule.mainClock.advanceTimeBy(16);blendedInLip()}
            save("wallet-selection-blur-208ms")
            android.util.Log.i("WalletBlurTest","still=$still moving=$samples")
            val moving=samples.max()
            assertTrue("The folding cards blur: $moving at the seam, $still at rest",moving>=still+6)
            rule.mainClock.advanceTimeBy(1000)
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        rule.mainClock.autoAdvance=false
        try {
            rule.onNode(hasTestTag("wallet-card-$selected") and hasAnyAncestor(hasTestTag("wallet-detail")),useUnmergedTree=true).performClick()
            rule.mainClock.advanceTimeBy(1500)
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-detail").assertDoesNotExist()
        val stack=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
        val stopped=try{blended(stack,(backBounds.top+30f).toInt())}finally{stack.recycle()}
        android.util.Log.i("WalletBlurTest","stopped=$stopped")
        assertTrue("Back on the stack the cards are sharp again: $stopped at the seam, $still before",stopped<=still+1)
    }
    @Test fun the_panel_arrives_solid_and_only_its_content_fades_in() {
        val id=card("Fade")
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val dp=rule.density.density
        /**
         * The panel's colour and how far the ledger's top rows stray from it at most, or null while those rows are
         * not on the screen yet or still under the navigation bar. The rows skip the panel's rounded corners.
         */
        fun look():Pair<Int,Int>? {
            // Not boundsInRoot: that is clipped to the screen, and empty while the panel is still below it.
            val node=rule.onAllNodesWithTag("wallet-ledger").fetchSemanticsNodes().singleOrNull()?:return null
            val ledger=androidx.compose.ui.geometry.Rect(node.positionInRoot,node.size.toSize())
            val scene=rule.onNodeWithTag("wallet-scene").fetchSemanticsNode().boundsInRoot
            val bar=rule.onAllNodesWithTag("root-capsule").fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.top
            val bottom=minOf(scene.bottom,bar?:scene.bottom)-8*dp
            if(ledger.width<100*dp||ledger.top+64*dp>bottom)return null
            val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            try {
                val top=(ledger.top-scene.top+4*dp).toInt()
                val pixels=(top until top+(60*dp).toInt()).flatMap{y->
                    ((ledger.left-scene.left+24*dp).toInt() until (ledger.right-scene.left-24*dp).toInt()).map{bitmap.getPixel(it,y)}
                }
                val panel=pixels.groupingBy{it}.eachCount().maxBy{it.value}.key
                val channels=listOf(android.graphics.Color::red,android.graphics.Color::green,android.graphics.Color::blue)
                return panel to pixels.maxOf{pixel->channels.maxOf{kotlin.math.abs(it(pixel)-it(panel))}}
            }finally{bitmap.recycle()}
        }
        var arriving:Pair<Int,Int>?=null
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
            repeat(60){if(arriving==null){rule.mainClock.advanceTimeByFrame();arriving=look()}}
            save("wallet-selection-panel-arriving")
            rule.mainClock.advanceTimeBy(1500)
        }finally{rule.mainClock.autoAdvance=true}
        rule.waitForIdle()
        val (panel,faint)=requireNotNull(arriving){"The ledger's top never came into view"}
        val (settled,clear)=requireNotNull(look())
        android.util.Log.i("WalletFadeTest","arriving=$faint settled=$clear")
        assertTrue("The panel is solid as it comes in",near(panel,settled,6))
        assertTrue("The settled ledger shows its text: $clear",clear>80)
        assertTrue("The ledger's text is still faint as the panel comes in: $faint against $clear",faint<clear/2)
    }
    @Test fun with_animations_off_a_card_opens_and_returns_at_once() {
        ReducedMotion.override=true
        try {
            val colors=listOf(0xffb0ac7a.toInt(),0xff2754b8.toInt(),0xff406658.toInt(),0xff86543a.toInt(),0xff635680.toInt())
            val ids=colors.mapIndexed{index,color->card("Still $index",color=color)}
            root();rule.onNodeWithTag("nav-wallet").performClick()
            rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
            rule.waitForIdle()
            val selected=ids[1];val back=ids[2]
            val selectedBounds=rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            val backBounds=rule.onNodeWithTag("wallet-card-$back",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            val x=selectedBounds.center.x.toInt()
            val baseline=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
            val selectedColor=baseline.getPixel(x,(selectedBounds.top+30f).toInt())
            val backColor=baseline.getPixel(x,(backBounds.top+30f).toInt())
            baseline.recycle()
            /** The first row of [color] down the middle of the card, or null when none shows. */
            fun top(color:Int):Int? {
                val bitmap=rule.onNodeWithTag("wallet-scene").captureToImage().asAndroidBitmap()
                try {return (0 until bitmap.height).firstOrNull{bitmap.getPixel(x,it)==color}}finally{bitmap.recycle()}
            }
            val inStack=requireNotNull(top(selectedColor))
            // A few frames, against more than half a second of motion: the card must already be where it stays.
            rule.mainClock.autoAdvance=false
            val opened:Int?
            try {
                rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
                rule.mainClock.advanceTimeBy(64)
                opened=top(selectedColor)
                assertNull("Upper cards must already be folded away",top(backColor))
            }finally{rule.mainClock.autoAdvance=true}
            rule.waitForIdle()
            rule.onNodeWithTag("wallet-detail").assertExists()
            assertEquals(requireNotNull(top(selectedColor)).toFloat(),requireNotNull(opened).toFloat(),1f)
            rule.mainClock.autoAdvance=false
            val returned:Int?
            try {
                rule.runOnUiThread{rule.activity.onBackPressedDispatcher.onBackPressed()}
                rule.mainClock.advanceTimeBy(64)
                returned=top(selectedColor)
            }finally{rule.mainClock.autoAdvance=true}
            rule.waitForIdle()
            rule.onNodeWithTag("wallet-detail").assertDoesNotExist()
            assertEquals(inStack.toFloat(),requireNotNull(returned).toFloat(),1f)
        }finally{ReducedMotion.override=false}
    }
    @Test fun startup_preloads_card_faces_and_detail_retains_the_same_stack() {
        val ids=(1..15).map{card("Warm $it",color=0xff000000.toInt() or ((50+it*8)*0x010101))}
        root()
        val overview=rule.runOnUiThread {
            androidx.lifecycle.ViewModelProvider(rule.activity)["wallet-overview-${graph.sessionId}",WalletOverviewViewModel::class.java]
        }
        val last=runBlocking{wallet.observeCards().first()}.last()
        rule.waitUntil(10000){overview.cards.value?.size==15&&overview.cache.peek(requireNotNull(last.imageKey))!=null}
        // This is checked before the user ever opens Wallet.
        rule.onNodeWithTag("wallet-stack").assertDoesNotExist()
        rule.waitUntil(15000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("nav-wallet").performClick()
        rule.onNodeWithTag("wallet-stack").performScrollToIndex(4)
        val position=rule.runOnUiThread{overview.scroll.firstVisibleItemIndex to overview.scroll.firstVisibleItemScrollOffset}
        val visible=ids.reversed()[4]
        val selectedImage=requireNotNull(overview.cards.value?.first{it.id==visible}?.imageKey)
        rule.waitUntil(10000){overview.cache.peek(selectedImage)!=null}
        val warmed=overview.cache.peek(selectedImage)
        rule.onNodeWithTag("wallet-card-$visible",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
        rule.waitForIdle()
        // The hidden stack stays laid out but has no accessible duplicate controls.
        rule.onNodeWithTag("wallet-stack").assertDoesNotExist()
        assertTrue(rule.runOnUiThread{overview.scroll.layoutInfo.visibleItemsInfo.isNotEmpty()})
        val inDetail=overview.cache.peek(selectedImage)
        assertSame("Visible card decode must survive entry (${warmed?.bitmap?.width} -> ${inDetail?.bitmap?.width})",warmed,inDetail)
        rule.onNode(hasTestTag("wallet-card-$visible") and hasAnyAncestor(hasTestTag("wallet-detail")),useUnmergedTree=true).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-detail").assertDoesNotExist()
        assertEquals(position,rule.runOnUiThread{overview.scroll.firstVisibleItemIndex to overview.scroll.firstVisibleItemScrollOffset})
        save("wallet-warm-return")
    }
    @Test fun concurrent_card_requests_share_one_decode_and_memory_trim_keeps_shown_faces() {
        card("Shared image")
        val imageKey=requireNotNull(runBlocking{wallet.observeCards().first()}.single().imageKey)
        val reads=java.util.concurrent.atomic.AtomicInteger()
        val counting=object:WalletRepository by wallet {
            override suspend fun image(key:String):dev.valnook.domain.model.WalletImage? {
                reads.incrementAndGet();kotlinx.coroutines.delay(20);return wallet.image(key)
            }
        }
        val cache=WalletImageCache(counting)
        val images=runBlocking{(1..20).map{async{cache.load(imageKey,600)}}.map{it.await()}}
        assertEquals(1,reads.get());assertNotNull(images.first())
        assertTrue(images.all{it===images.first()})
        assertEquals(600,requireNotNull(images.first()).bitmap.width)
        // The preload and the laid-out card can round the width a pixel apart; that must not decode again.
        assertSame(images.first(),runBlocking{cache.load(imageKey,601)});assertSame(images.first(),cache.peek(imageKey,599))
        assertEquals(1,reads.get())
        // A trim drops the strong cache only: a face still held on screen is served as it is, with its tint.
        cache.clear()
        assertSame(images.first(),cache.peek(imageKey,600))
        assertSame(images.first(),runBlocking{cache.load(imageKey,600)});assertEquals(1,reads.get())
        assertEquals(images.first()!!.tint,cache.tint(imageKey))
    }
    @Test fun system_back_from_collapsed_detail_restores_the_card_stack() {
        root();switchDemo(true)
        rule.waitUntil(10000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
        val cards=runBlocking{wallet.observeCards().first()}
        rule.waitUntil(15000){rule.onAllNodesWithTag("nav-wallet").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-stack").performScrollToIndex(cards.lastIndex-1)
        val selected=cards[1].id
        val before=rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top
        rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).performTouchInput{click(androidx.compose.ui.geometry.Offset(center.x,20f))}
        rule.waitForIdle()
        rule.onNodeWithTag("wallet-ledger").performTouchInput{swipeUp()}
        rule.waitForIdle();rule.onNodeWithTag("root-toolbar-background").assertExists()
        rule.mainClock.autoAdvance=false
        try {
            rule.runOnUiThread{rule.activity.onBackPressedDispatcher.onBackPressed()}
            rule.mainClock.advanceTimeBy(160);save("wallet-return-collapsed-160ms")
            rule.mainClock.advanceTimeBy(240);save("wallet-return-collapsed-400ms")
            rule.mainClock.advanceTimeBy(800)
        } finally {rule.mainClock.autoAdvance=true}
        rule.waitForIdle();rule.onNodeWithTag("wallet-detail").assertDoesNotExist()
        assertEquals(before,rule.onNodeWithTag("wallet-card-$selected",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot.top,2f)
    }
    @Test fun existing_record_route_returns_to_selected_wallet_month() {
        val cash=runBlocking {
            graph.commands.execute(SaveAccount(UUID.randomUUID().toString(),null,null,"History bank","",listOf(CashBalanceChange("USD",30000,null,name="Everyday"))))
            val account=graph.overview.snapshot().cash.single()
            val entry=graph.cash.observeCashEntries(account.id,50).first().single()
            graph.commands.execute(EditCashEntry(UUID.randomUUID().toString(),entry.id,entry.revision,entry.delta_minor,
                java.time.LocalDate.of(2026,9,22).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),"September"))
            account
        }
        val id=card("History",cash.id)
        root();rule.onNodeWithTag("nav-wallet").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-stack").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-card-$id",useUnmergedTree=true).performClick()
        rule.onNodeWithTag("wallet-month-previous").performScrollTo().performClick()
        // A noted change shows its note in place of the source label.
        rule.waitUntil(10000){rule.onAllNodesWithText("September").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithText("September").performScrollTo().performClick()
        rule.waitUntil(10000){rule.onAllNodesWithText(rule.activity.getString(dev.valnook.core.designsystem.R.string.cash_entry_detail)).fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription(rule.activity.getString(dev.valnook.app.R.string.nav_back)).performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("wallet-detail").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithTag("wallet-month").performScrollTo().assertTextContains(
            dev.valnook.designsystem.localMonthLabel(YearMonth.of(2026,9),rule.activity.resources.configuration.locales[0]))
        save("wallet-record-return-month")
        rule.onNodeWithTag("wallet-delete").performClick()
        rule.onNodeWithTag("wallet-delete-confirm").performClick()
        rule.waitUntil(10000){runBlocking{wallet.observeCards().first()}.isEmpty()}
        assertEquals(1,runBlocking{graph.overview.snapshot()}.cash.size)
        assertEquals(1,runBlocking{graph.cash.observeCashEntries(cash.id,50).first()}.size)
    }
}
