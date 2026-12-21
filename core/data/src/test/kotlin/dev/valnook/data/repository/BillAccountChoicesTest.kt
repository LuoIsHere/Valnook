package dev.valnook.data.repository

import dev.valnook.data.database.BillAccountRow
import dev.valnook.domain.model.AccountGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BillAccountChoicesTest {
    private fun row(id: Long, balance: Long, credit: Boolean = true, limit: Long? = null, source: Long? = null,
        main: Long = 1, currency: String = "CNY", ratioE8: Long? = null,
        groupId: Long = AccountGroup.DEFAULT_ID, groupName: String = "",
        accountName: String = "Synthetic Bank $main", subName: String = "Card $id") =
        BillAccountRow(id, main, accountName, subName, currency, balance, false, 0, true, 0, id, "SYMBOL",
            "account_balance", credit, limit, source, limit_ratio_e8 = ratioE8,
            group_id = groupId, group_name = groupName)

    private fun available(rows: List<BillAccountRow>, id: Long) =
        choices(rows).single { it.cashAccountId == id }.availableCreditMinor

    @Test fun an_overpayment_adds_to_the_limit() {
        assertEquals(4_500L, available(listOf(row(1, 4_500, limit = 0)), 1))
        assertEquals(10_200L, available(listOf(row(1, 200, limit = 10_000)), 1))
    }

    @Test fun a_shared_limit_counts_every_member() {
        val rows = listOf(row(1, -12_000, limit = 20_000), row(2, -3_000, source = 1), row(3, 3_000, source = 1))
        assertEquals(8_000L, available(rows, 1))
        assertEquals(8_000L, available(rows, 3))
    }

    @Test fun a_shared_limit_reaches_other_main_accounts_and_currencies_through_the_ratio() {
        // 100.00 CNY shared by a CNY card in another main account and a USD card at 1 USD = 7.1 CNY.
        val rows = listOf(row(1, -1_000, limit = 10_000), row(2, -500, source = 1, main = 2),
            row(3, -1, source = 1, main = 3, currency = "USD", ratioE8 = 710_000_000))
        assertEquals(8_492L, available(rows, 1))
        assertEquals(8_492L, available(rows, 2))
        assertEquals(1_196L, available(rows, 3))
    }

    @Test fun without_a_limit_only_an_overpayment_is_available() {
        assertEquals(700L, available(listOf(row(1, 700)), 1))
        assertNull(available(listOf(row(1, -700)), 1))
        assertNull(available(listOf(row(1, 700, credit = false)), 1))
    }

    @Test fun account_group_is_projected_and_formatted_with_omissions() {
        val mapped = choices(listOf(
            row(1, 0, groupId = AccountGroup.DEFAULT_ID, groupName = "Default", accountName = "Main", subName = "CNY"),
            row(2, 0, groupId = 2L, groupName = "Bank A", accountName = "Card X", subName = "CNY"),
            row(3, 0, groupId = 2L, groupName = "Bank A", accountName = "Card Y", subName = ""),
            row(4, 0, groupId = 3L, groupName = "Main", accountName = "Main", subName = "USD"),
            row(5, 0, groupId = 4L, groupName = "   ", accountName = "Cash", subName = "CNY"),
        )).associateBy { it.cashAccountId }

        assertEquals(AccountGroup.DEFAULT_ID, mapped.getValue(1).groupId)
        assertEquals("Default", mapped.getValue(1).groupName)
        assertEquals("Main · CNY", mapped.getValue(1).labelWithGroup())
        assertEquals("Bank A › Card X · CNY", mapped.getValue(2).labelWithGroup())
        assertEquals("Bank A › Card Y", mapped.getValue(3).labelWithGroup())
        assertEquals("Main · USD", mapped.getValue(4).labelWithGroup())
        assertEquals("Cash · CNY", mapped.getValue(5).labelWithGroup())
    }
}
