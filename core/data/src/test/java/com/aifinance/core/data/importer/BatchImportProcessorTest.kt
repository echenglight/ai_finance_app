package com.aifinance.core.data.importer

import com.aifinance.core.model.CategoryCatalog
import com.aifinance.core.model.ParsedRecord
import com.aifinance.core.model.ParsedRecordStatus
import com.aifinance.core.model.Transaction
import com.aifinance.core.model.TransactionSourceType
import com.aifinance.core.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class BatchImportProcessorTest {

    private val processor = BatchImportProcessor()
    private val accountId = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001")
    private val batchId = UUID.fromString("bbbbbbbb-0000-0000-0000-000000000001")

    @Test
    fun `simulated bills are deduplicated and auto categorized`() {
        val records = loadSimulatedBills()
        val existingStarbucks = transaction(
            date = LocalDate.parse("2026-05-01"),
            amount = "28.50",
            title = "Starbucks",
            type = TransactionType.EXPENSE,
        )

        val result = processor.process(
            records = records,
            existingTransactions = listOf(existingStarbucks),
        )

        assertEquals(6, result.totalCount)
        assertEquals(2, result.duplicateCount)
        assertEquals(3, result.importableCount)
        assertEquals(1, result.needsReviewCount)
        assertEquals(5, result.autoCategorizedCount)

        val starbucksRows = result.records.filter { it.parsedMerchant == "Starbucks" }
        assertEquals(ParsedRecordStatus.MATCHED, starbucksRows[0].status)
        assertEquals(existingStarbucks.id, starbucksRows[0].matchedTransactionId)
        assertEquals(CategoryCatalog.Ids.ExpenseFood, starbucksRows[0].suggestedCategoryId)

        assertEquals(ParsedRecordStatus.MATCHED, starbucksRows[1].status)
        assertNotNull(starbucksRows[1].duplicateGroupKey)

        val didi = result.records.first { it.parsedMerchant == "Didi" }
        assertEquals(ParsedRecordStatus.PENDING, didi.status)
        assertEquals(CategoryCatalog.Ids.ExpenseTransport, didi.suggestedCategoryId)

        val payroll = result.records.first { it.parsedMerchant == "Payroll" }
        assertEquals(ParsedRecordStatus.PENDING, payroll.status)
        assertEquals(CategoryCatalog.Ids.IncomeCareer, payroll.suggestedCategoryId)

        val unknown = result.records.first { it.parsedMerchant == "Unknown Merchant" }
        assertEquals(ParsedRecordStatus.NEEDS_REVIEW, unknown.status)
        assertEquals(CategoryCatalog.Ids.ExpenseOther, unknown.suggestedCategoryId)
    }

    private fun loadSimulatedBills(): List<ParsedRecord> {
        val stream = javaClass.classLoader!!.getResourceAsStream("simulated_bills.csv")
        return stream.bufferedReader().useLines { lines ->
            lines.drop(1).map { line ->
                val columns = line.split(",")
                ParsedRecord(
                    batchId = batchId,
                    rawData = line,
                    parsedDate = LocalDate.parse(columns[0]),
                    parsedType = TransactionType.valueOf(columns[1]),
                    parsedAmount = BigDecimal(columns[2]),
                    parsedMerchant = columns[3],
                    parsedDescription = columns.getOrNull(4).orEmpty().ifBlank { null },
                )
            }.toList()
        }
    }

    private fun transaction(
        date: LocalDate,
        amount: String,
        title: String,
        type: TransactionType,
    ): Transaction {
        return Transaction(
            accountId = accountId,
            categoryId = null,
            type = type,
            amount = BigDecimal(amount),
            currency = "CNY",
            title = title,
            description = null,
            date = date,
            time = Instant.parse("${date}T09:00:00Z"),
            sourceType = TransactionSourceType.IMPORTED_ALIPAY,
        )
    }
}
