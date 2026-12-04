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

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.ArtifactView
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault

/**
 * The cross-module channel as Gradle artifacts. Each instrumented compilation publishes its changed-class mirror
 * (`interp-crossmodule/<comp>/`) as a consumable variant, and a pushing task resolves the mirrors it needs like any
 * other dependency.
 *
 * Why artifacts: under isolated projects one project may not read another's model, so state shared through the root
 * project is illegal there. Dependency resolution is how Gradle lets one project consume another's outputs, and the
 * resolved files carry the task that produces them, so a reload still rebuilds an edited library first.
 *
 * The same channel carries the applicationIds a push authorises against ([Channel.APPLICATION_ID]): app modules
 * publish them, every module's task reads them.
 *
 * The variants carry a Usage and a Category no ordinary consumer asks for, so they never reach a classpath, plus the
 * [Channel]. A mirror's other attributes are copied from the compilation's own runtime elements, so a consumer that
 * copies its own classpath's attributes selects the variant Android's or Kotlin's own matching would select (the
 * build type, or the target of a KMP module).
 *
 * Both the Usage and the Category, because Gradle treats an attribute a variant does not declare as compatible: a
 * `java-library` module without HotSwan answered a Usage-only request with its `mainSourceElements` (which declares no
 * Usage), handing a reload its source folders. A variant must now lack both to match by accident, and what arrives is
 * filtered to variants that carry [CHANNEL_ATTRIBUTE] besides.
 */
internal object CrossModuleArtifacts {

  const val USAGE_NAME: String = "hotswan"

  const val CATEGORY_NAME: String = "hotswan"

  val CHANNEL_ATTRIBUTE: Attribute<String> = Attribute.of("com.skydoves.compose.hotswan.channel", String::class.java)

  /** What a HotSwan variant carries. Two channels never match each other. */
  enum class Channel(val value: String) {
    /** The changed-class mirror of a compilation on the Android (ART) leg. */
    ANDROID_MIRROR("android-mirror"),

    /** The changed-class mirror of a `jvm()` compilation, for the desktop leg. */
    JVM_MIRROR("jvm-mirror"),

    /** An application module's installed applicationIds, one file per variant. */
    APPLICATION_ID("application-id"),

    /**
     * No files: a `jvm()` module's direct test dependencies on other projects, as the variant's own non-transitive
     * dependencies, for the desktop leg's test-only rule.
     */
    TEST_EDGES("test-edges"),

    /**
     * The manifests an iOS simulator `main` compile writes beside its klib: the op-stream manifest the fast reload's
     * gate and socket push read, and the exit-registrar names the entry compile wires.
     */
    IOS_MANIFESTS("ios-manifests"),

    /**
     * The interpreter baseline of an Android library with no assets source to ship it in (an AGP-KMP library with
     * Android resources off), for the application to package with its own.
     */
    ANDROID_BASELINE("android-baseline"),
  }

  fun mirrorChannel(leg: CrossModuleLeg): Channel = when (leg) {
    CrossModuleLeg.ANDROID -> Channel.ANDROID_MIRROR
    CrossModuleLeg.JVM -> Channel.JVM_MIRROR
  }

  /**
   * Publishes one compilation's mirror. The attributes are copied from `<compilation>RuntimeElements` (an Android
   * library variant) or `<target>RuntimeElements` (a KMP target; `runtimeElements` for the unnamed target of a
   * `kotlin("jvm")` module), whichever exists.
   */
  fun publish(
    project: Project,
    leg: CrossModuleLeg,
    targetName: String,
    compilationName: String,
    extractTask: TaskProvider<BytecodeExtractorTask>,
    mirror: Provider<Directory>,
  ) {
    val name = "hotswanCrossModule" + targetName.capitalized() + compilationName.capitalized()
    if (project.configurations.findByName(name) != null) return
    val source = listOf("${compilationName}RuntimeElements", "${targetName}RuntimeElements")
      .map { it.replaceFirstChar(Char::lowercase) }
      .firstNotNullOfOrNull { project.configurations.findByName(it) }
    project.configurations.create(name) { config ->
      config.isCanBeConsumed = true
      config.isCanBeResolved = false
      config.description = "HotSwan's changed-class mirror of the $targetName/$compilationName compilation"
      config.outgoing.artifact(mirror) {
        it.builtBy(extractTask)
        it.type = ArtifactTypeDefinition.DIRECTORY_TYPE
      }
      source?.let { copyAttributes(it.attributes, config.attributes) }
      requestHotSwan(project, config.attributes, mirrorChannel(leg))
    }
  }

  /**
   * Publishes one application variant's id, for the push of every module in the build to authorise against. One
   * configuration per app module holds every variant's file: a consumer selects one variant per module, and it needs
   * all of them.
   */
  fun publishApplicationId(project: Project, variantName: String, applicationId: Provider<String>) {
    val writerName = "hotswanWrite${variantName.capitalized()}ApplicationId"
    // AGP fires once per variant; a second call for the same variant keeps the first id.
    if (writerName in project.tasks.names) return
    val writer = project.tasks.register(writerName, WriteApplicationIdTask::class.java) {
      // An id AGP cannot produce leaves the gate inert (an empty file), never a failed push.
      it.applicationId.set(project.provider { runCatching { applicationId.orNull }.getOrNull()?.trim().orEmpty() })
      it.outputFile.set(project.layout.buildDirectory.file("hotswan-v2/application-id/$variantName.txt"))
    }
    val config = project.configurations.findByName(APPLICATION_IDS_CONFIGURATION)
      ?: project.configurations.create(APPLICATION_IDS_CONFIGURATION) { config ->
        config.isCanBeConsumed = true
        config.isCanBeResolved = false
        config.description = "The applicationIds of this module's variants, for HotSwan's push authorisation"
        requestHotSwan(project, config.attributes, Channel.APPLICATION_ID)
      }
    config.outgoing.artifact(writer.flatMap { it.outputFile }) { it.builtBy(writer) }
  }

  /**
   * Publishes the manifests [compileTask] (an iOS simulator target's `main` compile) writes, as files of this module,
   * for the entry module of the app to read ([iosManifestsOnClasspath]). Attributes are copied from
   * `<target>ApiElements`, the variant a klib consumer selects. A file the compile did not write (its pass is off)
   * is simply absent; every reader tolerates that.
   */
  fun publishIosManifests(project: Project, targetName: String, compileTask: TaskProvider<*>, manifests: List<Provider<RegularFile>>) {
    val name = "hotswanIosManifests" + targetName.capitalized()
    if (project.configurations.findByName(name) != null) return
    val source = project.configurations.findByName("${targetName}ApiElements")
    project.configurations.create(name) { config ->
      config.isCanBeConsumed = true
      config.isCanBeResolved = false
      config.description = "The manifests HotSwan's $targetName compile writes, for the app's entry module"
      manifests.forEach { manifest -> config.outgoing.artifact(manifest) { it.builtBy(compileTask) } }
      source?.let { copyAttributes(it.attributes, config.attributes) }
      requestHotSwan(project, config.attributes, Channel.IOS_MANIFESTS)
    }
  }

  /**
   * Publishes [packageTask]'s baseline directory for the application to package ([PackageInterpAssetsTask.libraryBaselines]):
   * the route for an Android library whose variant has no assets source, which is every `com.android.kotlin.multiplatform.library`
   * with Android resources off. Attributes are copied from the module's Android `RuntimeElements`, so the app's runtime
   * classpath selects it as it selects the library itself.
   */
  fun publishAndroidBaseline(project: Project, variantName: String, packageTask: TaskProvider<PackageInterpAssetsTask>) {
    val name = "hotswanAndroidBaseline" + variantName.capitalized()
    if (project.configurations.findByName(name) != null) return
    val source = project.configurations.firstOrNull { it.isCanBeConsumed && it.name.endsWith("RuntimeElements") && isAndroidJvm(it) }
    project.configurations.create(name) { config ->
      config.isCanBeConsumed = true
      config.isCanBeResolved = false
      config.description = "HotSwan's interpreter baseline of the $variantName variant, for the application to package"
      config.outgoing.artifact(packageTask.flatMap { it.outputDir }) {
        it.builtBy(packageTask)
        it.type = ArtifactTypeDefinition.DIRECTORY_TYPE
      }
      source?.let { copyAttributes(it.attributes, config.attributes) }
      requestHotSwan(project, config.attributes, Channel.ANDROID_BASELINE)
    }
  }

  private fun isAndroidJvm(configuration: Configuration): Boolean {
    val key = configuration.attributes.keySet().firstOrNull { it.name == "org.jetbrains.kotlin.platform.type" } ?: return false
    return configuration.attributes.getAttribute(key)?.toString() == "androidJvm"
  }

  /** The manifests of the projects on [classpath] (an iOS simulator `main` compile classpath), as published. */
  fun iosManifestsOnClasspath(project: Project, classpath: Configuration): FileCollection =
    onClasspath(project, classpath, Channel.IOS_MANIFESTS)

  /**
   * Publishes the projects [testClasspathName]'s declared dependencies name, one hop each, so a desktop push can tell a
   * test-support module from a module nothing depends on during the reload ([desktopTestOnlyProjectPaths]). Read from
   * this module's own configurations, the only place another module's test dependencies may be read.
   *
   * Read when a consumer resolves the variant (`withDependencies`), never while the module is being configured:
   * reading the test classpath's dependencies then re-enters the Kotlin plugin while it is still wiring source sets
   * into configurations, and `tasks --all` on a KMP module overflowed the stack (with or without isolated projects; a
   * pending `addAllLater` provider and an eager read after evaluation both did). By resolution time every module is
   * configured.
   */
  fun publishTestEdges(project: Project, testClasspathName: String?) {
    if (testClasspathName == null || project.configurations.findByName(TEST_EDGES_CONFIGURATION) != null) return
    val configurations = project.configurations
    val dependencies = project.dependencies
    configurations.create(TEST_EDGES_CONFIGURATION) { config ->
      config.isCanBeConsumed = true
      config.isCanBeResolved = false
      config.description = "The projects this module's tests depend on, for HotSwan's desktop scope"
      requestHotSwan(project, config.attributes, Channel.TEST_EDGES)
      config.withDependencies { edges ->
        val test = configurations.findByName(testClasspathName) ?: return@withDependencies
        test.allDependencies.withType(ProjectDependency::class.java).mapNotNull(::projectPathOf).distinct().forEach {
          edges.add((dependencies.project(mapOf("path" to it)) as ProjectDependency).apply { isTransitive = false })
        }
      }
    }
  }

  /**
   * Every applicationId the other modules of [paths] publish, read when the push runs: by then AGP's value is final,
   * with flavor and build-type suffixes. A build without application modules, or one whose modules cannot be listed,
   * gives the empty set, which the push treats as an unchecked delivery and says so.
   */
  fun applicationIds(project: Project, paths: Collection<String>): Pair<FileCollection, Provider<Set<String>>> {
    // The build-wide scope leaves a module's own variants out, so an application module adds its writers here.
    val own = project.files(project.tasks.withType(WriteApplicationIdTask::class.java))
    val files = own + buildWide(project, "hotswanApplicationIds", paths, attributeSource = null, Channel.APPLICATION_ID)
    return files to files.elements.map { locations ->
      locations.flatMap { it.asFile.takeIf { f -> f.isFile }?.readLines().orEmpty() }
        .map(String::trim).filter(String::isNotEmpty).toSortedSet()
    }
  }

  /**
   * The mirrors of the modules on [classpath], this build's projects only: what the process that classpath describes
   * loads. Variant reselection matches on the view's attributes alone, so the classpath's own are repeated there;
   * without them a library's debug and release variants are ambiguous, and a lenient view turns that into an empty
   * result. Lenient because a module without HotSwan has no such variant; any other failure is reported.
   */
  fun onClasspath(project: Project, classpath: Configuration, channel: Channel): FileCollection {
    val view = classpath.incoming.artifactView { v ->
      v.withVariantReselection()
      v.lenient(true)
      // A baseline is merged, never pushed under a project path, so a library of an included build counts too; the
      // other channels keep to this build, whose paths they key on.
      v.componentFilter(if (channel == Channel.ANDROID_BASELINE) projectComponents() else localProjects(project))
      v.attributes { attributes ->
        copyAttributes(classpath.attributes, attributes)
        requestHotSwan(project, attributes, channel)
      }
    }
    return reporting(view, "${project.path}:${classpath.name}", channel)
  }

  /**
   * The [channel] files of every project in [paths] except [project] itself: the build-wide scope, for a consumer with
   * no classpath that describes what the running process loads. [attributeSource] supplies the attributes that pick
   * among a module's variants (the consumer's own classpath).
   */
  fun buildWide(
    project: Project,
    configurationName: String,
    paths: Collection<String>,
    attributeSource: Configuration?,
    channel: Channel,
    exclude: Provider<Set<String>>? = null,
  ): FileCollection {
    val local = localProjects(project)
    val views = buildWideConfigurations(project, configurationName, paths, attributeSource, channel).map { config ->
      val view = config.incoming.artifactView { v ->
        v.lenient(true)
        // Filtering the components, not the files, so an excluded module's tasks never join the reload either.
        v.componentFilter { id -> local.isSatisfiedBy(id) && (exclude == null || (id as ProjectComponentIdentifier).projectPath !in exclude.get()) }
      }
      reporting(view, "${project.path}:${config.name}", channel)
    }
    return views.singleOrNull() ?: project.files(views)
  }

  /**
   * The resolvable configurations behind [buildWide]: together, a dependency on every project in [paths] but [project],
   * split by [partitionByName] so no two DIRECT dependencies that may share coordinates meet in one graph. A transitive
   * one still can: a HotSwan variant has no dependencies, so the mirrors are safe, while a graph that is read for its
   * edges must check ([checkNoMergedProjects]).
   */
  fun buildWideConfigurations(
    project: Project,
    configurationName: String,
    paths: Collection<String>,
    attributeSource: Configuration?,
    channel: Channel?,
  ): List<Configuration> = partitionByName(paths.filter { it != project.path }).mapIndexed { index, part ->
    val name = if (index == 0) configurationName else "$configurationName${index + 1}"
    project.configurations.findByName(name) ?: project.configurations.create(name) { config ->
      config.isCanBeConsumed = false
      config.isCanBeResolved = true
      config.description = "Modules of this build, for HotSwan's ${channel?.value ?: "desktop scope"}"
      part.forEach { config.dependencies.add(project.dependencies.project(mapOf("path" to it))) }
      // Without a channel this is an ordinary request (the desktop scope's production graph): every attribute is
      // copied, Usage and Category included, or the request would match HotSwan's own variants.
      attributeSource?.let { copyAttributes(it.attributes, config.attributes, keepRequested = channel == null) }
      channel?.let { requestHotSwan(project, config.attributes, it) }
    }
  }.ifEmpty { listOf(emptyConfiguration(project, configurationName, attributeSource, channel)) }

  private fun emptyConfiguration(project: Project, name: String, attributeSource: Configuration?, channel: Channel?): Configuration =
    project.configurations.findByName(name) ?: project.configurations.create(name) { config ->
      config.isCanBeConsumed = false
      config.isCanBeResolved = true
      attributeSource?.let { copyAttributes(it.attributes, config.attributes, keepRequested = channel == null) }
      channel?.let { requestHotSwan(project, config.attributes, it) }
    }

  /**
   * [paths] in groups where no two share a last path segment. Dependency resolution identifies a project by its group
   * and name, so two projects with the same name and group (`:feature:a:impl` and `:feature:b:impl` under one
   * `allprojects { group = ... }`) are one module to it, and a graph that holds both resolves one in place of the
   * other: measured, `project :b:impl -> project :a:impl`, and `:b:impl`'s mirror never arrived.
   */
  internal fun partitionByName(paths: Collection<String>): List<List<String>> {
    val groups = ArrayList<MutableList<String>>()
    val seen = HashMap<String, Int>()
    for (path in paths) {
      val index = seen.merge(path.substringAfterLast(':'), 1, Int::plus)!! - 1
      while (groups.size <= index) groups += ArrayList<String>()
      groups[index] += path
    }
    return groups
  }

  /**
   * [view]'s files, keeping only artifacts of variants that carry [CHANNEL_ATTRIBUTE] and naming any failure other than
   * a module that has no HotSwan variant. Lenient resolution is what lets a build mix modules with and without HotSwan,
   * but it also turns an ambiguous or broken selection into a missing module, and a missing module is a silently stale
   * reload.
   *
   * A filter over the view's own files, not a provider: the task dependencies then come from the view as Gradle
   * computes them for any artifact input, and the full resolution this check needs happens only when the files are
   * read (at execution, or when the configuration cache stores them), not while the task graph is built.
   */
  private fun reporting(view: ArtifactView, what: String, channel: Channel): FileCollection {
    val ours = lazy {
      val unexpected = view.artifacts.failures.filterNot(::isNoHotSwanVariant)
      if (unexpected.isNotEmpty()) {
        Logging.getLogger(CrossModuleArtifacts::class.java).quiet(
          reportingHead(channel) + reportingConsequence(channel, what) + ": " +
            unexpected.joinToString("; ") { it.message.orEmpty().lineSequence().first() },
        )
      }
      view.artifacts.artifacts
        .filter { it.variant.attributes.getAttribute(CHANNEL_ATTRIBUTE) != null }
        .mapTo(HashSet()) { it.file }
    }
    return view.files.filter { it in ours.value }
  }

  /**
   * The head of [reporting]'s line, logged at `quiet` so it is on screen when the IDE runs the reload with `-q`: a
   * note head of each leg, which the IDE's tool window and the CLI both show and neither reads as an outcome (a reload
   * that fails for another reason must still name that reason).
   */
  internal fun reportingHead(channel: Channel): String = when (channel) {
    Channel.IOS_MANIFESTS -> IOS_DIAGNOSTIC_NOTE_HEAD
    Channel.ANDROID_MIRROR, Channel.APPLICATION_ID, Channel.ANDROID_BASELINE, Channel.JVM_MIRROR, Channel.TEST_EDGES ->
      HotReloadMarkers.NOTE
  }

  /** What a module [reporting] cannot reach costs the user. */
  internal fun reportingConsequence(channel: Channel, what: String): String = when (channel) {
    Channel.ANDROID_BASELINE ->
      "some libraries' interpreter baselines cannot reach the app through $what, so calls into their code return " +
        "default values instead of running"
    else -> "some modules' changes cannot reach a reload through $what, so edits in them may not appear"
  }

  internal fun requestHotSwan(project: Project, attributes: AttributeContainer, channel: Channel) {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, USAGE_NAME))
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, project.objects.named(Category::class.java, CATEGORY_NAME))
    attributes.attribute(CHANNEL_ATTRIBUTE, channel.value)
  }

  /** "This module has no HotSwan variant": the expected answer for every module HotSwan does not instrument. */
  internal fun isNoHotSwanVariant(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }.any { cause ->
      cause.javaClass.simpleName.startsWith("NoMatching") ||
        cause.message.orEmpty().contains("No matching variant")
    }

  /**
   * This build's projects. A project of an included build reports its path within that build, which can collide with
   * a path here, and the previous build-local registry never saw such modules, so they stay out.
   */
  internal fun projectComponents(): Spec<ComponentIdentifier> = Spec { it is ProjectComponentIdentifier }

  internal fun localProjects(project: Project): Spec<ComponentIdentifier> {
    val ownPrefix = runCatching { buildPrefixOf(project.buildTreePath, project.path) }.getOrNull()
    return Spec { id ->
      id is ProjectComponentIdentifier &&
        (ownPrefix == null || runCatching { buildPrefixOf(id.buildTreePath, id.projectPath) }.getOrNull() == ownPrefix)
    }
  }

  /**
   * Every project path in this build, for the build-wide scope. Without isolated projects the root project lists
   * them. Under isolated projects only settings may, so the settings plugin records them; without it the answer is
   * `null` (the build was already warned that the plugin is missing).
   */
  fun discoveredProjectPaths(project: Project): List<String>? =
    if (IsolatedProjects.active(project)) {
      BuildScope.settingsProjectPaths(project)?.lines()?.filter { it.isNotEmpty() }
    } else {
      project.rootProject.allprojects.map { it.path }
    }

  /** Where the settings plugin records every project path, newline-separated. */
  const val SETTINGS_PROJECT_PATHS_KEY: String = "com.github.skydoves.compose.hotswan.settings.projects"

  /**
   * The path of the project [dependency] names. `ProjectDependency.getPath` arrived in Gradle 8.11; before it the path
   * is only reachable through the dependency's `Project`, which isolated projects forbids but older Gradle cannot run.
   */
  internal fun projectPathOf(dependency: ProjectDependency): String? =
    runCatching { dependency.path }.getOrNull()
      ?: runCatching { (dependency.javaClass.getMethod("getDependencyProject").invoke(dependency) as Project).path }.getOrNull()

  internal fun copyAttributes(from: AttributeContainer, to: AttributeContainer, keepRequested: Boolean = false) {
    for (key in from.keySet()) {
      if (!keepRequested && key.name in REQUESTED_ATTRIBUTE_NAMES) continue
      @Suppress("UNCHECKED_CAST")
      val typed = key as Attribute<Any>
      to.attribute(typed, from.getAttribute(typed) ?: continue)
    }
  }

  private val REQUESTED_ATTRIBUTE_NAMES: Set<String> =
    setOf(Usage.USAGE_ATTRIBUTE.name, Category.CATEGORY_ATTRIBUTE.name, CHANNEL_ATTRIBUTE.name)

  private const val APPLICATION_IDS_CONFIGURATION: String = "hotswanApplicationIdElements"

  private const val TEST_EDGES_CONFIGURATION: String = "hotswanTestEdgeElements"

  private fun String.capitalized(): String = replaceFirstChar { it.uppercase() }
}

/**
 * Writes one application variant's id for [CrossModuleArtifacts.publishApplicationId]. A task, because AGP composes the
 * installed id lazily (flavor and build-type suffixes), and the only point where another module may read it is
 * through a file this task produces.
 */
@DisableCachingByDefault(because = "Writes one line; restoring it from a cache costs more than writing it")
internal abstract class WriteApplicationIdTask : DefaultTask() {
  @get:Input
  abstract val applicationId: Property<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun write() {
    outputFile.get().asFile.apply { parentFile.mkdirs() }.writeText(applicationId.get() + "\n")
  }
}
