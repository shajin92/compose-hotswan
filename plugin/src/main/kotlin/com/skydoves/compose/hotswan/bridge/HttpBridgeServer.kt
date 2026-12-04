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
package com.skydoves.compose.hotswan.bridge

import com.skydoves.compose.hotswan.AppIdDetection
import com.intellij.openapi.project.Project
import com.skydoves.compose.hotswan.DESKTOP_INTERPRETER_PORT
import com.skydoves.compose.hotswan.HotReloadService
import com.skydoves.compose.hotswan.HotSwanPluginLog
import com.skydoves.compose.hotswan.HotSwanService
import com.skydoves.compose.hotswan.HotSwanSettings
import com.skydoves.compose.hotswan.LogEntry
import com.skydoves.compose.hotswan.ReloadState
import com.skydoves.compose.hotswan.SIMCTL_TIMEOUT_MS
import com.skydoves.compose.hotswan.reloadEvidenceForRequest
import com.skydoves.compose.hotswan.reloadEvidenceJson
import com.skydoves.compose.hotswan.isIosPseudoSerial
import com.skydoves.compose.hotswan.device.runCommandBounded
import com.skydoves.compose.hotswan.ReloadOutcome
import com.skydoves.compose.hotswan.outcomeForRequest
import com.skydoves.compose.hotswan.pickAdbSerialOrNull
import com.skydoves.compose.hotswan.reloadHasStarted
import com.skydoves.compose.hotswan.reloadWaitIsOver
import com.skydoves.compose.hotswan.planReloadTargets
import com.skydoves.compose.hotswan.readIosServerPortFile
import com.skydoves.compose.hotswan.IosBundleIdSource
import com.skydoves.compose.hotswan.IosUnsupportedFeature
import com.skydoves.compose.hotswan.iosUnsupportedFeatureRefusal
import com.skydoves.compose.hotswan.resolveIosBundleId
import com.skydoves.compose.hotswan.simctlIosAppDataContainer
import com.skydoves.compose.hotswan.simctlIosListApps
import com.skydoves.compose.hotswan.stats.ReloadHealth
import com.skydoves.compose.hotswan.stats.ReloadHealthClient
import com.skydoves.compose.hotswan.timeline.AfterAnchor
import com.skydoves.compose.hotswan.timeline.VISIBLY_CHANGED_PERCENT
import com.skydoves.compose.hotswan.timeline.afterAnchorCaveat
import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors

class HttpBridgeServer(private val project: Project) {

  private var server: GuardedHttpServer? = null
  private val logBuffer = ConcurrentLinkedDeque<LogEntry>()

  val port: Int get() = server?.port ?: 0

  /** This session's access token, published in `.hotswan/bridge.json`; null until [start]. */
  val token: String? get() = server?.token

  /** The palette page's narrower token, carried in its URL; null until [start]. See [BridgeAuth]. */
  val paletteToken: String? get() = server?.paletteToken

  fun addLogEntry(entry: LogEntry) {
    logBuffer.addLast(entry)
    while (logBuffer.size > MAX_LOG_ENTRIES) logBuffer.pollFirst()
  }

  fun start() {
    if (server != null) return
    // Every route goes through GuardedHttpServer.createContext, which checks Host, Origin and the token.
    val httpServer = GuardedHttpServer.bindLoopback(onFailure = HotSwanPluginLog::warn)

    httpServer.createContext("/api/status") { exchange -> handle(exchange) { handleStatus() } }
    httpServer.createContext("/api/devices") { exchange -> handle(exchange) { handleDevices() } }
    httpServer.createContext("/api/screenshot") { exchange -> handle(exchange) { handleScreenshot() } }
    httpServer.createContext("/api/reload") { exchange -> handle(exchange) { handleReload(exchange) } }
    httpServer.createContext("/api/build-and-install") { exchange -> handle(exchange) { handleBuildAndInstall() } }
    httpServer.createContext("/api/logs") { exchange -> handle(exchange) { handleLogs(exchange) } }
    httpServer.createContext("/api/device-logs") { exchange -> handle(exchange) { handleDeviceLogs(exchange) } }
    httpServer.createContext("/api/stats") { exchange -> handle(exchange) { handleStats() } }
    httpServer.createContext("/api/reload-health") { exchange -> handle(exchange) { handleReloadHealth() } }
    httpServer.createContext("/api/snapshots") { exchange -> handle(exchange) { handleSnapshots() } }
    httpServer.createContext("/api/snapshots/diff") { exchange -> handle(exchange) { handleSnapshotDelta(exchange) } }
    httpServer.createContext("/api/start") { exchange -> handle(exchange) { handleStart() } }
    httpServer.createContext("/api/stop") { exchange -> handle(exchange) { handleStop() } }
    httpServer.createContext("/api/select-snapshot") { exchange -> handle(exchange) { handleSelectSnapshot(exchange) } }
    httpServer.createContext("/api/decision-history") { exchange -> handle(exchange) { handleDecisionHistory() } }
    httpServer.createContext("/api/clear-decisions") { exchange -> handle(exchange) { handleClearDecisions() } }
    httpServer.createContext("/api/start-snapshot") { exchange -> handle(exchange) { handleStartSnapshot() } }
    httpServer.createContext("/api/stop-snapshot") { exchange -> handle(exchange) { handleStopSnapshot() } }
    httpServer.createContext("/api/select-devices") { exchange -> handle(exchange) { handleSelectDevices(exchange) } }
    httpServer.createContext("/api/connected-devices") { exchange -> handle(exchange) { handleConnectedDevices() } }
    httpServer.createContext("/api/inspector") { exchange -> handle(exchange) { handleInspector() } }
    httpServer.createContext("/api/semantics") { exchange -> handle(exchange) { handleSemantics() } }
    httpServer.createContext("/api/input/click") { exchange -> handle(exchange) { handleInputClick(exchange) } }
    httpServer.createContext("/api/input/longclick") { exchange -> handle(exchange) { handleInputLongClick(exchange) } }
    httpServer.createContext("/api/input/type") { exchange -> handle(exchange) { handleInputType(exchange) } }
    httpServer.createContext("/api/input/scroll") { exchange -> handle(exchange) { handleInputScroll(exchange) } }
    httpServer.createContext("/api/input/scrolltoindex") { exchange -> handle(exchange) { handleInputScrollToIndex(exchange) } }
    httpServer.createContext("/api/run-preview") { exchange -> handle(exchange) { handleRunPreview(exchange) } }
    httpServer.createContext("/api/capture-previews") { exchange -> handle(exchange) { handleCapturePreviews() } }

    // Forwards `exchange` so the request body (`axes` such as `spacing`, `variantCount`, `scopeFile`,
    // `scopeFunction`) is read.
    httpServer.createContext("/api/palette/explore") { exchange -> handle(exchange) { handlePaletteExplore(exchange) } }
    httpServer.createContext("/api/palette/show") { exchange -> handle(exchange) { handlePaletteShow(exchange) } }
    httpServer.createContext("/api/palette/session") { exchange -> handle(exchange) { handlePaletteSession() } }
    httpServer.createContext("/api/palette/status") { exchange -> handle(exchange) { handlePaletteSession() } }
    httpServer.createContext("/api/palette/preview") { exchange -> handle(exchange) { handlePalettePreview(exchange) } }
    httpServer.createContext("/api/palette/apply") { exchange -> handle(exchange) { handlePaletteApply(exchange) } }
    httpServer.createContext("/api/palette/reset") { exchange -> handle(exchange) { handlePaletteReset() } }
    httpServer.createContext("/api/palette/screenshot") { exchange -> handlePaletteScreenshot(exchange) }
    httpServer.createContext("/palette") { exchange -> handlePaletteWebAsset(exchange) }

    httpServer.start(Executors.newFixedThreadPool(4))
    server = httpServer
  }

  fun stop() {
    server?.stop()
    server = null
  }

  private fun handle(exchange: HttpExchange, handler: () -> String) {
    try {
      val result = handler()
      sendResponse(exchange, 200, result)
    } catch (e: Exception) {
      sendResponse(exchange, 500, """{"error":${escapeJson(e.message ?: "Internal error")}}""")
    }
  }

  private fun sendResponse(exchange: HttpExchange, code: Int, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
    exchange.sendResponseHeaders(code, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  private fun handleStatus(): String {
    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)

    // All four device fields answer from one enumeration, so this endpoint and `/api/connected-devices` cannot
    // disagree about the same session. (`service.deviceBridge` is a stateless adb helper with no connection state
    // to ask.)
    val attached = attachedTargets(service)
    val selected = settings.getSelectedSerials().filter { it.isNotBlank() }
    val rows = if (selected.isEmpty()) attached.map { it.serial } else selected
    val connectedCount = rows.count { serial -> attached.any { it.serial == serial } }

    val emulatorRunning = attached.any { !isIosPseudoSerial(it.serial) }
    val appInstalled = service.appPackageNameOrDetect().isNotEmpty()
    val hotswanActive = service.state != ReloadState.IDLE

    return buildJsonObject {
      put("state", service.state.name)
      put("emulatorRunning", emulatorRunning)
      put("appInstalled", appInstalled)
      put("hotswanActive", hotswanActive)
      // "At least one selected target is attached", not "your app is reachable", which only /api/reload-health can
      // answer.
      put("connected", connectedCount > 0)
      put("snapshotCapturing", service.snapshotManager.isCapturing)
      put("deviceSerials", settings.deviceSerials)
      put("connectedDevices", connectedCount)
      put("totalDevices", rows.size)
      put("appPackageName", settings.appPackageName)
      service.appPackageNameUnknownHint()?.let { put("appPackageNameUnknown", it) }
      put("buildVariant", settings.buildVariant)
      put("appModulePath", settings.appModulePath)
    }
  }

  private fun handleDevices(): String {
    val service = HotSwanService.getInstance(project)
    // Use a temporary DeviceBridge if the service has not started.
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}
    val devices = bridge.listDevicesDetailed()
    // Booted simulators join the same flat serial namespace the tool window uses (`iossim:<UDID>`), so an MCP agent
    // can discover an iOS target here and select it via /api/select-devices. Listed after adb devices; empty on a
    // non-mac host or a simctl failure.
    val simulators = runCatching { bridge.listBootedSimulators() }.getOrDefault(emptyList())

    return buildJsonArray {
      for (device in devices + simulators) {
        addObject {
          put("serial", device.serial)
          put("model", device.model)
          put("displayName", device.displayName)
        }
      }
    }
  }

  private fun handleScreenshot(): String {
    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}

    // A pseudo-serial (`desktop`) or `""` (no `-s`, so whatever device is attached) would be the wrong answer to
    // "screenshot the target", so a session with no real device gets an explicit error.
    val serial = pickAdbSerialOrNull(emptyList(), settings.getSelectedSerials())
    if (serial == null) {
      // iOS leg: no adb device selected, but a simulator may be. Capture host-side via
      // `xcrun simctl io <udid> screenshot`; the simulator's screen belongs to the host, so no frame channel is
      // needed.
      val leg = iosAgentLegs().firstOrNull() ?: return NO_ADB_DEVICE_ERROR
      val simBytes = captureIosSimScreenshot(leg.udid)
        ?: return """{"error":"could not capture the iOS simulator screenshot — is the simulator booted?"}"""
      return storeScreenshotReply(service, settings, simBytes, target = leg.label)
    }
    val bytes = bridge.captureScreenshot(serial)
      ?: return """{"error":"Failed to capture screenshot"}"""
    return storeScreenshotReply(service, settings, bytes, target = null)
  }

  /**
   * Stores captured [bytes] as a snapshot and builds the `/api/screenshot` reply, shared by the adb and iOS legs
   * (same shape; the iOS leg adds a `target` annotation).
   */
  private fun storeScreenshotReply(
    service: HotSwanService,
    settings: HotSwanSettings,
    bytes: ByteArray,
    target: String?,
  ): String {
    // Auto-set the snapshot dir if not configured.
    ensureSnapshotDir(settings)

    // A bare screenshot is one image with no "before". The reason is filed with the snapshot so
    // `/api/snapshots/diff` on this id explains the working flow instead of only saying there is no image pair.
    val snapshotEntry = service.snapshotManager.addSnapshot(
      screenshotBytes = bytes,
      changedFiles = emptyList(),
      diffs = emptyMap(),
      classCount = 0,
      compileTimeMs = 0L,
      beforeSkipReason = STANDALONE_SCREENSHOT_REASON,
    )

    return buildJsonObject {
      put("screenshotPath", snapshotEntry?.screenshotFile ?: "")
      put("snapshotId", snapshotEntry?.id ?: -1)
      if (target != null) put("target", target)
    }
  }

  private fun handleReload(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val files = parseJsonStringArray(body, "files")
    if (files.isEmpty()) return """{"error":"No files specified"}"""

    val service = HotSwanService.getInstance(project)
    if (service.state == ReloadState.IDLE) {
      return """{"error":"HotSwan is not running. Call /api/start first."}"""
    }

    // The before/after pair this reload will be verifiable by. A bridge-driven reload files its pair even if no
    // snapshot directory is configured (the same auto-default `/api/screenshot` applies). The "before" capture starts
    // here, ahead of everything below: it must finish sampling before the reload reaches the device, and the VFS
    // refresh plus the reload's preamble give it a head start. It still has to prove the ordering
    // ([HotSwanService.captureSnapshotPair]).
    ensureSnapshotDir(HotSwanSettings.getInstance(project))
    service.armBeforeScreenshot()

    // Refresh the IntelliJ VFS to pick up external file edits (CLI, other editors); otherwise Gradle compiles stale
    // cached content.
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
      com.intellij.openapi.vfs.VirtualFileManager.getInstance().syncRefresh()
    }

    // Suppress the watcher for this reload's files only, so their refreshed writes do not start a duplicate reload
    // while a human's save of any other file still reloads. Bounded by the endpoint's own wait, and cleared when it
    // returns. It does not suppress the snapshot pair (see [HotSwanService.bridgeDrivenReload]), which
    // `hotswan_screen_delta` needs.
    service.fileWatcher?.suppress(
      files.map { bridgeFileAbsolutePath(it, project.basePath) },
      System.currentTimeMillis() + BRIDGE_RELOAD_SUPPRESSION_MS,
    )
    service.bridgeDrivenReload = true

    // Taken before the trigger: `triggerReload` only dispatches a coroutine, and the freshness test below must be
    // anchored to the moment the request began.
    val startTime = System.currentTimeMillis()
    service.triggerReload(files)

    // Wait for the reload to start, then to finish. Waiting only for "a terminal state" would exit on the first tick,
    // seeing the WATCHING the service was already in. See [reloadHasStarted].
    val timeoutMs = 60_000L
    var startObserved = false
    while (System.currentTimeMillis() - startTime < timeoutMs) {
      val state = service.state
      val outcomeIsFresh = outcomeForRequest(service.lastReloadResult, startTime) != null
      if (reloadWaitIsOver(startObserved, state, outcomeIsFresh)) break
      startObserved = startObserved || reloadHasStarted(state, outcomeIsFresh)
      Thread.sleep(200)
    }

    // The structured outcome the reload coroutine recorded, so an external caller learns what happened, not just a
    // success bit. Every field comes from the pure [reloadApiResponse], which does its own [outcomeForRequest]
    // filtering, so the filter cannot be dropped at this call site.
    val reload = reloadApiResponse(service.lastReloadResult, startTime)
    // The id that makes `hotswan_screen_delta` reachable. The after-shot is taken by the reload coroutine (capture
    // delay plus one screencap), so the id exists shortly after the reload's terminal state; wait for it here rather
    // than making the agent poll. Read before `bridgeDrivenReload` is cleared, since that flag licenses the pair.
    val snapshotId = service.awaitReloadSnapshotId(SNAPSHOT_PAIR_WAIT_MS)

    service.bridgeDrivenReload = false
    service.fileWatcher?.clearSuppression()

    return buildJsonObject {
      put("success", reload.success)
      put("state", service.state.name)
      put("health", reload.health)
      put("reloadedCount", reload.reloadedCount)
      put("nothingApplied", reload.nothingApplied)
      put("partialReinstall", reload.partialReinstall)
      put("restartRequired", reload.restartRequired)
      put("fastPath", reload.fastPath)
      put("message", reload.message)
      // The contract an agent can act on: reload, then snapshotId, then /api/snapshots/diff. `-1` means no pair for
      // this reload, which the sibling field explains; never an id that would 404 or diff the previous reload.
      put("snapshotId", snapshotId ?: -1)
      if (snapshotId == null) put("snapshotNote", NO_SNAPSHOT_PAIR_NOTE)
      // The reload's own evidence, structured. `literalPatchVerdict` derives from the device's render-confirm reply
      // whether the settle record belongs to this reload, whether the recomposer went idle or hit its poll cap, and
      // how many patched keys a compiler-emitted wrapper actually read in the running composition: "the map was
      // written" versus "the screen consumed it". `reloadEvidenceForRequest` owns the freshness and fast-path gates
      // and emits nothing when they fail.
      putRaw(
        "evidence",
        reloadEvidenceJson(
          reloadEvidenceForRequest(
            HotReloadService.getInstance(project).lastReloadEvidence,
            startTime,
            reload.fastPath,
          ),
        ),
      )
    }
  }

  /** Auto-configures the snapshot directory the way `/api/screenshot` does. */
  private fun ensureSnapshotDir(settings: HotSwanSettings) {
    if (settings.timelineScreenshotDir.isEmpty()) {
      settings.timelineScreenshotDir = File(project.basePath ?: "", "snapshots").absolutePath
    }
  }

  private fun handleBuildAndInstall(): String {
    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)
    val basePath = project.basePath ?: return """{"error":"No project base path"}"""

    val gradlew = File(basePath, if (System.getProperty("os.name").lowercase().contains("windows")) "gradlew.bat" else "gradlew")
    if (!gradlew.exists()) return """{"error":"gradlew not found"}"""

    val modulePath = settings.appModulePath
    val process = ProcessBuilder(
      gradlew.absolutePath, "$modulePath:assembleDebug",
    ).directory(File(basePath)).redirectErrorStream(true).start()

    val output = process.inputStream.bufferedReader().readText()
    val completed = process.waitFor(300, java.util.concurrent.TimeUnit.SECONDS)
    if (!completed) {
      process.destroyForcibly()
      return """{"error":"Build timed out"}"""
    }

    if (process.exitValue() != 0) {
      return buildJsonObject {
        put("success", false)
        put("error", "Build failed")
        put("output", output.takeLast(2000))
      }
    }

    // Find the APK and install it.
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}
    val variant = settings.buildVariant.ifEmpty { "debug" }
    val apkFile = findLocalApkFile(basePath, modulePath, variant)

    if (apkFile == null || !apkFile.exists()) {
      return """{"error":"APK not found after build"}"""
    }

    // Install through the device bridges, or fall back to the selected adb device.
    var installed = false
    for ((serial, b) in service.deviceBridges) {
      if (b.installApk(apkFile, serial)) installed = true
    }
    if (!installed && service.deviceBridges.isEmpty()) {
      // An APK install is Android-only: a pseudo-serial must not reach `adb -s`, and `""` would install onto an
      // arbitrary attached device.
      val serial = pickAdbSerialOrNull(emptyList(), settings.getSelectedSerials())
        ?: return NO_ADB_DEVICE_ERROR
      installed = bridge.installApk(apkFile, serial)
    }
    if (!installed) {
      return buildJsonObject {
        put("success", false)
        put("error", "APK install failed")
        put("apkPath", apkFile.absolutePath)
      }
    }

    // Launch the app after installation. The build just wrote the APK's metadata, so a missing ID can be read now.
    val packageName = service.appPackageNameOrDetect()
    // Force-stop and monkey-launch are adb, so they need a real device; `null` (Desktop-only) means nothing to launch.
    val restartSerial = pickAdbSerialOrNull(emptyList(), settings.getSelectedSerials())
    val launched = if (packageName.isNotEmpty() && restartSerial != null) {
      try {
        val resolvedPkg = runBlocking { bridge.restartApp(packageName, restartSerial) }
        if (resolvedPkg != packageName) settings.appPackageName = resolvedPkg
        true
      } catch (_: Exception) { false }
    } else false

    // Auto-start HotSwan after a successful build, install and launch.
    if (launched && service.state == ReloadState.IDLE) {
      service.start()
    }

    return buildJsonObject {
      put("success", true)
      put("apkPath", apkFile.absolutePath)
      put("appLaunched", launched)
      put("packageName", settings.appPackageName)
      if (packageName.isEmpty()) put("notLaunchedBecause", AppIdDetection.UNKNOWN_REMEDY)
      put("state", service.state.name)
    }
  }

  private fun handleLogs(exchange: HttpExchange): String {
    val query = exchange.requestURI.query ?: ""
    val count = query.split("&").firstOrNull { it.startsWith("count=") }
      ?.substringAfter("=")?.toIntOrNull() ?: 50

    val logs = logBuffer.toList().takeLast(count)
    return buildJsonArray {
      for (entry in logs) {
        addObject {
          put("timestamp", entry.timestamp)
          put("message", entry.message)
          put("isError", entry.isError)
          put("isWarning", entry.isWarning)
          put("isSuccess", entry.isSuccess)
        }
      }
    }
  }

  /**
   * `/api/device-logs`: the device's log, which [handleLogs] does not carry (its `logBuffer` holds only strings
   * HotSwan composed). See `DeviceLogs.kt` for the legs, their bounds and why the Desktop leg is a refusal.
   *
   * Routing is [planReloadTargets]'s, as for `/api/reload-health`, so this endpoint reports on exactly the legs the
   * reload pushes to. One exception: an explicit `?target=` is honoured even when that leg is not selected, so
   * "read the iOS log" gets [IOS_NO_SIMULATOR_REFUSAL], which names what to select, rather than an empty `legs`.
   */
  private fun handleDeviceLogs(exchange: HttpExchange): String {
    // `rawQuery`, not `query`: `URI.getQuery()` is already percent-decoded, so `?filter=Foo%26Bar` would arrive as
    // `filter=Foo&Bar` and split at the `&` the caller encoded, and `?filter=x%26count%3D1` would inject a `count`.
    // [parseDeviceLogQuery] splits first and decodes once.
    val query = parseDeviceLogQuery(exchange.requestURI.rawQuery ?: "")
    query.rejection?.let { return it }

    val settings = HotSwanSettings.getInstance(project)
    val plan = planReloadTargets(settings.getSelectedSerials())
    val explicit = query.target
    val legs = mutableListOf<DeviceLogLeg>()
    // A leg this session's selection does not contain is reported as skipped, so "not in your selection" and
    // "checked, nothing there" are distinguishable.
    val skipped = mutableListOf<String>()
    if (explicit == DeviceLogTarget.ALL) {
      if (!plan.includeAndroid) skipped += "android"
      if (plan.iosUdids.isEmpty()) skipped += "ios"
      if (!plan.includeDesktop) skipped += "desktop"
    }

    if (explicit == DeviceLogTarget.ANDROID || (explicit == DeviceLogTarget.ALL && plan.includeAndroid)) {
      legs += androidDeviceLogLeg(settings, query)
    }
    if (explicit == DeviceLogTarget.IOS || explicit == DeviceLogTarget.ALL) {
      // Not [iosAgentLegs]: each leg it builds resolves a reload-server port, which costs up to two bounded `simctl`
      // spawns per simulator. A log read needs no port; the UDIDs and the label come from [planReloadTargets].
      if (plan.iosUdids.isEmpty()) {
        // Only when the caller asked for iOS: on `target=all` an absent simulator is just a leg this session lacks.
        if (explicit == DeviceLogTarget.IOS) {
          legs += DeviceLogLeg("ios", "ios", available = false, reason = IOS_NO_SIMULATOR_REFUSAL)
        }
      } else {
        // `distinct()` because `planReloadTargets` does not dedupe: the same `iossim:<UDID>` listed twice would give
        // two identical legs and a second `simctl` spawn.
        for (udid in plan.iosUdids.distinct()) {
          legs += readIosDeviceLog(udid, iosReloadHealthTargetLabel(udid), query)
        }
      }
    }
    if (explicit == DeviceLogTarget.DESKTOP || (explicit == DeviceLogTarget.ALL && plan.includeDesktop)) {
      legs += desktopDeviceLogLeg()
    }
    return renderDeviceLogsJson(query, legs, skipped)
  }

  /**
   * The Android leg's device-side inputs, resolved through the plumbing that owns each: [pickAdbSerialOrNull] for
   * the target, [HotReloadService.resolveAdbPath] for the binary, [HotSwanSettings.appPackageName] for the id, and
   * `DeviceBridge.findRunningPackage` for the applicationIdSuffix recovery.
   *
   * The serial is resolved first and short-circuits: `resolveAdbPath` may shell out to `which adb`, and a
   * Desktop/iOS-only session must not pay for a binary it has no device for.
   */
  private fun androidDeviceLogLeg(settings: HotSwanSettings, query: DeviceLogQuery): DeviceLogLeg {
    val serial = pickAdbSerialOrNull(emptyList(), settings.getSelectedSerials())
      ?: return readAndroidDeviceLog(adbPath = null, serial = null, packageName = "", query = query)
    val bridge = HotSwanService.getInstance(project).deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}
    return readAndroidDeviceLog(
      adbPath = HotReloadService.getInstance(project).resolveAdbPath(),
      serial = serial,
      packageName = HotSwanService.getInstance(project).appPackageNameOrDetect(),
      query = query,
      resolveInstalledPackage = { pkg ->
        runCatching { bridge.findRunningPackage(pkg, serial) }.getOrNull()
      },
    )
  }

  private fun handleSnapshots(): String {
    val service = HotSwanService.getInstance(project)
    val snapshots = service.snapshotManager.getSnapshots()
    return buildJsonArray {
      for (snap in snapshots) {
        addObject {
          put("id", snap.id)
          put("timestamp", snap.timestamp)
          put("screenshotFile", snap.screenshotFile)
          put("beforeScreenshotFile", snap.beforeScreenshotFile)
          // Lets a caller pick a diffable id without probing each one: `hasPair` is `/api/snapshots/diff`'s own
          // precondition, and the reason and anchor decide what its answer is worth.
          put("hasPair", snap.beforeScreenshotFile.isNotEmpty() && snap.screenshotFile.isNotEmpty())
          put("beforeSkipReason", snap.beforeSkipReason)
          put("afterAnchor", snap.afterAnchor)
          put("classCount", snap.classCount)
          put("compileTimeMs", snap.compileTimeMs)
          putArray("changedFiles", snap.changedFiles)
        }
      }
    }
  }

  /**
   * Serves the latest cached dispatch-counter snapshot to an external caller. The
   * [com.skydoves.compose.hotswan.stats.StatsPoller] polls the device every ~2s and [HotSwanService.lastStatsSnapshot]
   * caches it, so this needs no extra device round trip. `available=false` until the first poll.
   */
  private fun handleStats(): String {
    val service = HotSwanService.getInstance(project)
    val snap = service.lastStatsSnapshot
    val base = if (snap == null) {
      """{"available":false,"reason":"no stats yet — the app may not be connected"}"""
    } else {
      val topN = buildJsonArray {
        for (e in snap.topN) addObject { put("class", e.className); put("count", e.count) }
      }
      buildJsonObject {
        put("available", true)
        put("total", snap.total)
        put("tracked", snap.tracked)
        put("rateHz", service.lastStatsRateHz)
        put("receivedAtMs", snap.receivedAtMs)
        putRaw("topN", topN)
      }
    }
    // The cached poller skips iOS (no JVM stats server there), so for a selected simulator the Kotlin/Native `0x13`
    // counters are polled on demand and appended under `ios`; an Android/Desktop-only reply is unchanged.
    val iosLegs = iosStatsLegsJson() ?: return base
    return spliceIntoJsonObject(base, "\"ios\":$iosLegs")
  }

  /**
   * Pixel delta between a snapshot's before (pre-reload) and after (post-reload) images, so an external caller can
   * verify whether an edit visibly changed the screen and by how much. Uses
   * [com.skydoves.compose.hotswan.timeline.DiffCapture.computeImageDeltaStats]. Failures (no pair, unreadable, size
   * mismatch) return a JSON `error` rather than throwing.
   */
  private fun handleSnapshotDelta(exchange: HttpExchange): String {
    val query = exchange.requestURI.query ?: ""
    val id = Regex("""\bid=(\d+)""").find(query)?.groupValues?.get(1)?.toIntOrNull()
      ?: return """{"error":"Missing or invalid query parameter: id"}"""
    val service = HotSwanService.getInstance(project)
    val snap = service.snapshotManager.getSnapshots().find { it.id == id }
      ?: return """{"error":"Snapshot not found: $id"}"""
    if (snap.beforeScreenshotFile.isEmpty() || snap.screenshotFile.isEmpty()) {
      // The reason travels with the snapshot ([SnapshotEntry.beforeSkipReason]), so the caller learns which part
      // failed: the capture, its ordering against the reload, or an endpoint that never had a before.
      val why = snap.beforeSkipReason.ifEmpty { MISSING_PAIR_UNRECORDED_REASON }
      return buildJsonObject {
        put("error", "Snapshot $id has no before/after image pair")
        put("reason", why)
      }
    }
    val before = runCatching { javax.imageio.ImageIO.read(java.io.File(snap.beforeScreenshotFile)) }.getOrNull()
    val after = runCatching { javax.imageio.ImageIO.read(java.io.File(snap.screenshotFile)) }.getOrNull()
    if (before == null || after == null) {
      return """{"error":"Could not read before/after image files for snapshot $id"}"""
    }
    val delta = com.skydoves.compose.hotswan.timeline.DiffCapture.computeImageDeltaStats(before, after)
      ?: return """{"error":"Image dimensions differ; cannot compute a pixel delta"}"""
    return buildJsonObject {
      put("snapshotId", id)
      put("changedPercent", delta.changedPercent)
      put("changedPixels", delta.changedPixels)
      put("totalPixels", delta.totalPixels)
      put("maxChannelDelta", delta.maxChannelDelta)
      // A flag the caller can branch on: `false` after an "applied" reload suggests the edit did not reach the screen.
      // The threshold is [VISIBLY_CHANGED_PERCENT].
      put("visiblyChanged", delta.changedPercent >= VISIBLY_CHANGED_PERCENT)
      put("visiblyChangedThresholdPercent", VISIBLY_CHANGED_PERCENT)
      // When the after-shot was taken decides whether `visiblyChanged:false` is evidence: a shot taken before the
      // composition settled reports "nothing moved" over a screen that was about to move.
      put("afterAnchor", snap.afterAnchor.ifEmpty { AfterAnchor.RELOAD_RETURNED })
      if (snap.afterAnchor != AfterAnchor.SETTLED) {
        put("verdictLimitedBy", afterAnchorCaveat(snap.afterAnchor))
      }
    }
  }

  /**
   * Polls the running app(s) for live-edit recompose errors Compose caught silently during the last reload (an
   * applied but stale subtree). An on-demand round trip (no cached poller, unlike /api/stats); `available=false` if
   * nothing was reachable.
   *
   * Targets come from the same selection and [planReloadTargets] routing every reload uses, so a Desktop-only
   * session polls [DESKTOP_INTERPRETER_PORT] (8621, no `adb forward`) rather than the Android port.
   *
   * iOS leg: a selected `iossim:<UDID>` adds one target per simulator. The Kotlin/Native app's socket server binds
   * host loopback directly (the simulator shares it, no `adb forward`), on the port it published to
   * `<app-container>/Documents/hotswan_v2_port`; [resolveIosReloadHealthPort] discovers it the way the reload push
   * does, and [pollReloadHealthTarget] speaks the `0x1D` health frame to it. The payload is the crash backstop's
   * containment ledger (contained coroutine crashes after a reload), mapped onto [ReloadHealth] by
   * [IosReloadHealthClient.parse]: a containment is a caught crash.
   */
  private fun handleReloadHealth(): String {
    val settings = HotSwanSettings.getInstance(project)
    // The Android leg goes over the host-local forward port (8640+) a reload established
    // ([HotReloadService.androidConnectPort]), not the fixed 8601 from settings, which a running iOS simulator may
    // hold on the host loopback (dialing it would poll the wrong app).
    val targets = resolveReloadHealthTargets(
      settings.getSelectedSerials(),
      HotReloadService.getInstance(project).androidConnectPort(),
      resolveIosPort = { udid -> resolveIosReloadHealthPort(udid, settings.iosBundleId) },
    )
    val legs: List<Pair<ReloadHealthTarget, ReloadHealth?>> =
      targets.map { it to pollReloadHealthTarget(it) }
    val health = aggregateReloadHealth(legs)
    if (!health.available) {
      return buildJsonObject {
        put("available", false)
        put("reason", unreachableReloadHealthReason(targets))
      }
    }
    // Per-leg detail only when more than one leg is in play, so a single-target response keeps the shape existing
    // consumers parse.
    val legsJson = if (legs.size > 1) {
      buildJsonArray {
        for ((target, legHealth) in legs) {
          addObject {
            put("target", target.label)
            put("port", target.port)
            put("available", legHealth != null)
            put("caughtCount", legHealth?.caughtCount ?: 0)
            put("degraded", (legHealth?.caughtCount ?: 0) > 0)
            put("firstClass", legHealth?.firstClass ?: "")
            put("recoverable", legHealth?.recoverable ?: false)
            put("reloadAttributable", legHealth?.reloadAttributable ?: false)
          }
        }
      }
    } else {
      null
    }
    return buildJsonObject {
      put("available", true)
      put("caughtCount", health.caughtCount)
      put("degraded", health.degraded)
      put("firstClass", health.firstClass)
      put("recoverable", health.recoverable)
      // A ctor/method signature change hot reload cannot apply (the runtime latched RestartRequired for it), so the
      // caller can say "rebuild and reinstall".
      put("reloadAttributable", health.reloadAttributable)
      if (legsJson != null) putRaw("legs", legsJson)
    }
  }

  /**
   * `UDID -> bundle id` memo for the health poll's auto-detection, like `HotReloadService.iosBundleIdCache`:
   * `simctl listapps` costs hundreds of ms, so it runs at most once per simulator per IDE session. Negative results
   * are not cached (the app may launch moments later), and [resolveIosBundleId] never consults it when Settings
   * names a bundle id.
   */
  private val iosHealthBundleIdCache = ConcurrentHashMap<String, String>()

  /**
   * The iOS-simulator app's reload-server port for the health poll, or `null` when it has none (app not running,
   * server not started, nothing HotSwan-enabled installed); the leg then reports "unavailable", never an error.
   *
   * The same discovery the reload push uses (`HotReloadIosTask` in `:interpreter-compiler-gradle`, and
   * `HotReloadService` in the IDE): bundle id (Settings wins; blank auto-detects via `simctl listapps` and the
   * port-file owner scan), then `xcrun simctl get_app_container <udid> <bundle> data`, then
   * [readIosServerPortFile] (`Documents/hotswan_v2_port`). The pure halves ([resolveIosBundleId],
   * [readIosServerPortFile]) are shared.
   */
  private fun resolveIosReloadHealthPort(udid: String, configuredBundleId: String): Int? = try {
    val resolution = resolveIosBundleId(udid, configuredBundleId, iosHealthBundleIdCache, ::simctlListAppsForHealth)
    resolution.bundleId.takeIf { it.isNotEmpty() }
      ?.let { bundleId ->
        val container = simctlAppDataContainer(udid, bundleId)
        // Evict a discovered id whose container lookup fails: after an uninstall and reinstall under a different
        // bundle id the memo would otherwise pin the dead id for the session. Settings-named ids are never cached.
        if (container == null && resolution.source == IosBundleIdSource.DISCOVERED) {
          iosHealthBundleIdCache.remove(udid)
        }
        container
      }
      ?.let { container -> readIosServerPortFile(File(container)) }
  } catch (_: Exception) {
    null
  }

  // The two `simctl` spawns are shared with `HotReloadService` and the tool-window stats port.
  private fun simctlAppDataContainer(udid: String, bundleId: String): String? =
    simctlIosAppDataContainer(udid, bundleId)

  private fun simctlListAppsForHealth(udid: String): String? = simctlIosListApps(udid)

  // iOS-simulator agent legs (semantics / input / stats / screenshot)

  /**
   * One selected iOS simulator the agent endpoints can talk to: the bare [udid] (for `simctl`), the stable [label]
   * (`ios(<8>)`, shared with the reload-health legs), and the discovered reload-server [port], `null` when the app is
   * not running or published no port (the leg reports unavailable).
   */
  private data class IosAgentLeg(val udid: String, val label: String, val port: Int?)

  /**
   * The iOS-simulator legs of the current device selection, with their reload-server ports resolved through the
   * same discovery chain as the reload-health leg ([resolveIosReloadHealthPort]). Empty when no `iossim:<UDID>` is
   * selected.
   */
  private fun iosAgentLegs(): List<IosAgentLeg> {
    val settings = HotSwanSettings.getInstance(project)
    val plan = planReloadTargets(settings.getSelectedSerials())
    if (!plan.includeIos) return emptyList()
    return plan.iosUdids.map { udid ->
      IosAgentLeg(udid, iosReloadHealthTargetLabel(udid), resolveIosReloadHealthPort(udid, settings.iosBundleId))
    }
  }

  /**
   * Splices `"target":"ios(<8>)"` (and optional extra raw fields) into a device-emitted JSON object. The
   * Kotlin/Native payloads already have the JVM reply shapes, so the host only annotates, never re-encodes.
   */
  private fun spliceIntoJsonObject(deviceJson: String, extraRawFields: String): String {
    val trimmed = deviceJson.trim()
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return trimmed // never corrupt a foreign shape
    return if (trimmed == "{}") "{$extraRawFields}" else trimmed.dropLast(1) + ",$extraRawFields}"
  }

  /**
   * `xcrun simctl io <udid> screenshot` as PNG bytes, or null (not booted, simctl missing or failed). Host-side by
   * design: capture never needs the app's help.
   */
  private fun captureIosSimScreenshot(udid: String): ByteArray? = try {
    val tmp = File.createTempFile("hotswan-iossim-", ".png")
    try {
      val shot = runCommandBounded(
        ProcessBuilder("xcrun", "simctl", "io", udid, "screenshot", "--type=png", tmp.absolutePath)
          .redirectErrorStream(true),
        SIMCTL_TIMEOUT_MS,
      )
      when {
        !shot.succeeded -> null
        // A real capture is tens of KBs; a stub/failed file is not a screenshot.
        else -> tmp.readBytes().takeIf { it.size >= 100 }
      }
    } finally {
      tmp.delete()
    }
  } catch (_: Exception) {
    null
  }

  /**
   * The iOS leg of `/api/semantics`, or `null` when no simulator is selected. The first leg whose server answers the
   * `0x17` dump wins (the payload is the JVM `SemanticsTreeData` shape, passed through with a `target` annotation);
   * otherwise the first degradation is reported the reload-health way, `available:false` plus a reason: an old
   * runtime without the frame is "unsupported, update the runtime", an unreachable app is "unavailable", never an
   * error.
   */
  private fun iosSemanticsOrNull(): String? {
    val legs = iosAgentLegs()
    if (legs.isEmpty()) return null
    var degraded: String? = null
    for (leg in legs) {
      val port = leg.port
      if (port == null) {
        if (degraded == null) {
          degraded = iosLegDegradedJson(leg.label, "no reload server discovered — is the app running with HotSwan?")
        }
        continue
      }
      when (val reply = AgentFrameClient.requestSemantics(port)) {
        is AgentFrameReply.Data -> return spliceIntoJsonObject(reply.json, "\"target\":\"${leg.label}\"")
        AgentFrameReply.Unsupported -> if (degraded == null) {
          degraded = iosLegDegradedJson(
            leg.label,
            "the iOS runtime predates the agent semantics frames (0x17) — update the HotSwan iOS runtime",
          )
        }
        AgentFrameReply.Unavailable -> if (degraded == null) {
          degraded = iosLegDegradedJson(
            leg.label,
            "could not reach the iOS simulator app (is it running with a HotSwan reload server?)",
          )
        }
      }
    }
    return degraded
  }

  private fun iosLegDegradedJson(label: String, reason: String): String = buildJsonObject {
    put("available", false)
    put("reason", reason)
    put("target", label)
  }

  /**
   * The iOS leg for an `/api/input/...` action, or `null` when it does not apply. It engages only when the session
   * has no adb device ([inputSerial] `null`), so Android sessions keep their semantics-then-adb behaviour.
   *
   * On iOS the semantics action is the only input path (`simctl` has no gesture injection), so a coordinate-only
   * request (no [nodeId]) is refused with a reason instead of falling back to a tap that cannot exist. Success
   * replies pass the device's `InputActionResponse` JSON through, annotated `method:"semantics"` and `target`.
   */
  private fun iosInputActionOrNull(
    nodeId: Int?,
    action: String,
    args: Map<String, String>,
    logLabel: String,
  ): String? {
    if (inputSerial() != null) return null // adb-capable session: the Android path owns input.
    val legs = iosAgentLegs()
    if (legs.isEmpty()) return null
    if (nodeId == null) {
      return buildJsonObject {
        put("success", false)
        put("available", false)
        put(
          "reason",
          "iOS input drives semantics actions by nodeId — pick a node from /api/semantics " +
            "(simulators have no coordinate tap injection)",
        )
      }
    }
    var degraded: String? = null
    for (leg in legs) {
      val port = leg.port
      if (port == null) {
        if (degraded == null) {
          degraded = iosInputDegradedJson(leg.label, "no reload server discovered — is the app running with HotSwan?")
        }
        continue
      }
      when (val reply = AgentFrameClient.performAction(port, nodeId, action, args)) {
        is AgentFrameReply.Data -> {
          addLogEntry(LogEntry(message = "Agent $logLabel node=$nodeId (${leg.label} semantics)"))
          return spliceIntoJsonObject(reply.json, "\"method\":\"semantics\",\"target\":\"${leg.label}\"")
        }
        AgentFrameReply.Unsupported -> if (degraded == null) {
          degraded = iosInputDegradedJson(
            leg.label,
            "the iOS runtime predates the agent input frames (0x19) — update the HotSwan iOS runtime",
          )
        }
        AgentFrameReply.Unavailable -> if (degraded == null) {
          degraded = iosInputDegradedJson(
            leg.label,
            "could not reach the iOS simulator app (is it running with a HotSwan reload server?)",
          )
        }
      }
    }
    return degraded
  }

  private fun iosInputDegradedJson(label: String, reason: String): String = buildJsonObject {
    put("success", false)
    put("available", false)
    put("reason", reason)
    put("target", label)
  }

  /**
   * The `"ios"` legs array appended to `/api/stats` when a simulator is selected, or `null` otherwise. Polled on
   * demand per request: the cached [com.skydoves.compose.hotswan.stats.StatsPoller] skips iOS (no JVM stats
   * server), so this is the only place the Kotlin/Native `0x13` counters surface. Each leg is reported individually
   * (`available` plus reason); the device payload rides verbatim under `stats`.
   */
  private fun iosStatsLegsJson(): String? {
    val legs = iosAgentLegs()
    if (legs.isEmpty()) return null
    return buildJsonArray {
      for (leg in legs) {
        val port = leg.port
        if (port == null) {
          addObject {
            put("target", leg.label)
            put("available", false)
            put("reason", "no reload server discovered — is the app running with HotSwan?")
          }
          continue
        }
        when (val reply = AgentFrameClient.requestStats(port)) {
          is AgentFrameReply.Data -> addObject {
            put("target", leg.label)
            put("available", true)
            putRaw("stats", reply.json.trim())
          }
          AgentFrameReply.Unsupported -> addObject {
            put("target", leg.label)
            put("available", false)
            put("reason", "the iOS runtime predates the stats frame (0x13) — update the HotSwan iOS runtime")
          }
          AgentFrameReply.Unavailable -> addObject {
            put("target", leg.label)
            put("available", false)
            put("reason", "could not reach the iOS simulator app (is it running with a HotSwan reload server?)")
          }
        }
      }
    }
  }

  private fun handleStart(): String {
    val service = HotSwanService.getInstance(project)
    if (service.state != ReloadState.IDLE) {
      return """{"status":"already_running","state":"${service.state.name}","snapshotCapturing":${service.snapshotManager.isCapturing}}"""
    }
    service.start()
    return """{"status":"started","state":"${service.state.name}","snapshotCapturing":${service.snapshotManager.isCapturing}}"""
  }

  private fun handleStop(): String {
    val service = HotSwanService.getInstance(project)
    if (service.state == ReloadState.IDLE) {
      return """{"status":"already_stopped"}"""
    }
    service.stop()
    return """{"status":"stopped"}"""
  }

  private fun handleSelectSnapshot(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val selectedId = parseJsonInt(body, "selectedId")
      ?: return """{"error":"Missing required parameter: selectedId"}"""
    val reason = parseJsonString(body, "reason") ?: ""

    val service = HotSwanService.getInstance(project)
    val record = service.snapshotManager.selectVariant(selectedId, reason)
      ?: return """{"error":"Snapshot not found: $selectedId"}"""

    return buildJsonObject {
      put("round", record.round)
      put("selectedId", record.selectedSnapshotId)
      put("rejectedCount", record.rejectedVariants.size)
    }
  }

  private fun handleDecisionHistory(): String {
    val service = HotSwanService.getInstance(project)
    val history = service.snapshotManager.getDecisionHistory()
    return buildJsonArray {
      for (record in history) {
        addObject {
          put("round", record.round)
          put("timestamp", record.timestamp)
          put("selectedSnapshotId", record.selectedSnapshotId)
          put("selectedScreenshotFile", record.selectedScreenshotFile)
          put("reason", record.reason)
          put("rejectedCount", record.rejectedVariants.size)
          // The code diffs that distinguished the winner and each rejected variant, so a reviewer sees what was
          // chosen.
          putStringMap("selectedDiffs", record.selectedDiffs)
          putRaw(
            "rejected",
            buildJsonArray {
              for (rv in record.rejectedVariants) addObject {
                put("snapshotId", rv.snapshotId)
                putStringMap("diffs", rv.diffs)
              }
            },
          )
        }
      }
    }
  }

  private fun handleClearDecisions(): String {
    val service = HotSwanService.getInstance(project)
    service.snapshotManager.clearDecisionHistory()
    return """{"status":"cleared"}"""
  }

  private fun handleStartSnapshot(): String {
    val service = HotSwanService.getInstance(project)
    ensureSnapshotCapturing(service)
    return """{"status":"started","snapshotCapturing":true}"""
  }

  private fun handleStopSnapshot(): String {
    val service = HotSwanService.getInstance(project)
    if (service.snapshotManager.isCapturing) {
      service.snapshotManager.stopCapturing()
    }
    return """{"status":"stopped","snapshotCapturing":false}"""
  }

  /** Sets up the snapshot dir and starts capturing if not already. */
  private fun ensureSnapshotCapturing(service: HotSwanService) {
    val settings = HotSwanSettings.getInstance(project)
    if (settings.timelineScreenshotDir.isEmpty()) {
      val basePath = project.basePath ?: return
      settings.timelineScreenshotDir = File(basePath, "snapshots").absolutePath
    }
    if (!service.snapshotManager.isCapturing) {
      service.snapshotManager.startCapturing()
    }
  }

  private fun handleSelectDevices(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val serialsMatch = Regex(""""serials"\s*:\s*\[([^\]]*)]""").find(body)
    val serials = serialsMatch?.groupValues?.get(1)
      ?.split(",")
      ?.map { it.trim().removeSurrounding("\"") }
      ?.filter { it.isNotEmpty() }
      ?: emptyList()

    val settings = HotSwanSettings.getInstance(project)
    settings.setSelectedSerials(serials)
    return buildJsonObject {
      put("status", "ok")
      put("selectedDevices", serials.size)
      put("serials", serials.joinToString(","))
    }
  }

  /**
   * `/api/connected-devices`: the reload targets this session is selected onto, and whether each is attached now.
   *
   * Answers from the enumeration the tool window and every reload use (`adb devices -l` plus booted simulators),
   * intersected with the user's selection. "Connected" means this selected target is attached to this host now; a
   * selected target that is gone appears with `connected:false`.
   *
   * Not claimed: that the app is running or that HotSwan's socket is up. That is `/api/status`'s `hotswanActive`
   * and `/api/reload-health`'s job.
   */
  private fun handleConnectedDevices(): String {
    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)
    val attached = attachedTargets(service)
    val selected = settings.getSelectedSerials().filter { it.isNotBlank() }
    // No explicit selection: report what is attached, which is what a reload would target.
    val rows = if (selected.isEmpty()) attached.map { it.serial } else selected
    val devicesArray = buildJsonArray {
      for (serial in rows) {
        addObject {
          put("serial", serial)
          put("model", attached.firstOrNull { it.serial == serial }?.model ?: "")
          put("connected", attached.any { it.serial == serial })
          put("selected", selected.contains(serial))
        }
      }
    }
    return buildJsonObject {
      put("totalDevices", rows.size)
      put("connectedDevices", rows.count { serial -> attached.any { it.serial == serial } })
      put("selectedSerials", settings.deviceSerials)
    }.let {
      // Inject the devices array into the JSON object.
      it.dropLast(1) + ",\"devices\":$devicesArray}"
    }
  }

  /**
   * Every target attached to this host right now: adb devices in state `device`, plus booted iOS simulators under
   * the same `iossim:<UDID>` serial namespace `/api/devices` uses.
   *
   * The Desktop (JVM) leg is absent: it is not attached to anything, but a process that either answers on
   * [DESKTOP_INTERPRETER_PORT] or does not.
   */
  private fun attachedTargets(service: HotSwanService): List<com.skydoves.compose.hotswan.device.DeviceInfo> {
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}
    val adb = runCatching { bridge.listDevicesDetailed() }.getOrDefault(emptyList())
    val sims = runCatching { bridge.listBootedSimulators() }.getOrDefault(emptyList())
    return adb + sims
  }

  /**
   * `/api/inspector`: the composition-tree read behind the MCP `hotswan_get_hierarchy` tool.
   *
   * Uses [HotReloadService.requestInspectorSnapshot], the same `0x0D` path as the tool window's inspector, and a
   * failure carries the reason that path produces (unreachable app, an iOS-only session, a wedged UI thread).
   */
  private fun handleInspector(): String {
    val reasons = StringBuilder()
    val data = HotReloadService.getInstance(project).requestInspectorSnapshot { msg ->
      addLogEntry(LogEntry(message = msg))
      if (reasons.isNotEmpty()) reasons.append("; ")
      reasons.append(msg)
    } ?: return buildJsonObject {
      put("available", false)
      put(
        "reason",
        reasons.toString().ifEmpty {
          "the composition inspector could not be read — is the app running on the selected device?"
        },
      )
    }
    return buildJsonObject {
      put("compositionCount", data.compositionCount)
      put("totalGroups", data.totalGroups)
      put("timestamp", data.timestamp)
    }.let { obj ->
      val nodesArray = buildJsonArray {
        for (node in data.nodes) {
          addObject {
            put("groupIndex", node.groupIndex)
            put("key", node.key)
            put("parentIndex", node.parentIndex)
            put("size", node.size)
            put("sourceInfo", node.sourceInfo)
            put("name", node.name)
            // `recomposed` is not published: the device writes a constant `false` (documented in
            // `InspectorService`), and "did this group recompose" is derived host-side by diffing snapshots
            // (`CompositionSnapshotDiff`). Forwarding the raw flag would tell callers nothing ever recomposes. If
            // it is re-added it must carry the diff's verdict, which also has an `unknown` state a boolean cannot
            // express.
          }
        }
      }
      obj.dropLast(1) + ",\"nodes\":$nodesArray}"
    }
  }

  /**
   * `/api/semantics`: the agent's "what is on screen" read, for whichever leg the session selected.
   *
   * Both legs go over the `0x17` frame ([AgentFrameClient]) and the device's own `available` / `reason` payload
   * rides through verbatim, so a caller can tell "your app is closed" from "this feature is unavailable".
   */
  private fun handleSemantics(): String {
    androidSemanticsOrNull()?.let { return it }
    // iOS leg: the Kotlin/Native reload server answers the same dump shape over the `0x17` frame (see
    // [iosSemanticsOrNull]); null when no simulator is selected.
    iosSemanticsOrNull()?.let { return it }
    return noAgentTargetJson(available = false)
  }

  /**
   * The Android leg of `/api/semantics` (`0x17` against the app's `HotSwanV2Server` through the session's
   * `adb forward`), or `null` when the selection has no Android leg. Degradations report `available:false` plus a
   * reason naming what to do, never a bare error.
   */
  private fun androidSemanticsOrNull(): String? {
    val port = HotReloadService.getInstance(project).androidAgentPortOrNull { addLogEntry(LogEntry(message = it)) }
      ?: return null
    return when (val reply = AgentFrameClient.requestSemantics(port)) {
      is AgentFrameReply.Data -> spliceIntoJsonObject(reply.json, "\"target\":\"android\"")
      AgentFrameReply.Unsupported -> androidDegradedJson(
        "the app is running a HotSwan runtime that predates the agent semantics frame (0x17) — " +
          "rebuild and reinstall it with this plugin's runtime",
      )
      AgentFrameReply.Unavailable -> androidDegradedJson(ANDROID_UNREACHABLE_REASON)
    }
  }

  private fun androidDegradedJson(reason: String): String = buildJsonObject {
    put("available", false)
    put("reason", reason)
    put("target", "android")
  }

  private fun androidInputDegradedJson(reason: String): String = buildJsonObject {
    put("success", false)
    put("available", false)
    put("reason", reason)
    put("target", "android")
  }

  /**
   * The refusal when the request reached no agent-driving leg at all (no Android device forwarded and no simulator
   * selected). It names the precondition, so the caller never gets `available:false` with nothing to act on.
   */
  private fun noAgentTargetJson(available: Boolean): String = buildJsonObject {
    if (!available) put("available", false) else put("success", false)
    put(
      "reason",
      "no agent-driving target in this session — the selection is the Desktop (JVM) app, which has " +
        "no semantics endpoint yet. Select a running Android device in the HotSwan tool window " +
        "(an iOS simulator answers, but has no semantics provider registered yet).",
    )
  }

  /**
   * The Android leg of an `/api/input/...` action (`0x19`). Returns [AndroidActionOutcome.NoLeg] when the session has
   * no Android leg or the caller passed no `nodeId`, so the adb coordinate paths still run; a device answer that
   * failed is reported as [AndroidActionOutcome.Failed] rather than swallowed, so the handler can try its adb
   * fallback and then say why the in-app action did not take.
   */
  private fun androidInputAction(
    nodeId: Int?,
    action: String,
    args: Map<String, String>,
    logLabel: String,
  ): AndroidActionOutcome {
    if (nodeId == null) return AndroidActionOutcome.NoLeg
    val port = HotReloadService.getInstance(project).androidAgentPortOrNull { addLogEntry(LogEntry(message = it)) }
      ?: return AndroidActionOutcome.NoLeg
    return when (val reply = AgentFrameClient.performAction(port, nodeId, action, args)) {
      is AgentFrameReply.Data ->
        if (parseJsonBoolean(reply.json, "success")) {
          addLogEntry(LogEntry(message = "Agent $logLabel node=$nodeId (android semantics)"))
          AndroidActionOutcome.Applied(
            spliceIntoJsonObject(reply.json, "\"method\":\"semantics\",\"target\":\"android\""),
          )
        } else {
          AndroidActionOutcome.Failed(
            parseJsonString(reply.json, "errorMessage")
              ?: "the app refused the '$action' semantics action on node $nodeId",
          )
        }
      AgentFrameReply.Unsupported -> AndroidActionOutcome.Failed(
        "the app is running a HotSwan runtime that predates the agent input frame (0x19) — " +
          "rebuild and reinstall it with this plugin's runtime",
      )
      AgentFrameReply.Unavailable -> AndroidActionOutcome.Failed(ANDROID_UNREACHABLE_REASON)
    }
  }

  /** What [androidInputAction] concluded; see its doc for why a failure is carried, not swallowed. */
  private sealed interface AndroidActionOutcome {
    /** No Android leg in this selection, or no `nodeId` to act on. */
    object NoLeg : AndroidActionOutcome

    /** The device performed the action; [json] is its reply, annotated. */
    data class Applied(val json: String) : AndroidActionOutcome

    /** The device (or the transport) said no; [reason] names why, for the caller-facing refusal. */
    data class Failed(val reason: String) : AndroidActionOutcome
  }

  /**
   * The adb target for an `adb shell input ...` fallback, or `null` when this session has no real device, in which
   * case the caller answers [NO_ADB_DEVICE_ERROR]. A pseudo-serial (`adb -s desktop`) or `""` (an unrelated attached
   * device) would be wrong. Semantics actions are unaffected: they run in-app and are tried first.
   */
  private fun inputSerial(): String? =
    pickAdbSerialOrNull(emptyList(), HotSwanSettings.getInstance(project).getSelectedSerials())

  /**
   * Resolves a target point for an adb coordinate fallback: prefer `nodeId` (its live bounds from the Android leg's
   * own `0x17` dump), else the request's raw `x,y`. Costs one extra `0x17` round trip, on the fallback path only.
   */
  private fun resolvePoint(body: String): Pair<Int, Int>? {
    val nodeId = parseJsonInt(body, "nodeId")
    if (nodeId != null) {
      val dump = androidSemanticsOrNull() ?: return null
      val b = AgentFrameClient.findBounds(dump, nodeId) ?: return null
      return ((b[0] + b[2]) / 2) to ((b[1] + b[3]) / 2)
    }
    val x = parseJsonInt(body, "x")
    val y = parseJsonInt(body, "y")
    return if (x != null && y != null) x to y else null
  }

  /**
   * The refusal for an input call that reached no leg: the Android device's own reason when it had one (from
   * [AndroidActionOutcome.Failed]), else the generic "there is no target" precondition.
   */
  private fun inputRefusal(android: AndroidActionOutcome): String = when (android) {
    is AndroidActionOutcome.Failed -> androidInputDegradedJson(android.reason)
    else -> noAgentTargetJson(available = true)
  }

  private fun handleInputClick(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val nodeId = parseJsonInt(body, "nodeId")
    // Android leg: prefer the in-app OnClick action (no coordinate fragility); fall back to adb tap.
    val android = androidInputAction(nodeId, "click", emptyMap(), "click")
    if (android is AndroidActionOutcome.Applied) return android.json
    // iOS leg (no-adb sessions only): the 0x19 semantics action is the click on a simulator.
    iosInputActionOrNull(nodeId, "click", emptyMap(), "click")?.let { return it }
    val point = resolvePoint(body) ?: return inputRefusal(android)
    val serial = inputSerial() ?: return NO_ADB_DEVICE_ERROR
    val bridge = HotSwanService.getInstance(project).deviceBridge ?: return inputRefusal(android)
    val ok = bridge.sendTap(point.first, point.second, serial)
    addLogEntry(LogEntry(message = "Agent click (${point.first}, ${point.second}) (adb)", isError = !ok))
    return buildJsonObject {
      put("success", ok)
      put("method", "adb")
      put("x", point.first)
      put("y", point.second)
    }
  }

  private fun handleInputLongClick(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val nodeId = parseJsonInt(body, "nodeId")
    val android = androidInputAction(nodeId, "longClick", emptyMap(), "long-click")
    if (android is AndroidActionOutcome.Applied) return android.json
    // iOS leg (no-adb sessions only): semantics OnLongClick; there is no gesture synthesis.
    iosInputActionOrNull(nodeId, "longClick", emptyMap(), "long-click")?.let { return it }
    val point = resolvePoint(body) ?: return inputRefusal(android)
    val serial = inputSerial() ?: return NO_ADB_DEVICE_ERROR
    val bridge = HotSwanService.getInstance(project).deviceBridge ?: return inputRefusal(android)
    val ok = bridge.sendLongPress(point.first, point.second, deviceSerial = serial)
    addLogEntry(LogEntry(message = "Agent long-click (${point.first}, ${point.second}) (adb)", isError = !ok))
    return buildJsonObject {
      put("success", ok)
      put("method", "adb")
      put("x", point.first)
      put("y", point.second)
    }
  }

  private fun handleInputType(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val text = parseJsonString(body, "text")
      ?: return """{"error":"Missing 'text'"}"""
    val nodeId = parseJsonInt(body, "nodeId")
    // Android leg: prefer in-app SetText (handles arbitrary text, including special characters).
    val android = androidInputAction(nodeId, "setText", mapOf("text" to text), "type \"${text.take(40)}\"")
    if (android is AndroidActionOutcome.Applied) return android.json
    // iOS leg (no-adb sessions only): semantics SetText, arbitrary text, no keyboard synthesis.
    iosInputActionOrNull(nodeId, "setText", mapOf("text" to text), "type \"${text.take(40)}\"")?.let { return it }
    // Fallback: focus the field (if known) by tapping its center, then type via adb.
    val serial = inputSerial() ?: return NO_ADB_DEVICE_ERROR
    val bridge = HotSwanService.getInstance(project).deviceBridge ?: return inputRefusal(android)
    if (nodeId != null) {
      resolvePoint(body)?.let { (x, y) ->
        bridge.sendTap(x, y, serial)
        Thread.sleep(150)
      }
    }
    val ok = bridge.sendText(text, serial)
    addLogEntry(LogEntry(message = "Agent type \"${text.take(40)}\" (adb)", isError = !ok))
    return buildJsonObject { put("success", ok); put("method", "adb") }
  }

  private fun handleInputScroll(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val direction = (parseJsonString(body, "direction") ?: "down").lowercase()
    val distance = parseJsonInt(body, "distancePx") ?: 600
    val nodeId = parseJsonInt(body, "nodeId")
    // Positive dx/dy = right/down, shared by the Android and iOS legs.
    val dx: Int
    val dy: Int
    when (direction) {
      "up" -> { dx = 0; dy = -distance }
      "left" -> { dx = -distance; dy = 0 }
      "right" -> { dx = distance; dy = 0 }
      else -> { dx = 0; dy = distance } // "down"
    }
    val scrollArgs = mapOf("dx" to dx.toFloat().toString(), "dy" to dy.toFloat().toString())
    // Android leg: prefer in-app ScrollBy (deterministic, no fling).
    val android = androidInputAction(nodeId, "scroll", scrollArgs, "scroll $direction ${distance}px")
    if (android is AndroidActionOutcome.Applied) return android.json
    // iOS leg (no-adb sessions only): semantics ScrollBy; no swipe synthesis on a simulator.
    iosInputActionOrNull(nodeId, "scroll", scrollArgs, "scroll $direction ${distance}px")?.let { return it }
    // Fallback: adb swipe. The finger swipes opposite to the content-advance direction.
    val point = resolvePoint(body) ?: return inputRefusal(android)
    val half = distance / 2
    val cx = point.first
    val cy = point.second
    var x1 = cx
    var y1 = cy
    var x2 = cx
    var y2 = cy
    when (direction) {
      "up" -> { y1 = cy - half; y2 = cy + half }
      "left" -> { x1 = cx - half; x2 = cx + half }
      "right" -> { x1 = cx + half; x2 = cx - half }
      else -> { y1 = cy + half; y2 = cy - half } // "down"
    }
    val swipeSerial = inputSerial() ?: return NO_ADB_DEVICE_ERROR
    val bridge = HotSwanService.getInstance(project).deviceBridge ?: return inputRefusal(android)
    val ok = bridge.sendSwipe(x1, y1, x2, y2, deviceSerial = swipeSerial)
    addLogEntry(LogEntry(message = "Agent scroll $direction ${distance}px @($cx, $cy) (adb)", isError = !ok))
    return buildJsonObject {
      put("success", ok)
      put("method", "adb")
      put("direction", direction)
      put("distancePx", distance)
    }
  }

  private fun handleInputScrollToIndex(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val nodeId = parseJsonInt(body, "nodeId")
      ?: return """{"error":"scroll_to_index requires a nodeId of a scrollable container"}"""
    val index = parseJsonInt(body, "index")
      ?: return """{"error":"Missing 'index'"}"""
    // No adb equivalent: ScrollToIndex is an in-app semantics action only, so both legs use the 0x19 frame and a
    // failure has no fallback. Report the device's own reason.
    val args = mapOf("index" to index.toString())
    val android = androidInputAction(nodeId, "scrollToIndex", args, "scrollToIndex $index")
    if (android is AndroidActionOutcome.Applied) return android.json
    // iOS leg (no-adb sessions only): the 0x19 semantics action carries scrollToIndex too.
    iosInputActionOrNull(nodeId, "scrollToIndex", args, "scrollToIndex $index")?.let { return it }
    return inputRefusal(android)
  }

  private fun handleRunPreview(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val composableFqName = parseJsonString(body, "composable")
      ?: return """{"error":"Missing 'composable' parameter"}"""

    // Refuse an iOS-only session by name, with the same guard and wording as `PreviewLauncher.launch`: preview is
    // `adb shell am start` of the app's preview Activity, which does not exist on an iOS simulator. Otherwise an iOS
    // session with an Android emulator attached would launch the preview on Android and report success.
    iosUnsupportedFeatureRefusal(
      IosUnsupportedFeature.PREVIEW,
      planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials()),
    )?.let { refusal -> return buildJsonObject { put("error", refusal) }.toString() }


    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}

    val packageName = service.appPackageNameOrDetect()
    if (packageName.isEmpty()) return buildJsonObject { put("error", AppIdDetection.UNKNOWN_REMEDY) }.toString()

    val serial = service.deviceBridges.entries.firstOrNull()?.key
      ?: bridge.listDevices().firstOrNull() ?: ""

    if (!bridge.isAppRunning(packageName, serial)) {
      return """{"error":"App is not running on device"}"""
    }

    // Read the result: `launchPreview` returns the device's refusal in its friendly form
    // ("Preview library not found …"), and the caller must see it rather than `success:true`.
    val launchError = bridge.launchPreview(composableFqName, serial, packageName)
    if (launchError != null) {
      return buildJsonObject {
        put("success", false)
        put("error", launchError)
        put("composable", composableFqName)
        put("device", serial)
      }
    }
    return buildJsonObject {
      put("success", true)
      put("composable", composableFqName)
      put("device", serial)
    }
  }

  private fun handleCapturePreviews(): String {
    // Refuse an iOS-only session by name; see [handleRunPreview].
    iosUnsupportedFeatureRefusal(
      IosUnsupportedFeature.PREVIEW,
      planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials()),
    )?.let { refusal -> return buildJsonObject { put("error", refusal) }.toString() }

    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}

    val packageName = service.appPackageNameOrDetect()
    if (packageName.isEmpty()) return buildJsonObject { put("error", AppIdDetection.UNKNOWN_REMEDY) }.toString()

    val serial = service.deviceBridges.entries.firstOrNull()?.key
      ?: bridge.listDevices().firstOrNull() ?: ""

    if (!bridge.isAppRunning(packageName, serial)) {
      return """{"error":"App is not running on device"}"""
    }

    // Scan the project for @Preview functions.
    val basePath = project.basePath ?: return """{"error":"No project path"}"""
    val previewFunctions = mutableListOf<Pair<String, String>>() // (fqName, displayName)
    val projectDir = File(basePath)
    projectDir.walkTopDown()
      .filter { it.extension == "kt" && !it.path.contains("/build/") }
      .forEach { file ->
        try {
          val content = file.readText()
          if (content.contains("@Preview")) {
            val pkgName = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE).find(content)?.groupValues?.get(1) ?: ""
            val fileClassName = file.nameWithoutExtension + "Kt"
            val regex = Regex("""@Preview[^\n]*\n\s*(?:@\w+[^\n]*\n\s*)*(?:(?:public|private|internal)\s+)?fun\s+(\w+)""")
            regex.findAll(content).forEach { match ->
              val funcName = match.groupValues[1]
              val fqName = if (pkgName.isNotEmpty()) "$pkgName.$fileClassName.$funcName" else "$fileClassName.$funcName"
              previewFunctions.add(fqName to funcName)
            }
          }
        } catch (_: Exception) {
        }
      }

    if (previewFunctions.isEmpty()) {
      return """{"error":"No @Preview functions found in project"}"""
    }

    // Run each preview and capture a screenshot.
    val captures = mutableListOf<String>() // JSON objects
    val screenshotDir = File(basePath, ".hotswan/preview-captures")
    screenshotDir.mkdirs()

    var capturedCount = 0
    for ((fqName, displayName) in previewFunctions) {
      try {
        // A failed launch must not produce a file: a screenshot after a launch that did not happen would file the
        // screen that was already there under the preview's name. The entry is still reported, with the reason
        // instead of an image.
        val launchError = bridge.launchPreview(fqName, serial, packageName)
        if (launchError != null) {
          captures.add(
            """{"composable":${escapeJson(displayName)},"fqName":${escapeJson(fqName)},"error":${escapeJson(launchError)}}""",
          )
          continue
        }
        Thread.sleep(2000) // wait for render

        // Capture a screenshot.
        val screenshotBytes = bridge.captureScreenshot(serial)
        if (screenshotBytes == null) {
          captures.add(
            """{"composable":${escapeJson(displayName)},"fqName":${escapeJson(fqName)},"error":"screenshot failed"}""",
          )
          continue
        }
        val imageFile = File(screenshotDir, "$displayName.png")
        imageFile.writeBytes(screenshotBytes)
        capturedCount++

        captures.add("""{"composable":${escapeJson(displayName)},"fqName":${escapeJson(fqName)},"image":${escapeJson(imageFile.absolutePath)}}""")
      } catch (e: Exception) {
        captures.add(
          """{"composable":${escapeJson(displayName)},"fqName":${escapeJson(fqName)},"error":${escapeJson("capture failed: ${e.message}")}}""",
        )
      }
    }

    // `captured` counts images, not entries: failure rows are not captures.
    return """{"totalPreviews":${previewFunctions.size},"captured":$capturedCount,"captures":[${captures.joinToString(",")}]}"""
  }

  // Palette

  /**
   * `hotswan_explore_palette`, auto mode.
   *
   * Every parameter the MCP tool declares is read here and is either honoured, rejected by name, or acknowledged as
   * ignored in `notes` (see [PaletteExploreRequest]); none is dropped. A refusal comes back as
   * `{"error":...,"refused":true}` so the caller can tell "Palette declined and said why" from a plugin failure.
   */
  private fun handlePaletteExplore(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val variantCount = parseJsonInt(body, "variantCount")
    val request = com.skydoves.compose.hotswan.palette.PaletteExploreRequest(
      axes = parseJsonStringArray(body, "axes"),
      variantCount = variantCount,
      scopeFile = parseJsonString(body, "scopeFile"),
      scopeFunction = parseJsonString(body, "scopeFunction"),
      variantCountMalformed = com.skydoves.compose.hotswan.palette
        .malformedVariantCount(body, variantCount),
    )
    val palette = com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
    return try {
      val result = palette.explore(request)
      buildJsonObject {
        put("sessionId", result.sessionId)
        put("themeFile", result.themeFile)
        put("variantCount", result.variantCount)
        put("confirmedCount", result.confirmedCount)
        put("webUrl", result.webUrl)
        putArray("notes", result.notes)
        putRaw("snapshots", paletteSnapshotsJson(result.snapshots))
      }
    } catch (e: com.skydoves.compose.hotswan.palette.PaletteService.PaletteRefusal) {
      """{"error":${escapeJson(e.message ?: "explore refused")},"refused":true}"""
    } catch (e: Exception) {
      """{"error":${escapeJson(e.message ?: "explore failed")}}"""
    }
  }

  /**
   * Snapshot rows. `screenChanged` is omitted for manual sessions rather than defaulted: Palette measured nothing
   * there.
   */
  private fun paletteSnapshotsJson(
    snapshots: List<com.skydoves.compose.hotswan.palette.PaletteService.VariantSnapshot>,
  ): String = buildJsonArray {
    for (snap in snapshots) {
      addObject {
        put("variantId", snap.variantId)
        put("name", snap.name)
        put("description", snap.description)
        put("screenshotPath", snap.screenshotPath)
        put("screenshotId", snap.screenshotId)
        putArray("swatches", snap.swatches)
        snap.screenChanged?.let { put("screenChanged", it) }
        if (snap.verdict.isNotEmpty()) put("verdict", snap.verdict)
      }
    }
  }

  private fun handlePaletteSession(): String {
    val palette = com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
    val session = palette.currentSession()
      ?: return """{"error":"No active palette session. Call /api/palette/explore or /api/palette/show first."}"""
    return buildJsonObject {
      put(
        "themeFile",
        if (session.manual) {
          com.skydoves.compose.hotswan.palette.PaletteService.MANUAL_MARKER
        } else {
          session.themeRelativePath.substringAfterLast('/')
        },
      )
      put("variantCount", session.snapshots.size)
      put("confirmedCount", session.snapshots.count { it.screenChanged == true })
      put("startedAt", session.startedAt)
      put("manual", session.manual)
      putRaw("snapshots", paletteSnapshotsJson(session.snapshots))
    }
  }

  private fun handlePaletteShow(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val variantsRaw = extractTopLevelArray(body, "variants")
      ?: return """{"error":"Missing 'variants' array in body"}"""
    val variantObjects = splitTopLevelObjects(variantsRaw)
    val variants = mutableListOf<com.skydoves.compose.hotswan.palette.PaletteService.ManualVariant>()
    for (obj in variantObjects) {
      val name = parseJsonString(obj, "name") ?: continue
      val description = parseJsonString(obj, "description") ?: ""
      val path = parseJsonString(obj, "screenshotPath") ?: continue
      val id = parseJsonString(obj, "id")
      val editsRaw = extractTopLevelArray(obj, "edits")
      val edits = if (editsRaw != null) {
        splitTopLevelObjects(editsRaw).mapNotNull { editObj ->
          val file = parseJsonString(editObj, "file") ?: return@mapNotNull null
          val find = parseJsonString(editObj, "find") ?: return@mapNotNull null
          val replace = parseJsonString(editObj, "replace") ?: return@mapNotNull null
          com.skydoves.compose.hotswan.palette.PaletteService.ManualEdit(file, find, replace)
        }
      } else emptyList()
      val swatchesRaw = extractTopLevelArray(obj, "swatches")
      val swatches = if (swatchesRaw != null) {
        Regex(""""([^"\\]*(?:\\.[^"\\]*)*)"""").findAll(swatchesRaw)
          .map { it.groupValues[1] }
          .toList()
      } else emptyList()
      variants.add(
        com.skydoves.compose.hotswan.palette.PaletteService.ManualVariant(
          id = id,
          name = name,
          description = description,
          screenshotPath = path,
          edits = edits,
          swatches = swatches,
        ),
      )
    }
    if (variants.isEmpty()) return """{"error":"No valid variants parsed from body"}"""
    val palette = com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
    val result = try {
      palette.showManualVariants(variants)
    } catch (e: com.skydoves.compose.hotswan.palette.PaletteService.PaletteRefusal) {
      return """{"error":${escapeJson(e.message ?: "show refused")},"refused":true}"""
    }
    return buildJsonObject {
      put("sessionId", result.sessionId)
      put("themeFile", result.themeFile)
      put("variantCount", result.variantCount)
      put("webUrl", result.webUrl)
      put("manual", true)
    }
  }

  /**
   * Returns the substring between the matching outer brackets of `"<key>": [ ... ]`, tracking nesting (arrays of
   * objects with nested arrays). Returns null if the key is absent or the brackets are unbalanced.
   */
  private fun extractTopLevelArray(json: String, key: String): String? {
    val needle = "\"$key\""
    var idx = json.indexOf(needle)
    if (idx < 0) return null
    idx = json.indexOf('[', idx + needle.length)
    if (idx < 0) return null
    var depth = 0
    var inStr = false
    var esc = false
    val start = idx + 1
    while (idx < json.length) {
      val ch = json[idx]
      when {
        esc -> esc = false
        inStr && ch == '\\' -> esc = true
        ch == '"' -> inStr = !inStr
        !inStr && ch == '[' -> depth++
        !inStr && ch == ']' -> {
          depth--
          if (depth == 0) return json.substring(start, idx)
        }
      }
      idx++
    }
    return null
  }

  /** Splits a JSON array body (without the outer `[]`) into top-level object substrings, tracking brace depth and string escapes. */
  private fun splitTopLevelObjects(arrayBody: String): List<String> {
    val out = mutableListOf<String>()
    var depth = 0
    var start = -1
    var inStr = false
    var esc = false
    for (i in arrayBody.indices) {
      val ch = arrayBody[i]
      when {
        esc -> esc = false
        inStr && ch == '\\' -> esc = true
        ch == '"' -> inStr = !inStr
        !inStr && ch == '{' -> {
          if (depth == 0) start = i
          depth++
        }
        !inStr && ch == '}' -> {
          depth--
          if (depth == 0 && start >= 0) {
            out.add(arrayBody.substring(start, i + 1))
            start = -1
          }
        }
      }
    }
    return out
  }

  /**
   * An action reply that always carries a reason with `success:false`. The service answers with a boolean, so the
   * two states it cannot distinguish (no session, unknown variant) are resolved here against the session it
   * exposes.
   */
  private fun paletteActionJson(variantId: String?, result: com.skydoves.compose.hotswan.palette.PaletteService.ActionResult): String {
    val id = if (variantId == null) "" else ""","variantId":${escapeJson(variantId)}"""
    return if (result.ok) {
      """{"success":true$id}"""
    } else {
      """{"success":false$id,"error":${escapeJson(result.reason)}}"""
    }
  }

  private fun handlePalettePreview(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val variantId = parseJsonString(body, "variantId")
      ?: return """{"success":false,"error":"Missing variantId"}"""
    val palette = com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
    return paletteActionJson(variantId, palette.preview(variantId))
  }

  private fun handlePaletteApply(exchange: HttpExchange): String {
    val body = exchange.requestBody.bufferedReader().readText()
    val variantId = parseJsonString(body, "variantId")
      ?: return """{"success":false,"error":"Missing variantId"}"""
    // The label the pick is recorded under.
    val reason = parseJsonString(body, "reason") ?: ""
    val palette = com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
    return paletteActionJson(variantId, palette.apply(variantId, reason))
  }

  private fun handlePaletteReset(): String {
    val palette = com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
    return paletteActionJson(null, palette.resetToBaseline())
  }

  /**
   * Serves a screenshot of the current palette session: a timeline snapshot the session recorded (`?id=N`), or
   * a manual session's screenshot by a path that session registered (`?path=<urlencoded>`, exact canonical
   * match). See [BridgePathGuard.paletteScreenshot].
   *
   * Either way only a real PNG, JPEG or WebP is sent, under the type its bytes say, so a caller cannot read
   * other files through this endpoint. Failures propagate to [GuardedHttpServer], which logs and answers 500.
   */
  private fun handlePaletteScreenshot(exchange: HttpExchange) {
    val params = (exchange.requestURI.rawQuery ?: "").split("&").mapNotNull {
      val eq = it.indexOf('=')
      if (eq < 0) null else it.substring(0, eq) to java.net.URLDecoder.decode(it.substring(eq + 1), "UTF-8")
    }.toMap()
    val image = BridgePathGuard.paletteScreenshot(
      params = params,
      snapshotFile = { id ->
        HotSwanService.getInstance(project).snapshotManager.getSnapshots().firstOrNull { it.id == id }
          ?.screenshotFile?.let(::File)
      },
      sessionShots = {
        com.skydoves.compose.hotswan.palette.PaletteService.getInstance(project)
          .currentSession()?.snapshots.orEmpty()
          .map { BridgePathGuard.SessionShot(it.screenshotId, it.screenshotPath) }
      },
    )
    if (image == null) {
      exchange.sendResponseHeaders(404, -1)
      return
    }
    val bytes = image.bytes
    exchange.responseHeaders.add("Content-Type", image.contentType)
    // The URL carries a token; keep it and the image out of the browser's disk cache.
    exchange.responseHeaders.add("Cache-Control", "no-store")
    exchange.sendResponseHeaders(200, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  /**
   * Serves the static palette web UI from `palette-web/` resources on the classpath.
   * Path mapping: `/palette` and `/palette/` -> `index.html`, `/palette/<file>` -> `<file>`.
   * Failures propagate to [GuardedHttpServer], which logs and answers 500.
   */
  private fun handlePaletteWebAsset(exchange: HttpExchange) {
    val rawPath = exchange.requestURI.path
    val relative = rawPath.removePrefix("/palette").trimStart('/').ifEmpty { "index.html" }
    if (relative.contains("..")) {
      exchange.sendResponseHeaders(400, -1)
      return
    }
    val stream = javaClass.classLoader.getResourceAsStream("palette-web/$relative")
    if (stream == null) {
      exchange.sendResponseHeaders(404, -1)
      return
    }
    val bytes = stream.use { it.readBytes() }
    val mime = when {
      relative.endsWith(".html") -> "text/html; charset=utf-8"
      relative.endsWith(".css") -> "text/css; charset=utf-8"
      relative.endsWith(".js") -> "application/javascript; charset=utf-8"
      relative.endsWith(".png") -> "image/png"
      relative.endsWith(".svg") -> "image/svg+xml"
      else -> "application/octet-stream"
    }
    exchange.responseHeaders.add("Content-Type", mime)
    exchange.sendResponseHeaders(200, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  // JSON helpers (no external dependency)

  private fun escapeJson(s: String): String {
    val sb = StringBuilder("\"")
    for (ch in s) {
      when (ch) {
        '"' -> sb.append("\\\"")
        '\\' -> sb.append("\\\\")
        '\n' -> sb.append("\\n")
        '\r' -> sb.append("\\r")
        '\t' -> sb.append("\\t")
        else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
      }
    }
    sb.append("\"")
    return sb.toString()
  }

  private class JsonObjectBuilder {
    private val entries = mutableListOf<String>()
    fun put(key: String, value: String) { entries.add("${escapeJsonStatic(key)}:${escapeJsonStatic(value)}") }
    fun put(key: String, value: Boolean) { entries.add("${escapeJsonStatic(key)}:$value") }
    fun put(key: String, value: Int) { entries.add("${escapeJsonStatic(key)}:$value") }
    fun put(key: String, value: Long) { entries.add("${escapeJsonStatic(key)}:$value") }
    fun put(key: String, value: Double) { entries.add("${escapeJsonStatic(key)}:$value") }
    /** Injects an already-serialized JSON value (object/array) under [key]; the caller owns its validity. */
    fun putRaw(key: String, rawJson: String) { entries.add("${escapeJsonStatic(key)}:$rawJson") }
    /** Serializes a string-to-string map as a nested JSON object (keys and values escaped). */
    fun putStringMap(key: String, map: Map<String, String>) {
      val obj = map.entries.joinToString(",") { "${escapeJsonStatic(it.key)}:${escapeJsonStatic(it.value)}" }
      entries.add("${escapeJsonStatic(key)}:{$obj}")
    }
    fun putArray(key: String, values: List<String>) {
      val arr = values.joinToString(",") { escapeJsonStatic(it) }
      entries.add("${escapeJsonStatic(key)}:[$arr]")
    }
    fun putIntArray(key: String, values: List<Int>) {
      entries.add("${escapeJsonStatic(key)}:[${values.joinToString(",")}]")
    }
    fun build(): String = "{${entries.joinToString(",")}}"
  }

  private class JsonArrayBuilder {
    private val items = mutableListOf<String>()
    fun addObject(block: JsonObjectBuilder.() -> Unit) {
      items.add(JsonObjectBuilder().apply(block).build())
    }
    fun build(): String = "[${items.joinToString(",")}]"
  }

  private fun buildJsonObject(block: JsonObjectBuilder.() -> Unit): String =
    JsonObjectBuilder().apply(block).build()

  private fun buildJsonArray(block: JsonArrayBuilder.() -> Unit): String =
    JsonArrayBuilder().apply(block).build()

  private fun parseJsonString(json: String, key: String): String? {
    val pattern = """"$key"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)""""
    return Regex(pattern).find(json)?.groupValues?.get(1)
      ?.replace("\\n", "\n")?.replace("\\t", "\t")?.replace("\\\"", "\"")?.replace("\\\\", "\\")
  }

  private fun parseJsonInt(json: String, key: String): Int? {
    val pattern = """"$key"\s*:\s*(-?\d+)"""
    return Regex(pattern).find(json)?.groupValues?.get(1)?.toIntOrNull()
  }

  /** `true` only when [key] is present and literally `true`; a missing key is not a success. */
  private fun parseJsonBoolean(json: String, key: String): Boolean =
    Regex(""""$key"\s*:\s*(true|false)""").find(json)?.groupValues?.get(1) == "true"

  private fun parseJsonStringArray(json: String, key: String): List<String> {
    val pattern = """"$key"\s*:\s*\[([^\]]*)\]"""
    val arrayContent = Regex(pattern).find(json)?.groupValues?.get(1) ?: return emptyList()
    return Regex(""""([^"\\]*(?:\\.[^"\\]*)*)"""").findAll(arrayContent)
      .map { it.groupValues[1] }
      .toList()
  }

  /**
   * Locates the most recent APK AGP produced under `<module>/build/outputs/apk/[<flavor>/]<buildType>/`. Used by
   * `/api/run` to find the APK after `assembleDebug` so the bridge can `adb install` it on the selected device.
   */
  private fun findLocalApkFile(projectBasePath: String, modulePath: String, buildVariant: String): File? {
    val moduleDir = modulePath.removePrefix(":").replace(':', '/')
    val apkDir = File(projectBasePath, "$moduleDir/build/outputs/apk/$buildVariant")
    if (apkDir.exists()) {
      val apk = apkDir.walkTopDown()
        .filter { it.isFile && it.extension == "apk" }
        .maxByOrNull { it.lastModified() }
      if (apk != null) return apk
    }
    val buildTypeSuffix = listOf("Debug", "Release").firstOrNull { buildVariant.endsWith(it, ignoreCase = true) }
    if (buildTypeSuffix != null) {
      val flavor = buildVariant.removeSuffix(buildTypeSuffix).takeIf { it.isNotEmpty() }
        ?: buildVariant.removeSuffix(buildTypeSuffix.lowercase()).takeIf { it.isNotEmpty() }
      if (flavor != null) {
        val flavorDir = File(projectBasePath, "$moduleDir/build/outputs/apk/${flavor.lowercase()}/${buildTypeSuffix.lowercase()}")
        if (flavorDir.exists()) {
          val apk = flavorDir.walkTopDown()
            .filter { it.isFile && it.extension == "apk" }
            .maxByOrNull { it.lastModified() }
          if (apk != null) return apk
        }
      }
    }
    return null
  }

  companion object {
    private const val MAX_LOG_ENTRIES = 500

    /**
     * Answer for an adb-only endpoint when the session has no real device ([pickAdbSerialOrNull] returned `null`:
     * a Desktop-only or iOS-simulator-only selection). Shelling out with a pseudo-serial, or with no `-s` (acting on
     * whatever device is attached), would be wrong, so the caller learns the request does not apply to a non-adb
     * target. Endpoints with an iOS leg (screenshot, the five input actions) try that leg first.
     */
    private const val NO_ADB_DEVICE_ERROR: String =
      """{"error":"No adb device for this session — the selected target is the Desktop (JVM) app or an iOS simulator, neither of which has an adb device. Select an Android device to use this endpoint."}"""

    /**
     * How long `/api/reload` waits for its own before/after pair once the reload has reached a terminal state: the
     * configured capture delay (500 ms by default) plus one `adb exec-out screencap` (deadline 10 s). Expiring
     * means the reply carries no id, never a wrong one, because the id is produced by the capture itself.
     */
    private const val SNAPSHOT_PAIR_WAIT_MS: Long = 15_000L

    /**
     * For a snapshot recorded before HotSwan tracked pairing decisions (restored from older on-disk metadata).
     * "Not recorded" is the truthful answer.
     */
    private const val MISSING_PAIR_UNRECORDED_REASON: String =
      "this snapshot was recorded before HotSwan tracked why a before-image is missing, so the " +
        "reason was not measured. Trigger a fresh reload via /api/reload and use the snapshotId it " +
        "returns."

    /**
     * Why a `/api/screenshot` snapshot has no "before", and what to call instead. A property of the endpoint, not a
     * failure, so it is stated once, at creation.
     */
    private const val STANDALONE_SCREENSHOT_REASON: String =
      "this snapshot is a standalone screenshot, so there is nothing it could be a change FROM. " +
        "Use the snapshotId returned by /api/reload (MCP: hotswan_reload), which captures the screen " +
        "before the reload and again after it settled."

    /** Said when a reload produced no before/after pair, in place of an id; names each cause the caller can check. */
    private const val NO_SNAPSHOT_PAIR_NOTE: String =
      "no before/after pair for this reload: the session has no adb device (Desktop / iOS-simulator " +
        "targets have no adb screen), the reload produced no outcome to pair, or the post-reload " +
        "screencap did not return in time. /api/snapshots lists what was recorded."

    /** The Android agent leg's "nothing answered" reason; names both plausible causes so the caller can act. */
    private const val ANDROID_UNREACHABLE_REASON: String =
      "could not reach the app's HotSwan reload server on the forwarded port — is the app running " +
        "on the selected device, and was it built with the HotSwan Gradle plugin applied?"

    private fun escapeJsonStatic(s: String): String {
      val sb = StringBuilder("\"")
      for (ch in s) {
        when (ch) {
          '"' -> sb.append("\\\"")
          '\\' -> sb.append("\\\\")
          '\n' -> sb.append("\\n")
          '\r' -> sb.append("\\r")
          '\t' -> sb.append("\\t")
          else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
        }
      }
      sb.append("\"")
      return sb.toString()
    }
  }
}

/**
 * One reload server the reload-health endpoint should poll: a human [label] and the host port. [ios] selects the
 * wire dialect: `false` is a JVM `HotSwanV2Server` (0x15 frame, [ReloadHealthClient]), `true` the Kotlin/Native
 * iOS-simulator server (0x1D frame, [IosReloadHealthClient]), whose [port] may be
 * [IOS_RELOAD_HEALTH_PORT_UNRESOLVED] when no reload server was discoverable (the leg polls unavailable).
 */
internal data class ReloadHealthTarget(val label: String, val port: Int, val ios: Boolean = false)

/**
 * The longest an agent's reload suppresses its own files in the watcher: the endpoint waits up to 60 s for the
 * reload and clears the suppression when it returns, so this only bounds a request that never returns.
 */
internal const val BRIDGE_RELOAD_SUPPRESSION_MS: Long = 90_000L

/**
 * A file an agent named, as the absolute path the watcher's events carry. A relative path is taken from the
 * project root, where an agent's working copy is; resolving it against the IDE's working directory would suppress
 * nothing and let the watcher start a duplicate reload.
 */
internal fun bridgeFileAbsolutePath(path: String, basePath: String?): String {
  val file = java.io.File(path)
  val absolute = if (file.isAbsolute || basePath == null) file else java.io.File(basePath, path)
  // Forward slashes, as the VFS paths it is compared with are on Windows too (#43).
  return absolute.toPath().normalize().toString().replace('\\', '/')
}

/** Label for the Android leg (adb-forwarded device server). */
internal const val RELOAD_HEALTH_TARGET_ANDROID: String = "android"

/** Label for the JVM-desktop leg (in-process server on [DESKTOP_INTERPRETER_PORT], no adb). */
internal const val RELOAD_HEALTH_TARGET_DESKTOP: String = "desktop"

/**
 * Label for one iOS-simulator leg, keyed by the UDID's stable 8-char prefix (multi-simulator sessions get one leg
 * each, like the literal push's `iOS(<8>)` result labels).
 */
internal fun iosReloadHealthTargetLabel(udid: String): String = "ios(${udid.take(8)})"

/**
 * Sentinel port for a selected iOS simulator whose reload server could not be discovered (app not running, port
 * file absent). The target still exists, since the reload pushes to that leg, but the poll returns `null`
 * (unavailable) instead of dialing anything.
 */
internal const val IOS_RELOAD_HEALTH_PORT_UNRESOLVED: Int = -1

/**
 * Which server(s) `/api/reload-health` must poll for a given device selection. Pure and unit-tested; the iOS port
 * discovery (process spawns) is injected via [resolveIosPort], defaulting to "none found".
 *
 * Derived from the same [planReloadTargets] routing every reload uses, so health reports on exactly the legs the
 * reload pushes to:
 *  - Desktop-only selection: the desktop server on [DESKTOP_INTERPRETER_PORT] (8621).
 *  - Android-only or an empty selection: [androidPort] alone.
 *  - Multiple legs: Android first (it stays the primary target, so it also wins the aggregated `firstClass`), then
 *    Desktop, then one leg per selected `iossim:<UDID>` in selection order.
 *  - An iOS simulator whose server [resolveIosPort] cannot find still gets a target (with
 *    [IOS_RELOAD_HEALTH_PORT_UNRESOLVED]), so the leg is reported unavailable rather than missing.
 */
internal fun resolveReloadHealthTargets(
  selectedSerials: Collection<String>,
  androidPort: Int,
  resolveIosPort: (udid: String) -> Int? = { null },
): List<ReloadHealthTarget> {
  val plan = planReloadTargets(selectedSerials)
  return buildList {
    if (plan.includeAndroid) add(ReloadHealthTarget(RELOAD_HEALTH_TARGET_ANDROID, androidPort))
    if (plan.includeDesktop) add(ReloadHealthTarget(RELOAD_HEALTH_TARGET_DESKTOP, DESKTOP_INTERPRETER_PORT))
    if (plan.includeIos) {
      for (udid in plan.iosUdids) {
        add(
          ReloadHealthTarget(
            label = iosReloadHealthTargetLabel(udid),
            port = resolveIosPort(udid) ?: IOS_RELOAD_HEALTH_PORT_UNRESOLVED,
            ios = true,
          ),
        )
      }
    }
  }
}

/**
 * Polls one resolved [target] with its own wire dialect: a JVM leg (Android/Desktop) speaks the `0x15` reload-health
 * frame ([ReloadHealthClient]), an iOS leg the `0x1D` frame ([IosReloadHealthClient]); an iOS leg whose server was
 * never discovered ([IOS_RELOAD_HEALTH_PORT_UNRESOLVED]) is unavailable without dialing. `null` means unavailable.
 */
internal fun pollReloadHealthTarget(target: ReloadHealthTarget): ReloadHealth? = when {
  !target.ios -> ReloadHealthClient.pollReloadHealth(target.port)
  target.port <= 0 -> null
  else -> IosReloadHealthClient.poll(target.port)
}

/**
 * `0x1D` iOS reload-health pull, the Kotlin/Native counterpart of [ReloadHealthClient]: a fresh socket per poll, a
 * hand-rolled frame, regex parsing, and `null` on any failure so the leg degrades to "unavailable", never an error.
 * The device answers from its crash backstop's containment ledger (`IosReloadHealthRecorder`): unhandled exceptions
 * it suppressed to keep the app alive.
 *
 * An old runtime without the health handler routes any non-`0x0F` frame to its op-stream handler and replies with an
 * `0x1C` Failed frame; the type-byte check maps that (and any other unexpected reply) to `null`.
 *
 * The frame ids mirror `Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST/_RESPONSE` (0x1D/0x1E) and the Kotlin/Native
 * `IosReloadHealthHandler`; they are duplicated locally because the plugin does not depend on `:protocol`.
 */
internal object IosReloadHealthClient {

  private const val FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST: Byte = 0x1D
  private const val FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE: Byte = 0x1E

  private const val CONNECT_TIMEOUT_MS: Int = 2_000
  private const val SOCKET_TIMEOUT_MS: Int = 1_500
  private const val MAX_RESPONSE_BYTES: Int = 16 * 1024

  /** Sends a no-payload `0x1D` request to `127.0.0.1:<port>` and decodes the `0x1E` reply, or null. */
  fun poll(port: Int): ReloadHealth? = pollJson(port)?.let(::parse)

  /**
   * The `0x1E` reply's JSON as the app sent it, or null: for a reader that needs a field [ReloadHealth], which is
   * shared with the JVM legs, does not carry.
   */
  fun pollJson(port: Int): String? = try {
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
      socket.soTimeout = SOCKET_TIMEOUT_MS
      socket.getOutputStream().apply {
        write(byteArrayOf(FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 0))
        flush()
      }
      val input = DataInputStream(socket.getInputStream())
      val type = input.readByte()
      if (type != FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE) {
        null // old runtime (0x1C op-stream Failed) or a foreign server: leg unavailable, not an error.
      } else {
        val size = input.readInt()
        if (size !in 0..MAX_RESPONSE_BYTES) {
          null
        } else {
          val payload = ByteArray(size).also { input.readFully(it) }
          String(payload, Charsets.UTF_8)
        }
      }
    }
  } catch (_: Exception) {
    null
  }

  /**
   * Whether the reply says none of the app's recomposers is running: the composition has stopped (a runtime sends
   * `"runningRecomposers":0` only then), and nothing pushed to it can reach the screen until it restarts.
   */
  internal fun compositionStopped(json: String): Boolean =
    Regex(""""runningRecomposers"\s*:\s*0\b""").containsMatchIn(json)

  /** The reply's last contained throwable (its class simple name), or null. */
  internal fun lastContainedKey(json: String): String? =
    Regex(""""lastContainedKey"\s*:\s*"([^"]+)"""").find(json)?.groupValues?.get(1)

  /**
   * Maps the Kotlin/Native payload `{containedCount, lastContainedAt?, lastContainedKey?, reloadGeneration}` onto
   * [ReloadHealth]:
   *  - `caughtCount` = `containedCount`. A containment is a caught crash: the backstop swallowed an unhandled
   *    exception to keep the process alive, close to what Compose's caught live-edit error count means on the JVM
   *    legs. It can over-report: the backstop suppresses every unhandled exception inside its post-reload window
   *    without inspecting it, so a containment may be the app's own exception that landed in that window (see
   *    `IosReloadCrashBackstop.containmentNote` for why a type allow-list cannot narrow it as on the JVM).
   *  - `firstClass` = `lastContainedKey` (the contained throwable's class simple name).
   *  - `recoverable` = `containedCount > 0`: a reported containment means the process survived (the unrecoverable
   *    shape, the loop guard, aborts the app and the leg then reports unavailable). With zero containments it is
   *    `false`, matching a clean JVM leg.
   *  - `reloadAttributable` = `false`: on the JVM it means "a signature change hot reload cannot apply, rebuild and
   *    reinstall", which a contained coroutine crash is not.
   *
   * Tolerant like [ReloadHealthClient.parse]: `containedCount` is required (else `null`); the optional fields and
   * `reloadGeneration` may be absent; unknown fields are ignored.
   */
  internal fun parse(json: String): ReloadHealth? {
    val contained = Regex(""""containedCount"\s*:\s*(\d+)""")
      .find(json)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val lastKey = Regex(""""lastContainedKey"\s*:\s*"([^"]+)"""").find(json)?.groupValues?.get(1)
    return ReloadHealth(
      caughtCount = contained,
      firstClass = lastKey,
      recoverable = contained > 0,
      reloadAttributable = false,
    )
  }
}

/**
 * One agent-frame round trip's outcome, classified so the endpoints can tell the degradations apart (an old runtime
 * is "unsupported", a dead app "unavailable", neither an error):
 *  - [Data]: the expected reply frame arrived; [Data.json] is the device payload verbatim.
 *  - [Unsupported]: the server answered with a different frame type. Old runtimes land here: a Kotlin/Native one
 *    routes any unknown type to its op-stream handler and replies `0x1C` Failed, and a JVM `HotSwanV2Server` that
 *    predates these frames writes an `InterpreterReloadResponse.Failed` before closing.
 *  - [Unavailable]: nothing usable answered (connect refused, timeout, EOF, oversized reply).
 */
internal sealed interface AgentFrameReply {
  data class Data(val json: String) : AgentFrameReply
  object Unsupported : AgentFrameReply
  object Unavailable : AgentFrameReply
}

/**
 * The `0x13` stats, `0x17` semantics and `0x19` input-action pulls against a HotSwan reload server, the agent-frame
 * sibling of [IosReloadHealthClient]: a fresh socket per call, hand-rolled frames, and every failure classified,
 * never thrown.
 *
 * One client for both legs: the JVM `HotSwanV2Server` and the Kotlin/Native iOS server speak the same
 * `[type][size:4 BE][payload]` dialect on these frames and emit the same reply shape
 * (`ComposeSemanticsReader.buildTreeJson` matches `IosAgentDrivingHandler.buildSemanticsJson`), so only port
 * discovery differs (`simctl get_app_container` on iOS, `adb forward` on Android), and that lives in the callers.
 *
 * The frame ids mirror `Protocol.FRAME_TYPE_STATS_REQUEST/_RESPONSE` (0x13/0x14),
 * `FRAME_TYPE_SEMANTICS_REQUEST`/`FRAME_TYPE_SEMANTICS_DATA` (0x17/0x18), `FRAME_TYPE_INPUT_ACTION_REQUEST/_RESPONSE`
 * (0x19/0x1A) and the Kotlin/Native `IosAgentDrivingHandler`, duplicated locally because the plugin does not depend
 * on `:protocol`; changing an id requires changing all three sites together. The `0x19` request body is the
 * `Messages.InputActionRequest` JSON built by [buildInputActionJson]; replies are passed through verbatim.
 */
internal object AgentFrameClient {

  private const val FRAME_TYPE_STATS_REQUEST: Byte = 0x13
  private const val FRAME_TYPE_STATS_RESPONSE: Byte = 0x14
  private const val FRAME_TYPE_SEMANTICS_REQUEST: Byte = 0x17
  private const val FRAME_TYPE_SEMANTICS_DATA: Byte = 0x18
  private const val FRAME_TYPE_INPUT_ACTION_REQUEST: Byte = 0x19
  private const val FRAME_TYPE_INPUT_ACTION_RESPONSE: Byte = 0x1A

  private const val CONNECT_TIMEOUT_MS: Int = 2_000

  /** Stats read only atomics on the accept worker, so the health poll's tight budget fits. */
  private const val STATS_READ_TIMEOUT_MS: Int = 1_500

  /** Dump and action requests hop to the app's main thread (`dispatch_sync`), so allow real UI-thread time. */
  private const val MAIN_HOP_READ_TIMEOUT_MS: Int = 5_000

  /** A semantics dump of a large screen is far beyond the health reply's 16 KiB; matches the server's `MAX_PAYLOAD_BYTES`. */
  private const val MAX_SEMANTICS_RESPONSE_BYTES: Int = 4 * 1024 * 1024

  private const val MAX_SMALL_RESPONSE_BYTES: Int = 64 * 1024

  /** Pulls the semantics tree (`0x17` to `0x18` `SemanticsTreeData` JSON). */
  fun requestSemantics(port: Int): AgentFrameReply = roundTrip(
    port,
    FRAME_TYPE_SEMANTICS_REQUEST,
    ByteArray(0),
    FRAME_TYPE_SEMANTICS_DATA,
    MAIN_HOP_READ_TIMEOUT_MS,
    MAX_SEMANTICS_RESPONSE_BYTES,
  )

  /** Pulls the reload/stats counters (`0x13` to `0x14` stats JSON). */
  fun requestStats(port: Int): AgentFrameReply = roundTrip(
    port,
    FRAME_TYPE_STATS_REQUEST,
    ByteArray(0),
    FRAME_TYPE_STATS_RESPONSE,
    STATS_READ_TIMEOUT_MS,
    MAX_SMALL_RESPONSE_BYTES,
  )

  /** Invokes a semantics action (`0x19` `InputActionRequest` JSON to `0x1A` `InputActionResponse`). */
  fun performAction(port: Int, nodeId: Int, action: String, args: Map<String, String>): AgentFrameReply =
    roundTrip(
      port,
      FRAME_TYPE_INPUT_ACTION_REQUEST,
      buildInputActionJson(nodeId, action, args).toByteArray(Charsets.UTF_8),
      FRAME_TYPE_INPUT_ACTION_RESPONSE,
      MAIN_HOP_READ_TIMEOUT_MS,
      MAX_SMALL_RESPONSE_BYTES,
    )

  /**
   * The `Messages.InputActionRequest` JSON body (`{"nodeId":N,"action":"...","args":{...}}`). Pure and unit-tested,
   * including escaping: the device parser must read back exactly what the caller sent.
   */
  internal fun buildInputActionJson(nodeId: Int, action: String, args: Map<String, String>): String =
    buildString {
      append("{\"nodeId\":").append(nodeId)
      append(",\"action\":").append(jsonString(action))
      append(",\"args\":{")
      var first = true
      for ((k, v) in args) {
        if (!first) append(',')
        first = false
        append(jsonString(k)).append(':').append(jsonString(v))
      }
      append("}}")
    }

  private fun jsonString(s: String): String = buildString(s.length + 2) {
    append('"')
    for (ch in s) {
      when {
        ch == '"' -> append("\\\"")
        ch == '\\' -> append("\\\\")
        ch == '\n' -> append("\\n")
        ch == '\r' -> append("\\r")
        ch == '\t' -> append("\\t")
        ch.code < 0x20 -> append("\\u%04x".format(ch.code))
        else -> append(ch)
      }
    }
    append('"')
  }

  /** One `[type][size:4 BE][payload]` request, one framed reply, classified (see [AgentFrameReply]). */
  private fun roundTrip(
    port: Int,
    requestType: Byte,
    requestPayload: ByteArray,
    expectedResponseType: Byte,
    readTimeoutMs: Int,
    maxResponseBytes: Int,
  ): AgentFrameReply = try {
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
      socket.soTimeout = readTimeoutMs
      socket.getOutputStream().apply {
        val frame = ByteArray(5 + requestPayload.size)
        frame[0] = requestType
        frame[1] = (requestPayload.size ushr 24).toByte()
        frame[2] = (requestPayload.size ushr 16).toByte()
        frame[3] = (requestPayload.size ushr 8).toByte()
        frame[4] = requestPayload.size.toByte()
        requestPayload.copyInto(frame, 5)
        write(frame)
        flush()
      }
      val input = DataInputStream(socket.getInputStream())
      val type = input.readByte()
      if (type != expectedResponseType) {
        // An old runtime routes unknown frames to its op-stream handler, which replies `0x1C` Failed.
        AgentFrameReply.Unsupported
      } else {
        val size = input.readInt()
        if (size !in 0..maxResponseBytes) {
          AgentFrameReply.Unavailable
        } else {
          val payload = ByteArray(size).also { input.readFully(it) }
          AgentFrameReply.Data(String(payload, Charsets.UTF_8))
        }
      }
    }
  } catch (_: Exception) {
    // An EOF here is not reclassified as [Unsupported]: a JVM `HotSwanV2Server` that predates these frames writes an
    // `InterpreterReloadResponse.Failed` first, so an old runtime already landed in the foreign-reply branch above. A
    // socket that yields nothing after a write is a connection that died (the app was killed, the forward dropped),
    // and telling the user to rebuild would point the wrong way.
    AgentFrameReply.Unavailable
  }

  /**
   * The screen-pixel `bounds` of node [nodeId] in a `0x18` dump, or `null` when it is absent or has no bounds. Lets
   * an adb coordinate fallback (tap, swipe) resolve a nodeId against the same tree the agent read. Scans rather than
   * parses: the payload is a fixed hand-rolled shape (both legs emit fields in this order) and the plugin has no JSON
   * parser on its classpath. Pure and unit-tested.
   */
  internal fun findBounds(dumpJson: String, nodeId: Int): List<Int>? {
    // `(?!"id":)` keeps the lazy span inside one node object (every node starts `{"id":`), so a label containing
    // `"bounds":[` can only make this miss, never report another node's rectangle. A miss makes the caller refuse by
    // name.
    val match = Regex(
      """\{"id":$nodeId,"parentId":-?\d+,(?:(?!"id":)[\s\S])*?"bounds":\[([^\]]*)\]""",
    ).find(dumpJson) ?: return null
    val bounds = match.groupValues[1]
      .split(',')
      .mapNotNull { it.trim().toIntOrNull() }
    return bounds.takeIf { it.size >= 4 }
  }
}

/** The `/api/reload-health` top-level answer, aggregated across every polled leg. */
internal data class AggregatedReloadHealth(
  val available: Boolean,
  val caughtCount: Int,
  val degraded: Boolean,
  val firstClass: String,
  val recoverable: Boolean,
  val reloadAttributable: Boolean,
)

/**
 * Folds the per-leg health polls into the single top-level answer. Pure and unit-tested. `null` health means that
 * leg's app was not reachable.
 *
 * Conservative, like the reload path's rule that every selected leg is a real app that must be healthy (see
 * `HotReloadService.runLiteralPatch`):
 *  - `available` = at least one leg answered (so a single-leg selection behaves as a plain poll); the per-leg
 *    `legs` array says which one is down.
 *  - `caughtCount` = the sum, and `degraded` = any leg degraded: a stale subtree on either app is a degraded
 *    reload, never masked by a clean sibling.
 *  - `firstClass` = the first leg's first exception class (Android first), so the field names a real, attributable
 *    error rather than an invented merge.
 *  - `recoverable` = true only if every degraded leg says recoverable; with no degraded leg it echoes the first
 *    reachable leg.
 *  - `reloadAttributable` = any leg: a signature change on either app means "rebuild and reinstall".
 */
internal fun aggregateReloadHealth(
  legs: List<Pair<ReloadHealthTarget, ReloadHealth?>>,
): AggregatedReloadHealth {
  val reachable = legs.mapNotNull { it.second }
  if (reachable.isEmpty()) {
    return AggregatedReloadHealth(
      available = false,
      caughtCount = 0,
      degraded = false,
      firstClass = "",
      recoverable = false,
      reloadAttributable = false,
    )
  }
  val degradedLegs = reachable.filter { it.caughtCount > 0 }
  return AggregatedReloadHealth(
    available = true,
    caughtCount = reachable.sumOf { it.caughtCount },
    degraded = degradedLegs.isNotEmpty(),
    firstClass = reachable.firstNotNullOfOrNull { leg -> leg.firstClass?.takeIf { it.isNotEmpty() } } ?: "",
    recoverable = if (degradedLegs.isEmpty()) reachable.first().recoverable else degradedLegs.all { it.recoverable },
    reloadAttributable = reachable.any { it.reloadAttributable },
  )
}

/**
 * The `/api/reload` response body, decided in one pure place so the freshness filter and the `success` rule are
 * covered by an ordinary unit test. `success` comes only from an outcome recorded for this request, never from the
 * service state.
 */
internal data class ReloadApiResponse(
  val success: Boolean,
  val health: String,
  val reloadedCount: Int,
  val nothingApplied: Boolean,
  val partialReinstall: Boolean,
  val restartRequired: Boolean,
  val fastPath: Boolean,
  val message: String,
)

/**
 * The message for the third outcome, neither applied nor failed but not measured. `success` is `false` there
 * (nothing proves the edit is live), and this says why.
 */
internal const val RELOAD_NOT_MEASURED_MESSAGE: String =
  "no reload outcome was recorded for this request — HotSwan did not measure whether the edit applied " +
    "(the reload may still be running, or another save superseded it). This is NOT a reported failure: " +
    "re-check with /api/reload-health or save again."

/**
 * Builds the `/api/reload` body from the service's last recorded outcome. [requestStartMs] must be the instant the
 * request began (before `triggerReload`): an older outcome measured a different edit and is dropped by
 * [outcomeForRequest], leaving the unmeasured shape.
 */
internal fun reloadApiResponse(lastOutcome: ReloadOutcome?, requestStartMs: Long): ReloadApiResponse {
  val outcome = outcomeForRequest(lastOutcome, requestStartMs)
  return ReloadApiResponse(
    success = outcome?.ok == true,
    health = outcome?.health ?: "unknown",
    reloadedCount = outcome?.reloadedCount ?: -1,
    nothingApplied = outcome?.nothingApplied ?: false,
    partialReinstall = outcome?.health == "partial_reinstall",
    restartRequired = outcome?.restartRequired ?: false,
    fastPath = outcome?.fastPath ?: false,
    message = outcome?.message ?: RELOAD_NOT_MEASURED_MESSAGE,
  )
}

/**
 * The `reason` string for an all-legs-unreachable `/api/reload-health`. Pure and unit-tested. The Android-only
 * wording is kept stable (consumers read it); a Desktop leg names the port it probed, since "the device" means
 * nothing for a JVM-desktop app that is not running; an iOS leg says the reload server publishes its port only
 * while the app runs.
 */
internal fun unreachableReloadHealthReason(targets: List<ReloadHealthTarget>): String {
  val single = targets.singleOrNull()
  val probed = targets.joinToString(", ") { "${it.label}:${it.port}" }
  return when {
    single == null && targets.size > 1 ->
      "could not reach any selected target ($probed) — app(s) not running?"
    single != null && single.label == RELOAD_HEALTH_TARGET_DESKTOP ->
      "could not reach the Desktop (JVM) app on 127.0.0.1:${single.port} (app not running?)"
    single != null && single.ios ->
      "could not reach the iOS simulator app (is it running with a HotSwan reload server?)"
    else -> "could not reach the device (app not running?)"
  }
}
