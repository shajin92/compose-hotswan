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

import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [BuildScope]: what replaced the build's `Gradle.extensions` once Gradle 9.7 refused them under isolated projects. */
class BuildScopeTest {

  @Test fun `a claim is won once per build, by whichever project asks first`() {
    val root = ProjectBuilder.builder().build()
    val app = ProjectBuilder.builder().withParent(root).withName("app").build()
    val lib = ProjectBuilder.builder().withParent(root).withName("lib").build()
    assertTrue(BuildScope.claimOnce(lib, "warned"))
    assertFalse(BuildScope.claimOnce(app, "warned"))
    assertFalse(BuildScope.claimOnce(lib, "warned"))
    assertTrue("another key is its own claim", BuildScope.claimOnce(app, "other"))
  }

  @Test fun `every project of a build sees one set per key`() {
    val root = ProjectBuilder.builder().build()
    val app = ProjectBuilder.builder().withParent(root).withName("app").build()
    val lib = ProjectBuilder.builder().withParent(root).withName("lib").build()
    BuildScope.sharedSet(lib, "kmp") += ":lib"
    assertSame(BuildScope.sharedSet(lib, "kmp"), BuildScope.sharedSet(app, "kmp"))
    assertEquals(setOf(":lib"), BuildScope.sharedSet(app, "kmp"))
    assertEquals(emptySet<String>(), BuildScope.sharedSet(app, "other"))
  }

  @Test fun `the settings plugin's version comes from the project's own extras, then from an older plugin's build extras`() {
    val project = ProjectBuilder.builder().build()
    assertNull(BuildScope.settingsPluginVersion(project))
    project.gradle.extensions.extraProperties.set(InterpreterCompilerGradlePlugin.SETTINGS_PLUGIN_ID, "2.4.0")
    assertEquals("an older settings plugin, without isolated projects", "2.4.0", BuildScope.settingsPluginVersion(project))
    project.extensions.extraProperties.set(InterpreterCompilerGradlePlugin.SETTINGS_PLUGIN_ID, "2.5.0")
    assertEquals("2.5.0", BuildScope.settingsPluginVersion(project))
  }

  @Test fun `the project paths come from the settings plugin's build service, then from an older plugin's build extras`() {
    val project = ProjectBuilder.builder().build()
    assertNull(BuildScope.settingsProjectPaths(project))
    project.gradle.extensions.extraProperties.set(CrossModuleArtifacts.SETTINGS_PROJECT_PATHS_KEY, ":\n:old")
    assertEquals("an older settings plugin, without isolated projects", ":\n:old", BuildScope.settingsProjectPaths(project))
    project.gradle.sharedServices.registerIfAbsent(CrossModuleArtifacts.SETTINGS_PROJECT_PATHS_KEY, Paths::class.java) {}
    assertEquals(":\n:app", BuildScope.settingsProjectPaths(project))
  }

  /** Stands in for the settings plugin's service, whose class this classloader cannot see. */
  internal abstract class Paths : BuildService<BuildServiceParameters.None>, java.util.function.Supplier<String> {
    override fun get(): String = ":\n:app"
  }
}
