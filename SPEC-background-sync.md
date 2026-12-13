# Plezy iOS background sync trigger: implementation spec

> Spec branch only: this orphan branch holds the spec and is never merged. Exported 13 Dec 2026 from the Claude doc (https://claude.ai/artifact/H1Z1KEz9iGuh7UyKR8bBrE). Once coding starts, this file is the master copy.

Dec 13, 2026 · @Logan Browne

## Summary

Add an iOS background task to Plezy 3.x so sync rules run while the app is closed, typically overnight on Wi-Fi and power. The phone then holds the latest "Keep N unwatched" episodes and synced playlists without the user opening the app.

- **Problem:** rule passes only start from the running app: joining Wi-Fi, a watch event, a watch-state refresh, or adding to a list. iOS suspends the app, so rules go stale between launches. Transfers already continue in the background through a background `URLSession`.
- **Goal:** schedule a `BGProcessingTask` that requires network and external power. When iOS runs it, call the shared core's existing full pass (auto-remove watched, then every rule), let the queued transfers hand off to the background `URLSession`, then schedule the next run.
- **Scope:** the iPhone and iPad app, a user setting to turn it off, tests, and the docs an upstream pull request needs.
- **Non-goals:** Android, tvOS and the native Mac app; any change to rule semantics or download quality; a manual "Sync now" button (listed as a possible follow-up).

## Codebase context

The rule logic already lives in the shared Kotlin core, so the feature is a thin iOS trigger plus one small shared entry point. Paths below are from tag `3.0.0-beta.8` (commit `13f06fe`, 12 Dec 2026). `shared/...` stands for `shared/src/commonMain/kotlin/com/edde746/plezy/...`.

| File | What it does today | Change |
| --- | --- | --- |
| `shared/.../downloads/SyncRuleExecutor.kt` | Evaluates rules. Show and season rules keep N unwatched episodes; list rules mirror the list. Unforced passes have a 30 min (Wi-Fi) or 3 h (cellular) cooldown. Offline servers are skipped. | None |
| `shared/.../downloads/DownloadsController.kt` | `autoDeleteAndSync(targetKeys, force)` runs auto-remove, then the rules, one pass at a time. Also `onConnectivityChanged` and `onWatchStatesRefreshed`. | None expected |
| `shared/.../app/AppDownloads.kt` | Builds the controller and wires today's triggers: connectivity, watch-state refresh, servers coming online. | Add the background entry point |
| `shared/.../app/AppSession.kt` | Holds `downloads: AppDownloads?` (null on Apple TV) and `servers: AppServers`. | Read only |
| `shared/.../settings/AppSettings.kt` | Device settings, e.g. `bool("auto_remove_watched_downloads", false, E)`. | Add a setting |
| `shared/.../presentation/settings/HubPage.kt` | `downloadRows` builds the Downloads settings rows, gated by `facts.ios` and `facts.macos`. | Add an iOS-only toggle |
| `shared/i18n/en.i18n.json` | Base strings; Swift reads them as `T.shared.<group>.<key>`. | Add 2 strings |
| `apple/Plezy/Shared/PlezyApp.swift` | SwiftUI `App` with an iOS `AppDelegate` that forwards `handleEventsForBackgroundURLSession` to the transport. | Register the task at launch |
| `apple/Plezy/Shared/App/AppLaunch.swift` | Composition root. Its `init` starts the shared core off the main thread (`Task { await start() }`). | Expose the session to the handler |
| `apple/Plezy/Shared/App/BackgroundTransport.swift` | Background `URLSession` (any-network and Wi-Fi-only sessions). Survives suspension and relaunches the app when transfers finish. | None |
| `apple/Plezy/Shared/Info.plist` | Preprocessed plist (`#if PLEZY_IOS`). `UIBackgroundModes` holds only `audio`. | Add `processing` and the task identifier |
| `apple/project.yml` | XcodeGen spec: iOS 17.0 target, Swift 6.0, UI-test targets only (no Swift unit-test target). | None expected |
| `apple/PlezyUITests/` | XCUITest suites that start the app with `launchDev(arguments:)` and `--dev-*` options. | Add one suite |
| `dev/src/commonMain/.../app/DevLaunch.kt` | Debug launch options, including `--dev-setting`, `--dev-download` and `--dev-failing-sync-rule`. | Add `--dev-background-sync` |

**Branches and tooling**

- `kmp-rewrite` is the active 3.x development branch. `kmp-beta` carries the beta tags and is synced from it. `main` is the 2.x Flutter app.
- Commits follow Conventional Commits with a scope, e.g. `feat(tvos): ...` and `fix(tvos): ...`.
- Swift imports the shared framework as `PlezyKit`. SKIE exposes Kotlin `suspend` functions to Swift as `async` functions.
- Shared tests use `kotlin.test` and `kotlinx-coroutines-test` (`runTest`), with fakes such as `TestClock`, `testData(clock)`, `FakeMediaBackend` and `DownloadsControllerTestKit`.

## Design

One `BGProcessingTask` runs a forced rule pass, then keeps the app awake while the download queue drains. Everything it calls already exists except one shared entry point.

```mermaid
flowchart LR
  A[App backgrounds] --> B["Submit BGProcessingTask<br/>network + power"]
  B --> C["iOS runs handler<br/>usually overnight"]
  C --> D["Schedule next run<br/>before any work"]
  D --> E["Wait for core and a server<br/>max 60 s"]
  E --> F["Run full pass<br/>auto-remove + rules"]
  F --> G["Drain the queue<br/>1 transfer at a time"]
  G -- queue drained --> H["Complete task<br/>success or failure"]
  G -. time up .-> X["Expired: cancel, keep bytes,<br/>report failure"]
```

The chain repeats: each run schedules the next before doing any work, so an expiry or crash never breaks it.

### Task and scheduling

- **Type:** `BGProcessingTask`. App-refresh tasks get a short window, too little for connecting to servers, reading lists and moving bytes.
- **Identifier:** `com.edde746.plezy.sync-rules`, matching the `com.edde746.plezy.downloads` session names in `BackgroundTransport.swift`.
- **Request:** `requiresNetworkConnectivity = true`, `requiresExternalPower = true`, `earliestBeginDate` 4 hours out. Wi-Fi versus cellular stays with the existing "Download on Wi-Fi only" gate.
- **Submit** when the app enters the background, when the setting turns on, and at the start of each run. Submitting again replaces the pending request.
- **Cancel** the pending request when the setting turns off. Optionally skip submitting when the active profile has no enabled rules.
- **Register** with `BGTaskScheduler.shared.register` in a new `application(_:didFinishLaunchingWithOptions:)` on the iOS `AppDelegate`; registration must finish before launch does.
- **Info.plist**, inside the existing `#if PLEZY_IOS` block: add `processing` to `UIBackgroundModes` and the identifier to `BGTaskSchedulerPermittedIdentifiers`.

### The run, in the shared core

Add `suspend fun runBackgroundSync(): BackgroundSyncOutcome` to `AppDownloads`, backed by a small `BackgroundSyncRunner` class in `shared/.../downloads/` whose dependencies are injected so it can be unit tested.

1. Return `Disabled` when the setting is off and `NoRules` when the active profile has no enabled rule.
2. Wait up to 60 s for a server to come online (`servers.store.state`, `onlineServerIds`). Otherwise return `Offline`.
3. Call `controller.autoDeleteAndSync(force = true)`. The controller already serialises passes, so a running foreground pass is simply waited for.
4. Drain: wait while the downloader has queued or running tasks. `TaskDownloader` runs one transfer at a time (`MAX_RUNNING = 1`), so this is where most of the time goes.
5. Return `Completed(queued, finished, remaining)`.
6. On cancellation, stop waiting and rethrow. Never cancel downloads: the current transfer continues in the background session and keeps its bytes.
7. Record the last run (time, outcome, counts) in device settings and log it with `Log` under its own tag.

### The handler, in Swift

Add `apple/Plezy/Shared/App/BackgroundSync.swift`, compiled only under `#if os(iOS)`, with `register()`, `schedule()`, `cancel()` and `handle(_ task:)`.

- `handle` schedules the next run, then starts a Swift `Task`. The task waits up to 20 s for `AppLaunch` to reach its ready phase, then awaits `runBackgroundSync()` through SKIE.
- `task.expirationHandler` cancels that Swift `Task`. SKIE carries the cancellation into the Kotlin coroutine.
- `setTaskCompleted(success:)` is called exactly once: `true` for `Completed`, `Disabled` and `NoRules`, `false` otherwise.
- The handler reaches the session through `AppLaunch`. Prefer the pattern closest to existing code: the Mac's `appDelegate.shutdown` closure is a precedent, or `AppLaunch` can register itself in a static weak reference.
- When iOS launches the app only for the task, SwiftUI may not connect a scene. `AppLaunch.init` still starts the core; confirm it reaches the ready phase with no window.

### Setting and platforms

- Add `AppSettings.backgroundSyncRules = bool("background_sync_rules", true, E)`, matching the export policy of `autoRemoveWatchedDownloads`.
- Add an iOS-only toggle in `HubPage.downloadRows`, after "Auto-remove watched downloads". Proposed strings: "Update sync rules in the background" and "While charging, iOS can download your sync rules' new items when Plezy is closed".
- iPhone and iPad only. Apple TV has no downloads. The Mac app would need `NSBackgroundActivityScheduler` and is out of scope.
- Rules run for the active profile only, as they do in the foreground.

## Implementation plan

Work in six steps, shared core first, so most behaviour is covered by fast Kotlin tests before any Swift exists. Each step ends with a check that must pass before the next starts.

1. **Set up and investigate.**
   - Clone the fork and branch from upstream's `kmp-rewrite` as `feat/ios-background-sync-rules`.
   - Install JDK 27, JDK 25 and Xcode 27.2, then generate the project: `cd apple && "$(../tools/install_xcodegen.sh /tmp/xcodegen)" generate`.
   - Run the baseline: `./gradlew :shared:jvmTest :shared:iosSimulatorArm64Test :dev:jvmTest`, plus Debug builds of `Plezy-iOS`, `Plezy-tvOS` and `Plezy-macOS`. Note any failures that already exist.
   - Read `SyncRuleExecutor.kt`, `DownloadsController.kt`, `AppDownloads.kt`, `TaskDownloader.kt`, `BackgroundTransport.swift`, `AppLaunch.swift`, `PlezyApp.swift`, `HubPage.kt`, `AppSettings.kt`, `DevLaunch.kt`, and one UI test that uses `--dev-download`.
   - Answer three questions in a short note before writing code: (a) how the core can tell the downloader is idle (start from `controller::downloadActivitySnapshot`); (b) whether a background relaunch from `handleEventsForBackgroundURLSession` starts the next queued transfer; (c) whether `AppLaunch` reaches its ready phase with no scene.
   - Done when the baseline result and the three answers are written down.
2. **Add the setting and strings (shared).**
   - Add `AppSettings.backgroundSyncRules`, the two strings in `shared/i18n/en.i18n.json`, and the iOS-only row in `HubPage.downloadRows`. Pick an existing `SettingIcon`.
   - Add the setting to the settings `HubPage` observes when it starts, next to `autoRemoveWatchedDownloads`.
   - Done when `:shared:jvmTest` passes with the new settings-row tests (see Testing).
3. **Build the runner (shared).**
   - Add `BackgroundSyncRunner.kt` and the `BackgroundSyncOutcome` sealed type in `shared/.../downloads/`. Inject: the setting, a rules check, the online-server flow, the pass function, a downloader-activity source, a report sink, the clock and the timeouts.
   - Add `AppDownloads.runBackgroundSync()`, wiring the real dependencies, and a `StateFlow<Boolean>` for the setting that Swift can observe.
   - Persist the last run as a device setting that is not exported, and log each outcome with `Log`.
   - Done when `BackgroundSyncRunnerTest` passes on JVM and `iosSimulatorArm64Test`.
4. **Add the dev launch option.**
   - Add `--dev-background-sync` to `DevLaunch.kt`: once the dev session is up, run the same entry point the background handler uses, without `BGTaskScheduler`.
   - If dev sessions cannot seed a sync rule yet, add `--dev-sync-rule <show>` alongside the existing `--dev-failing-sync-rule`.
   - Done when `:dev:jvmTest` passes with new `DevLaunchTest` cases.
5. **Wire iOS.**
   - `Info.plist` (inside `#if PLEZY_IOS`): add `processing` to `UIBackgroundModes` and `BGTaskSchedulerPermittedIdentifiers`.
   - `PlezyApp.swift`: add `application(_:didFinishLaunchingWithOptions:)` to the iOS `AppDelegate` and call `BackgroundSync.register()`.
   - Add `BackgroundSync.swift` as in Design. Schedule from `AppLaunch.onBackground()`, and schedule or cancel when the setting flow changes.
   - In Debug builds, route `--dev-background-sync` to `BackgroundSync.runNow()` so the UI test exercises the real Swift path.
   - Done when all three schemes build in Debug and the new UI test passes on an iPhone simulator.
6. **Verify on a device and open the pull request.** Follow Verification and Contributing upstream below.

## Testing

Most of the behaviour is tested in shared Kotlin with virtual time. One XCUITest suite exercises the real Swift path, and a device run covers what only iOS can trigger. The project has no Swift unit-test target, so Swift stays thin rather than adding one.

| Layer | Framework | Command | Covers |
| --- | --- | --- | --- |
| Shared unit | `kotlin.test`, `kotlinx-coroutines-test` (`runTest`, virtual time) | `./gradlew :shared:jvmTest :shared:iosSimulatorArm64Test` | `BackgroundSyncRunner` outcomes, timeouts, cancellation, settings row |
| Shared integration | `DownloadsControllerTestKit`, `FakeMediaBackend`, `TestClock` | same | Real controller and executor queue the right items |
| Dev options | `kotlin.test` in `dev/` | `./gradlew :dev:jvmTest` | `--dev-background-sync` and `--dev-sync-rule` parsing |
| UI | XCUITest, `PlezyUITestCase.launchDev` | `xcodebuild test -scheme Plezy-iOS` on an iPhone simulator | Swift handler path, from launch to a queued download |
| Device | LLDB and a physical iPhone | Manual, Debug build signed with your team | Real `BGTaskScheduler` launch, expiry, overnight runs |

### `BackgroundSyncRunnerTest` (new, `shared/src/commonTest/.../downloads/`)

Test names are camelCase, with no spaces: Android's `d8` rejects backticked names with spaces.

1. `disabledSettingReturnsDisabledWithoutRunningAPass`
2. `noEnabledRulesReturnsNoRules`
3. `waitsForAServerThenRunsOneForcedPass`
4. `noServerWithinTimeoutReturnsOffline` (advance virtual time by 60 s)
5. `forcedPassIgnoresTheCooldown`: run an unforced pass, then the runner within 30 min; the rule still queues.
6. `showRuleQueuesOnlyTheDeficit`: "Keep 2 unwatched" with 3 unwatched episodes and 0 downloaded queues exactly 2.
7. `drainWaitsUntilTheDownloaderIsIdleAndReportsCounts`
8. `cancellationStopsWaitingAndLeavesDownloadsQueued`
9. `runningForegroundPassIsAwaitedNotDuplicated`
10. `wifiOnlySettingOnCellularQueuesNothing`
11. `onlyTheActiveProfilesRulesRun`
12. `eachOutcomeIsRecordedWithTimeAndCounts`

### Other automated tests

- **`HubPageTest`:** the row shows on iOS after "Auto-remove watched downloads", is absent on Android, macOS and tvOS, and writes `background_sync_rules` when toggled.
- **`DevLaunchTest`:** `--dev-background-sync` parses as a flag; `--dev-sync-rule` without `--dev-server` is rejected, like `--dev-failing-sync-rule`.
- **`BackgroundSyncTests.swift`** (new, iOS UI tests). Modelled on `SyncRuleFailureTests.swift`, using `LibrarySteps.libraryServer()` or `PLEZY_DEV_SERVER`:
  - `testBackgroundSyncQueuesARulesEpisodes`: launch with `--dev-server`, `--dev-sync-rule <show>`, `--dev-background-sync` and `--dev-open downloads`; the show's next episode appears within 60 s.
  - `testBackgroundSyncRespectsTheSetting`: the same launch with `--dev-setting` turning `background_sync_rules` off; nothing is queued.

### Device checks (physical iPhone, required before the pull request)

Apple's development hooks for background tasks run in LLDB. They only work after the app has submitted a request with that identifier.

1. **Launch.** Turn the setting on, add a show rule with a deficit, and send the app to the background. Pause in the debugger, run `e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"com.edde746.plezy.sync-rules"]`, then resume. Expect the run's log lines, a pass, queued downloads and a new pending request.
2. **Expiry.** Break inside the drain step, run `_simulateExpirationForTaskWithIdentifier:` with the same identifier, and resume. Expect cancellation, `setTaskCompleted(success: false)`, the current transfer still running, and a pending request.
3. **Setting off.** Turn the setting off. Expect no pending request in `getPendingTaskRequests`.
4. **Overnight, three nights.** Detach the debugger, leave the phone on power and Wi-Fi, and check the last-run record each morning.
5. **Chain.** Use a rule that queues at least 3 items. Record how many finish by morning without opening the app.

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
- [ ] Device checks 1 to 3 (launch, expiry, setting off) pass.
- [ ] At least 2 of 3 overnight runs record `Completed`. iOS decides when tasks run, so record what happened rather than retrying until it passes.
- [ ] Overnight runs work with the phone locked. They should: `KeychainSecretStore.kt` stores secrets as `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, and no stricter file protection is set. Before the first unlock after a reboot, a run fails and records why.
- [ ] A run with nothing to queue completes within 70 s.
- [ ] Only the iOS app's built `Info.plist` contains `processing` and `BGTaskSchedulerPermittedIdentifiers`. Check each product with `plutil -p`.
- [ ] Turning the setting off cancels the pending request; turning it on schedules one.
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
3. **Commit in focused steps**, in the repository's Conventional Commits style:
   - `feat(downloads): run sync rules from a background entry point`
   - `feat(settings): add the background sync rules setting`
   - `feat(dev): add --dev-background-sync and --dev-sync-rule`
   - `feat(ios): run sync rules in a BGProcessingTask`
   - `test(ios): cover background sync rules in the UI tests`
4. **Match the code style around it.** Follow Kotlin and Swift conventions and the project's long-form doc comments that explain why. Put shared behaviour in `shared/`; change no dependencies.
5. **Test every platform the change touches.** Shared settings code reaches Android and desktop too, so their tests must pass even though the row is hidden there.
6. **Write the pull request description** with these parts:
   - Summary and motivation, linking the issue
   - Design, with the diagram from this spec
   - Platforms touched: iOS and iPadOS, plus shared code
   - Tests: the commands run, and a table of the device and overnight results
   - A screenshot of the new settings row
   - Known limits: iOS chooses when the task runs, and downloads are one at a time
   - **AI disclosure, required by `CONTRIBUTING.md`:** name the model or models used, for example the Claude model Claude Code ran on
7. **Open it as a draft** until fork CI is green and device checks 1 to 3 are done, then mark it ready for review.

## Risks and open questions

The biggest risk is the one-transfer-at-a-time queue: a pass that queues several movies may not finish in one run. Step 1's question (b) and device check 5 measure it.

| Risk | Effect | Mitigation |
| --- | --- | --- |
| Transfers run one at a time (`MAX_RUNNING = 1`) | A large pass is still downloading when the task expires | Drain step; background relaunches continue the queue if question (b) holds; the next run resumes |
| iOS runs the task rarely | Rules go stale for an app the user seldom opens | Foreground triggers are unchanged; the last-run record shows what happened |
| Headless start is slow | The core or servers are not ready in time | 20 s core wait, 60 s server wait, outcome recorded; measure on a device |
| Remote servers connect slowly (relay, VPN) | Run ends `Offline` | Timeout in one constant; recorded per run |
| Phone not unlocked since reboot | Secrets unreadable, run fails | Recorded; the next run retries |
| User opens the app mid-run | Two passes at once | The controller already runs passes one at a time; the handler completes the task exactly once |

### Open questions for the maintainer

1. **Base branch:** `kmp-rewrite` or `kmp-beta`? Proposed: `kmp-rewrite`.
2. **Default:** on or off? Proposed: on, because it does nothing without rules and only runs on power.
3. **Swift tests:** is a Swift unit-test target welcome, or should Swift stay thin with UI tests only? Proposed: thin.
4. **Visibility:** show the last background run on the Sync rules screen? Proposed: a follow-up.
5. **Android:** a matching WorkManager periodic job? Proposed: a separate pull request.
6. **"Sync now" button:** wanted? Proposed: a separate pull request.

## Working instructions for Claude Code

Read this whole spec before touching code, then work one Implementation plan step at a time and stop after each step's check.

1. Start with step 1 only. Report the baseline result and the answers to questions (a) to (c), then wait for Logan's go-ahead.
2. After each later step, run that step's check, show the result, and commit with the message listed under Contributing upstream.
3. If something in this spec turns out to be wrong, such as a function name, a file path or an assumption about launch, stop. Explain what you found, propose the smallest change, and update this spec once Logan agrees.
4. Stay inside the files listed in Codebase context plus the new files. Do not reformat other code, add dependencies, change CI, or commit the generated Xcode project.
5. Reuse the project's patterns: `Log` with a tag, `AppSettings` policies, `T.shared` strings, `#if os(iOS)` gating, and `PlezyUITestCase.launchDev` in UI tests.
6. Ask Logan before deciding anything listed under Open questions, before any step that needs code signing or a physical device, and before deleting files.
7. Never push, open issues or pull requests, or comment on GitHub without Logan's explicit approval.
8. Keep working notes and this spec outside the commits.
9. The work is done when every box under Verification and acceptance criteria is ticked.

## Sources

- [Plezy at tag 3.0.0-beta.8](https://github.com/edde746/plezy/tree/3.0.0-beta.8): source files and `CONTRIBUTING.md`, read 13 Dec 2026
- [Plezy 3.0.0 beta 8 release notes](https://github.com/edde746/plezy/releases/tag/3.0.0-beta.8)
- [Apple: Starting and Terminating Tasks During Development](https://developer.apple.com/documentation/backgroundtasks/starting-and-terminating-tasks-during-development): the LLDB launch and expiry commands
- [Apple Developer Forums: background URLSession from a BGProcessingTask](https://developer.apple.com/forums/thread/663718): a report that background sessions work in a processing task that requires network connectivity
