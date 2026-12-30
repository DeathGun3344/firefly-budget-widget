package dev.fireflybudget.widget

import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.time.YearMonth
import java.util.Currency

data class Budget(val name: String, val spent: BigDecimal, val limit: BigDecimal) {
    val remaining get() = limit.subtract(spent)
    val ratio get() = if (limit.signum() <= 0) 1f else spent.divide(limit, 5, java.math.RoundingMode.HALF_UP).toFloat().coerceIn(0f, 1f)
}
data class Snapshot(val period: YearMonth, val currency: String, val updated: Instant, val budgets: List<Budget>, val financialSync: Instant? = null, val syncStatus: String? = null) {
    companion object {
        fun parse(raw: String): Snapshot {
            val json = JSONObject(raw)
            val currency = Currency.getInstance(json.getString("currency")).currencyCode
            val period = YearMonth.parse(json.getString("month"))
            val updated = Instant.parse(json.getString("updated_at"))
            val items = json.getJSONArray("budgets")
            require(items.length() <= 100)
            val budgets = (0 until items.length()).map { i ->
                val row = items.getJSONObject(i)
                val name = row.getString("name").trim()
                val spent = row.getString("spent").toBigDecimal()
                val limit = row.getString("limit").toBigDecimal()
                require(name.isNotBlank() && name.length <= 120 && limit.signum() >= 0)
                Budget(name, spent, limit)
            }
            val financialSync = json.optString("last_financial_sync_at").takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val syncStatus = json.optString("last_financial_sync_status").takeIf { it == "ok" || it == "partial" }
            return Snapshot(period, currency, updated, budgets, financialSync, syncStatus)
        }
    }
}
