package dev.valnook.feature.bills

import dev.valnook.domain.model.BillCategory
import dev.valnook.domain.model.BillCategoryKind
import dev.valnook.domain.model.BillType

/** A top-level category and the sub-categories listed under it, both in their own order. */
data class FilterCategoryGroup(val parent: BillCategory, val children: List<BillCategory>)

/**
 * The categories of [kind] as the category filter lists them: each top-level category by its order, followed by its
 * own sub-categories by theirs. The database lists every parent before any child, so this regroups them; other
 * screens rely on that order, which stays as it is.
 *
 * Hidden categories are left out, except the one [selectedId] names, so the current choice can still be seen and
 * changed. A selected hidden sub-category keeps its parent listed, hidden or not.
 */
fun filterCategoryGroups(categories: List<BillCategory>, kind: BillCategoryKind, selectedId: Long?): List<FilterCategoryGroup> {
    val order = compareBy<BillCategory>({ it.sortOrder }, { it.id })
    val ofKind = categories.filter { it.kind == kind }
    val selectedParent = ofKind.firstOrNull { it.id == selectedId }?.parentId
    fun shown(category: BillCategory) = !category.hidden || category.id == selectedId
    val children = ofKind.filter { it.parentId != null && shown(it) }.groupBy { it.parentId }
    return ofKind.filter { it.parentId == null && (shown(it) || it.id == selectedParent) }.sortedWith(order)
        .map { parent -> FilterCategoryGroup(parent, children[parent.id].orEmpty().sortedWith(order)) }
}

/**
 * How the category filter names [category]: its name, or for a sub-category its parent's and its own joined by an
 * angle quote ("Food > Dinner"). When a top-level category of the other kind has the same name ("Other" is both an
 * expense and an income category), the kind leads, joined by a middle dot ("Income . Other"). [name] gives a
 * category's name as shown, [kindName] the kind's.
 */
fun categoryFilterLabel(category: BillCategory, categories: List<BillCategory>, name: (BillCategory) -> String,
    kindName: (BillCategoryKind) -> String): String {
    val parent = category.parentId?.let { id -> categories.firstOrNull { it.id == id } }
    val top = parent ?: category
    val topName = name(top)
    val shared = categories.any { it.parentId == null && it.kind != top.kind && name(it) == topName }
    val path = if (parent == null) topName else "$topName › ${name(category)}"
    return if (shared) "${kindName(top.kind)} · $path" else path
}

/**
 * The bill type a category is chosen for: expense categories on expenses, income ones on income. (Refunds and
 * reimbursements carry their expense's category and are listed under expense with it; see [listedType].)
 */
val BillCategoryKind.billType: BillType get() = when (this) {
    BillCategoryKind.EXPENSE -> BillType.EXPENSE
    BillCategoryKind.INCOME -> BillType.INCOME
}
