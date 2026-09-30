package com.bks.view.billsync

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bks.model.data.local.database.BksDatabase
import com.bks.model.data.local.ledger.TestLedgerRepository
import com.bks.model.domain.categorization.CategorizationRule
import com.bks.model.domain.diagnostics.DiagnosticRecorder
import com.bks.model.domain.diagnostics.DiagnosticEvent
import com.bks.model.domain.diagnostics.InMemoryDiagnosticRecorder
import com.bks.model.domain.ledger.CaptureReason
import com.bks.model.domain.ledger.Category
import com.bks.model.domain.ledger.ConfidenceState
import com.bks.model.domain.ledger.LedgerBook
import com.bks.model.domain.ledger.LedgerRepository
import com.bks.model.domain.ledger.LedgerSnapshot
import com.bks.model.domain.ledger.PaymentSource
import com.bks.model.domain.ledger.PendingEntry
import com.bks.model.domain.ledger.TransactionKind
import com.bks.model.domain.review.ReviewPersistenceCommand
import com.bks.model.domain.review.ReviewPersistenceResult
import com.bks.model.domain.review.ReviewQueueRepository
import com.bks.model.domain.review.ReviewQueueSnapshot
import com.bks.model.domain.settings.UserPreferences
import com.bks.model.platform.billsync.BillSyncAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Suppress("TooManyFunctions")
class AndroidBillReviewOverlayHostTest {
    private lateinit var database: BksDatabase
    private lateinit var ledger: LedgerRepository
    private val review = TestReviewQueue()
    private val automatic = MutableStateFlow(UserPreferences(automaticBookkeepingEnabled = true))
    private val prompt = MutableStateFlow(true)
    private val diagnostics = InMemoryDiagnosticRecorder()
    private val hosts = mutableListOf<AndroidBillReviewOverlayHost>()
    private val attached = mutableListOf<View>()
    private val removed = mutableListOf<View>()
    private var foreground: BillReviewForeground = BillReviewForeground.Application(ALIPAY)
    private var locked = false
    private var queries = 0
    private var attachFailure = false
    private var foregroundQuery: () -> BillReviewForeground = { foreground }

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), BksDatabase::class.java
        ).allowMainThreadQueries().build()
        ledger = object : LedgerRepository by TestLedgerRepository(database).domainRepository {
            override val snapshot = flowOf(LedgerSnapshot(activeLedgerBook = LedgerBook("book", "账本", 1)))
        }
    }

    @After
    fun tearDown() {
        hosts.forEach { it.close() }
        database.close()
    }

    @Test
    fun newCandidateShowsWithoutAnyPrecedingWindowEventForBothSources() = runTest {
        val host = host()
        offer(host, entry())
        assertEquals(1, attached.size)
        button("稍后").performClick()
        foreground = BillReviewForeground.Application(WECHAT)
        offer(host, entry("wechat", PaymentSource.WECHAT))
        assertEquals(2, attached.size)
        assertEquals(listOf("shown", "shown"), diagnostics.events.filter { it.metadata.outcome == "shown" }
            .map { it.metadata.outcome })
    }

    @Test
    fun eventPackagesOnlyWakeRecheckAndRepeatedEventsDoNotReplaceEdits() = runTest {
        val host = host()
        offer(host, entry())
        val view = attached.single()
        val title = editors().first { it.text.toString() == "原始商户" }
        title.setText("编辑中的商户")
        listOf("com.android.systemui", "com.example.keyboard", "com.bks.debug", null).forEach {
            host.onWindowChanged(it, ownActivity = it == "com.bks.debug")
        }
        runCurrent()
        assertSame(view, attached.single())
        assertEquals("编辑中的商户", title.text.toString())
        assertTrue(removed.isEmpty())
    }

    @Test
    fun unknownRecoversWithinBoundedWaitWithoutAnotherWindowEvent() = runTest {
        foreground = BillReviewForeground.Unknown("application_root_unavailable")
        val host = host()
        offer(host, entry())
        advanceTimeBy(300)
        runCurrent()
        assertTrue(attached.isEmpty())
        foreground = BillReviewForeground.Application(ALIPAY)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, attached.size)
        assertEquals(1, diagnostics.events.count { it.metadata.outcome == "waiting" })
    }

    @Test
    fun unknownTimeoutIsTerminalAndDoesNotFloodDiagnostics() = runTest {
        foreground = BillReviewForeground.Unknown("application_root_unavailable")
        val host = host()
        val entry = entry()
        offer(host, entry)
        repeat(10) { host.onWindowChanged("com.android.systemui") }
        runCurrent()
        advanceTimeBy(2_100)
        runCurrent()
        foreground = BillReviewForeground.Application(ALIPAY)
        host.onWindowChanged(ALIPAY)
        host.offer(listOf(entry))
        runCurrent()
        assertTrue(attached.isEmpty())
        assertEquals(listOf("requested", "waiting", "skipped"), diagnostics.events.map { it.metadata.outcome })
        assertEquals("foreground_timeout", diagnostics.events.last().metadata.reason)
    }

    @Test
    fun initialPreferencesStillLoadingWaitInsteadOfDiscardingCandidate() = runTest {
        val preferences = MutableSharedFlow<UserPreferences>()
        val host = host(preferences)
        offer(host, entry())
        assertTrue(attached.isEmpty())
        preferences.emit(UserPreferences(automaticBookkeepingEnabled = true))
        runCurrent()
        assertEquals(1, attached.size)
        assertEquals("settings_unavailable", diagnostics.events.first { it.metadata.outcome == "waiting" }.metadata.reason)
    }

    @Test
    fun displayedUnknownPreservesEditsAndRecoversWithoutRebuildingWindow() = runTest {
        val host = host()
        offer(host, entry())
        val view = attached.single()
        val title = editors().first { it.text.toString() == "原始商户" }.apply { setText("暂存编辑") }
        foreground = BillReviewForeground.Unknown("system_window")
        host.onWindowChanged("com.android.systemui")
        runCurrent()
        advanceTimeBy(300)
        foreground = BillReviewForeground.Application(ALIPAY)
        advanceTimeBy(100)
        runCurrent()
        assertSame(view, attached.single())
        assertEquals("暂存编辑", title.text.toString())
        assertTrue(removed.isEmpty())
    }

    @Test
    fun displayedUnknownEventuallyClosesAndKeepsPendingEntry() = runTest {
        val host = host()
        offer(host, entry())
        foreground = BillReviewForeground.Unknown("system_window")
        host.onWindowChanged("com.android.systemui")
        runCurrent()
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(1, removed.size)
        assertEquals(1, review.entries.size)
    }

    @Test
    fun appSwitchDuringLoadInvalidatesResultEvenAfterReturningToPayment() = runTest {
        terminateDuringLoad { host ->
            foreground = BillReviewForeground.Application("com.bks.debug")
            host.onWindowChanged("com.bks.debug", ownActivity = true)
            runCurrent()
            foreground = BillReviewForeground.Application(ALIPAY)
            host.onWindowChanged(ALIPAY)
        }
    }

    @Test
    fun lockDuringLoadInvalidatesLateResult() = runTest {
        terminateDuringLoad { host ->
            locked = true
            host.onWindowChanged("com.android.systemui")
        }
    }

    @Test
    fun disablingPromptDuringLoadInvalidatesLateResult() = runTest {
        terminateDuringLoad { prompt.value = false }
    }

    @Test
    fun disablingAutomaticCaptureDuringLoadInvalidatesLateResult() = runTest {
        terminateDuringLoad { automatic.value = UserPreferences(automaticBookkeepingEnabled = false) }
    }

    @Test
    fun serviceCloseDuringLoadInvalidatesLateResult() = runTest {
        terminateDuringLoad { it.close() }
    }

    @Test
    fun unknownAfterLoadReusesDraftThenRechecksBeforeAttach() = runTest {
        val gate = CompletableDeferred<Unit>()
        review.beforeCategories = { gate.await() }
        val host = host()
        offer(host, entry())
        foreground = BillReviewForeground.Unknown("application_root_unavailable")
        gate.complete(Unit)
        runCurrent()
        assertTrue(attached.isEmpty())
        foreground = BillReviewForeground.Application(ALIPAY)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, attached.size)
        assertEquals(1, review.categoryLoads)
    }

    @Test
    fun finalWindowRecheckPreventsAttachWhenForegroundChangesWhileBuildingPanel() = runTest {
        foregroundQuery = {
            if (queries < 3) BillReviewForeground.Application(ALIPAY)
            else BillReviewForeground.Application("com.example.other")
        }
        val host = host()
        offer(host, entry())
        assertTrue(attached.isEmpty())
        assertEquals("payment_app_left", diagnostics.events.last().metadata.reason)
    }

    @Test
    fun multipleNewEntriesShowOneByOneAndQueueDoesNotExpireWhileEditing() = runTest {
        val host = host()
        val first = entry("first")
        val second = entry("second")
        review.entries += listOf(first, second)
        host.offer(listOf(first, second, first))
        runCurrent()
        assertEquals(1, attached.size)
        advanceTimeBy(10_000)
        button("稍后").performClick()
        runCurrent()
        assertEquals(2, attached.size)
        host.offer(listOf(first, second))
        repeat(3) { host.onWindowChanged(ALIPAY) }
        runCurrent()
        assertEquals(2, attached.size)
        assertEquals(2, diagnostics.events.count { it.metadata.outcome == "shown" })
        assertEquals(2, review.entries.size)
    }

    @Test
    fun candidateRemovedWhileLoadingIsNotShownAndFollowingCandidateStillShows() = runTest {
        val host = host()
        val first = entry("first")
        val second = entry("second")
        review.entries += listOf(first, second)
        review.beforeCategories = { review.entries.remove(first) }
        host.offer(listOf(first, second))
        runCurrent()
        assertEquals(1, attached.size)
        assertEquals(overlayCorrelationId(second.id), diagnostics.events.single { it.metadata.outcome == "shown" }.metadata.traceId)
        assertTrue(diagnostics.events.any { it.metadata.reason == "candidate_stale" })
    }

    @Test
    fun loadFailureAndWindowFailureAreDiagnosedWithoutLosingPendingEntries() = runTest {
        val host = host()
        review.beforeCategories = { throw IllegalStateException("金额商户备注绝不能进入日志") }
        offer(host, entry("load-failed"))
        review.beforeCategories = {}
        attachFailure = true
        offer(host, entry("attach-failed"))
        attachFailure = false
        offer(host, entry("after-failures"))
        assertEquals(1, attached.size)
        assertEquals(3, review.entries.size)
        val failures = diagnostics.events.filter { it.metadata.outcome == "failed" }
        assertEquals(listOf("load_failed", "add_view_failed"), failures.map { it.metadata.reason })
        assertEquals(listOf("IllegalStateException", "SecurityException"), failures.map { it.metadata.attributes["errorClass"] })
        assertTrue(diagnostics.events.all { it.sensitivePayload.fields.isEmpty() })
        assertFalse(diagnostics.events.toString().contains("绝不能进入日志"))
        assertFalse(diagnostics.events.toString().contains("原始商户"))
    }

    @Test
    fun failedConfirmationKeepsEditedFieldsAndAllowsRetry() = runTest {
        val host = host()
        offer(host, entry())
        val title = editors().first { it.text.toString() == "原始商户" }.apply { setText("保留商户") }
        val amount = editors().first { it.text.toString() == "12.00" }.apply { setText("18.60") }
        val confirm = button("确认入账")
        review.executeFailure = true
        confirm.performClick()
        runCurrent()
        assertEquals("保留商户", title.text.toString())
        assertEquals("18.60", amount.text.toString())
        assertTrue(confirm.isEnabled)
        assertTrue(descendants(attached.last()).filterIsInstance<TextView>().any { it.text.toString() == "录入失败，请重试" })
        assertTrue(removed.isEmpty())
        review.executeFailure = false
        confirm.performClick()
        runCurrent()
        assertEquals("保留商户", (review.lastCommand as ReviewPersistenceCommand.Confirm).edit?.title)
        assertEquals(1860L, (review.lastCommand as ReviewPersistenceCommand.Confirm).edit?.amountMinor)
        assertEquals(1, removed.size)
    }

    @Test
    fun recreatedHostDoesNotReplayHistoryAndManualCandidatesDoNotPrompt() = runTest {
        val first = host()
        offer(first, entry())
        first.close()
        val recreated = host()
        recreated.onWindowChanged(ALIPAY)
        runCurrent()
        assertEquals(1, attached.size)
        offer(recreated, entry("manual").copy(captureReason = CaptureReason.BILL_SYNC))
        assertEquals(1, attached.size)
        assertEquals("not_automatic_capture", diagnostics.events.last().metadata.reason)
    }

    @Test
    fun throwingDiagnosticsNeverBlockDisplayAndIdleEventsDoNotQueryWindows() = runTest {
        val recorder = object : DiagnosticRecorder {
            override fun record(event: DiagnosticEvent) = throw IllegalStateException("log unavailable")
        }
        val host = host(recorder = recorder)
        host.onWindowChanged(ALIPAY)
        runCurrent()
        assertEquals(0, queries)
        offer(host, entry())
        assertEquals(1, attached.size)
    }

    private fun TestScope.host(
        preferences: Flow<UserPreferences> = automatic,
        recorder: DiagnosticRecorder = diagnostics
    ): AndroidBillReviewOverlayHost {
        val service = Robolectric.buildService(BillSyncAccessibilityService::class.java).get()
        return AndroidBillReviewOverlayHost(
            service, review, ledger, preferences, prompt, recorder,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            readForeground = { queries += 1; foregroundQuery() },
            uptimeMillis = { testScheduler.currentTime },
            isLocked = { locked },
            addWindow = { view, _ ->
                if (attachFailure) throw SecurityException("private window payload")
                attached += view
            },
            removeWindow = { removed += it }
        ).also { hosts += it }
    }

    private fun TestScope.offer(host: AndroidBillReviewOverlayHost, entry: PendingEntry) {
        review.entries += entry
        host.offer(listOf(entry))
        runCurrent()
    }

    private suspend fun TestScope.terminateDuringLoad(terminate: suspend TestScope.(AndroidBillReviewOverlayHost) -> Unit) {
        val gate = CompletableDeferred<Unit>()
        review.beforeCategories = { withContext(NonCancellable) { gate.await() } }
        val host = host()
        offer(host, entry())
        assertTrue(attached.isEmpty())
        terminate(host)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertTrue(attached.isEmpty())
        assertEquals(1, review.entries.size)
    }

    private fun editors() = descendants(attached.last()).filterIsInstance<EditText>()
    private fun button(text: String) = descendants(attached.last()).filterIsInstance<Button>().first { it.text.toString() == text }
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private class TestReviewQueue : ReviewQueueRepository {
        val entries = mutableListOf<PendingEntry>()
        var beforeCategories: suspend () -> Unit = {}
        var categoryLoads = 0
        var executeFailure = false
        var lastCommand: ReviewPersistenceCommand? = null
        override fun observeSnapshot() = flowOf(snapshot())
        override suspend fun loadSnapshot() = snapshot()
        private fun snapshot() = ReviewQueueSnapshot(entries.toList(), nowEpochMillis = 1, todayStartEpochMillis = 0)
        override suspend fun ensureSystemCategories() = Unit
        override suspend fun loadCategories(): List<Category> {
            categoryLoads += 1
            beforeCategories()
            return emptyList()
        }
        override suspend fun insertCapturedEntries(entries: List<PendingEntry>): List<PendingEntry> = entries
        override suspend fun applyCategorizationRulesToUnclassified(rules: List<CategorizationRule>) = 0
        override suspend fun execute(command: ReviewPersistenceCommand): ReviewPersistenceResult {
            if (executeFailure) throw IllegalStateException("save failed")
            lastCommand = command
            entries.removeAll { it.id == command.stableId }
            return ReviewPersistenceResult.Applied()
        }
    }

    private fun entry(id: String = "test-entry", source: PaymentSource = PaymentSource.ALIPAY) = PendingEntry(
        id = id, source = source, captureReason = CaptureReason.ACCESSIBILITY_AUTO,
        confidence = ConfidenceState.NEEDS_REVIEW, transactionKind = TransactionKind.EXPENSE,
        amountMinor = 1200, currency = "CNY", merchantTitle = "原始商户",
        transactionTimeEpochMillis = 1, capturedAtEpochMillis = 1,
        suggestedCategoryId = null, fundingAccountId = null, fundingAccountLabel = null,
        note = null, evidenceSummary = null, parsedFieldsText = null, suggestedCategoryLabel = null
    )

    private companion object {
        const val ALIPAY = "com.eg.android.AlipayGphone"
        const val WECHAT = "com.tencent.mm"
    }
}
