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
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentSelector
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.provider.Provider

/**
 * Which reload leg a compilation's changed classes belong to.
 *
 * A KMP module's `androidTarget()` and `jvm()` main compilations are both named `main`, so a project path and a
 * compilation name cannot tell ART bytecode from HotSpot bytecode. Each leg is its own artifact channel
 * ([CrossModuleArtifacts.mirrorChannel]): the Android app asks for [ANDROID] and never receives a `jvm()` module's
 * HotSpot classes, and the desktop push asks for [JVM] and never receives Dalvik-targeted ones.
 */
internal enum class CrossModuleLeg {
  /** `androidJvm`: the ART/DEX leg, pushed by `hotReload<Variant>` over `adb forward`. */
  ANDROID,

  /** `jvm`: the Compose Desktop/HotSpot leg, pushed by `hotswanReload<Jvm>Main` in-process. */
  JVM,
}

/**
 * The consuming end of the identity channel: points one `hotReload<Comp>` task's
 * [HotReloadTask.expectedApplicationIds] at every applicationId the build's application modules publish
 * ([CrossModuleArtifacts.applicationIds]).
 *
 * Called for every module's task, application and propagated library alike. A library is shared by every app in the
 * build and cannot know which one is running, so its authorization set is the whole build's; an application module's
 * task narrows it to its own id when it pushes ([authorisedApplicationIds]).
 *
 * Read when the push runs, from files the app modules' tasks write: AGP's `ApplicationVariant.applicationId` has its
 * final, suffixed value only then. The writers are dependencies of the push, so the files exist, and only plain
 * `String`s reach the configuration cache.
 */
internal fun wireExpectedApplicationIds(
  project: Project,
  task: HotReloadTask,
  discoveredPaths: List<String>? = CrossModuleArtifacts.discoveredProjectPaths(project),
) {
  // Without a project list (isolated projects, no settings plugin) an app module still authorises its own ids.
  val (files, ids) = CrossModuleArtifacts.applicationIds(project, discoveredPaths.orEmpty())
  task.dependsOn(files)
  task.expectedApplicationIds.convention(ids)
}

/**
 * Wires both uses of one application variant's identity in one place:
 *
 *  - addressing: [HotReloadTask.applicationId], the app whose `files/hotswan_v2_port` this project's
 *    `hotReload<Comp>` reads to discover the device server port;
 *  - authorization: [CrossModuleArtifacts.publishApplicationId], the build-wide set every module's task checks the
 *    app's self-reported identity against ([wireExpectedApplicationIds]).
 *
 * The id stays a `Provider<String>` until a task writes it: AGP composes the installed id from the base id plus flavor
 * and build-type suffixes and exposes it lazily, so a configuration-time read would yield the unsuffixed DSL value.
 */
internal fun wireApplicationIdentity(
  project: Project,
  variantName: String,
  hotReloadTaskName: String,
  applicationId: Provider<String>,
) {
  project.tasks.withType(HotReloadTask::class.java)
    .matching { it.name == hotReloadTaskName }
    .configureEach { it.applicationId.set(applicationId) }
  CrossModuleArtifacts.publishApplicationId(project, variantName, applicationId)
}

/**
 * The Desktop leg's cross-module payload. Without it, `hotswanReload<Jvm>Main` would push only its own module's output,
 * and on a KMP app (UI in `feature:*` / `core:*` modules, a thin `jvm()` app module) an edit outside the app module
 * could never be delivered.
 *
 * Every `jvm()` module aggregates, not only an app module: the desktop server is in-process, any module's
 * `hotswanReload<Jvm>Main` may push, and `HotReloadService` routes a desktop reload to the changed file's own module.
 * So the scope is the whole build ([CrossModuleArtifacts.buildWide]), not the pusher's classpath: builds use
 * conditional dependencies (`if (includeDebugFeature) implementation(project(":feature:debug"))`, keyed on
 * `project.isAnyTaskRequested("run", ...)`) that the running app has but the reload invocation does not see.
 * Over-inclusion only costs UP-TO-DATE checks; under-inclusion is a silently stale reload. Test-support modules, which
 * may not even compile, are removed by [desktopTestOnlyProjectPaths], keyed on neither the pusher nor any one app.
 *
 * Under isolated projects without the settings plugin the build's projects cannot be listed (already warned), and the
 * scope falls back to the pusher's own runtime classpath, which is test-free by construction.
 *
 * @param classpathName the pushing compilation's runtime classpath, whose attributes pick each module's `jvm()`
 *   variant, and whose graph holds the pusher's own production edges.
 * @param testClasspathName the pusher's test runtime classpath, for its own test edges.
 */
internal fun wireDesktopCrossModuleAggregation(
  project: Project,
  task: HotReloadTask,
  classpathName: String?,
  testClasspathName: String?,
) {
  val classpath = classpathName?.let { project.configurations.findByName(it) }?.takeIf { it.isCanBeResolved }
  val paths = CrossModuleArtifacts.discoveredProjectPaths(project)
  val mirrors = when {
    paths != null -> {
      val mirrorsConfigs = CrossModuleArtifacts.buildWideConfigurations(
        project,
        DESKTOP_MIRRORS,
        paths,
        classpath,
        CrossModuleArtifacts.Channel.JVM_MIRROR,
      )
      CrossModuleArtifacts.buildWide(
        project = project,
        configurationName = DESKTOP_MIRRORS,
        paths = paths,
        attributeSource = classpath,
        channel = CrossModuleArtifacts.Channel.JVM_MIRROR,
        exclude = desktopTestOnlyScope(project, paths, classpath, testClasspathName, mirrorsConfigs),
      )
    }
    // No project list: isolated projects without the settings plugin. The pusher's own classpath is the scope left.
    classpath != null -> {
      markIsolatedWithoutSettingsPlugin(project, task)
      CrossModuleArtifacts.onClasspath(project, classpath, CrossModuleArtifacts.Channel.JVM_MIRROR)
    }
    else -> return
  }
  // One collection for the bytes and the fingerprints, so a fingerprint is never promoted for a class that did not
  // ship.
  task.classDirs.from(mirrors)
  task.crossModuleFingerprintDirs.from(mirrors)
}

private const val DESKTOP_MIRRORS: String = "hotswanDesktopMirrors"

/**
 * Under isolated projects without the settings plugin, [project] reaches only the modules that apply HotSwan themselves:
 * nothing may hand HotSwan to the others, and nothing may list them. Says so where the user looks: once in the build log,
 * and on every reload of [project]'s that pushes nothing ([HotReloadTask.handOffNote], [HotReloadIosTask.handOffNote]),
 * which is what the IDE and the CLI show (the log line is not on screen under `-q`).
 */
internal fun markIsolatedWithoutSettingsPlugin(project: Project, task: HotReloadTask? = null) {
  if (BuildScope.claimOnce(project, ISOLATED_WARNED_KEY)) {
    project.logger.warn(
      InterpreterCompilerGradlePlugin.isolatedProjectsWithoutSettingsPluginWarning(project.path, HotswanBuildConfig.VERSION),
    )
  }
  val note = LateModulesNote.isolatedProjects(HotswanBuildConfig.VERSION)
  // From inside a task's own configuration, that task; otherwise every reload task of the module.
  if (task != null) {
    task.handOffNote.set(note)
    return
  }
  project.tasks.withType(HotReloadTask::class.java).configureEach { it.handOffNote.set(note) }
  val iosNote = "hot reload is OFF for " + LateModulesNote.isolatedProjectsRemedy(HotswanBuildConfig.VERSION)
  project.tasks.withType(HotReloadIosTask::class.java).configureEach { it.handOffNote.set(iosNote) }
}

/**
 * Warns once per build when the settings plugin and this plugin are different versions. The settings plugin's version
 * is a literal in settings.gradle.kts (a settings `plugins { }` block cannot use the version catalog), so a catalog bump
 * moves this plugin and leaves that one behind.
 */
internal fun warnSettingsPluginVersionSkew(project: Project, ownVersion: String) {
  val message = settingsPluginVersionSkew(BuildScope.settingsPluginVersion(project), ownVersion) ?: return
  if (BuildScope.claimOnce(project, SKEW_WARNED_KEY)) project.logger.warn(message)
}

/** The skew warning, or `null` without the settings plugin, with the same version, or with an unknown one. */
internal fun settingsPluginVersionSkew(settingsVersion: String?, ownVersion: String): String? =
  if (settingsVersion == null || settingsVersion == ownVersion || settingsVersion == "unknown") {
    null
  } else {
    "hotswan: the HotSwan settings plugin is $settingsVersion and the HotSwan Gradle plugin is $ownVersion. Use the " +
      "same version for both: set `id(\"${InterpreterCompilerGradlePlugin.SETTINGS_PLUGIN_ID}\") version " +
      "\"$ownVersion\"` in settings.gradle.kts."
  }

private const val SKEW_WARNED_KEY: String = "com.skydoves.compose.hotswan.settings.skewWarned"

/** Build extra-property key: the isolated-projects-without-settings-plugin warning was logged. */
private const val ISOLATED_WARNED_KEY: String = "com.skydoves.compose.hotswan.isolated.warned"

/**
 * The inputs [desktopTestOnlyProjectPaths] needs, read from three resolutions in the pusher's own project:
 *  - which modules have a `jvm()` mirror: the build-wide mirror configuration's graph;
 *  - every module's production edges: one graph over every project with the pusher's runtime-classpath attributes,
 *    plus the pusher's own classpath graph for itself (in the build-wide graph the pusher is the root, whose edges
 *    are the dependency on every project);
 *  - every module's direct test edges: the [CrossModuleArtifacts.Channel.TEST_EDGES] variants, one hop each, plus the
 *    pusher's own test classpath.
 *
 * Computed once, the first time anything asks, so every use in one build agrees. Any failure means "undetermined",
 * which keeps every module: under-inclusion is a silently stale reload, over-inclusion only costs time.
 */
private fun desktopTestOnlyScope(
  project: Project,
  paths: List<String>,
  classpath: Configuration?,
  testClasspathName: String?,
  mirrorsConfigs: List<Configuration>,
): Provider<Set<String>> {
  if (killCrossModuleClosure(project) || classpath == null) return project.provider { emptySet() }
  val production = CrossModuleArtifacts.buildWideConfigurations(project, "hotswanDesktopProductionGraph", paths, classpath, null)
  val testEdges = CrossModuleArtifacts.buildWideConfigurations(
    project,
    "hotswanDesktopTestEdges",
    paths,
    null,
    CrossModuleArtifacts.Channel.TEST_EDGES,
  )
  val ownTest = testClasspathName?.let { project.configurations.findByName(it) }
  val self = project.path
  val prefix = runCatching { buildPrefixOf(project.buildTreePath, project.path) }.getOrNull()
  val memo = lazy {
    runCatching {
      (mirrorsConfigs + production + testEdges + listOf(classpath)).forEach { checkNoMergedProjects(it.incoming.resolutionResult.root) }
      val entries = mirrorsConfigs.flatMap { it.incoming.resolutionResult.root.dependencies }
        .filterIsInstance<ResolvedDependencyResult>()
        .filter {
          it.resolvedVariant.attributes.getAttribute(CrossModuleArtifacts.CHANNEL_ATTRIBUTE) ==
            CrossModuleArtifacts.Channel.JVM_MIRROR.value
        }
        .mapNotNullTo(linkedSetOf(self)) { localPathOf(it.selected.id, prefix) }
      val mainEdges = mutableMapOf<String, MutableSet<String>>()
      (
        production.map { projectEdges(it.incoming.resolutionResult.root, prefix, skipRoot = true) } +
          projectEdges(classpath.incoming.resolutionResult.root, prefix, skipRoot = false)
        ).forEach { graph ->
        graph.forEach { (path, edges) -> mainEdges.getOrPut(path) { linkedSetOf() } += edges }
      }
      val testEdgeMap = mutableMapOf<String, Set<String>>()
      testEdges.flatMap { it.incoming.resolutionResult.root.dependencies }.filterIsInstance<ResolvedDependencyResult>().forEach { e ->
        val owner = localPathOf(e.selected.id, prefix) ?: return@forEach
        testEdgeMap[owner] = e.selected.dependencies.mapNotNullTo(linkedSetOf()) { d ->
          (d.requested as? ProjectComponentSelector)?.projectPath
        }
      }
      ownTest?.let { test ->
        testEdgeMap[self] = test.allDependencies.withType(ProjectDependency::class.java)
          .mapNotNullTo(linkedSetOf(), CrossModuleArtifacts::projectPathOf)
      }
      desktopTestOnlyProjectPaths(entries, mainEdges, testEdgeMap)
    }.getOrDefault(emptySet())
  }
  return project.provider { memo.value }
}

/**
 * Fails when [root]'s graph resolved a dependency on one project to another. Two projects with the same group and name
 * are one module to dependency resolution, and a graph holding both keeps one ([CrossModuleArtifacts.partitionByName]).
 * The partitions keep them apart only among the direct dependencies: a transitive one can still meet its twin, and the
 * edges read off that graph then belong to the wrong project, which can drop a module the app loads.
 */
internal fun checkNoMergedProjects(root: ResolvedComponentResult) {
  val seen = HashSet<ComponentIdentifier>()
  val queue = ArrayDeque(listOf(root))
  while (queue.isNotEmpty()) {
    val node = queue.removeFirst()
    if (!seen.add(node.id)) continue
    for (edge in node.dependencies.filterIsInstance<ResolvedDependencyResult>()) {
      val requested = (edge.requested as? ProjectComponentSelector)?.projectPath
      val selected = (edge.selected.id as? ProjectComponentIdentifier)?.projectPath
      check(requested == null || selected == null || requested == selected) { "project $requested resolved as $selected" }
      queue.add(edge.selected)
    }
  }
}

/** [id]'s project path when it is a project of the build whose prefix is [prefix], else `null`. */
private fun localPathOf(id: ComponentIdentifier, prefix: String?): String? {
  val project = id as? ProjectComponentIdentifier ?: return null
  if (prefix == null) return project.projectPath
  return project.projectPath.takeIf { runCatching { buildPrefixOf(project.buildTreePath, project.projectPath) }.getOrNull() == prefix }
}

/**
 * Every project node of [root]'s graph mapped to the projects it depends on. A node that resolved with no project
 * dependency maps to the empty set, which is what tells "depends on nothing" apart from "never resolved". [skipRoot]
 * leaves out the root's own edges, for a graph whose root is the resolving project rather than a module being
 * described.
 */
internal fun projectEdges(root: ResolvedComponentResult, prefix: String?, skipRoot: Boolean): MutableMap<String, MutableSet<String>> {
  val edges = mutableMapOf<String, MutableSet<String>>()
  val seen = HashSet<ComponentIdentifier>()
  val queue = ArrayDeque(listOf(root))
  while (queue.isNotEmpty()) {
    val node = queue.removeFirst()
    if (!seen.add(node.id)) continue
    val children = node.dependencies.filterIsInstance<ResolvedDependencyResult>().map { it.selected }
    queue.addAll(children)
    if (skipRoot && node === root) continue
    val path = localPathOf(node.id, prefix) ?: continue
    edges.getOrPut(path) { linkedSetOf() } += children.mapNotNull { localPathOf(it.id, prefix) }.filter { it != path }
  }
  return edges
}

/**
 * The modules a desktop reload must not compile: used by some module's tests and by no module's production code (for
 * example a `:core:testing` reached only from `commonTest`, whose `jvmMain` may not compile; one real build put 16
 * of its tasks into a reload, one of which failed).
 *
 * The Android leg's classpath scope does not carry over. The pusher is not the app (any `jvm()` module can push, and a
 * leaf module's closure is tiny), and conditional dependencies hide modules the running app holds (see
 * [wireDesktopCrossModuleAggregation]). At reload time `:core:testing` and such a hidden module are both modules nothing
 * depends on; what separates them is that a test classpath reaches the first.
 *
 * ```
 * closure(M) = the projects reachable from M over production edges, M excluded
 * prod       = ⋃ over entries E of closure(E)       // reachable from some production code
 * dropped    = { M ∈ entries \ prod : ∃ E ∈ prod ∩ entries, T ∈ test(E) : M ∈ {T} ∪ closure(T) }
 * ```
 * `{T} ∪ closure(T)` is what E's test classpath adds to its production one, so this is "M is on the test classpath of a
 * module production code uses", as before.
 *  - `M ∉ prod` is the safety half: everything the running app loads, other than the app module itself, is in some
 *    production closure, whichever app or pusher. A module with no edges at all is reached by no test either, so it is
 *    never dropped.
 *  - `E ∈ prod` protects the app module, which nothing production-depends on and is therefore always a candidate: a
 *    test-only `:e2e` module depending on it must not get it dropped.
 *
 * Fail-safe: an entry whose production edges never resolved means undetermined, and the whole rule then returns the
 * empty set (a missing closure could only grow `dropped`); `-Photswan.crossModuleScope=all` reaches the same branch.
 * Missing test edges only shrink `dropped`, so they degrade silently.
 *
 * Known wrong shapes (use the kill switch): a module both conditionally production-declared and test-declared is
 * dropped; an application module declared by a production-used module's tests is dropped.
 *
 * @param entries every module with a `jvm()` mirror, the pusher included: excluding it would lose the widest closure in
 *   the build (on Desktop the pusher is often the app).
 * @param mainEdges every resolved project's direct production dependencies.
 * @param testEdges each module's direct test dependencies on other projects.
 */
internal fun desktopTestOnlyProjectPaths(
  entries: Set<String>,
  mainEdges: Map<String, Set<String>>,
  testEdges: Map<String, Set<String>>,
): Set<String> {
  if (entries.isEmpty() || entries.any { it !in mainEdges }) return emptySet()
  fun closure(start: String): Set<String> {
    val reached = LinkedHashSet<String>()
    val queue = ArrayDeque(mainEdges[start].orEmpty())
    while (queue.isNotEmpty()) {
      val next = queue.removeFirst()
      if (reached.add(next)) queue.addAll(mainEdges[next].orEmpty())
    }
    return reached - start
  }
  val production = entries.flatMapTo(HashSet(), ::closure)
  val candidates = entries - production
  if (candidates.isEmpty()) return emptySet()
  val dropped = LinkedHashSet<String>()
  for (entry in entries) {
    // Only a module production code uses may vouch that a candidate is test-support; otherwise a test-only harness
    // depending on the app module would mark the app module as test-support.
    if (entry !in production) continue
    for (test in testEdges[entry].orEmpty()) {
      dropped += candidates intersect ((closure(test) + test) - entry)
    }
  }
  return dropped
}

/**
 * The Android leg's cross-module payload, scoped to what the app variant loads.
 *
 * Every Compose library gets HotSwan, test-support modules included (a module's purpose is not knowable from its
 * plugins). Depending on every one of them would make a module that merely exists in the build a compile dependency
 * of the reload, and a test-support module that does not compile for Android would fail hot reload on a project
 * whose `assembleDebug` is green. A reload compiles what the reloaded app loads: the projects on the variant's runtime
 * classpath, whose mirrors [CrossModuleArtifacts.onClasspath] selects the way AGP selects the libraries themselves
 * (build type, flavors and their fallbacks), from the same resolution. A test configuration never extends the
 * runtime classpath, so the scope is test-free by construction. A Compose module reached only from
 * `androidTestImplementation` is out on purpose: this leg pushes into the installed app process, which never loads the
 * instrumentation APK's classes.
 *
 * `-Photswan.crossModuleScope=all` widens the scope to every project in the build ([CrossModuleArtifacts.buildWide]),
 * for edges the resolved graph does not express: a `com.android.dynamic-feature` module points at the app rather than
 * the other way round, and a `dependencySubstitution` can map a project to an external module. Without a resolvable
 * classpath the scope is build-wide too, because under-inclusion is a silently stale reload while over-inclusion only
 * costs time.
 *
 * @param compilationName the app's compilation, which names the build-wide configuration.
 * @param classpathConfigurationNames the variant's classpath configurations, runtime first; the first resolvable one
 *   defines the scope.
 */
internal fun wireAndroidCrossModuleAggregation(
  project: Project,
  task: HotReloadTask,
  compilationName: String,
  classpathConfigurationNames: List<String>,
) {
  val classpath = classpathConfigurationNames
    .firstNotNullOfOrNull { name -> project.configurations.findByName(name)?.takeIf { it.isCanBeResolved } }
  val paths = if (classpath == null || killCrossModuleClosure(project)) {
    CrossModuleArtifacts.discoveredProjectPaths(project)
  } else {
    null
  }
  val mirrors = if (paths != null) {
    CrossModuleArtifacts.buildWide(
      project = project,
      configurationName = "hotswanCrossModuleAll" + compilationName.replaceFirstChar { it.uppercase() },
      paths = paths,
      attributeSource = classpath,
      channel = CrossModuleArtifacts.Channel.ANDROID_MIRROR,
    )
  } else if (classpath != null) {
    CrossModuleArtifacts.onClasspath(project, classpath, CrossModuleArtifacts.Channel.ANDROID_MIRROR)
  } else {
    return
  }
  // The same collection for the bytes and the fingerprints, so a fingerprint is never promoted for a class that did
  // not ship.
  task.classDirs.from(mirrors)
  task.crossModuleFingerprintDirs.from(mirrors)
}

/**
 * `buildTreePath - projectPath`: `""` in the root build, `":foo"` for a project in included build `foo`, `null` when
 * the subtraction is not well-defined (an included build's own root project, where `:foo` does not end with `:`).
 * Two project identities belong to the same build exactly when their prefixes are equal. Separate so the arithmetic
 * is unit-testable without a composite build, which `ProjectBuilder` cannot construct.
 */
internal fun buildPrefixOf(buildTreePath: String, projectPath: String): String? =
  if (buildTreePath.endsWith(projectPath)) {
    buildTreePath.dropLast(projectPath.length)
  } else {
    null
  }

/**
 * `-Photswan.crossModuleScope=all`: the kill switch that makes the Android leg aggregate every
 * instrumented module again, and the desktop leg keep test-support modules.
 *
 * The closure is all that stands between a reload and a module the app needs but whose edge Gradle's
 * resolution does not express (a `substitute`d dependency mapping a project to an external module, say).
 * One property restores the wider scope without downgrading the plugin; any other value (or none) keeps
 * the closure.
 */
private fun killCrossModuleClosure(project: Project): Boolean =
  project.providers.gradleProperty(PROP_CROSS_MODULE_SCOPE).orNull?.trim()
    .equals("all", ignoreCase = true)

/** Gradle property name of the [killCrossModuleClosure] switch. */
internal const val PROP_CROSS_MODULE_SCOPE: String = "hotswan.crossModuleScope"
