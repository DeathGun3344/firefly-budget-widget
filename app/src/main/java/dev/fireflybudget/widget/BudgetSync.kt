package dev.fireflybudget.widget

import android.content.Context
import android.os.Build
import androidx.work.*
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal class RefreshHttpError(val code: Int) : IOException()
internal class RefreshPayloadError : IOException()

// Never display exception messages: they could contain credentials or endpoint details.
internal fun refreshFailureReason(error: Throwable): String = when (error) {
    is RefreshHttpError -> "HTTP ${error.code}"
    is SocketTimeoutException -> "Network timeout"
    is UnknownHostException -> "DNS unavailable"
    is SSLException -> "TLS error"
    is RefreshPayloadError -> "Invalid budget data"
    is IOException -> "Network error"
    else -> "App error"
}
internal fun retryableRefresh(error: Throwable): Boolean = when (error) {
    is RefreshHttpError -> error.code == 408 || error.code == 429 || error.code in 500..599
    is RefreshPayloadError, is SSLException -> false
    is IOException -> true
    else -> false
}

class BudgetSync(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val started = java.time.Instant.now()
        val store = Store(applicationContext)
        val endpoint = store.endpoint ?: return Result.success()
        val token = store.token()
        if (token == null) {
            store.markError("Access token unavailable", started)
            BudgetWidget().updateAll(applicationContext)
            return Result.failure()
        }
        try {
            withContext(Dispatchers.IO) {
                val conn = URL(endpoint).openConnection() as HttpsURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15000
                conn.readTimeout = 35000
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Authorization", "Bearer " + token)
                try {
                    val code = conn.responseCode
                    if (code != 200) throw RefreshHttpError(code)
                    val raw = conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (out.size() + n > 65536) throw RefreshPayloadError()
                            out.write(buffer, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                    try {
                        store.store(raw)
                    } catch (e: Exception) {
                        throw RefreshPayloadError()
                    }
                    // Push registration is independent of displaying the fresh budget data.
                    val config = runCatching { JSONObject(raw).optJSONObject("push_config") }.getOrNull()
                    if (config != null) store.setPushConfig(config.toString())
                    else store.clearPush()
                } finally { conn.disconnect() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.markError(refreshFailureReason(e), started)
            BudgetWidget().updateAll(applicationContext)
            // A failed one-time job cannot keep blocking manual refresh indefinitely.
            return if (retryableRefresh(e) && runAttemptCount < 2) Result.retry() else Result.failure()
        }
        if (inputData.getString("trigger") == "push") store.setPushDelivered()
        BudgetWidget().updateAll(applicationContext)
        if (store.pushConfig != null) PushRegistrationWorker.enqueue(applicationContext)
        schedule(applicationContext)
        return Result.success()
    }
    companion object {
        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        fun schedule(context: Context) {
            val store = Store(context)
            val hours = if (store.pushRegistered && store.pushDelivered) 24L else 6L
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
        fun refresh(context: Context, trigger: String = "manual") {
            val request = OneTimeWorkRequestBuilder<BudgetSync>()
                .setConstraints(constraints)
                .setInputData(workDataOf("trigger" to trigger))
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            // A widget click or a new sync event must supersede an old delayed retry.
            // On Android 12+ an expedited request can run without a foreground notification.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            WorkManager.getInstance(context).enqueueUniqueWork("budget_refresh_now", ExistingWorkPolicy.REPLACE,
                request.build())
        }
    }
}
