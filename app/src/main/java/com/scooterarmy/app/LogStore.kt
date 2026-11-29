package com.scooterarmy.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * All persistence lives here: ride log, timed-run log, speed alert.
 * SharedPreferences + JSON — no database, no accounts, nothing leaves the phone.
 *
 * Build #96 (Casey Nov 29 — fix the full-log STOP hitch): ride saves are
 * asynchronous. The old code serialized the WHOLE log (up to 100 rides x
 * 2000 route points) and commit()ed it on the main thread inside STOP,
 * freezing the app ~3.2 s on a full log. Now:
 *  - One shared in-memory cache is the source of truth every reader sees.
 *    The setter updates it immediately, so a ride finished by STOP is in
 *    the Logs screen the moment it opens — before any disk write lands.
 *  - One single-thread executor, shared by every LogStore instance (so
 *    MainActivity's store and LogsActivity's store can never race), writes
 *    a snapshot of the list to disk, in order, one save at a time. STOP
 *    returns the instant the setter returns: no serialization and no disk
 *    I/O on the calling thread at all.
 *  - The disk write itself is still a real commit() — just on the
 *    executor thread, so a finished write is durable exactly as before.
 *  Accepted risk (Casey knows): if the app is killed in the sub-second
 *  window after STOP before the queued write flushes, that ride may be
 *  lost. The queue is flushed promptly — no batching, no delay — so the
 *  window is the executor's time to serialize + commit one list.
 *  Timed runs stay synchronous (commit on the calling thread, exactly as
 *  before): at most 50 tiny records with no route points, ~1 ms — not a
 *  hitch, and changing it would buy nothing.
 *  Nothing else writes these keys, so the cache can never go stale behind
 *  the store's back. (A direct prefs edit from outside LogStore would
 *  only be picked up by a fresh process load — nothing in the app does
 *  that.)
 */
class LogStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("samo_gps", Context.MODE_PRIVATE)

    var rides: MutableList<RideRecord>
        get() = readRidesCached()
        set(value) = saveRidesAsync(value)

    var runs: MutableList<RunRecord>
        get() = loadRuns()
        set(value) = saveRuns(value)

    var alertMph: Double
        get() = prefs.getString("sa_alert", "")?.toDoubleOrNull() ?: 0.0
        set(value) = prefs.edit().putString("sa_alert", if (value > 0) value.toString() else "").apply()

    private fun readRidesCached(): MutableList<RideRecord> {
        synchronized(lock) {
            val cached = cachedRides
            if (cached != null) return cached.toMutableList()
        }
        // Cache empty: first read this process — load from disk (slow
        // parse, done outside the lock) and fill the cache.
        val loaded = loadRides()
        synchronized(lock) {
            // A setter may have landed while we were reading disk — the
            // cache wins: it is always newer than what disk held.
            val cached = cachedRides
            if (cached != null) return cached.toMutableList()
            cachedRides = loaded.toMutableList()
            return loaded
        }
    }

    private fun saveRidesAsync(value: List<RideRecord>) {
        // Snapshot NOW, on the calling thread: the caller's list may be a
        // subList view or get mutated after we return.
        val snapshot = value.toList()
        synchronized(lock) { cachedRides = snapshot.toMutableList() }
        diskWrite.execute {
            try {
                val arr = JSONArray()
                snapshot.forEach { arr.put(it.toJson()) }
                prefs.edit().putString("sa_sessions", arr.toString()).commit()
            } catch (_: Exception) {
                // A bad record must never kill the writer thread — the
                // next queued save still runs. The in-memory cache (and
                // the Logs screen) already has the ride.
            }
        }
    }

    private fun loadRides(): MutableList<RideRecord> {
        val out = mutableListOf<RideRecord>()
        try {
            val arr = JSONArray(prefs.getString("sa_sessions", "[]") ?: "[]")
            // Skip a corrupt entry instead of aborting the whole load —
            // one bad row used to hide every ride after it.
            for (i in 0 until arr.length()) {
                try { out += RideRecord.fromJson(arr.getJSONObject(i)) } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun loadRuns(): MutableList<RunRecord> {
        val out = mutableListOf<RunRecord>()
        try {
            val arr = JSONArray(prefs.getString("sa_v2_hist", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                try { out += RunRecord.fromJson(arr.getJSONObject(i)) } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveRuns(list: List<RunRecord>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("sa_v2_hist", arr.toString()).commit()
    }

    companion object {
        private val lock = Any()
        private var cachedRides: MutableList<RideRecord>? = null

        /** One writer thread for the whole process: saves land in order,
         *  one at a time, and can never interleave. Lives as long as the
         *  process does — one thread, no per-activity lifecycle to manage. */
        private val diskWrite = Executors.newSingleThreadExecutor()

        /**
         * Test-only: wait until every queued disk write has landed.
         * Returns false if the wait timed out (writes may still be queued).
         */
        internal fun awaitDiskIdle(timeoutMs: Long = 5000L): Boolean {
            return try {
                diskWrite.submit { }.get(timeoutMs, TimeUnit.MILLISECONDS)
                true
            } catch (_: Exception) {
                false
            }
        }

        /**
         * Test-only: drain the write queue, then drop the in-memory ride
         * cache. The next read loads from disk exactly like a fresh
         * process (a restart-load).
         */
        internal fun resetForTest() {
            awaitDiskIdle()
            synchronized(lock) { cachedRides = null }
        }
    }
}
