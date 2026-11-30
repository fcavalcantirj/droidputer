package com.droidputter.catalog

import android.util.Log
import com.droidputter.core.catalog.BuildProxy
import com.droidputter.core.catalog.BuildStatus
import com.droidputter.core.catalog.CatalogEntry
import com.droidputter.telemetry.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the UI knows about the one build request in flight (or the last one finished); null = none.
 * [message] is the human line ("queued", "building… (run 1, 1:23 elapsed)", "ready", an error);
 * [status] is the last GET answer so the panel can tick the elapsed time between polls.
 */
data class BuildRequestState(
    val slug: String,
    val displayName: String,
    val startedAtMillis: Long,
    /** The PlatformIO env asked for: BuildProxy.ENV (Cardputer ADV) or ENV_VIRTUAL (bare ESP32-S3). */
    val env: String = BuildProxy.ENV,
    val message: String,
    val requestId: String? = null,
    val status: BuildStatus? = null,
    val runUrl: String? = null,
    /** Terminal: ready, failed, unknown, an error, or the user left the catalog. */
    val done: Boolean = false,
    val failed: Boolean = false,
    /** The catalog entry saved on ready, so the detail can jump to it. */
    val readyEntry: CatalogEntry? = null,
    /** A refused build's working alternative: the LauncherHub prebuilt of the same repo (no phone mirror). */
    val prebuilt: CatalogEntry? = null,
) {
    val inFlight: Boolean get() = !done
}

/**
 * The "Build mirror version" flow: POST the request, then poll the status every [BuildProxy.POLL_INTERVAL_MS]
 * until the proxy says ready / failed / unknown (or [MAX_POLL_MS] pass), saving a ready build into
 * [MyBuildsRepository]. One request at a time; polling stops when the catalog screen closes ([cancel]) --
 * the proxy keeps building, and asking again for the same repo comes back `cached` at once. Glue only: the
 * shapes, the slug rules and the status text are :core's [BuildProxy].
 */
class BuildFlow(
    private val scope: CoroutineScope,
    private val client: BuildProxyClient,
    private val myBuilds: MyBuildsRepository,
    private val onState: (BuildRequestState?) -> Unit,
    private val onReady: (CatalogEntry) -> Unit,
    /** The LauncherHub prebuilt of a repo slug, if the feed has one (LauncherHub.matchRepo over the loaded feed). */
    private val findPrebuilt: (String) -> CatalogEntry? = { null },
) {
    private var job: Job? = null
    private var last: BuildRequestState? = null

    val inFlight: Boolean get() = job?.isActive == true

    /** Starts a request for [slug]; ignored while another one is in flight. */
    fun start(slug: String, displayName: String, license: String, description: String, ref: String? = null, env: String = BuildProxy.ENV) {
        if (inFlight) return
        val t0 = System.currentTimeMillis()
        publish(BuildRequestState(slug, displayName, t0, env = env, message = "asking the build proxy…"))
        job = scope.launch {
            try {
                val accepted = client.requestBuild(slug, ref, displayName, env = env)
                Log.d(TAG, "build $slug env=$env accepted: request ${accepted.requestId} cached=${accepted.cached} run=${accepted.runId} env=${accepted.env}")
                Telemetry.capture("build_requested", mapOf("repo" to slug, "env" to env, "cached" to accepted.cached))
                val finished = { result: String, st: BuildStatus? ->
                    Telemetry.capture("build_finished", mapOf(
                        "repo" to slug, "env" to env, "result" to result, "cached" to accepted.cached,
                        "failure_class" to st?.failureClass, "seconds" to (System.currentTimeMillis() - t0) / 1000,
                    ))
                }
                update { copy(requestId = accepted.requestId, message = if (accepted.cached) "the proxy already has this build, fetching its parts" else "queued") }
                var consecutiveFailures = 0
                while (true) {
                    val status = try {
                        client.status(accepted.requestId).also { consecutiveFailures = 0 }
                    } catch (e: BuildProxyClient.ProxyException) {
                        // One lost poll must not lose the build; three in a row is the proxy being gone.
                        if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) throw e
                        update { copy(message = "${e.message} (retrying)") }
                        delay(BuildProxy.POLL_INTERVAL_MS)
                        continue
                    }
                    val elapsed = System.currentTimeMillis() - t0
                    if (status.ready) {
                        // The env of record: the proxy's answer when it names one (v1.1), else what was asked for.
                        val entry = BuildProxy.toCatalogEntry(status, slug, displayName, license, description, shimCommit = status.shimCommit ?: accepted.shimCommit, env = status.env ?: accepted.env ?: env)
                        myBuilds.add(entry)
                        update { copy(status = status, runUrl = status.runUrl, done = true, readyEntry = entry, message = "Ready: flash it from the Droidputer builds tab") }
                        onReady(entry)
                        finished("ready", status)
                        return@launch
                    }
                    update { copy(status = status, runUrl = status.runUrl, message = BuildProxy.statusLine(status, elapsed), done = status.terminal, failed = status.terminal) }
                    if (status.terminal) {
                        finished(status.status, status)
                        // Refused on purpose, or a deterministic failure (the proxy sets failure_class only for those; it
                        // replays them from cache for 24 h): hand over the prebuilt that does run. 2026-11-30: 66 % of build
                        // results users saw were failures, mostly retries of 4 repos that fail every time.
                        if (status.failureClass in REFUSALS || status.failureClass in DETERMINISTIC) findPrebuilt(slug)?.let { p ->
                            update { copy(prebuilt = p) }
                            Telemetry.capture("prebuilt_offered", mapOf("repo" to slug, "failure_class" to status.failureClass, "prebuilt" to p.name))
                        }
                        return@launch
                    }
                    if (elapsed > MAX_POLL_MS) {
                        finished("timeout", status)
                        update { copy(done = true, failed = true, message = "gave up after ${BuildProxy.formatElapsed(elapsed)}: still ${status.status}; build again later (a finished build comes back cached)") }
                        return@launch
                    }
                    delay(BuildProxy.POLL_INTERVAL_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "build flow $slug failed: ${e.message}")
                Telemetry.capture("build_finished", mapOf("repo" to slug, "env" to env, "result" to "error", "error" to e.message?.take(160)))
                update { copy(done = true, failed = true, message = e.message ?: e.toString()) }
            }
        }
    }

    /** Stop polling (leaving the catalog); the request itself keeps running on the proxy. */
    fun cancel() {
        if (!inFlight) return
        job?.cancel()
        job = null
        update { copy(done = true, message = "stopped watching; the proxy keeps building -- ask again later and a finished build comes back at once") }
    }

    private fun update(change: BuildRequestState.() -> BuildRequestState) {
        last?.let { publish(it.change()) }
    }

    private fun publish(state: BuildRequestState) {
        last = state
        onState(state)
    }

    private companion object {
        const val TAG = "Droidputter"
        /** Proxy failure classes that mean "never a shim build" (tools/overlay.py preflight), not a broken build. */
        val REFUSALS = setOf("unsupported-graphics", "not-arduino", "library-repo")
        /** Build failures that repeat on every try (proxy/lib/artifact.js DETERMINISTIC_FAILURES, minus the refusals). */
        val DETERMINISTIC = setOf(
            "no-cardputer-env", "src-dir-missing", "dram-overflow", "flash-too-big", "missing-header", "link-error", "compile-error",
        )
        // A GitHub runner queue can stall, so the wait is bounded -- but above the slowest healthy build: Ultimate-Remote
        // takes 17-23 min in CI (22:47 on 2026-10-10), so a 20 min wait gave up on a build that then succeeded.
        const val MAX_POLL_MS = 30L * 60 * 1000
        const val MAX_CONSECUTIVE_FAILURES = 3
    }
}
