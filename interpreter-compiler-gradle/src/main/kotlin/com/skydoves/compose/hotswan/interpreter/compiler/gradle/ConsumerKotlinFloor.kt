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

/**
 * Consumer Kotlin-version floor: warns when a project's Kotlin is older than the oldest Kotlin HotSwan's compiler
 * plugin can link against.
 *
 * `:interpreter-compiler` takes `kotlin-compiler-embeddable` as `compileOnly` and is built against a newer Kotlin
 * than the oldest it supports, so a consumer links it against their own compiler. When theirs is too old, a
 * referenced symbol is absent and the build dies inside the IR phase naming only a raw JVM type, for example:
 *
 * ```
 * Caused by: java.lang.NoClassDefFoundError: org/jetbrains/kotlin/ir/expressions/impl/IrAnnotationImpl
 *   at ...interpreter.compiler.pre.IrAnnotationCompat.buildAnnotation(IrAnnotationCompat.kt:142)
 *   at ...interpreter.compiler.pre.CallSiteKeyInjector.wrapInKeyCall(CallSiteKeyInjector.kt:343)
 * ```
 *
 * No version, requirement or remedy, and HotSwan's name at the top of the stack. This guard puts both version
 * numbers and the fix on screen before the compiler runs.
 *
 * It warns instead of failing the build:
 * 1. A below-floor Kotlin only breaks compilations HotSwan instruments, and HotSwan is debug-only by default
 *    ([InterpreterExtension.debugOnly]), so `assembleRelease` on such a project builds and must keep building.
 * 2. The instrumented compile still fails on its own right afterwards; this only adds the explanation.
 * 3. A version judgement that cannot be fully verified must not block a build.
 *
 * It compares the Kotlin Gradle Plugin version in effect after dependency resolution (the compiler that actually
 * runs), not the version written in the version catalog. A skew between that compiler and some other compiler
 * plugin built against an older Kotlin can produce a similar-looking error unrelated to the consumer's Kotlin
 * version; the broken symbol is then in third-party bytecode and this guard correctly stays silent.
 */
internal object ConsumerKotlinFloor {

  /**
   * The oldest Kotlin HotSwan's compiler-plugin bytecode links against; the guard fires below it.
   *
   * Established by resolving every `org.jetbrains.kotlin.*` member reference in the shipped compiler-plugin
   * modules against real `kotlin-compiler-embeddable` jars (pinned by `:interpreter-compiler`'s
   * `ConsumerFloorLinkageTest` and `:interpreter-compiler-pre`'s `Kotlin23xConsumerAbiTest`): 2.3.20 and later
   * resolve every symbol, while 2.3.10 and 2.3.0 fail because of three Kotlin 2.3.20 changes:
   *
   *  1. the `IrDeclarationOrigin.Companion` getters were retyped from `IrDeclarationOriginImpl` to
   *     `IrDeclarationOrigin` (a JVM descriptor includes the return type, so neither side links against the
   *     other);
   *  2. the `IrAnnotation` / `IrAnnotationImpl` vocabulary did not exist before 2.3.20 (the symbol in the error
   *     above);
   *  3. `FirSimpleFunction` was renamed `FirNamedFunction`; no version has both names.
   *
   * The break is a cliff at 2.3.20, and supporting older versions would need fixes for three unrelated causes
   * (some references are emitted by type inference, with no source call to reroute), hence a guard rather than a
   * compatibility shim. Firing on 2.3.20, which links cleanly, would be a false positive.
   */
  internal const val MIN_LINKABLE_KOTLIN_VERSION: String = "2.3.20"

  /**
   * The Kotlin version the remedy points at: HotSwan's declared support floor (`kotlin-consumer-floor` in
   * `gradle/libs.versions.toml`), the version the release checks exercise. One patch above
   * [MIN_LINKABLE_KOTLIN_VERSION], so a below-floor user lands on a tested configuration, not merely a linkable one.
   *
   * This module cannot read the root build's version catalog, hence the duplicated literal (the same constraint
   * [InterpreterCompilerGradlePlugin.MIN_IOS_RUNTIME_KOTLIN_MAJOR] records for `hotswan-ios`). Keep it in sync with
   * the catalog.
   */
  internal const val RECOMMENDED_CONSUMER_KOTLIN_VERSION: String = "2.3.21"

  /** `Gradle` `extraProperties` key making the warning fire once per build, not once per module. */
  private const val WARNED_KEY: String = "com.skydoves.compose.hotswan.kotlinFloor.warned"

  /** [WARNED_KEY] for the newer-than-verified notice. */
  private const val NEWER_WARNED_KEY: String = "com.skydoves.compose.hotswan.kotlinCeiling.warned"

  /**
   * The newest Kotlin HotSwan has been verified with, `kotlin-consumer-ceiling` in the catalog (baked in at build
   * time). A newer Kotlin line usually links (the ceiling scan is about removed symbols), but Compose may emit a
   * shape HotSwan has not seen: Kotlin 2.5 renamed the hoisted lambda bodies, which left edits inside them stale
   * with no message until HotSwan followed.
   */
  internal const val NEWEST_VERIFIED_KOTLIN_VERSION: String = HotswanBuildConfig.NEWEST_VERIFIED_KOTLIN

  /**
   * Whether [kotlinVersion] is on a newer `major.minor` line than [NEWEST_VERIFIED_KOTLIN_VERSION]. A newer patch of
   * the verified line is not: Compose's output changes with the Kotlin line. `null` (silent) when unreadable, as in
   * [isBelowFloor]. Pure.
   */
  internal fun isNewerThanVerified(kotlinVersion: String): Boolean? {
    val detected = parse(kotlinVersion) ?: return null
    val verified = parse(NEWEST_VERIFIED_KOTLIN_VERSION) ?: return null
    if (detected[0] != verified[0]) return detected[0] > verified[0]
    return detected[1] > verified[1]
  }

  internal fun newerThanVerifiedMessage(detectedKotlinVersion: String): String =
    "hotswan: this build runs Kotlin $detectedKotlinVersion, newer than the newest Kotlin this HotSwan version " +
      "has been verified with ($NEWEST_VERIFIED_KOTLIN_VERSION). It may work, but a new Kotlin line can change " +
      "what Compose generates, and an edit could then not show up after a reload. If a reload looks wrong, " +
      "check for a newer HotSwan, or use Kotlin $NEWEST_VERIFIED_KOTLIN_VERSION, and report the Kotlin version."

  /**
   * Warns [project] once per build when [kotlinVersion] is on a newer line than [NEWEST_VERIFIED_KOTLIN_VERSION].
   * Silent for a `null` or unreadable version. Never throws. Returns whether this call warned.
   */
  internal fun warnIfNewerThanVerified(project: Project, kotlinVersion: String?): Boolean {
    val version = kotlinVersion ?: return false
    if (isNewerThanVerified(version) != true) return false
    if (!BuildScope.claimOnce(project, NEWER_WARNED_KEY)) return false
    project.logger.warn(newerThanVerifiedMessage(version))
    return true
  }

  /**
   * Whether [kotlinVersion] is older than [MIN_LINKABLE_KOTLIN_VERSION].
   *
   * Returns `null` for anything that cannot be read confidently, meaning stay silent: an unexpected version shape
   * must never produce a warning about a project that is probably fine, and must never throw, since this runs at
   * configuration time on every consumer build.
   *
   * All three numeric components are required. `"2.3"` is unknown rather than read as `2.3.0`: KGP always reports
   * three, so a two-component string means the format assumption is already wrong.
   *
   * A pre-release qualifier is dropped before comparing (`"2.3.20-Beta2"` reads as `2.3.20`, not below), matching
   * [InterpreterCompilerGradlePlugin.iosRuntimeVersionFor]. Pure.
   */
  internal fun isBelowFloor(kotlinVersion: String): Boolean? {
    val detected = parse(kotlinVersion) ?: return null
    val floor = parse(MIN_LINKABLE_KOTLIN_VERSION) ?: return null
    for (i in 0 until 3) {
      if (detected[i] != floor[i]) return detected[i] < floor[i]
    }
    return false
  }

  /**
   * `major.minor.patch` as three ints, or `null` when [version] is not exactly that shape. Any
   * qualifier (`-Beta2`, `-RC`, `-dev-1234`) is dropped first; a negative or non-numeric component
   * yields `null` so the caller stays silent.
   */
  private fun parse(version: String): IntArray? {
    val parts = version.trim().substringBefore('-').split('.')
    if (parts.size != 3) return null
    val out = IntArray(3)
    for (i in 0 until 3) {
      val n = parts[i].trim().toIntOrNull() ?: return null
      if (n < 0) return null
      out[i] = n
    }
    return out
  }

  /**
   * The message a below-floor consumer sees: the detected version, the required version, and the action that fixes
   * it, the three things the raw compiler error omits. Pure, and unit-tested.
   */
  internal fun belowFloorMessage(detectedKotlinVersion: String): String =
    "hotswan: this build runs Kotlin $detectedKotlinVersion, but Compose HotSwan requires Kotlin " +
      "$MIN_LINKABLE_KOTLIN_VERSION or newer. HotSwan's compiler plugin is compiled against a newer " +
      "Kotlin compiler API than $detectedKotlinVersion provides, so an instrumented module is about " +
      "to fail with an \"Internal compiler error\" naming a Kotlin compiler symbol " +
      "(IrGenerationExtensionException / NoSuchMethodError) that does not mention HotSwan at all — " +
      "that error is this version mismatch, not a bug in your code. " +
      "To fix it, move this project to Kotlin $RECOMMENDED_CONSUMER_KOTLIN_VERSION or newer (for " +
      "example `kotlin = \"$RECOMMENDED_CONSUMER_KOTLIN_VERSION\"` in gradle/libs.versions.toml); " +
      "or, to keep Kotlin $detectedKotlinVersion, remove the HotSwan plugin from this project. " +
      "Release builds are unaffected: HotSwan instruments debug variants only."

  /**
   * Warns [project] if [kotlinVersion] is readable and below the floor, at most once per build. Returns whether this
   * call emitted the warning.
   *
   * A `null` [kotlinVersion] (the Kotlin plugin is not applied, or asking threw) is treated like an unparseable one:
   * silent. Never throws.
   *
   * De-duplicated per build through [BuildScope.claimOnce]: a multi-module consumer applies this plugin to every
   * module, and repeated copies of a long message get scrolled past.
   */
  internal fun warnIfBelowFloor(project: Project, kotlinVersion: String?): Boolean {
    val version = kotlinVersion ?: return false
    if (isBelowFloor(version) != true) return false
    if (!BuildScope.claimOnce(project, WARNED_KEY)) return false
    project.logger.warn(belowFloorMessage(version))
    return true
  }
}
