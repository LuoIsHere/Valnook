package dev.valnook.data.transaction

import dev.valnook.data.database.BillEntryEntity
import dev.valnook.data.database.BillTagEntity
import dev.valnook.data.database.BillTagLinkEntity
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules as R
import dev.valnook.domain.repository.*

/**
 * Bill tags and which bill has which. Runs only inside RoomFinancialCommands' transaction, called by
 * [BillCommandHandler].
 *
 * Tags change no amount, balance or statistic baseline, and a bill keeps its revision when only its tags change
 * through a tag command (deleting or merging a tag), so a bill open in the editor can still be saved.
 */
internal class BillTagCommandHandler(db: ValnookDatabase) {
    private val dao = db.bills()
    private val recurringDao = db.recurring()

    suspend fun execute(command: BillTagCommand, now: Long): OperationResult = when (command) {
        is SaveBillTag -> save(command, now)
        is SetBillTagHidden -> setHidden(command, now)
        is ReorderBillTags -> reorder(command, now)
        is DeleteBillTag -> delete(command)
        is MergeBillTag -> merge(command)
    }

    /**
     * Gives [bill] the tags [wanted]. Hidden tags may stay on a bill; a tag that no longer exists is NOT_FOUND.
     * Refunds and reimbursements read their bill's tags and take none of their own.
     */
    suspend fun write(bill: BillEntryEntity, wanted: List<Long>) {
        if (wanted.size > BillTagRules.MAX_PER_BILL || wanted.toSet().size != wanted.size ||
            (wanted.isNotEmpty() && bill.type !in TAGGABLE)) throw DomainException(ErrorCode.FORMAT)
        val existing = dao.tagIdsOf(bill.id)
        if (existing.toSet() == wanted.toSet()) return
        if (wanted.any { dao.tag(it) == null }) throw DomainException(ErrorCode.NOT_FOUND)
        dao.deleteTagLinks(bill.id)
        if (wanted.isNotEmpty()) dao.insertTagLinks(wanted.map { BillTagLinkEntity(bill.id, it) })
    }

    /** A deleted bill has no tags; its rows stay, but nothing counts or lists it under a tag any more. */
    suspend fun drop(billId: Long) {
        dao.deleteTagLinks(billId)
    }

    private suspend fun save(command: SaveBillTag, now: Long): OperationResult {
        val name = BillTagRules.name(command.name)
        if (command.colorKey !in BillColors.keys) throw DomainException(ErrorCode.FORMAT)
        val key = labelKey(name)
        val same = dao.tagNamed(key)
        val tagId = command.tagId
        if (tagId == null) {
            if (command.expectedRevision != null) throw DomainException(ErrorCode.FORMAT)
            if (same != null) throw DomainException(ErrorCode.TAG_DUPLICATE)
            if (dao.tagCount() >= BillTagRules.MAX_TAGS) throw DomainException(ErrorCode.TAG_LIMIT)
            val id = dao.insertTag(BillTagEntity(name = name, normalized_name = key, color_key = command.colorKey,
                sort_order = dao.nextTagOrder(), hidden = false, revision = 1, created_at_ms = now, updated_at_ms = now))
            return OperationResult(KIND, id)
        }
        val old = current(tagId, command.expectedRevision ?: throw DomainException(ErrorCode.FORMAT))
        if (same != null && same.id != old.id) throw DomainException(ErrorCode.TAG_DUPLICATE)
        if (dao.updateTag(old.copy(name = name, normalized_name = key, color_key = command.colorKey,
                revision = R.add(old.revision, 1), updated_at_ms = now)) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult(KIND, old.id)
    }

    private suspend fun setHidden(command: SetBillTagHidden, now: Long): OperationResult {
        val old = current(command.tagId, command.expectedRevision)
        if (dao.updateTag(old.copy(hidden = command.hidden, revision = R.add(old.revision, 1), updated_at_ms = now)) != 1)
            throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult(KIND, old.id)
    }

    private suspend fun reorder(command: ReorderBillTags, now: Long): OperationResult {
        val tags = dao.tags()
        if (command.orderedIds.size != tags.size || command.orderedIds.toSet() != tags.map { it.id }.toSet())
            throw DomainException(ErrorCode.STALE_RECORD)
        command.orderedIds.forEachIndexed { index, id ->
            if (tags.single { it.id == id }.sort_order != index.toLong()) dao.setTagOrder(id, index.toLong(), now)
        }
        return OperationResult(KIND, command.orderedIds.firstOrNull() ?: 0)
    }

    private suspend fun delete(command: DeleteBillTag): OperationResult {
        val old = current(command.tagId, command.expectedRevision)
        dao.deleteLinksOfTag(old.id)
        recurringDao.deleteLinksOfTag(old.id)
        if (dao.deleteTag(old.id) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult(KIND, old.id)
    }

    /** A bill that had both tags is left with [MergeBillTag.intoTagId] once; none gains more tags than it had. */
    private suspend fun merge(command: MergeBillTag): OperationResult {
        val old = current(command.tagId, command.expectedRevision)
        if (command.intoTagId == old.id) throw DomainException(ErrorCode.FORMAT)
        val into = dao.tag(command.intoTagId) ?: throw DomainException(ErrorCode.NOT_FOUND)
        dao.copyTagLinks(old.id, into.id)
        dao.deleteLinksOfTag(old.id)
        // Removing old right after inserting into keeps every recurring bill within MAX_PER_BILL.
        recurringDao.copyTagLinks(old.id, into.id)
        recurringDao.deleteLinksOfTag(old.id)
        if (dao.deleteTag(old.id) != 1) throw DomainException(ErrorCode.STALE_RECORD)
        return OperationResult(KIND, old.id)
    }

    private suspend fun current(id: Long, expectedRevision: Long): BillTagEntity =
        dao.tag(id)?.takeIf { it.revision == expectedRevision } ?: throw DomainException(ErrorCode.STALE_RECORD)

    companion object {
        const val KIND = "BILL_TAG"
        private val TAGGABLE = setOf(BillType.EXPENSE.name, BillType.INCOME.name, BillType.TRANSFER.name)
    }
}
