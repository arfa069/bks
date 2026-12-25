package com.bks.viewmodel.ledger

import java.math.BigInteger
import java.time.YearMonth

data class MonthlySummary(val expenseMinor: Long, val incomeMinor: Long, val netMinor: Long)

data class CategoryTotal(val category: String, val amountMinor: Long)

data class MonthlyCashFlowTotal(
    val monthKey: String,
    val expenseMinor: Long,
    val incomeMinor: Long
)

data class CategoryShareSlice(
    val category: String,
    val amountMinor: Long,
    val percentageTenths: Int
)

data class LedgerReportUiModel(
    val anchorMonthKey: String? = null,
    val summary: MonthlySummary? = null,
    val categoryTotals: List<CategoryTotal> = emptyList(),
    val categorySlices: List<CategoryShareSlice> = emptyList(),
    val cashFlowTotals: List<MonthlyCashFlowTotal> = emptyList()
)

fun buildLedgerReportUiModel(entries: List<LedgerEntryUiModel>): LedgerReportUiModel {
    val months = aggregateCashFlow(entries)
    val anchor = months.keys.maxOrNull() ?: return LedgerReportUiModel()
    val anchorMonthKey = anchor.toString()
    val categoryTotals = categoryExpenseTotals(entries, anchorMonthKey)
    return LedgerReportUiModel(
        anchorMonthKey = anchorMonthKey,
        summary = months.getValue(anchor).summary(),
        categoryTotals = categoryTotals,
        categorySlices = categoryShareSlices(categoryTotals),
        cashFlowTotals = months.range(anchor, radius = 3)
    )
}

private class CashFlow {
    var expense = 0L
    var income = 0L

    fun add(entry: LedgerEntryUiModel) {
        when (entry.flowType) {
            LedgerFlowType.EXPENSE -> expense += entry.amountMinor
            LedgerFlowType.INCOME -> income += entry.amountMinor
            LedgerFlowType.NEUTRAL -> Unit
        }
    }

    fun summary() = MonthlySummary(expense, income, income - expense)
}

private fun aggregateCashFlow(entries: List<LedgerEntryUiModel>): Map<YearMonth, CashFlow> {
    val months = hashMapOf<String, CashFlow>()
    for (entry in entries) {
        if (entry.isActiveCashFlow()) months.getOrPut(entry.monthKey) { CashFlow() }.add(entry)
    }
    return months.mapKeys { YearMonth.parse(it.key) }
}

fun monthlySummary(entries: List<LedgerEntryUiModel>, monthKey: String): MonthlySummary {
    val totals = CashFlow()
    for (entry in entries) {
        if (entry.deletedAtEpochMillis == null && entry.monthKey == monthKey) totals.add(entry)
    }
    return totals.summary()
}

fun categoryExpenseTotals(entries: List<LedgerEntryUiModel>, monthKey: String): List<CategoryTotal> {
    val totals = linkedMapOf<String, Long>()
    for (entry in entries) {
        if (entry.deletedAtEpochMillis == null && entry.monthKey == monthKey && entry.flowType == LedgerFlowType.EXPENSE) {
            totals[entry.category] = (totals[entry.category] ?: 0L) + entry.amountMinor
        }
    }
    return totals.map { (category, amount) -> CategoryTotal(category, amount) }.sortedByDescending { it.amountMinor }
}

fun latestCashFlowMonthKey(entries: List<LedgerEntryUiModel>): String? =
    aggregateCashFlow(entries).keys.maxOrNull()?.toString()

fun monthlyCashFlowRange(
    entries: List<LedgerEntryUiModel>,
    anchorMonthKey: String,
    radius: Int = 3
): List<MonthlyCashFlowTotal> {
    require(radius >= 0) { "radius must be non-negative" }
    val anchorMonth = YearMonth.parse(anchorMonthKey)
    return aggregateCashFlow(entries).range(anchorMonth, radius)
}

private fun Map<YearMonth, CashFlow>.range(anchor: YearMonth, radius: Int): List<MonthlyCashFlowTotal> =
    (-radius..radius).map { offset ->
        val month = anchor.plusMonths(offset.toLong())
        val totals = this[month]
        MonthlyCashFlowTotal(month.toString(), totals?.expense ?: 0L, totals?.income ?: 0L)
    }

fun categoryShareSlices(
    totals: List<CategoryTotal>,
    maxVisibleCategories: Int = 4
): List<CategoryShareSlice> {
    require(maxVisibleCategories > 0) { "maxVisibleCategories must be positive" }
    val rankedTotals = totals.filter { it.amountMinor > 0 }
        .sortedWith(compareByDescending<CategoryTotal> { it.amountMinor }.thenBy { it.category })
    if (rankedTotals.isEmpty()) return emptyList()
    val displayedTotals = if (rankedTotals.size <= maxVisibleCategories) {
        rankedTotals
    } else {
        rankedTotals.take(maxVisibleCategories) +
            CategoryTotal("其他", rankedTotals.drop(maxVisibleCategories).sumOf { it.amountMinor })
    }
    val totalAmount = displayedTotals.fold(BigInteger.ZERO) { sum, total ->
        sum.add(BigInteger.valueOf(total.amountMinor))
    }
    val percentageTenths = MutableList(displayedTotals.size) { 0 }
    val remainders = displayedTotals.mapIndexed { index, total ->
        val quotientAndRemainder = BigInteger.valueOf(total.amountMinor)
            .multiply(BigInteger.valueOf(1000))
            .divideAndRemainder(totalAmount)
        percentageTenths[index] = quotientAndRemainder[0].toInt()
        index to quotientAndRemainder[1]
    }
    remainders.sortedWith(compareByDescending<Pair<Int, BigInteger>> { it.second }.thenBy { it.first })
        .take(1000 - percentageTenths.sum())
        .forEach { (index) -> percentageTenths[index] += 1 }
    return displayedTotals.mapIndexed { index, total ->
        CategoryShareSlice(total.category, total.amountMinor, percentageTenths[index])
    }
}

fun latestMonthKey(entries: List<LedgerEntryUiModel>): String =
    entries.maxOfOrNull { it.monthKey } ?: YearMonth.now().toString()

private fun LedgerEntryUiModel.isActiveCashFlow(): Boolean =
    deletedAtEpochMillis == null && flowType != LedgerFlowType.NEUTRAL
