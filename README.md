# Firefly Budget Widget

An Android home screen widget for the remaining amounts of monthly Firefly III budgets.
Native Kotlin and Jetpack Glance, with event-driven silent Firebase Cloud Messaging refresh, manual refresh, and a daily fallback (six-hour fallback until push registration and a push-triggered refresh succeed).
The widget shows the last actual financial synchronization and widget refresh separately. Cached values are marked stale on failure, with a short sanitized error reason. Manual refresh and new sync events replace delayed retries; push registration runs independently of the budget download.

## Architecture

Android widget → HTTPS budget-only gateway (Cloudflare Worker) → Firefly III.
The gateway exposes `GET /budgets` and authenticated `POST /push/register` (device registration only), and requires a dedicated random widget token.
It retrieves budget names and limits from the Firefly API, returns only current calendar-month budget names,
spent amounts and limits in the configured currency, and never forwards arbitrary URLs or writes.
No account IDs, API credentials, transactions, or financial data are compiled into the app.

The Firefly API token is a server-side Worker secret only. The phone holds a separate, revocable token
encrypted via Android Keystore. Disable Android backup. No analytics. FCM receives a device registration token and a data-only sync-completed signal; no financial records or amounts.

### Deploy gateway

Set `BUDGET_TIME_ZONE` and `BUDGET_CURRENCY` in worker/wrangler.jsonc.
Bind the Worker to an HTTPS hostname. Keep `workers_dev` disabled.
Set `FIREFLY_BASE_URL`, `FIREFLY_PAT`, and `WIDGET_TOKEN` through Cloudflare secrets (never commit them).
Use a unique random token (at least 32 characters) for the widget.
No redirect or public route should expose data without the scoped credential.
Only the exact monthly limits in the configured currency are included. Unsupported mixed-currency spending fails closed.

### Optional silent completion signals

Create a Firebase project, register Android package `dev.fireflybudget.widget` (no Analytics needed), and set
`FCM_CLIENT_CONFIG` to the client google-services.json as a Cloudflare Worker secret.
Create a dedicated service account granting Firebase Cloud Messaging API Admin and set `FCM_SERVICE_ACCOUNT`
to its service account JSON as a Worker secret. Never copy the private key to Android or GitHub.
Bind a Workers KV namespace as `PUSH_STATE` and connect a Cloudflare Queue as a consumer of this Worker
(batch size 1). The queue producer should send only the JSON message
`{"type":"finance_sync_completed","completed_at":"<UTC ISO timestamp>","status":"ok"}`
where status is `ok` or `partial`. Send it after validating the financial sync, never before.
The Worker verifies, records and de-duplicates the completion marker and sends a normal-priority data-only FCM message.
The Android app automatically registers its device with the authenticated gateway and uses a 24-hour fallback
after successful registration. Google Play services and Android may delay background delivery.
No Firebase configuration or credentials are part of the public repository.

### Install on Android

Install the release APK from the project's GitHub release using Obtainium, configure the HTTPS endpoint and
widget token, then long-press an empty space on the home screen → Widgets → Firefly Budget Widget.
The widget can be resized. Amounts are budgets remaining, not a bank balance or a cash-flow forecast.
Check the timestamp: transaction import delays in Firefly remain possible.

### Development and releases

Requires JDK 17, Android SDK 36, Gradle 8.11.1. Run `gradle assembleDebug testDebugUnitTest` and
`node --test worker/worker.test.mjs` locally. GitHub Actions builds and tests on pushes and pull requests.
For signed releases, set the single ANDROID_SIGNING_BUNDLE GitHub Actions secret containing the base64 PKCS12 keystore and password (alias release), keep the keystore securely backed up, then increment versionCode/versionName in app/build.gradle.kts and push a matching release/vX.Y.Z branch or version tag.
The signed release publishes one universal APK and its SHA-256 digest. Obtainium can track stable releases directly.
Never include the signing key, passwords, endpoint credentials or financial data in repository or release assets.
