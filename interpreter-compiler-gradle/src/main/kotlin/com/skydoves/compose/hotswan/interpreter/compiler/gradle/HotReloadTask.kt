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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.protocol.Protocol
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.work.DisableCachingByDefault
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import javax.inject.Inject

/** Device-side port file the `HotSwanV2Server` writes under the app's `filesDir`. */
internal const val HOTSWAN_PORT_FILE_NAME: String = "hotswan_v2_port"

/**
 * Host-side forward base: an Android forward must never land on 8601.
 *
 * The device server port-scans from [HOTSWAN_PORT_SCAN_START]; the host end of `adb forward` is a
 * distinct reserved port derived from it. Otherwise an Android forward would bind the 8601 an iOS
 * simulator server may already hold on this machine, and the two legs would push into each other.
 * `deviceSlot` reserves a band per device for multi-device fan-out.
 */
internal const val ANDROID_LOCAL_FORWARD_BASE: Int = 8640

internal fun androidLocalForwardPort(devicePort: Int, deviceSlot: Int = 0): Int =
  ANDROID_LOCAL_FORWARD_BASE + deviceSlot * HOTSWAN_PORT_SCAN_RANGE +
    (devicePort - HOTSWAN_PORT_SCAN_START).coerceIn(0, HOTSWAN_PORT_SCAN_RANGE - 1)

/**
 * @property port the device port this push will use.
 * @property portToCache the port to memoize, or null when nothing may be memoized.
 * @property fellBack true iff [port] is the configured default because discovery produced no answer,
 *   i.e. the endpoint is a guess rather than something the app named. Distinct from
 *   `port == configuredPort`, which a genuine discovery can also produce (the app really is on 8601).
 *   Nothing refuses on this alone; see `HotReloadMarkers.unroutable` for the conjunction it is part of.
 */
internal class ResolvedDevicePort(val port: Int, val portToCache: Int?, val fellBack: Boolean = false)

/**
 * The port decision as a pure function (driven directly by `HotReloadPortDiscoveryTest`). The cache-aware
 * resolver delegates to it and only adds cache reads/writes and the discovery log line. A failed
 * discovery falls back but must not be memoized, or one bad probe pins the wrong port for the rest of
 * the daemon session.
 */
internal fun resolveDevicePort(cachedPort: Int?, discovered: Int?, configuredPort: Int): ResolvedDevicePort =
  when {
    // Cache hit: reuse, re-cache nothing. Not a fallback: only a genuine discovery is ever cached, so a
    // hit is an answer the app gave in this daemon session.
    cachedPort != null -> ResolvedDevicePort(cachedPort, null)
    discovered != null -> ResolvedDevicePort(discovered, discovered) // genuine discovery: memoize it
    // Discovery failed: fall back, do not cache, and say that it is a fallback.
    else -> ResolvedDevicePort(configuredPort, null, fellBack = true)
  }

/**
 * What one `adb forward` attempt established, so callers can see a failed forward instead of dialing
 * the host port anyway and landing in whatever leftover forward holds it.
 */
internal class ForwardOutcome(
  /** true iff `127.0.0.1:<local>` is believed to reach this device, established now or memoized. */
  val established: Boolean,
  /** adb's own text when it refused, `""` otherwise. Quoted verbatim in the refusal. */
  val adbOutput: String = "",
) {
  internal companion object {
    /** Nothing was attempted (not the Android leg, or already memoized); never a failure. */
    val NOT_ATTEMPTED: ForwardOutcome = ForwardOutcome(established = true)
  }
}

/**
 * What one completed `adb forward` spawn means. Pure, so it is unit-testable apart from the method that
 * spawns the process.
 *
 * `exit == 0` is the only evidence that `127.0.0.1:<local>` now reaches this device. Anything else is adb
 * declining, and adb's own words are carried through so the refusal quotes the real cause.
 */
internal fun forwardOutcomeOf(exit: Int, adbOutput: String): ForwardOutcome =
  if (exit == 0) ForwardOutcome(established = true) else ForwardOutcome(established = false, adbOutput = adbOutput)

/**
 * May this push leave the machine at all, identity aside?
 *
 * Pure, so every combination is unit-tested. Refuses only when the pusher can prove it does not know
 * where the push is going and that the endpoint it would use is not one it established:
 *
 *  - [discoveryActive]: false for `-PhotswanDevicePort` (the port is an instruction), the JVM desktop leg
 *    (no adb, no device) and the iOS leg. None has a forward to fail, and refusing would break a working
 *    leg.
 *  - [portFellBack]: false whenever the app named its port (in this push or earlier in the daemon
 *    session). A named port is not a guess.
 *  - `!`[forwardEstablished]: false when `adb forward` succeeded, was memoized, or was never attempted. The
 *    common single-device case, app not running, forwards fine and then fails to connect, which is an
 *    honest, well-reported outcome.
 *
 * Only the conjunction describes the dangerous case: two devices and no `ANDROID_SERIAL`, so `adb forward`
 * and `adb run-as` both exit 1, the port silently defaults to 8601, and a leftover foreign forward makes
 * the host end answer anyway. Delivering there would push into some other app.
 *
 * This is also the only refusal that works against a peer whose runtime predates
 * `Messages.Heartbeat.packageName`: such a peer names nobody, so the identity gate is inert against it.
 */
internal fun shouldRefuseAsUnroutable(
  discoveryActive: Boolean,
  portFellBack: Boolean,
  forwardEstablished: Boolean,
): Boolean = discoveryActive && portFellBack && !forwardEstablished

/**
 * The host port to dial for [devicePort]: the same port on the desktop leg (no adb, no forward), the
 * isolated 8640+ port whenever this task establishes an `adb forward`. Every connect site goes through
 * here, or the forward would be established on one port and the socket opened on another.
 */
internal fun hostPortFor(useAdb: Boolean, isLoopback: Boolean, devicePort: Int): Int =
  if (useAdb && isLoopback) androidLocalForwardPort(devicePort) else devicePort

/**
 * The `adb` argv for device server-port discovery. `HotReloadPortDiscoveryTest` pins its shape; the
 * `-s <serial>` insertion is what makes discovery deterministic with more than one device attached.
 */
internal fun devicePortDiscoveryCommand(appId: String, serial: String?): List<String> =
  adbArgv(serial.orEmpty(), "shell", "run-as", appId, "cat", "files/$HOTSWAN_PORT_FILE_NAME")

/**
 * Promotes one directory's pending fingerprint sidecar, subject to all three guards. Top-level so
 * `HostSkippedFingerprintHoldTest` can drive the hold/promote decision directly.
 *
 * A promote must never carry a claim across a process boundary. The committed record means "app process
 * `<app-session>` holds these exact bytes", so every row must have been proven against that process.
 * [EmittedClassFingerprint.bodyHoldingUndelivered]'s middle branch ("not delivered, but already committed
 * at that exact hash, so the app already holds these bytes") reads that proof from [prior], and the whole
 * promoted body is then stamped with the session that took this push. If the two sessions differed,
 * unproven claims about a dead process would become stamped claims about the live one, and
 * [recordDescribesRunningApp] would trust them from the next push on: the push filters would withhold
 * bodies the running app never received, and the edit would stay stale.
 *
 * So [prior] is consulted only when it describes the process that just took this push, decided by the
 * same predicate the push-side filters use ([recordDescribesRunningApp], including its "both unstamped"
 * case). Otherwise the promoted record is exactly what this push proved: the delivered rows. Anything
 * dropped is reported by `changedSince` on the next build and re-delivered.
 */
internal fun promotePendingFingerprintIn(
  dir: java.io.File,
  skippedClasses: Collection<String>,
  deliveredInternalNames: Collection<String>,
  appSessionId: String? = null,
  /** Gathered classes the sidecar does not name, recorded by the same rules ([appOwnClassesTheRecordMisses]). */
  gatheredUnnamed: Map<String, String> = emptyMap(),
): java.io.File? {
  val sidecar = java.io.File(dir, EmittedClassFingerprint.PENDING_SIDECAR_NAME)
  if (!sidecar.isFile) return null
  val text = sidecar.readText()
  val targetPath = EmittedClassFingerprint.promoteTargetOf(text) ?: return null
  val target = java.io.File(targetPath)
  val priorText = target.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
  val prior = if (recordDescribesRunningApp(priorText, appSessionId)) {
    EmittedClassFingerprint.parse(priorText)
  } else {
    emptyMap()
  }
  val body = EmittedClassFingerprint.committedBodyOf(text)
    ?.let { EmittedClassFingerprint.bodyNamingAlso(it, gatheredUnnamed) }
    ?.let { EmittedClassFingerprint.bodyWithoutSkipped(it, skippedClasses) }
    ?.let { EmittedClassFingerprint.bodyHoldingUndelivered(it, prior, deliveredInternalNames) }
    ?.let { EmittedClassFingerprint.withSession(it, appSessionId) }
    ?: return null
  target.parentFile?.mkdirs()
  val tmp = java.io.File(target.parentFile, "${target.name}.tmp-${System.nanoTime()}")
  tmp.writeText(body)
  if (!tmp.renameTo(target)) {
    target.writeText(body)
    tmp.delete()
  }
  return target
}

/** Server port-scan base (mirrors `HotSwanV2Server`), also [HotReloadTask.port]'s default. */
internal const val HOTSWAN_PORT_SCAN_START: Int = 8601

/** Server port-scan width (mirrors `HotSwanV2Server`'s `PORT_SCAN_RANGE`). */
internal const val HOTSWAN_PORT_SCAN_RANGE: Int = 20

/**
 * Parses the (possibly stderr-merged) stdout of `adb shell run-as <appId> cat files/hotswan_v2_port` into
 * a valid device server port, or null. Takes the first line holding an integer in `[START, START+RANGE)`,
 * so a `run-as` warning ahead of the value and a bare `"8603"` without a newline both work.
 */
internal fun parseDiscoveredPort(raw: String): Int? =
  raw.lineSequence()
    .mapNotNull { it.trim().toIntOrNull() }
    .firstOrNull { it in HOTSWAN_PORT_SCAN_START until (HOTSWAN_PORT_SCAN_START + HOTSWAN_PORT_SCAN_RANGE) }

/**
 * Every `adb` this task spawns must name its device.
 *
 * With more than one device attached (a phone next to a running emulator is ordinary), a bare `adb ...`
 * exits 1 with `adb: more than one device/emulator` and does nothing. Both spawns here would degrade
 * silently: the forward recorded as established and the port read falling back to 8601, so the user
 * would be told to check things that are already fine.
 *
 * `adb` honors an inherited `ANDROID_SERIAL`, which covers the single-device case and the case where it
 * is set; this makes sure a serial the task has in hand is used, and keeps the argv a pure value a unit
 * test can assert. A blank [serial] emits the plain `adb ...` argv.
 */
internal fun adbArgv(serial: String, vararg args: String): List<String> =
  if (serial.isBlank()) listOf("adb") + args else listOf("adb", "-s", serial) + args

/**
 * Resolves the `adb` binary, because `adb` is not always on the Gradle daemon's `PATH`.
 *
 * [adbArgv] names the program `"adb"`, which requires the SDK's `platform-tools` on `PATH`. A Gradle
 * daemon spawned by a Finder-launched Android Studio has launchd's `PATH=/usr/bin:/bin:/usr/sbin:/sbin`,
 * so every spawn would fail with `IOException: Cannot run program "adb"`, which both call sites swallow:
 * discovery returns null (silently keeping the 8601 default) and no forward is established. The IDE
 * resolves the SDK itself ([HotReloadService.resolveAdbPath]); this is the task's equivalent.
 *
 * The resolution order mirrors the IDE's, minus `local.properties` (reading it would need a new task input
 * and fragment the configuration-cache bucket; the env vars and the standard SDK locations cover the
 * known cases). `null` means "keep the bare `"adb"`", so this can only add capability: a daemon that
 * already had `adb` on `PATH` spawns the same thing as before.
 *
 * Pure (environment and file existence are injected), so it is unit-tested without a filesystem.
 */
internal fun resolveAdbExecutable(
  env: (String) -> String?,
  fileExists: (String) -> Boolean,
  userHome: String?,
  isWindows: Boolean = false,
): String? {
  val exe = if (isWindows) "adb.exe" else "adb"
  val roots = buildList {
    env("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(it) }
    env("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(it) }
    userHome?.takeIf { it.isNotBlank() }?.let { home ->
      val defaults = listOf(
        "$home/Library/Android/sdk", // macOS
        "$home/Android/Sdk", // Linux
        "$home/AppData/Local/Android/Sdk", // Windows
      )
      // The running platform's own default comes first, so a stray `~/Library/Android/sdk` in a synced
      // home cannot outrank `%LOCALAPPDATA%` on Windows.
      addAll(if (isWindows) defaults.reversed() else defaults)
    }
  }
  return roots.asSequence()
    .map { "$it/platform-tools/$exe" }
    .firstOrNull(fileExists)
}

/**
 * [argv] with its leading `"adb"` replaced by [adbPath], or unchanged when nothing resolved.
 *
 * Separate from [adbArgv] on purpose: [adbArgv] states the argv shape (which device is named, and where)
 * and its tests assert it token by token, while this decides which `adb` binary runs it.
 */
internal fun withResolvedAdb(argv: List<String>, adbPath: String?): List<String> =
  if (adbPath == null || argv.firstOrNull() != "adb") argv else listOf(adbPath) + argv.drop(1)

/** [resolveAdbExecutable] against the real environment, resolved once per daemon. */
internal val resolvedAdbExecutable: String? by lazy {
  resolveAdbExecutable(
    env = { System.getenv(it) },
    fileExists = { java.io.File(it).canExecute() },
    userHome = System.getProperty("user.home"),
    isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win"),
  )
}

/** Every `adb` this task spawns: the [adbArgv] shape, run by the [resolvedAdbExecutable] binary. */
internal fun adbCommand(serial: String, vararg args: String): List<String> =
  withResolvedAdb(adbArgv(serial, *args), resolvedAdbExecutable)

/**
 * Aligns the child's `ANDROID_SERIAL` with HotSwan's device decision.
 *
 * A Gradle daemon launched by Android Studio can carry `ANDROID_SERIAL=""` in its real process environment
 * while `System.getenv()` reflects the client's environment, so [serial] is blank and this code cannot see
 * it. `ProcessBuilder.start()` passes `envp = null` when `environment()` was never called, so the child would
 * inherit that empty value and `adb` would look for the device named `''`
 * (`adb: error: device '' not found`), failing both the forward and port discovery.
 *
 * Named: the child gets the same serial the argv carries. Not named: the child inherits none, so `adb` picks
 * the single attached device. Pure (the map is injected), so it is unit-tested without spawning anything.
 */
internal fun alignAdbSerialEnv(env: MutableMap<String, String>, serial: String) {
  if (serial.isBlank()) env.remove("ANDROID_SERIAL") else env["ANDROID_SERIAL"] = serial
}

/**
 * The one `ProcessBuilder` every `adb` spawn goes through: [argv] run by the resolved binary, stderr
 * merged, and the child's `ANDROID_SERIAL` aligned to [serial] by [alignAdbSerialEnv].
 *
 * Calling [ProcessBuilder.environment] matters in itself: it makes the JVM pass an explicit `envp`
 * instead of `null`, so the daemon's stale real environment cannot reach `adb`.
 */
internal fun adbProcessBuilder(serial: String, argv: List<String>): ProcessBuilder =
  ProcessBuilder(withResolvedAdb(argv, resolvedAdbExecutable))
    .redirectErrorStream(true)
    .also { alignAdbSerialEnv(it.environment(), serial) }

/**
 * The `adb forward` this task issues. One builder, so a remedy can never quote a command that was not
 * run: [HotReloadMarkers.readTimeout], [HotReloadMarkers.adbForwardFailed] and
 * [HotReloadMarkers.connectFailure] all render the forward from the same argv the process spawns,
 * including the isolated host port ([ANDROID_LOCAL_FORWARD_BASE]) and the `-s <serial>` (without it,
 * running the printed command with two devices attached would rebind the forward to the wrong one).
 *
 * The program stays the bare `adb`, not [resolvedAdbExecutable]: the absolute SDK path works around the
 * daemon's stripped `PATH` (see [withResolvedAdb]) and is not what a user should type in their shell.
 */
internal fun adbForwardArgv(serial: String, localPort: Int, devicePort: Int): List<String> =
  adbArgv(serial, "forward", "tcp:$localPort", "tcp:$devicePort")

/** [adbForwardArgv] as the command text a remedy quotes. */
internal fun adbForwardCommand(serial: String, localPort: Int, devicePort: Int): String =
  adbForwardArgv(serial, localPort, devicePort).joinToString(" ")

/**
 * True when [adbOutput] is adb's own "you did not say which device" complaint. Matched on adb's text
 * rather than on the exit code alone, so the remedy is only prescribed when it is the remedy.
 */
internal fun isAdbAmbiguousDeviceError(adbOutput: String): Boolean =
  adbOutput.contains("more than one device", ignoreCase = true)

/**
 * Best-effort device server-port discovery (several HotSwan apps can coexist). Runs
 * `adb shell run-as <appId> cat files/hotswan_v2_port` and [parseDiscoveredPort]s it. Returns null (the
 * caller keeps the 8601 default) when [appId] is null or blank, adb/run-as fails (app not installed, not
 * debuggable, no device), the file is absent, or the value is out of range. Never throws.
 */
internal fun discoverDevicePort(appId: String?, serial: String = ""): Int? {
  if (appId.isNullOrBlank()) return null
  val raw = runCatching {
    // Through [adbProcessBuilder], not a bare `ProcessBuilder`: a failed `run-as` silently returns null
    // and the caller keeps the 8601 default, so an inherited empty `ANDROID_SERIAL` would misroute the
    // port with nothing in any log.
    val proc = adbProcessBuilder(serial, devicePortDiscoveryCommand(appId, serial)).start()
    val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
    proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
    out
  }.getOrNull() ?: return null
  return parseDiscoveredPort(raw)
}

/**
 * Drops cross-module classes that were already confirmed delivered.
 *
 * A cross-module mirror dir (`interp-crossmodule/<comp>/`) is only rewritten when that module's
 * `extract<V>InterpClasses` re-runs, while its committed `emitted-fingerprint/<comp>.txt` is advanced
 * separately by [HotReloadTask.promotePendingFingerprints] after a confirmed push. So after module A's
 * change is pushed and promoted, A's delivered `.class` files stay in its mirror; editing an unrelated
 * module B leaves A's extract up to date, and A's mirror would re-push its unchanged classes on every
 * reload, each flagged `staticInitChanged` on first push, triggering a whole-tree recompose.
 *
 * Returns, for one mirror dir, the `.class` files whose current hash is already in that dir's committed
 * fingerprint (exactly what [EmittedClassFingerprint.changedSince] would not report), so the caller can
 * subtract them from the push gather. Keyed off the committed fingerprint only, so an unconfirmed change
 * is never dropped:
 *  - a genuine edit has a new hash and the committed record is not yet advanced: pushed;
 *  - after a failed or restart push the committed record never advanced: re-delivered on the next reload;
 *  - an already-delivered class is listed as `name -> thisHash`: dropped.
 *
 * Fail-safe: the committed file path comes from the mirror's `.emitted-fingerprint.pending` sidecar header
 * ([EmittedClassFingerprint.promoteTargetOf]). If the sidecar is absent or malformed, or the committed
 * file is missing or unreadable, nothing is stale and every class pushes. A `.class` that cannot be read
 * or parsed is never reported stale either.
 */
internal fun staleDeliveredClassFilesIn(
  mirrorDir: java.io.File,
  deviceSessionId: String? = null,
): Set<String> {
  if (!mirrorDir.isDirectory) return emptySet()
  // Resolve this mirror dir's committed fingerprint through its pending sidecar header.
  val committedText: String? = run {
    val sidecar = java.io.File(mirrorDir, EmittedClassFingerprint.PENDING_SIDECAR_NAME)
    val targetPath = sidecar.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { EmittedClassFingerprint.promoteTargetOf(it) }
      ?: return@run null
    val committedFile = java.io.File(targetPath)
    if (!committedFile.isFile) return@run null
    runCatching { committedFile.readText() }.getOrNull()
  }
  // Same proof obligation as [staleDeliveredAppOwnWithSurvivorBytes]; see its KDoc.
  if (!recordDescribesRunningApp(committedText, deviceSessionId)) return emptySet()
  val committed: Map<String, String> = EmittedClassFingerprint.parse(committedText)
  if (committed.isEmpty()) return emptySet()
  val stale = LinkedHashSet<String>()
  mirrorDir.walkTopDown()
    .filter { it.isFile && it.name.endsWith(".class") }
    .forEach { f ->
      val bytes = runCatching { f.readBytes() }.getOrNull() ?: return@forEach
      val internalName = try {
        ClassReader(bytes).className
      } catch (_: Exception) {
        return@forEach
      }
      // Stale iff the committed fingerprint already records this exact byte hash for the class: it was
      // delivered and promoted, so changedSince(committed, current) would not include it.
      if (committed[internalName] == EmittedClassFingerprint.hash(bytes)) {
        stale += f.absolutePath
      }
    }
  return stale
}

/**
 * The app module's own twin of [staleDeliveredClassFilesIn]: resolves this module's committed emitted
 * fingerprint from [appOwnMirrorDir]'s pending sidecar and reports which of [candidates] (the full
 * `interp/`, `interp-coroutine/` and verbatim `.class` files in the push gather) are already delivered and
 * promoted (current bytes equal the committed hash), so the caller can drop them. Keyed by internal name,
 * not path, because the candidates live under `interp/`, not under the mirror dir.
 *
 * Same fail-safe contract as [staleDeliveredClassFilesIn]: an absent or malformed sidecar, a missing or
 * unreadable committed file, or an unreadable candidate means that class is not stale and ships. A class
 * is dropped only on an exact committed-hash match, so new, changed and unconfirmed classes all survive.
 */
internal fun staleDeliveredAppOwnClassFilesIn(
  appOwnMirrorDir: java.io.File?,
  candidates: List<java.io.File>,
  deviceSessionId: String? = null,
): Set<String> =
  staleDeliveredAppOwnWithSurvivorBytes(appOwnMirrorDir, candidates, deviceSessionId).stalePaths

/**
 * Whether a committed fingerprint may be believed about the app being talked to right now.
 *
 * The committed record says "the running app already holds these exact bytes". It lives in `build/`, and
 * no `adb install`, force-stop, crash or OS kill touches it, while a new process starts from the
 * install-time DEX holding none of what was pushed to its predecessor. Without this check the record
 * would outlive the process it describes and the push filters would keep dropping classes the live app
 * does not have, which no device-side signal can catch (the device only reports on what it received).
 *
 * The gate is a proof, not a heuristic: filtering is allowed only when the record carries an app-session
 * stamp, the app reports a session id, and the two are equal. A record that names a session is trusted
 * only on an exact match; a runtime too old to answer, an unreachable or garbled probe, or a different
 * process drops nothing, the same fail-safe direction as a missing fingerprint: ship more, never less.
 *
 * In an ordinary editing session (the app started once and edited for hours) the proof holds on every
 * push. The safe direction costs one full push per app process, the first one after a restart or
 * reinstall.
 */
internal fun recordDescribesRunningApp(committedText: String?, deviceSessionId: String?): Boolean {
  val recorded = EmittedClassFingerprint.sessionOf(committedText)
  // An unstamped record with no probe (a runtime older than the session stamp, or the first push after a
  // clean build) proves no restart, so it is treated as unproven and filtering stays on; otherwise every
  // already-delivered class would be re-sent on every such build. A record that names a session is still
  // trusted only on an exact match.
  if (recorded == null && deviceSessionId.isNullOrBlank()) return true
  if (deviceSessionId.isNullOrBlank()) return false
  if (recorded == null) return false
  return recorded == deviceSessionId
}

/**
 * Frame ids this pusher speaks, derived from `:protocol` rather than copied, so they cannot drift (the
 * IDE plugin and the iOS leg keep hand-maintained mirrors because they cannot depend on `:protocol`).
 *
 * `Protocol.FRAME_TYPE_*` are `const val`, so kotlinc folds each reference into the same `bipush` literal
 * a hand-written byte would produce: no `getstatic`, no `Protocol.<clinit>`, no kotlinx-serialization
 * class load on the reload path.
 */
internal const val FRAME_TYPE_HEARTBEAT: Byte = Protocol.FRAME_TYPE_HEARTBEAT

/** Post-recompose render-confirmation request; see [FRAME_TYPE_HEARTBEAT] on why this is derived. */
internal const val FRAME_TYPE_RELOAD_CONFIRM_REQUEST: Byte = Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST

/** Render-confirmation reply. */
internal const val FRAME_TYPE_RELOAD_CONFIRM_RESPONSE: Byte = Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE

/**
 * How long the pusher waits for the app to report what its composition did.
 *
 * Sized from measurement, not from the drain arithmetic. The runtime's drain is
 * `MAX_DRAIN_POLLS × DRAIN_POLL_MS`, which looks like a 2,400 ms ceiling but is a floor: each poll is a
 * `postDelayed(120)` on the main thread, which is also running the recompose. Healthy reloads settle in a
 * few hundred milliseconds, but a push whose composition throws can take several seconds because every
 * drain poll queues behind the interpreter, and that is exactly the case this confirmation exists for.
 *
 * 8 s covers that with margin and stays far below the reload socket's 60 s read timeout. It is only spent
 * when the app really takes that long: the device replies as soon as its settle is recorded.
 */
internal const val RENDER_CONFIRM_WAIT_MS: Long = 8_000L

/** A confirm reply is a small flat JSON object; anything larger is not one. */
private const val CONFIRM_MAX_REPLY_BYTES: Int = 64 * 1024

/**
 * What the app's composition did after the reload just pushed.
 *
 * Every field carries the protocol's "unproven" sentinel, because the one unacceptable outcome is turning
 * a working reload into a red: [settled] `false` means the device did not answer in time (or at all), and
 * the caller must report exactly what it would without a confirmation.
 */
internal data class RenderConfirmation(
  val generation: Long,
  val settled: Boolean,
  val recomposerIdle: Boolean,
  val settleMs: Long,
  val caughtCount: Int,
  val firstErrorClass: String,
  val firstErrorMessage: String,
  /**
   * HotSwan's own invalidation threw: `<class>: <message>`, or `""` when it did not or the runtime is too
   * old to report it. See `Messages.ReloadConfirm.invalidationError`: [caughtCount] reads Compose's list,
   * which cannot hold a throwable Compose never saw, so this is the only field that can tell "Compose
   * caught nothing" from "we never got to ask".
   *
   * A runtime that reports it also counts it into [caughtCount], so [threw] is already true and the
   * outcome is already `not-rendered`. What this adds is the wording: the generic text blames the app's
   * composition, which would be wrong for HotSwan's own failure.
   */
  val invalidationError: String = "",
  /**
   * The device says this reload left it in a state only a restart can fix. `""` means no restart is
   * demanded, or the runtime is too old to report it; see `Messages.ReloadConfirm.restartReason`.
   *
   * A reload whose settle caught an applier failure leaves a half-applied `LayoutNode` tree that no later
   * composition reconciles. The runtime latches a `RestartRequired` for it; this field delivers that
   * verdict to the push that caused it instead of the next one, before the app crashes on the damaged
   * tree.
   */
  val restartReason: String = "",
) {
  /**
   * The composition threw while recomposing this reload: the classes are registered and the reply was
   * `Ok`, but the screen is stale or blank, so `applied` would be wrong.
   *
   * Requires [settled]: a device that never answered has proven nothing, and `caughtCount` is `-1` there,
   * which must read as neither "clean" nor "threw".
   */
  val threw: Boolean get() = settled && caughtCount > 0

  /** The composition ran and Compose caught nothing. */
  val clean: Boolean get() = settled && caughtCount == 0
}

/** One int field out of a confirm reply body; `null` when absent or unparseable. */
private fun confirmLong(json: String, field: String): Long? =
  Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()

private fun confirmBool(json: String, field: String): Boolean =
  Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*(true|false)").find(json)?.groupValues?.get(1) == "true"

private fun confirmString(json: String, field: String): String =
  Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    .find(json)?.groupValues?.get(1).orEmpty()

/**
 * Parses a `RELOAD_CONFIRM_RESPONSE` body. Returns `null` when the body has no `settled` key (it is not a
 * confirm reply), so a version-skewed or truncated answer degrades to "unproven" instead of reading as
 * clean.
 */
internal fun parseRenderConfirmation(json: String): RenderConfirmation? {
  if (!json.contains("\"settled\"")) return null
  return RenderConfirmation(
    generation = confirmLong(json, "generation") ?: -1,
    settled = confirmBool(json, "settled"),
    recomposerIdle = confirmBool(json, "recomposerIdle"),
    settleMs = confirmLong(json, "settleMs") ?: -1,
    caughtCount = (confirmLong(json, "caughtCount") ?: -1).toInt(),
    firstErrorClass = confirmString(json, "firstErrorClass"),
    firstErrorMessage = confirmString(json, "firstErrorMessage"),
    invalidationError = confirmString(json, "invalidationError"),
    // Absent on older runtimes, giving `""`: no restart demanded.
    restartReason = confirmString(json, "restartReason"),
  )
}

/**
 * The `RESTART_REQUIRED` line, in the one wording every consumer parses.
 *
 * Pure, so the decision that fails a build is unit-testable without a socket or a device. The head
 * (`hotReload: server replied RESTART_REQUIRED — relaunch the app (`) and the tail (`). reason: `) are
 * byte-identical to the other throw sites, because the IDE parses this line to decide whether to
 * force-stop and relaunch the app ([HotReloadService]'s `routeRestartRequired`). Only the parenthetical
 * explaining why differs: "an incompatible class change was detected at build time" would be false for a
 * reload whose change list threw while mutating the node tree.
 *
 * [reason] is the runtime's own sentence; this never invents one.
 */
internal fun restartRequiredFromConfirm(reason: String): String =
  "hotReload: server replied RESTART_REQUIRED — relaunch the app (this reload's recompose could " +
    "not be applied to the UI node tree, which cannot be repaired in place). reason: $reason"

/**
 * Asks the app, on its own socket, what the recompose did.
 *
 * Follows [probeAppIdentity]'s three rules:
 *  - Its own connection. The reload reply has already been read and acted on, so nothing here (a
 *    `Failed` frame from an older server, an immediate close, a timeout) can affect the push.
 *  - Never throws. Every failure collapses to `null` (unproven), which the caller renders as it would
 *    without a confirmation.
 *  - Caps its own wait at [RENDER_CONFIRM_WAIT_MS], so a frozen or backgrounded app cannot add the full
 *    60 s reload timeout to a push.
 *
 * Callers must gate on the app having reported a generation (`Ok.reloadGeneration >= 0`). An older
 * runtime answers an unknown frame type with a `Failed` reply and closes the connection: harmless, but a
 * wasted connect and a misleading `unknown frame type` line in the device log.
 */
internal fun confirmRender(
  host: String,
  port: Int,
  generation: Long,
  waitMs: Long = RENDER_CONFIRM_WAIT_MS,
): RenderConfirmation? = runCatching {
  val body = """{"generation":$generation,"waitMs":$waitMs}""".toByteArray(Charsets.UTF_8)
  Socket(InetAddress.getByName(host), port).use { socket ->
    // The device blocks up to `waitMs`, so the read must outlive that or a healthy slow settle would read
    // as unproven. The margin covers the connect and the device's poll granularity.
    socket.soTimeout = (waitMs + 2_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    socket.tcpNoDelay = true
    socket.getOutputStream().apply {
      write(buildFrameBytes(FRAME_TYPE_RELOAD_CONFIRM_REQUEST, body))
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    if (input.readByte() != FRAME_TYPE_RELOAD_CONFIRM_RESPONSE) return@use null
    val size = input.readInt()
    if (size !in 0..CONFIRM_MAX_REPLY_BYTES) return@use null
    parseRenderConfirmation(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
  }
}.getOrNull()

/** `[type:1][size:4 big-endian][payload]`: the protocol's one framing shape. */
internal fun buildFrameBytes(type: Byte, payload: ByteArray): ByteArray =
  ByteArray(5 + payload.size).apply {
    this[0] = type
    this[1] = (payload.size ushr 24).toByte()
    this[2] = (payload.size ushr 16).toByte()
    this[3] = (payload.size ushr 8).toByte()
    this[4] = payload.size.toByte()
    System.arraycopy(payload, 0, this, 5, payload.size)
  }

/** One string field out of a heartbeat reply body; null when absent/blank. */
private fun parseHeartbeatField(payloadJson: String, field: String): String? =
  Regex("\"$field\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    .find(payloadJson)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

/** `Messages.Heartbeat.sessionId` out of a heartbeat reply body; null when absent/blank. */
internal fun parseHeartbeatSessionId(payloadJson: String): String? =
  parseHeartbeatField(payloadJson, "sessionId")

/** `Messages.Heartbeat.packageName` out of a heartbeat reply body; null when absent/blank. */
internal fun parseHeartbeatPackageName(payloadJson: String): String? =
  parseHeartbeatField(payloadJson, "packageName")

/** `Messages.Heartbeat.hotswanVersion` out of a heartbeat reply body; null when absent/blank. */
internal fun parseHeartbeatHotswanVersion(payloadJson: String): String? =
  parseHeartbeatField(payloadJson, "hotswanVersion")

/** Whether a reply body is a heartbeat at all: every one ever encoded carries its `timestamp`. */
internal fun isHeartbeatBody(payloadJson: String): Boolean =
  Regex("\"timestamp\"\\s*:\\s*-?\\d+").containsMatchIn(payloadJson)

/**
 * What one heartbeat round-trip established about the app on the other end of the socket.
 *
 * [sessionId] and [packageName] are independently nullable, and null always means "not proven": an older
 * runtime omits one or both, a garbled reply yields neither. Nothing may be inferred from a null except
 * "do the safe thing". [hotswanVersion] differs; see [answered].
 *
 * @property sessionId constant for the life of that app process; licenses the already-delivered filters
 *   to drop classes.
 * @property packageName the app's installed `applicationId`; licenses the push to proceed.
 * @property unresponsive the heartbeat connected and then got no reply before its read timeout. Unlike the
 *   nulls this is evidence: a frozen, locked or debugger-paused app, which no push can reach either.
 * @property answered the app replied with a heartbeat. Only then does a missing [hotswanVersion] mean anything.
 * @property hotswanVersion the HotSwan version the app was built with; null from a runtime older than the field.
 */
internal class AppIdentity(
  val sessionId: String?,
  val packageName: String?,
  val unresponsive: Boolean = false,
  val answered: Boolean = false,
  val hotswanVersion: String? = null,
)

/**
 * The HotSwan version the app on the other end was built with, when it differs from [pusherVersion]: null
 * to deliver, otherwise the version it reported (`""` for none).
 *
 * Treats silence the opposite way from [mismatchedAppIdentity], on purpose. A runtime that answers a
 * heartbeat without a version predates the field, so it was built with an older HotSwan: a proven
 * mismatch, not an unknown. Only an app that did not answer at all proves nothing and is delivered to.
 */
internal fun mismatchedHotswanVersion(pusherVersion: String, identity: AppIdentity): String? = when {
  !identity.answered -> null
  identity.hotswanVersion == pusherVersion -> null
  else -> identity.hotswanVersion.orEmpty()
}

/**
 * Whether a push refuses an app built by a different HotSwan version (default on).
 * `-Dhotswan.versionGuard=false` delivers anyway; it exists to measure what the refusal prevents, not as a
 * remedy.
 */
internal fun hotswanVersionGuard(): Boolean =
  System.getProperty("hotswan.versionGuard", "true").lowercase() !in setOf("false", "0", "off", "no")

/**
 * Decides whether this push may leave the machine. Pure; returns the mismatched package name to refuse
 * on, or null to deliver.
 *
 * Refuses only on a proven disagreement; every other outcome delivers:
 *  - [expectedAppIds] empty (no Android application module in the build, or an older app-side plugin
 *    that never recorded one): nothing to disagree with;
 *  - [reportedPackage] null or blank (an older runtime, an unreachable app, a garbled heartbeat): the app
 *    did not state who it is (a runtime that old is refused by [mismatchedHotswanVersion] anyway, for its
 *    age rather than its identity);
 *  - a match against any expected id. A set rather than a single value keeps builds with several
 *    application modules correct: a shared library's task cannot know which app is running, and any of
 *    them is a legitimate destination.
 *
 * The asymmetry is deliberate. A false refusal withholds a real edit; a false delivery is the bug. So the
 * guard fires only when the pusher can name both sides and they differ, which no correct reload produces,
 * because a correct reload reaches an app this build produced.
 */
internal fun mismatchedAppIdentity(expectedAppIds: Collection<String>, reportedPackage: String?): String? {
  val expected = expectedAppIds.filter { it.isNotBlank() }
  if (expected.isEmpty()) return null
  val reported = reportedPackage?.takeIf { it.isNotBlank() } ?: return null
  return reported.takeIf { it !in expected }
}

/**
 * Which apps this push is authorized to reach.
 *
 * `expectedApplicationIds` is the build-wide registry ("every applicationId this build installs"). That
 * is all a library task can authorize against, since with two application modules a shared library
 * cannot know which app an edit is for. An application module's reload task already knows the id it
 * targets, and asking the build-wide question there would let a sibling app pass the gate (with only the
 * first of two apps running, the second app's task could push into the first and report success).
 *
 *  - The task knows its own id (application module): authorize exactly that. In a single-app build this
 *    is the registry's only entry anyway.
 *  - The task has no id (library module in a multi-app build, desktop): use the build-wide set, which is
 *    the case the registry exists for.
 *
 * The id must stay the provider's execution-time value. AGP composes the installed id from the base id
 * plus flavor and build-type suffixes and exposes it only lazily; a configuration-time read yields the
 * unsuffixed DSL value, which as an identity is worse than none.
 */
internal fun authorisedApplicationIds(
  ownApplicationId: String?,
  buildWideIds: Collection<String>,
): List<String> {
  val own = ownApplicationId?.takeIf { it.isNotBlank() }
  return if (own != null) listOf(own) else buildWideIds.filter { it.isNotBlank() }
}

/**
 * Whether this push may look for a better endpoint before delivering.
 *
 * [mismatchedAppIdentity] can prove a peer foreign but never prove it right: an unnamed peer returns null
 * from it. Endpoint recovery, which re-points a push at the app the developer meant, therefore also has
 * to run when the peer names nobody; otherwise a push could land in an older HotSwan app squatting the
 * port (the identity gate is inert against it, and [shouldRefuseAsUnroutable] does not fire when the port
 * came from the daemon cache over a healthy forward).
 *
 *  - The peer named itself and matches: proven right, nothing to recover. The ordinary single-app push
 *    pays nothing.
 *  - The peer named itself and is foreign: proven wrong; recovery runs.
 *  - The peer named nobody: unknown, which is not the same as right. The device holds the answer
 *    independently: `run-as <candidate> cat files/hotswan_v2_port` is written by the app itself and needs
 *    no cooperation from a runtime too old to introduce itself.
 *
 * Widening the trigger cannot misroute, because it does not choose the endpoint: [recoverEndpointByIdentity]
 * accepts a port only when its occupant identifies as the candidate. If nothing matches, the push
 * proceeds as before to the version gate, which refuses a runtime that old ([mismatchedHotswanVersion])
 * and names the remedy. Recovery costs one `adb run-as cat` per application module; a candidate port equal
 * to the one already probed is skipped without a second heartbeat.
 *
 * Not a refusal: an unnamed peer is not proven foreign. Whether its build can take this push is the
 * version gate's question.
 */
internal fun shouldRecoverEndpoint(
  discoveryActive: Boolean,
  expectedAppIds: Collection<String>,
  reportedPackage: String?,
): Boolean {
  if (!discoveryActive) return false
  if (expectedAppIds.none { it.isNotBlank() }) return false
  return reportedPackage.isNullOrBlank() ||
    mismatchedAppIdentity(expectedAppIds, reportedPackage) != null
}

/**
 * Finds the endpoint that identifies as one of this build's apps, or gives up.
 *
 * For each `applicationId` the build installs, asks the device for that app's own port
 * (`adb run-as <appId> cat files/hotswan_v2_port`) and heartbeats it; accepts the first port whose
 * occupant reports that same id.
 *
 * The acceptance test is the app's own answer, so a recovered endpoint is proven, not inferred. A stale
 * port file (it survives force-stops, crashes and OOM kills; only a clean `HotSwanV2Server.stop()` deletes
 * it) still names a port, but that port fails the identity test and is rejected.
 *
 * Returns null when nothing matched, and the caller then refuses. There is deliberately no best-guess
 * fallback: an unproven endpoint must not be delivered to.
 *
 * The cost is paid only on a genuine mismatch: at most one `adb run-as` plus one loopback heartbeat per
 * application module, never for a port already known to be wrong.
 *
 * [discoverPort] and [probe] are injected so the decision is unit-testable without a device.
 *
 * [discoverPort] has no default on purpose. `::discoverDevicePort` would silently bind its `serial = ""`
 * default, a bare `adb` that fails with `adb: more than one device/emulator` as soon as a phone sits next
 * to an emulator, and recovery would then report "wrong app" for an unqualified `adb`. The caller has the
 * serial and must bind it.
 *
 * [prepareEndpoint] makes a recovered port reachable. A discovered port is a device port, while the
 * heartbeat opens a host port, which reaches the device only through `adb forward`. The push forwards only
 * the port it resolved, so without this every probe on a device with no leftover forward would fail to
 * connect. Production binds it to `forwardPortIfNeeded`; the no-op default only suits in-JVM tests that
 * probe a `ServerSocket` on the host.
 */
internal fun recoverEndpointByIdentity(
  host: String,
  rejectedPort: Int,
  candidates: Collection<String>,
  readTimeoutMs: Int,
  discoverPort: (String) -> Int?,
  probe: (String, Int, Int) -> AppIdentity = ::probeAppIdentity,
  prepareEndpoint: (Int) -> Unit = {},
  hostPortOf: (Int) -> Int = { it },
): Pair<Int, AppIdentity>? {
  val tried = LinkedHashSet<Int>().apply { add(rejectedPort) }
  for (candidate in candidates.filter { it.isNotBlank() }) {
    val port = discoverPort(candidate) ?: continue
    if (!tried.add(port)) continue
    prepareEndpoint(port)
    // Dial [hostPortOf], not the bare device port: `prepareEndpoint` forwards device 8602 to host 8641
    // ([androidLocalForwardPort]), and nothing listens on host 8602, so every candidate would come back
    // without an identity and the push would go to the squatter anyway.
    //
    // The device port is what is returned: everything downstream derives its host endpoint from it
    // through [hostPortFor], and returning the host port would map it twice.
    val identity = probe(host, hostPortOf(port), readTimeoutMs)
    if (identity.packageName == candidate) return port to identity
  }
  return null
}

/**
 * Asks the running app who it is, before sending it anything.
 *
 * One throw-away loopback round-trip on the resolved reload endpoint: a HEARTBEAT (`0x03`) frame with an
 * empty body, whose reply carries three independent facts:
 *  - `Messages.Heartbeat.sessionId`: constant for the life of that app process and different in the next.
 *    [recordDescribesRunningApp] compares it with the stamp on the committed fingerprint; only an exact
 *    match lets the already-delivered filters drop anything.
 *  - `Messages.Heartbeat.packageName`: the app's installed `applicationId`. [mismatchedAppIdentity]
 *    compares it with the ids this build produces; a proven disagreement refuses the push before a byte is
 *    written.
 *  - `Messages.Heartbeat.hotswanVersion`: the HotSwan version that built the app.
 *    [mismatchedHotswanVersion] refuses an app that answers with another one, or with none.
 *
 * Design choices:
 *  - A heartbeat, not a new frame type. Every runtime answers a heartbeat and simply omits fields it does
 *    not know (null, so nothing is dropped), whereas an unknown frame type makes an old server log
 *    `unknown frame type` and close the connection.
 *  - Its own socket, not the reload connection. Sharing would save a connect, but any surprise from an
 *    older or other server (a `Failed` reply on `0x12`, an immediate close) would poison the push that
 *    follows. A separate socket cannot affect the push.
 *  - Never throws, and caps its own wait. A probe failure only makes the push more inclusive, never fails
 *    the build, and a frozen or backgrounded app must not add the full 60 s reload timeout to a push that
 *    will report the freeze anyway.
 */
internal fun probeAppIdentity(host: String, port: Int, readTimeoutMs: Int): AppIdentity = runCatching {
  Socket(InetAddress.getByName(host), port).use { socket ->
    socket.soTimeout = minOf(readTimeoutMs, PROBE_READ_TIMEOUT_CAP_MS)
    socket.tcpNoDelay = true
    socket.getOutputStream().apply {
      write(byteArrayOf(FRAME_TYPE_HEARTBEAT, 0, 0, 0, 0))
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    if (input.readByte() != FRAME_TYPE_HEARTBEAT) return@use AppIdentity(null, null)
    val size = input.readInt()
    if (size !in 0..PROBE_MAX_REPLY_BYTES) return@use AppIdentity(null, null)
    val body = String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
    AppIdentity(
      parseHeartbeatSessionId(body),
      parseHeartbeatPackageName(body),
      answered = isHeartbeatBody(body),
      hotswanVersion = parseHeartbeatHotswanVersion(body),
    )
  }
}.getOrElse { failure ->
  // The blocking `Socket(InetAddress, port)` constructor has no connect timeout, so a read timeout can
  // only come after the connection was accepted: the app is there and silent.
  AppIdentity(null, null, unresponsive = failure is java.net.SocketTimeoutException)
}

/**
 * The session half of [probeAppIdentity] on its own. A separate name because `AppSessionProbeTest` pins
 * its contract over a real socket: every degradation maps to `null`, and `null` never means "drop".
 */
internal fun probeAppSessionId(host: String, port: Int, readTimeoutMs: Int): String? =
  probeAppIdentity(host, port, readTimeoutMs).sessionId

/** Upper bound on the identity probe's read wait; see [probeAppIdentity]. */
private const val PROBE_READ_TIMEOUT_CAP_MS: Int = 10_000

/** A heartbeat reply is a JSON object of four short fields; anything larger is not one. */
private const val PROBE_MAX_REPLY_BYTES: Int = 64 * 1024

/**
 * What the running app says it already holds, and which process said it.
 *
 * [held] is the subset of the offered `internalName -> sha256` map whose bytes the app already has (its
 * APK baseline, or what a reload installed over it since). [sessionId] is the value the identity probe
 * reads, and the caller must require the two to be equal before thinning anything: the answer describes
 * one process, and thinning against a process that has since restarted would silently drop classes.
 */
internal class HeldClassAnswer(val sessionId: String, val held: Set<String>)

/**
 * Asks the app which of the classes about to be sent it already has.
 *
 * All three host-side already-delivered filters ([staleDeliveredClassFilesIn],
 * [staleDeliveredAppOwnWithSurvivorBytes], [thinAlreadyRefusedClassFiles]) are gated on
 * [recordDescribesRunningApp], which is false until a push has succeeded and been promoted, so a
 * session's first push carries the whole module. On an app whose Java heap cannot take that frame, the
 * runtime refuses it, the record is never written, and every later push would be byte-identical and
 * refused too. The device knows the answer: most of those classes ship inside its own APK
 * (`assets/hotswan-v2/classes/`), byte-identical to what the push carries. Asking costs a
 * `name -> sha256` map instead of `name -> Base64(bytes)`, a small fraction of the push.
 *
 * Every failure means "skip nothing". Returns `null` for an app that does not answer, a runtime older than
 * frame `0x21` (which replies `Failed` on `0x12` and closes, hence the type check), a reply that is too
 * large, a truncated read, or a socket timeout; the caller then thins nothing. The reply is a skip list
 * for the same reason: a garbled body yields fewer skips, never fewer sends.
 *
 * Like [probeAppIdentity] it uses its own socket, never throws, and caps its own wait.
 */
internal fun probeHeldClasses(
  host: String,
  port: Int,
  readTimeoutMs: Int,
  digests: Map<String, String>,
): HeldClassAnswer? = runCatching {
  if (digests.isEmpty()) return@runCatching null
  Socket(InetAddress.getByName(host), port).use { socket ->
    socket.soTimeout = minOf(readTimeoutMs, PROBE_READ_TIMEOUT_CAP_MS)
    socket.tcpNoDelay = true
    BufferedOutputStream(socket.getOutputStream(), 64 * 1024).apply {
      writeHeldClassQueryFrame(this, digests)
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    if (input.readByte() != FRAME_TYPE_HELD_CLASS_REPLY) return@use null
    val size = input.readInt()
    if (size !in 0..HELD_QUERY_MAX_REPLY_BYTES) return@use null
    val body = String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
    HeldClassAnswer(
      sessionId = HotReloadTask.extractJsonString(body, "sessionId").orEmpty(),
      held = HotReloadTask.extractJsonStringArray(body, "held").toHashSet(),
    )
  }
}.getOrNull()

/** Pre-push held-class offer; see [FRAME_TYPE_HEARTBEAT] on why this is derived. */
internal const val FRAME_TYPE_HELD_CLASS_QUERY: Byte = Protocol.FRAME_TYPE_HELD_CLASS_QUERY

/** Held-class reply. */
internal const val FRAME_TYPE_HELD_CLASS_REPLY: Byte = Protocol.FRAME_TYPE_HELD_CLASS_REPLY

/**
 * A held-class reply is one JSON string array of JVM internal names, at most one per offered class.
 * 16 MiB covers a large app's entire emitted set many times over; anything bigger is not this reply,
 * and reading it would be an unbounded allocation.
 */
private const val HELD_QUERY_MAX_REPLY_BYTES: Int = 16 * 1024 * 1024

/**
 * Writes the whole `[0x21][size:4 BE][json]` frame to [out].
 *
 * Built as one payload rather than streamed: it is `name -> 64 hex chars`, a small fraction of the push it
 * asks about, so the memory concern behind [HotReloadTask.writeReloadRequestFrame]'s streaming does not
 * apply, and a size prefix that must match the body exactly is simpler to get right this way.
 */
internal fun writeHeldClassQueryFrame(out: OutputStream, digests: Map<String, String>) {
  val payload = heldClassQueryPayload(digests)
  out.write(
    byteArrayOf(
      FRAME_TYPE_HELD_CLASS_QUERY,
      (payload.size ushr 24).toByte(),
      (payload.size ushr 16).toByte(),
      (payload.size ushr 8).toByte(),
      payload.size.toByte(),
    ),
  )
  out.write(payload)
}

/** The `0x21` body: `{"digests":{"<internalName>":"<sha256hex>",...}}`, UTF-8. */
internal fun heldClassQueryPayload(digests: Map<String, String>): ByteArray = buildString {
  append("{\"digests\":{")
  var first = true
  for ((name, digest) in digests) {
    if (!first) append(',')
    first = false
    // Escaped rather than appended raw: internal names and hex digests need no escaping today, but a
    // payload written by hand here and parsed with kotlinx elsewhere must not depend on that; one stray
    // quote would desynchronize the device's frame loop.
    append(HotReloadTask.jsonString(name)).append(':').append(HotReloadTask.jsonString(digest))
  }
  append("}}")
}.toByteArray(Charsets.UTF_8)

/**
 * Result of [staleDeliveredAppOwnWithSurvivorBytes]: the stale paths (identical to
 * [staleDeliveredAppOwnClassFilesIn]) plus a `File -> (bytes, internalName)` cache of every candidate that
 * was read, parsed and is not stale, so [HotReloadTask.push]'s Base64 encode loop reuses the bytes instead
 * of reading each file twice.
 *
 * Behavior-preserving: an unreadable or unparseable candidate is simply absent from [survivorBytes] (the
 * encode loop re-reads it and takes its usual skip path), and stale candidates are excluded (they leave the
 * gather anyway). When the committed fingerprint is empty or absent (nothing is stale, ship everything),
 * the cache is empty and the encode loop reads as usual.
 */
internal class AppOwnFilterResult(
  val stalePaths: Set<String>,
  val survivorBytes: Map<java.io.File, Pair<ByteArray, String>>,
)

internal fun staleDeliveredAppOwnWithSurvivorBytes(
  appOwnMirrorDir: java.io.File?,
  candidates: List<java.io.File>,
  deviceSessionId: String? = null,
): AppOwnFilterResult {
  if (appOwnMirrorDir == null || !appOwnMirrorDir.isDirectory) {
    return AppOwnFilterResult(emptySet(), emptyMap())
  }
  // Resolve this module's committed fingerprint through the mirror's pending sidecar header (the committed
  // file is advanced only by promotePendingFingerprints, after a confirmed push).
  val committedText: String? = run {
    val sidecar = java.io.File(appOwnMirrorDir, EmittedClassFingerprint.PENDING_SIDECAR_NAME)
    val targetPath = sidecar.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { EmittedClassFingerprint.promoteTargetOf(it) }
      ?: return@run null
    val committedFile = java.io.File(targetPath)
    if (!committedFile.isFile) return@run null
    runCatching { committedFile.readText() }.getOrNull()
  }
  // The record may only be believed about the process being talked to (see [recordDescribesRunningApp]):
  // unprovable means drop nothing and ship everything.
  if (!recordDescribesRunningApp(committedText, deviceSessionId)) {
    return AppOwnFilterResult(emptySet(), emptyMap())
  }
  val committed: Map<String, String> = EmittedClassFingerprint.parse(committedText)
  // An empty committed record reports nothing stale (ship everything) and builds no survivor cache.
  if (committed.isEmpty()) return AppOwnFilterResult(emptySet(), emptyMap())
  val stale = LinkedHashSet<String>()
  val survivors = HashMap<java.io.File, Pair<ByteArray, String>>(candidates.size)
  for (f in candidates) {
    if (!f.isFile || !f.name.endsWith(".class")) continue
    val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
    val internalName = try {
      ClassReader(bytes).className
    } catch (_: Exception) {
      continue
    }
    if (committed[internalName] == EmittedClassFingerprint.hash(bytes)) {
      stale += f.absolutePath
    } else {
      // Surviving candidate: cache its bytes and parsed name for the encode loop.
      survivors[f] = bytes to internalName
    }
  }
  return AppOwnFilterResult(stale, survivors)
}

/**
 * The app-own classes the push gathers that its record cannot name.
 *
 * The app-own filter drops a class only when the committed record holds its name at the same hash, and
 * that record is the extractor's pending body: the renamed siblings and the verbatim extras. The push also
 * gathers the coroutine shim's originals (`interp-coroutine/`) and any other class the extractor does not
 * name. Never recorded, such classes would be re-sent and re-registered on every push the held-class query
 * skips (fewer than [HELD_QUERY_MIN_CLASSES] candidates). Returns them with their hashes for the promote to
 * record by its usual rules: delivered or held, they enter the record; otherwise they stay out.
 *
 * The record cannot be completed in the extractor, because its body is also the cross-module mirror's,
 * which other modules' pushes carry. [appOwnRoots] are the push's own class dirs, so a dir added to the
 * gather later is covered too. The class file is parsed only for a path the body does not already name;
 * the last root wins, as in the payload map.
 */
internal fun appOwnClassesTheRecordMisses(
  appOwnMirrorDir: java.io.File?,
  appOwnRoots: Collection<java.io.File>,
): Map<String, String> {
  val sidecar = appOwnMirrorDir?.let { java.io.File(it, EmittedClassFingerprint.PENDING_SIDECAR_NAME) }
    ?.takeIf { it.isFile } ?: return emptyMap()
  val named = runCatching { sidecar.readText() }.getOrNull()
    ?.let { EmittedClassFingerprint.committedBodyOf(it) }
    ?.let { EmittedClassFingerprint.parse(it).keys }
    ?: return emptyMap()
  val out = LinkedHashMap<String, String>()
  for (root in appOwnRoots) {
    if (!root.isDirectory) continue
    for (f in root.walkTopDown()) {
      if (!f.isFile || !f.name.endsWith(".class")) continue
      if (f.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class") in named) continue
      val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
      val name = runCatching { ClassReader(bytes).className }.getOrNull() ?: continue
      if (name !in named) out[name] = EmittedClassFingerprint.hash(bytes)
    }
  }
  return out
}

/** Kill switch for [appOwnClassesTheRecordMisses] (`-Dhotswan.recordWholeGather=false`): record only the extractor's classes. */
internal fun recordWholeAppOwnGather(): Boolean =
  System.getProperty("hotswan.recordWholeGather", "true").lowercase() !in setOf("false", "0", "off", "no")

/**
 * The class's `SourceFile` attribute: the one piece of user vocabulary the payload already carries.
 *
 * The other honesty signals (`appliedCount`, the device verdict, the session-stamped delivery record)
 * describe what the app received; none can see an edit the pusher dropped before sending, and the gather
 * is a blind `walkTopDown()` that otherwise only reads `ClassReader.className`. `SourceFile` survives every
 * ASM pass in this pipeline (rename, merge, shim rewrite all go through `ClassReader.accept(ClassWriter)`,
 * which copies the attribute) and is present on nearly every `interp/` class.
 *
 * Read with `SKIP_CODE or SKIP_FRAMES` but not `SKIP_DEBUG`, which is exactly what strips `SourceFile`;
 * that is why [HotReloadTask.functionKeyMetaKeys] (which passes it) cannot be reused. Never throws: an
 * unreadable class simply has no name.
 */
internal fun sourceFileNameOf(classBytes: ByteArray): String? {
  var found: String? = null
  try {
    ClassReader(classBytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitSource(source: String?, debug: String?) {
          found = source?.takeIf { it.isNotBlank() }
        }
      },
      ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
    )
  } catch (_: Exception) {
    return null
  }
  return found
}

/** `a/b/C$D$1` to `a/b/C`: the outermost enclosing class of a JVM internal name. */
internal fun outermostInternalName(internalName: String): String {
  val slash = internalName.lastIndexOf('/')
  val simple = internalName.substring(slash + 1)
  val dollar = simple.indexOf('$')
  if (dollar <= 0) return internalName
  return internalName.substring(0, slash + 1) + simple.substring(0, dollar)
}

/**
 * Recovers a class's JVM internal name from its path under one of the push [roots], for when the bytes
 * cannot be parsed (see [DeliveryLedger]). Every dir in the gather is written package-structured by its
 * producer (`stage.resolve("$name.class")` in `BytecodeExtractorTask`), so the relative path minus
 * `.class` is the internal name. Returns null when the file is under none of the roots.
 */
internal fun internalNameFromPath(file: java.io.File, roots: Collection<java.io.File>): String? {
  val path = file.absolutePath
  val root = roots.map { it.absolutePath }
    .filter { path.startsWith(it + java.io.File.separator) }
    .maxByOrNull { it.length } ?: return null
  return path.substring(root.length + 1)
    .removeSuffix(".class")
    .replace(java.io.File.separatorChar, '/')
    .takeIf { it.isNotEmpty() }
}

/**
 * The `EnclosingMethod` owner of a class: the attribute that tells a permanent refusal from a temporary
 * one without a new wire field.
 *
 * `Ok.refusedClasses` carries two families under one name, and the pusher must treat them differently:
 *  - a DEX-resident refusal: a class ART can already resolve and that is not shadow-eligible. It is
 *    decided from the installed DEX and the app's class loader, so for the life of that process the same
 *    bytes always get the same answer, and re-sending them is noise;
 *  - a withheld lambda: held back only because the declined method that owns it was rolled back to the
 *    installed build's body. When its owner applies, it must travel with it, or parent and children come
 *    from two compilations and the process dies. Those must keep re-delivering.
 *
 * `DeclinedClosurePartition` decides the second family by walking `EnclosingMethod` upwards, and only
 * withholds a class whose owner is in the same push (`if (enc.ownerClass !in decodedClasses) continue`).
 * So "declares an `EnclosingMethod` naming a class this push also carries" is a strict superset of the
 * withheld family, using the same attribute the device used rather than a name heuristic or parsing
 * `Ok.message`. Which push it is asked about matters; see [thinAlreadyRefusedClassFiles].
 *
 * Read with `SKIP_CODE or SKIP_DEBUG or SKIP_FRAMES` (the attribute survives all three, as in
 * `DeclinedClosurePartition.enclosingOf`). Never throws: an unreadable class has no owner, so the guard
 * cannot fire and the class is treated as a permanent refusal. That is still the safe direction, because
 * bytes ASM cannot read are bytes the device's `DeclinedClosurePartition` could not have withheld either.
 */
internal fun enclosingOwnerOf(classBytes: ByteArray): String? {
  var found: String? = null
  try {
    ClassReader(classBytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) {
          found = owner?.takeIf { it.isNotBlank() }
        }
      },
      ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
    )
  } catch (_: Exception) {
    return null
  }
  return found
}

/**
 * The owner guard itself: does [classBytes] name, as its `EnclosingMethod` owner, a class that
 * [pushNames] carries?
 *
 * A strict superset of the withheld family (see [enclosingOwnerOf]). `false` for a class with no owner,
 * an owner outside the push, or bytes ASM cannot read (not a withhold, so the memo may apply).
 */
internal fun ownedByAClassInThisPush(classBytes: ByteArray, pushNames: Set<String>): Boolean {
  if (pushNames.isEmpty()) return false
  val owner = enclosingOwnerOf(classBytes) ?: return false
  return owner in pushNames
}

/**
 * Where the enclosing-owner guard is asked, and the one knob that moves it. Default: at send.
 *
 * The guard exists because `Ok.refusedClasses` merges the permanent DEX-resident refusal with a lambda a
 * decline withheld, which must travel once its owner applies. `true` (default) asks the question in
 * [thinAlreadyRefusedClassFiles], of the push about to go out; `false`
 * (`-Dhotswan.refusalOwnerGuardAtSend=false`) asks it in [permanentRefusalFingerprints], of the push that
 * just came back.
 *
 * Read at every push. Safe to flip mid-session only because [refusalMemoSessionKey] makes a memo written
 * under one placement unreadable under the other.
 */
internal fun refusalOwnerGuardAtSend(): Boolean =
  System.getProperty("hotswan.refusalOwnerGuardAtSend", "true").lowercase() !in
    setOf("false", "0", "off", "no")

/**
 * The memo describes one app process and one guard placement, so it is keyed on both.
 *
 * The two placements keep different invariants, and the memo is daemon-static ([HotReloadSessionCache])
 * so it outlives a flip of [refusalOwnerGuardAtSend]:
 *  - at record time, a possible withhold is never in the memo;
 *  - at send time, a possible withhold may be in the memo but is never thinned while its owner travels.
 *
 * Flipping from send to record mid-daemon would leave possible withholds in the memo with the guard in
 * neither place, and the first push applying such an owner would thin its children and crash the
 * process. With the placement in the session key, the flipped push reads an empty memo and re-offers
 * everything, at the cost of one re-sent push. Blank in, blank out, so an unprovable session stays
 * unprovable.
 */
internal fun refusalMemoSessionKey(deviceSessionId: String?): String? =
  deviceSessionId?.takeIf { it.isNotBlank() }
    ?.let { "$it|ownerGuard=${if (refusalOwnerGuardAtSend()) "send" else "record"}" }

/**
 * Which of this reply's refusals may be remembered, and against which bytes.
 *
 * [refusedClasses] is `Ok.refusedClasses` and [pushedBase64] the payload that earned it
 * (`internalName -> Base64`), so the recorded digest is of the bytes the app saw.
 *
 * By default the enclosing-owner guard is not applied here but in [thinAlreadyRefusedClassFiles]. The hazard it
 * guards ("the parent applies while its children stay a compilation behind") belongs to the push about to
 * go out, and this function only sees the push that just came back. Applied here, a push carrying most of
 * the app would put every facade beside its own nested lambdas, every lambda-shaped refusal would fall out
 * of the memo, and (since a refusal is never recorded as delivered either) it would ride the next delta and
 * tell the user to reinstall for a file they never opened. [refusalOwnerGuardAtSend] moves the guard back
 * here; see [ownedByAClassInThisPush].
 *
 * Costs one Base64 decode per refused class, and nothing on the common push that refuses nothing.
 */
internal fun permanentRefusalFingerprints(
  refusedClasses: Collection<String>,
  pushedBase64: Map<String, String>,
): Map<String, String> {
  if (refusedClasses.isEmpty()) return emptyMap()
  val guardHere = !refusalOwnerGuardAtSend()
  val decoder = Base64.getDecoder()
  val out = LinkedHashMap<String, String>(refusedClasses.size)
  for (name in refusedClasses) {
    // A refusal naming a class this push did not carry cannot be attributed to known bytes.
    val encoded = pushedBase64[name] ?: continue
    val bytes = runCatching { decoder.decode(encoded) }.getOrNull() ?: continue
    if (guardHere && ownedByAClassInThisPush(bytes, pushedBase64.keys)) continue
    out[name] = EmittedClassFingerprint.hash(bytes)
  }
  return out
}

/**
 * The outcome of the refusal thinning: what still goes on the wire, and the absolute paths that were
 * dropped because the running app has already refused those exact bytes.
 */
internal class RefusalThinning(
  val kept: List<java.io.File>,
  val thinnedPaths: Set<String>,
)

/**
 * The two counts a push is already accounted for, carried together so they cannot be swapped.
 *
 * They are opposite claims: [alreadyLive] means "the app holds these bytes" (the cross-module and app-own
 * thinning, plus the device's held-class answer), [alreadyRefused] means "the app was offered these exact
 * bytes and refused them" (the refusal memo). Folding either into the other would trade one false report
 * for another.
 *
 * One value instead of two `Int` arguments, so call sites such as
 * [HotReloadMarkers.noClassesAlreadyDelivered] have no argument order to get wrong, and [pushAccountingOf]
 * puts the arithmetic where a behavioral test can drive it.
 */
internal class PushAccounting(val alreadyLive: Int, val alreadyRefused: Int) {
  /** Everything this push does not have to send. `> 0` is what makes an empty gather the benign case. */
  val accountedFor: Int get() = alreadyLive + alreadyRefused

  internal companion object {
    /** Nothing was thinned: the value callers pass when they have no filters to report. */
    val NONE: PushAccounting = PushAccounting(0, 0)
  }
}

/**
 * Derives [PushAccounting] from the thinning results themselves.
 *
 * The parameters have different types on purpose, so no two can be swapped without a compile error, and
 * the only ordering decision left is the assignment below, which [PushAccounting]'s tests drive with
 * distinguishable sizes.
 *
 * [staleCrossModulePaths] and [appOwn] both mean "the app already holds it", and they are disjoint (the
 * app-own filter only sees the candidates the cross-module filter kept), so summing counts distinct
 * classes.
 */
internal fun pushAccountingOf(
  staleCrossModulePaths: Collection<String>,
  appOwn: AppOwnFilterResult,
  refusal: RefusalThinning,
  deviceHeld: HeldThinning? = null,
): PushAccounting = PushAccounting(
  // The device's held-class answer joins [alreadyLive] rather than a fourth bucket: it is the same claim
  // ("the app holds these exact bytes") reached by a stronger proof (the app said so, keyed on content,
  // for this push). A separate count would make every message explain a distinction the user cannot act
  // on. Disjoint from the others by construction: each thinning step only sees what the previous kept.
  alreadyLive = staleCrossModulePaths.size + appOwn.stalePaths.size + (deviceHeld?.thinnedPaths?.size ?: 0),
  alreadyRefused = refusal.thinnedPaths.size,
)

/**
 * The third thinning step: do not re-send bytes this app process has already refused.
 *
 * The two already-delivered filters drop classes the app holds. A refused class is one it does not hold:
 * its committed fingerprint is never promoted, so it would return in every gather and be refused again.
 *
 *  - Keyed by bytes: [refused] holds the digest of what was refused, so an edit that changes the class is a
 *    miss and is sent and reported. [HotReloadSessionCache.recordPushOutcome] re-arms a class refused at new
 *    bytes and never returns it in [refused] again for this process, so it stays visible on later saves.
 *  - Keyed by app process: the caller passes a record gated on the probed session id, so a reinstall (new
 *    process, new session id, classes now in the installed DEX) offers everything again.
 *  - A memo hit whose `EnclosingMethod` owner travels is not thinned: it may be a lambda a decline withheld,
 *    which must travel with its owner (see [enclosingOwnerOf], [refusalOwnerGuardAtSend]).
 *
 * "Travels" is a fixpoint over what this pass will send, not a set difference: an owner can itself be a memo
 * hit (a lambda and its enclosing class both DEX-resident is ordinary), and checking against the
 * pre-thinning list would keep the child for an owner that does not travel either. The travelling set
 * starts at the memo misses and grows: a hit whose owner travels travels too. It is monotonic in the hit
 * set, so it terminates.
 *
 * Reuses [survivorBytes] where possible and reads only candidates whose path-derived name is in [refused],
 * so a memo miss costs no I/O; a hit also requires the bytes to match the recorded digest. A candidate whose
 * internal name can be derived from neither [survivorBytes] nor its path cannot make a child travel; that
 * is unreachable from `push()`, whose dirs are package-structured.
 */
internal fun thinAlreadyRefusedClassFiles(
  candidates: List<java.io.File>,
  refused: Map<String, String>,
  pushRoots: Collection<java.io.File>,
  survivorBytes: Map<java.io.File, Pair<ByteArray, String>>,
): RefusalThinning {
  if (refused.isEmpty() || candidates.isEmpty()) return RefusalThinning(candidates, emptySet())
  val guardAtSend = refusalOwnerGuardAtSend()
  // The memo hits, each with the `EnclosingMethod` owner it would have to follow, and the names this push
  // certainly carries (every miss: its bytes are not what the app refused).
  val hitOwner = LinkedHashMap<java.io.File, String?>()
  val hitName = HashMap<java.io.File, String>()
  val travelling = HashSet<String>()
  for (f in candidates) {
    val cached = survivorBytes[f]
    val name = cached?.second ?: internalNameFromPath(f, pushRoots)
    val expected = name?.let { refused[it] }
    // A memo miss costs no I/O: the bytes are read only for a candidate the memo actually names.
    val bytes = if (expected == null) null else cached?.first ?: runCatching { f.readBytes() }.getOrNull()
    if (expected != null && bytes != null && name != null && EmittedClassFingerprint.hash(bytes) == expected) {
      hitOwner[f] = if (guardAtSend) enclosingOwnerOf(bytes) else null
      hitName[f] = name
    } else if (name != null) {
      travelling += name
    }
  }
  if (hitOwner.isEmpty()) return RefusalThinning(candidates, emptySet())
  var grew = true
  while (grew) {
    grew = false
    for ((f, owner) in hitOwner) {
      val name = hitName.getValue(f)
      if (name in travelling || owner == null || owner !in travelling) continue
      travelling += name
      grew = true
    }
  }
  val thinned = LinkedHashSet<String>()
  val kept = ArrayList<java.io.File>(candidates.size)
  for (f in candidates) {
    if (f in hitOwner && hitName.getValue(f) !in travelling) thinned += f.absolutePath else kept += f
  }
  return RefusalThinning(kept, thinned)
}

/**
 * The outcome of the device-held thinning: what still goes on the wire, the paths dropped because the app
 * said it already holds those exact bytes, and their internal names.
 *
 * [heldInternalNames] is not diagnostic: it is passed to `promotePendingFingerprints` as delivered, because
 * the app proving it holds those bytes is a stronger version of the claim the committed record makes.
 * Without it every later push in the session would re-gather, re-hash and re-offer the same classes.
 */
internal class HeldThinning(
  val kept: List<java.io.File>,
  val thinnedPaths: Set<String>,
  val heldInternalNames: Set<String>,
) {
  internal companion object {
    /**
     * The query did not run or answered nothing, so every candidate stays in the push.
     *
     * There is deliberately no all-empty `NONE` constant: its `kept` would be the empty list, so using it
     * for a "no query" branch would silently empty the gather. A skip-nothing outcome can only be built
     * with the candidates.
     */
    fun keepingAll(candidates: List<java.io.File>): HeldThinning =
      HeldThinning(candidates, emptySet(), emptySet())
  }
}

/**
 * The `internalName -> sha256` offer, computed from the bytes that would go on the wire.
 *
 * Returns `File -> (internalName, sha256hex)` for every candidate that could be read and parsed; an
 * unreadable one is absent, so it is never offered, never skipped, and reaches the encode loop's usual
 * skip-on-unreadable path.
 *
 * Reuses [survivorBytes] where it has an entry, but does not retain the bytes it reads: this pass runs over
 * the whole first-push gather, and keeping them would hold another full copy of the push in the daemon.
 *
 * The digest is [EmittedClassFingerprint.hash], the same SHA-256 the delivery record uses and that
 * `ClassTable.sha256Hex` computes on the device.
 */
internal fun heldQueryDigestsOf(
  candidates: List<java.io.File>,
  survivorBytes: Map<java.io.File, Pair<ByteArray, String>>,
): Map<java.io.File, Pair<String, String>> {
  val out = LinkedHashMap<java.io.File, Pair<String, String>>(candidates.size)
  for (f in candidates) {
    val cached = survivorBytes[f]
    val bytes = cached?.first ?: runCatching { f.readBytes() }.getOrNull() ?: continue
    val name = cached?.second ?: runCatching { ClassReader(bytes).className }.getOrNull() ?: continue
    out[f] = name to EmittedClassFingerprint.hash(bytes)
  }
  return out
}

/**
 * Drops the candidates the app answered for. A candidate is thinned only when both hold:
 *  - the app named its internal name in [held] ("I already have this class"), and
 *  - the digest this file carries is the digest that was offered for that name.
 *
 * The second condition is necessary: two push dirs can hold the same internal name with different bytes
 * (the shadowing case the encode loop reports), the offer map is `name -> digest` and therefore last-wins,
 * and the app answers about the one digest it was asked about. Thinning on the name alone could drop the
 * copy the app does not have.
 *
 * An empty [held] (no answer, an older runtime, a session mismatch, a garbled reply) keeps every candidate.
 */
internal fun thinDeviceHeldClassFiles(
  candidates: List<java.io.File>,
  digestByFile: Map<java.io.File, Pair<String, String>>,
  offered: Map<String, String>,
  held: Set<String>,
): HeldThinning {
  if (held.isEmpty() || candidates.isEmpty()) return HeldThinning(candidates, emptySet(), emptySet())
  val kept = ArrayList<java.io.File>(candidates.size)
  val thinned = LinkedHashSet<String>()
  val heldNames = LinkedHashSet<String>()
  for (f in candidates) {
    val (name, digest) = digestByFile[f] ?: run {
      kept += f
      continue
    }
    if (name in held && offered[name] == digest) {
      thinned += f.absolutePath
      heldNames += name
    } else {
      kept += f
    }
  }
  return HeldThinning(kept, thinned, heldNames)
}

/**
 * How many `.class` files a gather must hold before the push is worth a round trip to ask what the app
 * already has.
 *
 * The query is correct at any size (it only removes classes the app proved it holds); this only avoids a
 * connect for a push of a few kilobytes. An ordinary incremental save is a handful of classes; the
 * whole-module first push, thousands, is what the query is for.
 */
internal const val HELD_QUERY_MIN_CLASSES: Int = 32

/** One `.class` in the push gather, with the `SourceFile` its own bytes declare (null = none/unreadable). */
internal class ClassOrigin(val internalName: String, val ownSourceFile: String?)

/** A source file the pusher meant to deliver and did not, with the named mechanism that stopped it. */
internal class WithheldSource(val sourceFile: String, val classCount: Int, val reason: String)

/**
 * Every mechanism inside the pusher that can withhold a class it meant to send.
 *
 * Not members of [HotReloadMarkers]: that object holds strings this task logs, and
 * `HotReloadMarkerContractTest` requires every `HotReloadMarkers.` reference to sit at a `logger.quiet(` /
 * `GradleException(` call site so no outcome line can be logged at `warn`. These are message data inside
 * one such line.
 *
 * The list is closed: it is exactly the set of `continue`/`filter` points between the already-delivered
 * thinning and the socket write. A new one belongs here.
 */
internal object WithheldReasons {
  const val BY_ONLY: String = "-Dhotswan.only filtered it out"
  const val UNREADABLE: String = "its .class could not be read or parsed"
  const val SHADOWED: String = "a different copy of the same class in another push dir won"
}

/**
 * The accounting of ONE push, in the user's vocabulary. Every class the pusher believed it had to
 * deliver lands in exactly one bucket: delivered, or withheld (by a named mechanism).
 */
internal class DeliveryLedger(
  val deliveredFiles: List<String>,
  val deliveredClassCount: Int,
  val unattributedDeliveredClassCount: Int,
  val alreadyLiveClassCount: Int,
  val withheld: List<WithheldSource>,
  /**
   * Classes the running app already refused, byte-identical, earlier in this app process
   * ([thinAlreadyRefusedClassFiles]). A separate count from [alreadyLiveClassCount], because "already
   * live" claims the app holds those bytes, and for these the opposite is true.
   */
  val alreadyRefusedClassCount: Int = 0,
)

/**
 * Builds the delivery ledger. Pure, so every rule is unit-tested.
 *
 * Source attribution prefers the outermost enclosing class's `SourceFile` when that class is in the same
 * push, and falls back to the class's own. Kotlin stamps an inlined lambda class with the file it was
 * inlined from, so `HomeViewModel$special$$inlined$map$1` declares `SafeCollector.common.kt`: a library
 * file the user never opened. The outer rule also fills in classes that carry no `SourceFile` at all.
 *
 * The `withheld` list can only contain genuine refusals. Its input is the gather after the
 * already-delivered filters ran, so a file whose classes were thinned because the app already holds
 * those exact bytes is not expected at all and cannot be reported withheld. A warm push, where thinning
 * is normal, therefore produces no refusal line.
 */
internal fun buildDeliveryLedger(
  delivered: List<ClassOrigin>,
  withheld: List<Pair<ClassOrigin, String>>,
  accounting: PushAccounting,
): DeliveryLedger = buildDeliveryLedger(
  delivered,
  withheld,
  alreadyLiveClassCount = accounting.alreadyLive,
  alreadyRefusedClassCount = accounting.alreadyRefused,
)

internal fun buildDeliveryLedger(
  delivered: List<ClassOrigin>,
  withheld: List<Pair<ClassOrigin, String>>,
  alreadyLiveClassCount: Int,
  alreadyRefusedClassCount: Int = 0,
): DeliveryLedger {
  val ownByName = HashMap<String, String?>(delivered.size + withheld.size)
  for (c in delivered) ownByName[c.internalName] = c.ownSourceFile
  for ((c, _) in withheld) ownByName.putIfAbsent(c.internalName, c.ownSourceFile)
  fun attribute(c: ClassOrigin): String? {
    val outer = outermostInternalName(c.internalName)
    if (outer != c.internalName) ownByName[outer]?.let { return it }
    return c.ownSourceFile
  }
  val deliveredFiles = LinkedHashSet<String>()
  var unattributed = 0
  for (c in delivered) {
    val f = attribute(c)
    if (f == null) unattributed++ else deliveredFiles += f
  }
  // Group refusals by source file, keeping the first reason seen: one line per file the user recognizes,
  // not one per synthetic inner class.
  val byFile = LinkedHashMap<String, Pair<Int, String>>()
  var unattributedWithheld = 0
  for ((c, reason) in withheld) {
    val f = attribute(c)
    if (f == null) {
      unattributedWithheld++
      continue
    }
    val prev = byFile[f]
    byFile[f] = if (prev == null) 1 to reason else (prev.first + 1) to prev.second
  }
  val refusals = byFile.map { (f, v) -> WithheldSource(f, v.first, v.second) }.toMutableList()
  if (unattributedWithheld > 0) {
    // Never let a refusal vanish just because its source could not be named.
    refusals += WithheldSource(
      "(unnamed source)",
      unattributedWithheld,
      withheld.first { attribute(it.first) == null }.second,
    )
  }
  return DeliveryLedger(
    deliveredFiles = deliveredFiles.sorted(),
    deliveredClassCount = delivered.size,
    unattributedDeliveredClassCount = unattributed,
    alreadyLiveClassCount = alreadyLiveClassCount,
    withheld = refusals,
    alreadyRefusedClassCount = alreadyRefusedClassCount,
  )
}

/**
 * The clause a reload with nothing to push appends to its `no-classes` line when this build skipped Android modules
 * (see [HotReloadTask.lateAndroidModules]). Not an outcome marker of its own: shipped IDEs and the CLI read the
 * `no-classes` line, and a new head would be unparseable to them.
 */
internal object LateModulesNote {

  /** The IDE shows the note when a line carries this (`HotReloadOutcomeMarkers.LATE_MODULES_PHRASE`, pinned against this file). */
  const val LATE_MODULES_PHRASE: String = "hot reload is OFF for"

  /**
   * The note for a build whose other modules HotSwan could not reach: isolated projects is on and the settings plugin is
   * not applied. It carries [LATE_MODULES_PHRASE] so the IDE, which shows a `no-classes` line's note only from that
   * phrase on, shows this one too.
   */
  fun isolatedProjects(version: String): String = "; $LATE_MODULES_PHRASE ${isolatedProjectsRemedy(version)}"

  /**
   * What the isolated-projects note says, without the leading clause: shared by the Android and desktop `no-classes`
   * lines and the iOS zero-update note. Only the modules that do not apply HotSwan themselves are out of reach: a module
   * a convention plugin hands HotSwan to is instrumented and reloads.
   */
  fun isolatedProjectsRemedy(version: String): String =
    "every module that does not apply HotSwan itself: this build uses Gradle isolated projects without the HotSwan " +
      "settings plugin, so an edit in such a module compiles but never reaches the app. Add " +
      "`plugins { id(\"com.github.skydoves.compose.hotswan.settings\") version \"$version\" }` to settings.gradle.kts, " +
      "or update it to that version if it is there"

  /** The note for [lateModules], or `""` when the build skipped none. */
  fun of(lateModules: List<String>): String =
    if (lateModules.isEmpty()) {
      ""
    } else {
      "; $LATE_MODULES_PHRASE ${lateModules.joinToString(", ")}: this build configured them before the module " +
        "HotSwan is applied to, so an edit there compiles but never reaches the app. To include them, apply " +
        "HotSwan in each one's `plugins { }` block (the build log's `Hot reload is OFF` warning has a one-block fix)"
    }
}

/**
 * The `hotReload: ...` stdout outcome markers.
 *
 * The IDE plugin runs Gradle with `-q` and derives the reload outcome only by scanning the task's stdout
 * for these markers; with no marker it falls back to "exit 0, no marker". Gradle's level order is
 * `DEBUG < INFO < LIFECYCLE < WARN < QUIET < ERROR`, so `logger.warn` output is dropped under `-q`, and a
 * `warn`-level outcome would read as a false green over an edit that did not apply.
 *
 * Every marker string lives here, pure and free of Gradle types, so:
 *  1. the exact bytes the IDE matches (`hotReload: nothing-applied — `, `hotReload: partial — `,
 *     `hotReload: applied — reloadedCount=`, `hotReload: no-classes — `) are unit-tested and cannot drift
 *     from the parser; and
 *  2. the level contract (every one is logged at `quiet`, never `warn`) has a single home. Genuine
 *     warnings that are not outcomes (an unreadable `.class` skip, the fingerprint-promotion fallback)
 *     stay at `logger.warn` and are not in this family.
 *
 * [CAPABILITY] is the one member that is not an outcome: the handshake telling the IDE this plugin emits
 * the family, so a later silence may be treated as a failure. It follows the same two rules and is
 * emitted unconditionally, first.
 */
internal object HotReloadMarkers {

  /**
   * The capability handshake. Its spelling is a frozen wire contract.
   *
   * The IDE treats "exit 0 but no `hotReload:` outcome marker" as a failure only when the plugin it ran
   * announced that it speaks the full marker family. The Gradle plugin is pinned per project while the
   * IDE plugin updates independently, and older plugins logged the benign "nothing to push" outcome at
   * `warn` (dropped under `-q`), so applying the strict rule blindly would paint ordinary saves red.
   *
   * This line is the announcement: emitted once per task execution, at `quiet`, as the first statement of
   * [HotReloadTask.push], before every early `return`/`throw`. Seeing it, the IDE knows silence afterwards
   * is a real anomaly; not seeing it, the IDE falls back to its lenient interpretation.
   *
   * Never re-spell or re-number this token. The IDE matches `markers=1` verbatim; changing it (even to
   * `2`) would make every future plugin look like an old one to every shipped IDE. A future capability
   * bump adds a new, separate token line. Pinned by
   * `HotReloadMarkerContractTest.the capability handshake line is frozen ...`.
   */
  const val CAPABILITY: String = "hotReload: markers=1"

  /**
   * A note about this reload that is not an outcome: the IDE echoes every `hotReload` line and the CLI prints
   * them, while neither parses this head into a verdict (the IDE pins it as informational,
   * `HotReloadOutcomeMarkers.NOTE_HEAD`). Other `hotswan-` heads reach neither the IDE's tool window nor, for the
   * desktop leg, the CLI.
   */
  const val NOTE: String = "hotReload: note — "

  /**
   * The empty-gather outcome: this leg compiled but had nothing to push. The `no-classes` prefix lets the
   * parser tell a benign "this leg had nothing to push" (a module with no rewritten classes, common on a
   * multi-leg Android + desktop reload) from a suspicious "no output at all".
   */
  fun noClasses(classDirs: String): String =
    "hotReload: no-classes — no .class files under $classDirs — did `extract<Variant>InterpClasses` / " +
      "`rewrite<Variant>SuspendLambdaShims` run? (this module may also simply have no rewritten classes)"

  /**
   * The same empty-gather outcome reached another way: `.class` files were gathered but none could be read
   * or parsed, so the request body came out empty. Shares the `no-classes` prefix because the user-visible
   * outcome is the same (nothing was pushed).
   */
  fun noClassesUnreadable(candidateCount: Int): String =
    "hotReload: no-classes — none of the $candidateCount gathered .class file(s) could be read or " +
      "parsed, so nothing was pushed (re-run without `-q` for the per-file reason)"

  /**
   * The gather came out empty because there was genuinely nothing left to send.
   *
   * [noClasses] blames the extract ("did `extract<Variant>InterpClasses` run?"), which is wrong here: the
   * dirs were full, and the already-delivered filters (app-own and cross-module) emptied them because this
   * running app process is proven to hold every one of those classes, byte for byte. Since the
   * cross-module mirror does not pre-filter (see `BytecodeExtractorTask.emitCrossModuleMirror`), this is
   * the ordinary shape of a re-run reload with no source change, and it must read as "nothing to do",
   * never as `applied`.
   *
   * Reuses the `no-classes` head on purpose: the IDE renders that channel as a benign green with count 0,
   * which is this outcome. A new head would be unparseable to shipped IDEs and, under the
   * [CAPABILITY]-licensed strict rule, would read as a false red.
   *
   * A push can also empty because the app already refused the rest. [alreadyRefused] counts the classes
   * [thinAlreadyRefusedClassFiles] held back because this app process was already offered those exact
   * bytes and refused them (DEX-resident `$$serializer`s, `BroadcastReceiver`s, DI contributions:
   * structural classes a user never edits). Without this, a save that changed nothing else would arrive
   * carrying only them and print `nothing-applied`, an error over a reload where nothing was wrong.
   *
   * With `0` (the default) the sentence is the plain already-delivered one. A non-zero count gets its own
   * clause rather than being folded into the already-live one, because the app does not hold those
   * classes.
   *
   * `push()` passes one [PushAccounting] through the overload below, so the two counts cannot be
   * transposed at the call site.
   */
  fun noClassesAlreadyDelivered(accounting: PushAccounting): String =
    noClassesAlreadyDelivered(accounting.alreadyLive, accounting.alreadyRefused)

  fun noClassesAlreadyDelivered(alreadyOnDevice: Int, alreadyRefused: Int = 0): String {
    val clauses = buildList {
      if (alreadyOnDevice > 0 || alreadyRefused == 0) {
        add(
          "the running app already holds all $alreadyOnDevice class(es) this push would have " +
            "carried (byte-identical, and confirmed delivered to THIS app process), so there was " +
            "no edit left to send",
        )
      }
      if (alreadyRefused > 0) {
        add(
          "$alreadyRefused class(es) are unchanged since this app process refused them, so " +
            "re-sending them could only earn the same refusal (rebuild + reinstall to apply those)",
        )
      }
    }
    return "hotReload: no-classes — nothing to do: ${clauses.joinToString("; and ")}"
  }

  /**
   * The "your edit did not apply" signal: the server registered zero classes. Neither a generic success nor
   * a hard failure; the IDE maps it to its own `nothingApplied` health, so it must survive `-q`.
   */
  fun nothingApplied(skippedClasses: List<String>, serverMessage: String?): String =
    "hotReload: nothing-applied — no class was reloaded" +
      // The class list can be empty: when every class was refused (already DEX-resident and not
      // shadow-eligible) nothing is in `skippedRClasses`, and the detail is in the server's message.
      (if (skippedClasses.isEmpty()) "." else "; reinstall the APK to pick up: ${skippedClasses.joinToString()}.") +
      (if (!serverMessage.isNullOrBlank()) " $serverMessage" else "")

  /**
   * The "reinstall needed for these classes" signal: success (the applicable edit applied), but the server
   * skipped classes referencing `R$*` ids absent from the install-time DEX. Dropping it under `-q` would
   * lose the only hint that part of the edit is still stale.
   */
  fun partial(serverMessage: String): String = "hotReload: partial — $serverMessage"

  /** The [applied] leg tag for the Android leg, half of the `leg=<android|desktop>` wire contract. */
  const val LEG_ANDROID: String = "android"

  /** The [applied] leg tag for the JVM desktop leg, half of the `leg=<android|desktop>` wire contract. */
  const val LEG_DESKTOP: String = "desktop"

  /**
   * Which leg is speaking, from a fact the task already has. [HotReloadTask] serves both the Android and
   * the JVM desktop leg, and [useAdbForwarding] is exactly the discriminator (`InterpreterCompilerGradlePlugin`
   * sets it to `!isJvmDesktop`): Android reaches a device through `adb`, desktop talks to an in-process
   * server. Derived here so the mapping sits next to the string it feeds and needs no new task property
   * (and so no configuration-cache input).
   */
  fun legTag(useAdbForwarding: Boolean): String = if (useAdbForwarding) LEG_ANDROID else LEG_DESKTOP

  /**
   * The plain-success signal.
   *
   * The ` leg=<android|desktop>` suffix ([legTag]) and its position matter. One `HotReloadTask` class
   * serves both legs, so without the tag an Android + desktop reload in one invocation would print two
   * indistinguishable `applied` lines. The tag comes after the count, never between head and count: the
   * IDE's primary parser matches the contiguous literal `hotReload: applied — reloadedCount=` and `(\d+)`
   * stops at the space, so a trailing suffix leaves every consumer and every extracted count intact, while
   * an infix would break the match. Consumers that predate the tag ignore it.
   *
   * This line is closed: no free text may ever join it. Every character comes from this builder's literal,
   * a decimal count, or one of the two frozen [legTag] tokens. Nothing a user or the environment controls
   * (a file path, a module or task path, a class name, the app's `message`) may be added anywhere. The IDE
   * scans the line for `key=value` tokens: the leg tag (`ReloadLegPlan.HOT_RELOAD_LEG_TAG`, a
   * whitespace-delimited `leg=<target>` anywhere on the line) and the count
   * (`hotReload: applied[^\n]*?reloadedCount=(\d+)` over the whole stdout). Free text containing `leg=` or
   * `reloadedCount=` (a checkout path like `/Users/x/leg=desktop/...` is legal) would make the IDE name the
   * wrong platform or report the wrong count.
   *
   * The two artifacts ship separately, so the IDE cannot enforce this from its side. This side is enforced
   * by `HotReloadMarkerContractTest.the applied line is CLOSED ...`, which checks this function's parameter
   * types, its template's interpolations and its call site's leg argument, not its text.
   *
   * Sibling markers that do carry free text ([noClasses], [partial], [nothingInstalled], [deviceVerdict])
   * are unaffected: no consumer looks for a leg tag on them, and each has its own test against counterfeiting
   * the `applied` head or the `reloadedCount=` token.
   */
  fun applied(reloadedCount: Int, leg: String): String =
    "hotReload: applied — reloadedCount=$reloadedCount leg=$leg"

  /** How many refused class names [nothingInstalled] prints before it collapses into `(+N more)`. */
  private const val REFUSED_CLASS_LIST_CAP: Int = 8

  /**
   * The device installed none of what it was sent.
   *
   * `reloadedCount` counts every class the push carried; `Ok.appliedCount` counts only the classes the
   * `ClassTable` installed. The gap is a class already resolvable on ART, refused on purpose (registering
   * it would create a parallel `<clinit>`-initialized identity that `instanceof` rejects). Without this,
   * an `applied` line with `reloadedCount=12` would print green for a push where twelve classes were
   * carried and none installed.
   *
   * Only the all-refused case is reported. `0 < appliedCount < reloadedCount` is ordinary: a first push
   * after an install legitimately carries DEX-resident `data class`/`enum` siblings next to the edited
   * file, and flagging those would be a false alarm. `appliedCount == 0 && reloadedCount > 0` is
   * unambiguous.
   *
   * `appliedCount == -1` (a runtime older than the counter) reports nothing; `-1` means "did not report",
   * never "reported zero".
   *
   * Routed through the existing [partial] channel rather than a new head: the IDE renders it amber with `ok`
   * left true, the correct verdict (the push succeeded, the app could not use it), with no new health state,
   * UI path or [CAPABILITY] bump.
   */
  fun nothingInstalled(reloadedCount: Int, refusedClasses: List<String>): String {
    val named = when {
      refusedClasses.isEmpty() -> ""
      refusedClasses.size <= REFUSED_CLASS_LIST_CAP -> " Refused: ${refusedClasses.joinToString(", ")}."
      else -> " Refused: ${refusedClasses.take(REFUSED_CLASS_LIST_CAP).joinToString(", ")} " +
        "(+${refusedClasses.size - REFUSED_CLASS_LIST_CAP} more)."
    }
    return partial(
      "⚠ the app REFUSED to install all $reloadedCount class(es) this push carried — every one of " +
        "them is already resolvable on ART (it shipped in the installed APK's DEX), so NONE of this " +
        "edit is live and the screen is showing the pre-edit build. Rebuild + reinstall the APK to " +
        "pick it up.$named",
    )
  }

  /**
   * The runtime adjusted a pushed body before installing it, and said so.
   *
   * Not a failure, warning or amber: the named methods are live and rendered. It is reported because the
   * user has no other way to learn the module is in a skewed compile mode (the APK compiled fully, this
   * reload incrementally). The other shape of that skew is still refused outright via `Ok.message`
   * ([partial]), and the remedy for both is the same rebuild.
   *
   * It has its own marker head, never [partial]: `Ok.message` is the R-class skip channel, rendered as a
   * `partial` line ("part of your edit is not live"), and routing a successful reconciliation there would
   * paint a clean push amber.
   *
   * Emitted only when the list is non-empty, so an ordinary push prints nothing extra. The head is outside
   * the IDE's outcome family (`applied` / `partial` / `nothing-applied` / `no-classes` / `not-rendered`),
   * so it changes no outcome or color; it is information next to the green, like [deviceVerdict].
   *
   * Ordered most important first, with the method list last: the IDE renders each entry through a
   * `DefaultListCellRenderer` (a `JLabel`), which truncates the end, so the count, the reassurance and the
   * cause must precede the names.
   */
  fun reconciled(methods: List<String>): String =
    "hotReload: reconciled — ${methods.size} method(s) rendered normally, with their pushed body " +
      "adjusted to walk the composition's slot table exactly as the installed APK's does; nothing " +
      "is stale. This reload compiled incrementally and the APK did not — rebuild the module " +
      "non-incrementally to avoid it. Adjusted: ${methods.joinToString(", ")}"

  /**
   * What the device found, printed after the reply instead of what the client guessed before it.
   *
   * Built only from `InterpreterReloadResponse.Ok`'s device-computed counters (the client sends no group
   * keys by default). The one that matters for state is [rememberReinits]: structural edits go through the
   * same non-destructive path as body-only edits, so `structural > 0` is not a state loss, while a
   * re-initialized `remember{}` slot discards user state.
   *
   * The key counters cannot see bodies without `@FunctionKeyMeta` (Compose 1.9+ composable-lambda helpers,
   * an inner `Function`'s `invoke`, a `<clinit>`), so an edit to a click handler or a top-level
   * `val PrimaryColor = Color(0x...)` reads `structural=0, bodyChanged=0, reinit=0`.
   * `Ok.keylessBodyChangedCount` and `Ok.staticInitChangedCount` cover those.
   *
   * Shapes: any key counter `-1` (older runtime) says unknown; keys zero with a positive unkeyed signal says
   * something changed; keys zero with unkeyed counters `-1` says unknown for that half; everything zero says
   * nothing changed (which `reloadedCount=N` cannot say); otherwise the counts, plus any positive unkeyed
   * finding. `staticInitChanges` also counts a first-push shadow registration, so it is "flagged", not
   * "edited", and the line stays informational. It reports the decision at swap time, not the screen, so it
   * says "changed" or "can have changed", never "preserved" or "is on screen".
   */
  fun deviceVerdict(
    structuralKeys: Int,
    bodyChangedKeys: Int,
    rememberReinits: Int,
    keylessBodyChanges: Int,
    staticInitChanges: Int,
    /** `Ok.invalidation`: `""` from a runtime older than the field, which always ran the whole-tree pass. */
    invalidation: String = "",
  ): String {
    // The two unkeyed findings, phrased once. Only a positive count is spoken: `0` means "the app looked
    // and found none" and `-1` means "this runtime cannot answer", so an empty string here is not
    // "nothing changed", and each branch below must decide which it is.
    val unkeyed = listOfNotNull(
      (
        "$keylessBodyChanges class(es) whose KEYLESS body changed (a composable-lambda helper or an " +
          "inner lambda's invoke — Compose 1.9+ emits no @FunctionKeyMeta for those)"
        ).takeIf { keylessBodyChanges > 0 },
      "$staticInitChanges class(es) whose static initializer this swap flagged as changed"
        .takeIf { staticInitChanges > 0 },
    ).joinToString(" and ")
    // `"rebuild"`: a re-nesting edit's groups were replaced (or, failing that, every root composition
    // rebuilt). Compose re-creates every remember{} inside a replaced group and nothing counts those, so
    // neither "no remember{} slot re-initialised" nor "nothing on screen can have changed" may be said.
    val rebuilt = invalidation == "rebuild"
    // "Wherever they were on screen": the route is decided before the reply, and the app re-runs the changed
    // bodies instead when none of those groups is live (HotSwanV2Server.nothingLiveReplaced).
    val rebuiltState = "the app rebuilt the groups a re-nesting edit moved wherever they were on screen, so every " +
      "remember{} inside them was re-created (not counted)"
    return when {
      structuralKeys < 0 || bodyChangedKeys < 0 || rememberReinits < 0 ->
        "hotReload: device-verdict — this app's HotSwan runtime did not report one (it is older than " +
          "the Gradle plugin that pushed to it), so what happened to your remember{} state is UNKNOWN"
      structuralKeys == 0 && bodyChangedKeys == 0 && rememberReinits == 0 -> when {
        rebuilt ->
          "hotReload: device-verdict — NO @Composable key changed, but $rebuiltState, so the screen can have " +
            "changed" + (if (unkeyed.isEmpty()) "" else "; it also found $unkeyed")
        // A positive unkeyed finding is decided before the unknown check below: a fact about this reload
        // outranks a missing field, even when the missing one is the other unkeyed counter.
        unkeyed.isNotEmpty() -> {
          // Only for the keyless half, and it is the runtime's own caveat: the server logs the same
          // sentence next to its `keyless-body change` log line because Compose 1.9+ identity-caches the
          // `ComposableLambdaImpl` wrapping the changed body.
          if (invalidation == "code-tokens") {
            // The scopes that ran the edited bodies were invalidated directly, so the lambda-identity
            // caveat of the whole-tree pass does not apply.
            "hotReload: device-verdict — NO @Composable key changed, but the app DID find $unkeyed, and " +
              "re-ran the scopes that executed them — so the screen can have changed"
          } else {
            val caveat = if (keylessBodyChanges > 0) {
              " (a keyless body may need one interaction to appear: Compose 1.9+ identity-caches the lambda)"
            } else {
              ""
            }
            "hotReload: device-verdict — NO @Composable key changed, but the app DID find $unkeyed, and " +
              "recomposed the whole tree for them — so the screen can have changed$caveat"
          }
        }
        // The code-token route is taken only when the push changed at least one method's code
        // (`HotSwanV2Server.codeTokenIneligibility` answers `no-changed-code` otherwise), so it is a change
        // even when no counter names it (for example an edited `item {}` content lambda). Worded like the
        // keyless branch, whose head scripts bucket on.
        invalidation == "code-tokens" ->
          "hotReload: device-verdict — NO @Composable key changed, but the app DID find method code that " +
            "changed, and asked every scope that ran it to recompose — so the screen can have changed"
        // Zero keys reported, and the runtime cannot speak about the unkeyed half, so "nothing changed"
        // must not be said.
        keylessBodyChanges < 0 || staticInitChanges < 0 ->
          "hotReload: device-verdict — the app found NO @Composable KEY different, but its runtime is " +
            "older than the Gradle plugin that pushed to it and does not report a change to a body that " +
            "carries no key (a composable-lambda helper, a static initializer), so whether anything on " +
            "screen changed is UNKNOWN"
        else ->
          "hotReload: device-verdict — the app diffed the pushed class(es) and found NO @Composable body " +
            "different — no keyed body, no keyless body, no changed static initializer — so nothing on " +
            "screen can have changed"
      }
      else -> {
        val slots = when {
          rebuilt && rememberReinits == 0 -> rebuiltState
          rebuilt -> "$rememberReinits remember{} slot(s) re-initialised, and $rebuiltState"
          rememberReinits == 0 -> "NO remember{} slot re-initialised"
          else -> "$rememberReinits remember{} slot(s) re-initialised"
        }
        // Appended, never prepended: the IDE renders this through a `JLabel` that truncates the end, and the
        // counts are what the user needs. An old runtime contributes nothing here.
        val plus = if (unkeyed.isEmpty()) "" else ", plus $unkeyed"
        "hotReload: device-verdict — the app itself reports $structuralKeys structural + " +
          "$bodyChangedKeys body-only @Composable key(s) changed, and $slots$plus"
      }
    }
  }

  /**
   * The line that reports what happened after the recompose.
   *
   * Everything above it (the `applied` and `device-verdict` lines) is decided at swap time and
   * written before the recompose is posted to the app's main thread, so the `Ok` is a receipt for "I parsed
   * your bytes and updated the ClassTable", never "your edit is on screen". This line comes from a second
   * round-trip after the reply was consumed and reports the device's own post-settle reading:
   *
   *  - `not-rendered`: Compose caught a throwable while recomposing this reload (the runtime clears the list
   *    at reload start, so the read is attributable). Routed through the IDE's amber `partial:` channel,
   *    never red: the classes were applied, and inverting `ok` would also stop the literal fast path from
   *    re-anchoring its baseline.
   *  - `rendered`: the composition settled and Compose caught nothing. Worded as what was measured
   *    ("settled", "caught 0"), not as "your edit is on screen": it proves the recompose ran without
   *    throwing, which is more than the reply proves and less than a pixel.
   *  - did not report: no answer, an older runtime, a timeout, or a settle superseded by a newer reload.
   *    Unproven, never a failure, so it carries no parseable outcome head.
   *
   * `recomposerIdle == false` means the drain ended at its poll cap rather than on a quiescent Recomposer.
   * The settle still ran and the error list was still read, so the verdict stands, but the wording drops
   * the "quiescent" claim.
   */
  fun renderConfirmation(
    settled: Boolean,
    idle: Boolean,
    settleMs: Long,
    caughtCount: Int,
    firstErrorClass: String,
    firstErrorMessage: String,
    invalidationError: String = "",
  ): String {
    // HotSwan's own invalidation threw: checked before `settled` on purpose. This is a hard fact however the
    // settle went (the throwable is ours), and gating it behind `settled` would hide the worst sub-case, where
    // the failure also prevented the settle from completing. Worded as HotSwan's fault rather than the
    // generic "your composition threw", which would be a wrong diagnostic.
    if (invalidationError.isNotBlank()) {
      // Compose may also have caught something. When `caughtCount > 1` the composition did run, and Compose's
      // account (which `buildReloadConfirm` prioritizes into `firstError*`) is more specific, so report both
      // rather than claim it ran "before the composition could re-run them".
      val alsoCompose = if (caughtCount > 1 && firstErrorClass.isNotBlank()) {
        " The app's composition ALSO threw: $firstErrorClass" +
          (if (firstErrorMessage.isBlank()) "." else " — $firstErrorMessage.")
      } else {
        ""
      }
      val ordering = if (alsoCompose.isEmpty()) " before the composition could re-run them" else ""
      return "hotReload: not-rendered — the class(es) were applied but HOTSWAN's own invalidation " +
        "THREW$ordering: $invalidationError. Your edit did NOT reach the screen; the app is showing " +
        "the pre-reload UI. This is a HotSwan fault, not your code's — " +
        "`adb logcat -s HotSwanV2:E` has the stack.$alsoCompose"
    }
    if (!settled || caughtCount < 0) {
      return "hotReload: render-unconfirmed — the app did not report what its composition did with " +
        "this reload (an older HotSwan runtime, a backgrounded or frozen app, or a newer reload " +
        "overtook this one), so whether your edit reached the screen is UNKNOWN"
    }
    if (caughtCount > 0) {
      val cause = firstErrorClass.ifBlank { "an exception" }
      val detail = if (firstErrorMessage.isBlank()) "" else " — $firstErrorMessage"
      val more = if (caughtCount > 1) " (and ${caughtCount - 1} more)" else ""
      return "hotReload: not-rendered — the class(es) were applied but the app's composition THREW " +
        "while re-composing them: $cause$detail$more. Your edit did NOT reach the screen; the app " +
        "is showing the pre-reload UI (or a blank one). Check `adb logcat -s ComposeInternal:E`."
    }
    // The noun is `throwable(s)`, not `error(s)`: the IDE's `classifyLogColor` matches `\b(failed|error)\b`,
    // and `error(` is a word-boundary match, so the success line would be colored as an error. The IDE also
    // recognizes this line's head structurally; neither fix alone survives a future rewording.
    val quiescent = if (idle) "settled" else "ran (it had not gone quiescent when the app stopped waiting)"
    // `-1` is the protocol's "unknown" and must not be rendered as a duration.
    val timing = if (settleMs >= 0) " in ${settleMs}ms" else ""
    return "hotReload: rendered — the app re-composed and its composition $quiescent$timing " +
      "with 0 caught throwable(s)"
  }

  /** How many source files the `delivering` line names before it collapses into `(+N more)`. */
  private const val DELIVERING_FILE_LIST_CAP: Int = 12

  /**
   * Names the source files this push is delivering, so the claim is checkable.
   *
   * `reloadedCount=7` and the device verdict describe the payload, not whether it contained the
   * file the user just saved. The pusher cannot know which file was edited (the IDE reduces its changed-file
   * list to Gradle module paths, and passing it as a `-D`/`-P` would split the configuration-cache bucket),
   * but it can state, in the user's vocabulary, what it is delivering, so the user can check it against the
   * file they saved.
   *
   * The line accounts for the whole gather: delivered, already live (the already-delivered thinning,
   * otherwise only visible at `info`, which `-q` hides), and anything in [withheld]. The file list is capped
   * because a first push after an install legitimately carries dozens of files.
   */
  fun delivering(ledger: DeliveryLedger): String {
    val files = ledger.deliveredFiles
    val shown = files.take(DELIVERING_FILE_LIST_CAP).joinToString(", ")
    val more = files.size - minOf(files.size, DELIVERING_FILE_LIST_CAP)
    val named = when {
      files.isEmpty() -> "no source file could be named (none of the class(es) carry a SourceFile attribute)"
      more > 0 -> "${files.size} source file(s): $shown (+$more more)"
      else -> "${files.size} source file(s): $shown"
    }
    val extras = buildList {
      if (ledger.unattributedDeliveredClassCount > 0 && files.isNotEmpty()) {
        add("${ledger.unattributedDeliveredClassCount} class(es) with no source attribution")
      }
      if (ledger.alreadyLiveClassCount > 0) {
        add("${ledger.alreadyLiveClassCount} class(es) already live in this app, not re-sent")
      }
      // Stated separately from "already live" because it is the opposite claim: the app does not hold these,
      // and re-sending them would only earn the same refusal.
      if (ledger.alreadyRefusedClassCount > 0) {
        add(
          "${ledger.alreadyRefusedClassCount} class(es) this app already refused (unchanged since), " +
            "not re-sent",
        )
      }
    }
    val tail = if (extras.isEmpty()) "" else " [${extras.joinToString("; ")}]"
    return "hotReload: delivering — ${ledger.deliveredClassCount} class(es) from $named$tail"
  }

  /**
   * The assertion half: a class the pusher meant to send and did not is a named refusal.
   *
   * Emitted only when something was withheld, so the common push prints nothing extra. Every entry is a
   * genuine refusal by construction: [buildDeliveryLedger]'s expectation is the gather after the
   * already-delivered filters, so a thinned file is counted as "already live" in [delivering] instead. The
   * IDE folds this into its `partial` channel: `ok` stays true (classes were applied) but the outcome is
   * amber, because part of what the user saved is not live.
   */
  fun withheld(refusals: List<WithheldSource>): String =
    "hotReload: withheld — ${refusals.size} source file(s) had class(es) this push did NOT send, so " +
      "those edits are NOT live on the device: " +
      refusals.joinToString(", ") { "${it.sourceFile} (${it.classCount} class(es) — ${it.reason})" }

  /**
   * Version-skew fallthrough: the server replied something this task does not recognize. Reachable on any
   * leg and does not throw, so the exit code stays 0; at `warn` it would be invisible under `-q`, and a
   * protocol mismatch would look like a clean reload.
   */
  fun unrecognizedResponse(response: String): String = "hotReload: unrecognized server response: $response"

  /**
   * Classes this host dropped after the changed-set diff. `skippedRClasses` covers only what the server
   * refused; the `-Dhotswan.only` filter and the ASM-unreadable `continue` drop classes on this side. Their
   * fingerprints are held (see [promotePendingFingerprintIn]'s delivered-set guard), and this line explains
   * why the count is smaller than the edit.
   */
  fun hostSkipped(
    onlyFiltered: Int,
    onlyPatterns: List<String>?,
    unreadable: Int,
    delivered: Int,
  ): String {
    val causes = buildList {
      if (onlyFiltered > 0) {
        add("$onlyFiltered filtered out by -Dhotswan.only=${onlyPatterns.orEmpty().joinToString(",")}")
      }
      if (unreadable > 0) add("$unreadable unreadable/unparseable")
    }
    return "hotReload: host-skipped — ${onlyFiltered + unreadable} class(es) were NOT pushed " +
      "(${causes.joinToString("; ")}); only $delivered class(es) reached the app. Their " +
      "fingerprints are held back, so they re-deliver on the next reload."
  }

  /**
   * The socket never answered. The remedy depends on how this leg reaches the server: the Android leg goes
   * through `adb forward` ([HotReloadTask.useAdbForwarding] `true`), while the JVM desktop leg talks
   * straight to an in-process server on loopback, where `adb forward` does not apply (and an Android SDK
   * may not exist). The Android remedy quotes the exact two-port forward this task issues.
   */
  fun connectFailure(
    host: String,
    localPort: Int,
    devicePort: Int,
    serial: String,
    useAdb: Boolean,
    causeType: String,
    causeMessage: String?,
  ): String = if (useAdb) {
    "hotReload: failed to talk to HotSwanV2Server at $host:$localPort — is the app running and " +
      "is `${adbForwardCommand(serial, localPort, devicePort)}` active? ($causeType: $causeMessage)"
  } else {
    "hotReload: failed to talk to HotSwanV2Server at $host:$localPort — is the desktop app running " +
      "and still holding port $localPort? ($causeType: $causeMessage)"
  }

  /**
   * A read timeout, whose generic connect-failure remedy would be wrong.
   *
   * A push to an app that is not in the foreground can fail with `SocketTimeoutException: Read timed out`
   * while the process is alive, the forward is listed and the port file is correct: Android's
   * cached-process freezer has paused the app. Asking the user to check the app and the forward would send
   * them after two facts the timeout itself establishes.
   *
   * No probe is needed. [sendAndReceive] connects with the blocking `Socket(InetAddress, port)` constructor
   * (no connect timeout), so the only `SocketTimeoutException` it can raise comes from `soTimeout`, after
   * the TCP connect succeeded. A read timeout therefore proves the forward is up and something accepted the
   * connection. That is why this is a separate builder: [connectFailure]'s wording stays right for
   * `ConnectException`.
   *
   * [appAnsweredHeartbeat] is free too: [probeAppIdentity] already ran on this push against the same
   * endpoint. It separates the two causes that need opposite remedies: a frozen app (nothing answers; wake
   * it) and a live but wedged one (the heartbeat answered, so it is the reload that did not finish). As in
   * [adbForwardFailed], state the observation and name a cause only where the evidence is in hand.
   */
  fun readTimeout(
    host: String,
    localPort: Int,
    devicePort: Int,
    serial: String,
    useAdb: Boolean,
    timeoutMs: Int,
    appAnsweredHeartbeat: Boolean,
  ): String {
    val proven = if (useAdb) {
      "which proves `${adbForwardCommand(serial, localPort, devicePort)}` is active and the app IS " +
        "listening on it"
    } else {
      "which proves the desktop app is running and still holding port $localPort"
    }
    val remedy = when {
      !appAnsweredHeartbeat && useAdb ->
        "The app did not answer this push's identity heartbeat either — a background process Android " +
          "has FROZEN behaves exactly like this. Bring the app to the foreground and save again."
      !appAnsweredHeartbeat ->
        "The app did not answer this push's identity heartbeat either — it is accepting connections " +
          "but no longer servicing them. Focus the app window, or restart it, and save again."
      useAdb ->
        "The app DID answer this push's identity heartbeat moments earlier, so it is awake and " +
          "reachable and the reload itself is what did not finish: an unusually large push, or the " +
          "app's own code blocking the main thread. Check `adb logcat -s HotSwanV2:* ComposeInternal:E`."
      else ->
        "The app DID answer this push's identity heartbeat moments earlier, so it is awake and " +
          "reachable and the reload itself is what did not finish: an unusually large push, or the " +
          "app's own code blocking the main thread. Check the app's console for `HotSwanV2`."
    }
    return "hotReload: failed to talk to HotSwanV2Server at $host:$localPort — the connection was " +
      "ACCEPTED and then no reply came, $proven; neither is the cause. $remedy " +
      "(no reply in ${timeoutMs}ms)"
  }

  /**
   * The same silence as [readTimeout]'s frozen branch, caught at the heartbeat instead. Thrown before the
   * payload is written, so it costs the probe's wait instead of a blocked write of the whole push, and it
   * can say that nothing was sent.
   */
  fun appUnresponsive(
    host: String,
    localPort: Int,
    devicePort: Int,
    serial: String,
    useAdb: Boolean,
    waitedMs: Int,
  ): String = if (useAdb) {
    // The `failed to talk` head is the family the IDE takes a failure reason from (`resolveGradleFailureReason`).
    "hotReload: failed to talk to HotSwanV2Server at $host:$localPort — the connection was ACCEPTED " +
      "(`${adbForwardCommand(serial, localPort, devicePort)}`, device port $devicePort) but the app did not " +
      "answer this push's identity heartbeat in ${waitedMs}ms, so nothing was pushed. A background app that " +
      "Android has FROZEN behaves exactly like this, and so do a locked screen and a debugger paused on a " +
      "breakpoint: unlock the device, bring the app to the foreground and save again."
  } else {
    "hotReload: failed to talk to HotSwanV2Server at $host:$localPort — the connection was ACCEPTED but " +
      "the desktop app did not answer this push's identity heartbeat in ${waitedMs}ms, so nothing was " +
      "pushed. It is not servicing connections (a debugger paused on a breakpoint behaves exactly like " +
      "this): resume or focus the app and save again."
  }

  /**
   * `adb forward` refused and said why.
   *
   * A separate marker from [connectFailure], which `HotReloadMarkerContractTest` pins: this is a different
   * event at a different moment (the transport was never established, as opposed to established but
   * unanswered).
   *
   * The `ANDROID_SERIAL` prescription is attached only when adb's output is the ambiguous-device complaint
   * ([isAdbAmbiguousDeviceError]), so no remedy is printed for a cause that is not there. Every other
   * failure gets adb's own text and nothing invented on top.
   */
  fun adbForwardFailed(localPort: Int, devicePort: Int, serial: String, exit: Int, adbOutput: String): String {
    val said = adbOutput.replace('\n', ' ').trim().take(200)
    // The quoted command is [adbForwardCommand], the same renderer [forwardPortIfNeeded] spawns its argv
    // from, so the reported command is the one that failed.
    val base = "hotReload: `${adbForwardCommand(serial, localPort, devicePort)}` failed (exit $exit)" +
      if (said.isEmpty()) "" else " — adb said: $said"
    return if (isAdbAmbiguousDeviceError(adbOutput)) {
      "$base. More than one device is attached and none was named: set " +
        "`ANDROID_SERIAL=<serial>` (see `adb devices`) for this build, or detach the others."
    } else {
      "$base. The push below will fail unless the forward already exists."
    }
  }

  /**
   * The connection was accepted, then closed without a reply (app not running, mid-restart, or crashed).
   * Same platform split as [connectFailure]: `adb logcat` is Android-only, so the desktop leg is pointed at
   * the app's console.
   */
  fun connectionClosed(host: String, localPort: Int, devicePort: Int, useAdb: Boolean): String = if (useAdb) {
    // Both ports: the local one is this machine's end of the forward, the device one is what a user
    // checks on the device (`files/hotswan_v2_port`).
    "hotReload: connected to $host:$localPort (forwarded to device port $devicePort) but the app closed " +
      "the connection without replying — is the app actually running (not mid-restart / crashed)? " +
      "Check `adb logcat | grep HotSwanV2`."
  } else {
    "hotReload: connected to $host:$localPort but the desktop app closed the connection without replying — " +
      "is it actually running (not mid-restart / crashed)? Check the app's console for `HotSwanV2`."
  }

  /**
   * The recovery: the first endpoint belonged to another app, so the push moved.
   *
   * Not a failure or a warning (the reload proceeds), but never silent: it also tells the user that two
   * HotSwan apps are contending for the port range, which is worth knowing before it turns into a stale
   * port-file refusal.
   */
  fun reTargeted(wrongApp: String?, rightApp: String?, fromPort: Int, toPort: Int): String =
    "hotReload: re-targeted — port $fromPort is answered by `${wrongApp ?: "another app"}`, not by " +
      "this build's app; re-resolved to port $toPort, which identifies as `${rightApp ?: "the expected app"}`. " +
      "Nothing was sent to the wrong app."

  /**
   * The refusal: this port belongs to a different app, so nothing was sent.
   *
   * A failure, not a warning. Without the gate, the foreign app would accept the classes, register them in
   * its own `ClassTable`, recompose and answer `applied`: a green log, an unchanged screen, and an unrelated
   * app running someone else's bytecode. A non-fatal marker would let the IDE paint the save green.
   *
   * The text names the four facts the user needs, none guessable from the others: who answered, who was
   * expected, where the pusher was pointed, and (when the task has an `applicationId`) which app it was
   * addressing. `adb run-as ... cat` is quoted so the user can check the port file; a stale one (it
   * survives force-stops, crashes and OOM kills; only a clean `HotSwanV2Server.stop()` deletes it) is the
   * second way a push lands here, and the one the applicationId wiring cannot prevent.
   */
  fun wrongApp(
    reported: String,
    expected: Collection<String>,
    host: String,
    port: Int,
    addressedAppId: String?,
    // "Not what this task targets", never "not what this build produces": since
    // [authorisedApplicationIds] narrows an application module's expectation to its own id, the refused
    // peer is often a sibling app the same build produces.
  ): String = "hotReload: wrong-app — REFUSED to deliver: $host:$port is answered by `$reported`, " +
    "which is not what this task targets (it pushes ${expected.sorted().joinToString(", ")}). " +
    "Nothing was sent, so no app was modified" +
    (if (!addressedAppId.isNullOrBlank()) " (this task addresses `$addressedAppId`)" else "") +
    ". Either another HotSwan app holds that port — including a SIBLING application module of this " +
    "same build — or `$reported` took a port that " +
    "`files/hotswan_v2_port` still names for the app you are editing — that file outlives a " +
    "force-stopped/crashed process. Launch the app you are editing and retry; confirm with " +
    "`adb shell run-as <applicationId> cat files/hotswan_v2_port`."

  /**
   * The app was built with a different HotSwan version, so nothing was sent. [appVersion] is `""` for a
   * runtime older than the version report; [app] is null where the runtime names none (desktop).
   * [devicePort] is the port the app listens on, which is what a user can check (on Android, not the
   * forward's host end). The last sentence covers the two cases a fresh run cannot clear: another HotSwan
   * app on that port, or a build that pins the runtime.
   */
  fun versionMismatch(
    appVersion: String,
    pusherVersion: String,
    app: String?,
    host: String,
    devicePort: Int,
    useAdb: Boolean,
  ): String {
    val built = if (appVersion.isEmpty()) "a HotSwan older than this one (it reports no version)" else "HotSwan $appVersion"
    val where = if (useAdb) "device port $devicePort" else "$host:$devicePort"
    val who = if (app.isNullOrBlank()) "The app ${if (useAdb) "on" else "at"} $where" else "`$app` ($where)"
    val run = if (useAdb) {
      "Run the app once (from the IDE, or install it with `./gradlew <app module>:install<Variant>` and start it)"
    } else {
      "Start the desktop app again from this build"
    }
    val runtime = if (useAdb) "`interpreter-runtime`" else "`interpreter-runtime-core`"
    return "hotReload: version-mismatch: REFUSED to deliver. $who was built with $built, and this build compiles " +
      "with HotSwan $pusherVersion. Classes one HotSwan compiled cannot be applied to an app another one built, so " +
      "nothing was sent and the app was not modified. $run so it is built with HotSwan $pusherVersion, then save " +
      "again. If it was just started and still reports ${appVersion.ifEmpty { "no version" }}, either another " +
      "HotSwan app answers on that port, or the build pins HotSwan's $runtime to that version: set it to " +
      "$pusherVersion."
  }

  /**
   * The gate had nothing to judge with, and the peer had named itself.
   *
   * [mismatchedAppIdentity] delivers on an empty expectation, which is correct: a build without an Android
   * application module (the desktop leg, a library-only build) has nothing to authorize against. But two
   * different states lead to an empty expectation:
   *
   *  - there is no application module in the build: expected, and silent here, because the peer does not
   *    name itself either;
   *  - there is one, and the wiring failed to reach the task: a bug that would otherwise be invisible.
   *
   * A peer that reports `Messages.Heartbeat.packageName` is attached to an Android app, so an empty
   * expectation facing a named peer means the pusher could not check something it should have. A notice,
   * not a refusal (refusing would break every legitimate empty case), logged at `quiet` so `-q` cannot drop
   * it, because it changes what a green result means.
   */
  fun unauthorised(reported: String, host: String, port: Int): String =
    "hotReload: unauthorised — delivered to `$reported` at $host:$port WITHOUT checking it: this " +
      "build contributed no applicationId, so the wrong-app gate had nothing to compare against. " +
      "That is expected for a desktop or library-only build. If you ARE building an Android " +
      "application module, this is a HotSwan wiring bug — the push just went to whichever app " +
      "answered that port. Report it with this line."

  /**
   * The transport was never proven, so the push is refused. The conditions and why each is needed are on
   * [shouldRefuseAsUnroutable]; together they mean this machine could neither establish nor discover where
   * the push is going while something listens on the port it would use.
   */
  fun unroutable(localPort: Int, devicePort: Int, host: String, appId: String?, adbOutput: String): String {
    val said = adbOutput.replace('\n', ' ').trim().take(200)
    return "hotReload: unroutable — REFUSED to deliver: `adb forward tcp:$localPort tcp:$devicePort` " +
      "failed" + (if (said.isEmpty()) "" else " ($said)") + " AND the device port could not be " +
      "discovered" + (if (appId.isNullOrBlank()) "" else " for `$appId`") + ", so the push fell back " +
      "to the default port $devicePort. Anything answering $host:$localPort right now is a leftover " +
      "forward belonging to some OTHER app, and delivering there would apply this build's classes to " +
      "it. Nothing was sent. Fix the forward first: with more than one device attached, set " +
      "`ANDROID_SERIAL=<serial>` (see `adb devices`); otherwise reconnect the device and confirm " +
      "`adb devices` lists exactly one."
  }
}

/**
 * `hotReload<Variant>`: pushes the interpreter-side bytecode to a running HotSwan app over its socket.
 * The IDE plugin invokes it on save; it can also run standalone
 * (`./gradlew :feature:home:assembleDebug :feature:home:hotReloadDebug`).
 *
 * Pipeline position: depends on `extract<V>InterpClasses` (the extractor output under
 * `build/hotswan-v2/interp/<variant>/`, renamed from `Foo_INTERP` to `Foo`) and
 * `rewrite<V>SuspendLambdaShims` (`build/hotswan-v2/interp-coroutine/<variant>/`, the coroutine
 * implementation originals): the same bytecode `PackageInterpAssetsTask` bundles into the APK and
 * `HotSwanRoot.installInterpreterBaseline()` registers at launch. A push re-registers the recompiled
 * versions of those classes in the live `ClassTable`.
 *
 * Wire side: builds an `InterpreterReloadRequest` (protocol frame `0x11`) by hand, not because `:protocol`
 * is unavailable (the frame ids above come from it) but because the frame is length-prefixed and too big to
 * materialize; see [writeReloadRequestFrame]. Reads each class's `@FunctionKeyMeta.key` via ASM so changed
 * composable group keys can ride along as `changedGroupKeys`, and sends to `host:port`. `buildId` defaults
 * to the constant `hotswan-gradle-dev`: the server's cache-coherence guard only reacts to a change of
 * build id within one app process, and a fresh process resets it, so a constant id suits repeated pushes
 * (override with `-PhotswanBuildId=...`).
 */
@DisableCachingByDefault(because = "Pushes classes to a running app over a socket; the result lives in the app process, not in a build output")
public abstract class HotReloadTask : DefaultTask() {

  /**
   * The interpreter-side `.class` dirs to push, in order: `build/hotswan-v2/interp/<variant>/` (the
   * extractor's renamed `_INTERP` siblings), then `build/hotswan-v2/interp-coroutine/<variant>/` (the
   * coroutine shim's originals). Either may be empty or absent; the task walks whatever `.class` files
   * exist. The producing tasks are wired as dependencies so they always run first.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val classDirs: ConfigurableFileCollection

  /**
   * The extractor's cross-build `restart-required.txt` marker (in `extract<V>InterpClasses`'s
   * `outputDir`). When present, [push] stops before the socket push and throws the usual
   * `RESTART_REQUIRED` GradleException, which the IDE plugin matches (`server replied RESTART_REQUIRED`)
   * to restart the process. `@Internal` because the marker is absent on every normal reload, which
   * `@InputFile` would reject; the producing task is already a dependency, and `push()` checks absence
   * via `orNull` + `isFile`. (Gradle 9 rejects `@Internal` together with `@Optional`.)
   */
  @get:Internal
  public abstract val restartMarkerFile: RegularFileProperty

  /**
   * The propagated modules' `interp-crossmodule/<comp>/` mirror dirs this push aggregates (the same dirs
   * contributing to [classDirs], captured at configuration time). Each may contain a
   * `.emitted-fingerprint.pending` sidecar staged by that module's `extract<V>InterpClasses`. Only after
   * the server replies `ok`/`partial` does [push] promote each pending sidecar into its committed
   * `emitted-fingerprint/<comp>.txt` (the path is in the sidecar header). If the push fails or needs a
   * restart, nothing is promoted, so the next build's `EmittedClassFingerprint.changedSince(committed, ...)`
   * still reports the undelivered change and re-delivers it.
   *
   * `@Internal`: recreated every build by tasks this one already depends on, and only used as post-push
   * side-state, not a cacheable input.
   */
  @get:Internal
  public abstract val crossModuleFingerprintDirs: ConfigurableFileCollection

  /**
   * This module's own `build/hotswan-v2/interp-crossmodule/<comp>/` mirror
   * ([BytecodeExtractorTask.crossModuleChangedOutputDir] for this compilation), whose
   * `.emitted-fingerprint.pending` sidecar header names this module's committed
   * `emitted-fingerprint/<comp>.txt`.
   *
   * Distinct from [crossModuleFingerprintDirs] (other modules' mirrors, whose classes also ship via
   * [classDirs]): this module's classes ship via the full `interp/`, `interp-coroutine/` and verbatim dirs
   * in [classDirs]. [push] reads this dir's committed fingerprint and drops the classes already delivered
   * and promoted (current bytes equal the committed hash), so a small edit does not re-push the whole
   * module. Same fail-safe contract as [staleDeliveredClassFilesIn]: an empty, absent or unreadable record
   * drops nothing; new, changed and unconfirmed classes are kept. Advanced by [promotePendingFingerprints]
   * only after a confirmed `ok`/`partial` push.
   *
   * `@Internal`: recreated every build and only used as post-push side-state.
   */
  @get:Internal
  public abstract val appOwnFingerprintDir: DirectoryProperty

  /** Device-reachable host the `HotSwanV2Server` listens on (typically via `adb forward`). */
  @get:Input
  public abstract val host: Property<String>

  /** `HotSwanV2Server` port. Default 8601 ([com.skydoves.compose.hotswan.protocol.Protocol.DEFAULT_INTERPRETER_PORT]). */
  @get:Input
  public abstract val port: Property<Int>

  /**
   * Whether to bridge [host]`:`[port] to a device via `adb` (Android: `adb forward` and `run-as` port
   * discovery). Default `true`. The JVM desktop leg sets it to `false`: `HotSwanV2Server` runs in-process
   * on `127.0.0.1`, so the push connects directly and must not spawn `adb`, which a desktop-only machine
   * may not even have.
   */
  @get:Input
  @get:Optional
  public abstract val useAdbForwarding: Property<Boolean>

  /**
   * Installed applicationId (including flavor and build-type suffixes, e.g. `com.example.app.demo.debug`)
   * of the app this task reloads, wired from AGP's `ApplicationVariant.applicationId`. Optional. When
   * present (and [host] is loopback with [port] at the 8601 default), [push] reads the device's
   * `files/hotswan_v2_port` via `adb run-as <applicationId>` to discover the server's real port, so a second
   * HotSwan app (which port-scanned to 8602 or 8603 because another app holds 8601) is reloaded instead of
   * the wrong app's server. Absent: keep [port].
   */
  @get:Input
  @get:Optional
  public abstract val applicationId: Property<String>

  /**
   * Every `applicationId` this build produces: the set a push may land in. Distinct from [applicationId],
   * and both are needed:
   *
   *  - [applicationId] is addressing: the one app whose `files/hotswan_v2_port` this task reads. A library
   *    module has no application variant of its own.
   *  - this is authorization: every application module in the build. A library module is shared by all of
   *    them and cannot know which one is running, so the check is set membership, never equality.
   *
   * [push] compares it with the app's self-reported `Messages.Heartbeat.packageName` and refuses on a
   * proven mismatch. Empty makes the gate inert (see [mismatchedAppIdentity]): a build without an Android
   * application module has nothing to authorize against.
   *
   * Wired from the files the application modules' writer tasks produce ([wireExpectedApplicationIds]), read when
   * the push runs, so the value is correct whichever module is configured first, and only plain `String`s reach
   * the configuration cache.
   *
   * `@Internal`, not `@Input`: it changes no byte this task produces (it only decides whether the push may
   * leave the machine), and an `@Input` would make Gradle resolve AGP's `ApplicationVariant.applicationId`
   * provider while building the execution plan.
   */
  @get:Internal
  public abstract val expectedApplicationIds: SetProperty<String>

  /**
   * `InterpreterReloadRequest.buildId`, the cache-coherence key. A constant is correct (see the class
   * KDoc): the server only latches RESTART_REQUIRED on a build id change within one live process, and
   * `adb install -r` starts a fresh process with no last build id. Override per project with
   * `-PhotswanBuildId=...` if two apps share the same forwarded port.
   */
  @get:Input
  public abstract val buildId: Property<String>

  /**
   * `InterpreterReloadRequest.compilerPluginVersion`: this HotSwan version (by convention the plugin's own).
   * The push refuses an app reporting a different version, and the app refuses a push stating one.
   */
  @get:Input
  public abstract val compilerPluginVersion: Property<String>

  /** Socket read timeout in ms when waiting for the `0x12` response. */
  @get:Input
  @get:Optional
  public abstract val readTimeoutMs: Property<Int>

  /**
   * `changedGroupKeys` policy. `"none"` (default) sends no group keys, so the server's recompose is purely
   * `forceRecomposeScopes + invalidateAll`: every scope re-runs the new body while `remember`,
   * `rememberSaveable`, navigation back stack and scroll state are preserved. `"auto"` sends the
   * `@FunctionKeyMeta` keys of every pushed composable, so the server also re-creates those groups with
   * `invalidateGroupsWithKey` (resetting their `remember`), for structural edits where adding or removing a
   * composable call shifts sibling group keys. Or a comma-separated list of explicit int keys. Set via
   * `-PhotswanGroupKeys=auto|<k1,k2,...>`.
   */
  @get:Input
  @get:Optional
  public abstract val groupKeys: Property<String>

  /**
   * Android modules this build's propagation skipped because Gradle configured them before the module HotSwan is
   * applied to (`InterpreterCompilerGradlePlugin.lateAndroidTargetsWarning`), as `path (reason)`. A reload with
   * nothing to push names them ([LateModulesNote]): an edit there compiles but never reaches the
   * app, and the configuration-time warning is not on screen when the IDE runs this task with `-q` or from the
   * configuration cache.
   */
  @get:Input
  public abstract val lateAndroidModules: ListProperty<String>

  /**
   * Why the build's other modules cannot reach this reload, when HotSwan could not hand itself to them: under isolated
   * projects without the settings plugin ([LateModulesNote.isolatedProjects]). Carried on the same `no-classes` lines
   * as [lateAndroidModules], for the same reason: the configuration-time warning is not on screen under `-q`.
   */
  @get:Input
  public abstract val handOffNote: Property<String>

  private fun lateModulesNote(): String =
    LateModulesNote.of(lateAndroidModules.getOrElse(emptyList())) + handOffNote.getOrElse("")

  /**
   * The daemon-lifetime [HotReloadSessionCache] (port and `adb forward` memo), injected via
   * `@ServiceReference` so Gradle tracks the service dependency (configuration-cache safe). The matching
   * `registerIfAbsent` is in [init], so every `hotReload<V>` task wires itself.
   */
  @get:ServiceReference(SESSION_CACHE_SERVICE_NAME)
  public abstract val sessionCache: Property<HotReloadSessionCache>

  /**
   * The per-invocation reload-receipt accumulator, wired like [sessionCache]. See
   * [HotReloadReceiptRecorder] for why a `BuildService`, not a file on disk, identifies "this Gradle
   * invocation".
   */
  @get:ServiceReference(ReloadReceiptWriterContract.RECORDER_SERVICE_NAME)
  public abstract val receiptRecorder: Property<HotReloadReceiptRecorder>

  /**
   * Injected so [init] can register [receiptRecorder] as a task-completion listener: the only way this
   * build learns that a task other than a reload leg failed (an iOS Kotlin/Native link, an extractor, a
   * compile). Under the IDE's `--continue` multi-leg reload, that is the difference between an honest
   * fallback and a receipt reporting green for a failed build. See [receiptLegsToPublish].
   */
  @get:Inject
  public abstract val buildEventsListenerRegistry: BuildEventsListenerRegistry

  init {
    // Always a fresh push: the "output" is the live app's ClassTable, not a file.
    outputs.upToDateWhen { false }
    group = "hotswan v2"
    description =
      "Pushes build/hotswan-v2/interp{,-coroutine}/<variant>/*.class to a running v2-enabled app (HotSwanV2Server)."
    // Register the daemon-lifetime reload cache (idempotent) and bind it to the `@ServiceReference`
    // property. `registerIfAbsent` is a no-op after the first task, so every `hotReload<V>` task shares one
    // instance. `project.gradle` is only used at configuration time here.
    @Suppress("LeakingThis")
    sessionCache.convention(
      project.gradle.sharedServices.registerIfAbsent(
        SESSION_CACHE_SERVICE_NAME,
        HotReloadSessionCache::class.java,
      ),
    )
    // The reload receipt, registered the same way. `rootDir` is the root project's directory because the IDE
    // resolves `build/hotswan/reload-receipt.json` against it (`readReloadReceipt(File(basePath), ...)`);
    // every task computes the same value, so which one wins `registerIfAbsent` does not matter.
    //
    // `onTaskCompletion` must get the registration's own provider, never `receiptRecorder`. The
    // `@ServiceReference` property is a different provider object that Gradle refuses to serialize
    // (`Unsupported provider is registered as a task completion listener in
    // 'org.gradle.build.event.BuildEventsListenerRegistry'`), a configuration-cache problem that fails the
    // reload under the default `org.gradle.configuration-cache.problems=fail`. `assembleDebug` never realizes
    // a `hotReload<V>` task, so builds alone would not reveal it. `HotReloadIosTask` does the same.
    @Suppress("LeakingThis")
    val recorder = project.gradle.sharedServices.registerIfAbsent(
      ReloadReceiptWriterContract.RECORDER_SERVICE_NAME,
      HotReloadReceiptRecorder::class.java,
    ) { spec -> spec.parameters.rootDir.set(project.rootDir) }
    receiptRecorder.convention(recorder)
    buildEventsListenerRegistry.onTaskCompletion(recorder)
  }

  @TaskAction
  internal fun push() {
    // The capability handshake; keep this first. The IDE treats "exit 0 but no `hotReload:` outcome marker"
    // as a failure only after seeing this line (see [HotReloadMarkers.CAPABILITY]), so it must precede every
    // exit from this action (the `RESTART_REQUIRED` throw below, both `no-classes` returns, the socket
    // failure throws); otherwise the IDE could not tell an older plugin from a newer one that bailed early.
    // `HotReloadMarkerContractTest` fails if a `return`/`throw` is ever inserted above it.
    logger.quiet(HotReloadMarkers.CAPABILITY)
    // The machine-readable twin of the markers below: the receipt carries the same outcome as typed fields.
    // The draft is filled in at each terminal decision and handed over from `finally`, so a leg that throws
    // still lands in the receipt (as `FAILED`, with the reason), and a `--continue` multi-leg reload can
    // report "one leg applied, another failed because ..." instead of only its green half.
    //
    // The leg comes from `useAdbForwarding`, the same discriminator [HotReloadMarkers.legTag] uses, so the
    // receipt and the text can never disagree about the leg.
    val receipt = ReloadReceiptLegDraft(
      leg = if (useAdbForwarding.getOrElse(true)) ReceiptLegKind.ANDROID else ReceiptLegKind.DESKTOP,
      taskPath = path,
    )
    // The stage clock ([ReloadStageMarks]), started right after the capability handshake (which must stay
    // the first statement). `startedAtUnixMs` is wall-clock time because a reader recovers "everything Gradle
    // did before this task" by subtracting it from its own launch stamp; `startedNanos` is monotonic and
    // measures the action itself.
    val marks = ReloadStageMarks()
    val startedAtUnixMs = System.currentTimeMillis()
    val startedNanos = System.nanoTime()
    try {
      pushLeg(receipt, marks)
    } catch (failure: Throwable) {
      receipt.failedWith(failure)
      throw failure
    } finally {
      // In `finally`, so the numbers exist for every outcome: applied, the benign `no-classes` return, and a
      // leg that threw. Slow and failed reloads are the ones worth a stage line.
      //
      // The shape below is [completeReloadLeg]'s (see its KDoc): the recorder call may never be skipped, and
      // both instrument halves are wrapped so nothing added here can lose the receipt or replace the user's
      // real failure with a diagnostic's.
      completeReloadLeg(
        diagnose = {
          receipt.stages = androidStageSegments(
            marks.legStages(
              startedAtUnixMs = startedAtUnixMs,
              taskNanos = System.nanoTime() - startedNanos,
              upstream = androidUpstreamSplit(
                receiptRecorder.get().taskWallsSnapshot(),
                thisTaskPath = path,
                thisTaskStartedAtUnixMs = startedAtUnixMs,
              ),
            ),
          )
        },
        record = { receiptRecorder.get().record(receipt.build()) },
        emit = {
          receipt.stages?.let {
            logger.quiet(reloadStageTimingHead(useAdbForwarding.getOrElse(true)) + it)
          }
        },
      )
    }
  }

  /**
   * The reload itself. Split out of [push] so the receipt draft can be completed in a `finally`; [push]
   * stays the `@TaskAction` whose first statement is the capability handshake.
   */
  @Suppress("LongMethod", "CyclomaticComplexMethod")
  private fun pushLeg(receipt: ReloadReceiptLegDraft, marks: ReloadStageMarks) {
    // Incompatible class change gate. The extractor (which ran just before) writes this marker iff an
    // existing instrumented class's original superclass changed or an interface was added or removed across
    // builds; an in-process swap would corrupt the vtable or field layout or throw ClassCastException. Stop
    // before the socket push and throw the exact `RESTART_REQUIRED` text the IDE plugin parses. A new class,
    // a first build, or a body/structural/clinit edit writes no marker and reloads normally.
    val marker = restartMarkerFile.orNull?.asFile
    if (marker != null && marker.isFile) {
      val reason = ShapeFingerprint.parseMarkerReason(marker.readText())
        ?: "incompatible class change (superclass/interface of an existing instrumented class changed)"
      // The receipt carries the restart bit but never acts on it: the reader answers a `RESTART_REQUIRED` leg
      // with `null` ("fall back to the text"), because deciding which leg demanded the restart drives a
      // destructive `adb` force-stop the text path already owns.
      receipt.outcome = ReceiptLegOutcome.RESTART_REQUIRED
      receipt.failure = reason
      throw GradleException(
        "hotReload: server replied RESTART_REQUIRED — relaunch the app (an " +
          "incompatible class change was detected at build time). reason: $reason",
      )
    }

    marks.enter(ReloadStage.COLLECT)
    val allClassFilesUnfiltered = classDirs.files
      .filter { it.exists() }
      .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.toList() }
    marks.close()
    if (allClassFilesUnfiltered.isEmpty()) {
      // Nothing was gathered at all: the same benign outcome as the post-filter return below, checked before
      // the transport block so a leg without rewritten classes costs no `adb` spawn and no socket.
      receipt.outcome = ReceiptLegOutcome.NO_CLASSES
      logger.quiet(HotReloadMarkers.noClasses(classDirs.files.joinToString { it.path }) + lateModulesNote())
      return
    }

    // Resolve the transport before deciding what to drop. The already-delivered filters below may only be
    // trusted about the process being talked to, and only the app knows which process that is, so port
    // discovery and `adb forward` happen here and a heartbeat probe on the resolved endpoint answers "who
    // is this?" before any class is dropped. With the per-daemon [HotReloadSessionCache] the steady-state
    // cost is no extra `adb` spawn, and the probe is one loopback TCP round-trip.
    marks.enter(ReloadStage.ROUTE)
    val h = host.get()
    val configuredPort = port.get()
    val isLoopback = h == "127.0.0.1" || h == "localhost"
    val cache = sessionCache.get()
    val serial = System.getenv("ANDROID_SERIAL").orEmpty()
    val appIdKey = applicationId.orNull.orEmpty()
    val useAdb = useAdbForwarding.getOrElse(true)
    val discoveryActive = useAdb && isLoopback && configuredPort == HOTSWAN_PORT_SCAN_START
    val resolution = resolveDevicePortCached(cache, appIdKey, serial, configuredPort, discoveryActive)
    val resolvedPort = resolution.port
    val forward = forwardPortIfNeeded(cache, useAdb, isLoopback, serial, resolvedPort)
    // The refusal that needs no identity from anybody. Checked before the probe, so it costs nothing on a
    // healthy push and cannot be confused with a wrong-app verdict. All three conditions are required, and
    // each keeps a legitimate case working (see `HotReloadMarkers.unroutable`). Together they describe a
    // machine that could neither establish nor discover where the push is going while something listens on
    // the host end it would use (for example two devices, no `ANDROID_SERIAL`, and a leftover foreign
    // forward on 8640).
    //
    // The only routing refusal that works against a peer whose runtime predates
    // `Messages.Heartbeat.packageName` (such a peer names nobody, so the identity gate is inert against it;
    // the version gate refuses it too, but for its age, not its destination).
    if (shouldRefuseAsUnroutable(discoveryActive, resolution.fellBack, forward.established)) {
      throw GradleException(
        HotReloadMarkers.unroutable(
          localPort = androidLocalForwardPort(resolvedPort),
          devicePort = resolvedPort,
          host = h,
          appId = applicationId.orNull,
          adbOutput = forward.adbOutput,
        ),
      )
    }
    // The app's identity for this push. A `null` field means "could not be proven" (unreachable app, an older
    // runtime, a garbled reply): the filters then drop nothing and the identity gate refuses nothing. Never
    // throws: a failed probe must only make the push more inclusive.
    val probed = probeAppIdentity(h, hostPortFor(useAdb, isLoopback, resolvedPort), readTimeoutMs.getOrElse(60_000))
    // A silent app is told so before any payload leaves. The heartbeat connected and was never answered
    // (Android's cached-app freezer, a locked screen, a paused debugger). Pushing anyway would write megabytes
    // into a socket nobody reads (socket writes have no timeout) and fail minutes later, and endpoint
    // recovery would only ask the same silent app again.
    if (probed.unresponsive) {
      cache.invalidate(appIdKey, serial, resolvedPort)
      throw GradleException(
        HotReloadMarkers.appUnresponsive(
          host = h,
          localPort = hostPortFor(useAdb, isLoopback, resolvedPort),
          devicePort = resolvedPort,
          serial = serial,
          useAdb = useAdb,
          waitedMs = minOf(readTimeoutMs.getOrElse(60_000), PROBE_READ_TIMEOUT_CAP_MS),
        ),
      )
    }
    // Recover the right endpoint before considering a refusal. Reached when the app answering the resolved
    // port is not provably one of this build's apps: provably foreign, or (see [shouldRecoverEndpoint])
    // unwilling to say, as an older runtime always is. A push whose peer identifies correctly never gets
    // here, so the common push pays nothing.
    //
    // Needed even though library tasks get an `applicationId`: that only works when the build has one
    // application module. With two, a shared library cannot be addressed up front, so each candidate app is
    // asked for its own port and the one that then identifies as that candidate is kept.
    //
    // Authorization and recovery must ask the same question, or a sibling app rejected by the gate could be
    // what recovery accepts, so it is computed once for both.
    val authorisedIds = authorisedApplicationIds(applicationId.orNull, expectedApplicationIds.get())
    val recovered = if (shouldRecoverEndpoint(discoveryActive, authorisedIds, probed.packageName)) {
      // The serial must be bound: recovery spawns `adb shell run-as <candidate> cat files/hotswan_v2_port` per
      // application module, and a bare `adb` with two devices attached exits 1, which would look like "no
      // candidate matched" and end in a wrong-app refusal for an adb problem.
      recoverEndpointByIdentity(
        host = h,
        rejectedPort = resolvedPort,
        candidates = authorisedIds,
        readTimeoutMs = readTimeoutMs.getOrElse(60_000),
        discoverPort = { candidate -> discoverDevicePort(candidate, serial) },
        // The candidate port must be forwarded before it is probed, or the heartbeat cannot reach the device
        // and every candidate reports no identity.
        prepareEndpoint = { candidatePort ->
          forwardPortIfNeeded(cache, useAdb, isLoopback, serial, candidatePort)
        },
        // ...and probed at the end this machine can open, which is not the device's.
        hostPortOf = { candidatePort -> hostPortFor(useAdb, isLoopback, candidatePort) },
      )
    } else {
      null
    }
    val p = recovered?.first ?: resolvedPort
    // The host endpoint, decided once. [p] is the device port; on the Android leg the socket this machine can
    // open is the isolated `adb forward` host end ([androidLocalForwardPort], 8640+), and on desktop the two
    // are the same. Every remaining connect and every remedy naming a port reads this value. Deriving it
    // separately per call site would let one connect (for example the render confirmation) dial a host port
    // nothing listens on, or ask an iOS simulator holding host 8601 for its render confirmation.
    val hostPort = hostPortFor(useAdb, isLoopback, p)
    val identity = recovered?.second ?: probed
    if (recovered != null) {
      forwardPortIfNeeded(cache, useAdb, isLoopback, serial, p)
      // Cache the endpoint that proved itself, so the rest of this daemon session goes straight there and the
      // wrong port cannot be served from the cache on the next push.
      cache.putPort(appIdKey, serial, p)
      logger.quiet(HotReloadMarkers.reTargeted(probed.packageName, identity.packageName, resolvedPort, p))
    }
    // The wrong-app gate: nothing below this point can reach a foreign app.
    //
    // A port is not an identity, and two ordinary mechanisms open the gap (see [expectedApplicationIds]): a
    // library-module task without an `applicationId` targets the 8601 default, and `files/hotswan_v2_port`
    // outlives the process that wrote it. This is the first point where the app has said who it is, and it is
    // still before the payload is built and written, so a refusal delivers nothing, promotes no fingerprint,
    // and leaves the already-delivered record untouched.
    val expectedIds = authorisedIds
    // Say when the gate had nothing to judge with. Refuses nothing and changes no exit code, so every
    // legitimate empty case (the desktop leg, a library-only build) behaves as before. It separates "no
    // application module" from "the wiring never reached this task", which would otherwise print the same.
    // Gated on the peer naming itself: a runtime that reports `packageName` is an Android app, so an empty
    // expectation facing one means a check that should have run did not.
    if (expectedIds.isEmpty()) {
      identity.packageName?.takeIf { it.isNotBlank() }?.let { named ->
        logger.quiet(HotReloadMarkers.unauthorised(named, h, p))
      }
    }
    mismatchedAppIdentity(expectedIds, identity.packageName)?.let { wrongApp ->
      // Self-heal, as the connect-failure handlers do: the resolved port is cached per daemon, so without
      // this every later push would reuse the same wrong endpoint and the refusal would stick for the
      // daemon's lifetime, even after the user launches the right app.
      cache.invalidate(appIdKey, serial, p)
      throw GradleException(
        HotReloadMarkers.wrongApp(wrongApp, expectedIds, h, p, applicationId.orNull),
      )
    }
    // The right app, built by a different HotSwan version: the push would not apply correctly, and an app too
    // old to report its version cannot refuse it itself. Compared against the version this push states on
    // the wire, which the app checks in the other direction.
    if (hotswanVersionGuard()) {
      mismatchedHotswanVersion(compilerPluginVersion.get(), identity)?.let { appVersion ->
        throw GradleException(
          HotReloadMarkers.versionMismatch(appVersion, compilerPluginVersion.get(), identity.packageName, h, p, useAdb),
        )
      }
    }
    val deviceSessionId = identity.sessionId
    if (deviceSessionId == null) {
      logger.info(
        "hotReload: could not read the app's session id from {}:{} — the already-delivered filters " +
          "will drop nothing this push (the app did not answer the heartbeat). " +
          "This is the fail-safe direction: a bigger push, never a silently withheld edit.",
        h,
        p,
      )
    }

    // Cross-module stale-mirror filter. The cross-module mirror dirs ([crossModuleFingerprintDirs], the same
    // dirs `classDirs` pulls from) keep a module's already-delivered `.class` files between its extracts
    // (their committed fingerprint only advances after a confirmed push). Editing an unrelated module would
    // re-push those byte-identical classes, flagged `staticInitChanged` on first push, triggering a whole-tree
    // recompose. Drop the cross-module classes whose current bytes are already in their committed fingerprint;
    // unconfirmed and genuine edits keep their new hash and still push. App-own dirs (extract output, shim
    // originals, verbatim extras) are not in [crossModuleFingerprintDirs]; they are filtered next.
    marks.enter(ReloadStage.THIN)
    val gatheredUnnamed = appOwnGatheredUnnamed()
    val staleCrossModulePaths = crossModuleFingerprintDirs.files
      .filter { it.isDirectory }
      .flatMapTo(HashSet()) { staleDeliveredClassFilesIn(it, deviceSessionId) }
    val allClassFiles = if (staleCrossModulePaths.isEmpty()) {
      allClassFilesUnfiltered
    } else {
      allClassFilesUnfiltered.filterNot { it.absolutePath in staleCrossModulePaths }.also { kept ->
        logger.info(
          "hotReload: dropped {} stale already-delivered cross-module class(es) " +
            "(committed-fingerprint match) — pushing {}/{}",
          allClassFilesUnfiltered.size - kept.size,
          kept.size,
          allClassFilesUnfiltered.size,
        )
      }
    }
    // App-own changed-class diff. The app module's own interp output (`interp/` siblings,
    // `interp-coroutine/` originals, verbatim extras in [classDirs]) would otherwise ship in full on every
    // edit. Drop the app-own classes whose current bytes are already in this module's committed emitted
    // fingerprint (advanced only after a confirmed push). An empty or unreadable record drops nothing; new,
    // changed and unconfirmed classes are kept. See [staleDeliveredAppOwnClassFilesIn].
    // The same pass caches `File -> (bytes, internalName)` for the surviving candidates, so the Base64
    // encode loop below reads and parses each surviving `.class` once.
    val appOwnFilter = staleDeliveredAppOwnWithSurvivorBytes(
      appOwnFingerprintDir.orNull?.asFile,
      allClassFiles,
      deviceSessionId,
    )
    val staleAppOwnPaths = appOwnFilter.stalePaths
    val survivorBytesCache = appOwnFilter.survivorBytes
    val h1Thinned = if (staleAppOwnPaths.isEmpty()) {
      allClassFiles
    } else {
      allClassFiles.filterNot { it.absolutePath in staleAppOwnPaths }.also { kept ->
        logger.info(
          "hotReload: dropped {} already-delivered app-own class(es) " +
            "(committed-fingerprint match) — pushing {}/{}",
          allClassFiles.size - kept.size,
          kept.size,
          allClassFiles.size,
        )
      }
    }
    // Third thinning step: what this app process has already refused.
    //
    // The two filters above drop what the app holds. A refused class's committed fingerprint is never
    // promoted, so it would return in every gather, be delivered and be refused again: a warning on every
    // save for classes the user did not write and cannot fix (`$$serializer`s, a `BroadcastReceiver`, DI
    // contributions). Worse, once everything the user edited had been thinned, that refused set would be the
    // only thing left in the push, the app would apply nothing, and the pusher would say `nothing-applied`.
    //
    // Keyed by bytes and app process, so the states stay distinguishable:
    //   - nothing changed and everything is accounted for: the gather empties, `no-classes`;
    //   - an unrelated permanent refusal: silent after the push that first reported it;
    //   - the user's own edit refused: its bytes changed, so the memo re-arms that class and stops returning
    //     it here; it is delivered, refused and reported on every save, even after the user edits something
    //     else;
    //   - a memo hit whose `EnclosingMethod` owner is in this push is kept, because it may be a lambda a
    //     decline withheld, which must travel when its owner applies.
    // See [thinAlreadyRefusedClassFiles] and [HotReloadSessionCache.recordPushOutcome].
    val pushRoots = classDirs.files
    val refusalThinning = thinAlreadyRefusedClassFiles(
      candidates = h1Thinned,
      // Keyed on the probed session and the guard placement; see [refusalMemoSessionKey].
      refused = cache.refusedFingerprints(appIdKey, serial, refusalMemoSessionKey(deviceSessionId)),
      pushRoots = pushRoots,
      survivorBytes = survivorBytesCache,
    )
    val alreadyRefusedPaths = refusalThinning.thinnedPaths
    if (alreadyRefusedPaths.isNotEmpty()) {
      logger.info(
        "hotReload: dropped {} class(es) this app process has already refused, unchanged since " +
          "(re-sending them could only earn the same refusal) — pushing {}/{}",
        alreadyRefusedPaths.size,
        refusalThinning.kept.size,
        h1Thinned.size,
      )
    }
    // Fourth thinning step, the only one that works on a push the app has never taken.
    //
    // The three above read the host's committed delivery record, which [recordDescribesRunningApp] refuses
    // to believe until a push has succeeded against this process. So after a fresh install they are inert,
    // the gather is the whole module, and an app whose heap cannot hold that frame refuses the push, which
    // never writes the record, so the next push would be identical.
    //
    // This step asks the app instead: it offers `internalName -> sha256` for what is left in the gather and
    // drops what the app says it already holds: its APK baseline (`assets/hotswan-v2/classes/`, packaged by
    // `PackageInterpAssetsTask` from these same `interp/` bytes) plus whatever a reload installed since.
    //
    // Gated on a proven session id: an answer describes one process, and thinning against a process that has
    // since restarted would silently drop classes. No probe, no answer, a mismatched session, or a runtime
    // older than frame 0x21 keeps every candidate.
    val deviceHeld = if (deviceSessionId == null || refusalThinning.kept.size < HELD_QUERY_MIN_CLASSES) {
      HeldThinning.keepingAll(refusalThinning.kept)
    } else {
      val digestByFile = heldQueryDigestsOf(refusalThinning.kept, survivorBytesCache)
      // `name -> digest`, last-wins like the payload map. [thinDeviceHeldClassFiles] re-checks each file's own
      // digest against it, so a shadowed duplicate cannot ride the answer its winner earned.
      val offered = LinkedHashMap<String, String>(digestByFile.size)
      for ((_, nameAndDigest) in digestByFile) offered[nameAndDigest.first] = nameAndDigest.second
      val answer = probeHeldClasses(h, hostPort, readTimeoutMs.getOrElse(60_000), offered)
      when {
        answer == null -> {
          logger.info(
            "hotReload: the app did not answer the held-class query (a runtime older than this " +
              "plugin, or an unreachable app) — pushing all {} class(es). This is the fail-safe " +
              "direction: a bigger push, never a silently withheld edit.",
            refusalThinning.kept.size,
          )
          HeldThinning.keepingAll(refusalThinning.kept)
        }
        answer.sessionId != deviceSessionId -> {
          logger.info(
            "hotReload: the held-class answer came from app session {} but the pre-push probe saw " +
              "{} — the app restarted mid-push, so nothing is thinned on its word.",
            answer.sessionId,
            deviceSessionId,
          )
          HeldThinning.keepingAll(refusalThinning.kept)
        }
        else -> thinDeviceHeldClassFiles(refusalThinning.kept, digestByFile, offered, answer.held)
      }
    }
    val allClassFilesThinned = deviceHeld.kept
    if (deviceHeld.thinnedPaths.isNotEmpty()) {
      logger.info(
        "hotReload: M-7 dropped {} class(es) the app itself reported holding byte-identically " +
          "(baseline or already reloaded) — pushing {}/{}",
        deviceHeld.thinnedPaths.size,
        allClassFilesThinned.size,
        refusalThinning.kept.size,
      )
    }
    // The one place the four thinning results become two numbers. Both consumers below (the empty-gather
    // line and the delivery ledger) read it, so they cannot disagree; see [pushAccountingOf].
    val accounting = pushAccountingOf(staleCrossModulePaths, appOwnFilter, refusalThinning, deviceHeld)
    // `-Dhotswan.only=<substr>[,<substr>...]` restricts the push to `.class` files whose path contains one of
    // the substrings (e.g. `-Dhotswan.only=MainActivity` after editing `MainActivity.kt`). The baseline
    // siblings are already registered in the running process, so on a very large app pushing everything can
    // exhaust the runtime's decode heap (`Protocol.decodeInterpreterReloadRequestFromPayload` materializes
    // the whole payload as one string). Unset: push everything.
    val only = System.getProperty("hotswan.only")
      ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
      ?.takeIf { it.isNotEmpty() }
    val classFiles = if (only == null) {
      allClassFilesThinned
    } else {
      allClassFilesThinned.filter { f -> only.any { f.path.contains(it) } }.also {
        // `quiet`, not `lifecycle`, which `-q` drops: the user filtered the push, and a green
        // `applied` line without this one would hide that the flag withheld part of the edit.
        logger.quiet(
          "hotReload: -Dhotswan.only={} → pushing {}/{} class file(s)",
          only.joinToString(","),
          it.size,
          allClassFilesThinned.size,
        )
      }
    }
    // Counted, not just logged: [HotReloadMarkers.hostSkipped] reports it at `quiet`, and the fingerprint
    // guard needs the number (see `promotePendingFingerprintIn`'s delivered-set guard).
    val onlyFilteredOut = allClassFilesThinned.size - classFiles.size
    // A class `-Dhotswan.only` filtered out was never sent, so it must not be recorded as delivered.
    // `promotePendingFingerprints` promotes the pending sidecar's body, the module's full fingerprint at this
    // build. For the already-delivered drops that is correct; for an `only` drop the advanced fingerprint
    // would make the next build call the changed class "unchanged" and never re-deliver it. So they are named
    // here and subtracted at promotion, like the server's `skippedRClasses`. Costs nothing when `only` is unset.
    //
    // Each entry also carries the class's `SourceFile`, so the refusal can be reported in the user's terms.
    val withheldOrigins = ArrayList<Pair<ClassOrigin, String>>()
    if (only != null) {
      val sent = classFiles.toHashSet()
      for (f in allClassFilesThinned) {
        if (f in sent) continue
        val bytes = survivorBytesCache[f]?.first ?: runCatching { f.readBytes() }.getOrNull()
        val name = bytes?.let { b -> runCatching { ClassReader(b).className }.getOrNull() }
          ?: internalNameFromPath(f, pushRoots)
          ?: continue
        withheldOrigins += ClassOrigin(name, bytes?.let { sourceFileNameOf(it) }) to
          WithheldReasons.BY_ONLY
      }
    }
    marks.close()
    if (classFiles.isEmpty()) {
      // A legitimate outcome ("this leg had nothing to push"), logged at `quiet` with the `no-classes` marker
      // so it is distinguishable from "the task produced no output" (see [HotReloadMarkers]).
      //
      // Say which empty it is. If the gather had files and the already-delivered filters removed all of them,
      // the honest line is "nothing to do, the device already has this", not the extract's "did
      // `extract...` run?". Both keep the `no-classes` head, so no IDE outcome, color or capability changes.
      // `allClassFilesThinned`, not `classFiles`: when `-Dhotswan.only` emptied the push, the honest line is
      // the `only` refusal that [emitWithheldIfAny] prints below.
      //
      // The already-refused thinning counts here too, reported separately because it is the opposite claim
      // (accounted for, but not live). Both numbers arrive as one [PushAccounting], so they cannot be
      // transposed.
      val alreadyDelivered = accounting.accountedFor
      if (alreadyDelivered > 0 && allClassFilesThinned.isEmpty()) {
        receipt.outcome = ReceiptLegOutcome.NO_CLASSES
        logger.quiet(HotReloadMarkers.noClassesAlreadyDelivered(accounting) + lateModulesNote())
      } else {
        receipt.outcome = ReceiptLegOutcome.NO_CLASSES
        logger.quiet(HotReloadMarkers.noClasses(classDirs.files.joinToString { it.path }) + lateModulesNote())
      }
      // "Nothing to push" and "`-Dhotswan.only` withheld everything" would otherwise print the same, so name
      // the refusal.
      emitWithheldIfAny(withheldOrigins)
      return
    }

    marks.enter(ReloadStage.ENCODE)
    val encoder = Base64.getEncoder()
    val interpClasses = LinkedHashMap<String, String>(classFiles.size)
    val autoKeys = LinkedHashSet<Int>()
    // One entry per class actually in the payload, so a byte-identical duplicate counts once, as on the wire.
    val deliveredByName = LinkedHashMap<String, ClassOrigin>(classFiles.size)
    for (file in classFiles) {
      // Reuse the bytes and internal name the app-own filter already read for this survivor. On a cache miss
      // (cross-module, coroutine or verbatim files that filter never saw, or a run with an empty committed
      // record) read here, with the same skip-on-unreadable behavior.
      val cached = survivorBytesCache[file]
      val bytes: ByteArray
      val internalName: String
      if (cached != null) {
        bytes = cached.first
        internalName = cached.second
      } else {
        bytes = file.readBytes()
        internalName = try {
          ClassReader(bytes).className
        } catch (e: Exception) {
          logger.warn("hotReload: skipping {} — not a readable .class ({})", file, e.message)
          // Withheld, so it must also be excluded at promotion: otherwise a successful push would advance
          // its committed record and later builds would consider it delivered. The name comes from the path
          // (every push dir is package-structured, written as `stage.resolve("$name.class")`) because the
          // bytes are what could not be parsed.
          internalNameFromPath(file, pushRoots)?.let {
            withheldOrigins += ClassOrigin(it, null) to WithheldReasons.UNREADABLE
          }
          continue
        }
      }
      val encoded = encoder.encodeToString(bytes)
      // Two push dirs can hold the same internal name. `classDirs` is ordered (interp, interp-coroutine,
      // verbatim extras, cross-module mirrors) and this map is last-wins, so a stale copy could overwrite the
      // fresh one with nothing naming it. Byte-identical duplicates are normal and stay silent; a duplicate
      // whose bytes differ means the loser's bytes never ship, so it is named.
      val priorEncoded = interpClasses.put(internalName, encoded)
      if (priorEncoded != null && priorEncoded != encoded) {
        deliveredByName[internalName]?.let { withheldOrigins += it to WithheldReasons.SHADOWED }
      }
      deliveredByName[internalName] = ClassOrigin(internalName, sourceFileNameOf(bytes))
      autoKeys.addAll(functionKeyMetaKeys(bytes))
    }
    if (interpClasses.isEmpty()) {
      // The other way the gather can come out empty: files existed but none could be read or parsed (each
      // logged a `warn`, which `-q` drops). Emit the same `no-classes` outcome marker instead of a silent
      // return.
      receipt.outcome = ReceiptLegOutcome.NO_CLASSES
      logger.quiet(HotReloadMarkers.noClassesUnreadable(classFiles.size) + lateModulesNote())
      // Every one of them is a refusal; name the source files they belonged to.
      emitWithheldIfAny(withheldOrigins)
      return
    }

    // One aggregate line at `quiet` with the total and its consequence (pinned by
    // `HostSkippedFingerprintHoldTest`), so a filtered push does not read as fully applied. `withheld(...)`
    // below names each refusal individually.
    val unreadableSkipped = withheldOrigins.count { it.second == WithheldReasons.UNREADABLE }
    val hostSkippedTotal = onlyFilteredOut + unreadableSkipped
    if (hostSkippedTotal > 0) {
      logger.quiet(
        HotReloadMarkers.hostSkipped(
          onlyFiltered = onlyFilteredOut,
          onlyPatterns = only,
          unreadable = unreadableSkipped,
          delivered = interpClasses.size,
        ),
      )
    }

    val mode = groupKeys.getOrElse("none").trim()
    val keys: List<Int> = when {
      mode.isEmpty() || mode.equals("none", ignoreCase = true) -> emptyList()
      mode.equals("auto", ignoreCase = true) -> autoKeys.toList()
      else -> mode.split(',').mapNotNull { it.trim().toIntOrNull() }
    }

    // The frame is written straight to the socket one fragment at a time and never exists as one object.
    // Building a JSON `String`, then a `ByteArray`, then a frame array would keep several full copies of a
    // large push alive at once next to the Base64 already in `interpClasses`.
    val pushBytes = reloadRequestPayloadSize(
      buildId = buildId.get(),
      compilerPluginVersion = compilerPluginVersion.get(),
      interpClasses = interpClasses,
      changedGroupKeys = keys,
    )
    val writeFrame: (OutputStream) -> Unit = { out ->
      writeReloadRequestFrame(
        out = out,
        payloadSize = pushBytes,
        buildId = buildId.get(),
        compilerPluginVersion = compilerPluginVersion.get(),
        interpClasses = interpClasses,
        changedGroupKeys = keys,
      )
    }
    // The last statement that actually reads and encodes bytes; everything below it until the socket is
    // the client's own accounting, which belongs in the residual rather than in `encode`.
    marks.close()

    // The bracket describes the request, never the reload's effect. This line is printed before the socket
    // round-trip, so `keys` is the client's own `changedGroupKeys`; it names where the keys came from, and the
    // app's actual verdict is printed after the reply by [HotReloadMarkers.deviceVerdict].
    // Shape kept stable (`hotReload → <h>:<p>  <n> class(es), ...`): no IDE regex reads it
    // (`HotReloadService.parseReloadSignals` only matches the `hotReload: ...` family), but scripts grep its
    // `hotReload → <host> <n> class` prefix. The receipt's `pushedClasses` is the same number (what the push
    // carried, as opposed to `acceptedClasses`, what the device registered).
    receipt.pushedClasses = interpClasses.size
    // The push's byte size is appended, never inserted, to keep that prefix intact. It is the number that
    // explains a slow or refused reload.
    logger.quiet(
      "hotReload → {}:{}  {} class(es), {} group key(s) [{}], buildId={}, push={}",
      h,
      p,
      interpClasses.size,
      keys.size,
      if (keys.isEmpty()) "app-detected" else "client-forced",
      buildId.get(),
      formatPushSize(pushBytes),
    )

    // The pusher names what it delivers and asserts nothing it meant to send is missing. Both lines are
    // computed from the payload about to go on the wire, the client's side of the reload (the complement of
    // the device verdict printed after the reply). The already-live count includes the already-delivered
    // thinning, otherwise only logged at `info`, so the whole gather is accounted for on one `quiet` line:
    // delivered, already live, withheld.
    val ledger = buildDeliveryLedger(
      delivered = deliveredByName.values.toList(),
      withheld = withheldOrigins,
      // The same value the empty-gather branch would have printed, so `delivering` and `no-classes` can
      // never account for the push differently.
      accounting = accounting,
    )
    logger.quiet(HotReloadMarkers.delivering(ledger))
    // Uses the ledger's refusals (not [emitWithheldIfAny]) so both lines share one attribution table; the
    // outer-class lookup is only complete with the delivered classes in it.
    if (ledger.withheld.isNotEmpty()) logger.quiet(HotReloadMarkers.withheld(ledger.withheld))

    marks.enter(ReloadStage.PUSH)
    val responsePayload = try {
      sendAndReceive(h, hostPort, readTimeoutMs.getOrElse(60_000), writeFrame)
    } catch (e: java.io.EOFException) {
      // adb's forward accepted the TCP connection but the device closed it before replying: the app is not
      // running, just (re)started, or crashed. An app restart re-scans the server port and an adb server
      // restart drops the forward, so evict both for this (appId, serial); the next push rediscovers and
      // re-forwards.
      cache.invalidate(appIdKey, serial, p)
      // The remedy matches the leg: `adb logcat` is Android-only, and this catch also fires on the desktop leg.
      throw GradleException(HotReloadMarkers.connectionClosed(h, hostPort, p, useAdb), e)
    } catch (e: java.net.SocketTimeoutException) {
      // A read timeout. [sendAndReceive] connects with the blocking `Socket(InetAddress, port)` constructor
      // (no connect timeout), so a `SocketTimeoutException` can only come from `soTimeout`, after the connect
      // succeeded: the forward is up and the app is listening, the two things [HotReloadMarkers.connectFailure]
      // would ask the user to check.
      //
      // Ordered before the generic catch and after `EOFException`, so other shapes still reach
      // `connectFailure` unchanged.
      //
      // Self-heal like the catch below: a frozen app's port is still right, a wedged one's may not be, and
      // rediscovering costs one `adb` spawn on a path that already waited for the timeout.
      cache.invalidate(appIdKey, serial, p)
      throw GradleException(
        HotReloadMarkers.readTimeout(
          host = h,
          // The socket that timed out is the host one, so name that port.
          localPort = hostPort,
          devicePort = p,
          serial = serial,
          useAdb = useAdb,
          timeoutMs = readTimeoutMs.getOrElse(60_000),
          // Free: [probeAppIdentity] already asked this endpoint on this push. Both fields null covers every
          // degradation, so "answered" means "answered usefully".
          appAnsweredHeartbeat = identity.sessionId != null || identity.packageName != null,
        ),
        e,
      )
    } catch (e: Exception) {
      // A refused or timed-out connect means the cached port or forward is stale (the app restarted on a
      // different port, or an adb server restart dropped the forward); evict so the next push rediscovers
      // instead of failing again on a wrong port.
      cache.invalidate(appIdKey, serial, p)
      // The remedy follows the leg's transport: the desktop leg has no `adb forward`.
      throw GradleException(
        HotReloadMarkers.connectFailure(
          h,
          hostPort,
          p,
          serial,
          useAdb,
          e.javaClass.simpleName,
          e.message,
        ),
        e,
      )
    }
    // Closed on the success path only; the catches above all throw, and the `finally` closes whatever was
    // still open, so a push that died in the socket still reports the time spent there.
    marks.close()
    val response = String(responsePayload, Charsets.UTF_8)
    when {
      // The runtime latches a pending restart for several causes (a build id mismatch, an incompatible class
      // change, a change list that threw while mutating the node tree), so this line only states what it
      // knows and lets the server's human-readable `reason` explain.
      response.contains("\"restart_required\"") -> {
        receipt.outcome = ReceiptLegOutcome.RESTART_REQUIRED
        receipt.failure = extractJsonString(response, "reason")
        throw GradleException(
          "hotReload: server replied RESTART_REQUIRED — relaunch the app (the runtime latched a " +
            "pending restart from an earlier push). reason: ${extractJsonString(response, "reason")}",
        )
      }
      response.contains("\"failed\"") -> throw GradleException(
        "hotReload: server replied FAILED — ${extractJsonString(response, "message")}",
      )
      response.contains("\"ok\"") -> {
        val reloadedCount = extractJsonInt(response, "reloadedCount")?.toIntOrNull() ?: 0
        val skippedMsg = extractJsonString(response, "message")
        val skippedClasses = extractJsonStringArray(response, "skippedRClasses")
        // What the device took and what it refused, read before the branch below writes the receipt's two
        // typed counts. Both parsers are pure regex over `response`, so reading them early moves no effect,
        // and the draft carries the true counts even when a later `throw` (`RESTART_REQUIRED` from the render
        // confirmation) completes it from [push]'s `finally`.
        //
        // `-1` means "this runtime did not report it", distinct from `0` ("installed nothing"); both
        // derivations below degrade on it rather than present an old runtime as a decline.
        val appliedCount = extractJsonInt(response, "appliedCount")?.toIntOrNull() ?: -1
        val refusedClasses = extractJsonStringArray(response, "refusedClasses")
        // The receipt's `acceptedClasses` is the install count. `appliedCount`'s contract ("how many of
        // `reloadedCount`'s classes the device actually took into effect") holds whichever way
        // `reloadedCount` is defined, so a field sourced from it stays correct. It is also what the iOS leg
        // reports (`push.installedCount`), so the field means the same on both legs.
        val installedCount = if (appliedCount >= 0) appliedCount else reloadedCount
        // The shortfall is `declinedClasses`. The device reports it twice: `refusedClasses` names the classes
        // (DEX-resident refusals and withheld lambdas) and the counter gap says how many. Without this, a
        // partial decline would land as `declinedClasses=0`.
        //
        // The maximum of the two, not the sum: depending on the runtime the gap is 0 and the list is the
        // truth, the gap equals the list's size, or only the gap is reported. They describe the same classes,
        // so adding them would double-count. R-skips are a disjoint family (filtered out before the register
        // loop that produces the other two), which is why they are added.
        val declinedCount = skippedClasses.size + maxOf(
          refusedClasses.size,
          if (appliedCount >= 0) (reloadedCount - appliedCount).coerceAtLeast(0) else 0,
        )
        // `|| !skippedMsg.isNullOrBlank()` matters: a batch in which every class was refused (DEX-resident,
        // not shadow-eligible) comes back with reloadedCount=0 and an empty `skippedRClasses`, with the reason
        // in `message`. Keying only on `skippedClasses` would let that case print
        // `applied` with `reloadedCount=0`, a green `reloaded (0 class(es))` over an edit that did not take effect.
        val allSkipped = reloadedCount == 0 && (skippedClasses.isNotEmpty() || !skippedMsg.isNullOrBlank())
        if (allSkipped) {
          // Distinct "nothing applied" outcome: the server registered zero classes, so the edit did not take
          // effect. Neither a generic success nor a hard failure; the IDE parses
          // the `nothing-applied` marker and tells the user to reinstall for the listed classes. Logged
          // at `quiet`, since `-q` would drop `warn`.
          receipt.outcome = ReceiptLegOutcome.NOTHING_APPLIED
          // Not `declinedCount`: the reader already treats this leg as stale, and its caveat list would print
          // the same refusal twice (once as a caveat, since `caveated` is `PARTIAL || declinedClasses > 0`,
          // and once as "did NOT reach the screen"). `NOTHING_APPLIED` is itself the total-decline signal.
          receipt.declinedClasses = skippedClasses.size
          receipt.message = skippedMsg.orEmpty()
          logger.quiet(HotReloadMarkers.nothingApplied(skippedClasses, skippedMsg))
        } else {
          receipt.outcome = ReceiptLegOutcome.APPLIED
          // The receipt gets the device's real numbers, while the marker line keeps printing `reloadedCount`:
          // `applied` is a closed line whose `reloadedCount=(\d+)` token the IDE scans from the whole stdout,
          // so changing it would change what every consumer reads. The receipt is a separate typed channel.
          receipt.acceptedClasses = installedCount
          receipt.declinedClasses = declinedCount
          logger.quiet(HotReloadMarkers.applied(reloadedCount, HotReloadMarkers.legTag(useAdb)))
          // The app's own verdict. `Ok` carries five device-computed counters (`-1` when the runtime predates
          // them); [HotReloadMarkers.deviceVerdict] turns them into one line and says unknown rather than
          // guessing. Only on the applied branch: the all-skipped branch already says nothing took effect,
          // and those classes were never diffed.
          logger.quiet(
            HotReloadMarkers.deviceVerdict(
              structuralKeys = extractJsonInt(response, "structuralKeyCount")?.toIntOrNull() ?: -1,
              bodyChangedKeys = extractJsonInt(response, "bodyChangedKeyCount")?.toIntOrNull() ?: -1,
              rememberReinits = extractJsonInt(response, "rememberReinitCount")?.toIntOrNull() ?: -1,
              // Same `?: -1` as above: absent must decode to "not reported", never to "the app found none",
              // or an older runtime would read as a clean reload.
              keylessBodyChanges = extractJsonInt(response, "keylessBodyChangedCount")?.toIntOrNull() ?: -1,
              staticInitChanges = extractJsonInt(response, "staticInitChangedCount")?.toIntOrNull() ?: -1,
              invalidation = extractJsonString(response, "invalidation") ?: "",
            ),
          )
          // Name the bodies the runtime adjusted to make them safe to install. Printed only when the device
          // reports at least one, so the ordinary push is unchanged (older runtimes omit the key). Its own
          // marker head, never `message`/[partial]: these methods rendered. See [HotReloadMarkers.reconciled].
          val reconciledMethods = extractJsonStringArray(response, "reconciledMethods")
          if (reconciledMethods.isNotEmpty()) {
            logger.quiet(HotReloadMarkers.reconciled(reconciledMethods))
          }
          // Then ask what the composition did with them. Everything above was decided before the recompose
          // was posted, so it describes the ClassTable, not the screen. The device names the reload
          // generation on its reply; a runtime that does not (`-1`) is never asked, so it costs nothing.
          //
          // Best-effort: `confirmRender` never throws, caps its own wait at the device's settle ceiling, and
          // yields `null` on every failure, rendered as `render-unconfirmed`, a line with no parseable
          // outcome head, so the IDE's verdict is unaffected.
          val reloadGeneration = extractJsonInt(response, "reloadGeneration")?.toLongOrNull() ?: -1L
          if (reloadGeneration >= 0) {
            // `ReloadConfirm.generation` must match. The device answers about the newest settle whose
            // generation is `>=` the request, so on back-to-back saves an older push's line could describe a
            // newer reload (save A throws, save B is clean, A reads `rendered`). The literal fast path takes
            // generations from the same counter, so a literal-only save can supersede an in-flight reload's
            // settle and the reload would be handed the patch's clean verdict. A mismatch yields the headless
            // `render-unconfirmed`.
            marks.enter(ReloadStage.SETTLE)
            val confirmation = confirmRender(h, hostPort, reloadGeneration)
              ?.takeIf { it.generation == reloadGeneration }
            marks.close()
            // The receipt's `reachedScreen` is the same verdict this line renders, read from the same fields;
            // [receiptReachedScreen] mirrors [HotReloadMarkers.renderConfirmation]'s branch order so the two
            // channels cannot disagree. `null` (headless `render-unconfirmed`) stays `null`: "the app did not
            // say" is not "the app said no".
            receipt.reachedScreen = confirmation?.let {
              receiptReachedScreen(
                settled = it.settled,
                caughtCount = it.caughtCount,
                invalidationError = it.invalidationError.orEmpty(),
              )
            }
            logger.quiet(
              HotReloadMarkers.renderConfirmation(
                settled = confirmation?.settled == true,
                idle = confirmation?.recomposerIdle == true,
                settleMs = confirmation?.settleMs ?: -1,
                caughtCount = confirmation?.caughtCount ?: -1,
                firstErrorClass = confirmation?.firstErrorClass.orEmpty(),
                firstErrorMessage = confirmation?.firstErrorMessage.orEmpty(),
                invalidationError = confirmation?.invalidationError.orEmpty(),
              ),
            )
            // The restart verdict reaches the save that caused it, not the next one. The runtime latches a
            // `RestartRequired` when this reload's settle catches an applier failure; without this the user
            // would read `not-rendered`, keep working, and the process would crash later on the damaged
            // node tree.
            //
            // Thrown after the confirmation line is logged, so the render verdict is still in the output the
            // IDE parses, and only when the generation matched (`confirmation` is already filtered on it), so a
            // restart is never attributed to the wrong push. `""` on older runtimes changes nothing.
            val restartReason = confirmation?.restartReason.orEmpty()
            if (restartReason.isNotBlank()) {
              receipt.outcome = ReceiptLegOutcome.RESTART_REQUIRED
              receipt.failure = restartReason
              throw GradleException(restartRequiredFromConfirm(restartReason))
            }
          }
          // Partial success: the server registered the R-clean classes but skipped classes referencing
          // `R$*` ids missing from the install-time DEX, naming them in `Ok.skippedRClasses` and `message`.
          // Still a success (the applicable edit applied); reported at `quiet` so the user learns a
          // reinstall is needed for those classes.
          if (!skippedMsg.isNullOrBlank()) {
            // `PARTIAL`: "installed, but some classes were skipped and need a reinstall; still a success".
            // The decline count is not set here: `declinedCount` above already carries it, including a
            // refusal whose classes ride `refusedClasses` while `skippedRClasses` is empty.
            receipt.outcome = ReceiptLegOutcome.PARTIAL
            receipt.message = skippedMsg
            logger.quiet(HotReloadMarkers.partial(skippedMsg))
          }
          // Carried every class and installed none. `-1` (a runtime older than the counter) says nothing.
          // See [HotReloadMarkers.nothingInstalled].
          if (appliedCount == 0 && reloadedCount > 0) {
            // Nothing of this edit is live. `reachedScreen = false` is the receipt's typed name for that, so
            // the reader calls the leg stale instead of green. The note is spelled here rather than taken
            // from [HotReloadMarkers]: the receipt is a separate channel, and a `HotReloadMarkers.` reference
            // outside `logger.quiet(`/`GradleException(` would break the level contract
            // `HotReloadMarkerContractTest` enforces.
            receipt.reachedScreen = false
            receipt.message =
              "the app refused to install all $reloadedCount class(es) this push carried (they are " +
              "already resolvable on ART), so none of this edit is live — rebuild + reinstall the APK"
            logger.quiet(HotReloadMarkers.nothingInstalled(reloadedCount, refusedClasses))
          }
          // Push-confirmed fingerprint advance. The push was delivered and at least one class registered, so
          // every contributing module's committed emitted fingerprint may advance (its pending sidecar is
          // promoted). Only here: a failed, restart-required or all-skipped reply skips promotion, so the
          // change re-delivers on the next build.
          //
          // Skipped classes are not advanced: on a partial success, promoting the full pending body would mark
          // the R-referencing classes the server skipped as delivered, and they would never re-deliver.
          //
          // The record is stamped with the process that took the push, and only when that can be backed.
          // `Ok.processSessionId` names the app that applied these classes:
          //  - it equals what the pre-push probe saw: the record used for filtering described this process,
          //    and the promoted record may say so;
          //  - the app restarted between probe and reply (ids differ): the drops were decided against a dead
          //    process, so the record is promoted unstamped; nothing can prove its claims, so the next push
          //    filters nothing and re-delivers;
          //  - an older runtime reports `""`: likewise unstamped, so filtering stays off for that project.
          val appliedSession = extractJsonString(response, "processSessionId")?.takeIf { it.isNotBlank() }
          val stampSession = appliedSession?.takeIf { it == deviceSessionId }
          if (appliedSession != null && deviceSessionId != null && appliedSession != deviceSessionId) {
            logger.info(
              "hotReload: the app restarted between the pre-push probe ({}) and this reply ({}) — " +
                "not recording these classes as delivered; the next push re-delivers them.",
              deviceSessionId,
              appliedSession,
            )
          }
          // Every class this push withheld, whatever the mechanism, is subtracted from the promoted body: a
          // withheld class recorded as delivered would be considered unchanged by the next build and the edit
          // would be lost. The same goes for classes the device refused to install (`Ok.refusedClasses`, the
          // DEX-resident branch): recording them would claim bytes the app does not hold, and the
          // `nothing-installed` line could never fire again because the class would not be pushed.
          promotePendingFingerprints(
            skippedClasses + refusedClasses + withheldOrigins.map { it.first.internalName },
            // What this push actually delivered: a class the host dropped after the changed-set diff
            // (`-Dhotswan.only`, an unreadable class file) must not have its fingerprint advanced.
            //
            // Plus what the app proved it already holds. These were not sent, but the record's claim is "app
            // process <id> holds these exact bytes", and the app said so itself, keyed on content, during this
            // push, under the session id this promotion is stamped with. Omitting them would make every later
            // save re-gather, re-hash and re-offer the same classes.
            interpClasses.keys + deviceHeld.heldInternalNames,
            stampSession,
            gatheredUnnamed,
          )
          // Record what the promotion must not: "the app refused these exact bytes". The subtraction above
          // keeps refused classes out of the delivered record; this memo stops identical bytes from being
          // re-sent, re-refused and re-warned on every save.
          //
          // Its placement, inside the applied branch next to the promotion, covers the all-refused push: both
          // records only advance when a push applied something. A push where nothing applied records nothing
          // and thins nothing next time, which is correct, since everything it had to say (including the
          // user's edit) was refused, and that must be reported on every save until the user rebuilds.
          //
          // Placement alone does not cover a mixed push: one save edits `Flags.kt` (whose DEX-resident
          // `$$serializer` is refused) and a screen; the screen applies, so the serializer is memoized; the
          // next save leaves its bytes unchanged and it would be thinned in silence.
          // [HotReloadSessionCache.recordPushOutcome] closes that: a refusal at a digest different from the
          // one this process already refused is re-armed and never memoized again (see its rule 3).
          //
          // Recorded against [stampSession], the same proof the promotion requires: if the app restarted
          // between probe and reply, nobody can say which process refused, so nothing is recorded.
          // `interpClasses` is passed whole so the digest is of the bytes the app saw, and so a class this
          // push delivered and the app did not refuse clears an older refusal of it (a reverted edit must not
          // be withheld).
          //
          // Keyed with the guard placement it will be read under, so flipping
          // `hotswan.refusalOwnerGuardAtSend` cannot expose it to the other placement. See
          // [refusalMemoSessionKey].
          cache.recordPushOutcome(
            appIdKey,
            serial,
            refusalMemoSessionKey(stampSession),
            permanentRefusalFingerprints(refusedClasses, interpClasses),
            interpClasses.keys,
          )
        }
      }
      // Version-skew fallthrough, reachable on either leg. It does not throw, so the exit code stays 0, and
      // it is logged at `quiet` so the skew is visible under `-q`.
      else -> {
        // `UNRECOGNIZED` counts as a failure for the reader (it joins `failedLegs`) even though the task
        // returns normally, matching the text verdict.
        receipt.outcome = ReceiptLegOutcome.UNRECOGNIZED
        receipt.message = response
        logger.quiet(HotReloadMarkers.unrecognizedResponse(response))
      }
    }
  }

  /**
   * Prints the refusal line iff something was withheld. Called from every exit that can carry refusals
   * (both `no-classes` early returns and the normal pre-push path), so no exit can swallow one.
   */
  private fun emitWithheldIfAny(withheldOrigins: List<Pair<ClassOrigin, String>>) {
    if (withheldOrigins.isEmpty()) return
    val refusals = buildDeliveryLedger(emptyList(), withheldOrigins, 0).withheld
    if (refusals.isNotEmpty()) logger.quiet(HotReloadMarkers.withheld(refusals))
  }

  /**
   * Port auto-discovery, called before the already-delivered filters so the session probe can use the
   * resolved endpoint.
   *
   * The server port-scans from 8601 and writes its chosen port to `files/hotswan_v2_port`. When the host is
   * loopback and the port is still the 8601 default, ask the running app for its real port; otherwise, with
   * another HotSwan app on 8601 and this app's server on 8602 or 8603, the push would go to the wrong app.
   * Within a daemon the port only changes when the app process restarts, so a discovered port is reused
   * (skipping the `adb run-as` spawn) until a connect failure invalidates it (see [push]'s catch blocks).
   */
  private fun resolveDevicePortCached(
    cache: HotReloadSessionCache,
    appIdKey: String,
    serial: String,
    configuredPort: Int,
    discoveryActive: Boolean,
  ): ResolvedDevicePort {
    // Discovery off (`-PhotswanDevicePort`, the desktop leg, a non-default port): the configured port is an
    // instruction, never a guess, so `fellBack` stays false and no refusal can key on it.
    if (!discoveryActive) return ResolvedDevicePort(configuredPort, null)
    cache.cachedPort(appIdKey, serial)?.let { return ResolvedDevicePort(it, null) }
    // Name the device. A bare `adb shell run-as` with two devices attached exits 1 with
    // `adb: more than one device/emulator`, which `parseDiscoveredPort` reads as "no port in range": a silent
    // fallback to 8601.
    val discoveredOrNull = discoverDevicePort(applicationId.orNull, serial)
    // Only memoize a real answer: caching the fallback would pin a wrong port for the session.
    if (discoveredOrNull == null) {
      // The one fallback the user cannot diagnose. Every other reason discovery returns null (app not
      // installed, not running, not debuggable) is described by the connect error below; "this daemon has no
      // `adb` at all" is not, and it silently routes the push to the 8601 default. Only shown when
      // [resolvedAdbExecutable] is null, so a machine with an SDK never sees it.
      if (resolvedAdbExecutable == null) {
        logger.quiet(
          "hotReload: no `adb` found (not on this Gradle daemon's PATH, ANDROID_HOME/ANDROID_SDK_ROOT " +
            "unset, no SDK at the default location) — falling back to device port {}. If the app's " +
            "server is on another port this push cannot reach it; set ANDROID_HOME, or launch the IDE " +
            "from a shell that has platform-tools on PATH.",
          configuredPort,
        )
      }
      return ResolvedDevicePort(configuredPort, null, fellBack = true)
    }
    return ResolvedDevicePort(discoveredOrNull, discoveredOrNull).also { _ ->
      val discovered = discoveredOrNull
      cache.putPort(appIdKey, serial, discovered)
      if (discovered != configuredPort) {
        logger.quiet(
          "hotReload: auto-discovered device server port {} for {} (via files/{})",
          discovered,
          applicationId.orNull,
          HOTSWAN_PORT_FILE_NAME,
        )
      }
    }
  }

  /**
   * Best-effort `adb forward` so the loopback host port reaches the device, making
   * `./gradlew :module:hotReloadDebug` self-contained. A forward persists for the adb server's lifetime, so
   * once issued in this daemon it is not re-issued. A connect failure invalidates it, so a forward dropped by
   * an adb server restart is re-created on the next push.
   */
  private fun forwardPortIfNeeded(
    cache: HotReloadSessionCache,
    useAdb: Boolean,
    isLoopback: Boolean,
    serial: String,
    p: Int,
  ): ForwardOutcome {
    if (!useAdb || !isLoopback || cache.isForwarded(serial, p)) return ForwardOutcome.NOT_ATTEMPTED
    // `runCatching` catches exceptions, and a non-zero exit is not one. A forward adb refused ("more than one
    // device/emulator") must not be memoized as established, or the push would end in a misleading connect
    // failure; so the memo is gated on the exit code and adb's own message reaches the user.
    // The host end is the isolated 8640+ port and the device end the real one (see [hostPortFor]), built by
    // [adbForwardArgv], which every remedy also quotes.
    val localPort = androidLocalForwardPort(p)
    return runCatching {
      val proc = adbProcessBuilder(serial, adbForwardArgv(serial, localPort, p)).start()
      val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
      proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
      proc.exitValue() to out
    }.fold(
      onSuccess = { (exit, out) ->
        if (exit == 0) {
          cache.markForwarded(serial, p)
        } else {
          // Not memoized: a later push in the same daemon retries instead of inheriting the failure.
          logger.quiet(HotReloadMarkers.adbForwardFailed(localPort, p, serial, exit, out))
        }
        forwardOutcomeOf(exit, out)
      },
      onFailure = {
        logger.info("hotReload: `adb forward` skipped (${it.message}) — assuming the forward is already set up")
        // Not a refusal. An exception here means `adb` could not be spawned at all (no SDK on this daemon's
        // `PATH`), which `resolveDevicePortCached` already reports; such a machine has no forward to lose.
        // Refusing would break no-SDK daemons that reload through a forward the IDE established. Only a
        // non-zero exit (adb present, adb refused) is evidence that the endpoint is unowned.
        ForwardOutcome.NOT_ATTEMPTED
      },
    )
  }

  /**
   * The gathered app-own classes the extractor's record does not name, hashed when the push gathers them,
   * so the record later claims the bytes this push carried, not whatever is on disk when the app answers
   * (see [appOwnClassesTheRecordMisses]).
   */
  private fun appOwnGatheredUnnamed(): Map<String, String> {
    val appOwn = appOwnFingerprintDir.orNull?.asFile
    if (appOwn == null || !recordWholeAppOwnGather()) return emptyMap()
    val crossModule = crossModuleFingerprintDirs.files.mapTo(HashSet()) { it.absoluteFile }
    return runCatching { appOwnClassesTheRecordMisses(appOwn, classDirs.files.filter { it.absoluteFile !in crossModule }) }
      .onFailure {
        logger.info("hotReload: could not read the app-own gather to complete its record ({}); recording the extractor's classes only", it.toString())
      }
      .getOrDefault(emptyMap())
      .also {
        if (it.isNotEmpty()) {
          logger.info(
            "hotReload: {} gathered app-own class(es) the extractor's record does not name (coroutine shim originals) " +
              "go to the record too; the ones the app takes are recorded, so an unchanged one is not re-sent",
            it.size,
          )
        }
      }
  }

  /**
   * Commits the push-confirmed fingerprints. For every aggregated cross-module mirror dir and this module's
   * own mirror ([appOwnFingerprintDir]), reads its `.emitted-fingerprint.pending` sidecar (if any) and
   * atomically writes its body into the committed file named in the sidecar header, so every contributing
   * module's record advances together, and only on a confirmed push. Best effort per dir: a missing or
   * malformed sidecar is skipped, so at worst the change re-delivers on the next build.
   */
  private fun promotePendingFingerprints(
    // Three separate guards, each closing a different way a fingerprint could be promoted for a class the
    // running app does not hold: `skippedClasses` (the server refused it), `deliveredInternalNames` (it never
    // left this machine: the `-Dhotswan.only` filter and unreadable classes drop classes after the
    // changed-set diff), and `appSessionId` (the process that took the push).
    skippedClasses: List<String> = emptyList(),
    deliveredInternalNames: Collection<String> = emptyList(),
    appSessionId: String? = null,
    /** [appOwnGatheredUnnamed], taken when this push gathered its classes. */
    gatheredUnnamed: Map<String, String> = emptyMap(),
  ) {
    val appOwn = appOwnFingerprintDir.orNull?.asFile
    val dirs = crossModuleFingerprintDirs.files + listOfNotNull(appOwn)
    for (dir in dirs) {
      runCatching {
        promotePendingFingerprintIn(
          dir,
          skippedClasses,
          deliveredInternalNames,
          appSessionId,
          if (dir == appOwn) gatheredUnnamed else emptyMap(),
        )
      }
    }
  }

  // `internal`, not `private`: the wire parsers below (`extractJsonInt` / `extractJsonStringArray`) decode
  // keys that another module serializes with kotlinx.serialization. Frame ids are derived from `:protocol`,
  // but a JSON key name cannot be without kotlinx at runtime, which these parsers exist to avoid (see
  // [extractJsonStringArray]). So key names are an untyped contract checked by tests: this module's tests
  // assert the exact bytes against the parser, and `:testbench`'s `WireParityTest` runs these parsers,
  // loaded from the shipped jar, over frames `:protocol`'s real encoder produced. Nothing here is public API.
  // `:testbench`'s `RealPusher` reflects `extractJsonString`/`extractJsonInt`/`extractJsonStringArray`/
  // `writeReloadRequestFrame`/`reloadRequestPayloadSize`/`sendAndReceive` by name and signature, so renaming
  // one breaks that harness at runtime, not at compile time.
  internal companion object {
    /** The shared [HotReloadSessionCache] build-service name (unique per daemon). */
    const val SESSION_CACHE_SERVICE_NAME = "hotswanReloadSessionCache"

    /** The reload push/reply pair; see [FRAME_TYPE_HEARTBEAT] on why these are derived. */
    const val FRAME_TYPE_INTERPRETER_RELOAD_REQUEST: Byte = Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST
    const val FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE: Byte = Protocol.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE
    const val FUNCTION_KEY_META_DESC = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"

    /**
     * Takes [writeFrame] rather than a `ByteArray`, so the caller can stream a frame it never materializes.
     */
    fun sendAndReceive(host: String, port: Int, readTimeoutMs: Int, writeFrame: (OutputStream) -> Unit): ByteArray {
      Socket(InetAddress.getByName(host), port).use { socket ->
        socket.soTimeout = readTimeoutMs
        socket.tcpNoDelay = true
        BufferedOutputStream(socket.getOutputStream(), 64 * 1024).apply {
          writeFrame(this)
          flush()
        }
        val input = DataInputStream(socket.getInputStream())
        val type = input.readByte()
        require(type == FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE) {
          "unexpected response frame type 0x${type.toUByte().toString(16)} (expected 0x12)"
        }
        val size = input.readInt()
        require(size in 0..(256 * 1024 * 1024)) { "response payload size $size out of range" }
        return ByteArray(size).also { input.readFully(it) }
      }
    }

    /**
     * Hand-rolled JSON for [com.skydoves.compose.hotswan.protocol.Messages.InterpreterReloadRequest].
     * `interpClasses` values are Base64 (`[A-Za-z0-9+/=]`, no JSON-special characters) and keys are JVM
     * internal names (`[A-Za-z0-9/$_]`, likewise), so only [buildId] and [compilerPluginVersion] go through
     * [jsonString] escaping. `removedClasses` and `routedToArt` are always empty for this task.
     */
    fun buildReloadRequestJson(
      buildId: String,
      compilerPluginVersion: String,
      interpClasses: Map<String, String>,
      changedGroupKeys: List<Int>,
    ): String = buildString {
      forEachReloadRequestJsonPart(buildId, compilerPluginVersion, interpClasses, changedGroupKeys) { append(it) }
    }

    /**
     * The request's JSON emitted as fragments: the single definition of the grammar, so the string form, the
     * size the length prefix declares and the bytes on the wire cannot drift apart.
     *
     * A class name that is not ASCII would break a `length`-based size, so the size pass and the write pass
     * both encode with [Charsets.UTF_8] and nothing assumes one byte per character.
     */
    private inline fun forEachReloadRequestJsonPart(
      buildId: String,
      compilerPluginVersion: String,
      interpClasses: Map<String, String>,
      changedGroupKeys: List<Int>,
      emit: (String) -> Unit,
    ) {
      emit("{\"buildId\":")
      emit(jsonString(buildId))
      emit(",\"compilerPluginVersion\":")
      emit(jsonString(compilerPluginVersion))
      emit(",\"interpClasses\":{")
      var first = true
      for ((name, b64) in interpClasses) {
        emit(if (first) "\"" else ",\"")
        first = false
        emit(name)
        emit("\":\"")
        emit(b64)
        emit("\"")
      }
      emit("},\"removedClasses\":[],\"changedGroupKeys\":[")
      emit(changedGroupKeys.joinToString(","))
      emit("],\"routedToArt\":[]}")
    }

    /** 49,481,936 bytes to `"47.2 MB"`, the unit the device reports its heap ceiling in. */
    fun formatPushSize(bytes: Long): String {
      val tenths = (bytes * 10 + (512L * 1024L)) / (1024L * 1024L)
      return "${tenths / 10}.${tenths % 10} MB"
    }

    /** Exact UTF-8 byte length of the `0x11` body: what the frame's 4-byte size prefix must say. */
    fun reloadRequestPayloadSize(
      buildId: String,
      compilerPluginVersion: String,
      interpClasses: Map<String, String>,
      changedGroupKeys: List<Int>,
    ): Long {
      var size = 0L
      forEachReloadRequestJsonPart(buildId, compilerPluginVersion, interpClasses, changedGroupKeys) {
        size += it.toByteArray(Charsets.UTF_8).size
      }
      return size
    }

    /**
     * Writes the whole `[0x11][size:4 BE][json]` frame to [out] without ever holding it.
     *
     * [payloadSize] must be [reloadRequestPayloadSize] over the same arguments: it is the length prefix,
     * and a wrong one desynchronizes the device's frame loop instead of failing loudly.
     *
     * This is not `Protocol.encodeInterpreterReloadRequest` because a length-prefixed frame needs its size
     * before its body. Any encoder that can only emit a payload (`encodeToString`, `encodeToStream`, anything
     * built on kotlinx.serialization) must produce all of it first just to measure it, which would keep a
     * `String`, a `ByteArray` and a frame array of the whole push alive next to the Base64 already in
     * [interpClasses]: several full copies of a large push in the Gradle daemon.
     *
     * Two passes over one fragment emitter ([forEachReloadRequestJsonPart]) satisfy both constraints: the
     * size pass measures, the write pass emits, and a single grammar definition keeps prefix and body in
     * agreement. `:protocol` owns the mirror image ([Protocol.readInterpreterReloadRequest] streams the same
     * frame off the socket for the same reason), and `:testbench`'s `WireParityTest` decodes this function's
     * real output with that one.
     *
     * `:testbench`'s `RealPusher` invokes this reflectively by name and signature.
     */
    fun writeReloadRequestFrame(
      out: OutputStream,
      payloadSize: Long,
      buildId: String,
      compilerPluginVersion: String,
      interpClasses: Map<String, String>,
      changedGroupKeys: List<Int>,
    ) {
      require(payloadSize in 0..Int.MAX_VALUE.toLong()) {
        "reload push is $payloadSize bytes, past what a frame's 4-byte size prefix can carry"
      }
      val size = payloadSize.toInt()
      out.write(
        byteArrayOf(
          FRAME_TYPE_INTERPRETER_RELOAD_REQUEST,
          (size ushr 24).toByte(),
          (size ushr 16).toByte(),
          (size ushr 8).toByte(),
          size.toByte(),
        ),
      )
      forEachReloadRequestJsonPart(buildId, compilerPluginVersion, interpClasses, changedGroupKeys) {
        out.write(it.toByteArray(Charsets.UTF_8))
      }
    }

    fun jsonString(s: String): String = buildString {
      append('"')
      for (c in s) when (c) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
      }
      append('"')
    }

    fun extractJsonString(json: String, key: String): String? =
      Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)?.groupValues?.get(1)

    fun extractJsonInt(json: String, key: String): String? =
      Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)

    /**
     * The string elements of a JSON array value `"key":[ "a", "b", ... ]`. Empty when the key is absent or the
     * array is empty. The values are JVM internal names or plain strings with no nested arrays or objects,
     * so a regex over the bracket body is enough.
     *
     * Hand-rolled even though `:protocol` is on the classpath, for two reasons:
     *
     *  - Degrade, never throw. Every caller of these parsers has the same contract: an absent counter is `-1`
     *    ("the app did not say"), an unreadable reply is "unproven", and neither may fail the build. The plugin
     *    and the runtime ship separately, so the pusher must survive an older runtime that omits a field and a
     *    newer one that adds an `InterpreterReloadResponse` variant (as `Messages.kt` anticipates).
     *    `Protocol.decode...FromPayload` throws on both (unknown `type` discriminator, missing required
     *    `reloadedCount`); a regex that finds nothing returns nothing.
     *  - No kotlinx.serialization on the reload path. Touching `Protocol.INSTANCE` runs its `<clinit>`, which
     *    builds a `Json { }` and loads kotlinx.serialization inside the consumer's buildscript class loader,
     *    which is flat and shared with every other Gradle plugin they apply; a version-skewed kotlinx there
     *    would surface as a `NoSuchMethodError` at reload time. `Protocol.FRAME_TYPE_*` does not do this
     *    (`const val` folds to a literal), which is why the ids are derived and these are not.
     *
     * `:testbench`'s `WireParityTest` runs the shipped jar's copy of this function over bytes
     * `Protocol.encodeInterpreterReloadResponse` produced, so parser and encoder are compared.
     */
    fun extractJsonStringArray(json: String, key: String): List<String> {
      val body = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]")
        .find(json)?.groupValues?.get(1) ?: return emptyList()
      return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(body)
        .map { it.groupValues[1] }.toList()
    }

    /** `@FunctionKeyMeta(key=...)` values on the class's methods: the `startRestartGroup` keys. */
    fun functionKeyMetaKeys(classBytes: ByteArray): List<Int> {
      val keys = ArrayList<Int>()
      try {
        ClassReader(classBytes).accept(
          object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): MethodVisitor =
              object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(annDesc: String?, visible: Boolean): AnnotationVisitor? {
                  if (annDesc != FUNCTION_KEY_META_DESC) return null
                  return object : AnnotationVisitor(Opcodes.ASM9) {
                    override fun visit(elemName: String?, value: Any?) {
                      if (elemName == "key" && value is Int) keys.add(value)
                    }
                  }
                }
              }
          },
          ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
      } catch (_: Exception) {
        // Not a class file, or unreadable: no keys.
      }
      return keys
    }
  }
}

// ── The JVM leg's stage clock ───────────────────────────────────────────────────────────────────────
//
// Mirrors the iOS leg's instrument (`IOS_STAGE_TIMING_HEAD`): the same `k=<long>` grammar, the same "an
// unmeasured segment has no key" rule, the same `quiet` level, the same head outside the `hotReload:` family,
// so one reader can serve both. Where it differs from iOS, the reason is stated at the declaration.

/**
 * The stage marker's head on the Android leg.
 *
 * Outside the `hotReload:` family on purpose, like `hotswan-ios:`: everything under `hotReload:` is scraped by
 * the IDE's outcome parser, and a purely diagnostic line must not look like a verdict. It also keeps
 * [HotReloadMarkers] the single home of the outcome family, which `HotReloadMarkerContractTest` enforces.
 *
 * Logged at `quiet` because the IDE always passes `-q` and other callers pass no level flag; `quiet` is the
 * only level all of them see.
 *
 * Pure ASCII, like every other head here, so a charset round-trip cannot break matching.
 */
internal const val ANDROID_STAGE_TIMING_HEAD: String = "hotswan-android: stages "

/**
 * The same marker's head on the desktop leg. The leg is named in the head, not a suffix.
 *
 * One [HotReloadTask] serves both legs (`leg = if (useAdbForwarding) ANDROID else DESKTOP`). The iOS reader
 * this grammar mirrors aggregates every line under one head by summing, so two legs under a single head would
 * silently add the desktop leg's milliseconds to the Android leg's. A distinct head makes that impossible.
 *
 * The `applied` marker names its leg in a suffix for a compatibility reason (a contiguous literal plus
 * `(\d+)` regex the IDE already ships) that does not apply here.
 */
internal const val DESKTOP_STAGE_TIMING_HEAD: String = "hotswan-desktop: stages "

/** The head for this leg, from the same discriminator the receipt's [ReceiptLegKind] uses. */
internal fun reloadStageTimingHead(useAdbForwarding: Boolean): String =
  if (useAdbForwarding) ANDROID_STAGE_TIMING_HEAD else DESKTOP_STAGE_TIMING_HEAD

/** The stage names [ReloadStageMarks] accumulates under. Not all of them appear on every reload. */
internal object ReloadStage {

  /** The `classDirs.files` walk: every `.class` this module's extract produced, gathered from disk. */
  const val COLLECT: String = "collect"

  /**
   * Deciding where this push goes and who answers there: the cached port resolution, the `adb forward`
   * spawn, the unroutable refusal, the heartbeat identity probe, endpoint recovery, and the wrong-app gate.
   */
  const val ROUTE: String = "route"

  /**
   * The four thinning passes (cross-module, app-own, already-refused memo, held-class query) plus the
   * `-Dhotswan.only` filter. The held-class pass makes a socket round trip of its own, which is why this is
   * worth a key.
   */
  const val THIN: String = "thin"

  /** Reading and Base64-encoding the surviving classes and deriving the `@FunctionKeyMeta` group keys. */
  const val ENCODE: String = "encode"

  /** The socket round trip: the host-side bracket around the device's own install. */
  const val PUSH: String = "push"

  /** [confirmRender]: the post-reload wait for the app's own render verdict. */
  const val SETTLE: String = "settle"
}

/**
 * A wall clock per stage for a linear task action, recording only the stages that ran.
 *
 * Not `IosStageClock`, which is a bracket clock (`time(stage) { ... }`) for actions whose stages are separate
 * expressions. [HotReloadTask.pushLeg] is one long straight line in which every stage declares locals the next
 * one reads, so a bracket would mean restructuring the reload to measure it. This marks phase boundaries
 * instead: [enter] closes whatever was running and opens the next, so a stage costs one statement and no
 * existing line moves (the same shape as `BytecodeExtractorTask`'s `mark(n)`).
 *
 * A stage nobody entered has no entry and [millis] returns `null` for it, never `0`: `settle=0` would read as
 * "the settle is free", while an absent key reads as "not measured here". A stage that ran in under a
 * millisecond legitimately reports `0`.
 *
 * [legStages] closes the phase in flight before reading, so a leg that threw mid-phase still attributes what
 * that phase spent; failing reloads are the ones whose time a reader most wants attributed.
 */
internal class ReloadStageMarks(private val nanoTime: () -> Long = System::nanoTime) {

  private val totalNanos = LinkedHashMap<String, Long>()
  private var openStage: String? = null
  private var openedAt: Long = 0L

  /** Closes the phase in flight (if any) and starts attributing to [stage]. */
  fun enter(stage: String) {
    close()
    openStage = stage
    openedAt = nanoTime()
  }

  /**
   * Closes the phase in flight, attributing its wall time. Idempotent and a no-op when nothing is open, so
   * it is safe at a boundary some paths reach twice and others never reach.
   */
  fun close() {
    val stage = openStage ?: return
    openStage = null
    totalNanos[stage] = (totalNanos[stage] ?: 0L) + (nanoTime() - openedAt)
  }

  /** This stage's accumulated milliseconds, or `null` when it never ran. */
  fun millis(stage: String): Long? = totalNanos[stage]?.let { it / 1_000_000L }
}

/**
 * One JVM reload leg's stages as numbers. Every field except [startedAtUnixMs] and [taskMs] is nullable and
 * absent when the stage did not run; see [ReloadStageMarks].
 *
 * @property startedAtUnixMs when the task action began, on the wall clock, so a reader can subtract it from
 *   its own launch stamp to recover everything Gradle did before this task. An absolute stamp, never a
 *   duration: a multi-module reload runs one task per module, and a reader aggregating them must take the
 *   minimum of this field, never the sum.
 * @property taskMs the whole action's wall time, so the reader can see what the named stages do not cover
 *   (the fingerprint promotion and the delivery ledger live in that residual).
 * @property firstTaskAtUnixMs the earliest task start of the whole invocation; also an absolute stamp,
 *   aggregated by minimum.
 */
internal data class AndroidLegStages(
  val startedAtUnixMs: Long,
  val taskMs: Long,
  val collectMs: Long? = null,
  val routeMs: Long? = null,
  val thinMs: Long? = null,
  val encodeMs: Long? = null,
  val pushMs: Long? = null,
  val settleMs: Long? = null,
  val firstTaskAtUnixMs: Long? = null,
  val knMs: Long? = null,
  val linkMs: Long? = null,
  val upstreamOtherMs: Long? = null,
)

/**
 * Reduces this leg's marks, plus the build's upstream split, to the record the line is built from.
 *
 * [upstream] comes from [iosUpstreamSplit], which is leg-agnostic except for its name matching:
 *
 *  - `link...Framework...` is a Kotlin/Native task that never exists on this leg, so the split returns `0`
 *    (`sumOf` over no matches), not `null`. Rendered as `link=0` it would claim the link was free. The
 *    absence of a task is not a measurement of zero, so such a term is dropped to `null` and leaves the
 *    line, like the stage keys.
 *  - `compileKotlin*` matches KMP's `compileKotlinJvm` (so a desktop or shared-module compile is priced)
 *    but not AGP's `compile<Variant>Kotlin`, so on a plain Android build `kn` is absent and
 *    [upstreamOtherMs] is the whole task-execution span. Naming Android-side terms would need a change to
 *    the matcher, which lives with the iOS task.
 *
 * Calls `close()` first; see [ReloadStageMarks].
 */
internal fun ReloadStageMarks.legStages(
  startedAtUnixMs: Long,
  taskNanos: Long,
  upstream: AndroidLegStages? = null,
): AndroidLegStages {
  close()
  return AndroidLegStages(
    startedAtUnixMs = startedAtUnixMs,
    taskMs = taskNanos / 1_000_000L,
    collectMs = millis(ReloadStage.COLLECT),
    routeMs = millis(ReloadStage.ROUTE),
    thinMs = millis(ReloadStage.THIN),
    encodeMs = millis(ReloadStage.ENCODE),
    pushMs = millis(ReloadStage.PUSH),
    settleMs = millis(ReloadStage.SETTLE),
    firstTaskAtUnixMs = upstream?.firstTaskAtUnixMs,
    knMs = upstream?.knMs?.takeIf { it > 0L },
    linkMs = upstream?.linkMs?.takeIf { it > 0L },
    upstreamOtherMs = upstream?.upstreamOtherMs,
  )
}

/**
 * Adapts [iosUpstreamSplit]'s record onto this leg's, so upstream attribution has one implementation for
 * the whole build.
 *
 * Returns `null` when the listener delivered nothing: `TaskFinishEvent` delivery is asynchronous (see
 * `HotReloadReceiptRecorder.taskWallsSnapshot`), and a missing entry is "not measured", never zero.
 */
internal fun androidUpstreamSplit(
  taskWalls: Map<String, LongArray>,
  thisTaskPath: String,
  thisTaskStartedAtUnixMs: Long,
): AndroidLegStages? {
  val split = iosUpstreamSplit(taskWalls, thisTaskPath, thisTaskStartedAtUnixMs)
  val firstTask = split.firstTaskAtUnixMs ?: return null
  return AndroidLegStages(
    startedAtUnixMs = 0L,
    taskMs = 0L,
    firstTaskAtUnixMs = firstTask,
    knMs = split.knMs,
    linkMs = split.linkMs,
    upstreamOtherMs = split.upstreamOtherMs,
  )
}

/**
 * The stage segments, from one record, so the marker and the receipt cannot disagree. The stdout line is
 * this string behind [reloadStageTimingHead]; the receipt's `stages` field is this string alone.
 *
 * Every key is a duration in milliseconds or an absolute epoch stamp, nothing else. The iOS line has one
 * exception (`deltabytes=`), which a reader summing its keys would turn into nonsense. This line carries no
 * byte-count key: the push's size is already on the `hotReload → host:port ... push=<size>` line.
 * `start=` and `firsttask=` are absolute stamps, so a reader aggregating several lines must take their
 * minimum; a sum of epoch milliseconds is meaningless.
 *
 * A stage that did not run has no key, never `0`: absent means "not measured", `0` means "measured, under a
 * millisecond".
 */
internal fun androidStageSegments(stages: AndroidLegStages): String = buildString {
  append("v=1")
  append(" start=").append(stages.startedAtUnixMs)
  append(" task=").append(stages.taskMs)
  stages.firstTaskAtUnixMs?.let { append(" firsttask=").append(it) }
  stages.knMs?.let { append(" kn=").append(it) }
  stages.linkMs?.let { append(" link=").append(it) }
  stages.upstreamOtherMs?.let { append(" upstreamother=").append(it) }
  // In the order the reload spends them.
  stages.collectMs?.let { append(" collect=").append(it) }
  stages.routeMs?.let { append(" route=").append(it) }
  stages.thinMs?.let { append(" thin=").append(it) }
  stages.encodeMs?.let { append(" encode=").append(it) }
  stages.pushMs?.let { append(" push=").append(it) }
  stages.settleMs?.let { append(" settle=").append(it) }
}

/**
 * Closes out one reload leg from its `finally` without letting the instrument change the outcome.
 *
 *  - [diagnose] derives the stage numbers and attaches them to the receipt draft. It runs before [record]
 *    (which serializes the draft), so it is wrapped and any throw is swallowed.
 *  - [record] hands the draft to the recorder. It is the only unwrapped call, and nothing that can throw
 *    may run before it.
 *  - [emit] prints the line, wrapped for the same reason as [diagnose].
 *
 * A throw from a diagnostic before `record(...)` would leave the leg out of the receipt, indistinguishable
 * from `receiptLegsToPublish`'s zero-legs fallback, so a healthy reload would look broken. Unwinding from
 * the `catch` above, the same throw would also replace the user's real failure with the diagnostic's. The
 * rule: instrumentation may never change an outcome. `HotReloadIosTask` enforces it by ordering (receipt
 * first, diagnostic after in a `runCatching`), which works there because nothing it prints goes into the
 * receipt. This leg's line does go into the receipt, so both instrument halves are insulated instead, and
 * `record()` runs on every path.
 */
internal fun completeReloadLeg(diagnose: () -> Unit, record: () -> Unit, emit: () -> Unit) {
  runCatching { diagnose() }
  record()
  runCatching { emit() }
}
