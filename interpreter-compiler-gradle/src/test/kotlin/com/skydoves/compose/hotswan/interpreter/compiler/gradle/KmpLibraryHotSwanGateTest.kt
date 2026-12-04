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

import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

/**
 * **The real plugin on an Android KMP library, per requested task list.** Tests of the pure functions alone
 * stay green when a call site stops consulting the decision.
 *
 * Drives the real [InterpreterCompilerGradlePlugin.apply] (its runtime auto-add and its record of what the build
 * decided) and the real [InterpreterCompilerGradlePlugin.isApplicable] on a project carrying the fake
 * `com.android.kotlin.multiplatform.library` and Compose plugins from this module's test resources, with a real
 * `startParameter.taskNames`. The AGP-typed half ([AndroidVariantWiring]) cannot load here (AGP is compileOnly),
 * so `apply` stops at that callback; everything this test reads is registered before it.
 */
class KmpLibraryHotSwanGateTest {

  private class Outcome(val instrumentsMain: Boolean, val runtimeConfigs: List<String>, val recorded: String?)

  private fun kmpLibraryBuild(tasks: List<String>, gradleProperties: String? = null): Outcome {
    val dir = kotlin.io.path.createTempDirectory("kmp-gate").toFile().apply { deleteOnExit() }
    gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
    val lib = ProjectBuilder.builder().withName("shared").withProjectDir(dir).build()
    lib.gradle.startParameter.setTaskNames(tasks)
    lib.pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
    lib.configurations.create("androidMainImplementation")
    lib.pluginManager.apply("com.android.kotlin.multiplatform.library")
    runCatching { InterpreterCompilerGradlePlugin().apply(lib) }
    runCatching { (lib as ProjectInternal).evaluate() }
    val instruments = InterpreterCompilerGradlePlugin().isApplicable(compilation(lib, "main", "android"))
    val runtimeConfigs = lib.configurations
      .filter { c -> c.dependencies.any { it.name == "interpreter-runtime" } }
      .map { it.name }
    val recorded = when {
      InterpreterCompilerGradlePlugin.recordedKmpLibraries(lib, InterpreterCompilerGradlePlugin.KMP_LIBRARIES_INSTRUMENTED_KEY)
        .isNotEmpty() -> "instrumented"
      InterpreterCompilerGradlePlugin.recordedKmpLibraries(lib, InterpreterCompilerGradlePlugin.KMP_LIBRARIES_PLAIN_KEY)
        .isNotEmpty() -> "plain"
      else -> null
    }
    return Outcome(instruments, runtimeConfigs, recorded)
  }

  private fun compilation(project: Project, name: String, targetName: String): KotlinCompilation<*> {
    val loader = javaClass.classLoader
    val target = Proxy.newProxyInstance(loader, arrayOf(KotlinTarget::class.java)) { _, m, args ->
      when (m.name) {
        "getPlatformType" -> KotlinPlatformType.androidJvm
        "getName", "getTargetName" -> targetName
        "getProject" -> project
        "toString" -> "target($targetName)"
        "hashCode" -> 1
        "equals" -> args?.get(0) === this
        else -> throw UnsupportedOperationException(m.name)
      }
    } as KotlinTarget
    return Proxy.newProxyInstance(loader, arrayOf(KotlinCompilation::class.java)) { _, m, args ->
      when (m.name) {
        "getTarget" -> target
        "getCompilationName", "getName" -> name
        "getProject" -> project
        "toString" -> "compilation($name)"
        "hashCode" -> 2
        "equals" -> args?.get(0) === this
        else -> throw UnsupportedOperationException(m.name)
      }
    } as KotlinCompilation<*>
  }

  /**
   * Issue #37: the library's reload task exists only where the library is instrumented, so asking for it next to
   * a task that is not debug work answered "task not found" (or ran the `jvm()` reload task Gradle abbreviates
   * `hotReloadMain` to). The build now says why, and how to run it.
   */
  @Test
  fun `a library reload asked for beside other work fails with its reason and the command that works`() {
    fun applyWith(tasks: List<String>, gradleProperties: String? = null): Throwable? {
      val dir = kotlin.io.path.createTempDirectory("kmp-gate").toFile().apply { deleteOnExit() }
      gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
      val lib = ProjectBuilder.builder().withName("shared").withProjectDir(dir).build()
      lib.gradle.startParameter.setTaskNames(tasks)
      lib.pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
      lib.configurations.create("androidMainImplementation")
      lib.pluginManager.apply("com.android.kotlin.multiplatform.library")
      // `apply` stops at the AGP-typed callback (AGP is compileOnly here); the decision runs at evaluation.
      runCatching { InterpreterCompilerGradlePlugin().apply(lib) }
      val failure = runCatching { (lib as ProjectInternal).evaluate() }.exceptionOrNull() ?: return null
      return generateSequence(failure) { it.cause }.firstOrNull { "cannot run in this build" in it.message.orEmpty() } ?: failure
    }
    val refused = applyWith(listOf("compileAndroidMain", "hotReloadMain"))
    assertTrue("refused with the reason: $refused", refused?.message.orEmpty().contains("`hotReloadMain` cannot run in this build"))
    assertTrue("and the command that works: $refused", refused?.message.orEmpty().contains("./gradlew :hotReloadMain"))
    // A profileable build instruments nothing: the reason is the profiling, not other tasks.
    val profiled = applyWith(listOf("hotReloadMain"), gradleProperties = "android.profilingMode=profileable\n")
    assertTrue("$profiled", profiled?.message.orEmpty().contains("Run the reload without profiling"))
    // Controls: the reload alone is debug work (instrumented), and a plain compile asks for no reload.
    for (tasks in listOf(listOf("hotReloadMain"), listOf("compileAndroidMain"))) {
      val outcome = applyWith(tasks)
      assertFalse("$tasks must not be refused: $outcome", outcome?.message.orEmpty().contains("cannot run in this build"))
    }
  }

  @Test
  fun `only this module's library reload task counts as asked for`() {
    val ask = InterpreterCompilerGradlePlugin::requestedPlainKmpLibraryReload
    assertEquals(":ui:core:hotReloadMain", ask(":ui:core", listOf(":ui:core:compileAndroidMain", ":ui:core:hotReloadMain")))
    assertEquals("hotReloadMain", ask(":ui:core", listOf("compileAndroidMain", "hotReloadMain")))
    assertEquals("another module's reload", null, ask(":ui:core", listOf(":feature:start:hotReloadMain")))
    assertEquals("an app's reload", null, ask(":ui:core", listOf(":androidApp:hotReloadDebug")))
    assertEquals("the desktop reload", null, ask(":ui:core", listOf(":ui:core:hotReloadJvmMain")))
    assertEquals("an option value", null, ask(":ui:core", listOf("--configuration", "hotReloadMain", "dependencies")))
    assertEquals("relative to the root", "ui:core:hotReloadMain", ask(":ui:core", listOf("ui:core:hotReloadMain", "assembleRelease")))
    assertEquals("another module, relative", null, ask(":ui:core", listOf("feature:start:hotReloadMain", "assembleRelease")))
  }

  /** A release build of the app leaves the library plain. */
  @Test
  fun `a release build leaves the library plain, without the runtime, and says so to the task graph`() {
    val o = kmpLibraryBuild(listOf(":app:androidApp:assembleRelease"))
    assertFalse("instrumented in a release build", o.instrumentsMain)
    assertEquals("runtime auto-added in a release build", emptyList<String>(), o.runtimeConfigs)
    assertEquals("plain", o.recorded)
  }

  @Test
  fun `a debug build instruments the library and adds the runtime`() {
    // The second: an IDE Run of a flavor whose name has a `Release` word.
    for (tasks in listOf(listOf(":app:androidApp:assembleDebug"), listOf(":app:androidApp:installPreReleaseDebug"))) {
      val o = kmpLibraryBuild(tasks)
      assertTrue("not instrumented in $tasks", o.instrumentsMain)
      assertEquals(listOf("androidMainImplementation"), o.runtimeConfigs)
      assertEquals("instrumented", o.recorded)
    }
  }

  /** Android Studio's low-overhead profiling packages the debug build non-debuggable: nothing to instrument. */
  @Test
  fun `a profileable debug build leaves the library plain`() {
    val o = kmpLibraryBuild(listOf(":app:androidApp:assembleDebug"), gradleProperties = "android.profilingMode=profileable\n")
    assertFalse("instrumented in a profileable build", o.instrumentsMain)
    assertEquals(emptyList<String>(), o.runtimeConfigs)
    assertEquals("plain", o.recorded)
  }

  /** No task list may instrument the library without the runtime it calls, or add the runtime to plain classes. */
  @Test
  fun `instrumentation, the runtime and the record agree for every task list`() {
    val lists = listOf(
      listOf(":app:androidApp:assembleRelease"),
      listOf(":app:androidApp:assembleDebug"),
      listOf(":app:shared:hotReloadMain"),
      listOf("clean", ":app:androidApp:installDebug"),
      listOf(":app:androidApp:testDebugUnitTest", "--tests", "com.example.FooTest"),
      listOf("iD"),
      emptyList(),
      listOf(":app:androidApp:assembleNoDebugRelease"),
      listOf("tasks", "--all"),
    )
    val disagreements = lists.mapNotNull { tasks ->
      val o = kmpLibraryBuild(tasks)
      val runtime = o.runtimeConfigs.isNotEmpty()
      val recordedInstrumented = o.recorded == "instrumented"
      if (o.instrumentsMain != runtime || o.instrumentsMain != recordedInstrumented) {
        "$tasks: instrumented=${o.instrumentsMain} runtime=$runtime recorded=${o.recorded}"
      } else {
        null
      }
    }
    assertEquals(emptyList<String>(), disagreements)
  }

  // ── the source policy: every site acts on the one decision ─────────────────────────────────────

  /**
   * Every site acts on the one decision. If the variant wiring read `gradle.startParameter.taskNames` (an included
   * build's own, empty list) while the other sites read the root build's, a library could be instrumented and left
   * without its baseline assets. Every site asks [InterpreterCompilerGradlePlugin.instrumentsBuildTypeAgnosticLibraries];
   * the task-name classifier is called from that decision and from the verdict's two remedies, and nowhere else.
   */
  @Test
  fun `every site acts on the one decision`() {
    val calls = mainSources().associate { f ->
      f.name to Regex("(?<!fun )onlyDebugWorkRequested\\(([^)]*)").findAll(statements(f)).map { it.groupValues[1] }.toList()
    }.filterValues { it.isNotEmpty() }
    assertEquals(setOf("InterpreterCompilerGradlePlugin.kt"), calls.keys)
    assertEquals(
      listOf("requestedTaskNames(project.gradle", "listOf(packaging.first(", "listOf(install"),
      calls.getValue("InterpreterCompilerGradlePlugin.kt"),
    )
    val wiring = statements(File(mainSourceDir(), "AndroidVariantWiring.kt"))
    assertTrue(
      "the variant wiring and minSdk floor must ask the one decision, and floor everything without debugOnly",
      wiring.contains(
        "    val debugOnly = extensions.getByType(InterpreterExtension::class.java).debugOnly.get()\n" +
          "    return InterpreterCompilerGradlePlugin.shouldFloorMinSdk(\n      buildTypeName,\n      isDebuggable,\n" +
          "      !debugOnly || InterpreterCompilerGradlePlugin.instrumentsBuildTypeAgnosticLibraries(this),\n    )\n",
      ),
    )
  }

  /**
   * **The AGP half of the release refusal, pinned verbatim.** Moving the check below an early return, or replacing
   * its `debuggable`, would ship a crashing release for a debug-named task that packages one, with every other test
   * green. AGP cannot load in this JVM, so the glue between AGP and the pure
   * [InterpreterCompilerGradlePlugin.kmpTaskGraphVerdict] is compared as text: the check is the first statement of
   * `onVariants`, reads AGP's own `variant.debuggable`, and its refusal fails the build. A change here must come with
   * a device check of a real release build.
   */
  @Test
  fun `the task-graph check is registered first and acts on its verdict`() {
    val wiring = statements(File(mainSourceDir(), "AndroidVariantWiring.kt"))
    assertTrue(
      "the check must be the first statement of onVariants, before any return, on AGP's own debuggable",
      wiring.contains(
        "    androidComponents.onVariants { variant ->\n" +
          "      if (variant is ApplicationVariant && extension.debugOnly.get()) {\n" +
          "        checkKmpLibrariesAgainstTaskGraph(project, variant.name, variant.debuggable)\n" +
          "      }\n",
      ),
    )
    val check = """
      |  private fun checkKmpLibrariesAgainstTaskGraph(project: Project, variantName: String, debuggable: Boolean) {
      |    project.gradle.taskGraph.whenReady { graph ->
      |      val verdict = InterpreterCompilerGradlePlugin.kmpTaskGraphVerdict(
      |        appPath = project.path,
      |        variantName = variantName,
      |        debuggable = debuggable,
      |        scheduledTaskPaths = InterpreterCompilerGradlePlugin.kmpTaskGraphCandidatePaths(project.path, variantName)
      |          .filterTo(HashSet()) { graph.hasTask(it) },
      |        instrumentedLibraries = InterpreterCompilerGradlePlugin.recordedKmpLibraries(
      |          project,
      |          InterpreterCompilerGradlePlugin.KMP_LIBRARIES_INSTRUMENTED_KEY,
      |        ),
      |        plainLibraries = InterpreterCompilerGradlePlugin.recordedKmpLibraries(
      |          project,
      |          InterpreterCompilerGradlePlugin.KMP_LIBRARIES_PLAIN_KEY,
      |        ),
      |        requestedTasks = InterpreterCompilerGradlePlugin.requestedTaskNames(project.gradle),
      |      )
      |      when (verdict) {
      |        is InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict.Refuse -> throw GradleException(verdict.message)
      |        is InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict.Warn -> project.logger.warn(verdict.message)
      |        InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict.Pass -> Unit
      |      }
      |    }
      |  }
      |
    """.trimMargin()
    assertTrue("the check must run the verdict when the graph is ready and act on it, as pinned", wiring.contains(check))
  }

  @Test
  fun `the plugin's sites act on the one decision`() {
    val plugin = statements(File(mainSourceDir(), "InterpreterCompilerGradlePlugin.kt"))
    for (site in listOf("val instrumented = instrumentsBuildTypeAgnosticLibraries(target)", "!instrumentsBuildTypeAgnosticLibraries(target)", "onlyDebugWorkRequested = instrumentsBuildTypeAgnosticLibraries(kotlinCompilation.target.project)")) {
      assertTrue("missing site: $site", plugin.contains(site))
    }
    // The records live on the invocation's root Gradle, which an included build shares; a root project is per build.
    assertEquals(2, Regex(Regex.escape("BuildScope.sharedSet(project, key)")).findAll(plugin).count())
    val scope = statements(File(mainSourceDir(), "BuildScope.kt"))
    assertTrue(scope.contains("generateSequence(project.gradle) { it.parent }.last().sharedServices"))
  }

  private fun mainSourceDir(): File {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isDirectory }?.let { return it }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isDirectory }?.let { return it }
      dir = dir.parentFile
    }
    throw AssertionError("main source dir not found from user.dir=${System.getProperty("user.dir")}")
  }

  private fun mainSources(): List<File> =
    mainSourceDir().listFiles { f: File -> f.isFile && f.name.endsWith(".kt") }!!.sortedBy { it.name }

  /** One file's statements, comments stripped (the KDocs name these calls); hard-fails on a missing file. */
  private fun statements(source: File): String {
    assertNotNull("${source.name} not found", source.takeIf { it.isFile })
    return buildString {
      for (raw in source.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }
}
