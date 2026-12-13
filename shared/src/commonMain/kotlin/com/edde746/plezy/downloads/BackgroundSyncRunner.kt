package com.edde746.plezy.downloads

import com.edde746.plezy.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

/** How a background sync run ([BackgroundSyncRunner]) ended. */
sealed interface BackgroundSyncOutcome {
    /** The name kept in the last run's record ([BackgroundSyncRecord.outcome]) and logged. */
    val name: String

    /** The run did what it could: the background task reports success. */
    val succeeded: Boolean get() = false

    /** Work was left: the next run should come soon rather than the next night. */
    val workRemains: Boolean get() = false

    /** The setting is off, or the device has no downloads. */
    data object Disabled : BackgroundSyncOutcome {
        override val name = "disabled"
        override val succeeded = true
    }

    /** The app wasn't built within the budget, or its start failed: nothing ran. */
    data object NotReady : BackgroundSyncOutcome {
        override val name = "not_ready"
        override val workRemains = true
    }

    /** No profile is active. */
    data object NotSignedIn : BackgroundSyncOutcome {
        override val name = "not_signed_in"
        override val succeeded = true
    }

    /** The active profile has no sync rule that runs. */
    data object NoRules : BackgroundSyncOutcome {
        override val name = "no_rules"
        override val succeeded = true
    }

    /** No server came online within the budget. */
    data object Offline : BackgroundSyncOutcome {
        override val name = "offline"
        override val workRemains = true
    }

    /** Downloads are stopped for storage: a pass would queue nothing. */
    data object StorageStopped : BackgroundSyncOutcome {
        override val name = "storage_stopped"
    }

    /** The system ended the run: the transfer under way goes on in the background session, keeping its bytes. */
    data object Expired : BackgroundSyncOutcome {
        override val name = "expired"
        override val workRemains = true
    }

    /**
     * The pass ran and the queue drained as far as it can now: the pass queued [queued] downloads, [finished] transfers
     * completed during the run, and [remaining] are left (waiting for their server or for Wi-Fi).
     */
    data class Completed(val queued: Int, val finished: Int, val remaining: Int) : BackgroundSyncOutcome {
        override val name get() = "completed"
        override val succeeded get() = true
        override val workRemains get() = remaining > 0
    }
}

/** The last background sync run, kept on this device ([com.edde746.plezy.settings.AppSettings.backgroundSyncLastRun]). */
@Serializable
data class BackgroundSyncRecord(
    /** When the run ended, in epoch milliseconds. */
    val at: Long,
    /** [BackgroundSyncOutcome.name]. */
    val outcome: String,
    val queued: Int = 0,
    val finished: Int = 0,
    val remaining: Int = 0,
) {
    companion object {
        fun of(outcome: BackgroundSyncOutcome, at: Long): BackgroundSyncRecord = when (outcome) {
            is BackgroundSyncOutcome.Completed -> BackgroundSyncRecord(at, outcome.name, outcome.queued, outcome.finished, outcome.remaining)
            else -> BackgroundSyncRecord(at, outcome.name)
        }
    }
}

/**
 * One background run of the sync rules (iOS's `BGProcessingTask`), with the app's screens possibly absent:
 *
 * 1. Nothing when the setting is off ([BackgroundSyncOutcome.Disabled]).
 * 2. Within the budget ([run]'s `readyBy`, shared with the wait for the app before it): the controller's start, which
 *    loads the rules, and the profiles' read; then [BackgroundSyncOutcome.NotSignedIn] without an active profile and
 *    [BackgroundSyncOutcome.NoRules] without a rule that runs.
 * 3. The downloads waiting for their server try again: only the app's return to the foreground does it otherwise.
 * 4. Within what is left of the budget, a server online, else [BackgroundSyncOutcome.Offline].
 * 5. [BackgroundSyncOutcome.StorageStopped] while downloads are stopped for storage.
 * 6. The pass running now, if any, ends first (a pass asked for meanwhile would be dropped); then a forced pass.
 * 7. The queue drains until nothing can run now: no hand-off to the downloader under way, nothing running or waiting
 *    to retry, nothing enqueued that could start. Downloads waiting for their server or for Wi-Fi count as remaining.
 *
 * A cancelled run (the system's expiry) records [BackgroundSyncOutcome.Expired] and rethrows; downloads are never
 * cancelled. Every outcome is recorded ([record]) and logged.
 *
 * Runs on the main thread, as the controller does.
 */
class BackgroundSyncRunner(
    private val enabled: suspend () -> Boolean,
    private val ensureInitialized: suspend () -> Unit,
    /** True once the profiles were read: [activeProfileId] is settled then. */
    private val profilesRead: StateFlow<Boolean>,
    private val activeProfileId: () -> String?,
    private val hasEnabledRules: () -> Boolean,
    private val retryUnreachable: suspend () -> Unit,
    private val serverOnline: StateFlow<Boolean>,
    private val storageStopped: () -> Boolean,
    private val awaitRunningPass: suspend () -> Unit,
    /** A forced pass: auto-removal and every rule. Returns how many downloads it queued. */
    private val runPass: suspend () -> Int,
    private val queue: StateFlow<TaskQueueState>,
    private val queueBusy: StateFlow<Boolean>,
    private val record: suspend (BackgroundSyncRecord) -> Unit,
    /** Epoch milliseconds, for the record. */
    private val clock: () -> Long,
) {
    /** Runs once; [readyBy] ends the budget for the app, the controller, the profiles and a server. */
    suspend fun run(readyBy: TimeMark): BackgroundSyncOutcome {
        val outcome = try {
            steps(readyBy)
        } catch (e: CancellationException) {
            finish(BackgroundSyncOutcome.Expired)
            throw e
        }
        return finish(outcome)
    }

    private suspend fun steps(readyBy: TimeMark): BackgroundSyncOutcome {
        if (!enabled()) return BackgroundSyncOutcome.Disabled
        val completedAtStart = queue.value.completed
        withinBudget(readyBy) {
            ensureInitialized()
            profilesRead.first { it }
        } ?: return BackgroundSyncOutcome.NotReady
        if (activeProfileId().isNullOrEmpty()) return BackgroundSyncOutcome.NotSignedIn
        if (!hasEnabledRules()) return BackgroundSyncOutcome.NoRules
        retryUnreachable()
        withinBudget(readyBy) { serverOnline.first { it } } ?: return BackgroundSyncOutcome.Offline
        if (storageStopped()) return BackgroundSyncOutcome.StorageStopped
        awaitRunningPass()
        // No suspension between the wait and the pass: a pass started in between would drop this one.
        val queued = runPass()
        // The pass's hand-off to the downloader counts in queueBusy from the moment it queued.
        combine(queue, queueBusy) { state, busy -> !busy && !state.canRunNow }.first { it }
        val state = queue.value
        return BackgroundSyncOutcome.Completed(queued, finished = state.completed - completedAtStart, remaining = state.unfinished)
    }

    /** [block]'s value, or null once [readyBy] passed. */
    private suspend fun <T : Any> withinBudget(readyBy: TimeMark, block: suspend () -> T): T? {
        val left = -readyBy.elapsedNow()
        return if (left <= Duration.ZERO) null else withTimeoutOrNull(left) { block() }
    }

    private suspend fun finish(outcome: BackgroundSyncOutcome): BackgroundSyncOutcome {
        Log.i(TAG) { "run ended: $outcome" }
        withContext(NonCancellable) {
            try {
                record(BackgroundSyncRecord.of(outcome, clock()))
            } catch (e: Exception) {
                Log.w(TAG, e) { "recording the run failed (${e::class.simpleName})" }
            }
        }
        return outcome
    }

    companion object {
        const val TAG = "BackgroundSync"

        /** How long a run waits for the app, the controller, the profiles and a server, from when it was asked for. */
        val BACKGROUND_READY_TIMEOUT: Duration = 60.seconds
    }
}
