package dev.valnook.feature.wallet

import androidx.compose.ui.res.stringResource
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.valnook.designsystem.*
import dev.valnook.domain.model.WalletRules
import dev.valnook.domain.repository.WALLET_HOLDER_MAX
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.walletCvvValid

private fun Context.activity(): Activity? = when(this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

@Composable internal fun WalletPrivateProtection(state: WalletPrivateState) {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val window=LocalContext.current.activity()?.window
    DisposableEffect(state,lifecycle) {
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP)state.conceal() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer);state.conceal() }
    }
    // Recomposes only when this changes, not on each frame of a turn. Read as a plain value: the effect's disposal
    // must see the value it was started with, not the new one.
    val sensitive=remember(state){derivedStateOf{state.sensitive}}.value
    DisposableEffect(window,sensitive) {
        val alreadySecure=window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE)!=0
        if(sensitive) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if(sensitive&&!alreadySecure)window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

internal val PrivateDialogProperties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn)

@Composable internal fun WalletPrivateWarningDialog(
    onCancel: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    dev.valnook.designsystem.PolicyNoticeDialog(
        stringResource(R.string.wallet_private_card_details),
        listOf(
            R.string.wallet_card_numbers_cardholder_names_expiry,
            R.string.wallet_details_entered_here_are_encrypted,
            R.string.wallet_uninstalling_clearing_app_data_successfully,
            R.string.wallet_copying_field_places_system_clipboard,
        ).map { stringResource(it) },
        stringResource(R.string.wallet_fullest_extent_permitted_by_applicable),
        stringResource(R.string.wallet_cancel),
        stringResource(R.string.wallet_don_t_show_again),
        stringResource(R.string.wallet_ok),
        onCancel,
        onConfirm,
        dev.valnook.designsystem.PolicyNoticeTags(
            "wallet-private-warning",
            skip = "wallet-private-warning-skip",
            confirm = "wallet-private-warning-confirm",
        ),
        properties = PrivateDialogProperties,
    )
}

@Composable internal fun WalletPrivateNoticeDialog(
    shown: WalletPrivateNotice,
    onDismiss: () -> Unit,
    onResolve: (() -> Unit)? = null,
) {
    AnimatedGlassDialog(true, onDismiss, properties = PrivateDialogProperties) {
        val context = LocalContext.current
        DialogCard(stringResource(R.string.wallet_private_details_unavailable), buttons = {
            TextButton(onDismiss, Modifier.testTag("wallet-private-notice-ok")) {
                Text(stringResource(R.string.wallet_ok_2))
            }
            if (shown == WalletPrivateNotice.NO_SCREEN_LOCK) TextButton({
                onDismiss()
                runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }, Modifier.testTag("wallet-private-notice-settings")) {
                Text(stringResource(R.string.wallet_private_open_settings))
            }
            if (shown == WalletPrivateNotice.KEY_INVALIDATED && onResolve != null) TextButton({
                onDismiss()
                onResolve()
            }, Modifier.testTag("wallet-private-notice-resolve")) {
                Text(stringResource(R.string.wallet_private_resolve))
            }
        }) {
            Text(stringResource(when (shown) {
                WalletPrivateNotice.UNAVAILABLE -> R.string.wallet_could_not_securely_read_save
                WalletPrivateNotice.NOT_CONFIRMED -> R.string.wallet_private_not_confirmed
                WalletPrivateNotice.NO_SCREEN_LOCK -> R.string.wallet_private_needs_screen_lock
                WalletPrivateNotice.KEY_INVALIDATED -> R.string.wallet_private_key_invalidated
                WalletPrivateNotice.CHANGED_ELSEWHERE -> R.string.wallet_private_changed_elsewhere
            }), Modifier.testTag("wallet-private-notice-${shown.name.lowercase()}"))
        }
    }
}

/** [onResolve] opens where card backs that can never be read again are brought back or cleared; null hides it. */
@Composable internal fun WalletPrivateDialogs(state:WalletPrivateState,onResolve:(()->Unit)?=null) {
    // The text is in res/values and res/values-b+zh+Hans (wallet_*): edit both translations together. Keep the encryption
    // algorithm and exclusions aligned with docs/PRIVACY_POLICY_{CN,EN}.md and feature/settings/src/main/res/raw*/privacy_policy.txt.
    // The notice names Keystore and AES-GCM but not the back and edge colors, which an encrypted backup carries only
    // with the card details it includes. Both disclaimers are bold in both languages and must match the sentences
    // PrivacyPolicyScreen bolds; "don't show again" only affects this device.
    if(state.warning) {
        WalletPrivateWarningDialog(state::cancelWarning, state::confirmWarning)
    }
    state.draft?.let { value -> PrivateEditor(state,value) }
    if(state.discard) AnimatedGlassDialog(true,{state.discard=false},properties=PrivateDialogProperties) {
        DialogCard(stringResource(R.string.wallet_discard_unsaved_changes),buttons={
            TextButton({state.discard=false}){Text(stringResource(R.string.wallet_keep_editing))}
            TextButton(state::discardEdit,Modifier.testTag("wallet-private-discard")){Text(stringResource(R.string.wallet_discard))}
        }) {}
    }
    state.notice?.let { shown -> WalletPrivateNoticeDialog(shown, { state.notice = null }, onResolve) }
}

@Composable private fun PrivateEditor(state:WalletPrivateState,value:WalletPrivateContent) {
    // Labels/helpers are bilingual; entered values and HEX codes are locale-independent.
    // 文案需中英同步；卡号中的符号、前导零和颜色值不能随语言转换。
    var palette by remember { mutableStateOf(false) }
    var tooLong by remember { mutableStateOf(false) }
    val editLabel=stringResource(R.string.wallet_card_back_colors)
    val maximumHeight=with(LocalDensity.current){LocalWindowInfo.current.containerSize.height.toDp()}*.85f
    AnimatedGlassDialog(true,state::cancelEdit,properties=PrivateDialogProperties) {
        // The dialog is its own window: only its focus manager and keyboard controller reach the fields.
        val keyboard=LocalSoftwareKeyboardController.current
        val focus=LocalFocusManager.current
        // The title carries the colour button; only the form scrolls, the buttons stay in view.
        DialogCard(Modifier.heightIn(max=maximumHeight),buttons={
            TextButton(state::cancelEdit,enabled=!state.saving,modifier=Modifier.testTag("wallet-private-cancel")){Text(stringResource(R.string.wallet_cancel))}
            PrimaryButton({focus.clearFocus();keyboard?.hide();state.save()},enabled=!state.saving&&!tooLong&&walletCvvValid(value.cvv1)&&walletCvvValid(value.cvv2),
                modifier=Modifier.testTag("wallet-private-save")){Text(if(state.saving)stringResource(R.string.wallet_saving)else stringResource(R.string.wallet_save))}
        },title={
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(stringResource(R.string.wallet_private_card_details_2),Modifier.weight(1f))
                IconButton({focus.clearFocus();keyboard?.hide();palette=!palette},Modifier.testTag("wallet-private-palette")
                    .semantics{contentDescription=editLabel},enabled=!state.saving){WalletPaletteIcon()}
            }
        }) { Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            WalletCardBack(value,Modifier.fillMaxWidth().aspectRatio(WalletRules.ASPECT).clip(RoundedCornerShape(18.dp)))
            if(palette) PrivatePalette(value,state::updateDraft,!state.saving)
            WalletPrivateBackFields(value, !state.saving, tooLong, { tooLong = it }, state::updateDraft)
        } }
    }
}

@Composable internal fun WalletPrivateBackFields(
    value: WalletPrivateContent,
    enabled: Boolean,
    tooLong: Boolean,
    onTooLong: (Boolean) -> Unit,
    onChange: (WalletPrivateContent) -> Unit,
) {
    ValnookTextField(value.number, { text ->
        val cleaned = text.filterNot { it.isISOControl() }
        val over = cleaned.codePointCount(0, cleaned.length) > 38
        onTooLong(over)
        if (!over) onChange(value.copy(number = cleaned))
    }, label = stringResource(R.string.wallet_card_number), enabled = enabled,
        error = if (tooLong) stringResource(R.string.wallet_up_38_characters) else null,
        supporting = stringResource(R.string.wallet_up_38_characters_symbols_allowed), tag = "wallet-private-number")
    SwitchRow(stringResource(R.string.wallet_show_card_number_spacing), value.showNumberSpacing,
        { onChange(value.copy(showNumberSpacing = it)) }, Modifier.testTag("wallet-private-spacing"),
        enabled = enabled, contentPadding = PaddingValues(horizontal = 4.dp))
    PrivateInput(stringResource(R.string.wallet_expiry_mm_yy), value.expiry, "wallet-private-expiry", enabled) {
        onChange(value.copy(expiry = it))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f)) {
            PrivateInput("CVV1", value.cvv1, "wallet-private-cvv1", enabled, cvv = true) { onChange(value.copy(cvv1 = it)) }
        }
        Box(Modifier.weight(1f)) {
            PrivateInput("CVV2", value.cvv2, "wallet-private-cvv2", enabled, cvv = true) { onChange(value.copy(cvv2 = it)) }
        }
    }
    PrivateInput(stringResource(R.string.wallet_cardholder), value.holder, "wallet-private-holder", enabled,
        maxCodePoints = WALLET_HOLDER_MAX) { onChange(value.copy(holder = it)) }
    Text(stringResource(R.string.wallet_encrypted_device_only_excluded_from),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** [maxCodePoints] counts characters as WalletPrivateContent.validated does; other text fields keep the 16-unit limit. */
@Composable private fun PrivateInput(label:String,value:String,tag:String,enabled:Boolean,cvv:Boolean=false,
    maxCodePoints:Int?=null,change:(String)->Unit) {
    val invalid=cvv&&!walletCvvValid(value)
    ValnookTextField(value,{
        val cleaned=it.filterNot(Char::isISOControl)
        if(cvv) { if(walletCvvValid(it))change(it) }
        else if(maxCodePoints!=null) { if(cleaned.codePointCount(0,cleaned.length)<=maxCodePoints)change(cleaned) }
        else if(it.length<=16)change(cleaned)
    },label=label,enabled=enabled,keyboardType=if(cvv)KeyboardType.NumberPassword else KeyboardType.Text,isError=invalid,
        supporting=when {
            cvv -> stringResource(R.string.wallet_up_4_digits_optional)
            maxCodePoints!=null -> stringResource(R.string.wallet_up_characters_optional, maxCodePoints)
            else -> null
        },tag=tag)
}

@Composable internal fun PrivatePalette(value:WalletPrivateContent,change:(WalletPrivateContent)->Unit,enabled:Boolean) {
    var edge by remember { mutableStateOf(false) }
    val current=if(edge)value.edgeColor else value.backColor
    var hex by remember(current,edge) { mutableStateOf("%06X".format(current and 0xffffff)) }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        ValnookFilterChip(!edge,{edge=false},label={Text(stringResource(R.string.wallet_back))})
        ValnookFilterChip(edge,{edge=true},label={Text(stringResource(R.string.wallet_edge))})
    }
    fun pick(color:Long){change(if(edge)value.copy(edgeColor=color)else value.copy(backColor=color))}
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        listOf(0xff41464fL,0xff181b20L,0xff858b94L,0xffd8d6d0L,0xff485b6cL,0xff715b64L).forEach { color ->
            val description=stringResource(R.string.wallet_select_color)+" %06X".format(color and 0xffffff)
            Box(Modifier.size(40.dp).clip(CircleShape).background(Color(color.toInt()))
                .then(if(color==current)Modifier.border(2.dp,MaterialTheme.colorScheme.onSurface,CircleShape)else Modifier)
                .clickable(enabled=enabled){pick(color)}.semantics{contentDescription=description;selected=color==current})
        }
    }
    ValnookTextField(hex,{text->
        val cleaned=text.removePrefix("#").uppercase()
        if(cleaned.length<=6&&cleaned.all{it in '0'..'9'||it in 'A'..'F'}) {
            hex=cleaned
            if(cleaned.length==6)pick(0xff000000L or cleaned.toLong(16))
        }
    },label=stringResource(R.string.wallet_custom_color_hex),prefix="#",enabled=enabled,
        supporting=stringResource(R.string.wallet_six_hexadecimal_digits),tag="wallet-private-color")
}
