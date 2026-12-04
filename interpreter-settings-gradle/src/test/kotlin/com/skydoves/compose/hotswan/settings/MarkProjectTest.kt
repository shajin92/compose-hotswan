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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the settings plugin leaves where a project may read it under isolated projects from Gradle 9.7 (issuetracker
 * #45): its version on each project's own extras, and the build's project paths in a build service.
 */
class MarkProjectTest {

  @Test fun `each project carries the settings plugin's version on its own extras`() {
    val project = ProjectBuilder.builder().build()
    HotSwanSettingsPlugin.MarkVersion("9.9.9").execute(project)
    assertEquals("9.9.9", project.extensions.extraProperties.get(HotSwanSettings.PLUGIN_ID))
  }

  @Test fun `the project paths answer as a JDK supplier, the one type the compiler plugin's classloader shares`() {
    val project = ProjectBuilder.builder().build()
    project.gradle.sharedServices.registerIfAbsent(
      HotSwanSettings.PROJECT_PATHS_KEY,
      HotSwanSettingsPlugin.ProjectPaths::class.java,
    ) { it.parameters.paths.set(":\n:app\n:core") }
    val service = project.gradle.sharedServices.registrations.findByName(HotSwanSettings.PROJECT_PATHS_KEY)!!.service.get()
    assertEquals(":\n:app\n:core", (service as java.util.function.Supplier<*>).get())
  }
}
