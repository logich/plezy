# Plezy iOS background sync trigger: implementation spec

> Spec branch only: this orphan branch holds the spec and is never merged. Exported 13 Dec 2026 from the Claude doc (https://claude.ai/artifact/H1Z1KEz9iGuh7UyKR8bBrE), then revised the same day after step 1 had been read against the code. This file is now the master copy; the Claude doc does not have the step 1 revisions.

Dec 13, 2026 · @Logan Browne

## Summary

Add an iOS background task to Plezy 3.x so sync rules run while the app is closed, typically overnight on Wi-Fi and power. The phone then holds the latest "Keep N unwatched" episodes and synced playlists without the user opening the app.

- **Problem:** rule passes only start from the running app: joining Wi-Fi, a watch event, a watch-state refresh, or adding to a list. iOS suspends the app, so rules go stale between launches. Transfers already continue in the background through a background `URLSession`, but the next queued transfer does not reliably start without the app running (see Step 1 findings).
- **Goal:** schedule a `BGProcessingTask` that requires network and external power. When iOS runs it, call the shared core's existing full pass (auto-remove watched, then every rule), keep the app awake while the download queue drains, then schedule the next run.
- **Scope:** the iPhone and iPad app, a user setting to turn it off, tests, and the docs an upstream pull request needs.
- **Non-goals:** Android, tvOS and the native Mac app; any change to rule semantics or download quality; a manual "Sync now" button (listed as a possible follow-up).

## Codebase context

The rule logic already lives in the shared Kotlin core, so the feature is a thin iOS trigger plus a small shared entry point and three small hooks into existing classes. Paths below are from the fork's `kmp-rewrite` at `449924bf` (13 Dec 2026). Tag `3.0.0-beta.8` (`13f06fe`) is on the beta line, not in `kmp-rewrite`'s history; the files below differ between the two only by 2 lines in `AppGraph.kt`. `shared/...` stands for `shared/src/commonMain/kotlin/com/edde746/plezy/...`.

| File | What it does today | Change |
| --- | --- | --- |
| `shared/.../downloads/SyncRuleExecutor.kt` | Evaluates rules. Show and season rules keep N unwatched episodes; list rules mirror the list. Unforced passes have a 30 min (Wi-Fi) or 3 h (cellular) cooldown. Offline servers are skipped. | None |
| `shared/.../downloads/DownloadsController.kt` | `autoDeleteAndSync(targetKeys, force)` runs auto-remove, then the rules. Passes run one at a time, but a full-pass request made while a pass runs **returns at once and is dropped**; only target keys are kept for later. Rules load during initialisation (`ensureInitialized()`). `runSyncRules` returns an empty list, without saying why, while downloads are stopped for storage (`queueBlockedByStorageFailure`) or rules are being cleaned up. `downloadActivitySnapshot()` counts downloading items only, not queued ones. | Let a caller wait for the running pass (expose the existing `autoDeleteRun` deferred) |
| `shared/.../downloads/TaskDownloader.kt` | Runs one transfer at a time (`MAX_RUNNING = 1`). `updateActive()` already works out whether anything is pending: enqueued, running or waiting to retry, leaving out tasks whose server did not answer (`unreachable`). Those are only retried by `retryUnreachable()`, which today runs when the app comes to the foreground. | Expose a "can anything run now" state as a `StateFlow` next to `updateActive()` |
| `shared/.../downloads/DownloadManagerService.kt` | Holds the database download queue. `processQueue` (`isProcessingQueue`) hands queued rows to the downloader; a rule pass starts it with `scope.launch`, so it runs after the pass returns. | Expose whether queue processing is in progress, if the downloader state is not enough (decide in step 3) |
| `shared/.../app/RootSession.kt` | Starts itself in its `init`, with no view involved: opens the database, then builds `AppSession` (`app`, null until then), then binds the active profile. | Add a thin `runBackgroundSync()` that waits for `app`, then delegates |
| `shared/.../app/AppDownloads.kt` | Builds the controller and wires today's triggers: connectivity, watch-state refresh, servers coming online. Holds the `TaskDownloader`. | Add the background entry point |
| `shared/.../app/AppSession.kt` | Holds `downloads: AppDownloads?` (null on Apple TV) and `servers: AppServers`. | Read only |
| `shared/.../settings/AppSettings.kt` | Device settings, e.g. `bool("auto_remove_watched_downloads", false, E)`, and the full list of settings that names `autoRemoveWatchedDownloads` (about line 539). | Add a setting, in both places |
| `shared/.../presentation/settings/HubPage.kt` | `downloadRows` builds the Downloads settings rows, gated by `facts.ios` and `facts.macos`. | Add an iOS-only toggle |
| `shared/i18n/en.i18n.json` | Base strings; Swift reads them as `T.shared.<group>.<key>`. | Add 2 strings |
| `apple/Plezy/Shared/PlezyApp.swift` | SwiftUI `App`; `launch` is a `@State AppLaunch()` created when the process starts. The iOS `AppDelegate` forwards `handleEventsForBackgroundURLSession` to the transport. | Register the task at launch |
| `apple/Plezy/Shared/App/AppLaunch.swift` | Composition root. Its `init` starts the shared core off the main thread (`Task { await start() }`). Its `.product` phase is set once the core's object graph is built, **before** the database opens and before `AppSession` exists. | Expose the root session to the handler |
| `apple/Plezy/Shared/App/BackgroundTransport.swift` | Background `URLSession` (any-network and Wi-Fi-only sessions). Survives suspension and relaunches the app when transfers finish. `urlSessionDidFinishEvents` hands control back to iOS as soon as the finished transfer is recorded. | None |
| `apple/Plezy/Shared/Info.plist` | Preprocessed plist (`#if PLEZY_IOS`). `UIBackgroundModes` holds only `audio`. | Add `processing` and the task identifier |
| `apple/project.yml` | XcodeGen spec: iOS 17.0 target, Swift 6.0, UI-test targets only (no Swift unit-test target). | None expected |
| `apple/PlezyUITests/` | XCUITest suites that start the app with `launchDev(arguments:)` and `--dev-*` options. | Add one suite |
| `dev/src/commonMain/.../app/DevLaunch.kt` | Debug launch options, including `--dev-setting`, `--dev-download` and `--dev-failing-sync-rule`. | Add `--dev-background-sync` |

**Branches and tooling**

- `kmp-rewrite` is the active 3.x development branch. `kmp-beta` carries the beta tags and is synced from it. `main` is the 2.x Flutter app.
- Commits follow Conventional Commits with a scope, e.g. `feat(tvos): ...` and `fix(tvos): ...`.
- Swift imports the shared framework as `PlezyKit`. SKIE exposes Kotlin `suspend` functions to Swift as `async` functions.
- The shared core runs on the main thread: `TaskDownloader`'s and the controller's scopes use the main dispatcher.
- Shared tests use `kotlin.test` and `kotlinx-coroutines-test` (`runTest`), with fakes such as `TestClock`, `testData(clock)`, `FakeMediaBackend` and `DownloadsControllerTestKit`.
- The Gradle build needs JDK 27 and 25 (toolchains fetched through `api.foojay.io` when not installed) and the Android Gradle plugin from Google's Maven repository (`dl.google.com`), even with `PLEZY_ANDROID=false`.

## Step 1 findings (13 Dec 2026)

Read in a cloud session against `kmp-rewrite` at `449924bf`.

**Baseline.** Not run. The JVM build stopped while configuring because the session's network blocks `dl.google.com` and `api.foojay.io`, and only JDK 21 is installed. With no Mac, these were also not run: the Debug builds of `Plezy-iOS`, `Plezy-tvOS` and `Plezy-macOS`, `:shared:iosSimulatorArm64Test`, `:shared:tvosSimulatorArm64Test`, `:dev:iosSimulatorArm64Test`, XcodeGen and the UI tests. Run the baseline on a Mac before step 2's check, or allow those two hosts in the cloud session for the JVM part.

**(a) How the core can tell the downloader is idle.** `downloadActivitySnapshot()` is not enough: it counts downloading items only. Work waits in two places: the download manager's database queue, which `processQueue` hands to the downloader after a pass returns, and the downloader's own tasks. `TaskDownloader.updateActive()` already computes the right "pending" set. The runner should wait on a downloader state built there, plus the manager's queue processing. Two edge cases set the drain's end (see The run): tasks that the network does not allow, such as Wi-Fi-only tasks on cellular, never start; and tasks whose server did not answer are not pending.

**(b) Does a background relaunch start the next queued transfer?** Not reliably. The code path exists: a finished transfer makes the downloader start the next enqueued task, which creates a new background `URLSession` task. But nothing keeps the app awake while that happens. `urlSessionDidFinishEvents` returns control to iOS as soon as the result is recorded, while the core still has file and database work to do off the main thread before it starts the next task. After a relaunch from a killed state, the whole core must start first, within the short time iOS gives a relaunch. If the server is not connected yet, the task cannot get its token and fails through its retries rather than waiting. Treat chaining between runs as at most about one transfer per wake; the drain step inside the task is what moves the queue.

**(c) Does the core start with no scene?** Yes, but `.product` is the wrong signal. `@State var launch = AppLaunch()` is created at process start and its `init` starts the core; `RootSession` starts itself with no view. `.product` comes before the database opens, so the handler must wait for `RootSession.app` and its downloads instead. With no scene, `onForeground()` is never called, so foreground-only work (`retryUnreachable()`) does not happen unless the run does it.

## Design

One `BGProcessingTask` waits for the core, runs a forced rule pass, then keeps the app awake while the download queue drains. The shared core owns the waiting and the outcomes, so they are tested with virtual time; Swift stays thin.

```mermaid
flowchart LR
  A[App backgrounds] --> B["Submit BGProcessingTask<br/>network + power"]
  B --> C["iOS runs handler<br/>usually overnight"]
  C --> D["Schedule fallback run<br/>before any work"]
  D --> E["Wait for session and a server<br/>one 60 s budget"]
  E --> F["Wait for any running pass,<br/>then a forced pass"]
  F --> G["Drain until nothing<br/>can run now"]
  G --> H["Complete task; schedule next:<br/>soon if work remains"]
  G -. time up .-> X["Expired: stop waiting, keep bytes,<br/>report failure"]
```

Each run schedules a fallback next run before doing any work, so an expiry or crash never breaks the chain. A run that ends with work left replaces it with a sooner one.

### Task and scheduling

- **Type:** `BGProcessingTask`. App-refresh tasks get a short window, too little for connecting to servers, reading lists and moving bytes.
- **Identifier:** `com.edde746.plezy.sync-rules`, matching the `com.edde746.plezy.downloads` session names in `BackgroundTransport.swift`.
- **Request:** `requiresNetworkConnectivity = true` and `requiresExternalPower = true`. Network connectivity does not mean Wi-Fi: Wi-Fi versus cellular stays with the existing "Download on Wi-Fi only" gate, and the drain must end when only Wi-Fi-only tasks remain on cellular.
- **`earliestBeginDate`:**
  - 4 hours out for the fallback request at the start of a run and after a run that finished its work.
  - 15 minutes out after a run that ended with work left: `Completed` with items remaining, `Expired` or `Offline`.
- **Submit:**
  - when the app enters the background, **only if no request is pending** (`getPendingTaskRequests`). Submitting replaces the pending request, so resubmitting on every trip to the background would keep pushing the run back.
  - when the setting turns on, and at the start and end of each run as above.
  - On the simulator, `submit` fails with `BGTaskScheduler.Error.unavailable`; log it and go on.
- **Cancel** the pending request when the setting turns off. Whether to skip submitting when the active profile has no enabled rules depends on open question 7.
- **Register** with `BGTaskScheduler.shared.register(forTaskWithIdentifier:using: .main)` in a new `application(_:didFinishLaunchingWithOptions:)` on the iOS `AppDelegate`; registration must finish before launch does. Pass `.main`: with `nil`, iOS calls the handler on a background queue, but the shared core and `AppLaunch` run on the main thread.
- **Info.plist**, inside the existing `#if PLEZY_IOS` block: add `processing` to `UIBackgroundModes` and the identifier to `BGTaskSchedulerPermittedIdentifiers`.

### The run, in the shared core

Add `suspend fun runBackgroundSync(): BackgroundSyncOutcome` to `RootSession`. It waits for `app` within the run's budget, then calls `AppDownloads.runBackgroundSync()`, backed by a small `BackgroundSyncRunner` class in `shared/.../downloads/` whose dependencies are injected so it can be unit tested.

Outcomes: `Disabled`, `NotSignedIn`, `NoRules`, `Offline`, `StorageStopped`, `Completed(queued, finished, remaining)` and `Expired`. The task succeeds for `Completed`, `Disabled`, `NotSignedIn` and `NoRules`, and fails for the rest.

1. **Setting.** Return `Disabled` when the setting is off.
2. **Session and rules.** One budget, `BACKGROUND_READY_TIMEOUT` = 60 s from when the shared core is called, covers waiting for the session, the controller and a server. Wait for `RootSession.app`, then for `controller.ensureInitialized()`, so the rules are loaded before they are checked; a cold launch otherwise sees none. Return `NotSignedIn` when there is no active profile and `NoRules` when it has no enabled rule.
3. **Unreachable tasks.** Call `TaskDownloader.retryUnreachable()`. Today only the app coming to the foreground does, and a background run has no foreground.
4. **Server.** Wait, within what is left of the budget, for a server to come online (`servers.store.state`, `onlineServerIds`). Otherwise return `Offline`.
5. **Storage.** Return `StorageStopped` when downloads are stopped for storage (`queueBlockedByStorageFailure`). Today the pass skips without saying why.
6. **Pass.** If a pass is running, wait for it to finish, then call `controller.autoDeleteAndSync(force = true)`. Calling it while a pass runs would return at once and drop the forced pass.
7. **Drain.** Wait until nothing can run now. That means:
   - no transfer running or waiting to retry;
   - no enqueued task that the network allows and whose server answered;
   - the manager is not processing its queue.

   Check this only once the pass's queue hand-off has started, because `processQueue` runs after the pass returns. Tasks whose server did not answer and Wi-Fi-only tasks on cellular count as remaining, not as work to wait for.
8. **Result.** Return `Completed(queued, finished, remaining)`.
9. **Cancellation.** Stop waiting, record `Expired`, and rethrow. Never cancel downloads: the current transfer continues in the background session and keeps its bytes.
10. **Record.** Record the last run (time, outcome, counts) in a device setting that is not exported, and log it with `Log` under its own tag.

The controller's "synced new episodes" and "auto-removed" messages are in-app messages emitted with `tryEmit`. With no screen, nothing collects them and they are lost. The last-run record keeps the counts; notifying the user is open question 8.

### The handler, in Swift

Add `apple/Plezy/Shared/App/BackgroundSync.swift`, compiled only under `#if os(iOS)`, with `register()`, `schedule(after:)`, `cancel()`, `handle(_ task:)` and, in Debug builds, `runNow()`.

- `handle` schedules the fallback run, then starts a `@MainActor` Swift `Task`. The task waits up to 10 s for `AppLaunch` to reach `.product` (the core's graph is built, which needs no network), then awaits `root.runBackgroundSync()` through SKIE. All other waiting is in the shared core's one budget.
- If `AppLaunch` reaches `.failed` or `.startFailed`, or does not reach `.product` in time, log it and complete the task with `false`.
- `task.expirationHandler` cancels that Swift `Task`, on the main actor. SKIE carries the cancellation into the Kotlin coroutine.
- `setTaskCompleted(success:)` is called exactly once, then the next run is scheduled per Task and scheduling.
- The handler reaches the session through `AppLaunch`. Prefer the pattern closest to existing code: the Mac's `appDelegate.shutdown` closure is a precedent, or `AppLaunch` can register itself in a static weak reference.
- The run must work in both of these:
  - **Cold launch:** iOS starts the app only for the task and SwiftUI connects no scene.
  - **Warm process:** the app is suspended in the background, or still running for audio. The session already exists, and a foreground pass may be running.

### Setting and platforms

- Add `AppSettings.backgroundSyncRules = bool("background_sync_rules", true, E)`, matching the export policy of `autoRemoveWatchedDownloads`, and add it to the full settings list beside it.
- Add an iOS-only toggle in `HubPage.downloadRows`, after "Auto-remove watched downloads". Proposed strings: "Update sync rules in the background" and "While charging, iOS can download your sync rules' new items when Plezy is closed". Reword both if open question 7 widens the task to all queued downloads.
- iPhone and iPad only. Apple TV has no downloads. The Mac app would need `NSBackgroundActivityScheduler` and is out of scope.
- Rules run for the active profile only, as they do in the foreground.

## Implementation plan

Work in six steps, shared core first, so most behaviour is covered by fast Kotlin tests before any Swift exists. Each step ends with a check that must pass before the next starts.

1. **Set up and investigate.** Done 13 Dec 2026; see Step 1 findings. The baseline still has to run on a Mac.
   - Clone the fork and branch from upstream's `kmp-rewrite` as `feat/ios-background-sync-rules`. In a Claude Code cloud session the repository is already cloned and the session names the branch it may push to; if that differs, ask Logan which to use.
   - Install JDK 27, JDK 25 and Xcode 27.2, then generate the project: `cd apple && "$(../tools/install_xcodegen.sh /tmp/xcodegen)" generate`.
   - Run the baseline: `./gradlew :shared:jvmTest :shared:iosSimulatorArm64Test :dev:jvmTest`, plus Debug builds of `Plezy-iOS`, `Plezy-tvOS` and `Plezy-macOS`. Note any failures that already exist.
2. **Add the setting and strings (shared).**
   - Add `AppSettings.backgroundSyncRules` (and to the full settings list), the two strings in `shared/i18n/en.i18n.json`, and the iOS-only row in `HubPage.downloadRows`. Pick an existing `SettingIcon`.
   - Add the setting to the settings `HubPage` observes when it starts, next to `autoRemoveWatchedDownloads`.
   - Done when `:shared:jvmTest` passes with the new settings-row tests (see Testing).
3. **Build the runner (shared).**
   - Add the hooks to existing classes: waiting for a running pass in `DownloadsController`, the "can anything run now" state in `TaskDownloader`, and, if needed, queue processing in `DownloadManagerService`. Test each in its existing test class.
   - Add `BackgroundSyncRunner.kt` and the `BackgroundSyncOutcome` sealed type in `shared/.../downloads/`. Inject the following:
     - the setting
     - the controller's readiness and a rules check
     - the active profile
     - the online-server flow
     - the storage stop
     - the "wait for the running pass" and pass functions
     - `retryUnreachable`
     - the downloader state
     - a report sink
     - the clock and the budget
   - Add `AppDownloads.runBackgroundSync()` and `RootSession.runBackgroundSync()`, wiring the real dependencies, and a `StateFlow<Boolean>` for the setting that Swift can observe.
   - Persist the last run as a device setting that is not exported, and log each outcome with `Log`.
   - Done when `BackgroundSyncRunnerTest` and the hook tests pass on JVM and `iosSimulatorArm64Test`.
4. **Add the dev launch option.**
   - Add `--dev-background-sync` to `DevLaunch.kt`: once the dev session is up, run the same entry point the background handler uses, without `BGTaskScheduler`.
   - If dev sessions cannot seed a sync rule yet, add `--dev-sync-rule <show>` alongside the existing `--dev-failing-sync-rule`.
   - Done when `:dev:jvmTest` passes with new `DevLaunchTest` cases.
5. **Wire iOS.**
   - `Info.plist` (inside `#if PLEZY_IOS`): add `processing` to `UIBackgroundModes` and `BGTaskSchedulerPermittedIdentifiers`.
   - `PlezyApp.swift`: add `application(_:didFinishLaunchingWithOptions:)` to the iOS `AppDelegate` and call `BackgroundSync.register()`.
   - Add `BackgroundSync.swift` as in Design. Schedule from `AppLaunch.onBackground()` when no request is pending, and schedule or cancel when the setting flow changes.
   - In Debug builds, route `--dev-background-sync` to `BackgroundSync.runNow()` so the UI test exercises the real Swift path.
   - Done when all three schemes build in Debug and the new UI test passes on an iPhone simulator.
6. **Verify on a device and open the pull request.** Follow Verification and Contributing upstream below.

## Testing

Most of the behaviour is tested in shared Kotlin with virtual time. One XCUITest suite exercises the real Swift path, and a device run covers what only iOS can trigger. The project has no Swift unit-test target, so Swift stays thin rather than adding one.

| Layer | Framework | Command | Covers |
| --- | --- | --- | --- |
| Shared unit | `kotlin.test`, `kotlinx-coroutines-test` (`runTest`, virtual time) | `./gradlew :shared:jvmTest :shared:iosSimulatorArm64Test` | `BackgroundSyncRunner` outcomes, budget, drain, cancellation; the three hooks; settings row |
| Shared integration | `DownloadsControllerTestKit`, `FakeMediaBackend`, `TestClock` | same | The runner over the real controller and executor queues the right items |
| Dev options | `kotlin.test` in `dev/` | `./gradlew :dev:jvmTest` | `--dev-background-sync` and `--dev-sync-rule` parsing |
| UI | XCUITest, `PlezyUITestCase.launchDev` | `xcodebuild test -scheme Plezy-iOS` on an iPhone simulator | Swift handler path, from launch to a queued download |
| Device | LLDB and a physical iPhone | Manual, Debug build signed with your team | Real `BGTaskScheduler` launch, expiry, overnight runs |

### `BackgroundSyncRunnerTest` (new, `shared/src/commonTest/.../downloads/`)

Test names are camelCase, with no spaces: Android's `d8` rejects backticked names with spaces. These test the runner itself. Rule behaviour is already covered by `SyncRuleExecutorTest`: the cooldown (`aBackgroundPassWaitsOutTheCooldownAndCellularWaitsLonger`), profile scoping (`aProfileScopedRuleDoesNotExecuteForAnotherProfile`) and show rules (`aShowRuleQueuesLaterEpisodesAtTheRulesVersionAndQuality`). Do not repeat those here.

1. `disabledSettingReturnsDisabledWithoutRunningAPass`
2. `noActiveProfileReturnsNotSignedIn`
3. `rulesAreCheckedOnlyAfterTheControllerIsInitialized`: on a cold start with a rule, the runner waits for initialisation and does not return `NoRules`.
4. `noEnabledRulesReturnsNoRules`
5. `waitsForAServerThenRunsOneForcedPass`
6. `noServerWithinTheBudgetReturnsOffline`: the session and the server share one 60 s budget (advance virtual time).
7. `storageStopReturnsStorageStopped`
8. `unreachableTasksAreRetriedAtTheStart`
9. `runningPassIsAwaitedThenAForcedPassRuns`
10. `drainWaitsUntilNothingCanRunAndReportsCounts`: includes the gap between the pass returning and the queue hand-off.
11. `drainEndsWhenOnlyWifiOnlyTasksRemainOnCellular`
12. `cancellationRecordsExpiredAndLeavesDownloadsQueued`
13. `eachOutcomeIsRecordedWithTimeAndCounts`

### Other automated tests

- **Integration (`DownloadsControllerTestKit`):** one test through the runner with the real controller and executor. A show rule set to "Keep 2 unwatched", with 3 unwatched episodes and none downloaded, queues exactly 2 in one run.
- **`DownloadsControllerTest`:** waiting for a running pass returns once it finishes, and returns at once when none runs.
- **`TaskDownloaderTest`:** the "can anything run now" state follows enqueue, run, retry and finish. It is false when only unreachable or Wi-Fi-only-on-cellular tasks remain.
- **`HubPageTest`:** the row shows on iOS after "Auto-remove watched downloads", is absent on Android, macOS and tvOS, and writes `background_sync_rules` when toggled.
- **`DevLaunchTest`:** `--dev-background-sync` parses as a flag; `--dev-sync-rule` without `--dev-server` is rejected, like `--dev-failing-sync-rule`.
- **`BackgroundSyncTests.swift`** (new, iOS UI tests). Modelled on `SyncRuleFailureTests.swift`, using `LibrarySteps.libraryServer()` or `PLEZY_DEV_SERVER`:
  - `testBackgroundSyncQueuesARulesEpisodes`: launch with `--dev-server`, `--dev-sync-rule <show>`, `--dev-background-sync` and `--dev-open downloads`; the show's next episode appears within 60 s.
  - `testBackgroundSyncRespectsTheSetting`: the same launch with `--dev-setting` turning `background_sync_rules` off; nothing is queued.

### Device checks (physical iPhone, required before the pull request)

Apple's development hooks for background tasks run in LLDB. They only work after the app has submitted a request with that identifier.

1. **Launch.** Turn the setting on, add a show rule with a deficit, and send the app to the background. Pause in the debugger, run `e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"com.edde746.plezy.sync-rules"]`, then resume. Expect the run's log lines, a pass, queued downloads and a new pending request.
2. **Expiry.** Break inside the drain step, run `_simulateExpirationForTaskWithIdentifier:` with the same identifier, and resume. Expect `Expired` recorded, `setTaskCompleted(success: false)`, the current transfer still running, and a pending request about 15 minutes out.
3. **Setting off.** Turn the setting off. Expect no pending request in `getPendingTaskRequests`.
4. **Warm and cold.** Repeat check 1 with the app suspended but alive, and again after the app was killed and relaunched by the debugger for the task. Both reach `Completed`.
5. **Overnight, three nights.** Detach the debugger, leave the phone on power and Wi-Fi, and check the last-run record each morning.
6. **Chain.** Use a rule that queues at least 3 items. Record how many finish by morning without opening the app, and how many runs it took.
7. **System switches.** Record whether the task runs with Low Power Mode on, and with Background App Refresh off for Plezy. If either stops it, list it under known limits.

## Verification and acceptance criteria

The work is done when every box below is ticked: the CI checks from `CONTRIBUTING.md`, the new tests, and the device results.

### Same checks as CI

- [ ] `./gradlew :shared:jvmTest :shared:licenseTest :dev:jvmTest :shared:verifyCommonMainPlezyDatabaseMigration :ui-compose:jvmTest :app-android:assembleDebug :app-android:lintDebug :app-android:testDebugUnitTest :app-desktop:test` passes. Without an Android SDK, run the rest with `PLEZY_ANDROID=false` and rely on CI for the Android tasks.
- [ ] `./gradlew :shared:iosSimulatorArm64Test :shared:tvosSimulatorArm64Test :dev:iosSimulatorArm64Test` passes.
- [ ] Debug builds of `Plezy-iOS`, `Plezy-tvOS` and `Plezy-macOS` succeed with `xcodebuild ... CODE_SIGNING_ALLOWED=NO`.
- [ ] `python3 scripts/codegen/generate_relay_protocol.py` and `python3 scripts/codegen/generate_ducet_order.py` leave no diff.
- [ ] The repository checks pass: the Python tests under `tools/` and `scripts/`, `scripts/checks/check_workflow_action_pins.py` and `scripts/checks/check_workflow_security.py`.
- [ ] On the fork, GitHub Actions is enabled (forks start with workflows off) and the `linux`, `windows`, `server` and `checks` jobs of `ci.yml` pass. The Apple jobs run on an `xcode-27` runner, likely the maintainer's own, so they may not start on the fork; the Mac checks above stand in for them.

### Behaviour

- [ ] The new UI tests pass on an iPhone simulator, and `SyncRuleFailureTests` and `DownloadsTests` still pass.
- [ ] Device checks 1 to 4 (launch, expiry, setting off, warm and cold) pass.
- [ ] At least 2 of 3 overnight runs record `Completed`. iOS decides when tasks run, so record what happened rather than retrying until it passes.
- [ ] Overnight runs work with the phone locked. They should: `KeychainSecretStore.kt` stores secrets as `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, and no stricter file protection is set. Before the first unlock after a reboot, a run fails and records why.
- [ ] A run with nothing to queue ends within 70 s, including one that ends `Offline` (the 10 s Swift wait for `.product` usually takes far less, plus the 60 s shared budget).
- [ ] Only the iOS app's built `Info.plist` contains `processing` and `BGTaskSchedulerPermittedIdentifiers`. Check each product with `plutil -p`.
- [ ] Turning the setting off cancels the pending request; turning it on schedules one. Sending the app to the background with a request pending leaves its date unchanged.
- [ ] Every user-facing string comes from `en.i18n.json`.

### Review

- [ ] The diff touches only the files in Codebase context plus the new files, with no unrelated reformatting and no new dependencies.
- [ ] A fresh Claude Code session that did not write the code reviews the diff against this spec, and its findings are fixed or answered.

## Contributing upstream

Open an issue and agree on the design before sending code. The pull request then arrives as a small, reviewable series that the maintainer has already agreed to.

1. **Open a feature request** with `.github/ISSUE_TEMPLATE/feature_request.yml`. Describe the problem (rules only run while the app is open), the design in a few lines, and the questions under Open questions. Wait for an answer before step 3.
2. **Work in Logan's fork, [logich/plezy](https://github.com/logich/plezy).** It mirrors every upstream branch, including `kmp-rewrite`. Branch from upstream, push to the fork, and rebase onto upstream before opening the pull request from `logich:feat/ios-background-sync-rules` into `edde746:kmp-rewrite` (or the base the maintainer names):

   ```bash
   git clone https://github.com/logich/plezy.git && cd plezy
   git remote add upstream https://github.com/edde746/plezy.git
   git fetch upstream
   git switch -c feat/ios-background-sync-rules upstream/kmp-rewrite
   # before the pull request: git fetch upstream && git rebase upstream/kmp-rewrite
   git push -u origin feat/ios-background-sync-rules
   ```
3. **Commit in focused steps**, in the repository's Conventional Commits style, in the order of the Implementation plan (the runner reads the setting, so the setting comes first):
   - Step 2: `feat(settings): add the background sync rules setting`
   - Step 3: `feat(downloads): run sync rules from a background entry point`
   - Step 4: `feat(dev): add --dev-background-sync and --dev-sync-rule`
   - Step 5: `feat(ios): run sync rules in a BGProcessingTask`
   - Step 5: `test(ios): cover background sync rules in the UI tests`
4. **Match the code style around it.** Follow Kotlin and Swift conventions and the project's long-form doc comments that explain why. Put shared behaviour in `shared/`; change no dependencies.
5. **Test every platform the change touches.** Shared settings code reaches Android and desktop too, so their tests must pass even though the row is hidden there.
6. **Write the pull request description** with these parts:
   - Summary and motivation, linking the issue
   - Design, with the diagram from this spec
   - Platforms touched: iOS and iPadOS, plus shared code
   - Tests: the commands run, and a table of the device and overnight results
   - A screenshot of the new settings row
   - Known limits:
     - iOS chooses when the task runs.
     - Downloads are one at a time, and outside the task the queue moves at most about one transfer per wake.
     - Any system switch that device check 7 finds stops the task.
   - **AI disclosure, required by `CONTRIBUTING.md`:** name the model or models used, for example the Claude model Claude Code ran on
7. **Open it as a draft** until fork CI is green and device checks 1 to 4 are done, then mark it ready for review.

## Risks and open questions

The biggest risk is the one-transfer-at-a-time queue: a pass that queues several movies may not finish in one run. Step 1 found that a background relaunch does not reliably start the next transfer, so the drain step and the sooner next run carry the queue; device check 6 measures it.

| Risk | Effect | Mitigation |
| --- | --- | --- |
| Transfers run one at a time (`MAX_RUNNING = 1`) | A large pass is still downloading when the task expires | Drain step; the next run is scheduled 15 min out when work remains; the current transfer finishes in the background session |
| Background relaunches don't start the next transfer | Between runs, the queue stalls after the current transfer | Measured by device check 6; stated in known limits |
| iOS runs the task rarely, or not in Low Power Mode or with Background App Refresh off | Rules go stale for an app the user seldom opens | Foreground triggers are unchanged; the last-run record shows what happened; device check 7 |
| Headless start is slow | The core or servers are not ready in time | One 60 s shared budget, outcome recorded; measure on a device |
| Remote servers connect slowly (relay, VPN) | Run ends `Offline` | Budget in one constant; recorded per run; next run 15 min out |
| A PIN-protected profile whose saved login has expired | The bind cannot ask for the PIN with no screen, so no server connects | Run ends `Offline` and records it; the next foreground launch asks for the PIN |
| Phone not unlocked since reboot | Secrets unreadable, run fails | Recorded; the next run retries |
| User opens the app mid-run | Two passes at once | The runner waits for a running pass before its own; the handler completes the task exactly once |
| In-app messages during a run | "Synced new episodes" and "auto-removed" messages are lost | Counts kept in the last-run record; open question 8 |

### Open questions for the maintainer

1. **Base branch:** `kmp-rewrite` or `kmp-beta`? Proposed: `kmp-rewrite`.
2. **Default:** on or off? Proposed: on, because it does nothing without rules and only runs on power.
3. **Swift tests:** is a Swift unit-test target welcome, or should Swift stay thin with UI tests only? Proposed: thin.
4. **Visibility:** show the last background run on the Sync rules screen? Proposed: a follow-up.
5. **Android:** a matching WorkManager periodic job? Proposed: a separate pull request.
6. **"Sync now" button:** wanted? Proposed: a separate pull request.
7. **Queued downloads without rules:** should the task also finish downloads already queued (by hand or by an earlier run) when the profile has no enabled rules? Proposed: yes. `NoRules` would then skip only the pass, not the drain; scheduling would not depend on rules; and the setting's wording would cover downloads in general.
8. **Telling the user:** post a local notification when a background run queued or finished items? Proposed: no for now; a follow-up if wanted.

## Working instructions for Claude Code

Read this whole spec before touching code, then work one Implementation plan step at a time and stop after each step's check.

1. Step 1 is done (Step 1 findings). Before step 2, run the baseline where it can run and report it, then wait for Logan's go-ahead.
2. After each later step, run that step's check, show the result, and commit with the message listed under Contributing upstream.
3. If something in this spec turns out to be wrong, such as a function name, a file path or an assumption about launch, stop. Explain what you found, propose the smallest change, and update this spec once Logan agrees.
4. Stay inside the files listed in Codebase context plus the new files. Do not reformat other code, add dependencies, change CI, or commit the generated Xcode project.
5. Reuse the project's patterns: `Log` with a tag, `AppSettings` policies, `T.shared` strings, `#if os(iOS)` gating, and `PlezyUITestCase.launchDev` in UI tests.
6. Ask Logan before deciding anything listed under Open questions, before any step that needs code signing or a physical device, and before deleting files.
7. Never push, open issues or pull requests, or comment on GitHub without Logan's explicit approval.
8. Keep working notes and this spec outside the commits.
9. In a cloud session with no Mac, run what Linux can (the JVM Gradle tasks need `dl.google.com` and `api.foojay.io` allowed) and list every Mac-only check as not run.
10. The work is done when every box under Verification and acceptance criteria is ticked.

## Sources

- [Plezy `kmp-rewrite`](https://github.com/edde746/plezy/tree/kmp-rewrite), read through the fork at `449924bf`, 13 Dec 2026: source files and `CONTRIBUTING.md`
- [Plezy at tag 3.0.0-beta.8](https://github.com/edde746/plezy/tree/3.0.0-beta.8) and its [release notes](https://github.com/edde746/plezy/releases/tag/3.0.0-beta.8)
- [Apple: Starting and Terminating Tasks During Development](https://developer.apple.com/documentation/backgroundtasks/starting-and-terminating-tasks-during-development): the LLDB launch and expiry commands
- [Apple Developer Forums: background URLSession from a BGProcessingTask](https://developer.apple.com/forums/thread/663718): a report that background sessions work in a processing task that requires network connectivity
