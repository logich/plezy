package com.edde746.plezy.downloads

import com.edde746.plezy.downloads.BackgroundSyncRunner.Companion.BACKGROUND_READY_TIMEOUT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The background run of the sync rules over fakes, in virtual time. Rule behaviour is [SyncRuleExecutorTest]'s. */
class BackgroundSyncRunnerTest {
    /** The runner's dependencies; each step it takes lands in [events]. */
    private class Fakes(private val scope: TestScope) {
        var enabled = true
        var initialized = CompletableDeferred(Unit)
        val profilesRead = MutableStateFlow(true)
        var profileId: String? = "profile"
        var rules = true
        val serverOnline = MutableStateFlow(true)
        var storageStopped = false
        var runningPass: CompletableDeferred<Unit>? = null
        var queuedByPass = 0
        var onPass: () -> Unit = {}
        val queue = MutableStateFlow(TaskQueueState())
        val queueBusy = MutableStateFlow(false)
        val records = mutableListOf<BackgroundSyncRecord>()
        val events = mutableListOf<String>()
        var now = 1_790_000_000_000L

        val runner = BackgroundSyncRunner(
            enabled = { enabled },
            ensureInitialized = { initialized.await() },
            profilesRead = profilesRead,
            activeProfileId = { profileId },
            hasEnabledRules = { rules },
            retryUnreachable = { events += "retryUnreachable" },
            serverOnline = serverOnline,
            storageStopped = { storageStopped },
            awaitRunningPass = {
                events += "awaitRunningPass"
                runningPass?.await()
            },
            runPass = {
                events += "pass"
                onPass()
                queuedByPass
            },
            queue = queue,
            queueBusy = queueBusy,
            record = { records += it },
            clock = { now },
        )

        /** The budget as the root session starts it: now. */
        fun readyBy() = scope.testScheduler.timeSource.markNow() + BACKGROUND_READY_TIMEOUT

        suspend fun run() = runner.run(readyBy())

        fun start() = scope.async { runner.run(readyBy()) }
    }

    @Test
    fun disabledSettingReturnsDisabledWithoutRunningAPass() = runTest {
        val f = Fakes(this).apply { enabled = false }
        assertEquals(BackgroundSyncOutcome.Disabled, f.run())
        assertEquals(emptyList(), f.events)
    }

    @Test
    fun noActiveProfileReturnsNotSignedIn() = runTest {
        val f = Fakes(this).apply { profileId = null }
        assertEquals(BackgroundSyncOutcome.NotSignedIn, f.run())
        assertFalse("pass" in f.events)
    }

    @Test
    fun rulesAreCheckedOnlyAfterTheControllerIsInitialized() = runTest {
        val f = Fakes(this).apply {
            initialized = CompletableDeferred()
            rules = false
            profilesRead.value = false
        }
        val run = f.start()
        advanceTimeBy(5.seconds)
        f.rules = true
        f.initialized.complete(Unit)
        runCurrent()
        assertFalse(run.isCompleted, "the profiles aren't read yet")
        f.profilesRead.value = true

        assertIs<BackgroundSyncOutcome.Completed>(run.await())
        assertEquals(listOf("retryUnreachable", "awaitRunningPass", "pass"), f.events)
    }

    @Test
    fun noEnabledRulesReturnsNoRules() = runTest {
        val f = Fakes(this).apply { rules = false }
        assertEquals(BackgroundSyncOutcome.NoRules, f.run())
        assertFalse("pass" in f.events)
    }

    @Test
    fun waitsForAServerThenRunsOneForcedPass() = runTest {
        val f = Fakes(this)
        f.serverOnline.value = false
        val run = f.start()
        advanceTimeBy(30.seconds)
        assertFalse("pass" in f.events)

        f.serverOnline.value = true
        assertEquals(BackgroundSyncOutcome.Completed(queued = 0, finished = 0, remaining = 0), run.await())
        assertEquals(1, f.events.count { it == "pass" })
    }

    @Test
    fun noServerWithinTheBudgetReturnsOffline() = runTest {
        val f = Fakes(this).apply { initialized = CompletableDeferred() }
        f.serverOnline.value = false
        val readyBy = f.readyBy()
        // The app took 20 s of the budget before the runner; the controller 25 s more.
        advanceTimeBy(20.seconds)
        val run = async { f.runner.run(readyBy) }
        advanceTimeBy(25.seconds)
        f.initialized.complete(Unit)

        assertEquals(BackgroundSyncOutcome.Offline, run.await())
        assertEquals(BACKGROUND_READY_TIMEOUT.inWholeMilliseconds, currentTime, "one budget for the session, the controller and a server")
        assertFalse("pass" in f.events)
    }

    @Test
    fun aControllerNotReadyWithinTheBudgetReturnsNotReady() = runTest {
        val f = Fakes(this).apply { initialized = CompletableDeferred() }
        assertEquals(BackgroundSyncOutcome.NotReady, f.run())
        assertEquals(BACKGROUND_READY_TIMEOUT.inWholeMilliseconds, currentTime)
    }

    @Test
    fun storageStopReturnsStorageStopped() = runTest {
        val f = Fakes(this).apply { storageStopped = true }
        assertEquals(BackgroundSyncOutcome.StorageStopped, f.run())
        assertFalse("pass" in f.events)
    }

    @Test
    fun unreachableTasksAreRetriedAtTheStart() = runTest {
        val f = Fakes(this)
        f.serverOnline.value = false
        val run = f.start()
        runCurrent()
        assertEquals(listOf("retryUnreachable"), f.events, "before the wait for a server")
        f.serverOnline.value = true
        run.await()
        assertEquals("retryUnreachable", f.events.first())
    }

    @Test
    fun runningPassIsAwaitedThenAForcedPassRuns() = runTest {
        val f = Fakes(this).apply { runningPass = CompletableDeferred() }
        val run = f.start()
        runCurrent()
        assertEquals(listOf("retryUnreachable", "awaitRunningPass"), f.events)

        f.runningPass!!.complete(Unit)
        assertIs<BackgroundSyncOutcome.Completed>(run.await())
        assertEquals(listOf("retryUnreachable", "awaitRunningPass", "pass"), f.events)
    }

    @Test
    fun drainWaitsUntilNothingCanRunAndReportsCounts() = runTest {
        val f = Fakes(this).apply {
            queue.value = TaskQueueState(completed = 4)
            queuedByPass = 3
            // The pass queued: the manager's hand-off is under way, the downloader not told yet.
            onPass = { queueBusy.value = true }
        }
        val run = f.start()
        runCurrent()
        assertFalse(run.isCompleted, "the gap between the pass and the hand-off")

        f.queue.value = TaskQueueState(canRunNow = true, unfinished = 3, completed = 4)
        f.queueBusy.value = false
        advanceTimeBy(10.seconds)
        assertFalse(run.isCompleted, "a transfer runs")

        f.queue.value = TaskQueueState(canRunNow = true, unfinished = 1, completed = 6)
        runCurrent()
        assertFalse(run.isCompleted)

        f.queue.value = TaskQueueState(canRunNow = false, unfinished = 0, completed = 7)
        assertEquals(BackgroundSyncOutcome.Completed(queued = 3, finished = 3, remaining = 0), run.await())
    }

    @Test
    fun drainEndsWhenOnlyWifiOnlyTasksRemainOnCellular() = runTest {
        val f = Fakes(this).apply {
            queuedByPass = 2
            onPass = { queue.value = TaskQueueState(canRunNow = false, unfinished = 2) }
        }
        val outcome = f.run()
        assertEquals(BackgroundSyncOutcome.Completed(queued = 2, finished = 0, remaining = 2), outcome)
        assertTrue(outcome.workRemains, "the next run comes soon")
        assertTrue(outcome.succeeded)
    }

    @Test
    fun cancellationRecordsExpiredAndLeavesDownloadsQueued() = runTest {
        val f = Fakes(this).apply {
            queuedByPass = 2
            onPass = { queue.value = TaskQueueState(canRunNow = true, unfinished = 2) }
        }
        val run = f.start()
        advanceTimeBy(5.seconds)
        run.cancel()
        runCurrent()

        assertTrue(run.isCancelled)
        assertEquals("expired", f.records.single().outcome)
        assertEquals(TaskQueueState(canRunNow = true, unfinished = 2), f.queue.value, "the downloads go on")
        assertTrue(runCatching { run.await() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun eachOutcomeIsRecordedWithTimeAndCounts() = runTest {
        val f = Fakes(this).apply {
            queuedByPass = 2
            onPass = { queue.value = TaskQueueState(canRunNow = false, unfinished = 1, completed = 1) }
        }
        f.run()
        f.now += 1_000
        f.rules = false
        f.run()
        f.now += 1_000
        f.enabled = false
        f.run()

        assertEquals(
            listOf(
                BackgroundSyncRecord(at = 1_790_000_000_000L, outcome = "completed", queued = 2, finished = 1, remaining = 1),
                BackgroundSyncRecord(at = 1_790_000_001_000L, outcome = "no_rules"),
                BackgroundSyncRecord(at = 1_790_000_002_000L, outcome = "disabled"),
            ),
            f.records,
        )
    }

    @Test
    fun aFailingRecordDoesNotChangeTheOutcome() = runTest {
        val f = Fakes(this)
        val runner = BackgroundSyncRunner(
            enabled = { false }, ensureInitialized = {}, profilesRead = f.profilesRead, activeProfileId = { null },
            hasEnabledRules = { false }, retryUnreachable = {}, serverOnline = f.serverOnline, storageStopped = { false },
            awaitRunningPass = {}, runPass = { 0 }, queue = f.queue, queueBusy = f.queueBusy,
            record = {
                delay(1)
                error("disk full")
            },
            clock = { 0 },
        )
        assertEquals(BackgroundSyncOutcome.Disabled, runner.run(f.readyBy()))
    }
}
