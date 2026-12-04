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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReloadLogicTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private fun gradle(exit: Int = 0, vararg lines: String) =
    GradleRun(listOf("gradlew"), exit, false, lines.toList(), 1_000, 3_000, mapOf(":app:hotReloadDebug" to 2_000L))

  private fun leg(outcome: String, reached: Boolean? = true, failure: String? = null) =
    ReceiptLeg("android", outcome, ":app", ":app:hotReloadDebug", 3, 3, 0, reached, null, "", emptyMap(), failure)

  private fun receipt(vararg legs: ReceiptLeg) = Receipt(1, "id", 0, 1_000, 3_000, legs.toList())

  @Test
  fun compileErrorsWinOverEverythingElse() {
    val g = gradle(1, "e: file:///p/app/src/A.kt:12:5 Unresolved reference 'colr'.", "BUILD FAILED in 2s")
    val v = ReloadVerdict.of(null, g)
    assertEquals(ReloadOutcome.COMPILE_ERROR, v.outcome)
    assertEquals(CompileError("/p/app/src/A.kt", 12, 5, "Unresolved reference 'colr'."), v.errors.single())
  }

  @Test
  fun everyCompilerErrorShapeParses() {
    val errors = GradleOutput.compileErrors(
      listOf(
        "e: file:///p/A.kt:1:2 k2 message",
        "e: /p/B.kt: (3, 4): k1 message",
        "e: /p/build.gradle.kts: script message",
        "/p/C.java:7: error: cannot find symbol",
        "w: /p/D.kt: (1, 1): a warning",
      ),
    )
    assertEquals(listOf("/p/A.kt", "/p/B.kt", "/p/build.gradle.kts", "/p/C.java"), errors.map { it.file })
    assertEquals(listOf(1, 3, null, 7), errors.map { it.line })
  }

  @Test
  fun receiptOutcomesMapToVerdicts() {
    val ok = gradle()
    assertEquals(ReloadOutcome.APPLIED, ReloadVerdict.of(receipt(leg("APPLIED")), ok).outcome)
    assertEquals(ReloadOutcome.NOT_RENDERED, ReloadVerdict.of(receipt(leg("APPLIED", reached = false)), ok).outcome)
    assertEquals(ReloadOutcome.RESTART_REQUIRED, ReloadVerdict.of(receipt(leg("RESTART_REQUIRED")), gradle(1)).outcome)
    assertEquals(ReloadOutcome.NOTHING_APPLIED, ReloadVerdict.of(receipt(leg("NOTHING_APPLIED")), ok).outcome)
    assertEquals(ReloadOutcome.NO_CODE_CHANGE, ReloadVerdict.of(receipt(leg("NO_CLASSES", reached = null)), ok).outcome)
    assertEquals(ReloadOutcome.APPLIED, ReloadVerdict.of(receipt(leg("NO_CLASSES", null), leg("APPLIED")), ok).outcome)
    val failed = ReloadVerdict.of(receipt(leg("FAILED", failure = "hotReload: version-mismatch: REFUSED to deliver.")), gradle(1))
    assertEquals(ReloadOutcome.FAILED, failed.outcome)
    assertTrue(failed.remedy!!.contains("hotswan run"))
  }

  @Test
  fun aFailedLegBeatsAnAppliedOne() {
    val v = ReloadVerdict.of(receipt(leg("APPLIED"), leg("FAILED", failure = "boom")), gradle(1))
    assertEquals(ReloadOutcome.FAILED, v.outcome)
    assertEquals("boom", v.message)
  }

  @Test
  fun noReceiptFallsBackToGradleAndThenToProse() {
    val failed = ReloadVerdict.of(
      null,
      gradle(1, "FAILURE: Build failed with an exception.", "", "* What went wrong:", "Execution failed for task ':app:x'.", "> boom", "", "* Try:"),
    )
    assertEquals(ReloadOutcome.FAILED, failed.outcome)
    assertEquals("Execution failed for task ':app:x'.\nboom", failed.message)
    assertEquals(ReloadOutcome.APPLIED, ReloadVerdict.of(null, gradle(0, "hotReload: applied — reloadedCount=2 leg=android")).outcome)
    assertEquals(ReloadOutcome.FAILED, ReloadVerdict.of(null, gradle(0, "BUILD SUCCESSFUL")).outcome)
  }

  @Test
  fun timingSplitsBuildFromTheTaskStages() {
    val t = Timing.of(4_000, gradle(), mapOf("start" to 2_500L, "push" to 90L, "settle" to 40L), listOf(":app:hotReloadDebug"), 300)
    assertEquals(1_500L, t.buildMs)
    assertEquals(90L, t.pushMs)
    assertEquals("build 1.5s · push 90ms · settle 40ms · verify 300ms", t.human())
    // Without receipt stages, the task line's arrival time stands in for the start.
    assertEquals(1_000L, Timing.of(4_000, gradle(), emptyMap(), listOf(":app:hotReloadDebug"), null).buildMs)
  }

  // ── Project model and change detection ─────────────────────────────────────

  private fun model(root: File): ProjectModel {
    val app = File(root, "app").apply { mkdirs() }
    val feature = File(root, "feature/home").apply { mkdirs() }
    val plain = File(root, "core/model").apply { mkdirs() }
    return ProjectModel(
      root,
      "9.0",
      "9.0.0",
      "2.4.21",
      listOf(
        ModuleInfo(":", root, emptyList(), emptyList(), null, null),
        ModuleInfo(":app", app, listOf("com.android.application", HOTSWAN_PLUGIN_ID), listOf("hotReloadDebug", "installDebug"), "com.example", "2.3.0"),
        ModuleInfo(":feature:home", feature, listOf("com.android.library", HOTSWAN_PLUGIN_ID), listOf("hotReloadDebug"), null, "2.3.0"),
        ModuleInfo(":core:model", plain, listOf("org.jetbrains.kotlin.jvm"), emptyList(), null, null),
      ),
      0,
    )
  }

  private fun file(root: File, path: String, mtime: Long = 5_000): File =
    File(root, path).apply {
      parentFile.mkdirs()
      writeText("x")
      setLastModified(mtime)
    }

  @Test
  fun filesMapToTheDeepestModule() {
    val root = tmp.root.canonicalFile
    val m = model(root)
    assertEquals(":feature:home", m.moduleOf(File(root, "feature/home/src/main/kotlin/A.kt"))?.path)
    assertEquals(":app", m.moduleOf(File(root, "app/src/B.kt"))?.path)
    assertEquals(":", m.moduleOf(File(root, "src/C.kt"))?.path)
  }

  @Test
  fun changesAreClassifiedWithReasons() {
    val root = tmp.root.canonicalFile
    val m = model(root)
    val set = Changes.classify(
      m,
      root,
      listOf(
        file(root, "feature/home/src/main/kotlin/A.kt"),
        file(root, "core/model/src/main/kotlin/B.kt"),
        file(root, "app/src/main/res/values/strings.xml"),
        file(root, "app/build.gradle.kts"),
      ),
      null,
    )
    assertEquals(listOf(":feature:home"), set.modules.map { it.path })
    assertTrue(set.skipped.single(), set.skipped.single().contains(":core:model does not apply HotSwan"))
    assertEquals(2, set.warnings.size)
  }

  @Test
  fun composeResourcesAreNamedAsNeedingAReinstallNeverDropped() {
    val root = tmp.root.canonicalFile
    val set = Changes.classify(
      model(root),
      root,
      listOf(
        file(root, "app/src/commonMain/composeResources/values/strings.xml"),
        file(root, "app/src/commonMain/composeResources/drawable/logo.png"),
        file(root, "app/src/main/res/drawable/icon.png"),
        file(root, "app/src/latest/res/values/strings.xml"),
        file(root, "app/src/commonTest/composeResources/values/strings.xml"),
        file(root, "app/notes.txt"),
      ),
      null,
      named = true,
    )
    assertEquals(emptyList<String>(), set.modules.map { it.path })
    assertEquals(set.warnings.toString(), 4, set.warnings.size)
    assertTrue(set.warnings[0], set.warnings[0].contains("Compose Multiplatform resources") && set.warnings[0].contains("hotswan run"))
    assertTrue(set.warnings[1], set.warnings[1].contains("Compose Multiplatform resources"))
    assertTrue(set.warnings[2], set.warnings[2].contains("res/drawable/icon.png"))
    assertTrue("a flavor named `latest` is not a test set: ${set.warnings[3]}", set.warnings[3].contains("src/latest/res"))
    assertEquals(set.skipped.toString(), 2, set.skipped.size)
    assertTrue(set.skipped[0], set.skipped[0].contains("test source set"))
    assertTrue(set.skipped[1], set.skipped[1].contains("notes.txt"))
  }

  @Test
  fun filesTheScanFoundThatHotSwanDoesNotReloadSayNothing() {
    // Found by the scan or by git, not named: an IDE's `.idea/misc.xml` or a test resource must not turn the reload
    // into NOT_RELOADABLE.
    val root = tmp.root.canonicalFile
    val set = Changes.classify(
      model(root),
      root,
      listOf(file(root, ".idea/misc.xml"), file(root, "app/src/commonTest/composeResources/values/strings.xml"), file(root, "app/src/main/assets/config.xml")),
      null,
    )
    assertEquals(emptyList<String>(), set.skipped)
    assertEquals(emptyList<String>(), set.warnings)
  }

  @Test
  fun aCheckoutUnderAResDirectoryIsNotAllResources() {
    val parent = java.io.File(tmp.root.canonicalFile, "res")
    val root = java.io.File(parent, "project").apply { mkdirs() }
    val set = Changes.classify(model(root), root, listOf(file(root, "app/src/main/assets/config.xml")), null, named = true)
    assertEquals(emptyList<String>(), set.warnings)
    assertTrue(set.skipped.single(), set.skipped.single().contains("config.xml"))
  }

  @Test
  fun theSourceSetIsTheOneRightAboveTheResources() {
    assertEquals(Changes.SourcePlace.ANDROID_RESOURCE, Changes.sourcePlace("src/app/src/main/res/values/v.xml"))
    assertEquals(Changes.SourcePlace.TEST_RESOURCE, Changes.sourcePlace("app/src/androidUnitTest/res/values/v.xml"))
    assertEquals(Changes.SourcePlace.COMPOSE_RESOURCE, Changes.sourcePlace("shared/src/iosMain/composeResources/files/a.json"))
    assertEquals(Changes.SourcePlace.OTHER, Changes.sourcePlace("app/src/main/kotlin/A.kt"))
  }

  @Test
  fun scanFindsComposeResourcesButNotTheirTestsOrEditorFiles() {
    val root = tmp.root.canonicalFile
    val m = model(root)
    val fresh = file(root, "app/src/commonMain/composeResources/drawable/logo.png", mtime = 9_000)
    val test = file(root, "app/src/commonTest/composeResources/drawable/logo.png", mtime = 9_000)
    val swap = file(root, "app/src/commonMain/composeResources/values/.strings.xml.swp", mtime = 9_000)
    val found = Changes.scan(m, 5_000).map { it.canonicalPath }
    assertTrue(found.toString(), fresh.canonicalPath in found)
    assertTrue(found.toString(), test.canonicalPath !in found)
    assertTrue(found.toString(), swap.canonicalPath !in found)
  }

  @Test
  fun scanOnlyReturnsFilesNewerThanTheLastReload() {
    val root = tmp.root.canonicalFile
    val m = model(root)
    file(root, "app/src/main/kotlin/Old.kt", mtime = 1_000)
    val fresh = file(root, "app/src/main/kotlin/New.kt", mtime = 9_000)
    file(root, "app/build/generated/Gen.kt", mtime = 9_000)
    assertEquals(listOf(fresh.canonicalPath), Changes.scan(m, 5_000).map { it.canonicalPath })
  }

  @Test
  fun firstReloadWithoutHistoryOrGitTakesTheAppModule() {
    val root = tmp.root.canonicalFile
    val set = Changes.detect(model(root), root, emptyList(), null, sinceMs = null, gitDirty = { null })
    assertEquals(listOf(":app"), set.modules.map { it.path })
    assertTrue(set.note!!.contains("first reload"))
  }

  @Test
  fun nothingChangedSinceTheLastReloadIsEmpty() {
    val root = tmp.root.canonicalFile
    file(root, "app/src/main/kotlin/Old.kt", mtime = 1_000)
    val set = Changes.detect(model(root), root, emptyList(), null, sinceMs = 5_000, gitDirty = { null })
    assertTrue(set.modules.isEmpty() && set.files.isEmpty())
  }

  @Test
  fun taskPickerPrefersDebugAndRefusesToGuessBetweenFlavors() {
    val m = ModuleInfo(":app", File("."), emptyList(), listOf("hotReloadDemoDebug", "hotReloadProdDebug", "hotReloadDemoRelease"), null, null)
    assertTrue(TaskPicker.android(m, null) is TaskPick.Ambiguous)
    assertEquals(TaskPick.Picked("hotReloadDemoDebug"), TaskPicker.android(m, "demoDebug"))
    val single = ModuleInfo(":lib", File("."), emptyList(), listOf("hotReloadMain"), null, null)
    assertEquals(TaskPick.Picked("hotReloadMain"), TaskPicker.android(single, null))
    assertEquals("demoDebug", TaskPicker.variantOf("hotReloadDemoDebug"))
    assertEquals(":app:hotReloadDebug", ModuleInfo(":app", File("."), emptyList(), emptyList(), null, null).taskPath("hotReloadDebug"))
    assertEquals(":hotReloadDebug", ModuleInfo(":", File("."), emptyList(), emptyList(), null, null).taskPath("hotReloadDebug"))
  }

  @Test
  fun iosPickerDerivesTheFullTaskDiscoveryCannotSee() {
    // What discovery really lists: the full task exists only when -PhotswanIosBaseName is passed.
    val m = ModuleInfo(
      ":shared",
      File("."),
      emptyList(),
      listOf("hotswanReloadIosSimulatorArm64Fast", "hotswanReloadIosSimulatorArm64Resident", "hotswanReloadJvmMain"),
      null,
      null,
    )
    assertEquals("hotswanReloadIosSimulatorArm64Fast" to "hotswanReloadIosSimulatorArm64", TaskPicker.ios(m))
    assertEquals(TaskPick.Picked("hotswanReloadJvmMain"), TaskPicker.desktop(m))
  }

  @Test
  fun aFailedBuildIsAFailureEvenWithAnAppliedReceipt() {
    val g = gradle(1, "* What went wrong:", "Execution failed for task ':app:verifyDebugComposableSiblingShape'.", "* Try:")
    val v = ReloadVerdict.of(receipt(leg("APPLIED")), g)
    assertEquals(ReloadOutcome.FAILED, v.outcome)
    assertTrue(v.message, v.message.contains("verifyDebugComposableSiblingShape"))
  }

  @Test
  fun noClassesExplainsItselfWithThePluginsOwnLine() {
    val g = gradle(0, "hotReload: no-classes — nothing to do: the running app already holds all 3 class(es)")
    val v = ReloadVerdict.of(receipt(leg("NO_CLASSES", reached = null)), g)
    assertEquals(ReloadOutcome.NO_CODE_CHANGE, v.outcome)
    assertTrue(v.message, v.message.contains("already holds"))
  }

  @Test
  fun aFastMissWithoutFallbackIsNotApplied() {
    val v = ReloadVerdict.of(receipt(leg("FAST_MISS", reached = null)), gradle())
    assertEquals(ReloadOutcome.NOTHING_APPLIED, v.outcome)
  }

  @Test
  fun receiptsFromAnotherRunAreRejected() {
    val root = tmp.newFolder("r")
    val file = File(root, Receipt.RELATIVE_PATH).apply { parentFile.mkdirs() }
    fun write(task: String) = file.writeText(
      """{"schema":1,"invocationId":"i","exitCode":0,"startedAtMs":${System.currentTimeMillis()},"finishedAtMs":0,""" +
        """"legs":[{"leg":"android","outcome":"APPLIED","module":":app","task":"$task","pushedClasses":1,"acceptedClasses":1}]}""",
    )
    val t0 = System.currentTimeMillis() - 1_000
    write(":app:hotReloadDebug")
    assertTrue(Receipt.readFresh(root, t0, listOf(":app:hotReloadDebug")) != null)
    // The IDE (or another CLI) reloaded another module after our start: not ours.
    write(":other:hotReloadDebug")
    assertNull(Receipt.readFresh(root, t0, listOf(":app:hotReloadDebug")))
    // Older than this invocation: an earlier reload's.
    write(":app:hotReloadDebug")
    file.setLastModified(t0 - 10_000)
    assertNull(Receipt.readFresh(root, t0, listOf(":app:hotReloadDebug")))
  }

  @Test
  fun gitPorcelainZKeepsSpacesAndSkipsRenameSourcesAndDeletions() {
    val text = " M app/src/My File.kt\u0000R  new/Name.kt\u0000old/Name.kt\u0000 D gone.kt\u0000?? feature/Ünï.kt\u0000"
    assertEquals(listOf("app/src/My File.kt", "new/Name.kt", "feature/Ünï.kt"), Changes.parsePorcelainZ(text))
  }

  @Test
  fun discoveryJsonRoundTrips() {
    val root = tmp.root.canonicalFile
    val m = model(root)
    val back = ProjectModel.parse(m.toJson().toString())
    assertEquals(m.modules.map { it.path }, back.modules.map { it.path })
    assertEquals("2.3.0", back.hotswanVersion)
    assertEquals(listOf(":app"), back.appModules.map { it.path })
    assertNull(back.module(":nope"))
  }

  @Test
  fun projectRootPrefersTheBuildWithAWrapper() {
    val root = tmp.newFolder("proj")
    File(root, "settings.gradle.kts").writeText("")
    File(root, "gradlew").writeText("")
    val logic = File(root, "build-logic").apply { mkdirs() }
    File(logic, "settings.gradle.kts").writeText("")
    val deep = File(logic, "src/main").apply { mkdirs() }
    assertEquals(root.canonicalFile, ProjectLocator.findRoot(deep))
  }

  @Test
  fun workspaceRemembersAndPrunes() {
    val ws = Workspace(tmp.newFolder("p"))
    ws.setConfig("app", "com.example")
    ws.setState(mapOf("lastReloadStartMs" to "42"))
    assertEquals("com.example", ws.config("app"))
    assertEquals("42", ws.state("lastReloadStartMs"))
    assertEquals("*", File(ws.dir, ".gitignore").readText().trim())
    repeat(Workspace.KEEP_RUNS + 3) { ws.newRun("reload") }
    assertEquals(Workspace.KEEP_RUNS, ws.listRuns().size)
    assertEquals(ws.listRuns().last(), ws.findRun(null))
    // Past 9999 the order must stay numeric, or pruning would delete the newest run.
    File(ws.runsDir, "9999-20260101-000000-reload").mkdirs()
    val next = ws.newRun("reload")
    assertEquals("10000", next.name.substringBefore('-'))
    assertEquals(next, ws.listRuns().last())
  }
}
