package com.bks.viewmodel.billsync

import androidx.lifecycle.ViewModel
import com.bks.model.domain.ledger.Category
import com.bks.model.domain.ledger.LedgerRepository
import com.bks.model.domain.ledger.PendingEntry
import com.bks.model.domain.ledger.FlowDirection
import com.bks.model.domain.ledger.TransactionKind
import com.bks.model.domain.ledger.defaultFlowDirection
import com.bks.model.domain.review.ReviewEntryEdit
import com.bks.model.domain.review.ReviewPersistenceCommand
import com.bks.model.domain.review.ReviewPersistenceResult
import com.bks.model.domain.review.ReviewQueueRepository
import com.bks.viewmodel.ledger.amountMinorToText
import com.bks.viewmodel.ledger.parseAmountMinor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class BillReviewDraft(
    val entry: PendingEntry,
    val ledgerBookId: String,
    val ledgerBookName: String,
    val categories: List<Category>,
    val defaultFundingAccountId: Long?,
    val defaultFundingAccountLabel: String,
    val amountText: String,
    val title: String,
    val categoryId: String?,
    val note: String
)

internal sealed interface BillReviewSubmitResult {
    data object Confirmed : BillReviewSubmitResult
    data object Stale : BillReviewSubmitResult
    data class Invalid(val message: String) : BillReviewSubmitResult
    data object Failed : BillReviewSubmitResult
}

/** Holds no second copy of persisted review state; every submission uses the stable pending ID. */
internal class BillReviewOverlayViewModel(
    private val reviewQueue: ReviewQueueRepository,
    private val ledger: LedgerRepository
) : ViewModel() {
    private val submitMutex = Mutex()

    suspend fun isPending(stableId: String): Boolean =
        reviewQueue.loadSnapshot().pendingEntries.any { it.id == stableId }

    suspend fun load(entry: PendingEntry): BillReviewDraft? {
        if (reviewQueue.loadSnapshot().pendingEntries.none { it.id == entry.id }) return null
        val ledgerState = ledger.snapshot.first()
        val book = ledgerState.activeLedgerBook ?: return null
        val defaultAccount = ledgerState.fundingAccounts.firstOrNull {
            it.syncId != null && it.syncId == ledgerState.defaultFundingAccountSyncId
        }
        return BillReviewDraft(
            entry = entry,
            ledgerBookId = book.id,
            ledgerBookName = book.name,
            categories = reviewQueue.loadCategories().filter { category ->
                val direction = entry.transactionKind.defaultFlowDirection()
                when {
                    category.kind == null -> true
                    entry.transactionKind == TransactionKind.REFUND -> category.kind == TransactionKind.REFUND
                    direction == FlowDirection.INFLOW -> category.kind == TransactionKind.INCOME
                    direction == FlowDirection.OUTFLOW -> category.kind == TransactionKind.EXPENSE
                    else -> true
                }
            },
            defaultFundingAccountId = defaultAccount?.id ?: entry.fundingAccountId,
            defaultFundingAccountLabel = defaultAccount?.label ?: entry.fundingAccountLabel.orEmpty(),
            amountText = amountMinorToText(entry.amountMinor),
            title = entry.merchantTitle,
            categoryId = entry.suggestedCategoryId,
            note = entry.note.orEmpty()
        )
    }

    suspend fun confirm(
        draft: BillReviewDraft,
        amountText: String,
        title: String,
        categoryId: String?,
        note: String
    ): BillReviewSubmitResult = submitMutex.withLock {
        val amount = parseAmountMinor(amountText)
            ?.takeIf { it > 0L } ?: return@withLock BillReviewSubmitResult.Invalid("请输入有效金额")
        val merchant = title.trim()
        if (merchant.isBlank()) return@withLock BillReviewSubmitResult.Invalid("请输入商户名称")
        val category = draft.categories.firstOrNull { it.id == categoryId }
        val edit = ReviewEntryEdit(
            title = merchant,
            amountMinor = amount,
            transactionTimeEpochMillis = draft.entry.transactionTimeEpochMillis,
            transactionKind = draft.entry.transactionKind,
            categoryId = category?.id,
            category = category?.name.orEmpty(),
            fundingAccountId = draft.defaultFundingAccountId,
            fundingAccountLabel = draft.defaultFundingAccountLabel,
            note = note.trim().ifBlank { null }
        )
        try {
            when (reviewQueue.execute(
                ReviewPersistenceCommand.Confirm(draft.entry.id, draft.ledgerBookId, edit)
            )) {
                is ReviewPersistenceResult.Applied -> BillReviewSubmitResult.Confirmed
                ReviewPersistenceResult.NotFound,
                ReviewPersistenceResult.AlreadyApplied,
                ReviewPersistenceResult.Conflict -> BillReviewSubmitResult.Stale
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            BillReviewSubmitResult.Failed
        }
    }
}
