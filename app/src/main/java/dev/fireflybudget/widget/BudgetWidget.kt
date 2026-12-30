package dev.fireflybudget.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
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
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(140.dp, 110.dp), DpSize(240.dp, 180.dp),
        DpSize(300.dp, 250.dp), DpSize(300.dp, 360.dp)))
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        BudgetSync.schedule(context)
        val store = Store(context)
        provideContent {
            val flow = remember { store.observe() }
            val data by flow.collectAsState(initial = store.snapshot to store.error)
            Content(data.first, data.second)
        }
    }

    @Composable
    private fun Content(snapshot: Snapshot?, error: Boolean) {
        val height = LocalSize.current.height
        Column(modifier = GlanceModifier.fillMaxSize().background(background).padding(12.dp)) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("BUDGETS", modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity<SettingsActivity>()),
                    style = TextStyle(color = ColorProvider(white), fontSize = 13.sp, fontWeight = FontWeight.Bold))
                Text("Refresh", modifier = GlanceModifier.clickable(actionRunCallback<RefreshBudgets>()).padding(4.dp),
                    style = TextStyle(color = ColorProvider(mint), fontSize = 11.sp))
            }
            if (snapshot == null) {
                Text(if (error) "Cannot refresh" else "Tap to connect", modifier = GlanceModifier.clickable(actionStartActivity<SettingsActivity>()),
                    style = TextStyle(color = ColorProvider(white), fontSize = 15.sp))
                return@Column
            }
            val currency = Currency.getInstance(snapshot.currency)
            val nf = NumberFormat.getCurrencyInstance(java.util.Locale.JAPAN).apply { this.currency = currency; maximumFractionDigits = currency.defaultFractionDigits.coerceAtLeast(0) }
            val count = when {
                height < 150.dp -> 1
                height < 230.dp -> 3
                height < 320.dp -> 4
                else -> 7
            }
            val priority = listOf("Food", "Leisure", "Transportation", "Household & Essentials")
            val list = snapshot.budgets.sortedWith(compareBy<Budget> { if (it.remaining.signum() < 0) 0 else 1 }
                .thenBy { priority.indexOf(it.name).let { n -> if (n < 0) 100 else n } }.thenBy { it.name })
            Text(snapshot.period.toString() + " · left to spend", style = TextStyle(color = ColorProvider(subtle), fontSize = 10.sp))
            if (list.isEmpty()) Text("No monthly limits", style = TextStyle(color = ColorProvider(subtle), fontSize = 12.sp))
            for (budget in list.take(count)) {
                Spacer(GlanceModifier.height(6.dp))
                val color = if (budget.remaining.signum() < 0) red else if (budget.ratio >= .85f) amber else mint
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(budget.name, GlanceModifier.defaultWeight(), maxLines = 1, style = TextStyle(color = ColorProvider(white), fontSize = 12.sp))
                    Text(nf.format(budget.remaining), style = TextStyle(color = ColorProvider(color), fontSize = 12.sp, fontWeight = FontWeight.Bold))
                }
                LinearProgressIndicator(budget.ratio, GlanceModifier.fillMaxWidth().height(4.dp), ColorProvider(color), ColorProvider(Color(0xFF42675D)))
            }
            Spacer(GlanceModifier.defaultWeight())
            val stale = error || Duration.between(snapshot.updated, Instant.now()).toHours() >= 2
            val timestamp = snapshot.updated.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM/dd HH:mm"))
            Text((if (stale) "Stale · " else "Updated · ") + timestamp + if (list.size > count) " · +" + (list.size - count) else "",
                style = TextStyle(color = ColorProvider(if (stale) amber else subtle), fontSize = 10.sp))
        }
    }
}
