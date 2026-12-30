package dev.fireflybudget.widget

import android.content.Context
import androidx.work.*
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.util.concurrent.TimeUnit

class BudgetSync(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = Store(applicationContext)
        val endpoint = store.endpoint ?: return Result.success()
        val token = store.token() ?: return Result.failure()
        val success = withContext(Dispatchers.IO) {
            runCatching {
                val conn = URL(endpoint).openConnection() as HttpsURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 10000; conn.readTimeout = 10000
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Authorization", "Bearer " + token)
                try {
                    check(conn.responseCode == 200)
                    val raw = conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            require(out.size() + n <= 65536)
                            out.write(buffer, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                    store.store(raw)
                    // A registration problem must not make an otherwise valid budget snapshot fail.
                    runCatching { PushRegistration.register(applicationContext,endpoint,token,JSONObject(raw).optJSONObject("push_config")) }
                } finally { conn.disconnect() }
            }.isSuccess
        }
        if (!success) store.markError()
        schedule(applicationContext)
        BudgetWidget().updateAll(applicationContext)
        return if (success) Result.success() else Result.retry()
    }
    companion object {
        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        fun schedule(context: Context) {
            val store = Store(context)
            val hours = if (store.pushRegistered) 24L else 6L
            // Replace the v0.1.x 30-minute work, and use an infrequent fallback
            // while registered for FCM. Existing jobs keep their timing when unchanged.
            if (store.periodicHours != hours) {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork("budget_refresh",
                    ExistingPeriodicWorkPolicy.UPDATE, PeriodicWorkRequestBuilder<BudgetSync>(hours, TimeUnit.HOURS)
                        .setConstraints(constraints).build())
                store.setPeriodicHours(hours)
            } else {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork("budget_refresh",
                    ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<BudgetSync>(hours,TimeUnit.HOURS)
                        .setConstraints(constraints).build())
            }
        }
        fun refresh(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("budget_refresh_now", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<BudgetSync>().setConstraints(constraints).build())
        }
    }
}
