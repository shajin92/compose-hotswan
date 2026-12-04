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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * [SaveWatchdog]: a save that reaches an outcome is never named; a lost one is named once and forgotten; a
 * stuck one is named once and still followed to its outcome. The service's calls are replayed in the order
 * `HotSwanService` makes them (`SaveWatchdogWiringTest` pins that order).
 */
class SaveWatchdogTest {

  private val a = "/p/app/src/commonMain/kotlin/A.kt"
  private val b = "/p/app/src/commonMain/kotlin/B.kt"
  private val c = "/p/app/src/commonMain/kotlin/C.kt"

  private fun watchdog() = SaveWatchdog(admitBoundMs = 1_000, queueBoundMs = 2_000, reloadBoundMs = 60_000)

  private fun alert(cause: SaveAlertCause, vararg paths: String) = SaveAlert(paths.toList(), cause)

  /** Where the tests' wall clock starts, so a file time is never mistaken for the monotonic clock. */
  private val wallBase = 1_790_000_000_000L

  @Test fun `a save its reload recorded an outcome for is never named`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r = w.admitted(listOf(a), 300)
    w.outcome(r)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r, 400))
    assertEquals(emptyList<SaveAlert>(), w.sweep(10_000_000))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `a save seen with forward slashes and admitted with backslashes is one save`() {
    // Windows: the VFS reports `C:/p/A.kt`, while the admitted paths went through `java.io.File` (#43).
    val w = watchdog()
    w.seen(mapOf("C:/p/A.kt" to 0L), 0)
    val r = w.admitted(listOf("C:\\p\\A.kt"), 10, 5_000)
    w.outcome(r)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r, 400))
    assertEquals(emptyList<SaveAlert>(), w.sweep(10_000_000))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `the ledger keys a Windows path with forward slashes`() {
    assertEquals(listOf("C:/p/app/A.kt"), saveLedgerPaths(listOf("C:\\p\\app\\A.kt"), null))
  }

  @Test fun `a save never admitted is named once, after its bound and not before`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    assertEquals(emptyList<SaveAlert>(), w.sweep(1_000))
    assertEquals(listOf(alert(SaveAlertCause.NEVER_ADMITTED, a)), w.sweep(1_001))
    assertEquals(emptyList<SaveAlert>(), w.sweep(9_999_999))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `any watched save restarts every waiting clock, as the watcher's one debounce timer does`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    // B's save restarted the timer A's flush is waiting on: A is not lost at 1,001 ms.
    w.seen(listOf(b), 900)
    assertEquals(emptyList<SaveAlert>(), w.sweep(1_500))
    assertEquals(listOf(alert(SaveAlertCause.NEVER_ADMITTED, a, b)), w.sweep(1_901))
  }

  @Test fun `a dropped save never reached the timer, so it restarts nobody's clock`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    w.seen(listOf(b), 900, dropped = true)
    assertEquals(listOf(alert(SaveAlertCause.NEVER_ADMITTED, a)), w.sweep(1_001))
    assertEquals(listOf(alert(SaveAlertCause.DROPPED, b)), w.sweep(1_901))
  }

  @Test fun `a dropped save that the agent's own reload admits ends with that reload`() {
    val w = watchdog()
    w.seen(listOf(a), 0, dropped = true)
    val r = w.admitted(listOf(a), 10)
    w.outcome(r)
    assertEquals(emptyList<SaveAlert>(), w.sweep(9_999_999))
  }

  @Test fun `a normal save after a dropped one is on its way, so it is not named as dropped`() {
    val w = watchdog()
    w.seen(listOf(a), 0, dropped = true)
    w.seen(listOf(a), 100)
    assertEquals(listOf(alert(SaveAlertCause.NEVER_ADMITTED, a)), w.sweep(1_101))
  }

  @Test fun `a queued save waits for as long as the reload in front of it runs, then rides the drain`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r1 = w.admitted(listOf(a), 300)
    w.seen(listOf(b), 1_000)
    w.queued(listOf(b), 1_300)
    // 50 s of Gradle in front of it, 25 times the queue bound: not stuck.
    assertEquals(emptyList<SaveAlert>(), w.sweep(50_000))
    w.outcome(r1)
    // The service drains before the job completes.
    val r2 = w.admitted(listOf(b), 50_001)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r1, 50_002))
    w.outcome(r2)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r2, 50_100))
    assertEquals(emptyList<SaveAlert>(), w.sweep(9_999_999))
  }

  @Test fun `a queue no reload drains is named once from the last end, and its next reload still ends it`() {
    val w = watchdog()
    val r1 = w.admitted(listOf(a), 0)
    w.seen(listOf(b), 100)
    w.queued(listOf(b), 400)
    w.outcome(r1)
    w.reloadEnded(r1, 50_000)
    assertEquals(emptyList<SaveAlert>(), w.sweep(52_000))
    assertEquals(listOf(alert(SaveAlertCause.STILL_QUEUED, b)), w.sweep(52_001))
    assertEquals("named once", emptyList<SaveAlert>(), w.sweep(99_000))
    assertEquals(0, w.unnamedCount())
    // Saving it again admits the queued save; that reload's outcome is its outcome.
    val r2 = w.admitted(listOf(b), 100_000)
    w.outcome(r2)
    assertEquals(0, w.pendingCount())
  }

  @Test fun `a reload that ends without an outcome names every save it admitted`() {
    val w = watchdog()
    w.seen(listOf(a, b), 0)
    val r = w.admitted(listOf(a, b), 300)
    assertEquals(listOf(alert(SaveAlertCause.ENDED_WITHOUT_RESULT, a, b)), w.reloadEnded(r, 5_000))
    assertEquals(emptyList<SaveAlert>(), w.sweep(9_999_999))
  }

  @Test fun `a user's cancel ends its saves, and the reload still counts as running until its job completes`() {
    val w = watchdog()
    val r1 = w.admitted(listOf(a), 0)
    w.seen(listOf(b), 100)
    w.queued(listOf(b), 200)
    w.discardInFlight()
    // The cancelled coroutine can run on, blocked outside Gradle, and drain this queue itself: not stuck yet.
    assertEquals(emptyList<SaveAlert>(), w.sweep(30_000))
    assertEquals("the cancel was the outcome", emptyList<SaveAlert>(), w.reloadEnded(r1, 31_000))
    assertEquals(listOf(alert(SaveAlertCause.STILL_QUEUED, b)), w.sweep(33_001))
  }

  @Test fun `a reload cancelled by the service, not the user, names what it admitted`() {
    // A resource save's `reloadJob?.cancel()` landing on a Kotlin reload that had not run yet: its job completes
    // without the body ever running, and the save it admitted is gone.
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r = w.admitted(listOf(a), 300)
    assertEquals(listOf(alert(SaveAlertCause.ENDED_WITHOUT_RESULT, a)), w.reloadEnded(r, 301))
  }

  @Test fun `a late outcome from a cancelled reload does not end the next reload's saves`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r1 = w.admitted(listOf(a), 100)
    w.discardInFlight()
    w.seen(listOf(a), 300)
    val r2 = w.admitted(listOf(a), 600)
    w.outcome(r1)
    assertEquals(listOf(alert(SaveAlertCause.ENDED_WITHOUT_RESULT, a)), w.reloadEnded(r2, 700))
  }

  @Test fun `a save made while its file's reload runs needs, and gets, its own outcome`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r1 = w.admitted(listOf(a), 100)
    w.seen(listOf(a), 200)
    w.outcome(r1)
    assertEquals(1, w.pendingCount())
    w.queued(listOf(a), 500)
    val r2 = w.admitted(listOf(a), 600)
    w.reloadEnded(r1, 601)
    w.outcome(r2)
    assertEquals(0, w.pendingCount())
  }

  @Test fun `a reload with no result past its bound is named once, and its late outcome still ends the save`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r = w.admitted(listOf(a), 0)
    assertEquals(emptyList<SaveAlert>(), w.sweep(60_000))
    assertEquals(listOf(alert(SaveAlertCause.STILL_RELOADING, a)), w.sweep(60_001))
    assertEquals("named once", emptyList<SaveAlert>(), w.sweep(120_000))
    w.outcome(r)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r, 130_000))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `a stuck reload that then ends with no outcome is named again, as ended`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    val r = w.admitted(listOf(a), 0)
    assertEquals(listOf(alert(SaveAlertCause.STILL_RELOADING, a)), w.sweep(60_001))
    assertEquals(listOf(alert(SaveAlertCause.ENDED_WITHOUT_RESULT, a)), w.reloadEnded(r, 70_000))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `one sweep names one line per cause, naming every file`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    w.seen(listOf(b), 0, dropped = true)
    w.seen(listOf(c), 0)
    assertEquals(
      listOf(alert(SaveAlertCause.NEVER_ADMITTED, a, c), alert(SaveAlertCause.DROPPED, b)),
      w.sweep(1_001),
    )
  }

  @Test fun `a stop returns the saves only the ledger knew about, and forgets everything`() {
    val w = watchdog()
    w.seen(listOf(a), 0)
    w.seen(listOf(b), 1)
    w.admitted(listOf(b), 2)
    w.seen(listOf(c), 3)
    w.queued(listOf(c), 4)
    // A is waiting on the debounce, B is in the reload being stopped; C is named by the queue's own notice.
    assertEquals(listOf(a, b), w.discardAll())
    assertEquals(0, w.pendingCount())
    assertEquals(emptyList<SaveAlert>(), w.sweep(9_999_999))
    assertEquals(null, unreloadedAtStopNotice(emptyList()))
    val notice = unreloadedAtStopNotice(listOf(a, b))!!
    assertTrue(notice, notice.startsWith("save watchdog (stopped): HotSwan stopped before reporting on a save of A.kt, B.kt."))
  }

  @Test fun `an agent's write the watcher reports late, during its own reload, ends with that reload`() {
    // `hotswan_revert_change`: git checkout at wall 5,000, then /api/reload admits P at wall 5,200 before the VFS
    // refresh has reported the write; the refresh delivers it 4 s later, while the bridge suppresses the watcher.
    val w = watchdog()
    val r = w.admitted(listOf(a), 100, wallMs = 5_200)
    w.seen(mapOf(a to 5_000L), 4_100, dropped = true)
    assertEquals(emptyList<SaveAlert>(), w.sweep(20_000))
    w.outcome(r)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r, 20_100))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `a late report of a write whose reload already has an outcome is nothing to follow`() {
    val w = watchdog()
    val r = w.admitted(listOf(a), 100, wallMs = 5_200)
    w.outcome(r)
    w.seen(mapOf(a to 5_000L), 4_100, dropped = true)
    assertEquals(emptyList<SaveAlert>(), w.reloadEnded(r, 4_200))
    assertEquals(emptyList<SaveAlert>(), w.sweep(9_999_999))
    assertEquals(0, w.pendingCount())
  }

  @Test fun `a write made after the reload was admitted is not covered by it`() {
    val w = watchdog()
    w.admitted(listOf(a), 100, wallMs = 5_200)
    w.seen(mapOf(a to 5_201L), 200, dropped = true)
    assertEquals(listOf(alert(SaveAlertCause.DROPPED, a)), w.sweep(1_201))
  }

  @Test fun `a write of unknown time is never taken as covered`() {
    val w = watchdog()
    w.admitted(listOf(a), 100, wallMs = 5_200)
    w.seen(mapOf(a to 0L), 200, dropped = true)
    assertEquals(listOf(alert(SaveAlertCause.DROPPED, a)), w.sweep(1_201))
  }

  @Test fun `a bridge's relative path and the watcher's absolute one are the same file to the ledger`() {
    assertEquals(
      listOf("/p/app/src/commonMain/kotlin/A.kt", "/p/app/src/commonMain/kotlin/B.kt", "/y/C.kt"),
      saveLedgerPaths(listOf("app/src/commonMain/kotlin/A.kt", "/p/app/./src/commonMain/kotlin/B.kt", "/x/../y/C.kt"), "/p"),
    )
    assertEquals(listOf("rel/A.kt"), saveLedgerPaths(listOf("rel/A.kt"), null))
  }

  @Test fun `every line has the watchdog's own head and cause token, names the files and a remedy`() {
    for (cause in SaveAlertCause.entries) {
      val line = saveAlertLine(SaveAlert(listOf(a, b), cause))
      assertTrue(line, line.startsWith("save watchdog (${cause.token}): "))
      assertTrue(line, !line.contains("hot reload failed"))
      assertTrue(line, line.contains("A.kt, B.kt"))
      assertTrue(line, line.contains("Save the file again") || line.contains("then save again"))
    }
    assertTrue(saveAlertLine(SaveAlert(listOf(a), SaveAlertCause.STILL_RELOADING)).contains("for 20 minutes"))
    // An agent's reload suppresses only the files it named (FileChangeWatcher.suppress), so the line must not claim
    // it ignores every other save.
    val dropped = saveAlertLine(SaveAlert(listOf(a), SaveAlertCause.DROPPED))
    assertTrue(dropped, dropped.contains("agent's reload (MCP) of the same file"))
    assertTrue(dropped, !dropped.contains("other file"))
  }

  /**
   * The setter's attribution rests on this: a coroutine launched with a thread-local context element reads its own
   * value after every kind of suspension and thread switch, and no other thread ever reads it.
   */
  @Test fun `a reload's coroutine reads its own id wherever it resumes, and nobody else reads it`() {
    val id = ThreadLocal<Long?>()
    fun read() = id.get()
    runBlocking {
      val seen = (1L..32L).map { own ->
        async(Dispatchers.Default + id.asContextElement(own)) {
          val reads = mutableListOf(read())
          yield()
          reads += read()
          delay(1)
          reads += read()
          withContext(Dispatchers.IO) { reads += read() }
          reads += read()
          own to reads
        }
      }.awaitAll()
      for ((own, reads) in seen) assertEquals(List(5) { own }, reads)
    }
    assertNull(read())
  }

  /**
   * Liveness, as a property: whatever the service does, in whatever order, once every reload has ended and
   * every bound has passed, no save is left unnamed.
   */
  @Test fun `no interleaving of the service's calls leaves a save unnamed forever`() {
    val paths = listOf(a, b, c)
    repeat(2_000) { seed ->
      val random = Random(seed)
      val w = watchdog()
      var now = 0L
      var running: Long? = null
      val queue = LinkedHashSet<String>()
      val cancelled = ArrayList<Long>()
      fun admitOrQueue(files: List<String>) {
        if (running != null) {
          queue += files
          w.queued(files, now)
        } else {
          running = w.admitted(files, now)
        }
      }
      fun end(recordOutcome: Boolean, drain: Boolean) {
        val r = running ?: return
        if (recordOutcome) w.outcome(r)
        running = null
        if (queue.isNotEmpty() && drain) {
          val drained = queue.toList()
          queue.clear()
          admitOrQueue(drained)
        }
        w.reloadEnded(r, now)
      }
      repeat(random.nextInt(1, 40)) {
        now += random.nextLong(0, 3_000)
        when (random.nextInt(9)) {
          0, 1 -> w.seen(listOf(paths.random(random)), now, dropped = random.nextInt(5) == 0)
          2, 3 -> admitOrQueue(listOf(paths.random(random)))
          4 -> end(recordOutcome = true, drain = random.nextBoolean())
          5 -> end(recordOutcome = false, drain = random.nextBoolean())
          6 -> running?.let {
            w.discardInFlight()
            cancelled += it
            running = null
          }
          7 -> w.sweep(now)
          8 -> cancelled.removeFirstOrNull()?.let { w.reloadEnded(it, now) }
        }
      }
      while (running != null) end(recordOutcome = random.nextBoolean(), drain = random.nextBoolean())
      cancelled.forEach { w.reloadEnded(it, now) }
      w.sweep(now + 10_000_000)
      assertEquals("seed $seed", 0, w.unnamedCount())
    }
  }

  /**
   * The other half: a session in which nothing is lost names nothing. Every save is flushed at once, every reload
   * records its outcome, drains its queue and ends inside its bound, and nothing is dropped or cancelled.
   */
  @Test fun `no interleaving without a loss names anything`() {
    val paths = listOf(a, b, c)
    repeat(2_000) { seed ->
      val random = Random(seed)
      val w = watchdog()
      var now = 0L
      var running: Long? = null
      var runningSince = 0L
      val queue = LinkedHashSet<String>()
      val named = ArrayList<SaveAlert>()
      fun admitOrQueue(files: List<String>) {
        if (running != null) {
          queue += files
          w.queued(files, now)
        } else {
          running = w.admitted(files, now)
          runningSince = now
        }
      }
      fun end() {
        val r = running ?: return
        w.outcome(r)
        running = null
        if (queue.isNotEmpty()) {
          val drained = queue.toList()
          queue.clear()
          admitOrQueue(drained)
        }
        named += w.reloadEnded(r, now)
      }
      // An agent's write the bridge reloads before the watcher reports it: reported late, maybe while suppressed.
      val lateReports = ArrayList<Pair<Long, Map<String, Long>>>()
      repeat(random.nextInt(1, 60)) {
        now += random.nextLong(0, 900)
        if (running != null && now - runningSince > 50_000) end()
        lateReports.removeAll { (due, writes) -> (due <= now).also { if (it) w.seen(writes, now, dropped = random.nextBoolean()) } }
        when (random.nextInt(5)) {
          0, 1 -> {
            val path = paths.random(random)
            w.seen(listOf(path), now)
            admitOrQueue(listOf(path))
          }
          2 -> end()
          3 -> named += w.sweep(now)
          4 -> if (running == null) {
            val path = paths.random(random)
            val wall = wallBase + now
            running = w.admitted(listOf(path), now, wallMs = wall)
            runningSince = now
            lateReports += (now + random.nextLong(0, 5_000)) to mapOf(path to wall - random.nextLong(1, 500))
          }
        }
      }
      lateReports.forEach { (_, writes) -> w.seen(writes, now, dropped = true) }
      while (running != null) end()
      named += w.sweep(now + 10_000_000)
      assertEquals("seed $seed", emptyList<SaveAlert>(), named)
      assertEquals("seed $seed", 0, w.pendingCount())
    }
  }
}
