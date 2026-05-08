package com.aifinance.core.data.importer

import com.aifinance.core.model.CategoryCatalog
import com.aifinance.core.model.ParsedRecord
import com.aifinance.core.model.ParsedRecordStatus
import com.aifinance.core.model.Transaction
import com.aifinance.core.model.TransactionType
import java.math.BigDecimal
import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

data class BatchImportProcessingResult(
    val records: List<ParsedRecord>,
    val importableCount: Int,
    val duplicateCount: Int,
    val autoCategorizedCount: Int,
    val needsReviewCount: Int,
) {
    val totalCount: Int = records.size
}

class BatchImportProcessor @Inject constructor() {

    fun process(
        records: List<ParsedRecord>,
        existingTransactions: List<Transaction>,
    ): BatchImportProcessingResult {
        val processed = mutableListOf<ParsedRecord>()
        val seenKeys = mutableMapOf<String, UUID>()

        records.forEach { record ->
            val categorySuggestion = suggestCategory(record)
            val duplicate = findDuplicate(record, existingTransactions, seenKeys)
            val complete = record.parsedDate != null &&
                record.parsedAmount != null &&
                record.parsedMerchant != null &&
                record.parsedType != null

            val updated = when {
                duplicate != null -> record.copy(
                    status = ParsedRecordStatus.MATCHED,
                    matchedTransactionId = duplicate.transactionId,
                    suggestedCategoryId = categorySuggestion.categoryId,
                    suggestedCategoryConfidence = categorySuggestion.confidence,
                    duplicateGroupKey = duplicate.groupKey,
                    duplicateReason = duplicate.reason,
                )
                !complete -> record.copy(
                    status = ParsedRecordStatus.NEEDS_REVIEW,
                    suggestedCategoryId = categorySuggestion.categoryId,
                    suggestedCategoryConfidence = categorySuggestion.confidence,
                    errorMessage = "Missing date, amount, merchant, or transaction type",
                )
                categorySuggestion.confidence < AUTO_CATEGORY_THRESHOLD -> record.copy(
                    status = ParsedRecordStatus.NEEDS_REVIEW,
                    suggestedCategoryId = categorySuggestion.categoryId,
                    suggestedCategoryConfidence = categorySuggestion.confidence,
                )
                else -> record.copy(
                    status = ParsedRecordStatus.PENDING,
                    suggestedCategoryId = categorySuggestion.categoryId,
                    suggestedCategoryConfidence = categorySuggestion.confidence,
                )
            }

            stableKey(record)?.let { seenKeys.putIfAbsent(it, record.id) }
            processed += updated
        }

        return BatchImportProcessingResult(
            records = processed,
            importableCount = processed.count { it.status == ParsedRecordStatus.PENDING },
            duplicateCount = processed.count { it.status == ParsedRecordStatus.MATCHED },
            autoCategorizedCount = processed.count {
                it.suggestedCategoryId != null &&
                    (it.suggestedCategoryConfidence ?: 0f) >= AUTO_CATEGORY_THRESHOLD
            },
            needsReviewCount = processed.count { it.status == ParsedRecordStatus.NEEDS_REVIEW },
        )
    }

    private fun findDuplicate(
        record: ParsedRecord,
        existingTransactions: List<Transaction>,
        seenKeys: Map<String, UUID>,
    ): DuplicateMatch? {
        val key = stableKey(record) ?: return null
        val inBatchMatch = seenKeys[key]
        if (inBatchMatch != null && inBatchMatch != record.id) {
            return DuplicateMatch(
                transactionId = inBatchMatch,
                groupKey = key,
                reason = "Same date, amount, type, and merchant already exist in this import batch",
            )
        }

        val existingMatch = existingTransactions.firstOrNull { transaction ->
            record.parsedDate == transaction.date &&
                amountsEqual(record.parsedAmount, transaction.amount) &&
                record.parsedType == transaction.type &&
                merchantToken(record) == merchantToken(transaction.title, transaction.description)
        }

        return existingMatch?.let {
            DuplicateMatch(
                transactionId = it.id,
                groupKey = key,
                reason = "Matches an existing transaction by date, amount, type, and merchant",
            )
        }
    }

    private fun suggestCategory(record: ParsedRecord): CategorySuggestion {
        val text = listOfNotNull(record.parsedMerchant, record.parsedDescription, record.rawData)
            .joinToString(" ")
            .normalized()

        val type = record.parsedType ?: TransactionType.EXPENSE
        val categoryId = when (type) {
            TransactionType.INCOME -> suggestIncomeCategory(text)
            TransactionType.TRANSFER -> CategoryCatalog.Ids.TransferDefault
            TransactionType.EXPENSE -> suggestExpenseCategory(text)
        }

        val confidence = when {
            categoryId != fallbackCategory(type) -> 0.92f
            text.isBlank() -> 0.35f
            else -> 0.55f
        }

        return CategorySuggestion(categoryId = categoryId, confidence = confidence)
    }

    private fun suggestExpenseCategory(text: String): UUID {
        return when {
            text.containsAny("starbucks", "coffee", "cafe", "restaurant", "dining", "mcdonald", "kfc", "grocery", "market", "meal", "food", "盒马", "美团", "饿了么", "餐", "咖啡", "超市") -> CategoryCatalog.Ids.ExpenseFood
            text.containsAny("uber", "didi", "taxi", "metro", "bus", "parking", "gas", "flight", "train", "滴滴", "地铁", "公交", "停车", "机票", "火车") -> CategoryCatalog.Ids.ExpenseTransport
            text.containsAny("rent", "mortgage", "property", "utilities", "electric", "water", "gas bill", "房租", "物业", "水费", "电费", "燃气") -> CategoryCatalog.Ids.ExpenseHousing
            text.containsAny("mobile", "telecom", "phone", "internet", "宽带", "话费", "流量") -> CategoryCatalog.Ids.ExpenseCommunication
            text.containsAny("hospital", "pharmacy", "clinic", "doctor", "medicine", "医院", "药房", "体检") -> CategoryCatalog.Ids.ExpenseMedical
            text.containsAny("course", "school", "book", "tuition", "training", "课程", "学费", "书店", "培训") -> CategoryCatalog.Ids.ExpenseEducation
            text.containsAny("movie", "cinema", "game", "music", "netflix", "spotify", "steam", "电影", "游戏", "会员", "娱乐") -> CategoryCatalog.Ids.ExpenseEntertainment
            text.containsAny("amazon", "taobao", "tmall", "jd", "apple store", "ikea", "淘宝", "天猫", "京东", "拼多多", "购物") -> CategoryCatalog.Ids.ExpenseShopping
            else -> CategoryCatalog.Ids.ExpenseOther
        }
    }

    private fun suggestIncomeCategory(text: String): UUID {
        return when {
            text.containsAny("salary", "payroll", "工资", "薪资") -> CategoryCatalog.Ids.IncomeCareer
            text.containsAny("bonus", "business", "奖金", "年终奖", "经营") -> CategoryCatalog.Ids.IncomeBusiness
            text.containsAny("refund", "reimbursement", "报销", "退款") -> CategoryCatalog.Ids.IncomeOther
            text.containsAny("dividend", "interest", "investment", "理财", "分红", "利息") -> CategoryCatalog.Ids.IncomeInsurance
            else -> CategoryCatalog.Ids.IncomeOther
        }
    }

    private fun stableKey(record: ParsedRecord): String? {
        val date = record.parsedDate ?: return null
        val amount = record.parsedAmount ?: return null
        val type = record.parsedType ?: return null
        val merchant = merchantToken(record).ifBlank { return null }
        return "${date}|${amount.stripTrailingZeros().toPlainString()}|${type.name}|$merchant"
    }

    private fun merchantToken(record: ParsedRecord): String {
        return merchantToken(record.parsedMerchant, record.parsedDescription)
    }

    private fun merchantToken(merchant: String?, description: String?): String {
        return (merchant ?: description.orEmpty())
            .normalized()
            .replace(Regex("[^\\p{L}\\p{N}]+"), "")
    }

    private fun String.normalized(): String {
        return Normalizer.normalize(this, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .trim()
    }

    private fun String.containsAny(vararg keywords: String): Boolean {
        return keywords.any { contains(it.normalized()) }
    }

    private fun amountsEqual(left: BigDecimal?, right: BigDecimal): Boolean {
        return left != null && left.compareTo(right) == 0
    }

    private fun fallbackCategory(type: TransactionType): UUID {
        return when (type) {
            TransactionType.INCOME -> CategoryCatalog.Ids.IncomeOther
            TransactionType.EXPENSE -> CategoryCatalog.Ids.ExpenseOther
            TransactionType.TRANSFER -> CategoryCatalog.Ids.TransferDefault
        }
    }

    private data class CategorySuggestion(
        val categoryId: UUID,
        val confidence: Float,
    )

    private data class DuplicateMatch(
        val transactionId: UUID,
        val groupKey: String,
        val reason: String,
    )

    private companion object {
        const val AUTO_CATEGORY_THRESHOLD = 0.8f
    }
}
