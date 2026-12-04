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
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.util.GradleVersion
import java.util.concurrent.ConcurrentHashMap

/**
 * State one build invocation shares across its projects (and its included builds), in forms isolated projects allows
 * a project to use.
 *
 * It was the root build's `Gradle.extensions` until Gradle 9.7, which rejects a project reading them under isolated
 * projects ("Project ':app' cannot access Gradle.extensions", #45). What the settings plugin knows now
 * arrives on each project's own extras, and shared mutable state lives in a build service on the root build.
 */
internal object BuildScope {

  /** The settings plugin's version, or `null` when this build does not apply it. */
  fun settingsPluginVersion(project: Project): String? =
    settingsValue(project, InterpreterCompilerGradlePlugin.SETTINGS_PLUGIN_ID)

  /**
   * Every project path, newline-separated, as the settings plugin recorded them; `null` without it. The settings
   * plugin's build service answers as a `java.util.function.Supplier`, a JDK type, since its class is not this
   * classloader's; an older settings plugin wrote the build's extras instead.
   */
  fun settingsProjectPaths(project: Project): String? {
    val registration = project.gradle.sharedServices.registrations.findByName(CrossModuleArtifacts.SETTINGS_PROJECT_PATHS_KEY)
    (registration?.service?.get() as? java.util.function.Supplier<*>)?.get()?.let { return it as? String }
    return settingsValue(project, CrossModuleArtifacts.SETTINGS_PROJECT_PATHS_KEY)
  }

  /**
   * `true` for the first call with [key] in this invocation. Falls back to `true` if the store cannot be reached, so
   * a once-per-build warning may repeat but is never lost.
   */
  fun claimOnce(project: Project, key: String): Boolean = try {
    sharedSet(project, CLAIMS_KEY).add(key)
  } catch (e: Exception) {
    project.logger.debug("[HotSwan v2] build-scoped claim '{}' unavailable: {}", key, e.toString())
    true
  }

  /**
   * The thread-safe set every project of this invocation sees under [key], whichever classloader loaded this plugin
   * for it: the build service is reached through `java.util.function.Function`, a JDK type, so a registration made by
   * another copy of this class still answers.
   */
  fun sharedSet(project: Project, key: String): MutableSet<String> {
    val services = generateSequence(project.gradle) { it.parent }.last().sharedServices
    // `findByName`, never `getByName`: isolated projects permits only the former on the registrations.
    val service: Any = services.registrations.findByName(SERVICE_NAME)?.service?.get()
      ?: try {
        services.registerIfAbsent(SERVICE_NAME, Store::class.java) {}.get()
      } catch (e: RuntimeException) {
        // Another classloader's copy of this plugin registered it in the meantime, under its own type.
        services.registrations.findByName(SERVICE_NAME)?.service?.get() ?: throw e
      }

    @Suppress("UNCHECKED_CAST")
    return (service as java.util.function.Function<String, MutableSet<String>>).apply(key)
  }

  private fun settingsValue(project: Project, key: String): String? {
    val own = project.extensions.extraProperties
    if (own.has(key)) return own.get(key) as? String
    // A settings plugin older than this one writes only the build's extras. A project may read them without isolated
    // projects, and under it before Gradle 9.7, which is when reading them became an error.
    if (IsolatedProjects.active(project) && GradleVersion.current().baseVersion >= GRADLE_GUARDING_EXTENSIONS) return null
    val build = project.gradle.extensions.extraProperties
    return if (build.has(key)) build.get(key) as? String else null
  }

  private val GRADLE_GUARDING_EXTENSIONS: GradleVersion = GradleVersion.version("9.7")

  private const val SERVICE_NAME: String = "com.skydoves.compose.hotswan.buildScope"
  private const val CLAIMS_KEY: String = "claims"

  internal abstract class Store :
    BuildService<BuildServiceParameters.None>,
    java.util.function.Function<String, MutableSet<String>> {
    private val sets = ConcurrentHashMap<String, MutableSet<String>>()

    override fun apply(key: String): MutableSet<String> = sets.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }
  }
}
