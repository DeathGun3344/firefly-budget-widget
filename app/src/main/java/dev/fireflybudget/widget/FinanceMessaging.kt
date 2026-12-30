package dev.fireflybudget.widget

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.net.URL
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object PushRegistration {
    // Configuration is received only from the authenticated budget gateway.
    @Synchronized fun initialize(context: Context, raw: String): FirebaseApp {
        val config = JSONObject(raw)
        val options = FirebaseOptions.Builder()
            .setApplicationId(config.getString("app_id"))
            .setApiKey(config.getString("api_key"))
            .setProjectId(config.getString("project_id"))
            .setGcmSenderId(config.getString("sender_id")).build()
        val current = runCatching { FirebaseApp.getInstance() }.getOrNull()
        if (current != null && current.options == options) return current
        if (current != null) current.delete()
        return FirebaseApp.initializeApp(context.applicationContext, options)
    }

    fun register(context: Context, endpoint: String, credential: String, config: JSONObject?): Boolean {
        val store = Store(context)
        if (config == null) { store.clearPush(); return false }
        val raw = config.toString()
        val success = runCatching {
            val base = URI(endpoint)
            require(base.scheme == "https" && base.host != null && base.userInfo == null)
            val register = URI(base.scheme, null, base.host, base.port, "/push/register", null, null)
            initialize(context, raw)
            store.setPushConfig(raw)
            val messaging = FirebaseMessaging.getInstance()
            // getToken is called only after authorized configuration is returned.
            val token = Tasks.await(messaging.token, 15, TimeUnit.SECONDS)
            val conn = URL(register.toASCIIString()).openConnection() as HttpsURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000; conn.readTimeout = 10000
            conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer " + credential)
            conn.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject().put("token",token).toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(body.size)
            try {
                conn.outputStream.use { it.write(body) }
                check(conn.responseCode == 200)
            } finally { conn.disconnect() }
            messaging.isAutoInitEnabled = true
        }.isSuccess
        // Never switch to daily fallback unless the scoped recipient was registered.
        store.setPushRegistered(success)
        return success
    }
}

class PushRegistrationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = Store(applicationContext)
        val endpoint = store.endpoint ?: return Result.success()
        val token = store.token() ?: return Result.failure()
        val config = store.pushConfig?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return Result.success()
        val success = withContext(Dispatchers.IO) { PushRegistration.register(applicationContext, endpoint, token, config) }
        BudgetSync.schedule(applicationContext)
        return if (success) Result.success() else if (runAttemptCount < 2) Result.retry() else Result.failure()
    }
    companion object {
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("budget_push_registration", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<PushRegistrationWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build())
        }
    }
}

class WidgetApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Store(this).pushConfig?.let { runCatching { PushRegistration.initialize(this,it) } }
    }
}
class FinanceMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["type"] == "finance_synced" && Store(this).endpoint != null) BudgetSync.refresh(this, "push")
    }
    override fun onNewToken(token: String) {
        // Fetch and re-register through the same authenticated endpoint, no visible notification.
        if (Store(this).endpoint != null) PushRegistrationWorker.enqueue(this)
    }
}
class AppUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            BudgetSync.schedule(context)
            BudgetSync.refresh(context)
        }
    }
}
