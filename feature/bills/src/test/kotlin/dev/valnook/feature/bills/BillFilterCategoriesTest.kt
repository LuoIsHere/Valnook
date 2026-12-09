package dev.valnook.feature.bills

import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillCategoryKind.EXPENSE
import dev.valnook.domain.model.BillCategoryKind.INCOME
import org.junit.Assert.assertEquals
import org.junit.Test

/** How the category filter groups, orders and names categories. Synthetic categories only. */
class BillFilterCategoriesTest {
    private fun category(id: Long, kind: BillCategoryKind, name: String, order: Long, parent: Long? = null,
        hidden: Boolean = false) = BillCategory(id, kind, parent, null, name, "circle", "grey", order, hidden, null, 1)

    private val food = category(1, EXPENSE, "Food", 0)
    private val travel = category(2, EXPENSE, "Travel", 1)
    private val otherOut = category(3, EXPENSE, "Other", 2)
    private val pay = category(4, INCOME, "Pay", 0)
    private val otherIn = category(5, INCOME, "Other", 1)
    private val lunch = category(11, EXPENSE, "Lunch", 1, parent = 1)
    private val breakfast = category(12, EXPENSE, "Breakfast", 0, parent = 1)
    private val taxi = category(21, EXPENSE, "Taxi", 0, parent = 2)
    private val unsorted = category(31, EXPENSE, "Unsorted", 0, parent = 3)
    private val refund = category(51, INCOME, "Tax refund", 0, parent = 5)

    /** As the database lists them: by kind, every parent before any child, then by order. */
    private val stored = listOf(food, travel, otherOut, breakfast, taxi, unsorted, lunch, pay, otherIn, refund)

    private fun names(groups: List<FilterCategoryGroup>) = groups.map { group ->
        group.parent.customName + group.children.joinToString("") { " > " + it.customName }
    }

    @Test fun each_parent_is_followed_by_its_own_children_in_order() {
        assertEquals(listOf("Food > Breakfast > Lunch", "Travel > Taxi", "Other > Unsorted"),
            names(filterCategoryGroups(stored, EXPENSE, null)))
        assertEquals(listOf("Pay", "Other > Tax refund"), names(filterCategoryGroups(stored, INCOME, null)))
        // Their own order wins over the order they come in, with the id breaking ties.
        val tied = category(13, EXPENSE, "Dinner", 1, parent = 1)
        assertEquals(listOf("Food > Breakfast > Lunch > Dinner", "Travel > Taxi", "Other > Unsorted"),
            names(filterCategoryGroups(listOf(tied) + stored.reversed(), EXPENSE, null)))
    }

    @Test fun hidden_categories_are_left_out_unless_selected() {
        val hiddenLunch = lunch.copy(hidden = true)
        val hiddenTravel = travel.copy(hidden = true)
        val hiddenTaxi = taxi.copy(hidden = true)
        val list = listOf(food, hiddenTravel, otherOut, breakfast, hiddenTaxi, unsorted, hiddenLunch)
        assertEquals(listOf("Food > Breakfast", "Other > Unsorted"), names(filterCategoryGroups(list, EXPENSE, null)))
        // The selected one stays, and a selected child keeps its hidden parent so it can be seen.
        assertEquals(listOf("Food > Breakfast > Lunch", "Other > Unsorted"),
            names(filterCategoryGroups(list, EXPENSE, hiddenLunch.id)))
        assertEquals(listOf("Food > Breakfast", "Travel > Taxi", "Other > Unsorted"),
            names(filterCategoryGroups(list, EXPENSE, hiddenTaxi.id)))
        assertEquals(listOf("Food > Breakfast", "Travel", "Other > Unsorted"),
            names(filterCategoryGroups(list, EXPENSE, hiddenTravel.id)))
    }

    @Test fun a_name_both_kinds_share_says_which_kind_it_is() {
        fun label(category: BillCategory) = categoryFilterLabel(category, stored, { it.customName!! },
            { if (it == EXPENSE) "Expense" else "Income" })
        assertEquals("Food", label(food))
        assertEquals("Food › Lunch", label(lunch))
        assertEquals("Pay", label(pay))
        assertEquals("Expense · Other", label(otherOut))
        assertEquals("Income · Other", label(otherIn))
        assertEquals("Expense · Other › Unsorted", label(unsorted))
        assertEquals("Income · Other › Tax refund", label(refund))
    }
}
