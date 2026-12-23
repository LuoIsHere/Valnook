package dev.valnook.feature.cash

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.valnook.designsystem.*
import dev.valnook.domain.calculation.AssetValuation
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.MonotoneCurve
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * Parent account overview rendered inside Wallet detail when a card is linked to a main account.
 * Displays net worth, available cash, a 3-month trend sparkline, every sub-account row, and deposit/investment links.
 */
@Composable
fun CashParentOverview(
    account: SavingsAccount,
    snapshot: AssetSnapshot,
    trendPoints: List<StatisticsPoint>,
    onOpenAccount: (Long) -> Unit,
    onOpenCash: (Long, Long) -> Unit,
    onOpenDeposits: (Long) -> Unit,
    onOpenInvestments: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val overview = remember(snapshot) { AssetValuation.calculate(snapshot) }
    val assets = overview.accounts.firstOrNull { it.account.id == account.id }
    val subAccounts = remember(snapshot, account.id) { snapshot.cash.filter { it.account_id == account.id } }
    val depositCount = remember(snapshot, account.id) { snapshot.deposits.count { !it.closed && it.account_id == account.id } }
    val holdingCount = remember(snapshot, account.id) {
        snapshot.positions.count { it.account_id == account.id && it.holding_quantity_e8 > 0 }
    }
    Column(modifier.fillMaxWidth().testTag("wallet-parent-overview"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ParentHeaderCard(account, assets, trendPoints) { onOpenAccount(account.id) }
        if (subAccounts.isNotEmpty()) {
            ParentSubAccountsCard(account.id, subAccounts, onOpenCash)
        }
        if (depositCount > 0 || holdingCount > 0) {
            ParentHoldingsCard(
                accountId = account.id,
                assets = assets,
                depositCount = depositCount,
                holdingCount = holdingCount,
                onOpenDeposits = onOpenDeposits,
                onOpenInvestments = onOpenInvestments,
            )
        }
    }
}

@Composable
private fun ParentHeaderCard(
    account: SavingsAccount,
    assets: AccountAssets?,
    trendPoints: List<StatisticsPoint>,
    onOpenAccount: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val desc = stringResource(R.string.cash_view_account_details)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onOpenAccount)
                .semantics { contentDescription = desc }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AccountAvatar(account.icon.symbol, account.icon.imageKey, size = 34.dp)
            Text(account.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            RowChevron()
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.cash_parent_net_worth), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                val total = assets?.total
                val style = MaterialTheme.typography.headlineSmall
                if (total != null && total.currency != null) {
                    Text(
                        formatConvertedTotal(total),
                        style = style.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        autoSize = TextAutoSize.StepBased(12.sp, style.fontSize, 0.5.sp),
                    )
                    val avail = assets.availableCash
                    if (avail.currency != null) {
                        Text(
                            "${stringResource(R.string.cash_parent_available_cash)} ${formatConvertedTotal(avail)}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    if (total.missing.isNotEmpty()) {
                        Text(
                            stringResource(R.string.cash_parent_missing_rate),
                            style = MaterialTheme.typography.labelSmall,
                            color = LocalTagPalette.current.attention.content,
                        )
                    }
                } else {
                    Text(
                        stringResource(R.string.cash_parent_no_base_currency),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            ParentSparkline(trendPoints)
        }
    }
}

@Composable
private fun ParentSparkline(points: List<StatisticsPoint>) {
    if (points.size < 2) return
    val raw = remember(points) { points.map { it.value } }
    val valid = remember(raw) { raw.filterNotNull() }
    if (valid.size < 2) return
    val normalized = remember(raw, valid) {
        val low = valid.minOrNull() ?: BigDecimal.ZERO
        val high = valid.maxOrNull() ?: BigDecimal.ZERO
        val range = high.subtract(low).takeIf { it.signum() != 0 }
        raw.map { value ->
            value?.let {
                if (range == null) 0.5f
                else 0.08f + 0.84f * (1f - it.subtract(low).divide(range, 10, RoundingMode.HALF_UP).toFloat())
            }
        }
    }
    TrendChart(
        values = normalized,
        labels = emptyList(),
        selection = null,
        onSelect = {},
        curvePath = { pts ->
            Path().apply {
                if (pts.isNotEmpty()) {
                    moveTo(pts.first().x, pts.first().y)
                    val curve = dev.valnook.domain.calculation.MonotoneCurve
                        .segments(pts.map { dev.valnook.domain.calculation.CurvePoint(it.x, it.y) })
                    curve.forEach { s ->
                        cubicTo(s.control1.x, s.control1.y, s.control2.x, s.control2.y, s.end.x, s.end.y)
                    }
                }
            }
        },
        description = stringResource(R.string.cash_parent_net_worth),
        readout = "",
        modifier = Modifier.width(84.dp).height(34.dp),
        compact = true,
    )
}

@Composable
private fun ParentSubAccountsCard(
    accountId: Long,
    subAccounts: List<CashAccount>,
    onOpenCash: (Long, Long) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now(LocalLedgerZone.current)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.cash_sub_accounts_title),
            Modifier.padding(start = 4.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
            color = colors.onSurfaceVariant,
        )
        GlassCard {
            subAccounts.forEachIndexed { index, cash ->
                if (index > 0) FormDivider()
                val credit = cash.type == BalanceAccountType.CREDIT
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenCash(accountId, cash.id) }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("wallet-parent-sub-${cash.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                cash.name.ifBlank { cash.currency.code },
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                stringResource(if (credit) R.string.cash_credit_account else R.string.cash_savings_account),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        val profile = cash.creditProfile
                        if (credit && profile != null) {
                            val billing = CreditBillingCalendar.calculate(today, profile.statementDay, profile.dueRule)
                            StatusTag(
                                creditBillingText(billing),
                                if (billing.daysRemaining <= BILL_ATTENTION_DAYS) TagTone.ATTENTION else TagTone.NEUTRAL,
                            )
                        }
                    }
                    Text(
                        "${DecimalRules.format_display(cash.balance_minor, cash.currency.fraction_digits)} ${cash.currency.code}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                        color = if (!credit && cash.balance_minor < 0) colors.error else colors.onSurface,
                        maxLines = 1,
                    )
                    RowChevron()
                }
            }
        }
    }
}

@Composable
private fun ParentHoldingsCard(
    accountId: Long,
    assets: AccountAssets?,
    depositCount: Int,
    holdingCount: Int,
    onOpenDeposits: (Long) -> Unit,
    onOpenInvestments: (Long) -> Unit,
) {
    GlassCard {
        if (depositCount > 0) {
            Row(
                Modifier.fillMaxWidth().clickable { onOpenDeposits(accountId) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.cash_parent_deposits), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                assets?.depositValue?.takeIf { it.currency != null }?.let {
                    Text(formatConvertedTotal(it), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
                }
                Text(depositCount.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                RowChevron()
            }
        }
        if (depositCount > 0 && holdingCount > 0) FormDivider()
        if (holdingCount > 0) {
            Row(
                Modifier.fillMaxWidth().clickable { onOpenInvestments(accountId) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.cash_parent_investments), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                assets?.investmentValue?.takeIf { it.currency != null }?.let {
                    Text(formatConvertedTotal(it), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
                }
                Text(holdingCount.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                RowChevron()
            }
        }
    }
}

private fun formatConvertedTotal(total: ConvertedTotal): String {
    val currency = total.currency ?: return "—"
    val rounded = total.amount.setScale(currency.fraction_digits, RoundingMode.HALF_UP)
        .movePointRight(currency.fraction_digits)
        .longValueExact()
    return "${DecimalRules.format_display(rounded, currency.fraction_digits)} ${currency.code}"
}
