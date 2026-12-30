package dev.fireflybudget.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import java.text.NumberFormat
import java.util.Currency
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.Duration
import java.time.Instant

private val background = Color(0xFF183D35)
private val white = Color(0xFFF1F7F0)
private val subtle = Color(0xFFC4D7CA)
private val mint = Color(0xFFA7E3A5)
private val amber = Color(0xFFFFCA75)
private val red = Color(0xFFFF9B98)

class BudgetWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = BudgetWidget()
}
class RefreshBudgets : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: androidx.glance.action.ActionParameters) {
        BudgetSync.refresh(context)
    }
}

class BudgetWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        BudgetSync.schedule(context)
        val store = Store(context)
        provideContent {
            val flow = remember { store.observe() }
            val data by flow.collectAsState(initial = Triple(store.snapshot, store.error, store.errorReason))
            Content(data.first, data.second, data.third)
        }
    }

    @Composable
    private fun Content(snapshot: Snapshot?, error: Boolean, errorReason: String?) {
        Column(modifier = GlanceModifier.fillMaxSize().background(background).padding(12.dp)) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("BUDGETS", modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity<SettingsActivity>()),
                    style = TextStyle(color = ColorProvider(white), fontSize = 13.sp, fontWeight = FontWeight.Bold))
                Text("Refresh", modifier = GlanceModifier.clickable(actionRunCallback<RefreshBudgets>()).padding(4.dp),
                    style = TextStyle(color = ColorProvider(mint), fontSize = 11.sp))
            }
            if (snapshot == null) {
                Text(if (error) "Cannot refresh: " + (errorReason ?: "Try again") else "Tap to connect", modifier = GlanceModifier.clickable(actionStartActivity<SettingsActivity>()),
                    style = TextStyle(color = ColorProvider(white), fontSize = 15.sp))
                return@Column
            }
            val currency = Currency.getInstance(snapshot.currency)
            val nf = NumberFormat.getCurrencyInstance(java.util.Locale.JAPAN).apply { this.currency = currency; maximumFractionDigits = currency.defaultFractionDigits.coerceAtLeast(0) }
            val priority = listOf("Food", "Leisure", "Transportation", "Household & Essentials")
            val list = snapshot.budgets.sortedWith(compareBy<Budget> { if (it.remaining.signum() < 0) 0 else 1 }
                .thenBy { priority.indexOf(it.name).let { n -> if (n < 0) 100 else n } }.thenBy { it.name })
            Text(snapshot.period.toString() + " · left to spend", style = TextStyle(color = ColorProvider(subtle), fontSize = 10.sp))
            // Glance Column/Row children are bounded by RemoteViews. Each budget
            // is a single lazy list item, so no rows or progress indicators are dropped.
            LazyColumn(GlanceModifier.fillMaxWidth().defaultWeight()) {
                if (list.isEmpty()) {
                    item {
                        Text("No monthly limits", style = TextStyle(color = ColorProvider(subtle), fontSize = 12.sp))
                    }
                }
                items(list) { budget ->
                    val color = if (budget.remaining.signum() < 0) red else if (budget.ratio >= .85f) amber else mint
                    Column(GlanceModifier.fillMaxWidth().padding(top = 5.dp, bottom = 3.dp)) {
                        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(budget.name, GlanceModifier.defaultWeight(), maxLines = 1,
                                style = TextStyle(color = ColorProvider(white), fontSize = 12.sp))
                            Text(nf.format(budget.remaining),
                                style = TextStyle(color = ColorProvider(color), fontSize = 12.sp, fontWeight = FontWeight.Bold))
                        }
                        LinearProgressIndicator(budget.ratio, GlanceModifier.fillMaxWidth().height(4.dp),
                            ColorProvider(color), ColorProvider(Color(0xFF42675D)))
                    }
                }
            }
            Spacer(GlanceModifier.height(4.dp))
            val fmt = DateTimeFormatter.ofPattern("MM/dd HH:mm")
            val sync = snapshot.financialSync
            val stale = error || (sync != null && Duration.between(sync, Instant.now()).toHours() >= 8) ||
                (sync == null && Duration.between(snapshot.updated, Instant.now()).toHours() >= 8)
            val timestamp = snapshot.updated.atZone(ZoneId.systemDefault()).format(fmt)
            val syncLabel = sync?.atZone(ZoneId.systemDefault())?.format(fmt) ?: "Not reported"
            Text("Sync " + syncLabel + (if (snapshot.syncStatus == "partial") " · Partial" else ""),
                style = TextStyle(color = ColorProvider(if (stale || snapshot.syncStatus == "partial") amber else subtle), fontSize = 10.sp))
            Text("Refreshed " + timestamp,
                style = TextStyle(color = ColorProvider(if (error) amber else subtle), fontSize = 10.sp))
            if (error) Text("Refresh failed" + (errorReason?.let { " · " + it } ?: ""),
                style = TextStyle(color = ColorProvider(amber), fontSize = 10.sp))
        }
    }
}
