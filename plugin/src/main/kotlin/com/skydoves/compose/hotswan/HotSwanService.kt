/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notification
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.skydoves.compose.hotswan.bridge.BridgeFileManager
import com.skydoves.compose.hotswan.bridge.HttpBridgeServer
import com.skydoves.compose.hotswan.device.DeviceBridge
import com.skydoves.compose.hotswan.device.COMMAND_NOT_SPAWNED
import com.skydoves.compose.hotswan.device.COMMAND_TIMED_OUT
import com.skydoves.compose.hotswan.device.runCommandBounded
import com.skydoves.compose.hotswan.inspector.InspectorManager
import com.skydoves.compose.hotswan.stats.StatsPoller
import com.skydoves.compose.hotswan.stats.StatsSnapshot
import com.skydoves.compose.hotswan.device.TimedScreenshot
import com.skydoves.compose.hotswan.timeline.AfterAnchor
import com.skydoves.compose.hotswan.timeline.BeforeShotReason
import com.skydoves.compose.hotswan.timeline.DiffCapture
import com.skydoves.compose.hotswan.timeline.SnapshotManager
import com.skydoves.compose.hotswan.timeline.beforeShotDisposition
import com.skydoves.compose.hotswan.timeline.classifyAfterAnchor
import com.skydoves.compose.hotswan.watcher.FileChangeWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

enum class ReloadState {
  IDLE,
  WATCHING,
  PREPARING,
  COMPILING,
  RELOADING,
  ERROR,
}

data class LogEntry(
  val timestamp: Long = System.currentTimeMillis(),
  val message: String,
  val isError: Boolean = false,
  val isWarning: Boolean = false,
  val isSuccess: Boolean = false,
  val isInfo: Boolean = false,
  /**
   * The severity stated by the producer, for a line whose severity is decided by structured data (see
   * [reloadAnnouncementSeverity]). Stating a severity beats re-deriving it from the message text. `null`
   * everywhere else, so other entries keep the flag- and text-derived colour.
   */
  val severity: LogColor? = null,
) {
  /**
   * The render color: the stated [severity] when the producer knew it, else the explicit flags, else the message
   * text. An explicitly flagged entry (e.g. `logError`) keeps its flag's color; an unflagged plain `log(...)` line
   * is classified by [classifyLogColor], so a failure line emitted via `log` still renders red.
   */
  val color: LogColor
    get() = when {
      severity != null -> severity
      isError -> LogColor.ERROR
      isWarning -> LogColor.WARN
      isSuccess -> LogColor.SUCCESS
      isInfo -> LogColor.NEUTRAL
      else -> classifyLogColor(message)
    }
}

/**
 * The semantic color class of a tool-window log line, mapped onto the [LogEntry] color flags the renderer
 * ([HotSwanToolWindow.LogEntryCellRenderer]) understands. Pure and unit-testable; see [classifyLogColor].
 */
enum class LogColor { ERROR, WARN, SUCCESS, NEUTRAL }

/**
 * Pure log-line color classification for plain `log(msg)` lines: failure lines render red and idle/success lines
 * green. The reload path reports through plain `log`, so this colour is how a reload failure stands out.
 *
 * Order matters: failure first (`hot reload failed: ... applied 0` is red), then WARN (so
 * `reloaded (2), partial: ...` is amber, not green), then success.
 *
 *  - ERROR (red): `hot reload failed`, `failed`, `error`, `RESTART_REQUIRED`, `nothing applied`, `not found`,
 *    `ambiguous`, `timed out`, `unresolvable`.
 *  - SUCCESS (green): `Watching for changes`, `hot reload applied`, `reloaded N class(es)`, `literal hot reload`,
 *    `READY`.
 *  - WARN (amber): `partial`, `falling back`, `ignored`, `skipped`, the [RELOAD_PARTIAL_HEAD] verdict line, and
 *    the skip-manifest refusal notice. Lines whose severity is fixed by contract are matched by their own head
 *    before the text heuristics, because part of their wording is data (the user's class, package and file names,
 *    a failing leg's own reason); see the comments in the body.
 *  - NEUTRAL: everything else (`Detected: ...`, `running: ...`, `adb forward ...`, banners).
 */
fun classifyLogColor(message: String): LogColor {
  val m = message.lowercase()
  // The skip-manifest refusal notice quotes the user's class simple name and supertype FQN verbatim, so a package
  // containing `error` (`com.foo.error.BaseVm`; dots are word boundaries) or a class named `Error` would paint this
  // informational amber line red. Its head is fixed by SkipManifestReader and no other line produces it, so
  // matching it first is exact.
  if (m.contains(com.skydoves.compose.hotswan.analyzer.SkipManifestReader.NOTICE_MARK.lowercase()) &&
    m.contains(com.skydoves.compose.hotswan.analyzer.SkipManifestReader.NOTICE_MARK_2.lowercase())
  ) {
    return LogColor.WARN
  }
  // The render-confirmation family is classified by its head for the same reason: half of each line is data. The
  // `rendered ... with 0 caught error(s)` success line would otherwise match `error(` in the keyword pass (and
  // `LogColor.ERROR` is mirrored at `warn` by `HotSwanPluginLog`), and `not-rendered`, the strongest "your edit is
  // not on screen" signal, would render neutral unless the device's throwable text said "error".
  val head = message.trimStart()
  when {
    head.startsWith(HotReloadOutcomeMarkers.NOT_RENDERED_HEAD) -> return LogColor.WARN
    head.startsWith(HotReloadOutcomeMarkers.RENDERED_HEAD) -> return LogColor.SUCCESS
    head.startsWith(HotReloadOutcomeMarkers.RENDER_UNCONFIRMED_HEAD) -> return LogColor.NEUTRAL
    // `hotReload: delivering ...` is informational and prints the user's file names verbatim; a project with an
    // `Error.kt` would otherwise paint this progress line red (`error.kt` ends `error` at a word boundary).
    head.startsWith(HotReloadOutcomeMarkers.DELIVERING_HEAD) -> return LogColor.NEUTRAL
    // `hotReload: note ...` quotes Gradle's own failure text (`Could not resolve ...`); amber by contract.
    head.startsWith(HotReloadOutcomeMarkers.NOTE_HEAD) -> return LogColor.WARN
    // `hotReload: withheld ...` names the user's classes and source files too; its severity is amber by contract
    // (it folds into the `partial` channel), whatever the withheld class is called.
    head.startsWith(HotReloadOutcomeMarkers.WITHHELD_HEAD) -> return LogColor.WARN
    // The partial verdict: its severity is decided by [reloadVerdictOf], and the rest of the line is the failing
    // leg's own reason, which contains `FAILED` by construction and would paint the amber line red.
    head.startsWith(RELOAD_PARTIAL_HEAD) -> return LogColor.WARN
    // The iOS render check: amber by contract, like the outcome it folds into; the sentence is the device's.
    head.startsWith(IosOutcomeMarkers.RENDER_CHECK) -> return LogColor.WARN
    // The iOS diagnostic-note head (`hotswan-ios: note`): listed in [IosOutcomeMarkers.NEVER_A_FAILURE_REASON] (a
    // head printed while the run still does the right thing), and the rest of the line is data (UDIDs, `simctl`
    // state prose, an exception's `toString()`). Without this, the keyword pass would colour benign notes neutral,
    // amber or red depending on what the device or exception happened to be called.
    head.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) -> return LogColor.NEUTRAL
  }
  val isError = m.contains("hot reload failed") ||
    m.contains("restart_required") ||
    m.contains("nothing applied") ||
    m.contains("is ambiguous") ||
    m.contains("incomplete for") ||
    m.contains("unresolvable") ||
    m.contains("not found") ||
    m.contains("timed out") ||
    Regex("""\b(failed|error)\b""").containsMatchIn(m)
  if (isError) return LogColor.ERROR
  // WARN before SUCCESS so a `reloaded (2 class(es)), partial: ...` line is amber (a reinstall is still needed).
  val isWarn = m.contains("partial") ||
    m.contains("falling back") ||
    m.startsWith("resource change ignored") ||
    m.contains(" ignored") ||
    m.contains("skipped")
  if (isWarn) return LogColor.WARN
  val isSuccess = m.contains("watching for changes") ||
    m.contains("hot reload applied") ||
    m.contains("literal hot reload") ||
    // The resource patch rides the same 0x0F frame as a Kotlin literal patch and renders the same.
    m.contains("resource hot reload") ||
    Regex("""reloaded \(?\d+ class""").containsMatchIn(m) ||
    m.startsWith("hot reload: reloaded") ||
    m.startsWith("ready")
  if (isSuccess) return LogColor.SUCCESS
  return LogColor.NEUTRAL
}

/**
 * The severity tag in an exported log file, from [LogEntry.color]: what the user saw on screen. The reload path
 * does not set [LogEntry.isError] / [LogEntry.isWarning], so reading those flags would tag reload failures
 * `[INFO]` in the file a user attaches to a support request.
 */
internal fun logExportPrefix(entry: LogEntry): String = when (entry.color) {
  LogColor.ERROR -> "ERROR"
  LogColor.WARN -> "WARN"
  LogColor.SUCCESS, LogColor.NEUTRAL -> "INFO"
}

/**
 * The balloon text for a reload that restarted, or requires restarting, the app; `null` for every other outcome.
 *
 * Reload failures never balloon: [reloadAnnouncement] logs them as a red line coloured from the structured verdict
 * ([reloadAnnouncementSeverity]), and a balloon would only repeat the same text louder. In a session where the tool
 * window was never opened, a failure is then visible only in `idea.log` and `/api/logs`.
 *
 * `restartRequired` is different: it tells the user what HotSwan did to their process, not that an edit failed.
 * The Android shape force-stopped and relaunched the app (running state gone, which would otherwise look like a
 * crash), and the Desktop shape is an instruction to restart the app manually (otherwise the user waits for a
 * reload that is not coming). It is a WARNING, throttled, and goes through [HotSwanNotifier], so the IDE's
 * Notifications settings can switch it off.
 *
 * Pure, so the absence of other balloons is unit-tested.
 */
internal fun restartRequiredNotice(result: HotReloadService.Result): String? {
  if (!result.restartRequired) return null
  // `restartRequired` covers three shapes (`buildRestartResult`): the Android leg is relaunched via adb, the Desktop
  // leg must be restarted by the user, and the defensive `NONE` branch restarts nothing. The router's message says
  // which, so the headline is taken from it.
  val relaunched = result.message.contains("app relaunched")
  val headline = if (relaunched) {
    "HotSwan restarted your app"
  } else {
    "HotSwan could not hot-reload this edit and your app needs a restart"
  }
  return "$headline: the edit changed a class shape hot reload cannot swap in place. ${result.message}"
}

/**
 * Whether a restart balloon is due, given when the last one fired, so a save storm against a shape-changing edit
 * produces one notification. Pure for testing.
 *
 * `lastMs == 0L` (nothing has fired yet) is always due, including at an epoch-adjacent clock.
 */
internal fun restartBalloonDue(lastMs: Long, nowMs: Long): Boolean =
  lastMs == 0L || nowMs - lastMs >= HotSwanService.RESTART_BALLOON_THROTTLE_MS

/**
 * The line a save gets when the reload it would start cannot start yet.
 *
 * A multi-platform reload holds [ReloadState.RELOADING] for as long as its slowest leg. Saves in that window are
 * queued and drained on completion; this note distinguishes "queued, it goes as soon as the current reload
 * finishes" from a wedged plugin, as the resource path's `"Resource change deferred (...)"` does.
 *
 * Once per busy window: [alreadyDeferred] is whether the deferred queue was non-empty before this batch was added,
 * so a window of autosaves costs one line. Every drain empties the queue, which re-arms the notice.
 *
 * The colour is stated at the call site (`LogEntry(severity = LogColor.NEUTRAL)`), not derived from this sentence,
 * because part of it is the user's file names (an `Error.kt` would otherwise colour it red). The wording also
 * avoids `failed` / `error` / `ignored` / `skipped`: this is a progress note, not a refusal.
 */
internal fun deferredSaveNotice(changedFiles: List<String>, alreadyDeferred: Boolean): String? {
  if (changedFiles.isEmpty() || alreadyDeferred) return null
  val names = changedFiles.map { it.substringAfterLast('/') }.distinct().sorted()
  val shown = if (names.size <= 3) {
    names.joinToString(", ")
  } else {
    names.take(3).joinToString(", ") + ", +${names.size - 3} more"
  }
  return "queued ($shown) — a reload is still running; this edit goes as soon as it finishes. " +
    "Keep editing: further saves join the same queue silently."
}

/**
 * The notice for the one case where [deferredSaveNotice]'s promise is not kept.
 *
 * `stop()` clears `deferredChanges` and `start()` does not replay them, reached by Stop/Toggle,
 * `autoRestartOnBuildConfigChange = true`, and the build-config balloon's "Restart HotSwan" action. The clear is
 * deliberate (a session restarted because the build config changed must not replay saves planned against the old
 * configuration), so the user is told instead; the count suffices, since the files were named when queued.
 *
 * `null` for an empty queue: a plain Stop gains no line.
 */
internal fun discardedDeferredNotice(queuedCount: Int): String? =
  if (queuedCount <= 0) {
    null
  } else {
    "$queuedCount queued save(s) will not be reloaded — HotSwan is stopping. " +
      "Save them again once it is watching."
  }

/** What a reload's completion owes a build-config change that arrived while it was in flight. */
internal enum class DeferredBuildConfigAction {
  /** Nothing was deferred. */
  NONE,

  /** `autoRestartOnBuildConfigChange = false` (the default): tell the user, restart nothing. */
  BALLOON,

  /** `autoRestartOnBuildConfigChange = true`: the user asked for the restart, so do it. */
  RESTART,
}

/**
 * What a reload's completion does about a build-config change that arrived while it was in flight.
 *
 * `onBuildConfigChanged` defers when a reload is in flight: it sets `pendingBuildConfigRestart`, logs "Deferring
 * build config restart until current operation completes", and returns; every reload completion path must then
 * act on the flag. Pure so the branch is testable without an IDE; the wiring is pinned separately by a source
 * scan.
 */
internal fun deferredBuildConfigAction(pending: Boolean, autoRestart: Boolean): DeferredBuildConfigAction =
  when {
    !pending -> DeferredBuildConfigAction.NONE
    autoRestart -> DeferredBuildConfigAction.RESTART
    else -> DeferredBuildConfigAction.BALLOON
  }

interface HotSwanStateListener {
  fun onStateChanged(state: ReloadState)
  fun onLogEntry(entry: LogEntry)
  fun onConnectionChanged(connected: Boolean, deviceSerial: String, localPort: Int) {}
  fun onWarmUpChanged(warming: Boolean) {}
  /**
   * Dispatch-counter telemetry tick. Fired ~every 2s while the app is connected.
   * `rateHz` is the derivative of `snapshot.total` between the previous and current
   * poll, in dispatches-per-second (0.0 on first sample / counter reset).
   */
  fun onStatsUpdate(snapshot: StatsSnapshot, rateHz: Double) {}

  /**
   * Per-leg liveness, fired from the same ~2.5s connection poll as [onConnectionChanged] and always before it, so a
   * listener rendering the connection line can read the leg state it just received. Tells the user which selected
   * target is not running, beyond a bare "READY, Please run your app".
   *
   * @param deadLeg `android`, `desktop`, `android+desktop`, or `""` when every selected leg is up.
   * @param desktopLegAlive the Desktop (JVM) leg answered on [DESKTOP_INTERPRETER_PORT]. Distinct from `connected`:
   *   with a mixed selection the Android app decides `connected`, yet a live desktop leg still reloads and still
   *   reports telemetry.
   */
  fun onLegLivenessChanged(deadLeg: String, desktopLegAlive: Boolean) {}
}

/**
 * A pre-reload screen capture started ahead of the reload it is meant to precede, with the instant it
 * was started so a stale arm can be told from a live one.
 */
private class ArmedBeforeShot(val armedAtMs: Long, val deferred: Deferred<TimedScreenshot?>)

/**
 * How long an armed "before" capture may wait for its reload before it stops being that reload's screen.
 *
 * The arm is followed immediately by the trigger, so the real gap is well under a second. This bound is for an arm
 * whose reload never ran (refused at the gate, superseded by another save): the shot is then discarded and a fresh
 * one taken, so a screen the user has since left is never filed as an edit's "before".
 */
internal const val ARMED_BEFORE_SHOT_MAX_AGE_MS: Long = 15_000L

/**
 * Wall-clock budget for the `simctl launch` half of [HotSwanService.runIosRelaunch]: a cold app launch is slower than
 * the [SIMCTL_TIMEOUT_MS] query budget.
 */
private const val IOS_RELAUNCH_TIMEOUT_MS: Long = 30_000L

/**
 * Project-scope orchestrator for Compose HotSwan. Owns the IDE side of the interpreter hot-reload pipeline: file
 * watcher, then [HotReloadService] (the Gradle `hotReload<Variant>` push to the running app's `HotSwanV2Server`).
 */
@Service(Service.Level.PROJECT)
class HotSwanService(private val project: Project) : Disposable {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val listeners = CopyOnWriteArrayList<HotSwanStateListener>()
  val snapshotManager = SnapshotManager(HotSwanSettings.getInstance(project))
  val inspectorManager = InspectorManager()

  /**
   * This reload was triggered by the HTTP bridge (MCP / agent), which wants the before/after pair.
   *
   * A bridge-driven reload captures the pair regardless of the tool window's capture toggle, and `/api/reload`
   * returns the resulting `snapshotId`, so `hotswan_screen_delta` works without `hotswan_start_snapshot` (whose
   * persisted capture flag would make every later human save pay a screencap).
   *
   * Duplicate-reload suppression is `fileWatcher.suppress`'s job, not this flag's.
   */
  @Volatile var bridgeDrivenReload = false

  /**
   * A pre-reload screen capture started by the caller that is about to trigger a reload, so the shot gets a head
   * start on the reload it must predate. Consumed at most once, by the next reload coroutine
   * ([armBeforeScreenshot]).
   */
  private val armedBeforeShot = AtomicReference<ArmedBeforeShot?>(null)

  /**
   * The snapshot id this reload's pair will carry, resolvable by the bridge once the after-shot has been taken.
   * `null` between reloads and cleared at the start of each one, so `/api/reload` never answers with the previous
   * reload's id.
   */
  @Volatile private var reloadSnapshotId: Deferred<Int?>? = null

  /**
   * The most recent terminal reload outcome, recorded by [onFilesChanged] at each terminal branch and read by the
   * HTTP bridge's `/api/reload` handler, so an external caller learns reloadedCount, nothing-applied,
   * partial-reinstall or restart-required, not just a success bit. `null` until the first reload completes (or if a
   * reload errors before producing an outcome). Written on the reload coroutine, read on the bridge HTTP thread.
   */
  @Volatile var lastReloadResult: ReloadOutcome? = null
    set(value) {
      field = value
      // A recorded outcome ends every save the recording reload admitted. The reload is the coroutine that writes,
      // not "the current one": a cancelled reload still blocked in Gradle can write here after the next reload was
      // admitted, and must not end that reload's saves.
      if (value != null) reloadIdOfCoroutine.get()?.let { saveWatchdog.outcome(it) }
    }

  /** Follows every watched save to its outcome and names the ones that never get one. See [SaveWatchdog]. */
  internal val saveWatchdog = SaveWatchdog()

  /** The [SaveWatchdog] id of the reload whose coroutine is running on this thread, or null. */
  private val reloadIdOfCoroutine = ThreadLocal<Long?>()

  /** Sweeps [saveWatchdog] every [SAVE_WATCHDOG_TICK_MS] while a session runs. */
  private var saveWatchdogJob: Job? = null

  /**
   * The reload state, in an [AtomicReference] so that "may a reload start?" and "a reload has started" can be one
   * operation: the WATCHING to RELOADING transition must be indivisible, or two saves could both read `WATCHING`
   * and both launch a Gradle build against the same Kotlin incremental caches. See [admitReload].
   *
   * Written only by [updateState] and [enterReloading].
   */
  private val stateRef = java.util.concurrent.atomic.AtomicReference(ReloadState.IDLE)

  val state: ReloadState get() = stateRef.get()

  private val bridgeServer = HttpBridgeServer(project)

  /** Returns the bound bridge HTTP port (or null if the server has not started). */
  fun bridgeServerPortOrNull(): Int? = bridgeServer.port.takeIf { it > 0 }

  /** Returns the palette page's bridge token, narrower than the one in bridge.json (null before the server starts). */
  fun bridgeServerPaletteTokenOrNull(): String? = bridgeServer.paletteToken

  internal var fileWatcher: FileChangeWatcher? = null

  /**
   * Ad-hoc adb helper: no persistent device socket is kept, so the bridge surface used by [HttpBridgeServer]
   * (`/api/screenshot`, `/api/devices`, `/api/run`, ...) is a stateless adb shim and each access gets a fresh
   * [DeviceBridge].
   */
  internal val deviceBridge: DeviceBridge?
    get() = DeviceBridge(project) { addLogEntry(it) }

  /** Always empty: no persistent device bridges are kept. */
  internal val deviceBridges: Map<String, DeviceBridge> = emptyMap()

  private var reloadJob: Job? = null

  /**
   * The reload that owns the busy state; see [ReloadOwnership]. A cancelled reload's late park must not re-arm the
   * gate under a reload admitted since, which would start a second build on the same incremental caches.
   */
  private val busyReloadOwner = ReloadOwnership()

  /** Resource reloads own the busy state too; they are not the save watchdog's, so they count down from -2. */
  private val resourceReloadIds = java.util.concurrent.atomic.AtomicLong(ReloadOwnership.NO_OWNER)

  /** Gives the busy state back if [reloadId] still owns it; the caller parks only on `true`. */
  private fun releaseBusyState(reloadId: Long): Boolean = busyReloadOwner.release(reloadId)

  /**
   * A finished reload job that still owns the busy state gives it back, and re-arms the gate if nothing else has;
   * queued saves then drain. Released first, so a job that has ended never keeps ownership whatever the state reads.
   * Used from the job's completion, which runs no `finally` when the job was cancelled before its first dispatch.
   * Cancel and Stop clear ownership first, so this is insurance.
   */
  private fun releaseAtCompletion(reloadId: Long) {
    if (!releaseBusyState(reloadId) || state == ReloadState.IDLE || isArmedForReload(state)) return
    // A throw here would reach the IDE's fatal-error reporter from a completion handler, and leave RELOADING stuck.
    runCatching { returnToWatchingAndProcessDeferred(ReloadState.WATCHING) }.onFailure { e ->
      HotSwanPluginLog.warn("reload $reloadId ended owning the busy state and could not re-arm", e)
      runCatching { logError("HotSwan could not re-arm after a reload ended (${e.message}). Stop and start HotSwan.") }
    }
  }

  private var deferredProcessingJob: Job? = null
  private var connectionPollJob: Job? = null

  /**
   * Streams the booted simulator's hotswan device-log lines into this log: gate reverts, contained interpreted
   * throws, and (with [HotSwanSettings.iosDiagnosticsLogging] on) the full reload trace. Retargeted from the 2.5s
   * connection poll ([startConnectionPolling]); `retarget` is idempotent, so that costs one comparison per tick and
   * no extra process. Stopped by [stop].
   */
  private val iosLogTailer = IosDeviceLogTailer(emit = { addLogEntry(it) })

  /**
   * The session-start iOS compiler pre-warm job (see [maybePrewarmIosCompiler]): a one-shot background Gradle
   * compile that hides the cold-compile cost from the user's first reload. Cancelled on [stop].
   */
  private var prewarmJob: Job? = null

  /**
   * One-shot guard so the iOS pre-warm fires at most once per [start]. Claimed with a CAS in
   * [maybePrewarmIosCompiler] (before the background launch) and cleared by [armIosPrewarm] / [disarmIosPrewarm] so
   * the next session pre-warms again. Atomic because the decision is re-taken on every connection-poll tick, and a
   * Stop and Start racing a tick could otherwise double-fire a Kotlin/Native compile.
   */
  private val iosPrewarmFired = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Whether [maybePrewarmIosCompiler] may launch; the pre-warm's twin of [IosDeviceLogTailer]'s `accepting` latch.
   * The poll that drives the pre-warm is a coroutine, so `cancel()` only lands at its next suspension point, and a
   * tick already inside the loop body could otherwise launch a Gradle compile after [stop], leaving a Kotlin/Native
   * link running with nothing to reap it. Set by [armIosPrewarm], latched closed by [disarmIosPrewarm].
   */
  @Volatile private var iosPrewarmAccepting: Boolean = false

  /**
   * One-shot so the "no booted simulator, pre-warm deferred" note is said once per session, not on every 2.5s
   * tick. Cleared with the rest of the pre-warm arming.
   */
  @Volatile private var iosPrewarmDeferralAnnounced: Boolean = false
  @Volatile var isWarmingUp: Boolean = false
    private set
  private val deferredChanges = ConcurrentLinkedQueue<String>()

  /**
   * Latest dispatch-counter snapshot, cached from the [statsPoller] fan-out so the bridge's `/api/stats` can serve
   * it. `null` until the first successful poll. Written on the poller coroutine, read on the bridge HTTP thread.
   */
  @Volatile var lastStatsSnapshot: StatsSnapshot? = null
    private set
  @Volatile var lastStatsRateHz: Double = 0.0
    private set

  /**
   * Serial of the leg live telemetry follows ([DESKTOP_DEVICE_SERIAL] for a JVM-desktop app), or "" when nothing is
   * up. Written on the connection-poll coroutine, read by the stats poller, so telemetry probes the right server
   * port. This is [ConnectionPollDecision.telemetrySerial], which can name the Desktop leg while the connection
   * indicator is disconnected because a co-selected Android app is down.
   */
  @Volatile private var activeConnectionSerial: String = ""

  /**
   * The server port for the active connection: the desktop port for the desktop pseudo-device, the discovered
   * reload-server port for an iOS simulator, else the Android forward port.
   */
  private fun activeServerPort(): Int = when {
    activeConnectionSerial == DESKTOP_DEVICE_SERIAL -> DESKTOP_INTERPRETER_PORT
    // The iOS simulator's Kotlin/Native server answers the `0x13` stats frame StatsPoller speaks. A null resolution
    // means 0, i.e. no snapshot and no readout.
    activeConnectionSerial.startsWith(IOS_SERIAL_PREFIX) ->
      resolveIosStatsPort(
        udid = activeConnectionSerial.removePrefix(IOS_SERIAL_PREFIX),
        configuredBundleId = HotSwanSettings.getInstance(project).iosBundleId,
        cache = iosStatsBundleIdCache,
      ) ?: 0
    // Android telemetry probes the host-local forward port (8640+) a reload established, not the fixed 8601, which a
    // running iOS simulator may hold.
    else -> HotReloadService.getInstance(project).androidConnectPort()
  }

  /**
   * Auto-detected iOS bundle ids for the stats port, per UDID. Its own map: [resolveIosStatsPort] evicts a
   * discovered id whose container lookup fails, and telemetry must never evict an entry the reload path relies on.
   */
  private val iosStatsBundleIdCache: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

  /**
   * Dispatch-counter telemetry poller. Started when the app is observed connected, stopped when it disconnects.
   * Fans incoming [StatsSnapshot]s out to listeners via [HotSwanStateListener.onStatsUpdate]. One instance per
   * service; the poll job inside is restartable.
   */
  private val statsPoller = StatsPoller(
    portProvider = { activeServerPort() },
  ).apply {
    addListener { snapshot, rateHz ->
      lastStatsSnapshot = snapshot
      lastStatsRateHz = rateHz
      listeners.forEach { runCatching { it.onStatsUpdate(snapshot, rateHz) } }
    }
  }
  @Volatile private var statsPollerActive: Boolean = false
  @Volatile private var pendingBuildConfigRestart = false
  private var buildConfigNotification: Notification? = null

  init {
    // Start the HTTP bridge server on project open, regardless of the watcher state.
    try {
      bridgeServer.start()
      val basePath = project.basePath
      val token = bridgeServer.token
      if (basePath != null && token != null) {
        BridgeFileManager.writeBridgeFile(basePath, bridgeServer.port, token, project.name)
      }
    } catch (e: Exception) {
      // Best effort: the IDE works without the bridge, but the MCP server cannot reach this project.
      HotSwanPluginLog.warn("HTTP bridge did not start; the HotSwan MCP server cannot reach this project", e)
    }
  }

  fun addListener(listener: HotSwanStateListener) { listeners.add(listener) }
  fun removeListener(listener: HotSwanStateListener) { listeners.remove(listener) }

  /**
   * Serials actively targeted. Written on the EDT (start/stop and [onDeviceSelectionChanged]) and read on the
   * connection-poll coroutine.
   */
  @Volatile
  private var activeDeviceSerials: List<String> = emptyList()

  /**
   * The Android reach notice's cadence: once per situation, never once per save.
   *
   * The Android targets this was last said for ([HotReloadService.androidReloadTargetSerials], the selection
   * intersected with `adb devices`, in push order), or `null` when nothing has been said this session.
   * [singleAndroidTargetNotice] reports a lasting property of the session (two phones attached, only one
   * reloaded), so the situation is the key, as [iosLiteralSkipSituation] is for the iOS skip note: plug a device in,
   * unplug one, or change the selection and the next save says the new thing; keep typing and it stays quiet.
   *
   * Stored even when the notice is `null` (0 or 1 device), which is what makes A,B then A then A,B say it the second
   * time. Cleared by [stop], so a new session says it once again.
   */
  @Volatile
  private var androidReachSaidFor: List<String>? = null

  /**
   * Says [singleAndroidTargetNotice] for [androidTargets] if this situation has not already been reported.
   *
   * The severity is stated (WARN): nothing in the sentence matches [classifyLogColor]'s keywords, so an unflagged
   * line would render neutral. Amber, not red: one device reloading is correct behaviour, but part of the edit is
   * not live on the other. WARN is also mirrored into `idea.log` by `HotSwanPluginLog`.
   */
  private fun noteAndroidReloadReach(androidTargets: List<String>) {
    if (androidTargets == androidReachSaidFor) return
    androidReachSaidFor = androidTargets
    singleAndroidTargetNotice(androidTargets)
      ?.let { addLogEntry(LogEntry(message = it, severity = LogColor.WARN)) }
  }

  /**
   * Called by the tool window when the user changes the device selection mid-session (while WATCHING). The reload
   * plan is re-read from [HotSwanSettings.getSelectedSerials] on every edit, so the new selection already takes
   * effect on the next reload; this re-points [activeDeviceSerials] so screenshots follow the new target. The
   * connection indicator is poll-driven, and the desktop / `iossim:` / Android serial namespaces are disjoint, so
   * [activeConnectionSerial] is not cleared here (that could strand the telemetry port when the next poll sees an
   * unchanged live serial). No-op when IDLE. Called only on an actual selection change.
   */
  fun onDeviceSelectionChanged() {
    if (state == ReloadState.IDLE) return
    val selected = HotSwanSettings.getInstance(project).getSelectedSerials()
    // Like start(): pseudo-devices (Desktop, iossim:) have no adb liveness, so target the real serials for
    // screenshots; fall back to the raw selection when only pseudo-devices are chosen, and to auto-Android when
    // nothing is selected.
    val realSerials = selected.filter { it != DESKTOP_DEVICE_SERIAL && !it.startsWith(IOS_SERIAL_PREFIX) }
    activeDeviceSerials = realSerials.ifEmpty { selected }
    // The line states the selection, which is what the user changed; the Android leg reaches one device per save,
    // which the reach notice reports (see [singleAndroidTargetNotice]).
    log("Device selection changed → now selected: ${if (selected.isEmpty()) "Android (auto)" else selected.joinToString(", ")}")
    // The reach notice is not said here: this runs on the EDT, and its input (the selection intersected with
    // `adb devices`, from `connectedAndroidSerialsCached`) would fork `adb devices` plus a `resolveAdbPath()` on the UI
    // thread on every device popup change. [activeDeviceSerials] is not a substitute, since it is not intersected with
    // `adb devices`. The user's next save says it on the reload path; `AndroidSingleDeviceReachTest` pins that this
    // hook stays fork-free.
  }

  fun start() {
    if (state != ReloadState.IDLE) return
    val settings = HotSwanSettings.getInstance(project)
    // A version banner with the hot-reload server port, so the log shows which plugin build is running.
    log("Compose HotSwan ${BuildConfig.VERSION} — starting (hot-reload server port ${settings.v2HotReloadPort})")

    // The reload plan is derived first because the Android bootstrap below is gated on it (see
    // [bootstrapAndroidAppModule]). It is pure and settings-only, so computing it before the adb round trip is free.
    val selectedSerials = settings.getSelectedSerials()
    // A Desktop-only session has no adb device (the "desktop" pseudo-serial is never in `adb devices`), so a live
    // in-process desktop server counts as a valid watch target and the file watcher still arms.
    val plan = planReloadTargets(selectedSerials)

    bootstrapAndroidAppModule(settings, plan)

    // Device selection: the selected devices from settings, filtered to those actually connected.
    val tempBridge = DeviceBridge(project) { addLogEntry(it) }
    val connectedDevices = tempBridge.listDevices()
    val desktopReachable = plan.includeDesktop && isDesktopServerReachable(DESKTOP_INTERPRETER_PORT)
    if (selectedSerials.isNotEmpty()) {
      // The `iossim:<UDID>` pseudo-serials are never in `adb devices`, so they are not "missing real devices" below;
      // they are filtered out with the Desktop pseudo-device.
      val validSerials = selectedSerials.filter { it in connectedDevices }
      when {
        validSerials.isNotEmpty() -> {
          activeDeviceSerials = validSerials
          if (validSerials.size < selectedSerials.size) {
            // Desktop and iOS simulators are expected to be absent from adb; only warn about real devices.
            val missingReal = (selectedSerials - validSerials.toSet())
              .filter { it != DESKTOP_DEVICE_SERIAL && !it.startsWith(IOS_SERIAL_PREFIX) }
            if (missingReal.isNotEmpty()) log("Saved device(s) not connected: ${missingReal.joinToString(", ")}")
          }
        }
        // The "use whatever device is connected" fallback is an Android recovery, gated on Android intent so a
        // Desktop/iOS-only selection is not taken over by an idle unselected emulator.
        connectedDevices.isNotEmpty() && plan.includeAndroid -> {
          activeDeviceSerials = connectedDevices
          log("Saved devices not available — using ${connectedDevices.size} connected device(s)")
        }
        desktopReachable -> {
          // Desktop-only: no adb device, but a live JVM-desktop server; arm the watcher for it.
          activeDeviceSerials = emptyList()
          log("No adb device — watching for the Desktop (JVM) app on 127.0.0.1:$DESKTOP_INTERPRETER_PORT")
        }
        plan.includeIos -> {
          // iOS-simulator-only: no adb device; arm the watcher so a save to commonMain/iosMain fires the Gradle warm
          // restart (`hotswanReloadIosSimulatorArm64`) on the selected booted simulator.
          activeDeviceSerials = emptyList()
          log("No adb device — watching for iOS-simulator edits")
        }
        else -> {
          logError("No connected devices found. Connect a device and try again.")
          return
        }
      }
    } else {
      if (connectedDevices.isEmpty()) {
        logError("No connected devices found. Connect a device and try again.")
        return
      }
      activeDeviceSerials = connectedDevices
      settings.setSelectedSerials(connectedDevices)
    }
    // The session's device inventory, true of all N. Which of them a reload reaches is the notice below: the Android
    // leg reloads one device.
    log("Selected ${activeDeviceSerials.size} device(s): ${activeDeviceSerials.joinToString(", ")}")
    // `activeDeviceSerials` is already the selection intersected with `adb devices` in every branch above, so
    // [androidSerialsIn] needs no second `adb devices` fork.
    noteAndroidReloadReach(androidSerialsIn(activeDeviceSerials))

    // Verify the configured Application ID exists on the device. Skipped for a Desktop-only session (no adb device).
    if (settings.appPackageName.isNotEmpty() && activeDeviceSerials.isNotEmpty()) {
      val resolved = tempBridge.resolvePackageName(settings.appPackageName, activeDeviceSerials.firstOrNull() ?: "")
      if (resolved != null && resolved != settings.appPackageName) {
        log("Auto-resolved Application ID: ${settings.appPackageName} → $resolved")
        settings.appPackageName = resolved
      }
    }

    updateState(ReloadState.WATCHING)

    // Make the session's first save eligible for the literal fast path. The analyzer's baselines are in memory, so
    // on a cold IDE it has nothing to diff the first edit against. The pre-edit text is filled in from the manifests
    // the compiler wrote, only where the file still hashes to what its manifest claims (see
    // [LiteralDiffAnalyzer.seedBaselinesFromCompiledSources]). Background and best-effort: a project that has never
    // been built seeds nothing.
    project.basePath?.let { basePath ->
      scope.launch(Dispatchers.IO) {
        try {
          val report = com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer
            .primeBaselines(basePath, literalBaselineStore())
          if (report.total > 0) {
            log(
              "literal baselines primed from the last build: ${report.total} file(s)" +
                if (report.fromRecords > 0) ", ${report.fromRecords} from the last session's literal edits" else "",
            )
          }
          if (report.staleRecords > 0) {
            log(
              "literal baselines: ${report.staleRecords} file(s) literal-edited last session were rebuilt since; " +
                "their first save takes the structural reload",
            )
          }
          report.unreadableRecords.firstOrNull()?.let { log("literal baselines: a saved record was skipped ($it)") }
        } catch (e: Exception) {
          // Priming must never affect the session it speeds up, but say that it did not run.
          log("literal baselines were not primed: ${e.message}")
        }
      }
    }

    // Pre-warm the iOS Kotlin/Native compiler and Gradle daemon so the session's first reload takes the warm path.
    // The IDE keeps the daemon alive, so only the first reload is cold, and one throwaway compile-only task hides
    // that cost. iOS-inclusive sessions only, at most once per start(), background and best-effort.
    //
    // start() only arms it; the connection poll below fires it, because the decision needs to know whether a
    // selected simulator is booted (see [maybePrewarmIosCompiler] / [liveIosSimulatorTarget]). Armed before the poll
    // starts so its first tick can fire.
    armIosPrewarm()

    // The literal fast path's iOS skip note is said once per situation, so a new session may say it once more (see
    // [HotReloadService.forgetIosLiteralSkipAnnouncement]).
    HotReloadService.getInstance(project).forgetIosLiteralSkipAnnouncement()

    // Poll `adb shell pidof <appPackageName>` so the tool-window indicator reflects the app's liveness ("WATCHING"
    // vs "READY please run your app"). Stops when `stop()` cancels [connectionPollJob].
    startConnectionPolling()

    fileWatcher = FileChangeWatcher(
      project,
      onFilesChanged = { onFilesChanged(it) },
      onResourcesChanged = { onResourcesChanged(it) },
      onBuildConfigChanged = { onBuildConfigChanged(it) },
      onLog = { addLogEntry(it) },
      onKotlinSeen = { writes, dropped -> saveWatchdog.seen(writes, saveWatchdogNowMs(), dropped) },
      // Re-read the selection instead of capturing `plan`: the device selection can change mid-session (see
      // [onDeviceSelectionChanged]). Only gates the iOS "rebuild from Xcode" notice, so a miss is never worse than
      // silence.
      iosLegSelected = {
        runCatching {
          planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials()).includeIos
        }.getOrDefault(false)
      },
    )
    fileWatcher?.start()
    // A save seen between a Stop's discard and its watcher shutting down belongs to no session.
    saveWatchdog.discardAll()
    saveWatchdogJob?.cancel()
    saveWatchdogJob = scope.launch {
      while (isActive) {
        delay(SAVE_WATCHDOG_TICK_MS)
        reportSaveAlerts(saveWatchdog.sweep(saveWatchdogNowMs()))
      }
    }

    log("Watching for changes...")

    // Arm the iOS reload tracer and the reload-delta tier from the stored settings. HotSwan owns no app launch (Xcode
    // does), so the session boundary is the hook (see [shouldArmIosSimulatorEnvAtSessionStart]). Both variables live
    // in the one app process, so they are decided together. Async inside, so `start()` never blocks on `simctl`.
    if (shouldArmIosSimulatorEnvAtSessionStart(
        settings.iosDiagnosticsLogging,
        settings.iosNativeBlocks,
        plan.includeIos,
      )
    ) {
      // Session start arms through `launchctl setenv`, which every later launch inherits, including Xcode's: no
      // terminate and no relaunch, so a running app keeps running. The settings-dialog transition still relaunches,
      // because there the user is asking the running app to change. See [buildIosSimulatorEnvArmPlan].
      armIosSimulatorEnvForLaterLaunches(settings.iosDiagnosticsLogging, settings.iosNativeBlocks)
    }

    // First-run onboarding: show setup guidance if all settings are defaults.
    if (settings.appModulePath == ":app" && settings.mainActivity.isEmpty() && settings.buildVariant.isEmpty()) {
      showBalloon("HotSwan is watching for changes. If needed, set the App Module Path and Application ID in Settings → Tools → Compose HotSwan.")
    }
  }

  /**
   * Bumped on every [armIosPrewarm], i.e. on every Start. A pre-warm job captures it at launch and does nothing once
   * it has moved: `runGradlePrewarm` returns on cancel rather than throwing, and the link pre-warm follows with no
   * suspension point, so a Stop and Start inside the cancellation poll window would otherwise let both sessions'
   * jobs spawn a link (two 4 GiB daemons, two Kotlin/Native links).
   */
  private val iosPrewarmEpoch = java.util.concurrent.atomic.AtomicLong(0)

  /** Arms the session's one pre-warm; see [iosPrewarmAccepting]. Called from [start] before the poll. */
  private fun armIosPrewarm() {
    iosPrewarmEpoch.incrementAndGet()
    iosPrewarmFired.set(false)
    iosPrewarmDeferralAnnounced = false
    iosPrewarmAccepting = true
  }

  /**
   * Latches the pre-warm closed and cancels any in-flight one (which destroys the Gradle process through
   * `runGradlePrewarm`'s `isCancelled` poll). Called by `stop()` and by [onFilesChanged] on the first save.
   *
   * The latch goes down first, so a poll tick that is mid-body either sees it and refuses, or wins the race to
   * publish [prewarmJob] and is then cancelled by the second half of [maybePrewarmIosCompiler]'s double-check.
   */
  private fun disarmIosPrewarm() {
    iosPrewarmAccepting = false
    prewarmJob?.cancel()
    prewarmJob = null
    iosPrewarmFired.set(false)
    iosPrewarmDeferralAnnounced = false
  }

  /**
   * Fires one background compile-only Gradle task to pre-warm the iOS Kotlin/Native compiler and Gradle daemon,
   * hiding the cold-compile cost from the user's first iOS reload. At most once per [start] (the [iosPrewarmFired]
   * CAS, claimed before the launch); background ([Dispatchers.IO]) and best-effort: a miss (no resolvable iOS
   * module, Gradle failure, cancellation) never errors the session. Cancelled on [stop] via [disarmIosPrewarm]. The
   * target is [HotReloadService.resolveIosPrewarmCompileTask].
   *
   * Called from every connection-poll tick, gated by the pure [shouldPrewarmIosOnSimulator] ([shouldPrewarmIos] and
   * [liveIosSimulatorTarget]): a session whose selected simulators are all shut down does not compile for a leg that
   * every save skips, and a simulator booted mid-session is pre-warmed on the next tick.
   *
   * @param liveSimulatorUdid the selected simulator that is booted right now, or `null` when none is:
   *   [liveIosSimulatorTarget]'s answer, from the same tick that aimed the device-log tail.
   */
  private fun maybePrewarmIosCompiler(plan: ReloadPlan, liveSimulatorUdid: String?) {
    if (!iosPrewarmAccepting) return
    if (!shouldPrewarmIosOnSimulator(liveSimulatorUdid, iosPrewarmFired.get(), state)) {
      announceIosPrewarmDeferral(plan, liveSimulatorUdid)
      return
    }
    // Claim the one-shot before the async launch, indivisibly: two ticks (or a tick racing a Stop and Start) must not
    // both start a Kotlin/Native compile.
    if (!iosPrewarmFired.compareAndSet(false, true)) return
    val job = scope.launch(Dispatchers.IO) {
      try {
        val hotReload = HotReloadService.getInstance(project)
        val task = hotReload.resolveIosPrewarmCompileTask()
        if (task == null) {
          log("iOS compiler pre-warm skipped — no iOS-simulator module resolved")
          return@launch
        }
        // Don't compete with a real reload the watcher may have fired while the module was being resolved. Asks
        // [isArmedForReload], not `== WATCHING`: a first save that failed meanwhile parks the service in ERROR, which
        // must not cancel the session's one-shot pre-warm.
        if (!isArmedForReload(state)) return@launch
        val epoch = iosPrewarmEpoch.get()
        for (step in iosPrewarmChain(HotSwanSettings.getInstance(project).iosResidentSaves)) {
          when (step) {
            IosPrewarmStep.WORKER -> maybePrewarmIosWorker(hotReload, task, epoch) { !isActive }
            IosPrewarmStep.COMPILE -> {
              log("pre-warming iOS compiler… ($task)")
              hotReload.runGradlePrewarm(task, isCancelled = { !isActive }) { msg -> log(msg) }
            }
            IosPrewarmStep.LINK -> maybePrewarmIosLink(hotReload, epoch) { !isActive }
          }
        }
      } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
      } catch (e: Throwable) {
        // A pre-warm is a latency optimisation; its failure is never a session error.
        log("iOS compiler pre-warm skipped: ${e.message}")
      }
    }
    prewarmJob = job
    // The second half of the Stop race (see [disarmIosPrewarm]): if the latch went down after this tick read it,
    // [disarmIosPrewarm]'s `prewarmJob?.cancel()` may have run before this job was published, and nothing else would
    // reap it. Both fields are `@Volatile`, so one of the two halves always sees the other.
    if (!iosPrewarmAccepting) job.cancel()
  }

  /**
   * Starts the konan worker, the compiler every iOS delta builds in, before the first save would start it cold.
   *
   * The worker lives in the Gradle daemon; its first job pays the worker's JVM start, the compiler's class loading
   * and a cold JIT. The warm-up compiles one unchanged source the way a resident save compiles its unit, then builds
   * its delta the way a save does, in the daemon the save will use, and writes nothing a save reads. Its place in
   * the chain is [iosPrewarmChain]'s.
   */
  private fun maybePrewarmIosWorker(
    hotReload: HotReloadService,
    compileTask: String,
    epochAtLaunch: Long,
    isCancelled: () -> Boolean,
  ) {
    if (iosPrewarmEpoch.get() != epochAtLaunch || isCancelled() || !iosPrewarmAccepting) return
    if (!isArmedForReload(state)) return
    val task = iosResidentWarmupTaskFor(compileTask) ?: return
    val open = selectedEditorFileOrNull()
    log("pre-warming the iOS delta compiler… ($task${open?.let { ", ${File(it).name} first if the app's build compiled it" }.orEmpty()})")
    hotReload.runGradlePrewarm(
      task,
      isCancelled = { isCancelled() || iosPrewarmEpoch.get() != epochAtLaunch },
      log = { msg -> log(msg) },
      snapshotManifests = false,
      note = ::iosResidentWarmupNote,
      extraArgs = iosWarmupSourceArgs(open),
    )
  }

  /**
   * The file in the focused editor, or null. Asked on the EDT and waited for at most [SELECTED_EDITOR_WAIT_MS]: this runs
   * on a pool thread, and a busy EDT may cost the warm-up its preference, never its start.
   */
  private fun selectedEditorFileOrNull(): String? {
    val answer = java.util.concurrent.CompletableFuture<String?>()
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(
      {
        answer.complete(
          runCatching {
            if (project.isDisposed) null
            else com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedFiles.firstOrNull()?.path
          }.getOrNull(),
        )
      },
      com.intellij.openapi.application.ModalityState.any(),
    )
    return runCatching { answer.get(SELECTED_EDITOR_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
  }

  /**
   * Links the reload framework once, right after the compile pre-warm, so the session's first structural reload
   * does not pay a cold Kotlin/Native link.
   *
   * A compile and a link warm disjoint halves of the toolchain: a `compileKotlin...` task never runs the IR lowering
   * phases a link is made of, so the compile pre-warm leaves the first link cold.
   *
   * Rules:
   *  1. Never deliver. Only the link task runs; the framework is written under `build/bin/...` and nothing copies it
   *     into the simulator.
   *  2. Never cancel the build by killing the gradlew client: the daemon would then force-stop after its grace
   *     period, destroying the warm JVM this exists to create. See [HotReloadService.runGradleIosLinkPrewarm].
   *  3. Never start once a save is in flight. A link takes far longer than the compile pre-warm, and Gradle would
   *     start a second 4 GiB daemon for the user's reload. [isArmedForReload] is false while a reload is running.
   *
   * Off with `-Dhotswan.ios.linkPrewarm=false`.
   */
  private fun maybePrewarmIosLink(
    hotReload: HotReloadService,
    epochAtLaunch: Long,
    isCancelled: () -> Boolean,
  ) {
    // The session that launched this job has been stopped and another started. `runGradlePrewarm` returns on cancel
    // instead of throwing, so a dead job reaches this line with every other guard already restored by the new Start.
    if (iosPrewarmEpoch.get() != epochAtLaunch || isCancelled()) return
    if (!java.lang.Boolean.parseBoolean(System.getProperty("hotswan.ios.linkPrewarm", "true"))) {
      log("iOS link pre-warm disabled (-Dhotswan.ios.linkPrewarm=false) — the first reload pays the cold link")
      return
    }
    if (!iosPrewarmAccepting) return
    // Rule 3: a save landed while the compile pre-warm ran, so the user is already waiting on Gradle. Logged, so
    // "disabled", "declined for a reason" and "did not run" stay distinguishable.
    if (!isArmedForReload(state)) {
      log(
        "iOS link pre-warm skipped: you saved while the compile pre-warm was still running, so your " +
          "reload has the Gradle daemon. The first structural reload therefore pays a COLD Kotlin/Native " +
          "link, which takes several seconds longer than a warm one. It warms itself, so later reloads are unaffected.",
      )
      return
    }
    val task = hotReload.resolveIosPrewarmLinkTask()
    if (task == null) {
      log("iOS link pre-warm skipped — no module declares the Compose iOS entry, so there is no reload framework to link")
      return
    }
    log("pre-warming the iOS linker… ($task)")
    hotReload.runGradleIosLinkPrewarm(
      task,
      iosPrewarmLinkBaseName(System.currentTimeMillis()),
      // Rule 3 is also checked during the link, so a save landing mid-link does not wait it out.
      isCancelled = { isCancelled() || iosPrewarmEpoch.get() != epochAtLaunch || !isArmedForReload(state) },
    ) { msg -> log(msg) }
  }

  /**
   * Says once, and only to a user who has an iOS simulator selected, that the pre-warm is waiting for a boot, so the
   * user knows the first iOS reload will be the cold one. Nothing is said for any other non-firing reason
   * ([shouldPrewarmIosOnSimulator]'s state and one-shot clauses are transient or already fired), so this cannot
   * become a per-tick refrain.
   */
  private fun announceIosPrewarmDeferral(plan: ReloadPlan, liveSimulatorUdid: String?) {
    if (!plan.includeIos || liveSimulatorUdid != null) return
    if (iosPrewarmFired.get() || iosPrewarmDeferralAnnounced) return
    iosPrewarmDeferralAnnounced = true
    log(
      "iOS compiler pre-warm deferred — no selected simulator is booted, so nothing there could use the " +
        "warm path and the compile would only take the Gradle daemon away from the leg you are using. " +
        "It starts by itself moments after you boot one.",
    )
  }

  fun requestInspectorTree() {
    // ERROR is armed: the app is still running and its tree is readable; a failed reload is no reason to refuse an
    // inspector snapshot.
    if (!isArmedForReload(state)) {
      log("Inspector request skipped — state=$state (need WATCHING)")
      return
    }
    // Push the request over the binary frame socket (the same path the hot-reload and literal-patch tasks use). The
    // server walks every running Recomposer's `_knownCompositions` and each composition's `CompositionData`, and
    // replies with a JSON `Messages.InspectorData` payload.
    scope.launch(Dispatchers.IO) {
      val result = HotReloadService.getInstance(project).requestInspectorSnapshot { msg -> log(msg) }
      if (result != null) {
        inspectorManager.updateTree(result)
      }
    }
  }

  fun stop() {
    if (state == ReloadState.IDLE) return
    inspectorManager.stopInspecting()
    log("Stopping HotSwan...")

    // Before the reload is cancelled, so its job's completion finds nothing to name: the stop is the outcome.
    val unreloadedSaves = saveWatchdog.discardAll()
    // A drain a Cancel or a resource push scheduled must not admit the queue into a stopped session.
    deferredProcessingJob?.cancel()
    deferredProcessingJob = null
    // Before the cancel: the stopped reload owns nothing, so its `finally`, which the cancel can run at once, finds no
    // state to park. A restarted session's build waits for this one's child at the build permit.
    busyReloadOwner.forget()
    reloadJob?.cancel()
    reloadJob = null
    // ...and the Gradle build that job is blocked on, as [cancelCurrentReload] does: `Job.cancel()` cannot interrupt
    // `process.waitFor`, so without this a Kotlin/Native link could keep running after the session ended.
    runCatching { HotReloadService.getInstance(project).cancelActiveGradleInvocation() }

    // Cancel any in-flight iOS pre-warm (destroying the Gradle process via the isCancelled poll), latch it closed
    // against a poll tick that may still be in its loop body, and clear the one-shot guard so the next session
    // pre-warms again.
    disarmIosPrewarm()

    pendingBuildConfigRestart = false
    buildConfigNotification?.expire()
    buildConfigNotification = null

    fileWatcher?.stop()
    fileWatcher = null
    saveWatchdogJob?.cancel()
    saveWatchdogJob = null

    connectionPollJob?.cancel()
    connectionPollJob = null
    // Kill the `simctl spawn ... log stream` child with the session: the poll that retargets it is gone as of the line
    // above, so nothing else would reap it.
    runCatching { iosLogTailer.stop() }
    // Reset the connection indicator so a later start() does not show a stale "connected".
    listeners.forEach { it.onConnectionChanged(false, "", 0) }
    activeDeviceSerials = emptyList()
    // Forget what the Android reach notice has said, so a new session states it once again, as
    // [forgetIosLiteralSkipAnnouncement] does for the iOS skip note.
    androidReachSaidFor = null
    // Reset the connection serial and stop the stats poller, so a later desktop-to-android switch does not leave the
    // poller probing a stale port.
    activeConnectionSerial = ""
    if (statsPollerActive) {
      statsPoller.stop()
      statsPollerActive = false
    }
    // The discard is intentional, but the user is told (see [discardedDeferredNotice]). The severity is stated (WARN,
    // amber) because this is a real loss of queued work and must not depend on `classifyLogColor`.
    discardedDeferredNotice(deferredChanges.size)
      ?.let { addLogEntry(LogEntry(message = it, severity = LogColor.WARN)) }
    unreloadedAtStopNotice(unreloadedSaves)?.let { addLogEntry(LogEntry(message = it, severity = LogColor.WARN)) }
    deferredChanges.clear()
    snapshotManager.stopCapturing()
    updateState(ReloadState.IDLE)
    log("HotSwan stopped.")
  }

  /**
   * Hook for IDE Run/Debug completion, called by the [HttpBridgeServer] /api/run callback. Currently a no-op: no APK
   * baseline is captured, since there is nothing to diff against.
   */
  fun onAppRunCompleted() { /* no-op */ }

  fun toggle() { if (state == ReloadState.IDLE) start() else stop() }
  val isRunning: Boolean get() = state != ReloadState.IDLE

  /**
   * Boots the selected iOS simulator, the action behind HotSwan's own "is not booted, boot it" messages.
   *
   * The verdict is read back from the booted list rather than taken from the exit code, because `simctl boot` on an
   * already-booted device fails.
   */
  fun bootIosSimulator() {
    scope.launch {
      val udid = runCatching {
        planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials())
          .takeIf { it.includeIos }?.iosUdids?.firstOrNull()
      }.getOrNull()
      fun isBooted(): Boolean = runCatching {
        DeviceBridge.listBootedSimulators(project).any { it.serial.endsWith(udid.orEmpty()) }
      }.getOrDefault(false)
      val wasBooted = udid != null && isBooted()
      if (udid != null && !wasBooted) simctlBootIosSimulator(udid)
      log(iosBootActionNote(udid, wasBooted, booted = udid != null && (wasBooted || isBooted())))
    }
  }

  /**
   * Boots a simulator, bounded. Its own function so [BoundedSpawnWiringTest] can name it: a `simctl` fork that reads
   * its own stream would make the deadline unenforceable.
   */
  private fun simctlBootIosSimulator(udid: String) {
    runCommandBounded(
      ProcessBuilder("xcrun", "simctl", "boot", udid).redirectErrorStream(true),
      SIMCTL_TIMEOUT_MS,
    )
  }

  /**
   * Relaunches the selected iOS simulator's app: the remedy the product's own messages name
   * (`iosContainmentPressureSuffix`'s "relaunch to reset it"), and the action that re-arms the delta tier after a full
   * leg has latched `delta-superseded`.
   *
   * Relaunches with the current toggles, read from [HotSwanSettings] at the moment of the click: the plan sets the
   * DIAG and native-blocks switches as launch env, so defaults would silently change settings nobody touched.
   *
   * Off the EDT: `simctl terminate` and `simctl launch` are process spawns.
   */
  fun relaunchIosApp() {
    scope.launch {
      val settings = HotSwanSettings.getInstance(project)
      val udid = runCatching {
        planReloadTargets(settings.getSelectedSerials()).takeIf { it.includeIos }?.iosUdids?.firstOrNull()
      }.getOrNull()
      val bundleId = udid?.let {
        runCatching { HotReloadService.getInstance(project).iosBundleIdFor(it, settings.iosBundleId) }
          .getOrDefault("")
      }.orEmpty()
      val plan = udid?.takeIf { bundleId.isNotBlank() }?.let {
        buildIosDiagRelaunchPlan(it, bundleId, settings.iosDiagnosticsLogging, settings.iosNativeBlocks)
      }
      val relaunched = plan != null && runCatching { runIosRelaunch(plan) }.getOrDefault(false)
      log(iosRelaunchActionNote(udid, bundleId, relaunched))
    }
  }

  /**
   * Makes [HotSwanSettings.iosDiagnosticsLogging] and [HotSwanSettings.iosNativeBlocks] take effect on the running
   * app, called from the settings dialog's `apply()`.
   *
   * The runtime reads these variables (`HOTSWAN_DIAG`, `HOTSWAN_NATIVE_BLOCKS`) from the C environment once, so a
   * running app must be relaunched; HotSwan does it via `xcrun simctl terminate` and `xcrun simctl launch` with
   * `SIMCTL_CHILD_*` variables, which `simctl` forwards to the child with the prefix stripped. With no selected
   * simulator or no resolvable bundle id it relaunches nothing and says so ([iosDiagToggleNote]), since the setting
   * still applies at the next launch. Runs off the EDT.
   */
  fun applyIosSimulatorEnvSettings(diagEnabled: Boolean, nativeBlocksEnabled: Boolean) {
    scope.launch {
      // The `<udid> to <bundleId>` to relaunch, or null when there is nothing to relaunch (iOS not selected, no
      // simulator, or an unresolvable bundle id), in which case the note says so instead of claiming a relaunch.
      val target = runCatching {
        val settings = HotSwanSettings.getInstance(project)
        val udid = planReloadTargets(settings.getSelectedSerials())
          .takeIf { it.includeIos }?.iosUdids?.firstOrNull() ?: return@runCatching null
        udid to HotReloadService.getInstance(project).iosBundleIdFor(udid, settings.iosBundleId)
      }.getOrNull()
      val bundleId = target?.second.orEmpty()
      val plan = target?.let { buildIosDiagRelaunchPlan(it.first, bundleId, diagEnabled, nativeBlocksEnabled) }
      val relaunched = plan != null && runCatching { runIosRelaunch(plan) }.getOrDefault(false)
      // One relaunch, one line. The delta clause is empty when that switch is off (see [iosNativeBlocksNoteClause]).
      log(
        iosDiagToggleNote(diagEnabled, relaunched, bundleId) +
          iosNativeBlocksNoteClause(nativeBlocksEnabled, relaunched, bundleId),
      )
    }
  }

  /**
   * Arms both simulator environment variables for every app launched from now on, without disturbing the one that
   * is running. The session-start counterpart of [applyIosSimulatorEnvSettings].
   *
   * Silent on success: nothing visible happened to the developer's app. A failure is logged, because then the tier
   * is off for a reason the user cannot otherwise see.
   */
  private fun armIosSimulatorEnvForLaterLaunches(diagEnabled: Boolean, nativeBlocksEnabled: Boolean) {
    scope.launch {
      val udid = runCatching {
        planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials())
          .takeIf { it.includeIos }?.iosUdids?.firstOrNull()
      }.getOrNull() ?: return@launch
      val plan = buildIosSimulatorEnvArmPlan(udid, diagEnabled, nativeBlocksEnabled) ?: return@launch
      for (command in plan) {
        // Runs on every iOS session Start, so a wedged CoreSimulator must not hold this coroutine (and the `simctl`
        // child): [runCommandBounded] bounds both the read and the wait.
        val outcome = runCommandBounded(
          ProcessBuilder(command).redirectErrorStream(true),
          SIMCTL_TIMEOUT_MS,
        )
        // Not `!succeeded`: a simulator that is not booted rejects the arming command, which is not news. A fork
        // that could not run, or had to be killed, is.
        when (outcome.exitCode) {
          COMMAND_NOT_SPAWNED ->
            log("HotSwan: could not arm the iOS simulator environment (${outcome.output})")
          COMMAND_TIMED_OUT ->
            log(
              "HotSwan: could not arm the iOS simulator environment — `simctl` did not answer within " +
                "${SIMCTL_TIMEOUT_MS / 1000}s and was stopped",
            )
        }
      }
    }
  }

  /**
   * Runs an [IosDiagRelaunchPlan]: terminate (a not-running app exits non-zero, which is ignored), then launch.
   * `true` only when the launch succeeded, so the caller's note cannot claim a relaunch that did not happen.
   */
  private fun runIosRelaunch(plan: IosDiagRelaunchPlan): Boolean {
    // Both forks go through [runCommandBounded]. The launch needs it most: `redirectErrorStream(true)` with no reader
    // would fill the pipe buffer on a chatty `simctl launch` and block the child until the timeout.
    runCommandBounded(ProcessBuilder(plan.terminate).redirectErrorStream(true), SIMCTL_TIMEOUT_MS)
    val pb = ProcessBuilder(plan.launch).redirectErrorStream(true)
    plan.clearEnv.forEach { pb.environment().remove(it) }
    plan.env.forEach { (k, v) -> pb.environment()[k] = v }
    return runCommandBounded(pb, IOS_RELAUNCH_TIMEOUT_MS).succeeded
  }

  /**
   * Cancels the reload in flight, including the Gradle build it is parked on.
   *
   * The reload body is blocking code down to `process.waitFor(...)` with no suspension point, so `reloadJob.cancel()`
   * alone cannot stop the build. Kill first, publish WATCHING second: the kill is a `SIGTERM` that returns
   * immediately (this runs on the EDT, from the Cancel button), so the gate is re-armed only after the build has been
   * told to stop.
   *
   * A build told to stop may still be running, so the next save's build waits for that child at
   * [HotReloadService]'s build permit, which is what makes an immediate re-arm safe; a cancel before the spawn
   * refuses the spawn ([ReloadJobOfThread]). The cancelled reload owns nothing from here, so its late park finds
   * nothing, and the saves queued behind it go next.
   */
  fun cancelCurrentReload() {
    // Before the cancel: the cancelled job's completion would otherwise name what it admitted and never ended, and a
    // user's cancel is not a loss.
    saveWatchdog.discardInFlight()
    // Forgotten before the job is cancelled (its `finally` can run at once); the job is cancelled before its child,
    // so a child registered in between is born cancelled (see [GradleChildRegistry.register]).
    busyReloadOwner.forget()
    reloadJob?.cancel()
    reloadJob = null
    val stopped = runCatching {
      HotReloadService.getInstance(project).cancelActiveGradleInvocation()
    }.getOrDefault(false)
    if (state != ReloadState.IDLE) {
      // The clause is added only when a live build really was signalled, so the log never claims a stop that did
      // not happen.
      log("Reload cancelled by user" + if (stopped) " — stopping the Gradle build" else "")
      // ...and the saves that queued behind the cancelled reload go next.
      returnToWatchingAndProcessDeferred(ReloadState.WATCHING)
    }
  }

  fun triggerReload(files: List<String>) {
    if (state == ReloadState.IDLE) return
    onFilesChanged(files)
  }

  /**
   * The Hot Reload action's press on [file], handled like a save in this session. Logged first: a press queued behind
   * a reload that already queued a save produces no deferral notice, and a press must never leave no trace.
   */
  fun triggerManualReload(file: String) {
    if (state == ReloadState.IDLE) return
    log("Hot Reload pressed: ${file.substringAfterLast('/')}")
    onFilesChanged(listOf(file))
  }

  private fun onFilesChanged(changedFiles: List<String>) {
    // [enterReloading]: the arm check and the RELOADING publish are one CAS, so the branch below is all a second
    // save can reach while this reload is in flight, including during the screenshot. The
    // predicate is [isArmedForReload]'s: ERROR is armed, since only a completing reload drains `deferredChanges`
    // and `== WATCHING` would swallow every save after a failure. A second build after a cancel or a restart waits at
    // the build permit instead (see [admitReload]).
    if (!enterReloading()) {
      // ...and say so, once per busy window. The queue is read before the add, which makes the notice the first
      // deferral's alone. See [deferredSaveNotice].
      val notice = deferredSaveNotice(changedFiles, !deferredChanges.isEmpty())
      deferredChanges.addAll(changedFiles)
      notice?.let { addLogEntry(LogEntry(message = it, severity = LogColor.NEUTRAL)) }
      saveWatchdog.queued(saveLedgerPaths(changedFiles, project.basePath), saveWatchdogNowMs())
      return
    }
    val reloadId = saveWatchdog.admitted(
      saveLedgerPaths(changedFiles, project.basePath),
      saveWatchdogNowMs(),
      System.currentTimeMillis(),
    )
    busyReloadOwner.own(reloadId)

    reloadJob?.cancel()
    // The gate only admits from an armed state, published after a Gradle invocation returns, so nothing should still
    // be building here. If a leftover child of this session is alive, it is the two-builds-on-one-incremental-cache
    // hazard, so it is stopped. A manual build's child is the user's; this reload's build waits for it at the build
    // permit instead.
    runCatching { HotReloadService.getInstance(project).cancelActiveGradleInvocation() }
    // Once a save has arrived the pre-warm has no purpose left this session, so it is disarmed: `runGradlePrewarm`
    // polls `isCancelled`, and its child is not registered, so `cancelActiveGradleInvocation` above cannot reach it.
    // Latching also closes the publish race, via the double-check in [maybePrewarmIosCompiler].
    disarmIosPrewarm()
    // [ReloadJobOfThread]: the Gradle spawn under this body refuses a reload that has been cancelled.
    reloadJob = scope.launch(reloadIdOfCoroutine.asContextElement(reloadId) + ReloadJobOfThread) {
      try {
        // A fresh reload supersedes any prior terminal outcome; clear it so the bridge reads health="unknown"
        // rather than a stale result if this reload errors early.
        lastReloadResult = null
        // Likewise the snapshot id: `/api/reload` must never hand back the previous reload's pair. It is assigned only
        // by [captureSnapshotPair], so a terminal branch that produces no pair leaves it null and the reply says why.
        reloadSnapshotId = null

        val fileNames = changedFiles.joinToString(", ") { it.substringAfterLast('/') }
        log("Detected: $fileNames modified")

        val settings = HotSwanSettings.getInstance(project)
        val hotReload = HotReloadService.getInstance(project)

        // A reload is about to run and it will reach one Android device. The EDT sites ([start],
        // [onDeviceSelectionChanged]) catch the situation when the user creates it; this one catches it however it
        // arose (a device plugged in mid-session, a selection written into Settings, a bridge-driven reload). It uses
        // the shared `adb devices` memo and is silent unless the situation changed.
        noteAndroidReloadReach(hotReload.androidReloadTargetSerials())

        // The "before" capture runs as a sibling coroutine so it is not on the critical path: the reload proceeds
        // immediately and the image is awaited only when the after-shot is taken. The shot must still be proven to
        // predate the change: [captureScreenshotTimed] reports when the device's pixels were sampled,
        // `pixelChangeFloorMs` records the earliest instant this reload could have changed them, and
        // [beforeShotDisposition] pairs the two only when the ordering is sound. Otherwise the snapshot is filed
        // without a before, with the reason, because an image taken mid-change would diff as "nothing moved".
        //
        // `bridgeDrivenReload` also enables it: a caller asking for a reload wants to verify it, without flipping the
        // tool window's persisted capture toggle (which would bill every later human save).
        val beforeShot: Deferred<TimedScreenshot?>? =
          if ((snapshotManager.isCapturing || bridgeDrivenReload) &&
            settings.timelineScreenshotDir.isNotEmpty()
          ) {
            beginBeforeScreenshot(settings)
          } else {
            null
          }

        // The earliest host instant at which this reload could have changed the device's pixels. Recorded at the
        // first push and never overwritten: a literal patch that lands partially and falls through to the full path
        // has already touched the screen.
        var pixelChangeFloorMs = 0L
        fun openPushWindow() {
          if (pixelChangeFloorMs == 0L) pixelChangeFloorMs = System.currentTimeMillis()
        }

        // `park` is the state this reload ends in: WATCHING, or ERROR for a terminal failure. Both are armed
        // ([isArmedForReload]), so the deferred queue and the next save behave the same; only the badge differs.
        //
        // Drained with `poll()`, not `toList()` plus `clear()`: saves arrive on the `HotSwanDebounce` timer thread and
        // on `HttpBridgeServer.triggerReload` with no lock, and a save landing between the copy and the clear would be
        // lost after [deferredSaveNotice] promised to reload it. `poll()` removes each entry atomically, so a
        // concurrent add is either collected here or stays queued. Same idiom and `.distinct()` as
        // [returnToWatchingAndProcessDeferred].
        fun drainDeferred(park: ReloadState = ReloadState.WATCHING) {
          // Only the reload holding ownership parks and drains; one superseded or stopped meanwhile touches nothing.
          if (!releaseBusyState(reloadId)) return
          if (state != ReloadState.IDLE) updateState(park)
          // Consume a build-config change deferred behind this reload. `true` means a restart is coming, and the
          // drain below must not run into a service that is stopping.
          if (processPendingBuildConfigRestart()) return
          val deferred = mutableListOf<String>()
          while (true) {
            val f = deferredChanges.poll() ?: break
            deferred.add(f)
          }
          val deduplicated = deferred.distinct()
          if (deduplicated.isNotEmpty()) onFilesChanged(deduplicated)
        }

        // Literal fast path: if only literal constants changed and every changed file's module has the compiler-side
        // literal wrap enabled (`interpreter { literalPatching = true }`), push a 0x0F LITERAL_PATCH frame instead of
        // recompiling. Falls through to `hotReload<Variant>` if not literal-only, not enabled, or the push fails.
        //
        // `hotReload.runLiteralPatch` pushes to every selected leg (Android, Desktop, iOS simulator; the iOS reload
        // server accepts the frame too), and the aggregate stays conservative: any leg failing means `ok=false` and
        // the full-reload fallback. The `Interpreter.literalXxx` wrapper is in the compiled bytecode, so a patch
        // reaches it whatever the composable's shape; if the module did not enable literal wrapping,
        // `moduleLiteralPatchingActive` returns false and the fast path is skipped. A body the instant reload
        // installed is interpreted from the op-stream, whose constants never pass through the wrapper; the gate
        // after the analysis handles that.
        val literalPlan = planReloadTargets(settings.getSelectedSerials())
        // The gate's off state is logged separately from a decline, so "literal patching is off for this module" and
        // "this edit was not literal-only" are distinguishable from outside the process.
        com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.beginSave(changedFiles)
        val literalGateOpen = settings.literalPatching && changedFiles.isNotEmpty() &&
          changedFiles.all { hotReload.moduleLiteralPatchingActive(it) }
        if (!literalGateOpen && changedFiles.isNotEmpty()) {
          log(
            "literal fast path not attempted (reason=gate-closed, " +
              "setting=${settings.literalPatching}) — using the structural reload",
          )
        }
        if (literalGateOpen) {
          try {
            val lr = com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.analyze(changedFiles, project)
            if (!lr.isLiteralOnly || lr.changes.isEmpty()) {
              // The decline the histogram is for. `no-reason` cannot happen through `analyze`; naming it is cheaper
              // than a reader wondering whether it can.
              log(
                "literal fast path declined (reason=${lr.declineReason ?: "no-reason"}) — " +
                  "using the structural reload" + (lr.declineDetail?.let { ": $it" } ?: ""),
              )
            }
            // A body the instant reload installed reads a literal of its own file under an interpreted key, and the
            // file's compiled bodies read theirs from the text of their own build: a patch goes only where every reader
            // of the literal reads the key it is sent under, else it would report success over an unchanged screen and
            // the structural reload re-pushes the edit instead ([iosLiteralDecision]).
            val iosDecision = if (lr.isLiteralOnly && lr.changes.isNotEmpty() && literalPlan.includeIos) {
              hotReload.iosLiteralDecision(lr.changes.map { it.key }, changedFiles, literalPlan.iosUdids, settings.iosBundleId.trim())
            } else {
              IosLiteralDecision.Allow(emptyMap())
            }
            (iosDecision as? IosLiteralDecision.Decline)?.let {
              log("literal fast path declined (reason=${it.reason}) — using the structural reload")
            }
            val interpretedBlocks = iosDecision is IosLiteralDecision.Decline
            // After a relaunch the app runs its installed build: a literal patch of this file would leave every other
            // reload of the session lost behind a success line.
            val relaunched = lr.isLiteralOnly && lr.changes.isNotEmpty() && !interpretedBlocks && literalPlan.includeIos &&
              hotReload.iosRelaunchedSinceLastReload(literalPlan.iosUdids, settings.iosBundleId.trim())
            if (relaunched) log("literal fast path declined (reason=$IOS_LITERAL_RELAUNCH_DECLINE) — using the structural reload")
            if (lr.isLiteralOnly && lr.changes.isNotEmpty() && !interpretedBlocks && !relaunched) {
              log("literal-only change (${lr.changes.size} literal(s)) — fast path")
              // No `updateState(RELOADING)` here: [enterReloading] published it at the gate.
              val patches = lr.changes.associate { it.key to it.newValue }
              val types = lr.changes.associate { it.key to it.type }
              openPushWindow()
              val iosKeys = (iosDecision as? IosLiteralDecision.Allow)?.iosKeys.orEmpty()
              val patchResult = hotReload.runLiteralPatch(patches, types, declineAfterRelaunch = true, iosKeys = iosKeys) { log(it) }
              // Insist the server applied every literal sent: `ok=true, patched=0` can mask a server-side parse failure.
              // Any shortfall (full or partial) falls through to the Gradle full-reload path, so the user always sees
              // the edit on screen even if one key in the batch was unparseable.
              val applied = patchResult.reloadedCount ?: 0
              if (patchResult.ok && applied >= lr.changes.size) {
                logFastPathOutcome("literal hot reload: ${patchResult.message}")
                lastReloadResult = ReloadOutcome.fromResult(patchResult, fastPath = true)
                if (literalPlan.includeIos) hotReload.noteIosReloadLanded(literalPlan.iosUdids, settings.iosBundleId.trim())
                if (literalPlan.includeAndroid) hotReload.noteAndroidReloadLanded()
                try {
                  com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer
                    .literalPatchApplied(changedFiles, literalBaselineStore())
                } catch (e: Exception) {
                  log("literal baseline not saved for the next session (${e.message}); its first save there reloads structurally")
                }
                // The after-shot is anchored: `runLiteralPatch` returns only once the `0x1F`/`0x20` render
                // confirmation for this reload's generation has come back (the iOS runtime answers it too). A leg is
                // NOT_ASKED only when its push failed, its runtime predates the confirm, or no site there reads the
                // batch. [classifyAfterAnchor] reads which answer arrived and files it with the snapshot, so a later
                // `visiblyChanged:false` reads as "this reload settled and nothing moved".
                captureSnapshotPair(
                  before = beforeShot,
                  pixelChangeFloorMs = pixelChangeFloorMs,
                  afterAnchor = classifyAfterAnchor(patchResult.message),
                  changedFiles = changedFiles,
                  classCount = lr.changes.size,
                  compileTimeMs = 0L,
                )
                drainDeferred()
                return@launch
              } else if (patchResult.literalDecline != null) {
                // Nothing was pushed, on purpose: the same decline line as the others, not a failure.
                log("literal fast path declined (reason=${patchResult.literalDecline}) — using the structural reload")
              } else if (patchResult.ok) {
                log("literal fast path partial ($applied/${lr.changes.size} applied) — falling back to hotReload")
              } else {
                log("literal fast path failed (${patchResult.message}) — falling back to hotReload")
              }
            }
          } catch (e: Exception) {
            log("literal analysis error: ${e.message} — using hotReload path")
          }
        }

        // No `updateState(RELOADING)` here either: RELOADING has been published since [enterReloading] admitted this
        // reload, which is what makes the gate's refusal branch reachable for every save from here on.
        val result = try {
          openPushWindow()
          hotReload.runForFiles(changedFiles) { log(it) }
        } catch (c: kotlinx.coroutines.CancellationException) {
          com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.structuralReloadFailed(changedFiles)
          throw c
        } catch (e: Throwable) {
          com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.structuralReloadFailed(changedFiles)
          // A process spawn, adb, Gradle or port-negotiation failure must not leave the state machine at RELOADING:
          // recover and re-arm. `classifyLogColor` paints `hot reload error: ...` red.
          log("hot reload error: ${e.message}")
          lastReloadResult = ReloadOutcome.failed("hot reload error: ${e.message}")
          drainDeferred(ReloadState.ERROR)
          return@launch
        }
        val outcome = ReloadOutcome.fromResult(result, fastPath = false)
        lastReloadResult = outcome
        // Three verdicts, not two: "a leg applied and another failed" is not "nothing applied" (the structured
        // `partial` bit); see [reloadVerdictOf] / [reloadAnnouncement]. The colour is stated from `outcome.health`,
        // the same classification `lastReloadResult` reports to the MCP surface, rather than re-guessed from the
        // sentence by [classifyLogColor] (which user file names like `Error.kt` could mislead).
        addLogEntry(
          LogEntry(message = reloadAnnouncement(result), severity = reloadAnnouncementSeverity(outcome)),
        )
        if (!result.ok) com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.structuralReloadFailed(changedFiles)
        // The process this reload landed in, for the literal path's relaunch rule. Only a whole landing counts.
        if (result.ok && !result.partial && !result.legSkipped) hotReload.noteAndroidReloadLanded()
        if (result.ok) {
          // The keys this IDE's literal patches hold for the saved files, read before the landing moves the baselines.
          // Only a whole landing: a leg that did not take the reload keeps showing its patches.
          val patchedKeys = if (literalPlan.includeIos && !result.partial && !result.legSkipped) {
            changedFiles.flatMap { com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.patchedKeysBeforeSave(it).orEmpty() }
          } else {
            emptyList()
          }
          // Gradle recompiled: re-anchor the literal analyzer's compile baseline to the text this save handed Gradle,
          // so the next literal edit's charOffset keys match the freshly compiled bytecode.
          com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.structuralReloadLanded(changedFiles) { filePath ->
            com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(filePath)
              ?.let { runCatching { String(it.contentsToByteArray(), Charsets.UTF_8) }.getOrNull() }
          }
          // An instant reload does not carry a declaration the save left on its installed body, which then reads any
          // patch this IDE sent: drop them, so a literal the save put back shows its compiled value. An installed body
          // reads the same literal under the interpreted key, and one the save left installed keeps its patch too: its
          // compiled-in default is the source's value, since the push withheld it only as unchanged.
          if (patchedKeys.isNotEmpty()) {
            val keys = patchedKeys + patchedKeys.map { IOS_INTERPRETED_LITERAL_KEY_PREFIX + it }
            hotReload.dropIosLiteralPatches(keys, literalPlan.iosUdids, settings.iosBundleId.trim()) { log(it) }
          }
          // The compile now matches the disk, so a record of this file's literal edits describes nothing the device
          // runs. The manifest gate would refuse it anyway; removing it keeps the store from growing.
          try {
            literalBaselineStore()?.let { store -> changedFiles.forEach(store::delete) }
          } catch (e: Exception) {
            log("literal baseline record not removed (${e.message})")
          }
          // The full-Gradle path's render confirmation happens Gradle-side and reaches the IDE as streamed log text,
          // not as a field on `Result`, so unless the message carries the settle note this lands on
          // [AfterAnchor.RELOAD_RETURNED] and says so; `/api/snapshots/diff` repeats that limit to the caller.
          captureSnapshotPair(
            before = beforeShot,
            pixelChangeFloorMs = pixelChangeFloorMs,
            afterAnchor = classifyAfterAnchor(result.message),
            changedFiles = changedFiles,
            classCount = result.reloadedCount ?: 0,
            compileTimeMs = 0L,
          )
        }
        // A failure is reported only by the red announcement line above. `RESTART_REQUIRED` also notifies, because it
        // took a visible action on the user's process (see [restartRequiredNotice]). Runs on both branches: it can
        // arrive with `ok` true or false depending on the leg.
        notifyRestartRequired(result)
        drainDeferred(terminalReloadState(outcome))
      } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
      } catch (e: Throwable) {
        logError("Error: ${e.message}")
        val failure = ReloadOutcome.failed("error: ${e.message}")
        lastReloadResult = failure
        // This path records a failure, so the badge must show one.
        if (releaseBusyState(reloadId)) returnToWatchingAndProcessDeferred(terminalReloadState(failure))
      } finally {
        // Last line of defence: a reload job must never leave HotSwan parked in a transient busy state. ERROR is a
        // terminal park state, not a stuck one, and must not be treated as one here.
        //
        // Decided by ownership, not `reloadJob` identity: a reload that parked released already, and a cancelled or
        // stopped one was forgotten. One reaching here still owning the state ended without parking. Released first,
        // so a reload that has ended never keeps ownership.
        val cancelled = kotlin.coroutines.coroutineContext[Job]?.isCancelled == true
        if (releaseBusyState(reloadId) && state != ReloadState.IDLE && !isArmedForReload(state)) {
          if (!cancelled) logError("Reload ended in state $state — recovering to WATCHING")
          returnToWatchingAndProcessDeferred(ReloadState.WATCHING)
        }
      }
    }.also { job ->
      // The job's completion, not the coroutine's `finally`: a job cancelled before its first dispatch never runs its
      // body, and the service cancels jobs it did not start (the next admission). A save it admitted and never
      // recorded an outcome for is named here.
      job.invokeOnCompletion {
        // A throw from a completion handler reaches the IDE's fatal-error reporter, so the report is contained and
        // the release below runs whatever it did.
        runCatching { reportSaveAlerts(saveWatchdog.reloadEnded(reloadId, saveWatchdogNowMs())) }
          .onFailure { HotSwanPluginLog.warn("reload $reloadId: the save report at its end failed", it) }
        releaseAtCompletion(reloadId)
      }
    }
  }

  /**
   * Names what the save watchdog found. Amber, never red: a save no reload reported on may still be on screen,
   * compiled by another reload of its module, and red is kept for what is known not to be there. See [SaveWatchdog].
   */
  private fun reportSaveAlerts(alerts: List<SaveAlert>) {
    for (alert in alerts) addLogEntry(LogEntry(message = saveAlertLine(alert), severity = LogColor.WARN))
  }

  /**
   * Where literal edits outlive an IDE restart, or `null` under `-Dhotswan.literalBaselinePersistence=false`: then
   * nothing is written or read, and a literal-edited file's first save after a restart takes the structural reload.
   */
  private fun literalBaselineStore(): com.skydoves.compose.hotswan.analyzer.LiteralBaselineStore? {
    if (System.getProperty("hotswan.literalBaselinePersistence") == "false") return null
    return project.basePath?.let { com.skydoves.compose.hotswan.analyzer.LiteralBaselineStore.forProject(it) }
  }

  private fun onResourcesChanged(changedFiles: List<String>) {
    // Resource hot reload: value-only edits to `<string>`/`<color>`/`<dimen>`/`<integer>` entries in
    // `res/values/*.xml` go through the same 0x0F LITERAL_PATCH channel as Kotlin literal edits.
    // `LiteralDiffAnalyzer.analyzeResourceXmlDiff` parses the XML and emits `LiteralChange("res:{type}:{name}", ...)`;
    // the compiler-side `ResourceWrapTransformer` wraps every `stringResource(R.string.X)` /
    // `integerResource(R.integer.X)` call site with `Interpreter.resourceXxx(key, default)`; and
    // `hotReload.runLiteralPatch` pushes the map update and triggers a state-preserving recompose.
    //
    // Structural changes (new or removed resource keys, drawable XML, layouts) do not fit: the running app's wrapped
    // call sites cannot see new names, and some are not wrapped at all (`painterResource`). For those the analyzer
    // returns `isLiteralOnly = false` and the user is told to rebuild and reinstall.
    val fileNames = changedFiles.joinToString(", ") { it.substringAfterLast('/') }
    if (!isArmedForReload(state)) {
      // Resource changes have no deferred queue of their own, so log and skip; the user can re-save the file. ERROR
      // is armed: a failed Kotlin reload must not stop resource patches.
      log("Resource change deferred ($fileNames) — state=$state")
      return
    }

    // Not [reloadJob], and no cancel of it: that handle belongs to the Kotlin reload. This job claims the busy state
    // only for its push, below.
    scope.launch {
      var reloadId = ReloadOwnership.NO_OWNER
      try {
        val settings = HotSwanSettings.getInstance(project)
        if (!settings.literalPatching) {
          log("Resource change ignored ($fileNames) — literal patching disabled in Settings; rebuild+reinstall to pick up resource edits.")
          return@launch
        }

        val hotReload = HotReloadService.getInstance(project)
        val lr = com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.analyze(changedFiles, project)
        if (!lr.isLiteralOnly || lr.changes.isEmpty()) {
          log("Resource change ignored ($fileNames) — structural (new/removed key, drawable.xml, or unsupported); rebuild+reinstall to pick up resource edits.")
          return@launch
        }

        log("resource fast path: ${lr.changes.size} resource value(s) changed in $fileNames")
        // Through the admission: a Kotlin save admitted during the analysis keeps the state, and this change waits for
        // a re-save, as a resource change during a reload does.
        if (!enterReloading()) {
          log("Resource change deferred ($fileNames) — state=$state")
          return@launch
        }
        reloadId = resourceReloadIds.decrementAndGet()
        busyReloadOwner.own(reloadId)
        val patches = lr.changes.associate { it.key to it.newValue }
        val types = lr.changes.associate { it.key to it.type }
        val patchResult = hotReload.runLiteralPatch(patches, types) { log(it) }
        val applied = patchResult.reloadedCount ?: 0
        if (patchResult.ok && applied >= lr.changes.size) {
          logFastPathOutcome("resource hot reload: ${patchResult.message}")
        } else if (patchResult.ok) {
          log("resource fast path partial ($applied/${lr.changes.size}) — rebuild+reinstall to fully sync")
        } else {
          log("resource fast path failed (${patchResult.message}) — rebuild+reinstall to pick up resource edits")
        }
      } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
      } catch (e: Throwable) {
        log("Resource reload error: ${e.message}")
      } finally {
        // Re-arm only if this job still owns the busy state, taken with the push's admission. A `.kt` save cannot be
        // admitted while this pushes, and a blind `updateState(WATCHING)` here could re-arm the gate under a live
        // Gradle build, letting the next save start a second `gradlew` against the same Kotlin incremental caches
        // (see [admitReload]). Parking through the drain also sends the Kotlin saves queued behind this patch,
        // quietly: a resource save is not worth a "Watching..." line.
        if (reloadId != ReloadOwnership.NO_OWNER && releaseBusyState(reloadId) && state != ReloadState.IDLE) {
          returnToWatchingAndProcessDeferred(ReloadState.WATCHING, announce = false)
        }
      }
    }
  }

  private fun onBuildConfigChanged(files: List<String>) {
    val fileNames = files.joinToString(", ")
    log("Build config changed: $fileNames")

    // ERROR is armed; otherwise a build-config edit made after a failed reload would be deferred onto a flag only a
    // completing reload clears.
    if (!isArmedForReload(state) && state != ReloadState.IDLE) {
      pendingBuildConfigRestart = true
      log("Deferring build config restart until current operation completes")
      return
    }

    val settings = HotSwanSettings.getInstance(project)
    if (settings.autoRestartOnBuildConfigChange) {
      performBuildConfigRestart()
    } else {
      showBuildConfigChangedBalloon(fileNames)
    }
  }

  private fun performBuildConfigRestart() {
    log("Restarting HotSwan to pick up build config changes...")
    stop()
    start()
  }

  private fun showBuildConfigChangedBalloon(fileNames: String) {
    buildConfigNotification?.expire()
    val notification = NotificationGroupManager.getInstance()
      .getNotificationGroup("Compose HotSwan")
      .createNotification(
        "Build config changed ($fileNames). Restart HotSwan to pick up changes.",
        NotificationType.WARNING,
      )
    notification.addAction(NotificationAction.createSimple("Restart HotSwan") {
      notification.expire()
      performBuildConfigRestart()
    })
    buildConfigNotification = notification
    notification.notify(project)
  }

  /**
   * Consumes a build-config change that was deferred behind a reload. Returns `true` when the caller must skip its
   * deferred-save drain. Called by both drains: the reload coroutine's local `drainDeferred` and
   * [returnToWatchingAndProcessDeferred].
   *
   * With `autoRestartOnBuildConfigChange = false` (the default) the action is a balloon and touches no job, state or
   * queue. The restart branch runs `performBuildConfigRestart` on [scope], not on the caller, so `stop()`'s
   * `reloadJob?.cancel()` targets a job the restart is not running inside; this is the same shape
   * [onBuildConfigChanged] uses on its armed branch. `stop()` forgets the busy state's owner, so the reload
   * coroutine's `finally` fails its release and does not re-arm. `scope` is a `SupervisorJob`, so cancelling the
   * reload child cannot take the scope (or this restart) down.
   *
   * The latch is read and cleared in one step, before anything that can fail, so a throw inside the balloon or the
   * launch cannot leave it `true` and wedge every later drain.
   */
  private fun processPendingBuildConfigRestart(): Boolean {
    val settings = HotSwanSettings.getInstance(project)
    val action = deferredBuildConfigAction(
      pending = pendingBuildConfigRestart,
      autoRestart = settings.autoRestartOnBuildConfigChange,
    )
    if (action == DeferredBuildConfigAction.NONE) return false
    pendingBuildConfigRestart = false

    log("Processing deferred build config restart...")
    return when (action) {
      DeferredBuildConfigAction.RESTART -> {
        scope.launch { performBuildConfigRestart() }
        // Skip the drain: `stop()` clears `deferredChanges` by design (saves planned against the old build config must
        // not be replayed) and announces the discard via [discardedDeferredNotice]. Draining first would dispatch a
        // reload into a service being stopped.
        true
      }
      // Restarts nothing, so the user's queued `.kt` saves fall through to the drain.
      else -> {
        showBuildConfigChangedBalloon("build config")
        false
      }
    }
  }

  /**
   * Parks in [park] and drains the deferred save queue, after consuming any pending build-config restart
   * ([processPendingBuildConfigRestart]).
   *
   * When that restart is imminent (`autoRestartOnBuildConfigChange = true`) the drain is skipped: `stop()` clears the
   * queue on purpose (a session restarted for a changed build config must not replay saves planned against the old
   * one) and announces it via [discardedDeferredNotice]; draining first would dispatch a reload into a service that
   * is stopping. The default branch only shows a balloon and falls through to the drain, keeping
   * [deferredSaveNotice]'s promise.
   */
  private fun returnToWatchingAndProcessDeferred(park: ReloadState = ReloadState.WATCHING, announce: Boolean = true) {
    updateState(park)

    if (processPendingBuildConfigRestart()) return

    if (announce) log("Watching for changes...")
    deferredProcessingJob?.cancel()
    deferredProcessingJob = scope.launch {
      kotlinx.coroutines.delay(500)
      val deferred = mutableListOf<String>()
      while (true) {
        val f = deferredChanges.poll() ?: break
        deferred.add(f)
      }
      val deduplicated = deferred.distinct()
      if (deduplicated.isNotEmpty()) {
        log("Processing ${deduplicated.size} deferred file change(s)...")
        onFilesChanged(deduplicated)
      }
    }
  }

  /**
   * The Android-leg bootstrap: resolves the ambiguous `:app` module path and, from it, auto-detects the
   * `applicationId` and launcher activity. No-op unless this session pushes to Android ([ReloadPlan.includeAndroid]).
   *
   * Both steps are Android-only: the resolved module path only feeds [detectAppPackage], whose output
   * ([HotSwanSettings.appPackageName] / [HotSwanSettings.mainActivity]) is only used over adb. Running it for a pure
   * iOS/KMP project (a `composeApp` module plus an Xcode `iosApp`, no `:app`) would end in [resolveAppModulePath]'s
   * "':app' module not found" error about a module the project is not supposed to have.
   *
   * An empty selection still means Android (the auto-detect-all-devices path in [planReloadTargets]), so Android-only
   * and mixed sessions keep the actionable error. Pinned by `AndroidAppModuleGateTest` across all three shapes.
   */
  private fun bootstrapAndroidAppModule(settings: HotSwanSettings, plan: ReloadPlan) {
    if (!plan.includeAndroid) return

    // Resolve an ambiguous :app module path (e.g. a KMP project with app-android, app-desktop, app-shared).
    val appModulePath = resolveAppModulePath(settings)

    if (settings.appPackageName.isEmpty()) {
      detectAppPackage(appModulePath)?.let { (pkg, activity) ->
        settings.appPackageName = pkg
        if (settings.mainActivity.isEmpty()) settings.mainActivity = activity
        log("Detected app: $pkg")
      }
    }
  }

  /**
   * The application ID, detected again when the setting is still empty: a tool can run after the APK was built, when
   * [AppIdDetection] can read it. Quiet, unlike the start-up path: it uses the module path as configured (or as start
   * resolved it), so a project without an Android app module (iOS or desktop only) just answers empty, on every status
   * call. Empty when the ID is still unknown.
   */
  internal fun appPackageNameOrDetect(): String {
    val settings = HotSwanSettings.getInstance(project)
    if (settings.appPackageName.isEmpty()) {
      runCatching { detectAppPackage(settings.appModulePath) }
        .onFailure { HotSwanPluginLog.warn("Application ID detection failed", it) }
        .getOrNull()
        ?.let { (pkg, activity) ->
          settings.appPackageName = pkg
          if (settings.mainActivity.isEmpty()) settings.mainActivity = activity
          log("Detected app: $pkg")
        }
    }
    return settings.appPackageName
  }

  /** What to tell a tool when the ID is unknown, or `null` when this project has no Android app module to ask about. */
  internal fun appPackageNameUnknownHint(): String? {
    val basePath = project.basePath ?: return null
    val moduleDir = File(basePath, HotSwanSettings.getInstance(project).appModulePath.removePrefix(":").replace(':', '/'))
    return if (appPackageNameOrDetect().isEmpty() && moduleDir.isDirectory) AppIdDetection.UNKNOWN_REMEDY else null
  }

  /**
   * Resolves an ambiguous `:app` module path. When `appModulePath` is the default `:app` but no
   * `app/build.gradle.kts` exists (e.g. KMP projects with `app-android`, `app-desktop`), auto-detects the Android
   * app module by scanning `app-*` directories.
   *
   * Android-leg only: reached through [bootstrapAndroidAppModule]; it logs an error when nothing matches, so the quiet
   * [appPackageNameOrDetect] does not call it.
   */
  private fun resolveAppModulePath(settings: HotSwanSettings): String {
    val basePath = project.basePath ?: return settings.appModulePath
    val modulePath = settings.appModulePath

    if (modulePath != ":app") return modulePath

    val moduleDir = modulePath.removePrefix(":").replace(':', '/')
    val appDir = File(basePath, moduleDir)
    val appBuildFile = File(appDir, "build.gradle.kts").takeIf { it.exists() }
      ?: File(appDir, "build.gradle").takeIf { it.exists() }
    if (appBuildFile != null) {
      if (isAndroidAppModule(appBuildFile)) {
        return modulePath
      }
      val nested = findAndroidAppInDir(appDir)
      if (nested != null) {
        val resolved = ":app:${nested.name}"
        log("Auto-detected nested Android app module: $resolved (instead of :app)")
        settings.appModulePath = resolved
        return resolved
      }
    }

    val rootDir = File(basePath)
    val candidates = rootDir.listFiles()?.filter { dir ->
      dir.isDirectory && dir.name.startsWith("app-") &&
        (File(dir, "build.gradle.kts").exists() || File(dir, "build.gradle").exists())
    } ?: emptyList()

    for (candidate in candidates) {
      val candidateBuildFile = File(candidate, "build.gradle.kts").takeIf { it.exists() }
        ?: File(candidate, "build.gradle").takeIf { it.exists() }
        ?: continue
      if (isAndroidAppModule(candidateBuildFile)) {
        val resolved = ":${candidate.name}"
        log("Auto-detected Android app module: $resolved (instead of :app)")
        settings.appModulePath = resolved
        return resolved
      }
    }

    logError("':app' module not found. Set the App Module Path in Settings → Tools → Compose HotSwan (e.g. :app:androidApp for KMP projects).")
    return modulePath
  }

  private fun findAndroidAppInDir(parentDir: File): File? {
    val subdirs = parentDir.listFiles()?.filter { it.isDirectory } ?: return null
    for (subdir in subdirs) {
      val buildFile = File(subdir, "build.gradle.kts").takeIf { it.exists() }
        ?: File(subdir, "build.gradle").takeIf { it.exists() }
        ?: continue
      if (isAndroidAppModule(buildFile)) return subdir
    }
    return null
  }

  private fun isAndroidAppModule(buildFile: File): Boolean {
    val content = buildFile.readText()
    return content.contains("com.android.application") ||
      content.contains("android.application") ||
      content.contains("androidApplication") ||
      content.contains("applicationId")
  }

  /**
   * Auto-detects the app package and main activity from the given module's build files.
   *
   * AGP computes the final applicationId as: base + "." + productFlavor + buildTypeSuffix.
   */
  private fun detectAppPackage(appModulePath: String): Pair<String, String>? {
    val basePath = project.basePath ?: return null
    var packageName = ""
    var activityName = ""

    val moduleDir = appModulePath.removePrefix(":").replace(':', '/')
    val settings = HotSwanSettings.getInstance(project)
    val buildLines = mutableListOf<String>()

    // The built APK's metadata first: it is the final ID whatever the build script computes it from.
    val built = AppIdDetection.fromOutputMetadata(File(basePath, moduleDir), settings.buildVariant)
    if (built != null) packageName = built

    for (buildFile in listOf(File(basePath, "$moduleDir/build.gradle.kts"), File(basePath, "$moduleDir/build.gradle"))) {
      if (!buildFile.exists() || built != null) continue
      val lines = buildFile.readLines()
      buildLines.addAll(lines)
      lines.forEach { line ->
        Regex("""applicationId\s*[=(]\s*"([^"]+)"""").find(line)?.let {
          packageName = it.groupValues[1]
        }
      }
    }

    if (built == null && packageName.isNotEmpty() && settings.buildVariant.isNotEmpty()) {
      val variant = settings.buildVariant
      val finalId = computeFinalApplicationId(packageName, variant, buildLines)
      if (finalId != null) {
        packageName = finalId
      }
    }

    val manifest = File(basePath, "$moduleDir/src/main/AndroidManifest.xml")
    if (manifest.exists()) {
      val content = manifest.readText()
      Regex("""android:name="([^"]+)"[^>]*>[\s\S]*?MAIN[\s\S]*?LAUNCHER""").find(content)?.let {
        activityName = it.groupValues[1]
        if (activityName.startsWith(".") && packageName.isNotEmpty()) {
          activityName = packageName + activityName
        }
      }
    }

    return if (packageName.isNotEmpty()) packageName to activityName else null
  }

  private fun computeFinalApplicationId(baseId: String, variant: String, buildLines: List<String>): String? {
    val knownBuildTypes = listOf("debug", "release", "staging", "benchmark")
    val buildType = knownBuildTypes.firstOrNull { variant.endsWith(it, ignoreCase = true) } ?: return null

    val flavorEndIndex = variant.length - buildType.length
    val flavor = if (flavorEndIndex > 0) {
      variant.substring(0, flavorEndIndex).replaceFirstChar { it.lowercase() }
    } else {
      ""
    }

    var suffix = ""
    val suffixRegex = Regex("""applicationIdSuffix\s*[=(]\s*"([^"]+)"""")
    var inBuildType = false
    var braceDepth = 0
    for (line in buildLines) {
      val trimmed = line.trim()
      if (trimmed.contains(buildType) && (trimmed.contains("{") || trimmed.contains("getByName") || trimmed.contains("named"))) {
        inBuildType = true
        braceDepth = 0
      }
      if (inBuildType) {
        braceDepth += trimmed.count { it == '{' } - trimmed.count { it == '}' }
        suffixRegex.find(trimmed)?.let { suffix = it.groupValues[1] }
        if (braceDepth <= 0) inBuildType = false
      }
    }

    var finalId = baseId
    if (flavor.isNotEmpty()) finalId += ".$flavor"
    if (suffix.isNotEmpty()) finalId += suffix
    return if (finalId != baseId) finalId else null
  }

  private fun updateState(newState: ReloadState) {
    stateRef.set(newState)
    listeners.forEach { it.onStateChanged(newState) }
  }

  /**
   * The only way into [ReloadState.RELOADING] on the save path. Returns `true` to exactly one caller per busy window
   * ([admitReload]); everyone else gets `false` and must queue.
   *
   * The listener fan-out is the same as [updateState]'s, so the badge flips to "HOT RELOADING..." the instant the
   * reload is claimed. Not written as `updateState(RELOADING)`, which would split the check and the write into two
   * operations again.
   *
   * `runCatching` per listener matters here: this runs on the caller's thread (the `HotSwanDebounce` timer, or the
   * bridge's HTTP thread) between the state becoming `RELOADING` and `scope.launch` installing the body that parks
   * it. A listener throwing here would unwind before the launch, leaving `RELOADING` published with no coroutine to
   * park it, and every later save would be refused.
   */
  private fun enterReloading(): Boolean {
    if (!admitReload(stateRef)) return false
    listeners.forEach { runCatching { it.onStateChanged(ReloadState.RELOADING) } }
    return true
  }

  /**
   * Connection-indicator poll. The tool window's "WATCHING / READY please run your app" split is gated on
   * `HotSwanToolWindow.isDeviceConnected`. While the service is not IDLE, polls `adb shell pidof <appPackageName>`
   * every ~2.5s and fires [HotSwanStateListener.onConnectionChanged] with the result.
   *
   * The tick also carries the per-leg verdict ([decideConnectionPoll]): which selected leg is dead, and which leg
   * telemetry should follow, so a live Desktop leg keeps the dispatch-counter poller (and `/api/stats`) running while
   * a co-selected Android app is down.
   */
  private fun startConnectionPolling() {
    connectionPollJob?.cancel()
    // Re-arm the device-log tail for this session; [stop] latches it closed so a poll tick already in flight cannot
    // orphan a `log stream` child after the session ended.
    runCatching { iosLogTailer.arm() }
    connectionPollJob = scope.launch {
      var last: ConnectionPollDecision? = null
      while (state != ReloadState.IDLE) {
        // An unreadable selection (e.g. the project disposed mid-poll) degrades to the Android-only plan, which is
        // what an empty selection means, instead of killing the poll loop.
        val plan = runCatching { planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials()) }
          .getOrElse { planReloadTargets(emptyList()) }
        // Follow the selected simulator with the device-log tail. Idempotent for an unchanged target, so this tick is
        // free. Keyed off the plan rather than the poll's `connected` verdict (a mixed Android and iOS session reports
        // `connected` for the Android app), and off bootedness: [liveIosSimulatorTarget] uses the same
        // [firstBootedIosUdid] the reload leg skips on, so a `Shutdown` simulator gets no `log stream`, and `null` while
        // nothing is booted lets the tail re-attach on the next boot. One enumeration per tick serves the tail and
        // the pre-warm ([bootedIosUdids] costs nothing for an Android-only session).
        val liveSimulator = runCatching { liveIosSimulatorTarget(plan, bootedIosUdids(plan)) }.getOrNull()
        runCatching { iosLogTailer.retarget(liveSimulator) }
        // The session's one-shot iOS compiler pre-warm, which fires as soon as a simulator is booted, even mid-session.
        // See [maybePrewarmIosCompiler].
        runCatching { maybePrewarmIosCompiler(plan, liveSimulator) }
        val (connected, serial) = runCatching {
          HotReloadService.getInstance(project).isAppRunningOnDevice()
        }.getOrElse { false to "" }
        // The desktop leg is probed here only for a mixed selection: with Android in the plan, the result above
        // reports on the Android app alone. A desktop-only plan needs no second dial (`connected` is that probe), and
        // an Android-only plan must not pay for one.
        val desktopAlive = when {
          !plan.includeDesktop -> false
          plan.includeAndroid -> isDesktopServerReachable(DESKTOP_INTERPRETER_PORT)
          else -> connected
        }
        val decision = decideConnectionPoll(plan, connected, serial, desktopAlive)
        if (decision != last) {
          // Set the active serial first so activeServerPort() (below and in the stats poller) resolves the desktop
          // port (8621) for a desktop connection instead of the Android port.
          activeConnectionSerial = decision.telemetrySerial
          val port = activeServerPort()
          // Leg liveness before the connection line: a listener's connection text may depend on it.
          listeners.forEach { runCatching { it.onLegLivenessChanged(decision.deadLeg, desktopAlive) } }
          listeners.forEach {
            it.onConnectionChanged(decision.connected, decision.serial, if (decision.connected) port else 0)
          }
          last = decision
          // Toggle the dispatch-counter poller with the leg telemetry follows, so 127.0.0.1:<port> is not polled
          // while nothing is up, yet a live Desktop leg keeps reporting when a co-selected Android app is down.
          // Polling is skipped when no telemetry port resolves (port 0).
          val wantTelemetry = decision.telemetrySerial.isNotEmpty() && port > 0
          if (wantTelemetry && !statsPollerActive) {
            statsPoller.start()
            statsPollerActive = true
          } else if (!wantTelemetry && statsPollerActive) {
            statsPoller.stop()
            statsPollerActive = false
          }
        }
        delay(CONNECTION_POLL_INTERVAL_MS)
      }
    }
  }

  /**
   * `xcrun simctl list devices booted`, prefix-stripped to bare UDIDs: the fact [liveIosSimulatorTarget] decides on,
   * asked once per connection-poll tick for both the device-log tail and the compiler pre-warm.
   *
   * Costs an Android/Desktop-only session nothing (no iOS in the plan, no spawn); for an iOS session it is one
   * `xcrun` per 2.5s tick, against starting a Kotlin/Native compile and a `log stream` for simulators that are not
   * running.
   *
   * [HotReloadService.bootedIosUdidsCached] is a separate, private memo over the same enumeration
   * ([DeviceBridge.listBootedSimulators]) and the same predicate ([firstBootedIosUdid]), so the two can only
   * disagree about a boot that happened between calls, which the next tick corrects.
   */
  private fun bootedIosUdids(plan: ReloadPlan): List<String> =
    if (!plan.includeIos) {
      emptyList()
    } else {
      runCatching {
        DeviceBridge.listBootedSimulators(project).map { it.serial.removePrefix(IOS_SERIAL_PREFIX) }
      }.getOrDefault(emptyList())
    }

  /** Takes a screenshot via adb on demand (Snapshot panel button). */
  fun captureManualSnapshot() {
    val settings = HotSwanSettings.getInstance(project)
    if (settings.timelineScreenshotDir.isEmpty()) return
    scope.launch {
      try {
        val bridge = DeviceBridge(project) { addLogEntry(it) }
        // Never hand a pseudo-serial to adb, and never fall back to whatever device is attached for a Desktop-only
        // session. This is an explicit button press, so say why nothing appeared (the automatic per-reload pair
        // stays silent to avoid log spam).
        val serial = pickAdbSerialOrNull(activeDeviceSerials, settings.getSelectedSerials())
        if (serial == null) {
          log("Snapshot skipped: no adb device selected (a Desktop (JVM) / iOS-simulator target has no adb screen)")
          return@launch
        }
        val screenshotBytes = bridge.captureScreenshot(serial) ?: return@launch
        snapshotManager.addSnapshot(screenshotBytes, emptyList(), emptyMap(), 0, 0)
      } catch (_: Exception) { /* best-effort manual capture */ }
    }
  }

  /**
   * Starts the pre-reload screen capture now, ahead of a reload the caller is about to trigger.
   *
   * The capture must be provably finished sampling before the reload reaches the device ([beforeShotDisposition]),
   * and whatever the caller does before the push (a VFS refresh, the coroutine hop, the literal
   * analysis) is head start. Optional: the reload coroutine consumes whatever is armed, or arms its own.
   *
   * No-op when the session has no adb device; the reload then files [BeforeShotReason.NO_ADB_DEVICE] rather than
   * screenshotting an unrelated device.
   */
  internal fun armBeforeScreenshot() {
    val settings = HotSwanSettings.getInstance(project)
    val serial = pickAdbSerialOrNull(activeDeviceSerials, settings.getSelectedSerials()) ?: return
    armedBeforeShot.set(ArmedBeforeShot(System.currentTimeMillis(), launchTimedScreenshot(serial)))
  }

  /** The armed shot if one is fresh enough to be this reload's "before", else null. */
  private fun consumeArmedBeforeShot(): Deferred<TimedScreenshot?>? {
    val armed = armedBeforeShot.getAndSet(null) ?: return null
    // A stale arm belongs to a reload that never started (refused at the gate, superseded by another save). It still
    // predates this reload, so the ordering proof would accept it, but it is not the pre-reload screen: pairing it
    // would report the user's own navigation in the interval as this edit's effect.
    if (System.currentTimeMillis() - armed.armedAtMs > ARMED_BEFORE_SHOT_MAX_AGE_MS) return null
    return armed.deferred
  }

  /**
   * The reload's own "before" capture: whatever the trigger armed, or a fresh one. `null` means this session has no
   * adb device to capture ([BeforeShotReason.NO_ADB_DEVICE]).
   */
  private fun beginBeforeScreenshot(settings: HotSwanSettings): Deferred<TimedScreenshot?>? {
    consumeArmedBeforeShot()?.let { return it }
    // No real device, no "before" shot: adb's default device would pair a Desktop reload with an unrelated screen.
    val serial = pickAdbSerialOrNull(activeDeviceSerials, settings.getSelectedSerials()) ?: return null
    return launchTimedScreenshot(serial)
  }

  /** One screencap, off the calling thread, that reports when its pixels were sampled. */
  private fun launchTimedScreenshot(serial: String): Deferred<TimedScreenshot?> = scope.async {
    // `runCatching`, not a throw: this is a sibling of the reload, and an un-awaited failure must not surface as an
    // unhandled coroutine exception on the reload's supervisor.
    runCatching { DeviceBridge(project) { addLogEntry(it) }.captureScreenshotTimed(serial) }.getOrNull()
  }

  /**
   * Captures the post-reload "after" screenshot and persists a [SnapshotEntry] carrying both the before
   * (pre-reload) and after (post-reload) device pixels, so the Snapshot tab's image-diff panel and
   * `/api/snapshots/diff` can say what visually changed.
   *
   * Runs when the tool window is capturing or when the bridge drove this reload (see [bridgeDrivenReload]); the id
   * is published on [reloadSnapshotId] so `/api/reload` can return it; without that id `hotswan_screen_delta` would
   * be unreachable.
   *
   * @param before the pre-reload capture started before the push, or `null` when the session has no adb device.
   * @param pixelChangeFloorMs the earliest instant this reload could have changed the screen.
   * @param afterAnchor what timed the after-shot; one of [AfterAnchor].
   */
  internal fun captureSnapshotPair(
    before: Deferred<TimedScreenshot?>?,
    pixelChangeFloorMs: Long,
    afterAnchor: String,
    changedFiles: List<String>,
    classCount: Int,
    compileTimeMs: Long,
  ) {
    if (!snapshotManager.isCapturing && !bridgeDrivenReload) return
    val settings = HotSwanSettings.getInstance(project)
    if (settings.timelineScreenshotDir.isEmpty()) return

    val fileContents = captureFileContents(changedFiles)

    reloadSnapshotId = scope.async {
      try {
        delay(settings.timelineCaptureDelayMs)
        val bridge = DeviceBridge(project) { addLogEntry(it) }
        // No real device, no snapshot: adb's default device would file an unrelated screen as this reload's
        // "after".
        val serial = pickAdbSerialOrNull(activeDeviceSerials, settings.getSelectedSerials())
          ?: return@async null
        val afterBytes = bridge.captureScreenshot(serial) ?: return@async null
        // Awaited here, not at the push: this is the first moment the image is needed, and the reload did not wait
        // for it.
        val beforeShot = before?.await()
        val reason = if (before == null) {
          BeforeShotReason.NO_ADB_DEVICE
        } else {
          beforeShotDisposition(
            captured = beforeShot != null,
            sampledByMs = beforeShot?.sampledByMs ?: -1L,
            pixelChangeFloorMs = pixelChangeFloorMs,
          )
        }
        val basePath = project.basePath ?: ""
        val diffs = DiffCapture.captureDiffs(changedFiles, basePath)
        snapshotManager.addSnapshot(
          screenshotBytes = afterBytes,
          changedFiles = changedFiles,
          diffs = diffs,
          classCount = classCount,
          compileTimeMs = compileTimeMs,
          fileContents = fileContents,
          // The bytes travel only when the ordering proof accepted them; with a non-empty reason they would be a
          // "before" the reason says is not one.
          beforeScreenshotBytes = if (reason == BeforeShotReason.NONE) beforeShot?.bytes else null,
          beforeSkipReason = reason,
          afterAnchor = afterAnchor,
        )?.id
      } catch (_: Exception) {
        // best-effort screenshot capture
        null
      }
    }
  }

  /**
   * Blocks up to [timeoutMs] for the id of the pair [captureSnapshotPair] is taking for the reload that just
   * finished, or `null` if none is coming (no capture ran, no device, the after-shot failed).
   *
   * Called from the bridge's HTTP thread, which is already blocking on the reload; the wait is the configured capture
   * delay plus one screencap.
   */
  internal fun awaitReloadSnapshotId(timeoutMs: Long): Int? {
    val pending = reloadSnapshotId ?: return null
    return runCatching {
      runBlocking { withTimeoutOrNull(timeoutMs) { pending.await() } }
    }.getOrNull()
  }

  private fun captureFileContents(changedFiles: List<String>): Map<String, String> {
    val contents = mutableMapOf<String, String>()
    for (filePath in changedFiles) {
      try {
        val file = java.io.File(filePath)
        if (file.exists() && file.length() < 500_000) {
          contents[filePath] = file.readText()
        }
      } catch (_: Exception) { }
    }
    return contents
  }

  // `log` entries carry no flags; their render color comes from the message text via [LogEntry.color] /
  // [classifyLogColor].

  /** Wall-clock of the last restart balloon; see [notifyRestartRequired]. */
  @Volatile private var lastRestartBalloonMs: Long = 0L

  /**
   * Balloons the one outcome that is a state change rather than a failure report (HotSwan restarted the user's app,
   * or needs them to), at most once per [RESTART_BALLOON_THROTTLE_MS]. See [restartRequiredNotice].
   *
   * Routed through [HotSwanNotifier], which owns the notification group id, so the IDE's Settings | Appearance &
   * Behavior | Notifications page can suppress it. `warning`, never `error`: the app runs the new build afterwards,
   * or the user is told how to get there.
   */
  private fun notifyRestartRequired(result: HotReloadService.Result) {
    val text = restartRequiredNotice(result) ?: return
    val now = System.currentTimeMillis()
    if (!restartBalloonDue(lastRestartBalloonMs, now)) return
    lastRestartBalloonMs = now
    HotSwanNotifier.warning(project, text)
  }

  /**
   * The `0x0F` fast path's outcome line, with its severity taken from the device's post-settle verdict rather than
   * from the prose: `literal hot reload: ...` is in `classifyLogColor`'s success set, so an appended "nothing read
   * your patch" verdict would otherwise render green.
   */
  private fun logFastPathOutcome(message: String) {
    addLogEntry(LogEntry(message = message, isWarning = literalPatchVerdictIsWarning(message)))
  }

  private fun log(message: String) { addLogEntry(LogEntry(message = message)) }
  private fun logError(message: String) { addLogEntry(LogEntry(message = message, isError = true)) }
  internal fun addLogEntry(entry: LogEntry) {
    // Every log line passes through here, so mirroring here gives `idea.log` what the tool window shows, with the same
    // severity; the tool window and the bridge only keep session-scoped buffers. Never `Logger.error`, which raises an
    // IDE Fatal Error dialog; see [HotSwanPluginLog].
    HotSwanPluginLog.mirror(entry)
    bridgeServer.addLogEntry(entry)
    listeners.forEach { it.onLogEntry(entry) }
  }

  private fun showBalloon(message: String, setupUrl: String? = null) {
    // Degrade if the notification group is not registered (a headless test fixture that does not load plugin.xml, a
    // stripped IDE): a missing balloon must never crash the reload start/stop flow.
    val group = NotificationGroupManager.getInstance().getNotificationGroup("Compose HotSwan") ?: return
    val notification = group.createNotification(message, NotificationType.INFORMATION)
    if (setupUrl != null) {
      notification.addAction(com.intellij.notification.NotificationAction.createSimple("Setup Guide") {
        com.intellij.ide.BrowserUtil.browse(setupUrl)
      })
    }
    notification.notify(project)
  }

  override fun dispose() {
    stop()
    statsPoller.dispose()
    statsPollerActive = false
    bridgeServer.stop()
    val basePath = project.basePath
    if (basePath != null) {
      BridgeFileManager.deleteBridgeFile(basePath)
    }
    scope.cancel()
  }

  companion object {
    fun getInstance(project: Project): HotSwanService =
      project.getService(HotSwanService::class.java)


    /** Minimum gap between two restart balloons, so repeated shape-changing saves do not queue a popup each. */
    internal const val RESTART_BALLOON_THROTTLE_MS: Long = 5_000L

    /** How long the worker pre-warm waits for the EDT to name the open file before it warms its own pick. */
    internal const val SELECTED_EDITOR_WAIT_MS: Long = 2_000L

    /**
     * Period of the connection poll ([startConnectionPolling]), each tick of which asks `adb devices` and (when iOS is
     * selected) `xcrun simctl list devices booted`. Named because the device-fact memos that keep this poll cheap must
     * have a TTL longer than this period (see [com.skydoves.compose.hotswan.CONNECTED_ANDROID_MEMO_TTL_MS]), or they
     * never hit.
     */
    internal const val CONNECTION_POLL_INTERVAL_MS: Long = 2_500L
  }
}

/**
 * One connection-poll tick's verdict.
 *
 * @property connected drives the tool window's WATCHING vs "READY, Please run your app" split
 *   ([AppLivenessDecision.running]).
 * @property serial the live leg's serial ([DESKTOP_DEVICE_SERIAL] for desktop), `""` when nothing is up.
 * @property deadLeg `android` / `desktop` / `android+desktop` / `""`, surfaced to the user via
 *   [HotSwanStateListener.onLegLivenessChanged].
 * @property telemetrySerial which leg the dispatch-counter poller should follow, `""` = stop it. Not `serial`: with
 *   Android selected alongside a live Desktop app, `connected` is false while the desktop leg is serving reloads,
 *   and its telemetry (and `/api/stats`) should keep running.
 */
internal data class ConnectionPollDecision(
  val connected: Boolean,
  val serial: String,
  val deadLeg: String,
  val telemetrySerial: String,
)

/**
 * Turns one connection-poll observation into a [ConnectionPollDecision]. Pure and unit-tested.
 *
 * `running` / `serial` / `deadLeg` are delegated to [decideAppLiveness], the same rule
 * `HotReloadService.isAppRunningOnDevice` applies, re-derived from its (lossy) return value plus the desktop probe:
 * `livenessSerial` is fed back in as the Android leg only when it is a real serial, as that function passed in.
 *
 * [ConnectionPollDecision.telemetrySerial] follows the live leg, preferring the one `running` names and falling back
 * to a live Desktop leg, so a mixed selection whose Android app is down keeps reporting desktop counters.
 *
 * @param livenessConnected `first` of `isAppRunningOnDevice()`.
 * @param livenessSerial `second` of `isAppRunningOnDevice()`.
 * @param desktopAlive a desktop `HotSwanV2Server` answered (false whenever Desktop is not selected).
 */
internal fun decideConnectionPoll(
  plan: ReloadPlan,
  livenessConnected: Boolean,
  livenessSerial: String,
  desktopAlive: Boolean,
): ConnectionPollDecision {
  // The `iossim:<UDID>` pseudo-serial is a booted-simulator verdict, not an adb serial: it feeds the iOS dimension of
  // [decideAppLiveness], never the Android one. The return pair is lossy: with Android in the plan it reports on the
  // Android app alone, so a co-selected simulator's bootedness is unknown here and `deadLeg` may over-name "ios";
  // the `running` verdict is unaffected.
  val androidSerial = livenessSerial.takeIf {
    livenessConnected && it.isNotBlank() && !isDesktopPseudoSerial(it) &&
      !it.startsWith(IOS_SERIAL_PREFIX)
  }
  val iosBootedSerial = livenessSerial.takeIf { livenessConnected && it.startsWith(IOS_SERIAL_PREFIX) }
  val liveness = decideAppLiveness(plan, desktopAlive, androidSerial, iosBootedSerial)
  val telemetrySerial = when {
    liveness.running -> liveness.serial
    desktopAlive -> DESKTOP_DEVICE_SERIAL
    else -> ""
  }
  return ConnectionPollDecision(
    connected = liveness.running,
    serial = liveness.serial,
    deadLeg = liveness.deadLeg,
    telemetrySerial = telemetrySerial,
  )
}

/**
 * Picks the adb target for a device-side command, or `null` when this session has no real device and the command
 * must be skipped. Pure and unit-tested.
 *
 * The tool-window selection mixes real adb serials with pseudo-devices ([DESKTOP_DEVICE_SERIAL], `iossim:<UDID>`).
 * Handing a pseudo-serial to `adb -s` can only fail, silently for best-effort captures, and `""` (no `-s`, adb's
 * single-attached-device default) would act on whatever device is attached, e.g. saving an unrelated emulator's
 * screen as a desktop reload's before/after pair. Hence three outcomes, with a nullable return so every call site
 * handles the third:
 *  - `"<serial>"`: target it explicitly (`adb -s <serial> ...`).
 *  - `""`: nothing is selected and nothing is active: use adb's own single-device default.
 *  - `null`: the only things selected are non-adb pseudo-devices (Desktop and/or an iOS simulator), so there is no
 *    adb device to run this on. Skip the operation; never substitute an arbitrary one. `HttpBridgeServer` keys its
 *    `simctl io ... screenshot` branch and its iOS input path on this `null`.
 *
 * Android precedence: the first real serial of [activeSerials] wins, then the first real serial of [selectedSerials].
 * Blank entries are skipped, and both pseudo-serials are matched as [planReloadTargets] matches them (trimmed; the
 * desktop one case-insensitively, see [isIosPseudoSerial] / [isDesktopPseudoSerial]), so a hand-edited settings
 * entry cannot leak onto a command line.
 */
internal fun pickAdbSerialOrNull(
  activeSerials: Collection<String>,
  selectedSerials: Collection<String>,
): String? {
  fun isPseudoSerial(serial: String): Boolean =
    isDesktopPseudoSerial(serial) || isIosPseudoSerial(serial)
  fun isRealAdbSerial(serial: String): Boolean =
    serial.isNotBlank() && !isPseudoSerial(serial)
  activeSerials.firstOrNull { isRealAdbSerial(it) }?.let { return it }
  selectedSerials.firstOrNull { isRealAdbSerial(it) }?.let { return it }
  // No real serial anywhere. If a non-adb pseudo-device is what the user selected, this session has no adb device
  // and the caller must skip; otherwise nothing was selected, so fall through to adb's single-attached-device default.
  val pseudoSelected = activeSerials.any { isPseudoSerial(it) } || selectedSerials.any { isPseudoSerial(it) }
  return if (pseudoSelected) null else ""
}

/**
 * The `String` view of [pickAdbSerialOrNull], collapsing "no real device" onto `""`.
 *
 * Not for new call sites: `""` means "adb's default device", so this cannot express "skip". Production code goes
 * through [pickAdbSerialOrNull].
 */
internal fun pickAdbSerial(
  activeSerials: Collection<String>,
  selectedSerials: Collection<String>,
): String = pickAdbSerialOrNull(activeSerials, selectedSerials) ?: ""
