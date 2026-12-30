package dev.fireflybudget.widget

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.*
import android.view.Gravity

class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = Store(this)
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        val scroll = ScrollView(this).apply { addView(screen) }
        setContentView(scroll)
        fun label(text: String, size: Float = 16f) = TextView(this).apply {
            this.text = text; textSize = size; setPadding(0, 12, 0, 12)
        }
        screen.addView(label("Firefly Budget Widget", 26f))
        screen.addView(label("Read-only. Connect to a private budget snapshot endpoint. No Firefly admin token is required."))
        val endpoint = EditText(this).apply {
            hint = "https://your-domain.example/budgets"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(store.endpoint ?: "")
        }
        screen.addView(endpoint)
        val token = EditText(this).apply {
            hint = "Widget access token"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        screen.addView(token)
        val status = label(if (store.endpoint == null) "Not configured" else "Connection configured. Leave the token blank to retain it." + (store.errorReason?.let { "\nLast refresh error: " + it } ?: "") + if (store.pushDelivered) "\nAutomatic push refresh confirmed." else if (store.pushRegistered) "\nPush registered; automatic refresh not yet confirmed." else "")
        screen.addView(status)
        screen.addView(Button(this).apply {
            text = "Save & refresh"
            setOnClickListener {
                runCatching {
                    val credential = token.text.toString().trim().ifEmpty { store.token() ?: "" }
                    store.configure(endpoint.text.toString(), credential)
                    token.text.clear()
                    BudgetSync.schedule(this@SettingsActivity)
                    BudgetSync.refresh(this@SettingsActivity)
                }.onSuccess { status.text = "Saved. Add the widget from your home screen." }
                    .onFailure { status.text = "Invalid connection settings." }
            }
        })
        screen.addView(Button(this).apply {
            text = "Refresh now"
            setOnClickListener { BudgetSync.refresh(this@SettingsActivity); status.text = "Refresh requested. Check the timestamp on your widget." }
        })
        screen.addView(label("A silent FCM signal refreshes the widget after financial sync. Manual refresh remains available, plus a scheduled fallback when Android permits. Tap and hold your home screen to add it. Budget values are based on Firefly's latest recorded transactions."))
    }
}
