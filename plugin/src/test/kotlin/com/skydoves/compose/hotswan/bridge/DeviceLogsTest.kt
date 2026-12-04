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

import com.skydoves.compose.hotswan.device.BoundedCommandResult
import com.skydoves.compose.hotswan.device.COMMAND_NOT_SPAWNED
import com.skydoves.compose.hotswan.device.COMMAND_TIMED_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **`GET /api/device-logs`: the endpoint whose whole value is what it refuses to claim.**
 *
 * `/api/logs` serves 500 strings HotSwan composed itself; this one serves the device's. The failure mode
 * that matters here is therefore not a crash, it is a *lie*: an empty `lines` array that a caller reads
 * as "the app printed nothing" when the truth is "nothing was read". Three of the four legs below can
 * produce that lie (a Desktop session that has no stdout to capture, an unresolvable pid, a `log show`
 * that exited 64), so most of this file is spent pinning that each one says so instead.
 *
 * Every external process is injected through [DeviceLogCommandRunner], so the argv, the exit-code
 * handling and the fallback chain are all asserted with no device, no adb and no simulator attached,
 * which is the only way the `--pid` fallback and the timeout branch are testable at all.
 */
class DeviceLogsTest {

  // ── Fixtures ──────────────────────────────────────────────────────────────

  /** A refusal/disclosure asserted as text: `reason` and `note` are nullable by design (their
   *  absence is the "nothing to disclaim" case), and repeating `!!` at every assertion obscured
   *  which of the two a test was actually pinning. */
  private val DeviceLogLeg.reasonText: String get() = reason.orEmpty()
  private val DeviceLogLeg.noteText: String get() = note.orEmpty()

  private fun ok(output: String) = BoundedCommandResult(0, output)
  private fun failed(exit: Int, output: String) = BoundedCommandResult(exit, output)
  private fun timedOut(partial: String = "") = BoundedCommandResult(COMMAND_TIMED_OUT, partial)
  private fun notSpawned(message: String) = BoundedCommandResult(COMMAND_NOT_SPAWNED, message)

  /** Records what was forked and with which deadline, and answers from [reply]. */
  private class RecordingRunner(private val reply: (List<String>) -> BoundedCommandResult) :
    DeviceLogCommandRunner {
    val calls = mutableListOf<List<String>>()
    val deadlines = mutableListOf<Long>()
    override fun run(argv: List<String>, timeoutMs: Long): BoundedCommandResult {
      calls += argv
      deadlines += timeoutMs
      return reply(argv)
    }
  }

  private fun query(count: Int = 10, filter: String = "", target: DeviceLogTarget = DeviceLogTarget.ALL) =
    DeviceLogQuery(target, count, filter)

  private fun isPidof(argv: List<String>) = argv.contains("pidof")
  private fun isLogcat(argv: List<String>) = argv.contains("logcat")

  // A real `logcat -v threadtime` shape.
  private val LOGCAT_LINES = listOf(
    "09-12 11:02:41.001  4711  4711 D HotSwan : reload applied",
    "09-12 11:02:41.115  4711  4711 E AndroidRuntime: FATAL EXCEPTION: main",
    "09-12 11:02:41.115  4711  4711 E AndroidRuntime: java.lang.NullPointerException",
  ).joinToString("\n")

  // ── 1. Query parsing: the three params ────────────────────────────────────

  @Test fun `an empty query is all legs, the default count and no filter`() {
    val q = parseDeviceLogQuery("")
    assertEquals(DeviceLogTarget.ALL, q.target)
    assertEquals(DEVICE_LOG_DEFAULT_COUNT, q.count)
    assertEquals("", q.filter)
    assertNull(q.rejection)
  }

  @Test fun `count is clamped to the cap rather than honoured or rejected`() {
    // An agent asking for 100 000 lines means "as much as I can have". Answering 1 000 and saying 1 000
    // (the reply echoes `count`) is useful; erroring is not, and honouring it is an unbounded read.
    assertEquals(DEVICE_LOG_MAX_COUNT, parseDeviceLogQuery("count=100000").count)
    assertEquals(DEVICE_LOG_MAX_COUNT, parseDeviceLogQuery("count=${DEVICE_LOG_MAX_COUNT + 1}").count)
    assertEquals(DEVICE_LOG_MAX_COUNT, parseDeviceLogQuery("count=${DEVICE_LOG_MAX_COUNT}").count)
  }

  @Test fun `a zero, negative or unparseable count cannot produce an empty or inverted read`() {
    assertEquals(1, parseDeviceLogQuery("count=0").count)
    assertEquals(1, parseDeviceLogQuery("count=-40").count)
    assertEquals(DEVICE_LOG_DEFAULT_COUNT, parseDeviceLogQuery("count=lots").count)
    assertEquals(DEVICE_LOG_DEFAULT_COUNT, parseDeviceLogQuery("count=").count)
  }

  @Test fun `every target name parses, case-insensitively`() {
    assertEquals(DeviceLogTarget.ANDROID, parseDeviceLogQuery("target=android").target)
    assertEquals(DeviceLogTarget.IOS, parseDeviceLogQuery("target=ios").target)
    assertEquals(DeviceLogTarget.DESKTOP, parseDeviceLogQuery("target=desktop").target)
    assertEquals(DeviceLogTarget.ALL, parseDeviceLogQuery("target=all").target)
    assertEquals(DeviceLogTarget.ANDROID, parseDeviceLogQuery("target=Android").target)
    assertEquals(DeviceLogTarget.IOS, parseDeviceLogQuery("target=%20IOS%20").target)
  }

  @Test fun `an unknown target is REFUSED by name, and the refusal lists what is accepted`() {
    val q = parseDeviceLogQuery("target=emulator")
    val rejection = q.rejection
    assertNotNull("an unknown target must not silently fall back to `all`", rejection)
    assertTrue(rejection!!.startsWith("{\"error\":"))
    assertTrue(rejection.contains("unknown target"))
    assertTrue(rejection.contains("emulator"))
    for (known in DeviceLogTarget.entries) assertTrue(rejection.contains(known.param))
  }

  @Test fun `the filter is URL-decoded — a stack-trace substring is mostly spaces and dots`() {
    assertEquals("java.lang.NullPointerException", parseDeviceLogQuery("filter=java.lang.NullPointerException").filter)
    assertEquals("at com.foo", parseDeviceLogQuery("filter=at%20com.foo").filter)
    assertEquals("a b", parseDeviceLogQuery("filter=a+b").filter)
  }

  @Test fun `a filter containing its own = survives the split`() {
    // `handleLogs`'s `substringAfter("=")` idiom is enough for an integer and wrong for this: a caller
    // grepping `state=ERROR` would have searched for `state` and silently got different lines back.
    assertEquals("state=ERROR", parseDeviceLogQuery("filter=state%3DERROR").filter)
    assertEquals("a=b=c", parseDeviceLogQuery("filter=a=b=c").filter)
  }

  @Test fun `params compose in any order`() {
    val q = parseDeviceLogQuery("filter=Exception&target=android&count=7")
    assertEquals(DeviceLogTarget.ANDROID, q.target)
    assertEquals(7, q.count)
    assertEquals("Exception", q.filter)
  }

  // ── 2. The bounds ─────────────────────────────────────────────────────────

  @Test fun `without a filter the device is asked for exactly the caller's count`() {
    assertEquals(50, deviceLogScanWindow(50, ""))
  }

  @Test fun `with a filter the DEVICE window widens, so a filter can find rather than only remove`() {
    assertEquals(50 * DEVICE_LOG_FILTER_SCAN_FACTOR, deviceLogScanWindow(50, "Exception"))
  }

  @Test fun `the widened window is still capped — a filter is not an unbounded read`() {
    assertEquals(DEVICE_LOG_MAX_SCAN, deviceLogScanWindow(DEVICE_LOG_MAX_COUNT, "Exception"))
    assertTrue(deviceLogScanWindow(DEVICE_LOG_MAX_COUNT, "x") <= DEVICE_LOG_MAX_SCAN)
  }

  @Test fun `the line cap keeps the END of the log, which is where the crash is`() {
    val raw = (1..100).joinToString("\n") { "line$it" }
    val shaped = shapeDeviceLogLines(raw, filter = "", count = 3)
    assertEquals(listOf("line98", "line99", "line100"), shaped.lines)
    assertEquals(100, shaped.scanned)
  }

  @Test fun `the cap is a hard ceiling even when the tool over-delivers`() {
    // `logcat -t N` is the device-side bound, but a tool that ignores it must not blow the reply open.
    val raw = (1..9_999).joinToString("\n") { "line$it" }
    assertEquals(5, shapeDeviceLogLines(raw, filter = "", count = 5).lines.size)
  }

  @Test fun `blank lines are dropped and never spend the caller's budget`() {
    val shaped = shapeDeviceLogLines("a\n\n   \nb\n", filter = "", count = 10)
    assertEquals(listOf("a", "b"), shaped.lines)
    assertEquals(2, shaped.scanned)
  }

  // ── 3. The substring filter ───────────────────────────────────────────────

  @Test fun `the filter is a plain substring match, not a regex`() {
    val raw = "alpha\nbeta.gamma\nb.ta"
    assertEquals(listOf("beta.gamma"), shapeDeviceLogLines(raw, filter = "beta.gamma", count = 10).lines)
    // `.` must be literal: a regex would also match `b.ta`-style lines and quietly widen the answer.
    assertEquals(listOf("beta.gamma"), shapeDeviceLogLines(raw, filter = "eta.gam", count = 10).lines)
  }

  @Test fun `the filter is case-insensitive — an agent grepping nullpointer must find NullPointer`() {
    val shaped = shapeDeviceLogLines(LOGCAT_LINES, filter = "nullpointerexception", count = 10)
    assertEquals(1, shaped.lines.size)
    assertTrue(shaped.lines.single().contains("java.lang.NullPointerException"))
  }

  @Test fun `filtering narrows the lines but NOT the scanned count — the two are reported separately`() {
    val shaped = shapeDeviceLogLines(LOGCAT_LINES, filter = "AndroidRuntime", count = 10)
    assertEquals(2, shaped.lines.size)
    assertEquals(3, shaped.scanned)
  }

  @Test fun `the filter is applied BEFORE the cap, so count means matches and not candidates`() {
    val raw = (1..40).joinToString("\n") { if (it % 2 == 0) "hit $it" else "miss $it" }
    val shaped = shapeDeviceLogLines(raw, filter = "hit", count = 3)
    assertEquals(listOf("hit 36", "hit 38", "hit 40"), shaped.lines)
  }

  @Test fun `a leg-specific noise filter drops non-device chatter before anything else`() {
    val raw = "Timestamp               Ty Process[PID:TID]\nreal line"
    val shaped = shapeDeviceLogLines(raw, "", 10) { it.startsWith("Timestamp") }
    assertEquals(listOf("real line"), shaped.lines)
    assertEquals(1, shaped.scanned)
  }

  // ── 4. Android: the required leg ──────────────────────────────────────────

  @Test fun `a session with no adb device REFUSES by name instead of shelling adb at a pseudo-serial`() {
    val runner = RecordingRunner { fail("no device: nothing may be forked"); error("unreachable") }
    val leg = readAndroidDeviceLog(adbPath = "/sdk/adb", serial = null, packageName = "com.x", query = query(), runner = runner)
    assertFalse(leg.available)
    assertEquals(ANDROID_NO_DEVICE_REFUSAL, leg.reason)
    assertTrue(leg.lines.isEmpty())
    assertTrue(runner.calls.isEmpty())
  }

  @Test fun `a host with no adb REFUSES by name and says how to fix it`() {
    val leg = readAndroidDeviceLog(adbPath = null, serial = "emulator-5554", packageName = "com.x", query = query())
    assertFalse(leg.available)
    assertEquals(ANDROID_NO_ADB_REFUSAL, leg.reason)
    assertTrue(leg.reasonText.contains("ANDROID_HOME"))
  }

  @Test fun `the happy path scopes logcat to the app's OWN pid`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711\n") else ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "emulator-5554", "com.x", query(count = 10), runner)

    assertTrue(leg.available)
    assertEquals(4711, leg.pid)
    assertEquals(3, leg.lines.size)
    assertEquals(3, leg.scanned)
    assertEquals(SCOPE_PID, leg.scope)
    assertEquals("com.x", leg.scopedTo)
    // `--pid` is the strongest scoping here and still needs its caveat, like the weaker iOS scope. A
    // pid-scoped `lines:[]` reads as "the app is clean" when the correct reading is "its own process
    // printed nothing; its killer logged elsewhere".
    assertEquals(ANDROID_PID_SCOPE_NOTE, leg.note)
    assertEquals(
      listOf("/sdk/adb", "-s", "emulator-5554", "shell", "pidof", "com.x"),
      runner.calls.first(),
    )
    assertEquals(
      listOf(
        "/sdk/adb", "-s", "emulator-5554", "logcat", "-d", "-v", "threadtime", "--pid=4711", "-t", "10",
      ),
      runner.calls.last(),
    )
  }

  @Test fun `every fork carries a deadline — an unbounded device read is a hang on the HTTP executor`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok(LOGCAT_LINES) }
    readAndroidDeviceLog("/sdk/adb", "emulator-5554", "com.x", query(), runner)
    assertEquals(listOf(DEVICE_LOG_PIDOF_TIMEOUT_MS, DEVICE_LOG_READ_TIMEOUT_MS), runner.deadlines)
    assertTrue(runner.deadlines.all { it > 0 })
  }

  @Test fun `a blank serial is adb's single-device default, not a -s with an empty argument`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("7") else ok("x") }
    readAndroidDeviceLog("/sdk/adb", "", "com.x", query(), runner)
    assertFalse(runner.calls.any { it.contains("-s") })
    assertEquals("android(default device)", androidLegLabel(""))
  }

  @Test fun `an unresolvable pid falls back to the device-wide buffer and SAYS SO, naming the package`() {
    // The lie this prevents: a device-wide dump presented as if every line were the app's.
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("") else ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "emulator-5554", "com.x", query(), runner)

    assertTrue(leg.available)
    assertNull(leg.pid)
    assertFalse("the fallback command must carry no --pid", runner.calls.last().any { it.startsWith("--pid") })
    val note = leg.noteText
    assertTrue("the device-wide fallback must be disclosed", note.isNotEmpty())
    assertTrue(note.contains("DEVICE-WIDE"))
    assertTrue(note.contains("com.x"))
    assertTrue(note.contains("applicationIdSuffix"))
  }

  @Test fun `an applicationIdSuffix variant is recovered before the device-wide fallback is taken`() {
    // `com.x` configured, `com.x.debug` installed: the single commonest reason `pidof` comes back empty.
    val runner = RecordingRunner { argv ->
      when {
        isPidof(argv) && argv.last() == "com.x.debug" -> ok("9090")
        isPidof(argv) -> ok("")
        else -> ok(LOGCAT_LINES)
      }
    }
    val leg = readAndroidDeviceLog(
      "/sdk/adb", "emulator-5554", "com.x", query(), runner,
      resolveInstalledPackage = { "com.x.debug" },
    )
    assertEquals(9090, leg.pid)
    assertEquals("com.x.debug", leg.scopedTo)
    assertTrue(leg.noteText.contains("scoped to `com.x.debug`"))
    assertTrue("a prefix match can land on a subprocess or another app", leg.noteText.contains("prefix match"))
    assertTrue(runner.calls.last().contains("--pid=9090"))
  }

  @Test fun `no configured package names ITS OWN cause, not the pid one`() {
    val runner = RecordingRunner { ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "emulator-5554", "  ", query(), runner)
    assertTrue(leg.available)
    assertNull(leg.pid)
    assertTrue(leg.noteText.contains(ANDROID_NO_PACKAGE_CAUSE))
    assertTrue(leg.noteText.contains("DEVICE-WIDE"))
    assertTrue("no package means nothing to ask pidof about", runner.calls.none { isPidof(it) })
  }

  @Test fun `a filter widens the logcat -t window, not the reply`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(count = 5, filter = "AndroidRuntime"), runner)
    val logcat = runner.calls.last { isLogcat(it) }
    assertEquals((5 * DEVICE_LOG_FILTER_SCAN_FACTOR).toString(), logcat[logcat.indexOf("-t") + 1])
    assertEquals(2, leg.lines.size)
  }

  @Test fun `a timed-out logcat is a REFUSAL with a remedy, never an empty success`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else timedOut("half a line") }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)
    assertFalse("a partial, killed read must never be served as the log", leg.available)
    assertTrue(leg.lines.isEmpty())
    assertTrue(leg.reasonText.startsWith("android: "))
    assertTrue(leg.reasonText.contains("${DEVICE_LOG_READ_TIMEOUT_MS / 1000}s"))
    assertTrue(leg.reasonText.contains("adb kill-server"))
    // With nothing attached and no `-s`, `adb logcat` blocks waiting for a device instead of exiting 1,
    // so the commonest cause of this branch is the most boring one, and it has to be named first or the
    // reader debugs a device they never connected.
    assertTrue(leg.reasonText.contains("no device is attached"))
    assertTrue(leg.reasonText.indexOf("no device") < leg.reasonText.indexOf("unresponsive"))
  }

  @Test fun `a failed logcat carries the DEVICE's own first line — exit codes alone are not actionable`() {
    val runner = RecordingRunner { argv ->
      if (isPidof(argv)) ok("4711") else failed(1, "error: device 'emulator-5554' not found\n")
    }
    val leg = readAndroidDeviceLog("/sdk/adb", "emulator-5554", "com.x", query(), runner)
    assertFalse(leg.available)
    assertTrue(leg.reasonText.contains("exit 1"))
    assertTrue(leg.reasonText.contains("device 'emulator-5554' not found"))
    assertTrue("the caller must be able to reproduce the call", leg.source.contains("logcat"))
  }

  @Test fun `an adb that never started is distinguished from an adb that answered badly`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("1") else notSpawned("No such file or directory") }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)
    assertFalse(leg.available)
    assertTrue(leg.reasonText.contains("could not run adb"))
    assertTrue(leg.reasonText.contains("No such file or directory"))
  }

  @Test fun `a genuinely empty logcat says it is an empty READ, not a clean one`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok("") }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)
    assertTrue(leg.available)
    assertEquals(0, leg.scanned)
    assertTrue(leg.noteText.contains("empty read, not a clean one"))
  }

  @Test fun `a filter that matched nothing says how much was scanned before concluding it`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(filter = "OutOfMemory"), runner)
    assertTrue(leg.available)
    assertTrue(leg.lines.isEmpty())
    assertEquals(3, leg.scanned)
    assertTrue(leg.noteText.contains("no line among the 3 scanned matched"))
    assertTrue(leg.noteText.contains("OutOfMemory"))
  }

  @Test fun `a logcat that rejects --pid (pre-API-24) is retried device-wide rather than refused`() {
    // Compose's floor is API 21, so a HotSwan user can be on a device whose logcat has no `--pid`.
    // Refusing there would hand them no log at all for a device that has a perfectly good one.
    val runner = RecordingRunner { argv ->
      when {
        isPidof(argv) -> ok("4711")
        argv.any { it.startsWith("--pid") } -> failed(1, "Unrecognized argument: --pid=4711\n")
        else -> ok(LOGCAT_LINES)
      }
    }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)

    assertTrue(leg.available)
    assertEquals(3, leg.lines.size)
    assertNull("a pid that did NOT scope the read must not be reported as though it had", leg.pid)
    assertFalse(leg.source.contains("--pid"))
    assertEquals(SCOPE_DEVICE_WIDE, leg.scope)
    assertTrue("the DEVICE's own words make the claim checkable", leg.noteText.contains("Unrecognized argument"))
    assertTrue("…and the API-24 story is labelled a hypothesis, not asserted as observed",
      leg.noteText.contains("hypothesis, not something observed"))
    assertTrue("the resolved pid is still named so the caller can grep for it", leg.noteText.contains("4711"))
    assertTrue(leg.noteText.contains("DEVICE-WIDE"))
  }

  @Test fun `the device-wide retry cannot launder a REAL failure into a dump`() {
    // An offline device fails both attempts; the reply must be the original refusal, not a fallback.
    val runner = RecordingRunner { argv ->
      if (isPidof(argv)) ok("4711") else failed(1, "error: device offline\n")
    }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)
    assertFalse(leg.available)
    assertTrue(leg.reasonText.contains("device offline"))
    assertEquals(4711, leg.pid)
  }

  @Test fun `a TIMED-OUT logcat is not retried — a wedged device would just blow the deadline twice`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else timedOut() }
    readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)
    assertEquals("pidof + one logcat, never a second 15s wait", 2, runner.calls.size)
  }

  @Test fun `pidof's multi-process output resolves to the main process`() {
    assertEquals(4711, parsePidofOutput("4711 4820 4999\n"))
    assertEquals(4711, parsePidofOutput("  4711  "))
    assertNull(parsePidofOutput(""))
    assertNull(parsePidofOutput("\n"))
    assertNull("pid 0 is not a process this endpoint can scope to", parsePidofOutput("0"))
  }

  // ── 5. iOS simulator ──────────────────────────────────────────────────────

  @Test fun `the iOS read is a log SHOW query, never the tail's never-exiting log stream`() {
    val argv = buildIosLogShowCommand("A1B2C3D4-0000-4000-8000-000000000002", "2m", IOS_APP_BUNDLE_PREDICATE)
    assertEquals(
      listOf(
        "xcrun", "simctl", "spawn", "A1B2C3D4-0000-4000-8000-000000000002", "log", "show",
        "--last", "2m",
        "--style", "compact",
        "--predicate", IOS_APP_BUNDLE_PREDICATE,
      ),
      argv,
    )
    assertFalse("`log stream` never exits; a bounded query must not use it", argv.contains("stream"))
  }

  @Test fun `the iOS udid is trimmed, and the iossim prefix never reaches simctl`() {
    assertEquals("UDID-1", buildIosLogShowCommand("  UDID-1  ", "2m", "p")[3])
  }

  @Test fun `the iOS scope predicate is app bundles, and its grammar is a REAL log field`() {
    // Against the real `log` binary a wrong field name is `no such field` + exit 64, so a typo here
    // would be a refusal on every call rather than a silent empty answer.
    assertTrue(IOS_APP_BUNDLE_PREDICATE.contains("processImagePath"))
    assertTrue(IOS_APP_BUNDLE_PREDICATE.contains("/Containers/Bundle/Application/"))
    // Load-bearing: this is not the tail's predicate. That one filters to HotSwan's own token, which
    // would exclude the app's crash, the only line the caller came for.
    assertFalse(IOS_APP_BUNDLE_PREDICATE.contains("HOTSWAN"))
  }

  @Test fun `an app line WITHOUT the HOTSWAN token survives — the tail's parser would have dropped it`() {
    val appCrash =
      "2026-09-12 11:02:41.115 Df ComposeApp[13006:5f91781] Fatal error: Index out of range"
    val leg = readIosDeviceLog("UDID-1", "ios(UDID-1)", query(), RecordingRunner { ok(appCrash) })
    assertTrue(leg.available)
    assertEquals(listOf(appCrash), leg.lines)
  }

  @Test fun `simctl and log-tool chatter is dropped by the tail's own noise filter`() {
    val raw = listOf(
      "Filtering the log data using \"composedMessage CONTAINS \\\"HOTSWAN\\\"\"",
      "Timestamp               Ty Process[PID:TID]",
      "getpwuid_r did not find a match for uid 501",
      "2026-09-12 11:02:41.115 Df ComposeApp[13006:5f9] a real device line",
    ).joinToString("\n")
    val leg = readIosDeviceLog("UDID-1", "ios(UDID-1)", query(), RecordingRunner { ok(raw) })
    assertEquals(1, leg.lines.size)
    assertTrue(leg.lines.single().endsWith("a real device line"))
    assertEquals(1, leg.scanned)
  }

  @Test fun `every available iOS leg discloses that its scope is weaker than Android's`() {
    val leg = readIosDeviceLog("UDID-1", "ios(UDID-1)", query(), RecordingRunner { ok("some line") })
    assertTrue(leg.available)
    assertTrue(leg.noteText.contains(IOS_SCOPE_NOTE))
    assertTrue("the caller must not assume the Android --pid guarantee", leg.noteText.contains("per-pid"))
    assertEquals("2m", leg.window)
  }

  @Test fun `the iOS time window is reported, because a crash older than it is simply not in the reply`() {
    val leg = readIosDeviceLog("UDID-1", "ios(UDID-1)", query(), RecordingRunner { ok("") }, window = "7m")
    assertEquals("7m", leg.window)
    assertTrue(leg.source.contains("--last 7m"))
    assertTrue(leg.noteText.contains("last 7m"))
    assertTrue(leg.noteText.contains("empty read, not a clean one"))
  }

  @Test fun `an invalid predicate is exit 64, and is named as OUR defect rather than the user's`() {
    val runner = RecordingRunner { failed(64, "log: invalid predicate:\nno such field: bogusField\n") }
    val leg = readIosDeviceLog("UDID-1", "ios(A1B2C3D4)", query(), runner)
    assertFalse("exit 64 must never be served as an empty log", leg.available)
    assertTrue(leg.lines.isEmpty())
    assertTrue(leg.reasonText.startsWith("ios(A1B2C3D4): "))
    assertTrue(leg.reasonText.contains("exit 64"))
    assertTrue(leg.reasonText.contains("invalid predicate"))
    // The predicate is our constant, so this is not something the reader can act on: telling them to
    // check their simulator would send them to debug the wrong thing.
    assertTrue(leg.reasonText.contains("HotSwan defect"))
    assertFalse(leg.reasonText.contains("still names a real simulator"))
  }

  @Test fun `simctl's OWN failure line survives into the refusal — the noise filter must not eat it`() {
    // `isIosDeviceLogNoise` must not be reused here. That filter matches, by design, exactly the strings
    // simctl emits on failure ("Invalid device:", "Unable to boot device", "An error was encountered…")
    // because in a tail they are not device lines. In a failure reason they are the whole diagnosis: a
    // stale iossim:<UDID> selection would answer "no output, is the simulator booted?", claiming the
    // tool said nothing when it said precisely what was wrong, and pointing the reader at a simulator
    // that no longer exists.
    val runner = RecordingRunner { failed(1, "Invalid device: A1B2C3D4-DELETED\n") }
    val leg = readIosDeviceLog("A1B2C3D4-DELETED", "ios(A1B2C3D4)", query(), runner)
    assertFalse(leg.available)
    assertTrue("the tool's diagnosis must reach the caller", leg.reasonText.contains("Invalid device:"))
    assertFalse(leg.reasonText.contains("printed nothing"))
    assertTrue("…and the remedy must match it", leg.reasonText.contains("simctl list devices"))
  }

  @Test fun `the predicate echo and column header are still dropped from a failure reason`() {
    // Those two are noise in every context, unlike the simctl failure lines above.
    val runner = RecordingRunner {
      failed(1, "Timestamp               Ty Process[PID:TID]\nthe real problem\n")
    }
    val leg = readIosDeviceLog("U1", "ios(U1)", query(), runner)
    assertTrue(leg.reasonText.contains("the real problem"))
    assertFalse(leg.reasonText.contains("Ty Process"))
  }

  @Test fun `a wedged CoreSimulator is a REFUSAL naming the deadline it blew`() {
    val leg = readIosDeviceLog("UDID-1", "ios(UDID-1)", query(), RecordingRunner { timedOut() })
    assertFalse(leg.available)
    assertTrue(leg.reasonText.contains("did not answer"))
    assertTrue(leg.reasonText.contains("booted"))
  }

  @Test fun `a non-mac host cannot run xcrun, and the refusal says that rather than exit -2`() {
    val leg = readIosDeviceLog("UDID-1", "ios(UDID-1)", query(), RecordingRunner { notSpawned("Cannot run program \"xcrun\"") })
    assertFalse(leg.available)
    assertTrue(leg.reasonText.contains("could not run xcrun"))
    assertTrue(leg.reasonText.contains("macOS host"))
  }

  @Test fun `the iOS leg keeps the ios(8-char) label every other multi-leg endpoint reports under`() {
    val leg = readIosDeviceLog("A1B2C3D4-5416", "ios(A1B2C3D4)", query(), RecordingRunner { ok("x") })
    assertEquals("ios", leg.leg)
    assertEquals("ios(A1B2C3D4)", leg.label)
  }

  // ── 6. Desktop: the refusal ───────────────────────────────────────────────

  @Test fun `the desktop leg is ALWAYS unavailable, and never an empty array`() {
    val leg = desktopDeviceLogLeg()
    assertFalse(leg.available)
    assertTrue(leg.lines.isEmpty())
    assertEquals(DESKTOP_NO_STDOUT_REFUSAL, leg.reason)
  }

  @Test fun `the desktop refusal names the MECHANISM, not just the absence`() {
    // No ExecutionListener/ProgramRunner is registered, nothing launches the desktop JVM, and the 8621
    // protocol is one-shot request/response with no log frame. A refusal that only said "unsupported"
    // would leave the user unable to tell whether to wait for a fix.
    assertTrue(DESKTOP_NO_STDOUT_REFUSAL.startsWith("desktop: no stdout capture exists"))
    assertTrue(DESKTOP_NO_STDOUT_REFUSAL.contains("does not launch"))
    assertTrue(DESKTOP_NO_STDOUT_REFUSAL.contains("8621"))
    assertTrue(DESKTOP_NO_STDOUT_REFUSAL.contains("no log frame"))
    // …and it must point at where the output actually is.
    assertTrue(DESKTOP_NO_STDOUT_REFUSAL.contains("console"))
    assertTrue(DESKTOP_NO_STDOUT_REFUSAL.contains("/api/logs"))
  }

  @Test fun `the ios-not-selected refusal names what to select`() {
    assertTrue(IOS_NO_SIMULATOR_REFUSAL.startsWith("ios: "))
    assertTrue(IOS_NO_SIMULATOR_REFUSAL.contains("iossim:"))
    assertTrue(IOS_NO_SIMULATOR_REFUSAL.contains("/api/devices"))
  }

  @Test fun `every refusal this endpoint can emit is prefixed with the leg it came from`() {
    // Attribution rule: a caller reading a reason must never have to work out which target failed.
    val refusals = listOf(
      DESKTOP_NO_STDOUT_REFUSAL,
      ANDROID_NO_DEVICE_REFUSAL,
      ANDROID_NO_ADB_REFUSAL,
      IOS_NO_SIMULATOR_REFUSAL,
    )
    for (refusal in refusals) {
      assertTrue(
        "unprefixed refusal: $refusal",
        refusal.startsWith("desktop: ") || refusal.startsWith("android: ") || refusal.startsWith("ios: "),
      )
    }
  }

  // ── 7. The JSON shape ─────────────────────────────────────────────────────

  @Test fun `the reply shape is pinned exactly — an MCP tool is written against these keys`() {
    val json = renderDeviceLogsJson(
      query(count = 2, target = DeviceLogTarget.ANDROID),
      listOf(
        DeviceLogLeg(
          leg = "android",
          label = "android(emulator-5554)",
          available = true,
          lines = listOf("first", "second"),
          scanned = 7,
          matched = 7,
          truncated = true,
          scope = SCOPE_PID,
          scopedTo = "com.x",
          source = "adb logcat",
          pid = 42,
        ),
        desktopDeviceLogLeg(),
      ),
    )
    assertEquals(
      "{\"target\":\"android\",\"count\":2,\"filter\":\"\",\"available\":true,\"skipped\":[],\"legs\":[" +
        "{\"leg\":\"android\",\"label\":\"android(emulator-5554)\",\"available\":true," +
        "\"lineCount\":2,\"matched\":7,\"scanned\":7,\"truncated\":true," +
        "\"scope\":\"pid\",\"scopedTo\":\"com.x\",\"source\":\"adb logcat\",\"pid\":42," +
        "\"lines\":[\"first\",\"second\"]}," +
        "{\"leg\":\"desktop\",\"label\":\"desktop\",\"available\":false,\"lineCount\":0," +
        "\"matched\":0,\"scanned\":0,\"truncated\":false," +
        "\"reason\":" + deviceLogJsonString(DESKTOP_NO_STDOUT_REFUSAL) + ",\"lines\":[]}" +
        "]}",
      json,
    )
  }

  // ── 7b. The narrowings a consumer must be able to branch on ───────────────

  @Test fun `scope is a machine-readable value, not only a sentence a human would have to read`() {
    // Prose is right for a human reading a caveat and wrong for the decision an MCP tool has to make:
    // "may I attribute this stack trace to the app I just edited?". `device-wide` is the gate.
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok(LOGCAT_LINES) }
    assertEquals(SCOPE_PID, readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner).scope)

    val wide = RecordingRunner { argv -> if (isPidof(argv)) ok("") else ok(LOGCAT_LINES) }
    assertEquals(SCOPE_DEVICE_WIDE, readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), wide).scope)

    assertEquals(SCOPE_APP_BUNDLES, readIosDeviceLog("U1", "ios(U1)", query(), RecordingRunner { ok("l") }).scope)
    assertEquals("a refusal narrows nothing, so it claims no scope", "", desktopDeviceLogLeg().scope)
  }

  @Test fun `silent truncation is disclosed — lineCount == count must not read as that-was-all`() {
    // `?count=3&filter=hit` over a window with 20 matches returns the last 3 and reports
    // `scanned:40, lineCount:3`. A caller would read that as "3 of 40 lines matched", with 17 matches
    // (including the first exception, usually the root cause) dropped and no flag at all.
    val raw = (1..40).joinToString("\n") { if (it % 2 == 0) "hit $it" else "miss $it" }
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok(raw) }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(count = 3, filter = "hit"), runner)

    assertEquals(3, leg.lines.size)
    assertEquals("20 lines matched, not 3", 20, leg.matched)
    assertEquals(40, leg.scanned)
    assertTrue(leg.truncated)
    assertTrue(leg.noteText.contains("20 lines matched but only the last 3 are here"))
    assertTrue(leg.noteText.contains("EARLIEST"))
  }

  @Test fun `a read that was NOT truncated says so too, so the flag is usable either way`() {
    val runner = RecordingRunner { argv -> if (isPidof(argv)) ok("4711") else ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(count = 100), runner)
    assertFalse(leg.truncated)
    assertEquals(3, leg.matched)
    assertEquals(3, leg.lines.size)
    assertFalse(leg.noteText.contains("matched but only"))
  }

  @Test fun `the iOS leg discloses truncation too — log show has no line bound at all`() {
    val raw = (1..500).joinToString("\n") { "2026-09-12 11:0$it Df App[1:2] line $it" }
    val leg = readIosDeviceLog("U1", "ios(U1)", query(count = 5), RecordingRunner { ok(raw) })
    assertTrue(leg.truncated)
    assertEquals(500, leg.matched)
    assertTrue(leg.noteText.contains("500 lines matched but only the last 5 are here"))
  }

  @Test fun `a pid probe that could not be ASKED must not be reported as the app is not running`() {
    // Collapsing the probe's BoundedCommandResult straight into `parsePidofOutput` would make a timeout
    // and a clean "no such process" the same `null`, and the note would then assert a cause (app not
    // running / applicationIdSuffix) that nothing had observed. That is the one thing this endpoint must
    // never do.
    val runner = RecordingRunner { argv -> if (isPidof(argv)) timedOut() else ok(LOGCAT_LINES) }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), runner)

    assertTrue(leg.available)
    assertEquals(SCOPE_DEVICE_WIDE, leg.scope)
    assertTrue(leg.noteText.contains("did not answer"))
    assertTrue(leg.noteText.contains("timed out"))
    assertTrue("liveness is UNKNOWN, not false", leg.noteText.contains("UNKNOWN"))
    assertFalse("must not claim the app is absent", leg.noteText.contains("applicationIdSuffix"))
  }

  @Test fun `a pidof the DEVICE refused is distinguished from a pidof that found nothing`() {
    // `pidof` exits 1 when it matches nothing: a clean answer. Any other non-zero exit is the device
    // refusing the question, and must not be laundered into "your app is not running".
    val refused = RecordingRunner { argv ->
      if (isPidof(argv)) failed(127, "/system/bin/sh: pidof: not found") else ok(LOGCAT_LINES)
    }
    val leg = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), refused)
    assertTrue(leg.noteText.contains("did not answer"))
    assertTrue(leg.noteText.contains("pidof: not found"))

    // …while the ordinary "no such process" exit keeps the ordinary cause.
    val absent = RecordingRunner { argv -> if (isPidof(argv)) failed(1, "") else ok(LOGCAT_LINES) }
    val leg2 = readAndroidDeviceLog("/sdk/adb", "s", "com.x", query(), absent)
    assertTrue(leg2.noteText.contains("applicationIdSuffix"))
    assertTrue("…and names the command that settles it", leg2.noteText.contains("pm list packages"))
  }

  @Test fun `an absent leg is REPORTED as skipped — not-selected and clean were the same JSON`() {
    val json = renderDeviceLogsJson(query(), listOf(desktopDeviceLogLeg()), skipped = listOf("android", "ios"))
    assertTrue(json.contains("\"skipped\":[\"android\",\"ios\"]"))
  }

  @Test fun `an empty legs array carries a reason — the endpoint's own forbidden shape`() {
    val json = renderDeviceLogsJson(query(), emptyList(), skipped = listOf("android", "ios", "desktop"))
    assertTrue(json.contains("\"legs\":[]"))
    assertTrue("a bare empty legs array is exactly what this endpoint exists to prevent",
      json.contains("\"reason\":"))
    assertTrue(json.contains(NO_LEGS_REASON.take(40)))
  }

  @Test fun `skipped is always present, so a consumer can read it unconditionally`() {
    assertTrue(renderDeviceLogsJson(query(), emptyList()).contains("\"skipped\":[]"))
  }

  @Test fun `EVERY line is attributed to a leg — no line in the reply has an ambiguous origin`() {
    // Android and iOS stamps are different clocks in different formats, so merging them into one array
    // would invent an ordering. Grouping makes attribution structural instead of a per-line field that a
    // renderer could forget to set.
    val json = renderDeviceLogsJson(
      query(),
      listOf(
        DeviceLogLeg("android", "android(s)", true, lines = listOf("A")),
        DeviceLogLeg("ios", "ios(UDID-1)", true, lines = listOf("I")),
      ),
    )
    assertEquals(2, Regex("\"leg\":").findAll(json).count())
    assertTrue(json.contains("{\"leg\":\"android\""))
    assertTrue(json.contains("{\"leg\":\"ios\""))
    // …and the legs may not be flattened into one shared array.
    assertEquals(2, Regex("\"lines\":\\[").findAll(json).count())
  }

  @Test fun `an unavailable leg carries its reason NEXT TO the empty array, never a bare empty array`() {
    val json = renderDeviceLogsJson(query(), listOf(desktopDeviceLogLeg()))
    assertTrue(json.contains("\"available\":false"))
    assertTrue(json.contains("\"reason\":"))
    assertTrue(json.contains("\"lines\":[]"))
    assertTrue("top-level availability must follow the legs", json.contains("\"available\":false,\"skipped\":[],\"legs\""))
  }

  @Test fun `top-level available is true as soon as ONE leg answered`() {
    val answered = DeviceLogLeg("android", "android(s)", true, lines = listOf("A"))
    assertTrue(renderDeviceLogsJson(query(), listOf(answered, desktopDeviceLogLeg())).contains("\"available\":true,\"skipped\":[],\"legs\""))
    assertTrue(renderDeviceLogsJson(query(), listOf(desktopDeviceLogLeg())).contains("\"available\":false,\"skipped\":[],\"legs\""))
    assertTrue(renderDeviceLogsJson(query(), emptyList()).contains("\"legs\":[]"))
  }

  @Test fun `optional fields are omitted rather than emitted null`() {
    val json = renderDeviceLogsJson(query(), listOf(DeviceLogLeg("android", "android(s)", true)))
    assertFalse(json.contains("\"pid\""))
    assertFalse(json.contains("\"window\""))
    assertFalse(json.contains("\"reason\""))
    assertFalse(json.contains("\"note\""))
    assertFalse(json.contains("\"source\""))
    assertFalse(json.contains("null"))
  }

  @Test fun `the echoed count and filter let a caller see what was actually applied`() {
    val json = renderDeviceLogsJson(DeviceLogQuery(DeviceLogTarget.ALL, 1_000, "Null\"Pointer"), emptyList())
    assertTrue(json.contains("\"count\":1000"))
    assertTrue(json.contains("\"filter\":\"Null\\\"Pointer\""))
  }

  // ── 8. Escaping: device output is the one input HotSwan did not compose ────

  @Test fun `a log line containing quotes, backslashes and newlines cannot break the reply`() {
    val hostile = "E/X: said \"hi\" \\ path C:\\tmp\nsecond"
    assertEquals("\"E/X: said \\\"hi\\\" \\\\ path C:\\\\tmp\\nsecond\"", deviceLogJsonString(hostile))
  }

  @Test fun `control characters and ANSI escapes are escaped, not passed through`() {
    assertEquals("\"\\u001b[31m\"", deviceLogJsonString("\u001B[31m"))
    assertEquals("\"\\u0000\"", deviceLogJsonString("\u0000"))
    assertEquals("\"\\u007f\"", deviceLogJsonString("\u007F"))
    assertEquals("\"\\t\\r\\n\"", deviceLogJsonString("\t\r\n"))
  }

  @Test fun `a hostile device line round-trips through the rendered array intact`() {
    val json = renderDeviceLogsJson(
      query(),
      listOf(DeviceLogLeg("android", "android(s)", true, lines = listOf("a\"b", "c\\d"))),
    )
    assertTrue(json.contains("\"lines\":[\"a\\\"b\",\"c\\\\d\"]"))
  }

  // ── 9. Wiring: the endpoint is reachable, and the fork is bounded ──────────

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private val bridgeSource: String by lazy {
    repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/HttpBridgeServer.kt").readText()
  }

  /**
   * Comments stripped, the way every other source-scanning contract test in this repo does it
   * (`BoundedSpawnWiringTest`, `DurableLogContractTest`, `IdleAndPerSaveCostTest`).
   *
   * Not cosmetic: the "does not call `iosAgentLegs()`" assertion below scans a body whose KDoc names
   * `iosAgentLegs` in the comment explaining why it is not called. Against raw source that assertion
   * would pass only because the comment happens to omit the parentheses, one character away from a
   * permanent false red.
   */
  private val bridgeCode: String by lazy {
    bridgeSource.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }
  }

  @Test fun `the endpoint is registered — a handler nothing routes to is a handler nobody can call`() {
    assertTrue(bridgeSource.contains("""createContext("/api/device-logs")"""))
    assertTrue(bridgeSource.contains("handleDeviceLogs(exchange)"))
  }

  private fun handlerCode(signature: String): String =
    bridgeCode.substringAfter(signature).substringBefore("\n  private fun ")

  @Test fun `the Android leg reuses the plugin's own adb, serial and package resolution`() {
    // Three separate ways to answer "which device / which adb / which package" is how two endpoints end
    // up disagreeing about the same session.
    val body = handlerCode("private fun androidDeviceLogLeg(")
    assertTrue(body.contains("pickAdbSerialOrNull("))
    assertTrue(body.contains("resolveAdbPath()"))
    assertTrue(body.contains("appPackageNameOrDetect()"))
    assertTrue(body.contains("findRunningPackage("))
  }

  @Test fun `the device-logs handler routes on the same plan every reload leg routes on`() {
    val body = handlerCode("private fun handleDeviceLogs(")
    assertTrue(body.contains("planReloadTargets("))
    assertTrue("an unknown target must short-circuit before any device is touched", body.contains("rejection"))
    assertTrue("a leg the selection lacks must be reported, not omitted", body.contains("skipped"))
  }

  @Test fun `the handler reads rawQuery — URI-getQuery is already decoded and corrupts the filter`() {
    // `URI.getQuery()` percent-decodes before returning, so `?filter=Foo%26Bar` would arrive as
    // `filter=Foo&Bar` and the `&` the caller encoded to survive is what splits the pair: the filter
    // silently becomes "Foo". Worse, `?filter=x%26count%3D1` would let a value inject a param the caller
    // never sent. `getRawQuery()` keeps the escapes so the split happens before the one decode.
    val body = handlerCode("private fun handleDeviceLogs(")
    assertTrue(body.contains("requestURI.rawQuery"))
    assertFalse(body.contains("requestURI.query"))
  }

  @Test fun `the iOS leg does NOT go through iosAgentLegs, which would resolve a port nothing reads`() {
    // Each `IosAgentLeg` resolves a reload-server port via up to two bounded `simctl` spawns
    // (`get_app_container`, then `listapps`) at SIMCTL_TIMEOUT_MS each. A log read dials no server, so
    // that would be ~30s of worst-case CoreSimulator latency spent on a number this endpoint discards.
    val body = handlerCode("private fun handleDeviceLogs(")
    assertFalse(body.contains("iosAgentLegs()"))
    assertTrue(body.contains("plan.iosUdids"))
    assertTrue("…while still reporting under the label every other multi-leg endpoint uses",
      body.contains("iosReloadHealthTargetLabel("))
    // Duplicated UDIDs would produce two identical legs and a second simctl spawn to build them.
    assertTrue(body.contains("plan.iosUdids.distinct()"))
  }

  @Test fun `the only fork in DeviceLogs-kt is the bounded one`() {
    // BoundedSpawnWiringTest also covers this, but its `memberBody` helper bounds class members and this
    // is a top-level object, so the span it checks is a region rather than the declaration. Pinned here
    // precisely, against the whole file: nothing in it may start a process by hand.
    val src = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/DeviceLogs.kt")
      .readText()
      .lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }
    assertEquals("exactly one ProcessBuilder, inside BoundedDeviceLogRunner",
      1, Regex("""ProcessBuilder\(""").findAll(src).count())
    assertTrue(src.contains("runCommandBounded(ProcessBuilder(argv).redirectErrorStream(true), timeoutMs)"))
    assertFalse("a raw .start() makes the declared deadline unenforceable", src.contains(".start()"))
    assertFalse("reading a process stream by hand is the same defect", src.contains(".inputStream"))
  }
}
