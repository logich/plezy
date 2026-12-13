package com.edde746.plezy.downloads

import com.edde746.plezy.backend.DownloadArtworkSpec
import com.edde746.plezy.backend.FakeMediaBackend
import com.edde746.plezy.data.downloads.DownloadedMediaStatus.QUEUED
import com.edde746.plezy.data.downloads.SyncRuleTarget
import com.edde746.plezy.model.CollectionMembership
import com.edde746.plezy.model.MediaItem
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.model.ServerId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.TimeSource

/** The background run over the real controller, executor and manager: it queues what the rules ask for, once. */
class BackgroundSyncRunnerControllerTest {
    private var harness: ControllerHarness? = null
    private val downloader = FakeNativeDownloader()
    private var queueRuns = 0

    @AfterTest
    fun close() {
        harness?.close()
    }

    /** A server whose show holds [episodes], none watched. */
    private class ShowBackend(val episodes: List<MediaItem>) : FakeMediaBackend("srv") {
        init {
            playableDescendants = { episodes }
            items = { null }
        }

        override suspend fun stampLibrary(item: MediaItem): MediaItem = item

        override fun resolveDownloadArtwork(item: MediaItem) = emptyList<DownloadArtworkSpec>()

        override suspend fun fetchCollectionMemberships(itemIds: Set<String>) = emptyList<CollectionMembership>()
    }

    private fun episode(index: Int) = testMediaItem("ep-$index", MediaKind.EPISODE, "srv", title = "Episode $index", parentIndex = 1, index = index)

    @Test
    fun aKeepTwoUnwatchedShowRuleQueuesExactlyTwoInOneRun() = runTest {
        val episodes = (1..3).map(::episode)
        val client = ShowBackend(episodes)
        val dms = DmsHarness.create()
        client.cacheHandle = dms.plexCache
        val h = ControllerHarness(dms, downloader, managerOf = { servers ->
            dms.manager(clientResolver = { id, _ -> servers.client(id) }, downloader = downloader, queueProcessorOverride = { queueRuns++ })
        })
        harness = h
        h.controller.ensureInitialized()
        h.servers.register(client)
        h.controller.createSyncRule(ServerId("srv"), "show-1", SyncRuleTarget.SHOW, 2)

        val runner = BackgroundSyncRunner(
            enabled = { true },
            ensureInitialized = h.controller::ensureInitialized,
            profilesRead = MutableStateFlow(true),
            activeProfileId = { "test-profile" },
            hasEnabledRules = { h.controller.hasEnabledSyncRules },
            retryUnreachable = {},
            serverOnline = MutableStateFlow(true),
            storageStopped = { h.controller.downloadsStoppedForStorage },
            awaitRunningPass = h.controller::awaitRunningPass,
            runPass = { h.controller.autoDeleteAndSync(force = true) },
            queue = MutableStateFlow(TaskQueueState()),
            queueBusy = h.manager.queueBusy,
            record = {},
            clock = { 0 },
        )
        val outcome = runner.run(TimeSource.Monotonic.markNow() + BackgroundSyncRunner.BACKGROUND_READY_TIMEOUT)

        assertEquals(BackgroundSyncOutcome.Completed(queued = 2, finished = 0, remaining = 0), outcome)
        assertEquals(listOf(QUEUED.code, QUEUED.code, null), episodes.map { dms.library.getDownloadedMedia(it.globalKey)?.status })
        assertEquals(2, queueRuns, "each queued episode handed the queue on")
    }
}
