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
package com.skydoves.compose.hotswan.watcher

import com.skydoves.compose.hotswan.bridge.bridgeFileAbsolutePath
import com.skydoves.compose.hotswan.iosBootedOrAssumeSelected
import com.skydoves.compose.hotswan.watcher.FileChangeWatcher.Companion.isWatchableProjectSource
import com.skydoves.compose.hotswan.watcher.FileChangeWatcher.Companion.isWatchableSourceSetPath
import com.skydoves.compose.hotswan.watcher.FileChangeWatcher.Companion.projectRelativePath
import com.skydoves.compose.hotswan.watcher.FileChangeWatcher.Companion.routeForChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watcher's rules read the project, never the directories above it. */
class WatcherHygieneTest {

  @Test fun `a project under a directory named src and test is watched, as its own source sets say`() {
    val base = "/Users/x/src/my-test-app"
    val file = "$base/app/src/main/kotlin/Screen.kt"
    // Taking the first `/src/` (the parent's) would read `my-test-app` as a test source set.
    assertFalse("the absolute path reproduces it", isWatchableSourceSetPath(file))
    assertTrue(isWatchableProjectSource(file, base))
    assertFalse("a real test source set is still ignored", isWatchableProjectSource("$base/app/src/test/kotlin/T.kt", base))
  }

  @Test fun `a project under a directory named res routes its files by the project's own layout`() {
    val base = "/Users/x/res/app"
    val cmp = "$base/shared/src/commonMain/composeResources/values/strings.xml"
    assertEquals("the absolute path reproduces it", ChangeRoute.ANDROID_RESOURCE, routeForChange(cmp))
    assertEquals(ChangeRoute.COMPOSE_RESOURCE, routeForChange(projectRelativePath(cmp, base)!!))
  }

  @Test fun `a sibling project whose name extends this one's is not this project`() {
    assertNull(projectRelativePath("/Users/x/proj2/app/src/main/kotlin/A.kt", "/Users/x/proj"))
    assertEquals("/app/src/main/kotlin/A.kt", projectRelativePath("/Users/x/proj/app/src/main/kotlin/A.kt", "/Users/x/proj/"))
  }

  @Test fun `an agent's files are matched as the watcher sees them`() {
    assertEquals("/p/app/src/main/kotlin/A.kt", bridgeFileAbsolutePath("app/src/main/kotlin/A.kt", "/p"))
    assertEquals("/p/app/src/main/kotlin/A.kt", bridgeFileAbsolutePath("/p/app/./src/main/kotlin/A.kt", "/p"))
    // The VFS paths it is compared with use forward slashes on Windows too (#43).
    assertEquals("C:/p/app/A.kt", bridgeFileAbsolutePath("C:\\p\\app\\A.kt", null))
    assertEquals("/q/B.kt", bridgeFileAbsolutePath("/q/B.kt", "/p"))
  }

  @Test fun `the watcher reads every rule through the project-relative path`() {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    val relative = "plugin/src/main/kotlin/com/skydoves/compose/hotswan/watcher/FileChangeWatcher.kt"
    var src: String? = null
    while (dir != null && src == null) {
      src = java.io.File(dir, relative).takeIf { it.isFile }?.readText()
      dir = dir.parentFile
    }
    val watcher = checkNotNull(src) { "$relative not found" }
    assertTrue(watcher.contains("return isWatchableProjectSource(path, basePath)"))
    assertTrue(watcher.contains("return projectRelativePath(path, basePath) != null"))
    assertEquals("both route calls read the relative path", 2, Regex(Regex.escape("routeForChange(routedPath(path)")).findAll(watcher).count())
  }

  @Test fun `a simulator list simctl could not read is not a list of nothing`() {
    val logged = mutableListOf<String>()
    assertEquals(listOf("SIM-A"), iosBootedOrAssumeSelected(null, listOf("SIM-A"), logged::add))
    assertTrue(logged.single(), logged.single().contains("could not be read"))
    assertEquals(emptyList<String>(), iosBootedOrAssumeSelected(emptyList(), listOf("SIM-A")) { error("not logged: $it") })
  }
}
