package com.scooterarmy.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Trial + activation (Build #105, Casey Dec 11–13, 2026).
 *
 * The app is sold direct, not on Play: 7-day full trial, then a paid
 * code ($2.99 one-time) activates ONE phone. One code = one activation;
 * a new phone or reset means emailing samogpsapp@gmail.com for a new
 * code after the payment record is checked. After activation the app
 * never talks to the server again and works fully offline forever.
 *
 * The backend (Cloudflare Worker + KV, free tier) is the authority on
 * trial/expired/activated. The phone caches the trial end so a trial
 * user with no signal keeps riding; a cached end in the past locks the
 * app until a successful server check or an activation. A phone that
 * has never checked successfully shows the connect-to-start screen —
 * the trial clock only starts when the server first sees the device,
 * so reinstalling cannot restart it.
 *
 * Everything above LicenseStore is pure and harness-tested.
 */

enum class AccessState { ACTIVATED, TRIAL, LOCKED_EXPIRED, LOCKED_NEVER_CHECKED }

data class AccessDecision(
    val state: AccessState,
    val trialEndMs: Long?,
    val licensedTo: String?
) {
    val locked: Boolean
        get() = state == AccessState.LOCKED_EXPIRED ||
            state == AccessState.LOCKED_NEVER_CHECKED
}

/**
 * The access state machine. Inputs are facts, never views:
 *  - [activated] / [licensedTo]: persisted activation on this phone.
 *  - [cachedTrialEndMs]: trial end from the last successful server
 *    check, null if this phone has never checked successfully.
 *  - [serverStatus] / [serverTrialEndMs] / [serverLicensedTo]: the
 *    fresh server answer ("trial" / "expired" / "activated"), or null
 *    status when there is no answer (not checked yet, or offline).
 *  - [nowMs]: current wall clock.
 *
 * A persisted activation wins over everything — an activated phone
 * never needs the server. A fresh server answer wins over the cache.
 * With no server answer the cache rules: future end = trial keeps
 * running offline, past end = locked, no cache = never checked.
 */
fun decideAccess(
    activated: Boolean,
    licensedTo: String?,
    cachedTrialEndMs: Long?,
    serverStatus: String?,
    serverTrialEndMs: Long?,
    serverLicensedTo: String?,
    nowMs: Long
): AccessDecision {
    if (activated) {
        return AccessDecision(AccessState.ACTIVATED, cachedTrialEndMs, licensedTo)
    }
    when (serverStatus) {
        "activated" -> return AccessDecision(
            AccessState.ACTIVATED, cachedTrialEndMs, serverLicensedTo ?: licensedTo
        )
        "trial" -> {
            val end = serverTrialEndMs ?: cachedTrialEndMs
            return if (end != null && nowMs < end) {
                AccessDecision(AccessState.TRIAL, end, null)
            } else {
                AccessDecision(AccessState.LOCKED_EXPIRED, end, null)
            }
        }
        "expired" -> return AccessDecision(
            AccessState.LOCKED_EXPIRED, serverTrialEndMs ?: cachedTrialEndMs, null
        )
    }
    // No server answer: the cached trial end is the only truth we have.
    val end = cachedTrialEndMs
    return when {
        end == null -> AccessDecision(AccessState.LOCKED_NEVER_CHECKED, null, null)
        nowMs < end -> AccessDecision(AccessState.TRIAL, end, null)
        else -> AccessDecision(AccessState.LOCKED_EXPIRED, end, null)
    }
}

/** Whole days of trial left, rounded UP (1 hour left = 1 day left).
 *  0 once the end has passed. Pure. */
fun trialDaysLeft(trialEndMs: Long, nowMs: Long): Int {
    val ms = trialEndMs - nowMs
    if (ms <= 0) return 0
    return ((ms + 86_399_999L) / 86_400_000L).toInt()
}

/** Main-screen trial chip text. Pure. */
fun trialChipText(daysLeft: Int): String = "TRIAL · ${daysLeft}d LEFT"

/** Settings license status line. Pure. */
fun licenseStatusText(decision: AccessDecision, nowMs: Long): String =
    when (decision.state) {
        AccessState.ACTIVATED ->
            if (decision.licensedTo.isNullOrBlank()) "Licensed — activated on this phone."
            else "Licensed to: ${decision.licensedTo}"
        AccessState.TRIAL -> {
            val d = decision.trialEndMs?.let { trialDaysLeft(it, nowMs) } ?: 0
            "Free trial — $d ${if (d == 1) "day" else "days"} left. " +
                "One code activates this phone for good."
        }
        AccessState.LOCKED_EXPIRED ->
            "Trial ended. Enter your code to keep riding."
        AccessState.LOCKED_NEVER_CHECKED ->
            "Connect to the internet to start your free 7-day trial, or enter a code."
    }

/**
 * Code entry cleanup: codes are SAMO-XXXX-XXXX, but entry accepts
 * lowercase, missing dashes, stray spaces, and even a missing SAMO
 * prefix (the 8 body characters alone). Anything that does not clean
 * up to that shape is returned trimmed as typed — the backend rejects
 * it as invalid and the user gets the clear error. Pure.
 */
fun normalizeCodeInput(raw: String): String {
    val stripped = raw.trim().uppercase().filter { it.isLetterOrDigit() }
    val full = if (stripped.length == 8) "SAMO$stripped" else stripped
    return if (full.length == 12 && full.startsWith("SAMO")) {
        "SAMO-${full.substring(4, 8)}-${full.substring(8, 12)}"
    } else {
        raw.trim()
    }
}

/** Buyer-facing activation error. Pure. */
fun activateErrorMessage(error: String?): String = when (error) {
    "code_already_used" ->
        "That code is already activated on another phone. " +
            "New phone? Email samogpsapp@gmail.com for a new code."
    "invalid_code" ->
        "That code isn't valid. Check it and try again."
    else ->
        "Couldn't reach the activation server. Check your connection and try again."
}

/**
 * Whether the lock overlay shows right now. A lock never drops on a
 * ride in progress or a timed run in flight — it waits until the
 * session stops and the run is idle, so an expiry boundary crossed
 * mid-ride cannot eat the ride. Pure.
 */
fun lockShouldShow(
    decision: AccessDecision,
    sessionActive: Boolean,
    runIdle: Boolean
): Boolean = decision.locked && !sessionActive && runIdle

/** SHA-256 hex of a string — the device_id sent to the backend, so
 *  the raw ANDROID_ID never leaves the phone. Pure (JVM crypto). */
fun sha256Hex(s: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Parse a /trial/start or /status response. Null when the shape is
 *  not a status answer. Pure. */
fun parseCheckResult(json: JSONObject): LicenseClient.CheckResult? {
    val status = json.optString("status", "")
    if (status != "trial" && status != "expired" && status != "activated") return null
    val end = if (json.has("trial_end") && !json.isNull("trial_end")) {
        json.optLong("trial_end", 0L).takeIf { it > 0 }
    } else null
    val name = json.optString("licensed_to", "").ifBlank { null }
    return LicenseClient.CheckResult(status, end, name)
}

/** Parse an /activate response. Pure. */
fun parseActivateResult(json: JSONObject): LicenseClient.ActivateResult {
    val ok = json.optBoolean("ok", false)
    val name = json.optString("licensed_to", "").ifBlank { null }
    val error = json.optString("error", "").ifBlank { null }
    return LicenseClient.ActivateResult(ok, name, error)
}

/**
 * Persisted license state, in the same "samo_gps" preferences file as
 * settings and logs (lic_* keys). Settings' RESET ALL TO DEFAULTS
 * removes only set_* keys, so a reset can never un-activate the app.
 */
class LicenseStore(
    private val prefs: SharedPreferences,
    private val androidId: String?
) {
    /** Production entry point. */
    constructor(context: Context) : this(
        context.getSharedPreferences("samo_gps", Context.MODE_PRIVATE),
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    )

    var activated: Boolean
        get() = prefs.getBoolean("lic_activated", false)
        set(v) = prefs.edit().putBoolean("lic_activated", v).apply()

    var licensedTo: String?
        get() = prefs.getString("lic_name", null)?.ifBlank { null }
        set(v) = prefs.edit().putString("lic_name", v).apply()

    /** Cached trial end (epoch ms); null = never checked successfully. */
    var cachedTrialEndMs: Long?
        get() = prefs.getLong("lic_trial_end", 0L).takeIf { it > 0 }
        set(v) = prefs.edit().putLong("lic_trial_end", v ?: 0L).apply()

    /**
     * Stable per-phone id for the backend: SHA-256 of ANDROID_ID,
     * which survives reinstall (trial cannot be restarted by
     * reinstalling) and changes on factory reset (a reset phone is a
     * new device and needs a new code — by design). ANDROID_ID is
     * effectively never null on real hardware; if it ever is, a
     * persisted random id stands in so the app still works.
     */
    fun deviceId(): String {
        val base = androidId?.takeIf { it.isNotBlank() } ?: fallbackId()
        return sha256Hex(base)
    }

    private fun fallbackId(): String {
        var id = prefs.getString("lic_fallback_id", null)
        if (id.isNullOrBlank()) {
            id = UUID.randomUUID().toString()
            prefs.edit().putString("lic_fallback_id", id).apply()
        }
        return id
    }

    /** Decision from persisted state alone (no server answer). */
    fun cachedDecision(nowMs: Long): AccessDecision = decideAccess(
        activated, licensedTo, cachedTrialEndMs, null, null, null, nowMs
    )

    /** Fold a fresh server answer into the cache and decide. */
    fun applyServerCheck(result: LicenseClient.CheckResult, nowMs: Long): AccessDecision {
        if (result.trialEndMs != null) cachedTrialEndMs = result.trialEndMs
        if (result.status == "activated") {
            activated = true
            if (!result.licensedTo.isNullOrBlank()) licensedTo = result.licensedTo
        }
        return decideAccess(
            activated, licensedTo, cachedTrialEndMs,
            result.status, result.trialEndMs, result.licensedTo, nowMs
        )
    }

    /** Record a successful activation. */
    fun recordActivation(licensedToName: String?) {
        activated = true
        if (!licensedToName.isNullOrBlank()) licensedTo = licensedToName
    }
}

/**
 * Backend client. One background thread, short timeouts, callbacks on
 * the main thread. A null CheckResult means unreachable (offline,
 * timeout, bad response) — the caller falls back to the cache.
 */
object LicenseClient {
    private const val BASE = "https://samo-gps-activation.scooterarmy.workers.dev"
    private const val TIMEOUT_MS = 5000

    data class CheckResult(val status: String, val trialEndMs: Long?, val licensedTo: String?)
    data class ActivateResult(val ok: Boolean, val licensedTo: String?, val error: String?)

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** POST /trial/start — registers the device on first sight (that
     *  starts the 7-day clock) and reports trial/expired/activated. */
    fun checkTrial(deviceId: String, cb: (CheckResult?) -> Unit) {
        io.execute {
            val json = post("/trial/start", JSONObject().put("device_id", deviceId))
            val result = json?.let { parseCheckResult(it) }
            main.post { cb(result) }
        }
    }

    /** POST /activate — one code, one phone. */
    fun activate(code: String, deviceId: String, cb: (ActivateResult) -> Unit) {
        io.execute {
            val body = JSONObject().put("code", code).put("device_id", deviceId)
            val json = post("/activate", body)
            val result = json?.let { parseActivateResult(it) }
                ?: ActivateResult(false, null, "unreachable")
            main.post { cb(result) }
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            if (text.isNullOrBlank()) null else JSONObject(text)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
