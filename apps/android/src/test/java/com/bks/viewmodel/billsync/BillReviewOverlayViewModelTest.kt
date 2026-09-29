package com.bks.viewmodel.billsync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bks.model.data.local.database.BksDatabase
import com.bks.model.data.local.ledger.TestLedgerRepository
import com.bks.model.data.local.review.RoomReviewQueueRepository
import com.bks.model.domain.ledger.CaptureReason
import com.bks.model.domain.ledger.ConfidenceState
import com.bks.model.domain.ledger.PaymentSource
import com.bks.model.domain.ledger.PendingEntry
import com.bks.model.domain.ledger.TransactionKind
import java.time.ZoneId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BillReviewOverlayViewModelTest {
    private lateinit var database: BksDatabase
    private lateinit var ledger: TestLedgerRepository
    private lateinit var review: RoomReviewQueueRepository
    private lateinit var viewModel: BillReviewOverlayViewModel

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), BksDatabase::class.java
        ).allowMainThreadQueries().build()
        ledger = TestLedgerRepository(database)
        review = RoomReviewQueueRepository(database, zoneId = ZoneId.of("UTC"))
        viewModel = BillReviewOverlayViewModel(review, ledger.domainRepository)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun editedCandidateConfirmsOnceAndConcurrentRetryIsStale() = runBlocking {
        ledger.ensureDefaultLedgerBook()
        review.ensureSystemCategories()
        val entry = sampleEntry()
        assertEquals(listOf(entry), review.insertCapturedEntries(listOf(entry)))
        val draft = requireNotNull(viewModel.load(entry))
        val chosenCategory = draft.categories.first()
        val results = listOf(
            async { viewModel.confirm(draft, "18.60", "修改商户", chosenCategory.id, "新备注") },
            async { viewModel.confirm(draft, "18.60", "修改商户", chosenCategory.id, "新备注") }
        ).awaitAll()
        assertTrue(results.contains(BillReviewSubmitResult.Confirmed))
        assertTrue(results.contains(BillReviewSubmitResult.Stale))
        assertTrue(review.loadSnapshot().pendingEntries.isEmpty())
        val saved = ledger.domainRepository.snapshot.first().ledgerEntries.single()
        assertEquals(1860L, saved.amountMinor)
        assertEquals("修改商户", saved.merchantTitle)
        assertEquals(chosenCategory.id, saved.categoryId)
        assertEquals("新备注", saved.note)
    }

    @Test
    fun invalidAmountKeepsOriginalCandidate() = runBlocking {
        ledger.ensureDefaultLedgerBook()
        val entry = sampleEntry()
        review.insertCapturedEntries(listOf(entry))
        val draft = requireNotNull(viewModel.load(entry))
        assertTrue(viewModel.confirm(draft, "0", "商户", null, "") is BillReviewSubmitResult.Invalid)
        assertEquals(entry.id, review.loadSnapshot().pendingEntries.single().id)
    }

    private fun sampleEntry() = PendingEntry(
        id = "overlay-test-1",
        source = PaymentSource.WECHAT,
        captureReason = CaptureReason.ACCESSIBILITY_AUTO,
        confidence = ConfidenceState.NEEDS_REVIEW,
        transactionKind = TransactionKind.EXPENSE,
        amountMinor = 1200L,
        currency = "CNY",
        merchantTitle = "原始商户",
        transactionTimeEpochMillis = 1_780_000_000_000L,
        capturedAtEpochMillis = 1_780_000_000_000L,
        suggestedCategoryId = null,
        fundingAccountId = null,
        fundingAccountLabel = null,
        note = null,
        evidenceSummary = null,
        parsedFieldsText = null,
        suggestedCategoryLabel = null
    )
}
