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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [AppIdDetection]: the application ID from the APK's own `output-metadata.json`, which AGP writes whatever the build
 * script computes the ID from (#44: `applicationId = appId.get()` from a Gradle property).
 */
class AppIdDetectionTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun listing(module: File, variant: String, id: String) {
    File(module, "build/outputs/apk/$variant").apply { mkdirs() }.resolve("output-metadata.json").writeText(
      """{"version":3,"artifactType":{"type":"APK","kind":"Directory"},"applicationId":"$id","variantName":"$variant","elements":[]}""",
    )
  }

  @Test fun `a property-driven ID is read from the built APK's metadata`() {
    val module = tmp.newFolder("androidApp")
    module.resolve("build.gradle.kts").writeText("val appId = providers.gradleProperty(\"appId\")\nandroid { defaultConfig { applicationId = appId.get() } }")
    listing(module, "debug", "com.example.app")
    assertEquals("com.example.app", AppIdDetection.fromOutputMetadata(module, ""))
  }

  @Test fun `the selected variant wins, with its own suffix`() {
    val module = tmp.newFolder("app")
    listing(module, "debug", "com.example.app.debug")
    listing(module, "release", "com.example.app")
    assertEquals("com.example.app.debug", AppIdDetection.fromOutputMetadata(module, "debug"))
    assertEquals("com.example.app", AppIdDetection.fromOutputMetadata(module, "release"))
    assertNull("a variant never built is unknown, not another variant's ID", AppIdDetection.fromOutputMetadata(module, "staging"))
  }

  @Test fun `without a chosen variant only an unambiguous debug build counts`() {
    val flavored = tmp.newFolder("flavored")
    listing(flavored, "demoDebug", "com.example.demo")
    listing(flavored, "prodDebug", "com.example")
    assertNull("two flavors: ambiguous", AppIdDetection.fromOutputMetadata(flavored, ""))
    assertEquals("com.example.demo", AppIdDetection.fromOutputMetadata(flavored, "demoDebug"))

    val single = tmp.newFolder("single")
    listing(single, "release", "com.example")
    listing(single, "debug", "com.example.debug")
    File(single, "build/outputs/apk/androidTest/debug").apply { mkdirs() }.resolve("output-metadata.json")
      .writeText("""{"applicationId":"com.example.debug.test","variantName":"debug","elements":[]}""")
    assertEquals("com.example.debug", AppIdDetection.fromOutputMetadata(single, ""))
  }

  @Test fun `nothing built is unknown`() {
    assertNull(AppIdDetection.fromOutputMetadata(tmp.newFolder("app"), ""))
    assertNull(AppIdDetection.parse("""{"variantName":"debug","elements":[]}"""))
  }
}
