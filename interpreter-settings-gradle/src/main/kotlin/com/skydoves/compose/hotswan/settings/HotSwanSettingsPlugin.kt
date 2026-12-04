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
package com.skydoves.compose.hotswan.settings

import com.skydoves.compose.hotswan.settings.HotSwanSettings.COMPILER_PLUGIN_ID
import com.skydoves.compose.hotswan.settings.HotSwanSettings.MIN_GRADLE
import com.skydoves.compose.hotswan.settings.HotSwanSettings.PLUGIN_ID
import com.skydoves.compose.hotswan.settings.HotSwanSettings.PROJECT_PATHS_KEY
import com.skydoves.compose.hotswan.settings.HotSwanSettings.VERSION
import com.skydoves.compose.hotswan.settings.HotSwanSettings.missingCompilerPluginMessage
import com.skydoves.compose.hotswan.settings.HotSwanSettings.projectPaths
import org.gradle.api.GradleException
import org.gradle.api.IsolatedAction
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.initialization.ProjectDescriptor
import org.gradle.api.initialization.Settings
import org.gradle.api.plugins.UnknownPluginException
import org.gradle.api.provider.Property
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.util.GradleVersion

/**
 * Applies the HotSwan compiler plugin to every Compose library module of the build.
 *
 * Without it, the module that owns the app hands HotSwan to the other Compose modules itself, by configuring them
 * through `rootProject.subprojects`. Gradle's isolated projects forbids one project configuring another, so under
 * it that hand-off is skipped and this plugin does the same job from the one place allowed to touch every project:
 * `gradle.lifecycle.beforeProject`, registered from settings.
 *
 * It applies the compiler plugin by id rather than by class: this artifact sits on the settings classpath, which
 * cannot see the Android and Kotlin Gradle plugin types the compiler plugin is built on. The id resolves from the
 * classpath the root build script puts the plugin on (`apply false`), which the HotSwan setup already asks for.
 */
public class HotSwanSettingsPlugin : Plugin<Settings> {

  override fun apply(settings: Settings) {
    if (GradleVersion.current().baseVersion < MIN_GRADLE) {
      throw GradleException(
        "The HotSwan settings plugin needs Gradle ${MIN_GRADLE.version} or newer, and this build runs " +
          "${GradleVersion.current().version}. Without isolated projects, remove `id(\"$PLUGIN_ID\")` from " +
          "settings.gradle.kts: the HotSwan plugin in your app module hands itself to your Compose libraries. With " +
          "isolated projects on, update Gradle to ${MIN_GRADLE.version} or newer: nothing older lets HotSwan reach " +
          "the other modules.",
      )
    }
    // Tells the compiler plugin that the hand-off is covered here, read by a compiler plugin older than this one.
    settings.gradle.extensions.extraProperties.set(PLUGIN_ID, VERSION)
    // First, before anything this plugin or a later one does to a project, so the compiler plugin always finds it.
    // From Gradle 9.7 isolated projects rejects a project reading `Gradle.extensions` (#45), while a
    // project's own extras are always its own.
    settings.gradle.lifecycle.beforeProject(MarkVersion(VERSION))
    settings.gradle.lifecycle.beforeProject(ApplyToComposeLibraries())
    // Under isolated projects no project may list the others, and a reload needs the list where its scope is the
    // whole build (a desktop push, the `-Photswan.crossModuleScope=all` switch). Settings knows it once evaluated.
    settings.gradle.settingsEvaluated { evaluated ->
      val paths = projectPaths(evaluated.rootProject).joinToString("\n")
      evaluated.gradle.extensions.extraProperties.set(PROJECT_PATHS_KEY, paths)
      // And in one build service every project may look up, as a `Supplier<String>` so the compiler plugin's
      // classloader needs no class of this one. Not on each project's extras: Gradle keeps a copy of an isolated
      // action per project, which grows with the square of the module count.
      evaluated.gradle.sharedServices.registerIfAbsent(PROJECT_PATHS_KEY, ProjectPaths::class.java) {
        it.parameters.paths.set(paths)
      }
    }
  }

  /** Records this plugin's version on each project, where the compiler plugin reads it. */
  internal class MarkVersion(private val version: String) : IsolatedAction<Project> {
    override fun execute(project: Project) {
      project.extensions.extraProperties.set(PLUGIN_ID, version)
    }
  }

  /** Every project path, newline-separated, for the compiler plugin's build-wide reload scope. */
  internal abstract class ProjectPaths :
    BuildService<ProjectPaths.Params>,
    java.util.function.Supplier<String> {
    internal interface Params : BuildServiceParameters {
      val paths: Property<String>
    }

    override fun get(): String = parameters.paths.get()
  }

  /**
   * Runs before each project's build script, so the callbacks below see every plugin the script applies, in any
   * order. A class with no state, because Gradle isolates the action per project.
   */
  internal class ApplyToComposeLibraries : IsolatedAction<Project> {
    override fun execute(project: Project) {
      // A second shape callback, or a module that also applies HotSwan itself, re-applies the same id: a no-op.
      ComposeLibraryShapes.whenComposeLibrary(project) {
        try {
          project.pluginManager.apply(COMPILER_PLUGIN_ID)
        } catch (e: UnknownPluginException) {
          throw GradleException(missingCompilerPluginMessage(project.path), e)
        }
      }
    }
  }
}

internal object HotSwanSettings {
  /** This plugin's id, also the project extra the compiler plugin reads to know this plugin is applied. */
  const val PLUGIN_ID: String = "com.github.skydoves.compose.hotswan.settings"

  const val COMPILER_PLUGIN_ID: String = "com.github.skydoves.compose.hotswan.compiler"

  /** Every project path, newline-separated: the build service's name, and the build extra an older compiler plugin reads. */
  const val PROJECT_PATHS_KEY: String = "com.github.skydoves.compose.hotswan.settings.projects"

  fun projectPaths(root: ProjectDescriptor): List<String> =
    listOf(root.path) + root.children.sortedBy { it.path }.flatMap { projectPaths(it) }

  /** `gradle.lifecycle` arrived in Gradle 8.8. */
  val MIN_GRADLE: GradleVersion = GradleVersion.version("8.8")

  /** Stamped into the jar manifest by this module's build script. */
  val VERSION: String = HotSwanSettingsPlugin::class.java.`package`?.implementationVersion ?: "unknown"

  fun missingCompilerPluginMessage(projectPath: String): String {
    val version = if (VERSION == "unknown") "<the HotSwan version>" else VERSION
    return "The HotSwan settings plugin cannot apply HotSwan to $projectPath, a Compose library: the plugin " +
      "`$COMPILER_PLUGIN_ID` is not on this build's classpath. Declare it in the ROOT build.gradle.kts " +
      "without applying it: `plugins { alias(libs.plugins.hotswan.compiler) apply false }`, or " +
      "`plugins { id(\"$COMPILER_PLUGIN_ID\") version \"$version\" apply false }`."
  }
}
