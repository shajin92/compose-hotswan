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

import com.skydoves.compose.hotswan.watcher.MAX_DEBOUNCE_DELAY_MS
import com.skydoves.compose.hotswan.watcher.summarizeFileNames
import java.util.concurrent.TimeUnit

/**
 * Every save the watcher counts as watched ends in the outcome its reload records, or is named.
 *
 * Without this, a save dropped while an agent's reload ran, a queue a reload ended without draining, or a
 * reload that ended without an outcome would leave nothing on screen, and "HotSwan did not notice" would
 * read like "nothing changed". The ledger follows each save to the outcome its reload records
 * ([HotSwanService.lastReloadResult]) and names it, by phase, when it leaves that path:
 *
 *  - Lost, forgotten once named: seen but not admitted within [admitBoundMs]
 *    ([SaveAlertCause.NEVER_ADMITTED], or [SaveAlertCause.DROPPED] when the watcher discarded it), or
 *    admitted by a reload that ended with no outcome ([SaveAlertCause.ENDED_WITHOUT_RESULT]).
 *  - Stuck, named once and still followed: queued with no reload running for [queueBoundMs]
 *    ([SaveAlertCause.STILL_QUEUED]), or admitted by a reload with no result for [reloadBoundMs]
 *    ([SaveAlertCause.STILL_RELOADING]). A later outcome still ends them.
 *
 * Neither claims the edit is missing from the screen (another reload of the module may have compiled it),
 * only that no reload of this save reported, so the lines are amber, not red.
 *
 * Bounds use a monotonic clock ([saveWatchdogNowMs]) so a sleeping laptop does not age a reload. The one
 * wall-clock input is an admission's time, compared with a file's mtime, so a write a reload already read
 * but the watcher reports late belongs to that reload (see [seen]). Otherwise pure, so each rule is a unit
 * test.
 */
internal class SaveWatchdog(
  private val admitBoundMs: Long = SAVE_ADMIT_BOUND_MS,
  private val queueBoundMs: Long = SAVE_QUEUE_BOUND_MS,
  private val reloadBoundMs: Long = SAVE_RELOAD_BOUND_MS,
) {
  private enum class Phase { SEEN, QUEUED, IN_RELOAD }

  private class Save(val path: String, var phase: Phase, var sinceMs: Long, var dropped: Boolean) {
    var reloadId = 0L

    /** A stuck-save notice was given; the save is still followed, but never named twice. */
    var named = false
  }

  /** The latest reload that admitted a path, and when (wall clock, the clock a file's mtime is on). */
  private class Admission(val reloadId: Long, val wallMs: Long)

  private val saves = ArrayList<Save>()
  private val activeReloads = HashSet<Long>()
  private val reloadsWithOutcome = HashSet<Long>()
  private val lastAdmission = HashMap<String, Admission>()
  private var nextReloadId = 1L
  private var lastReloadEndedMs = 0L

  /** [seen] with no write times: nothing can be shown to have been read already. */
  fun seen(paths: Collection<String>, nowMs: Long, dropped: Boolean = false): Unit =
    seen(paths.associateWith { 0L }, nowMs, dropped)

  /**
   * The watcher saw [writes] (path to the file's write time, wall clock, `0` unknown); [dropped] when it discarded
   * them (an agent's reload was running).
   */
  @Synchronized
  fun seen(writes: Map<String, Long>, nowMs: Long, dropped: Boolean = false) {
    if (!dropped) {
      // The watcher has one debounce timer for every Kotlin save and this save restarted it, so every save
      // still waiting on it waits again. A dropped save never reached the timer.
      for (save in saves) if (save.phase == Phase.SEEN && !save.dropped) save.sinceMs = nowMs
    }
    for ((rawPath, writtenAtWallMs) in writes) {
      val path = ledgerKey(rawPath)
      // A write a reload had already been admitted for when it was made, reported late: the VFS refresh runs up
      // to 5 s behind the disk, and an agent's reload suppresses the watcher meanwhile. The reload reads the file
      // after its admission, so its outcome is this write's outcome, and nothing is left to follow once it has one.
      val admission = lastAdmission[path]
      if (admission != null && writtenAtWallMs in 1L..admission.wallMs) {
        val open = admission.reloadId in activeReloads && admission.reloadId !in reloadsWithOutcome
        if (open && saves.none { it.path == path && it.phase == Phase.IN_RELOAD && it.reloadId == admission.reloadId }) {
          saves += Save(path, Phase.IN_RELOAD, nowMs, dropped).also { it.reloadId = admission.reloadId }
        }
        continue
      }
      val pending = saves.firstOrNull { it.path == path && it.phase != Phase.IN_RELOAD }
      when {
        // A save no reload has admitted yet is covered by the reload that admits it, which reads the newest content.
        pending?.phase == Phase.SEEN -> {
          pending.sinceMs = nowMs
          pending.dropped = pending.dropped && dropped
        }
        pending?.phase == Phase.QUEUED -> Unit
        // Includes a path whose earlier save a running reload admitted: that reload may already have read the
        // file, so this save needs an outcome of its own.
        else -> saves += Save(path, Phase.SEEN, nowMs, dropped)
      }
    }
  }

  /** [paths] were queued behind the reload in flight (the service's deferral). */
  @Synchronized
  fun queued(paths: Collection<String>, nowMs: Long) {
    val wanted = paths.mapTo(HashSet(), ::ledgerKey)
    for (save in saves) {
      if (save.phase == Phase.SEEN && save.path in wanted) {
        save.phase = Phase.QUEUED
        save.sinceMs = nowMs
      }
    }
  }

  /**
   * A reload was admitted for [paths] at [nowMs] ([wallMs] on the wall clock, `0` to record no admission). Returns
   * the id its outcome and its end are reported under.
   */
  @Synchronized
  fun admitted(paths: Collection<String>, nowMs: Long, wallMs: Long = 0L): Long {
    val id = nextReloadId++
    activeReloads += id
    val wanted = paths.mapTo(HashSet(), ::ledgerKey)
    if (wallMs > 0L) for (path in wanted) lastAdmission[path] = Admission(id, wallMs)
    for (save in saves) {
      if (save.phase != Phase.IN_RELOAD && save.path in wanted) {
        save.phase = Phase.IN_RELOAD
        save.sinceMs = nowMs
        save.reloadId = id
        save.named = false
      }
    }
    return id
  }

  /** Reload [reloadId] recorded an outcome: the terminal outcome of every save it admitted. */
  @Synchronized
  fun outcome(reloadId: Long) {
    saves.removeAll { it.phase == Phase.IN_RELOAD && it.reloadId == reloadId }
    if (reloadId in activeReloads) reloadsWithOutcome += reloadId
  }

  /**
   * Reload [reloadId]'s job completed, whether it ran, failed, or was cancelled before it started. A save it admitted
   * that is still here got no outcome, and is returned to be named. A user's Cancel or Stop removed its own saves
   * first ([discardInFlight], [discardAll]), so what remains was lost by the service, not by the user.
   */
  @Synchronized
  fun reloadEnded(reloadId: Long, nowMs: Long): List<SaveAlert> {
    if (activeReloads.remove(reloadId)) lastReloadEndedMs = nowMs
    reloadsWithOutcome -= reloadId
    val orphans = saves.filter { it.phase == Phase.IN_RELOAD && it.reloadId == reloadId }
    if (orphans.isEmpty()) return emptyList()
    saves.removeAll { it.phase == Phase.IN_RELOAD && it.reloadId == reloadId }
    return listOf(SaveAlert(orphans.map { it.path }.distinct(), SaveAlertCause.ENDED_WITHOUT_RESULT))
  }

  /**
   * The user cancelled the reload in flight: "Reload cancelled by user" is its saves' outcome. The reload still
   * counts as running until its job completes, because a cancelled reload blocked outside Gradle runs on and drains
   * the queue itself.
   */
  @Synchronized
  fun discardInFlight() {
    saves.removeAll { it.phase == Phase.IN_RELOAD }
  }

  /**
   * HotSwan is stopping. Returns the saves only this ledger knew about (seen but not yet queued, or in the reload
   * being stopped), for the stop to name; the queued ones are named by the queue's own notice.
   */
  @Synchronized
  fun discardAll(): List<String> {
    val unnamed = saves.filter { it.phase != Phase.QUEUED }.map { it.path }.distinct()
    saves.clear()
    activeReloads.clear()
    reloadsWithOutcome.clear()
    lastAdmission.clear()
    lastReloadEndedMs = 0L
    return unnamed
  }

  /** The saves past their bound, grouped by cause. Empty on almost every call. */
  @Synchronized
  fun sweep(nowMs: Long): List<SaveAlert> {
    val due = LinkedHashMap<SaveAlertCause, MutableList<String>>()
    val iterator = saves.iterator()
    while (iterator.hasNext()) {
      val save = iterator.next()
      val cause = when (save.phase) {
        Phase.SEEN -> when {
          nowMs - save.sinceMs <= admitBoundMs -> null
          save.dropped -> SaveAlertCause.DROPPED
          else -> SaveAlertCause.NEVER_ADMITTED
        }
        // Measured from the later of the queueing and the last reload's end, and only while no reload runs: a queue
        // waits legitimately for as long as the reload in front of it takes.
        Phase.QUEUED -> SaveAlertCause.STILL_QUEUED.takeIf {
          !save.named && activeReloads.isEmpty() && nowMs - maxOf(save.sinceMs, lastReloadEndedMs) > queueBoundMs
        }
        Phase.IN_RELOAD -> SaveAlertCause.STILL_RELOADING.takeIf { !save.named && nowMs - save.sinceMs > reloadBoundMs }
      } ?: continue
      if (cause.lost) iterator.remove() else save.named = true
      due.getOrPut(cause) { ArrayList() } += save.path
    }
    return due.map { (cause, paths) -> SaveAlert(paths.distinct(), cause) }
  }

  /** Saves still awaiting an outcome that nothing has named yet; this must reach zero. */
  @Synchronized
  fun unnamedCount(): Int = saves.count { !it.named }

  /** Saves still awaiting an outcome, named or not. */
  @Synchronized
  fun pendingCount(): Int = saves.size
}

/**
 * Why a save left the path to an outcome; see [SaveWatchdog]. [lost]: the ledger forgets it once named. [token] is
 * the machine-readable part of the line, so a log parser can tell these apart without reading the prose.
 */
internal enum class SaveAlertCause(val token: String, val lost: Boolean) {
  NEVER_ADMITTED("never-admitted", lost = true),
  DROPPED("dropped", lost = true),
  ENDED_WITHOUT_RESULT("ended-without-result", lost = true),
  STILL_QUEUED("still-queued", lost = false),
  STILL_RELOADING("still-reloading", lost = false),
}

/** Saves of [paths] named for [cause]. */
internal data class SaveAlert(val paths: List<String>, val cause: SaveAlertCause)

/**
 * The line that names a [SaveAlert]. Its own head, not the reload announcement's `hot reload failed:`: log parsers
 * pair a `Detected:` with the next announcement, and this line belongs to no reload of its own.
 */
internal fun saveAlertLine(alert: SaveAlert, reloadBoundMs: Long = SAVE_RELOAD_BOUND_MS): String {
  val files = summarizeFileNames(alert.paths)
  return "$SAVE_ALERT_HEAD(${alert.cause.token}): " + when (alert.cause) {
    SaveAlertCause.NEVER_ADMITTED ->
      "no reload started for a save of $files. Save the file again; if this repeats, stop and start HotSwan."
    SaveAlertCause.DROPPED ->
      "no reload started for a save of $files: it arrived while an agent's reload (MCP) of the same file was " +
        "running, so the watcher left it to that reload. Save the file again."
    SaveAlertCause.ENDED_WITHOUT_RESULT ->
      "the reload started for $files ended without reporting a result, so whether it reached the app is " +
        "unknown. Save the file again; the IDE log (Help > Show Log) has the reload's last lines."
    SaveAlertCause.STILL_QUEUED ->
      "a save of $files is still queued: the reload it waited for ended without picking it up. Save the file " +
        "again to reload it."
    SaveAlertCause.STILL_RELOADING ->
      "the reload started for $files has had no result for ${reloadBoundMs / 60_000} minutes and may be " +
        "hung. Cancel it in the HotSwan tool window (or stop and start HotSwan), then save again."
  }
}

/**
 * What a Stop says about the saves only the watchdog knew about ([SaveWatchdog.discardAll]): seen but not yet
 * queued, or in the reload the Stop cancels. `null` when there are none, so a plain Stop gains no line.
 */
internal fun unreloadedAtStopNotice(paths: List<String>): String? =
  paths.takeIf { it.isNotEmpty() }?.let {
    // "before reporting", not "before reloading": a reload the Stop cancels can still land, its body having no
    // point at which a cancel is seen.
    "$SAVE_ALERT_HEAD(stopped): HotSwan stopped before reporting on a save of ${summarizeFileNames(it)}. Save it " +
      "again once HotSwan is watching."
  }

/**
 * The paths the ledger keys on. The watcher reports absolute VFS paths; a reload the bridge starts can name files
 * relative to the project (`hotswan_revert_change` passes on the caller's own strings), so both are resolved
 * against [basePath] and normalized, or a covered save would be named as lost.
 */
internal fun saveLedgerPaths(files: Collection<String>, basePath: String?): List<String> = files.map { path ->
  val file = java.io.File(path)
  when {
    file.isAbsolute -> ledgerKey(file.normalize().path)
    basePath != null -> ledgerKey(java.io.File(basePath, path).normalize().path)
    else -> ledgerKey(path)
  }
}

/**
 * One spelling per file for every ledger key: the VFS reports `C:/p/A.kt` on Windows while `java.io.File` yields
 * `C:\p\A.kt`, and a save keyed one way and admitted the other was named as never admitted (#43).
 */
internal fun ledgerKey(path: String): String = path.replace('\\', '/')

/** Every [saveAlertLine] starts with this. */
internal const val SAVE_ALERT_HEAD: String = "save watchdog "

/** The clock every [SaveWatchdog] call is given: monotonic, so a sleeping laptop does not age a reload. */
internal fun saveWatchdogNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

/**
 * Seen to admitted: the longest debounce the watcher honours plus slack. [SaveWatchdog.seen] restarts every waiting
 * clock whenever the watcher's single debounce timer restarts, so only a save whose flush never came waits longer.
 */
internal const val SAVE_ADMIT_BOUND_MS: Long = MAX_DEBOUNCE_DELAY_MS + 5_000L

/** How long a queued save may wait with no reload running before it is named. A drain takes 0.5 s. */
internal const val SAVE_QUEUE_BOUND_MS: Long = 15_000L

/**
 * A reload with no result after this is named as possibly hung. Above the longest reload the Gradle timeouts allow:
 * up to three invocations (phase 1, the ambiguity recovery, phase 2) of 300 s each on an iOS leg.
 */
internal const val SAVE_RELOAD_BOUND_MS: Long = 20 * 60_000L

/** How often the service sweeps the ledger. */
internal const val SAVE_WATCHDOG_TICK_MS: Long = 2_000L
