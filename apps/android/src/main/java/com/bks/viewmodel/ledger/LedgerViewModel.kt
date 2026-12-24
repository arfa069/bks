package com.bks.viewmodel.ledger

import com.bks.viewmodel.ledger.LedgerBookUiModel
import com.bks.viewmodel.ledger.toLedgerEntryCommand
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bks.model.domain.ledger.DEFAULT_LEDGER_NAME
import com.bks.model.domain.ledger.FundingAccountRemovalResult
import com.bks.model.domain.ledger.LedgerBookRemovalResult
import com.bks.model.domain.ledger.LedgerRepository
import com.bks.model.domain.ledger.LedgerSnapshot
import com.bks.model.domain.ledger.PaymentSource
import com.bks.model.application.account.AccountCloudSettingsCoordinator
import com.bks.model.application.account.AccountCloudSettingsOperationResult
import com.bks.viewmodel.ledger.LedgerEntryFormSubmission
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import java.time.ZoneId
import kotlinx.coroutines.launch

@Suppress("TooManyFunctions")
internal class LedgerViewModel(
    private val repository: LedgerRepository,
    private val cloudSettingsCoordinator: AccountCloudSettingsCoordinator
) : ViewModel() {
    private val repositoryState = repository.snapshot.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = LedgerSnapshot()
    )
    private val mutableLocalDataReplacementInFlight = MutableStateFlow(false)
    val localDataReplacementInFlight = mutableLocalDataReplacementInFlight.asStateFlow()
    val uiState: StateFlow<LedgerUiState> = combine(
        repositoryState,
        localDataReplacementInFlight
    ) { state, replacementInFlight ->
        state.takeUnless { replacementInFlight }
    }
        .runningFold(LedgerProjection()) { previous, snapshot ->
            if (snapshot == null) {
                LedgerProjection(ui = LedgerUiState(localDataReplacementInFlight = true))
            } else {
                val zone = ZoneId.systemDefault()
                LedgerProjection(snapshot, zone, snapshot.toUiState(zone, previous))
            }
        }
        .map { it.ui }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = LedgerUiState()
        )

    init {
        viewModelScope.launch {
            repository.ensureDefaultLedgerBook()
            repository.seedSystemCategories()
            repository.purgeExpiredDeletedLedgerEntries()
        }
    }

    suspend fun createManualEntry(submission: LedgerEntryFormSubmission) {
        checkLocalDataAvailable()
        val activeLedgerBookId = uiState.value.activeLedgerBookId
            ?: error("当前账本尚未加载")
        repository.createManualEntry(activeLedgerBookId, submission.toLedgerEntryCommand())
    }

    suspend fun updateEntry(id: String, submission: LedgerEntryFormSubmission) {
        checkLocalDataAvailable()
        repository.updateLedgerEntry(id, submission.toLedgerEntryCommand())
    }

    suspend fun deleteEntry(id: String) {
        checkLocalDataAvailable()
        repository.moveLedgerEntryToDeleted(id)
    }

    suspend fun restoreEntry(id: String) {
        checkLocalDataAvailable()
        repository.restoreDeletedLedgerEntry(id)
    }

    suspend fun permanentlyDeleteEntry(id: String) {
        checkLocalDataAvailable()
        repository.permanentlyDeleteLedgerEntry(id)
    }

    suspend fun purgeExpiredEntries() {
        checkLocalDataAvailable()
        repository.purgeExpiredDeletedLedgerEntries()
    }

    suspend fun createLedger(name: String) {
        checkLocalDataAvailable()
        repository.createLedgerBook(name)
    }

    suspend fun selectLedger(id: String) {
        checkLocalDataAvailable()
        repository.selectLedgerBook(id)
    }

    suspend fun deleteLedger(id: String): LedgerBookDeleteResult {
        checkLocalDataAvailable()
        return when (val result = repository.deleteLedgerBook(id)) {
            LedgerBookRemovalResult.Deleted -> LedgerBookDeleteResult.Deleted
            LedgerBookRemovalResult.LastLedgerBook -> LedgerBookDeleteResult.LastLedger
            is LedgerBookRemovalResult.NotEmpty -> LedgerBookDeleteResult.NotEmpty(
                activeEntryCount = result.activeEntryCount,
                deletedEntryCount = result.deletedEntryCount
            )
            LedgerBookRemovalResult.NotFound -> error("账本不存在")
        }
    }

    suspend fun createFundingAccount(label: String, paymentSource: PaymentSource?) {
        checkLocalDataAvailable()
        repository.createFundingAccount(label, paymentSource)
    }

    suspend fun updateFundingAccount(
        id: Long,
        label: String,
        paymentSource: PaymentSource?
    ) {
        checkLocalDataAvailable()
        repository.updateFundingAccount(id, label, paymentSource)
    }

    suspend fun setDefaultFundingAccount(id: Long?): String? {
        checkLocalDataAvailable()
        return when (cloudSettingsCoordinator.setDefaultFundingAccount(id)) {
            is AccountCloudSettingsOperationResult.CloudFailure ->
                "默认账户已保存到本机，云端同步失败"
            AccountCloudSettingsOperationResult.CloudWritesBlocked,
            AccountCloudSettingsOperationResult.InFlight,
            AccountCloudSettingsOperationResult.Stale,
            AccountCloudSettingsOperationResult.Success -> null
        }
    }

    suspend fun deleteFundingAccount(id: Long): FundingAccountDeleteResult {
        checkLocalDataAvailable()
        return when (val result = repository.deleteFundingAccount(id)) {
            FundingAccountRemovalResult.Deleted -> FundingAccountDeleteResult.Deleted
            is FundingAccountRemovalResult.Referenced -> FundingAccountDeleteResult.Referenced(
                activeLedgerEntryCount = result.activeLedgerEntryCount,
                deletedLedgerEntryCount = result.deletedLedgerEntryCount,
                pendingEntryCount = result.pendingEntryCount,
                ignoredEntryCount = result.ignoredEntryCount
            )
            FundingAccountRemovalResult.NotFound -> error("资金账户不存在")
        }
    }

    suspend fun runLocalDataReplacement(replacement: suspend () -> Unit) {
        check(
            mutableLocalDataReplacementInFlight.compareAndSet(
                expect = false,
                update = true
            )
        ) { LOCAL_DATA_REPLACEMENT_MESSAGE }
        try {
            replacement()
            val replacedRepositoryState = repository.snapshot.first()
            repositoryState.first { it == replacedRepositoryState }
            val replacedUiState = replacedRepositoryState.toUiState()
            mutableLocalDataReplacementInFlight.value = false
            uiState.first { it == replacedUiState }
        } finally {
            mutableLocalDataReplacementInFlight.value = false
        }
    }

    suspend fun clearLocalData(beforeClear: suspend () -> Unit) {
        runLocalDataReplacement {
            beforeClear()
            repository.clearLocalData()
        }
    }

    private fun checkLocalDataAvailable() {
        check(!localDataReplacementInFlight.value) { LOCAL_DATA_REPLACEMENT_MESSAGE }
    }
}

private const val LOCAL_DATA_REPLACEMENT_MESSAGE = "本机数据正在删除，请稍后重试"

// Room keeps the entry lists when only settings or reference data change.
// Retain one projection per collector and discard it during data replacement.
private class LedgerProjection(
    val snapshot: LedgerSnapshot? = null,
    val zone: ZoneId? = null,
    val ui: LedgerUiState = LedgerUiState()
)

private fun LedgerSnapshot.toUiState(
    zone: ZoneId = ZoneId.systemDefault(),
    previous: LedgerProjection = LedgerProjection()
): LedgerUiState {
    val sameZone = previous.zone == zone
    val reuseActive = sameZone && ledgerEntries === previous.snapshot?.ledgerEntries
    val reuseDeleted = sameZone && deletedLedgerEntries === previous.snapshot?.deletedLedgerEntries
    val mappedEntries = if (reuseActive) previous.ui.entries else ledgerEntries.map { it.toLedgerEntryUiModel(zone) }
    return LedgerUiState(
        entries = mappedEntries,
        deletedEntries = if (reuseDeleted) previous.ui.deletedEntries else {
            deletedLedgerEntries.map { it.toLedgerEntryUiModel(zone) }
        },
        categories = categories.map { it.toLedgerCategoryUiModel() },
        fundingAccounts = fundingAccounts.map { it.toFundingAccountUiModel() },
        ledgerBooks = ledgerBooks.map { ledgerBook ->
            LedgerBookUiModel(
                id = ledgerBook.id,
                name = ledgerBook.name,
                activeEntryCount = ledgerBook.activeEntryCount,
                deletedEntryCount = ledgerBook.deletedEntryCount,
                isActive = ledgerBook.id == activeLedgerBook?.id
            )
        },
        activeLedgerBookId = activeLedgerBook?.id,
        activeLedgerName = activeLedgerBook?.name ?: DEFAULT_LEDGER_NAME,
        defaultFundingAccountSyncId = defaultFundingAccountSyncId,
        report = if (reuseActive) previous.ui.report else buildLedgerReportUiModel(mappedEntries)
    )
}
