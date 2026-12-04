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

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSet
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinTargetsContainer
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import org.jetbrains.kotlin.gradle.plugin.mpp.Framework
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import java.io.File

/**
 * Kotlin compiler-plugin support plugin for Compose HotSwan.
 *
 * Registers the `hotSwanCompiler { }` extension, applies the HotSwan compiler plugins to eligible
 * compilations, adds the matching runtime dependency, and wires the Android, JVM desktop and iOS
 * simulator hot-reload tasks. A module without the Compose Compiler plugin is skipped with a warning.
 */
internal class InterpreterCompilerGradlePlugin : KotlinCompilerPluginSupportPlugin {

  override fun apply(target: Project) {
    // Must be the first statement. When `:app`'s [propagateToSubprojects] applies this plugin by class and a
    // shared KMP module also applies it by id, the two can come from different build-script classloaders, so
    // `hasPlugin(InterpreterCompilerGradlePlugin::class.java)` cannot dedup them and the second
    // `extensions.create` would fail. See [claimApplyOnce].
    if (!claimApplyOnce(target)) return
    warnSettingsPluginVersionSkew(target, HotswanBuildConfig.VERSION)

    // The `hotSwanCompiler { }` extension. Each pass flag's convention is seeded from the matching
    // `-Photswan.<flag>` Gradle property; a per-module `.set(...)` overrides it.
    target.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java).also {
      @Suppress("DEPRECATION")
      it.strictManifestLint.convention(false)
      // Default on: instrumenting Compose code is the plugin's purpose. Opt out with
      // `hotSwanCompiler { dispatchRewriteEnabled.set(false) }` or `-Photswan.dispatchRewriteEnabled=false`.
      // Unlike the 3-state flags below, unset resolves to `true`.
      it.dispatchRewriteEnabled.convention(
        target.providers.gradleProperty("hotswan.dispatchRewriteEnabled")
          .map { v -> v.toBoolean() }
          .orElse(true),
      )
      // Literal-patch fast path, default on: literal-only edits are the most common kind, and the wrappers
      // are JIT-elidable when no patch is active. Opt out with `literalPatching.set(false)` or
      // `-Photswan.literalPatching=false`.
      it.literalPatching.convention(
        target.providers.gradleProperty("hotswan.literalPatching")
          .map { v -> v.toBoolean() }
          .orElse(true),
      )
      // `object` instrumentation, default on. Relies on HotReloadTask pushing only cross-module classes whose
      // fingerprint changed, so an unrelated edit does not re-run object initializers. Kill switches:
      // `-Photswan.instrumentObjects=false`, `hotSwanCompiler { instrumentObjects.set(false) }`, or a
      // per-class `exclude(...)` / `@HotPathArt`.
      it.instrumentObjects.convention(
        target.providers.gradleProperty("hotswan.instrumentObjects")
          .map { v -> v.toBoolean() }
          .orElse(true),
      )
      // Instrument debug variants only, default on. When on, the IR rewrite (`isApplicable`), the per-variant
      // tasks (`wireClassTransform`) and the runtime auto-add are gated to debuggable variants, so a `release`
      // build carries no HotSwan code. Beyond size, this keeps out the `HotSwanV2Initializer` startup provider,
      // whose `installInterpreterBaseline()` would `Class.forName` the R8-renamed `Composer` and crash at
      // launch. `-Photswan.debugOnly=false` instruments every variant.
      it.debugOnly.convention(
        target.providers.gradleProperty("hotswan.debugOnly")
          .map { v -> v.toBoolean() }
          .orElse(true),
      )
      // Instrument JVM desktop (Compose Desktop) `main` compilations in builds that run the app. Default on; opt
      // out with `hotSwanCompiler { desktopEnabled.set(false) }` or `-Photswan.desktopEnabled=false`. An input of
      // [instrumentsDesktop] only; Android gating (`debugOnly`) is unaffected.
      it.desktopEnabled.convention(
        target.providers.gradleProperty("hotswan.desktopEnabled")
          .map { v -> v.toBoolean() }
          .orElse(true),
      )
      // Promote serializable iOS simulator `remember` to `rememberSaveable` so state survives a reload.
      // Default on; opt out with `hotSwanCompiler { iosPromoteRemember.set(false) }` or
      // `-Photswan.iosPromoteRemember=false`. Governs only registerIosRememberPromotePass.
      it.iosPromoteRemember.convention(
        target.providers.gradleProperty("hotswan.iosPromoteRemember")
          .map { v -> v.toBoolean() }
          .orElse(true),
      )
      // Kotlin/Native funKey prologue injection. Default off; when off the injector never runs and no native
      // hook is wired. `-Photswan.injectM0Prologue=true` enables it without a build-file edit.
      it.injectM0Prologue.convention(
        target.providers.gradleProperty("hotswan.injectM0Prologue")
          .map { v -> v.toBoolean() }
          .orElse(false),
      )
      // Kotlin/Native reloadable-@Composable adapter. Default on for iOS simulator targets (see
      // [effectiveInjectM1Adapter]) and off elsewhere, including the iosArm64 device and macOS. The convention is
      // deliberately 3-state (no `.orElse(false)`): unset leaves `orNull == null` so the per-target resolver can
      // apply the simulator default, while an explicit `false` opts out on every target. `getOrElse(false)`
      // reads still resolve unset to `false`. Seeded from `-Photswan.injectReloadAdapter=true/false`.
      it.injectReloadAdapter.convention(
        target.providers.gradleProperty("hotswan.injectReloadAdapter")
          .map { v -> v.toBoolean() },
      )
      // Adapter for every eligible @Composable, without a marker. Default on for iOS simulator targets (paired
      // with injectReloadAdapter, see [effectiveReloadAdapterBlanket]) and off elsewhere. 3-state for the same
      // reason as injectReloadAdapter. Seeded from `-Photswan.reloadAdapterBlanket=true/false`.
      it.reloadAdapterBlanket.convention(
        target.providers.gradleProperty("hotswan.reloadAdapterBlanket")
          .map { v -> v.toBoolean() },
      )
      // Op-stream manifest emission. Default on for iOS simulator `main` compilations and off elsewhere (see
      // [effectiveEmitOpStreamManifest]); it only adds a build output and never changes emitted code. 3-state
      // like the flags above. Seeded from `-Photswan.emitOpStreamManifest=true/false`.
      it.emitOpStreamManifest.convention(
        target.providers.gradleProperty("hotswan.emitOpStreamManifest")
          .map { v -> v.toBoolean() },
      )
      // `preview { }` defaults, overridable per module. See InterpreterExtension.PreviewExtension.
      it.preview.outputDir.convention(".hotswan/preview-captures")
      it.preview.renderDelayMs.convention(2500L)
      it.preview.sdkModeEnabled.convention(false)
      it.preview.demoMode.convention(true)
    }
    // `withId` fires immediately if the Compose plugin is already applied, otherwise when it is applied.
    // The check inside `whenEvaluated` handles the case where it never is.
    var composeApplied = false
    target.plugins.withId(COMPOSE_PLUGIN_ID) {
      composeApplied = true
    }
    // `whenEvaluated`, not `afterEvaluate`: when [propagateToSubprojects] applies this plugin to a library
    // from `:app`'s own evaluation callback, the library has usually been evaluated already, and a late
    // `afterEvaluate` is ignored or throws depending on the Gradle version.
    target.whenEvaluated {
      // Runs before the `composeApplied` skip: a too-old Kotlin breaks the build regardless of Compose, and
      // the skip must not hide the message that explains it. Read here rather than in `apply()` because
      // `getKotlinPluginVersion()` needs the consumer's Kotlin plugin applied. Best-effort: a module without
      // the Kotlin plugin, or a KGP that moves this accessor, must stay silent rather than fail configuration.
      // See [ConsumerKotlinFloor] for why this warns instead of failing.
      val kotlinVersion = runCatching { target.getKotlinPluginVersion() }.getOrNull()
      ConsumerKotlinFloor.warnIfBelowFloor(target, kotlinVersion)
      ConsumerKotlinFloor.warnIfNewerThanVerified(target, kotlinVersion)
      if (!composeApplied) {
        // Skip with a warning rather than failing: a module without the Compose Compiler plugin has nothing
        // to hot-reload, and failing would break builds whose Compose setup lives in a convention plugin.
        // Matches the library skip in [propagateToSubprojects].
        target.logger.warn(
          "[HotSwan v2] Skipping ${target.path}: the Kotlin Compose Compiler Plugin " +
            "(`$COMPOSE_PLUGIN_ID`) is not applied to this module, so there is nothing " +
            "to hot-reload here — HotSwan no-ops on it (no dispatch rewrite, no " +
            "interpreter-runtime added). If you expected hot reload, apply " +
            "`id(\"$COMPOSE_PLUGIN_ID\")` in this module's plugins {} block, or — if you " +
            "use a convention plugin (e.g. `com.example.android.application`) — apply " +
            "Compose inside that convention plugin.",
        )
        return@whenEvaluated
      }
      // Auto-add :interpreter-runtime: rewritten method bodies call `Interpreter.dispatch(...)`, so the
      // runtime is a hard link-time requirement. Skipped when nothing needs it, or when the module already
      // declares the artifact on any configuration (for example `implementation(project(":interpreter-runtime"))`
      // or `debugImplementation(...)`), so the published GAV never shadows it.
      val extension = target.extensions.getByType(InterpreterExtension::class.java)
      // `literalPatching` alone also needs it: the literal-wrap pass references the `Interpreter` facade.
      val needsRuntime = extension.dispatchRewriteEnabled.get() || extension.literalPatching.getOrElse(false)
      // Module-shape gates for the runtime auto-adds below; every plugin the build script declares has been
      // applied by now, so `hasPlugin` is reliable. `:interpreter-runtime` is an AAR, so it only goes on an
      // Android module, never on a `kotlin("jvm")` Compose Desktop module.
      val isAndroidModule =
        target.plugins.hasPlugin(ANDROID_BASE_PLUGIN_ID) ||
          target.plugins.hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID)
      // Single-module Compose Desktop: a non-KMP `kotlin("jvm")` module uses plain `implementation`, not KMP's
      // per-source-set `jvmMainImplementation`.
      val isPlainKotlinJvm =
        target.plugins.hasPlugin(KOTLIN_JVM_PLUGIN_ID) &&
          !target.plugins.hasPlugin(KOTLIN_MULTIPLATFORM_PLUGIN_ID)
      // What this build decided for an AGP-KMP library, for the application module's task-graph checks:
      // recorded whether or not the runtime is added here (a module may declare it itself).
      if (needsRuntime && extension.debugOnly.get() && target.plugins.hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID)) {
        val instrumented = instrumentsBuildTypeAgnosticLibraries(target)
        // Its reload task exists only for an instrumented compilation: asked for anyway, Gradle answered "task not
        // found", or ran a desktop task whose name it abbreviates to (`hotReloadJvmMain`).
        if (!instrumented) {
          requestedPlainKmpLibraryReload(target.path, requestedTaskNames(target.gradle))?.let { requested ->
            throw GradleException(
              plainKmpLibraryReloadRefusal(target.path, requested, requestedTaskNames(target.gradle), profileableBuild(target)),
            )
          }
        }
        recordKmpLibrary(target, if (instrumented) KMP_LIBRARIES_INSTRUMENTED_KEY else KMP_LIBRARIES_PLAIN_KEY, target.path)
      }
      if (shouldAddAndroidRuntime(needsRuntime, isAndroidModule, alreadyHasInterpreterRuntime(target))) {
        // AGP-KMP modules (`com.android.kotlin.multiplatform.library`) have no top-level `implementation`
        // configuration, only per-source-set ones such as `androidMainImplementation`, so the configuration
        // is picked by probing a candidate list.
        val runtimeCoords = "$ARTIFACT_GROUP_ID:$ARTIFACT_ID_INTERPRETER_RUNTIME:$VERSION"
        // With `debugOnly` (default), the runtime and the `HotSwanV2Initializer` startup provider it ships
        // link into debug builds only. Plain Android modules expose `debugImplementation`; AGP-KMP modules use
        // `androidDebugImplementation`, or `androidMainImplementation` when only the build-type-agnostic one
        // exists.
        //
        // An AGP-KMP library is built once for every consumer variant, so its `androidMainImplementation` also
        // reaches the consumer's release build. It gets the runtime only when its `main` is instrumented, in a
        // build that asked for debug work only ([onlyDebugWorkRequested]); otherwise it is compiled plain. A
        // release carrying the runtime crashes on the first `Interpreter.dispatch`, because a non-debuggable
        // process refuses to start the runtime. Applying HotSwan only to the app module does not avoid this:
        // the app module propagates the plugin here.
        val debugOnly = extension.debugOnly.get()
        if (debugOnly && target.plugins.hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID) &&
          !instrumentsBuildTypeAgnosticLibraries(target)
        ) {
          target.logger.info(
            "[HotSwan v2] ${target.path} is compiled without HotSwan in this build: it is an Android KMP library, " +
              "whose classes every variant shares, and this build was not asked for debug work only.",
          )
        } else {
          val runtimeConfigCandidates = if (debugOnly) {
            listOf(
              "debugImplementation",
              "androidDebugImplementation",
              "androidMainImplementation",
            )
          } else {
            listOf("implementation", "androidMainImplementation")
          }
          val runtimeConfig = runtimeConfigCandidates
            .firstOrNull { target.configurations.findByName(it) != null }
          if (runtimeConfig != null) {
            target.dependencies.add(runtimeConfig, runtimeCoords)
          } else {
            target.logger.warn(
              "[HotSwan v2] could not auto-add `interpreter-runtime` to ${target.path} — none of " +
                "${runtimeConfigCandidates.joinToString(", ") { "`$it`" }} configurations exist. " +
                "Declare the dependency manually on the appropriate source set, or open an issue " +
                "with the module's plugin set so we can extend the gate.",
            )
          }
        }
      }
      // A KMP `jvm()` (Compose Desktop) target gets the pure-JVM `:interpreter-runtime-core` through
      // `jvmMainImplementation`: the Android AAR cannot apply there, and its transitive core dependency does
      // not reach a separate compilation. Independent of the AAR add above, so a module with both Android and
      // JVM targets gets each runtime on its own target. Skipped when the module already declares the core
      // artifact. Added in plain builds too (see [shouldAddJvmRuntime]); only the instrumentation follows
      // [instrumentsDesktop].
      val instrumentsDesktop = instrumentsDesktop(target)
      val hasJvmTarget = hasJvmTarget(target, isPlainKotlinJvm)
      if (!instrumentsDesktop && extension.desktopEnabled.get() && hasJvmTarget) {
        val plainRunWarning = desktopPlainRunWarning(target.displayName, requestedTaskNames(target.gradle))
        if (plainRunWarning != null) {
          target.logger.warn(plainRunWarning)
        } else {
          target.logger.info(
            "[HotSwan v2] ${target.displayName} compiles its JVM target without HotSwan in this build: HotSwan " +
              "instruments it only when every requested task runs the app (`run`, `jvmRun`, the IDE's Run), builds " +
              "its classes, or is a HotSwan task, and this build asked for ${requestedTaskNames(target.gradle)}.",
          )
        }
      }
      if (instrumentsDesktop && hasJvmTarget) refuseDesktopDistributionInTaskGraph(target)
      if (shouldAddJvmRuntime(
          needsRuntime,
          extension.desktopEnabled.get(),
          alreadyHasInterpreterRuntimeCore(target),
        )
      ) {
        val coreCoords = "$ARTIFACT_GROUP_ID:$ARTIFACT_ID_INTERPRETER_RUNTIME_CORE:$VERSION"
        val jvmCandidates = jvmRuntimeConfigCandidates(isPlainKotlinJvm)
        val jvmConfig = jvmCandidates.firstOrNull { target.configurations.findByName(it) != null }
        if (jvmConfig != null) {
          target.dependencies.add(jvmConfig, coreCoords)
        } else if (isPlainKotlinJvm) {
          // A plain Kotlin/JVM module is instrumented, so a missing runtime would only surface at run time as
          // a missing class. Warn instead of skipping silently.
          target.logger.warn(
            "[HotSwan v2] could not auto-add `interpreter-runtime-core` to ${target.path} — none of " +
              "${jvmCandidates.joinToString(", ") { "`$it`" }} configurations exist on this " +
              "Kotlin/JVM module. Declare it manually, or open an issue with the module's plugin " +
              "set so we can extend the gate.",
          )
        }
      }
      // iOS: auto-wire `:interpreter-runtime-ios` onto the module's iOS targets so the root-wrap pass's
      // callee-swap target (`HotSwanReloadableRoot` / `hotSwanComposeUIViewController`), the savers the
      // promote pass emits, and the `HotSwanReloadContainer` factory the Swift host embeds all resolve.
      //
      // `api`, not `implementation`: the Swift host calls
      // `HotSwanReloadContainerKt.hotSwanReloadContainerViewController(...)`, so the container must be
      // `export`ed into the framework's ObjC header, and KGP requires an exported dependency to be `api`.
      //
      // Skipped when the module already declares it; a module without iOS targets is unaffected.
      if (needsRuntime && !alreadyHasInterpreterRuntimeIos(target)) {
        // The `api` dependency and the framework `export` are applied by one function under one predicate so
        // they cannot diverge. See [registerIosRuntimeAutoWire] for why this is not `iosMainApi`, and
        // [iosRuntimeVersionFor] for why the version is not a constant.
        registerIosRuntimeAutoWire(target)
      }
      // Adds :interpreter-compiler-pre and orders the compiler plugins `pre > Compose > main`.
      //
      // The pre-pass wraps every `@Composable` call site in `key(stableKey) { call() }` before Compose lowers
      // it, giving each call a compile-time-stable group key for `invalidateGroupsWithKey` (Compose 1.9+ no
      // longer emits `@FunctionKeyMeta` on every `@Composable`). The main plugin runs after Compose so its
      // `Interpreter.dispatch(...)` stubs target the lowered IR.
      //
      // `-Xcompiler-plugin-order` takes one edge per flag, hence two flags. Gated on `needsRuntime`: when both
      // features are off, not loading the pre-plugin is cheaper than loading it disabled.
      if (needsRuntime) {
        val prePluginDep = target.dependencies.create(
          "$ARTIFACT_GROUP_ID:$ARTIFACT_ID_INTERPRETER_COMPILER_PRE:$VERSION",
        )
        // Add the pre-plugin only to plugin-classpath configurations that also carry the main
        // `interpreter-compiler` plugin, i.e. exactly the compilations `isApplicable` instruments.
        // `withDependencies` runs at resolve time, after KGP's own wiring, so the two always travel together
        // without parsing platform names or using internal KGP API.
        //
        // This matters on Kotlin/Native: the key-wrapped IR trips the K/N backend body lowering
        // (`NoSuchElementException: List is empty`, e.g. a `CompositionLocalProvider` with a custom
        // `@Composable` `provides` element) at framework link time, and hot reload does not use it there.
        target.configurations
          .matching { it.name.startsWith("kotlin") && it.name.contains("CompilerPluginClasspath") }
          .configureEach { config ->
            config.withDependencies { deps ->
              if (dependenciesContainMainInterpreterPlugin(deps)) deps.add(prePluginDep)
            }
          }

        target.tasks
          .withType(org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask::class.java)
          .configureEach { task ->
            // kapt's stub task mirrors its compile task: KGP clears its `freeCompilerArgs` (`value(null)`) and
            // sets the compile task's as the convention, which carries these flags. An `addAll` after that clear
            // leaves the property with no value, and Gradle fails the build ("doesn't have a configured value").
            // `-Dhotswan.test.kaptStubFlags=true` adds them anyway: a test-only A/B switch (#38).
            if (task is org.jetbrains.kotlin.gradle.tasks.KaptGenerateStubs &&
              System.getProperty("hotswan.test.kaptStubFlags") != "true"
            ) {
              return@configureEach
            }
            task.compilerOptions.freeCompilerArgs.addAll(
              "-Xcompiler-plugin-order=$PRE_COMPILER_PLUGIN_ID>$COMPOSE_COMPILER_PLUGIN_INTERNAL_ID",
              "-Xcompiler-plugin-order=$COMPOSE_COMPILER_PLUGIN_INTERNAL_ID>$COMPILER_PLUGIN_ID",
            )
          }
      }
    }
    // AGP class transform and `_INTERP` asset packaging, registered only when AGP is present.
    //
    // `com.android.base` is applied by `com.android.application` and `com.android.library` but not by
    // `com.android.kotlin.multiplatform.library`, so AGP-KMP modules need their own callback. Without it their
    // `_INTERP` siblings never reach the AAR's `assets/hotswan-v2/classes/`, the app's
    // `installInterpreterBaseline()` registers none of their classes, and the first dispatch into them crashes
    // with `class '...' not registered`. [WireGuard] keeps the wiring single even if both ids ever apply.
    //
    // The AGP-typed code lives in [AndroidVariantWiring], not on this class: Gradle decorates a plugin via
    // `Class.getDeclaredMethods()`, which resolves every declared method signature (lambdas included), so an
    // AGP type here would fail plugin creation on a pure-KMP consumer without AGP on the buildscript
    // classpath. Referencing it only inside these `withId` callbacks keeps it unloaded until AGP is present.
    val wireOnce = WireGuard()
    target.plugins.withId(ANDROID_BASE_PLUGIN_ID) {
      if (wireOnce.fire()) {
        AndroidVariantWiring.wireClassTransform(target)
        AndroidVariantWiring.floorMinSdkForInstrumentedVariants(target)
      }
    }
    target.plugins.withId(ANDROID_KMP_LIBRARY_PLUGIN_ID) {
      if (wireOnce.fire()) {
        AndroidVariantWiring.wireClassTransform(target)
        AndroidVariantWiring.floorMinSdkForInstrumentedVariants(target)
      }
    }
    // On the app module, propagate to every library subproject that applies Compose, so the consumer declares
    // HotSwan in one place. Instrumenting `:app` itself is safe because `HotSwanV2Initializer` runs from
    // `androidx.startup` before `Application.onCreate`, so a rewritten `Activity.onCreate` never dispatches
    // into an uninitialised runtime. See [propagateToSubprojects].
    target.plugins.withId(ANDROID_APPLICATION_PLUGIN_ID) {
      propagateToSubprojects(target)
      registerCapturePreviewsTask(target)
    }
    // The same propagation for the iOS entry-point module, which no `com.android.application` callback can
    // reach. Deferred to `whenEvaluated` because the signal is a framework binary declared in the consumer's
    // `kotlin { }` block ([ownsIosFrameworkBinary]). Android application modules are skipped here so a project
    // with both shapes propagates once (propagation is idempotent anyway). A shape that cannot be served gets
    // a warning ([warnIosEntryModuleWithoutPropagation]) instead of instrumenting one module silently.
    target.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      target.whenEvaluated {
        if (plugins.hasPlugin(ANDROID_APPLICATION_PLUGIN_ID)) return@whenEvaluated
        if (ownsIosFrameworkBinary(this)) {
          propagateToSubprojects(this)
        } else {
          warnIosEntryModuleWithoutPropagation(this)
        }
      }
    }
    // iOS simulator `remember` to `rememberSaveable` promotion. Runs on every iOS simulator `main` compile, not
    // only reload builds, so the positional save key matches across a warm restart.
    // See [registerIosRememberPromotePass].
    registerIosRememberPromotePass(target)
    // Cross-module exit-registry aggregation (iOS simulator): passes the dependency projects' registrar names
    // to the entry module's `main` compile, so `HotSwanExitRegistry` knows cross-module exit targets before
    // the first op-stream. See [registerIosCrossModuleExitAggregation].
    registerIosCrossModuleExitAggregation(target)
    // Kotlin/Native hot-reload passes (funKey prologue, reloadable adapter, literal wrap) on native `main`
    // compilations; the adapter passes default on for iOS simulator targets. See [registerM0ProloguePass].
    registerM0ProloguePass(target)
    // iOS simulator warm-restart reload leg. Gated on `-PhotswanIosBaseName`; a normal build returns before
    // touching any Kotlin/Native DSL type. See [registerIosSimulatorReloadLeg].
    registerIosSimulatorReloadLeg(target)
    // iOS simulator dynamic-cache topology, on unless `-PhotswanIosDynamicCache=false`. See
    // [registerIosDynamicCacheLeg].
    registerIosDynamicCacheLeg(target)
    // iOS simulator link-free fast reload leg. Always registered: it links nothing, so a constant buildId keeps
    // the configuration cache reusable. Adds only `hotswanReload<Target>Fast`. See [registerIosFastReloadLeg].
    registerIosFastReloadLeg(target)
    // Feeds both reload legs the dependency projects' `op-stream-manifest.json`, so the fast leg's gate and the
    // socket push can see composables declared in a dependency module. Must run after both legs are registered
    // because it configures their tasks. See [registerIosCrossModuleOpStreamManifests].
    registerIosCrossModuleOpStreamManifests(target)
    // Records what each Xcode simulator build links, so a relaunch can re-seed the instant-reload baseline from
    // the installed build instead of paying a full reload. See [registerIosXcodeBuildManifestCapture].
    registerIosXcodeBuildManifestCapture(target)
    super.apply(target)
  }

  /**
   * Promotes serializable iOS simulator `remember { }` to `rememberSaveable { }` so state survives a
   * warm-restart reload without app changes; non-serializable state stays plain `remember`.
   *
   * Attaches `:interpreter-compiler-pre` to each iOS simulator target's `main` plugin classpath in
   * promote-only mode (`promoteRememberSaveable=true`, `enabled=false`, because the key-wrap pass trips the
   * K/N backend), ordered before Compose so the `remember` call still exists to rewrite.
   *
   * Not part of [registerIosSimulatorReloadLeg]: a value saved by the running framework is restored by the
   * next one only if both compiles emitted the same positional key, so the ordinary baseline compile must run
   * the pass too. This is a source-level promotion, not dispatch instrumentation, and only the iOS simulator
   * `main` compilation sees the flag.
   */
  private fun registerIosRememberPromotePass(project: Project) {
    // Only a Kotlin Multiplatform consumer supplies the native DSL types iterated below.
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return@withId
      val prePluginDep = project.dependencies.create(
        "$ARTIFACT_GROUP_ID:$ARTIFACT_ID_INTERPRETER_COMPILER_PRE:$VERSION",
      )
      targets.configureEach { target ->
        // iOS simulator native targets only (never the iosArm64 device).
        if (!isIosSimulatorReloadTarget(target.platformType, target.name)) return@configureEach
        val nativeTarget = target as? KotlinNativeTarget ?: return@configureEach
        val targetCap = target.name.replaceFirstChar { it.uppercase() }

        // (1) Attach the pre-plugin jar to this target's `main` compiler-plugin classpath only (never its test
        //     compilation). `withDependencies` is the lazy, configuration-cache-safe add.
        //
        //     The jar and the compiler args (2) are gated lazily so a later
        //     `hotSwanCompiler { iosPromoteRemember.set(false) }` is honoured. The jar must never be attached
        //     without `enabled=false`: the pre-plugin's key-wrap pass defaults on and crashes the K/N backend.
        //     The jar has two reasons to be attached (the promote pass and the manifest pass), so each reason
        //     carries its own args ([opStreamManifestCompilerArgsIfEnabled]) and the jar is detached only when
        //     both are off ([prePluginJarRequestedForIosSim]).
        project.configurations
          .matching { cfg ->
            cfg.name.startsWith(KOTLIN_COMPILER_PLUGIN_CLASSPATH_PREFIX) &&
              cfg.name.contains(targetCap) &&
              cfg.name.endsWith("Main")
          }
          .configureEach { cfg ->
            // Attached when the promote pass or the op-stream manifest pass is on. Both default on for this
            // compile, so opting out of promotion alone keeps the jar for the manifest args; both explicitly
            // off attaches nothing.
            cfg.withDependencies {
              if (prePluginJarRequestedForIosSim(project)) {
                it.add(prePluginDep)
              }
            }
          }

        // (2) Promote on, key-wrap off, ordered before Compose lowering. The op-stream manifest pass rides the
        //     same compile ([effectiveEmitOpStreamManifest]); its args are appended separately.
        nativeTarget.compilations.matching { it.name == "main" }.configureEach { compilation ->
          compilation.compileTaskProvider.configure { task ->
            val freeArgs = (task as? org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
              ?.compilerOptions?.freeCompilerArgs ?: return@configure
            val manifestEnabled = effectiveEmitOpStreamManifest(project, isIosSim = true)
            // Both arg lists carry `pre:enabled=false` because either may attach the jar alone, and kotlinc
            // rejects a repeated plugin option ("Multiple values are not allowed for plugin option"), so the
            // combined list is de-duplicated here rather than in either builder.
            freeArgs.addAll(iosSimPreCompilerArgs(project, manifestEnabled))
            // The pre-plugin writes `op-stream-manifest.json` as a side effect; declaring it as an output keeps
            // it in the compile's build-cache entry. See [declareHotswanSideEffectOutputs].
            declareHotswanSideEffectOutputs(project, task, opStreamManifestOutputs(manifestEnabled))
          }
        }
      }
    }
  }

  /**
   * Declares the manifests the compiler plugins write under `build/generated/hotswan-v2/` as outputs of the compile
   * task, so a build-cache hit restores them with the klib and deleting one makes the compile out of date. Undeclared
   * files vanish on a cache hit, and `upToDateWhen`, `doLast` or `cacheIf { false }` cannot fix that.
   *
   * Each file gets its own named property, never the directory (`HotReloadIosTask` promotes `op-stream-baseline.json`
   * into it). A declared file that was never written is recorded absent, so a restore removes a stale leftover. Only
   * one iOS simulator target is served ([IOS_SIMULATOR_TARGET_NAMES]), so no two compile tasks write these
   * per-project paths in one build.
   */
  private fun declareHotswanSideEffectOutputs(
    project: Project,
    task: org.gradle.api.Task,
    outputs: List<Pair<String, String>>,
  ) {
    for ((propertyName, relativePath) in outputs) {
      task.outputs.file(project.layout.buildDirectory.file(relativePath))
        .withPropertyName(propertyName)
        .optional()
    }
  }

  /**
   * Declares `literal-keys/<scope>` as [task]'s output. The shared `literal-keys/` directory cannot be an
   * output (every compile of the module writes it, so outputs would overlap and caching would turn off), but
   * each compile's own scope can, so a cache hit restores it.
   */
  private fun declareLiteralKeysScope(project: Project, task: org.gradle.api.Task, scope: String) {
    val (propertyName, relativePath) = literalKeysScopeOutput(scope)
    task.outputs.dir(project.layout.buildDirectory.dir(relativePath))
      .withPropertyName(propertyName)
      .optional()
  }

  /**
   * Passes the dependency projects' `@HotSwanExitRegistrarFn` registrar names (each written to
   * `<dep>/build/generated/hotswan-v2/exit-registrars.json`) to the entry module's iOS simulator `main` compile through
   * the pre-plugin's `crossModuleExitRegistrars` option. The entry-root wrap pass (`injectIosReloadableRoot`) calls
   * each at the swapped entry, so `HotSwanExitRegistry` knows exit targets in dependency modules before the first
   * op-stream.
   *
   * The files arrive as artifacts the dependency modules publish ([iosDependencyManifests]), never through another
   * project's model; a [CrossModuleExitRegistrarAggregationSource] reads them at execution, after the dependency
   * compiles ran. Gated on [iosPromoteRememberEnabled], like the wrap pass it feeds.
   */
  private fun registerIosCrossModuleExitAggregation(project: Project) {
    // Only a Kotlin Multiplatform consumer supplies the native DSL types iterated below.
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      // Runs in `whenEvaluated`, after the consumer declared its source-set project dependencies. Enumerating in
      // `targets.configureEach` (as the promote pass does) would miss dependencies declared later in `kotlin { }`.
      project.whenEvaluated {
        if (!iosPromoteRememberEnabled(project)) return@whenEvaluated
        val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
          ?.targets ?: return@whenEvaluated
        // The dependency modules' registrar lists, resolved from this module's iOS compile classpath when the
        // compile reads its arguments. None (a single-module app) yields no option, as before.
        val manifestFiles = iosDependencyManifests(project, EXIT_REGISTRARS_MANIFEST_RELATIVE_PATH) ?: return@whenEvaluated
        // A `ValueSource`, not `project.provider { }`: the configuration cache stores a plain provider as a
        // fixed value computed at store time, before any dependency compile has written its json, so a clean
        // build would bake in zero registrars and only the next build would pick them up. A `ValueSource` is
        // stored as its class plus parameters and runs when the entry compile fingerprints its
        // `freeCompilerArgs`, after the dependency compiles; it is never a configuration input. Yields the
        // `-P plugin:<pre>:crossModuleExitRegistrars=<csv>` tokens, or an empty list.
        val crossModuleArgs: Provider<List<String>> =
          project.providers.of(CrossModuleExitRegistrarAggregationSource::class.java) { spec ->
            spec.parameters.manifestFiles.from(manifestFiles)
          }
        targets.forEach { target ->
          if (!isIosSimulatorReloadTarget(target.platformType, target.name)) return@forEach
          val nativeTarget = target as? KotlinNativeTarget ?: return@forEach
          nativeTarget.compilations.matching { it.name == "main" }.configureEach { compilation ->
            compilation.compileTaskProvider.configure { task ->
              (task as? org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
                ?.compilerOptions?.freeCompilerArgs?.addAll(crossModuleArgs)
            }
          }
        }
      }
    }
  }

  /**
   * The manifests named by [relativePath] (its file name) that this module's iOS simulator dependencies published
   * ([CrossModuleArtifacts.publishIosManifests]), resolved from each simulator target's `main` compile classpath: the
   * exact, transitive module set the compile itself sees, whatever order Gradle configured the modules in. `null`
   * without such a target.
   */
  private fun iosDependencyManifests(project: Project, relativePath: String): FileCollection? {
    val name = relativePath.substringAfterLast('/')
    val classpaths = iosSimulatorMainCompilations(project).mapNotNull { compilation ->
      project.configurations.findByName(compilation.compileDependencyConfigurationName)
    }
    if (classpaths.isEmpty()) return null
    return project.files(classpaths.map { CrossModuleArtifacts.iosManifestsOnClasspath(project, it) }).filter { it.name == name }
  }

  /** The `main` compilations of [project]'s iOS simulator reload targets. Call after the `kotlin { }` block ran. */
  private fun iosSimulatorMainCompilations(project: Project): List<KotlinCompilation<*>> {
    val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
      ?.targets ?: return emptyList()
    return targets.mapNotNull { target ->
      if (!isIosSimulatorReloadTarget(target.platformType, target.name)) return@mapNotNull null
      (target as? KotlinNativeTarget)?.compilations?.findByName("main")
    }
  }

  /**
   * Feeds every [HotReloadIosTask] of this project (`hotswanReload<Target>` and `hotswanReload<Target>Fast`) the
   * `op-stream-manifest.json` of each transitive dependency project module, alongside its own. Without them an edit to
   * a composable in a dependency module is invisible to the fast-reload gate, which then allows the reload vacuously
   * and pushes only the entry module's op-streams: a reported success with an unchanged screen.
   *
   * Each module publishes its manifests as artifacts and the reload tasks read them from the `main` compile
   * classpath's resolved graph ([iosDependencyManifests]): every transitive dependency, whichever order Gradle
   * configured the modules in, without reading another project's model. The previous configuration-time walk over
   * other projects' configurations could not expand through a module not yet evaluated, and a missed module fails
   * open; [HotReloadIosTask.resolvedCompileGraphs] and [HotReloadIosTask.manifestByProjectPath] existed to repair
   * that and are no longer wired. The reload tasks depend on the module's `main` compile, which depends on every
   * dependency compile through the klibs.
   */
  private fun registerIosCrossModuleOpStreamManifests(project: Project) {
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      project.whenEvaluated {
        // Producer: what this module's simulator compiles write, for whichever module embeds it.
        iosSimulatorMainCompilations(project).forEach { compilation ->
          CrossModuleArtifacts.publishIosManifests(
            project = project,
            targetName = compilation.target.name,
            compileTask = compilation.compileTaskProvider,
            manifests = listOf(
              project.layout.buildDirectory.file(OP_STREAM_MANIFEST_RELATIVE_PATH),
              project.layout.buildDirectory.file(EXIT_REGISTRARS_MANIFEST_RELATIVE_PATH),
            ),
          )
        }
        // Consumer: the dependency modules' manifests, for this module's reload tasks.
        val manifestFiles = iosDependencyManifests(project, OP_STREAM_MANIFEST_RELATIVE_PATH) ?: return@whenEvaluated
        project.tasks.withType(HotReloadIosTask::class.java).configureEach { task ->
          task.dependencyManifestFiles.from(manifestFiles)
        }
      }
    }
  }

  /**
   * Keeps the manifests each Xcode simulator build links ([HotSwanIosXcodeBuildCaptureTask]), so a relaunch can
   * re-seed the instant-reload baseline from the installed build ([iosXcodeBuildCapture], the seed's fourth
   * candidate) instead of paying a full reload, which would also re-arm the latch.
   *
   * Hooked on `embedAndSignAppleFrameworkForXcode`, the one task every Xcode build runs, not on the framework
   * link: the IDE's link pre-warm runs the link after the install, so a capture there would describe a build
   * nobody installed. Registered as a finalizer because KGP skips the embed for a static framework and a skipped
   * task runs no action (see the task's KDoc). Registered twice like the packaging hook; `finalizedBy` is a set,
   * so the task is added once.
   */
  private fun registerIosXcodeBuildManifestCapture(project: Project) {
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      project.whenEvaluated {
        // The own manifest first, then the dependency modules' published ones; read as files when the capture runs.
        val own = project.layout.buildDirectory.file(OP_STREAM_MANIFEST_RELATIVE_PATH)
        val dependencies = iosDependencyManifests(project, OP_STREAM_MANIFEST_RELATIVE_PATH)
        val captureTask = project.tasks.register(
          IOS_XCODE_BUILD_CAPTURE_TASK_NAME,
          HotSwanIosXcodeBuildCaptureTask::class.java,
        ) { task ->
          task.manifestFiles.from(own)
          dependencies?.let { task.manifestFiles.from(it) }
        }
        val hook: (org.gradle.api.Task) -> Unit = { embed -> embed.finalizedBy(captureTask) }
        project.tasks.matching { it.name == XCODE_EMBED_AND_SIGN_TASK_NAME }.configureEach(hook)
        if (XCODE_EMBED_AND_SIGN_TASK_NAME in project.tasks.names) {
          project.tasks.named(XCODE_EMBED_AND_SIGN_TASK_NAME).configure(hook)
        }
      }
    }
  }

  /**
   * Kotlin/Native hot-reload passes: attaches the main `interpreter-compiler` plugin to every native target's `main`
   * plugin classpath, ordered after Compose lowering, so [RegistryPrologueInjector]'s
   * `HotSwanRegistry.consult(<funKey>, arrayOf(<params>))` divert lands before `$composer.startRestartGroup(K)`. The
   * same hook drives the reloadable-adapter, blanket and literal passes. It adds the jar itself because KGP only calls
   * [applyToCompilation] where [isApplicable] is `true`, which native never is. The jar is attached only when some
   * pass is requested ([mainPluginJarRequestedForNative]); flags are read lazily so a later opt-in or opt-out is
   * honoured.
   */
  private fun registerM0ProloguePass(project: Project) {
    // Only a Kotlin Multiplatform consumer supplies the native DSL types iterated below.
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return@withId
      val mainPluginDep = project.dependencies.create(
        "$ARTIFACT_GROUP_ID:$ARTIFACT_ID_INTERPRETER_COMPILER:$VERSION",
      )
      targets.configureEach { target ->
        // Every native target (macosArm64, iosSimulatorArm64, ...); never android/jvm/js/wasm/common.
        if (target.platformType != KotlinPlatformType.native) return@configureEach
        val nativeTarget = target as? KotlinNativeTarget ?: return@configureEach
        val targetCap = target.name.replaceFirstChar { it.uppercase() }
        // The reloadable-adapter and blanket passes default on for iOS simulator targets, which are dev-only by
        // nature. Every other native target (the iosArm64 device, macos*, linux*, ...) defaults off:
        // [effectiveInjectM1Adapter] / [effectiveReloadAdapterBlanket] delegate to [injectReloadAdapterEnabled] /
        // [reloadAdapterBlanketEnabled] there. An explicit `.set(false)` / `-Photswan.injectReloadAdapter=false`
        // still wins, even on the simulator (pinned by [IosOptOutNotInertTest]). The prologue default is
        // unchanged; the adapter path does not require it.
        val isIosSim = isIosSimulatorTarget(target)

        // Release build type gate. Kotlin/Native links a target's debug and release frameworks from the one
        // shared `main` klib this hook instruments, so the passes cannot be withheld from a release link the way
        // Android withholds them from a non-debuggable variant. Instead, warn once per project when an
        // instrumented release framework link is actually scheduled ([shouldWarnForScheduledReleaseIosLink];
        // merely configuring the release binary, as the standard KMP template does, never warns), or fail at
        // configuration time under `-Photswan.failOnReleaseIosInstrumentation=true`
        // ([shouldFailReleaseIosInstrumentationAtConfiguration]). See [shouldExportIosRuntimeForBinary].
        if (isIosSim) registerReleaseIosInstrumentationGate(project, nativeTarget)

        // (1) Attach the main plugin jar to this target's `main` compiler-plugin classpath only (never test),
        //     gated lazily on the effective resolvers so a consumer opt-out evaluated after `apply` is honoured.
        //     When nothing is requested, nothing is added.
        project.configurations
          .matching { cfg ->
            cfg.name.startsWith(KOTLIN_COMPILER_PLUGIN_CLASSPATH_PREFIX) &&
              cfg.name.contains(targetCap) &&
              cfg.name.endsWith("Main")
          }
          .configureEach { cfg ->
            cfg.withDependencies {
              if (mainPluginJarRequestedForNative(project, isIosSim)) {
                it.add(mainPluginDep)
              }
            }
          }

        // (2) The prologue / adapter / blanket passes run after Compose lowering on this target's `main` compile,
        //     sharing the plugin jar and the plugin-order edge. The adapter flags use the per-target effective
        //     resolvers.
        //
        // The delta derivation compares the sources on disk against the fingerprints in
        // `op-stream-manifest.json`, which this compile rewrites, so a witness task copies the manifest first and
        // Gradle's task ordering guarantees it ([HotSwanIosDeltaWitnessTask]). Registered only where the
        // derivation runs.
        val deltaWitness = if (iosDeltaAutoDerivationEnabled(project, isIosSim, nativeTarget.name)) {
          project.tasks.register(
            "hotswanIosDeltaWitness$targetCap",
            HotSwanIosDeltaWitnessTask::class.java,
          ) { witness ->
            witness.manifestFile.set(
              project.layout.buildDirectory.file(OP_STREAM_MANIFEST_RELATIVE_PATH),
            )
            witness.witnessFile.set(
              project.layout.buildDirectory.file(
                OP_STREAM_MANIFEST_RELATIVE_PATH + DELTA_WITNESS_SUFFIX,
              ),
            )
            // Never up to date: every run must take a fresh copy.
            witness.outputs.upToDateWhen { false }
          }
        } else {
          null
        }

        nativeTarget.compilations.matching { it.name == "main" }.configureEach { compilation ->
          compilation.compileTaskProvider.configure { task ->
            deltaWitness?.let { task.dependsOn(it) }
            // The argv a resident one-file compile replays, recorded by the compile that just ran. Written after
            // the compile and never one of its inputs.
            if (isIosSim) {
              val residentArgv = project.layout.buildDirectory.file(IosResidentArgv.RELATIVE_PATH)
              task.doLast("hotswan: record the resident argv") { executed ->
                IosResidentArgv.write(executed, residentArgv.get().asFile) { executed.logger.info(it) }
              }
            }
            // A cache hit runs no action, the `doLast` above included, so undeclared these files would belong to
            // another compile while the klib beside them is restored. The resident compile reads them as that klib's.
            declareHotswanSideEffectOutputs(
              project,
              task,
              residentSideEffectOutputs(isIosSim, promoteFileLocalRefs = effectivePromoteFileLocalRefs(project, isIosSim)),
            )
            // The literal keys this compile writes under its own scope are restored with a cache hit of it.
            val literalKeysScope = task.name.takeIf { effectiveLiteralPatchingForNative(project, isIosSim) && literalKeysScopedOf(project) }
            literalKeysScope?.let { declareLiteralKeysScope(project, task, it) }
            (task as? org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
              ?.compilerOptions?.freeCompilerArgs
              ?.addAll(
                nativeHotReloadCompilerArgs(
                  m0PrologueEnabled = injectM0PrologueEnabled(project),
                  m1AdapterEnabled = effectiveInjectM1Adapter(project, isIosSim),
                  reloadAdapterBlanketEnabled = effectiveReloadAdapterBlanket(project, isIosSim),
                  literalPatchingEnabled = effectiveLiteralPatchingForNative(project, isIosSim),
                  deltaInstallDecls = effectiveDeltaInstallDecls(project, isIosSim),
                  promoteFileLocalRefs = effectivePromoteFileLocalRefs(project, isIosSim),
                  deltaLiteralOverlayDrop = effectiveDeltaLiteralOverlayDrop(project, isIosSim),
                  memoEveryCapture = iosMemoSlotsEnabled(project) && iosMemoEveryCaptureEnabled(project),
                  literalKeysScope = literalKeysScope,
                ),
              )
            // Automatic `deltaInstallDecls`. The call above is the manual path (`-PhotswanIosDeltaDecls`, read
            // eagerly); this one is the automatic path. They are mutually exclusive: [iosDeltaAutoDeclsProvider]
            // answers empty whenever the property is set, so the option never appears twice.
            //
            // A separate, lazy `addAll` on purpose: a `providers.gradleProperty` read during configuration
            // invalidates the configuration cache whenever its value changes, while a `ValueSource` used only as a
            // task input is obtained at execution time. The derived value still reaches this compile's `@Input`
            // args, so a save that moves the set recompiles this module, and an untouched module derives the empty
            // list and stays up to date.
            (task as? org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
              ?.compilerOptions?.freeCompilerArgs
              ?.addAll(
                iosDeltaAutoDeclsProvider(
                  project,
                  project.providers.gradleProperty(PROP_IOS_DELTA_DECLS),
                  autoDerivationEnabled = iosDeltaDeclsEnabled(project, isIosSim, target.name),
                ).map { IosDeltaEntry.installDeclsOption(COMPILER_PLUGIN_ID, it) },
              )
            // Declarations the installed image cannot supply. A delta references the promoted file-locals its
            // copied bodies name, assuming the installed image exports them; for a declaration the edit added it
            // does not, and `dlopen` fails with `symbol not found in flat namespace`.
            //
            // A third lazy `addAll` rather than a branch of the one above: both sets come from the same evidence
            // but answer different questions, neither is a subset of the other, and either may be empty alone. An
            // empty set adds no option. Not suppressed by the manual `-PhotswanIosDeltaDecls`: naming what to
            // install says nothing about what the device already has, and being wrong there is a failed load.
            (task as? org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
              ?.compilerOptions?.freeCompilerArgs
              ?.addAll(
                iosDeltaAbsentDeclsProvider(
                  project,
                  autoDerivationEnabled = iosDeltaDeclsEnabled(project, isIosSim, target.name),
                ).map { IosDeltaEntry.absentDeclsOption(COMPILER_PLUGIN_ID, it) },
              )
            // The adapter/blanket passes write `exit-registrars.json` and `op-stream-adapter-subjects.json` as side
            // effects; they are declared as outputs under the same effective flags as the args above so a cache
            // hit restores them. See [declareHotswanSideEffectOutputs].
            declareHotswanSideEffectOutputs(
              project,
              task,
              m1SideEffectOutputs(
                m1AdapterEnabled = effectiveInjectM1Adapter(project, isIosSim),
                reloadAdapterBlanketEnabled = effectiveReloadAdapterBlanket(project, isIosSim),
              ),
            )
          }
        }
      }
    }
  }

  /**
   * Reports when an iOS simulator target's release framework links the HotSwan-instrumented shared `main` compilation
   * (why reporting is the most Kotlin/Native allows: [shouldExportIosRuntimeForBinary]; what counts as instrumented:
   * [iosSimHotswanInstrumentationRequested]).
   *
   *  1. Warn once per project ([RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY]) from `gradle.taskGraph.whenReady`, only when
   *     this release binary's link task is scheduled ([shouldWarnForScheduledReleaseIosLink]); the standard KMP
   *     template configures a release binary on every build, so configuration alone is not a signal.
   *  2. Fail at configuration time, whatever tasks were requested, under
   *     `-Photswan.failOnReleaseIosInstrumentation=true` ([shouldFailReleaseIosInstrumentationAtConfiguration]).
   *
   * Both reads are deferred past project evaluation so a `hotSwanCompiler { }` block that has not run yet is not
   * missed. `whenReady` is a configuration-time callback and is never serialized; on a configuration-cache hit the
   * warning is simply not repeated. Registers no task and never changes what is compiled.
   */
  private fun registerReleaseIosInstrumentationGate(project: Project, nativeTarget: KotlinNativeTarget) {
    nativeTarget.binaries.withType(Framework::class.java).configureEach { framework ->
      val buildType = framework.buildType
      // Only release binaries can warn or fail; skip the bookkeeping for debug binaries.
      if (buildType != NativeBuildType.RELEASE) return@configureEach
      val binaryName = framework.name
      val targetName = nativeTarget.name
      // (2) Configuration-time fail, never gated on the task graph (see KDoc).
      project.whenEvaluated {
        if (shouldFailReleaseIosInstrumentationAtConfiguration(
            binaryBuildType = buildType,
            instrumentationRequested = iosSimHotswanInstrumentationRequested(this),
            failOnReleaseRequested = failOnReleaseIosInstrumentationRequested(
              providers.gradleProperty(PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION).orNull,
            ),
          )
        ) {
          throw GradleException(releaseIosInstrumentationFailureMessage(path, targetName, binaryName))
        }
      }
      // (1) Once-per-project warning, only when this release binary's link task is scheduled. The captures are
      // plain values and the callback runs at configuration time, so it is configuration-cache safe.
      val linkTaskPath = qualifiedTaskPath(project.path, framework.linkTaskName)
      project.gradle.taskGraph.whenReady { graph ->
        val extra = project.extensions.extraProperties
        if (shouldWarnForScheduledReleaseIosLink(
            scheduledTaskPaths = if (graph.hasTask(linkTaskPath)) setOf(linkTaskPath) else emptySet(),
            releaseLinkTaskPath = linkTaskPath,
            binaryBuildType = buildType,
            instrumentationRequested = iosSimHotswanInstrumentationRequested(project),
            alreadyReported = extra.has(RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY),
          )
        ) {
          extra.set(RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY, true)
          project.logger.warn(releaseIosInstrumentationWarning(project.path, targetName, binaryName))
        }
      }
    }
  }

  /**
   * iOS simulator warm-restart reload leg: for each simulator target HotSwan ships a runtime for (`iosSimulatorArm64`;
   * a device cannot `dlopen` an unsigned framework) it registers a uniquely named dynamic framework binary, a stub
   * generator, and a delivery task that copies the framework into the booted app's Documents container, without
   * xcodebuild. A separate hook because KGP only calls [applyToCompilation] where [isApplicable] is `true`, which
   * native never is. Does nothing unless the IDE passes `-PhotswanIosBaseName=<per-reload name>`.
   */
  private fun registerIosSimulatorReloadLeg(project: Project) {
    // Only when the IDE (or a manual CLI call) requests a reload; a normal build does nothing here.
    //
    // Reading a per-reload-unique property at configuration time makes every full iOS reload a configuration
    // cache miss (`cannot be reused because Gradle property 'hotswanIosBaseName' has changed`). That is a
    // fixable inefficiency, not a Kotlin/Native constraint, but the uniqueness is load-bearing: iOS `dlclose` is
    // a no-op, so a constant base name would deliver a second framework over a still-mapped first one and show
    // stale code. See the `binary.baseName` comment below.
    val baseName = project.providers.gradleProperty(PROP_IOS_BASE_NAME).orNull?.takeIf { it.isNotBlank() }
      ?: return
    // `isNotBlank()` is not enough: Kotlin/Native abbreviates the base name into the framework's ObjC class-name
    // prefix, and the abbreviation is lossy (two or more upper-case characters collapse to just those), so two
    // distinct names can share a prefix and the second reload would silently show the first one's code. The
    // runtime's NAME_COLLISION guard keys on the bundle name and cannot see it. See [iosReloadBaseNameRejection].
    iosReloadBaseNameRejection(baseName)?.let { throw GradleException(it) }
    // Only a Kotlin Multiplatform consumer supplies the native DSL types referenced below.
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return@withId
      targets.configureEach { target ->
        // iOS simulator native targets only (never the iosArm64 device).
        if (!isIosSimulatorReloadTarget(target.platformType, target.name)) return@configureEach
        val nativeTarget = target as? KotlinNativeTarget ?: return@configureEach
        registerIosReloadForTarget(project, nativeTarget, baseName)
      }
    }
  }

  /**
   * Registers the framework binary, stub generator and delivery task for one iOS simulator target.
   * Idempotent: a no-op once the `hotswanReload` framework binary exists.
   */
  private fun registerIosReloadForTarget(
    project: Project,
    nativeTarget: KotlinNativeTarget,
    baseName: String,
  ) {
    // Idempotency: the dynamic `hotswanReload` DEBUG framework is the single source of truth.
    if (nativeTarget.binaries.findFramework(IOS_FRAMEWORK_NAME_PREFIX, NativeBuildType.DEBUG) != null) return

    val targetName = nativeTarget.name
    val targetCap = targetName.replaceFirstChar { it.uppercase() }
    // Per-target stub dir (the stub dylibs are arch-specific, so two iOS simulator targets must not share one
    // dir). Always added as a `-F` search path on the binary below; populated by the stub task.
    val stubDir = project.layout.buildDirectory.dir("hotswan-ios-stubs/$targetName")

    // 1. The dynamic reload framework binary. Registered imperatively (the 2-arg `framework(...)`
    //    creates it synchronously) then configured on the retrieved `Framework`, avoiding the
    //    Function1-vs-Action configure-lambda overload ambiguity.
    nativeTarget.binaries.framework(IOS_FRAMEWORK_NAME_PREFIX, listOf(NativeBuildType.DEBUG))
    val binary = nativeTarget.binaries.getFramework(IOS_FRAMEWORK_NAME_PREFIX, NativeBuildType.DEBUG)
    // The per-reload unique base name. iOS `dlclose` is a no-op, so each reload framework must carry distinct
    // ObjC class names (the `_OBJC_CLASS_$_Hotswanreload<N>` symbols live in the binary, not only the header),
    // or the swap resolves the stale first-registered class. KGP's `binary.baseName` is an eager
    // configuration-time String, so the output file name is a configuration input and every full reload misses
    // the configuration cache.
    //
    // The ObjC prefix is not tied to the file name, though: it is
    // `abbreviate(FULL_EXPORTED_NAME_PREFIX ?: implicitModuleName)`, and `-module-name` sets
    // `FULL_EXPORTED_NAME_PREFIX` (konanc 2.4.10: `-o Real -module-name Zulu` emits `_OBJC_CLASS_$_ZuluGreeter`
    // inside `Real.framework`).
    // TODO: move the uniqueness to `-module-name` or to delivery time so the full leg can reuse the
    //  configuration cache.
    binary.baseName = baseName
    // A per-reload output directory to go with the per-reload name. KGP declares the link task's
    // `destinationDirectory` as `@OutputDirectory` while the unique `outputFile` is `@Internal`, and Gradle only
    // clears an output directory before re-running a task that consumes `InputChanges`, which this link task
    // does not, so every reload would otherwise accumulate in one shared directory without bound. A directory
    // per reload makes the declared output exclusive to that reload, so [HotReloadIosTask] can reclaim earlier
    // reloads' directories without overlapping outputs or touching this task's up-to-date check or cache key.
    // Deriving the child from the current value keeps KGP's `bin/<target>/<binaryName>` convention;
    // `outputDirectoryProperty` is public across the supported KGP range.
    binary.outputDirectoryProperty.set(binary.outputDirectoryProperty.get().dir(baseName))
    binary.isStatic = false
    // Shared-world link, opt-in and off by default. Without it this framework carries its own `HotSwanBlocks`,
    // so after a warm restart a delta can only install into a registry nothing renders; linking against the
    // same caches (`deps/`) makes it one object and could lift the delta tier's supersession latch. Opt-in
    // because it is not sufficient on its own: a shared registry hands the swapped-in image the previous
    // world's installed bodies. See [iosSharedWorldReloadEnabled], including when the default may flip.
    binary.freeCompilerArgs += iosReloadFrameworkSharedWorldArgs(
      rawProperty = System.getProperty(PROP_IOS_SHARED_WORLD_RELOAD),
      cacheRoot = iosDynamicCacheRootDir(project, targetName).get().asFile,
      dynamicCacheGateOpen = iosDynamicCacheGateOpen(
        project.providers.gradleProperty(PROP_IOS_DYNAMIC_CACHE).orNull,
      ),
    )
    // Defer unresolved host-framework symbols to runtime (dyld's flat namespace resolves them from the
    // statically linked host app); the reload UI path never exercises them.
    binary.linkerOpts("-undefined", "dynamic_lookup")
    binary.binaryOption("bundleId", IOS_RELOAD_FRAMEWORK_BUNDLE_ID)
    // Fast-link ld flags for the throwaway reload binary (see [IOS_RELOAD_FAST_LINK_LINKER_OPTS]). konanc has no
    // dsymutil switch (it runs dsymutil whenever `debug || lightDebug`), and dropping `-g` would break the
    // `-g`-keyed Kotlin/Native dependency caches. `-S` keeps `-g` for compilation while ld emits no debug-map
    // stabs, so the mandatory dsymutil pass has nothing to merge instead of writing a large throwaway dSYM on
    // every reload. Only the reload binary is affected. Opt out with `-Photswan.iosReloadFastLink=false`.
    // `-Xadd-light-debug=enable` is not an alternative: it is a no-op for a debug build type.
    if (iosReloadFastLinkEnabled(project)) {
      binary.linkerOpts(IOS_RELOAD_FAST_LINK_LINKER_OPTS)
    }
    // Always add the (task-populated) stub dir to the framework search path.
    binary.linkerOpts("-F", stubDir.get().asFile.absolutePath)
    // Extra `-F` dirs from `-PhotswanIosFrameworkSearch` (colon-separated), e.g. the app's BuiltProductsDir, so
    // the reload framework can also see the app's own frameworks.
    project.providers.gradleProperty(PROP_IOS_FRAMEWORK_SEARCH).orNull
      ?.split(':')?.map { it.trim() }?.filter { it.isNotEmpty() }
      ?.forEach { searchDir -> binary.linkerOpts("-F", searchDir) }

    // 1b. ObjC exports for domain types (see [exportDependencyModulesOnReloadFramework]): the reload framework's
    //     ObjC surface must carry the dependency modules' public classes, not just the app module's, or state
    //     restoration by type can only rebuild app-module types.
    exportDependencyModulesOnReloadFramework(project, nativeTarget, binary)

    // 2. Stub generator. Must run before the link, so it is a dependency of the link task (not of the delivery
    //    task). Populates `stubDir` with an empty `X.framework/X` per non-system host framework the
    //    compilation's klibs reference.
    val stubTaskName = "hotswanGenerateIosStubs$targetCap"
    val stubTask = if (stubTaskName in project.tasks.names) {
      project.tasks.named(stubTaskName, HotReloadIosStubTask::class.java)
    } else {
      project.tasks.register(stubTaskName, HotReloadIosStubTask::class.java) { task ->
        task.klibFiles.from(nativeTarget.compilations.getByName("main").compileDependencyFiles)
        task.targetName.set(targetName)
        task.stubOutputDir.set(stubDir)
      }
    }
    binary.linkTaskProvider.configure { it.dependsOn(stubTask) }

    // 3. Delivery task `hotswanReload<Target>`: depends on the link task (which runs stub generation first),
    //    then copies `<baseName>.framework` into the simulator app container.
    val reloadTaskName = iosReloadTaskName(targetName)
    if (reloadTaskName !in project.tasks.names) {
      project.tasks.register(reloadTaskName, HotReloadIosTask::class.java) { task ->
        task.dependsOn(binary.linkTaskProvider)
        task.baseName.set(baseName)
        task.frameworkParentDir.set(binary.outputDirectoryProperty)
        task.udid.set(project.providers.gradleProperty(PROP_IOS_UDID))
        task.bundleId.set(resolveIosBundleIdProvider(project))
        task.projectRootPath.set(project.rootDir.path)
        // Socket fast path: this module's op-stream manifest. The path tail is
        // `OpStreamManifestWriter.RELATIVE_PATH` in `:interpreter-compiler-pre`, which is not on this classpath,
        // so it is inlined and kept in sync. If absent at execution, the task falls back to the warm-restart
        // framework copy. Dependency projects' manifests are added by [registerIosCrossModuleOpStreamManifests].
        task.manifestFile.set(
          project.layout.buildDirectory.file(OP_STREAM_MANIFEST_RELATIVE_PATH),
        )
        // Silent-stale gate baseline (sidecar the full task promotes after a real framework copy).
        task.baselineFingerprintFile.set(
          project.layout.buildDirectory.file("generated/hotswan-v2/$BASELINE_SHARD_FILE_NAME"),
        )
      }
    }
  }

  /**
   * iOS simulator dynamic-cache topology: the build half of the fast reload path. The app's own module becomes a
   * consumable dynamic cache, so a reload ships a small per-file delta instead of relinking the whole Kotlin world.
   * That changes how the app itself is built:
   *
   *  - [HotSwanIosDynamicCacheTask] builds the klib closure into `deps/` and the app module into `app/`;
   *  - [HotSwanIosDynamicFrameworkTask] links the app's framework dynamic over KGP's own output, so the existing
   *    `embedAndSignAppleFrameworkForXcode` phase embeds it with no Xcode project change;
   *  - [HotSwanIosDynamicCachePackageTask] ships the closure inside the bundle, rewrites absolute `install_name`s to
   *    `@rpath`, and signs nested code;
   *  - [HotSwanIosReloadDeltaTask] turns one edited file into a relocated, signed delta (in a reload, the fast leg's
   *    task builds the delta itself when a save needs one, see [iosDeltaReloadGraphEdge]).
   *
   * Gated by [iosDynamicCacheGateOpen] (on unless `-PhotswanIosDynamicCache=false`); when off, nothing is registered
   * and [Framework.isStatic] is untouched. The property name has no dot so Xcode's build phase can pass it as
   * `ORG_GRADLE_PROJECT_hotswanIosDynamicCache`. Delivery hangs off KGP's Xcode integration; other shapes (an
   * `.xcframework` / SwiftPM `binaryTarget`, CocoaPods) are reported by [iosXcFrameworkDeliveryBlindSpotWarning]. The
   * cache, delta and stub tasks are registered per module; the framework and packaging pair only for the module that
   * declares a debug `Framework` binary.
   */
  private fun registerIosDynamicCacheLeg(project: Project) {
    val enabled = project.providers.gradleProperty(PROP_IOS_DYNAMIC_CACHE).orNull
    if (!iosDynamicCacheGateOpen(enabled)) return
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return@withId
      targets.configureEach { target ->
        if (!isIosSimulatorReloadTarget(target.platformType, target.name)) return@configureEach
        val nativeTarget = target as? KotlinNativeTarget ?: return@configureEach
        registerIosDynamicCacheForTarget(project, nativeTarget)
      }
    }
  }

  /** Registers the cache, framework, package and delta tasks for one iOS simulator target. */
  private fun registerIosDynamicCacheForTarget(project: Project, nativeTarget: KotlinNativeTarget) {
    val targetName = nativeTarget.name
    val targetCap = targetName.replaceFirstChar { it.uppercase() }
    val cacheTaskName = "hotswanIosDynamicCache$targetCap"
    if (cacheTaskName in project.tasks.names) return

    val compilation = nativeTarget.compilations.getByName("main")
    val stubDir = project.layout.buildDirectory.dir("hotswan-ios-stubs/$targetName")
    val cacheRoot = iosDynamicCacheRootDir(project, targetName)
    // Build-wide, because the relationship crosses modules: the module that owns the framework publishes the
    // klib topology its caches were built over, and a leaf module, whose own closure never resolves by design
    // (see [iosIncompleteClosureReason]), builds its reload delta inside it. `<rootDir>/build/` is the one location
    // both sides can name without discovering each other, read through `rootDir` rather than the root project's
    // model, which Gradle's isolated projects forbids. See [IosBorrowedTopology].
    val topologyRegistry = project.layout.dir(
      project.provider { project.rootDir.resolve("build/hotswan-ios-topology/$targetName") },
    )

    // The same empty host-framework stubs the warm-restart leg needs: a cinterop klib's
    // `linkerOpts=-framework X` is resolved at the final link under static caches, but a dynamic cache is a real
    // dylib that links immediately, so `X` must be findable during the cache build.
    val stubTaskName = "hotswanGenerateIosStubs$targetCap"
    val stubTask = if (stubTaskName in project.tasks.names) {
      project.tasks.named(stubTaskName)
    } else {
      project.tasks.register(stubTaskName, HotReloadIosStubTask::class.java) { task ->
        task.klibFiles.from(compilation.compileDependencyFiles)
        task.targetName.set(targetName)
        task.stubOutputDir.set(stubDir)
      }
    }

    val cacheTask = project.tasks.register(cacheTaskName, HotSwanIosDynamicCacheTask::class.java) { task ->
      task.dependsOn(stubTask, compilation.compileTaskProvider)
      task.klibFiles.from(compilation.compileDependencyFiles)
      task.appKlibFiles.from(compilation.output.classesDirs)
      task.cacheRoot.set(cacheRoot)
      task.targetName.set(targetName)
      task.stubFrameworkDir.set(stubDir)
      task.topologyRegistry.set(topologyRegistry)
      task.backendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)
      task.sidecarDir.set(project.layout.buildDirectory.dir(File(IosResidentArgv.RELATIVE_PATH).parent))
      // The snapshot takes the keys from the scope its compile wrote, which a cache hit restores.
      if (literalKeysScopedOf(project)) task.literalKeysScope.set(compilation.compileTaskProvider.name)
    }

    val deltaTask = project.tasks.register(
      iosReloadDeltaTaskName(targetName),
      HotSwanIosReloadDeltaTask::class.java,
    ) { task ->
      task.dependsOn(compilation.compileTaskProvider)
      task.klibFiles.from(compilation.compileDependencyFiles)
      task.appKlibFiles.from(compilation.output.classesDirs)
      task.cacheRoot.set(cacheRoot)
      task.targetName.set(targetName)
      task.stubFrameworkDir.set(stubDir)
      task.topologyRegistry.set(topologyRegistry)
      task.backendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)
      // Asks the app module's compile what it carried instead of deriving the set again. The derived set is a
      // function of `op-stream-manifest.json`, and the compile rewrites that manifest, so a second derivation
      // downstream of the compile sees a manifest that matches the sources and concludes nothing changed.
      // [IosDeltaEntry.declsFromCompilerArgs] inverts the option, so the set is whatever the compiler was given,
      // from the property or from the derivation. One decision, one reader.
      task.installDecls.set(
        compilation.compileTaskProvider.flatMap { compileTask ->
          (compileTask as org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
            .compilerOptions.freeCompilerArgs
            .map { IosDeltaEntry.declsFromCompilerArgs(it, COMPILER_PLUGIN_ID) }
        },
      )
      task.outputDelta.set(cacheRoot.map { it.file(IOS_RELOAD_DELTA_RELATIVE_PATH) })
    }

    // Delta wiring for the reload tasks, with deliberately no `dependsOn(deltaTask)` or `dependsOn(cacheTask)`. An
    // unconditional upstream would make every save pay a `konanc` delta build, including saves the socket carries or
    // the delta route refuses; the reload task builds the delta itself inside [iosDeltaRouteFor], past every refusal
    // that needs no image ([HotReloadIosTask.buildIosReloadDeltaNow]). The expensive dylib closure is built once by
    // the app's Xcode build, and a reload that finds it missing declines the delta by name ([iosReloadDeltaRefusal]).
    // What the delta carries travels on its own execution record ([IosDeltaStageRecord.installedDecls]).
    //
    // Live collections rather than `tasks.named(...)`, because `registerIosFastReloadLeg` runs after this function.
    // `dependsOn(<file collection>)` rather than `@InputFiles` contributes the producer tasks without snapshotting
    // every klib on each save; the task always re-runs anyway. The full leg also gets the cache root and stub
    // directory because its delivery relocates cache references (`HotReloadIosTask.iosRelocateDeliveredFrameworkNow`);
    // both are `@get:Internal`, so they change neither its up-to-date check nor its configuration-cache fingerprint.
    project.tasks.withType(HotReloadIosTask::class.java)
      .matching { it.name == iosReloadTaskName(targetName) }
      .configureEach { task ->
        task.deltaCacheRoot.set(cacheRoot)
        task.deltaStubFrameworkDir.set(stubDir)
      }
    // The resident warm-up's delta step builds like the resident reload's delta, so it takes the same inputs.
    project.tasks.withType(HotSwanIosResidentWarmupTask::class.java)
      .matching { it.name == "hotswanIosResidentWarmup$targetCap" }
      .configureEach { task ->
        task.dependsOn(stubTask)
        task.deltaTargetName.set(targetName)
        task.deltaStubFrameworkDir.set(stubDir)
        task.deltaBackendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)
      }
    // The resident reload's delta: same cache layout and stubs. No edge to the module compile and no freshness
    // input: it builds on the unit compile, and its delta is checked against the unit's klib directly.
    project.tasks.withType(HotReloadIosTask::class.java)
      .matching { it.name == iosResidentReloadTaskName(targetName) }
      .configureEach { task ->
        task.deltaFile.set(cacheRoot.map { it.file(IOS_RELOAD_DELTA_RELATIVE_PATH) })
        task.dependsOn(stubTask)
        task.deltaCacheRoot.set(cacheRoot)
        task.deltaTargetName.set(targetName)
        task.deltaStubFrameworkDir.set(stubDir)
        task.deltaTopologyRegistry.set(topologyRegistry)
        task.deltaBackendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)
      }
    val edge = iosDeltaReloadGraphEdge(project.path, targetName)
    project.tasks.withType(HotReloadIosTask::class.java)
      .matching { it.name == edge.reloadTaskName }
      .configureEach { task ->
        task.deltaStageKey.set(edge.stageKey)
        task.deltaFile.set(cacheRoot.map { it.file(IOS_RELOAD_DELTA_RELATIVE_PATH) })
        // The klib the delta takes its entry from: both the ordering witness and the delta build's own
        // `appKlibFiles`, so "newer than the delta" is asked of exactly the files the image was built from.
        task.deltaFreshnessInputs.from(compilation.output.classesDirs)
        task.deltaKlibFiles.from(compilation.compileDependencyFiles)
        task.dependsOn(compilation.output.classesDirs, compilation.compileDependencyFiles)
        // `deltaStubFrameworkDir` is handed to `konanc` as `-F<dir>` so a cinterop klib's
        // `linkerOpts = -framework X` resolves; without this edge the first delta on a clean tree would link
        // against stubs that do not exist yet. The stub task is a no-op when its inputs are unchanged.
        task.dependsOn(stubTask)
        task.deltaCacheRoot.set(cacheRoot)
        task.deltaTargetName.set(targetName)
        task.deltaStubFrameworkDir.set(stubDir)
        task.deltaTopologyRegistry.set(topologyRegistry)
        task.deltaBackendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)
        // The same provider the delta task takes, and the only reader of it in a reload: whatever the app
        // module's compile was told to carry, from `-PhotswanIosDeltaDecls` or from the derivation.
        // See [HotReloadIosTask.deltaInstallDecls].
        task.deltaInstallDecls.set(
          compilation.compileTaskProvider.flatMap { compileTask ->
            (compileTask as org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>)
              .compilerOptions.freeCompilerArgs
              .map { IosDeltaEntry.declsFromCompilerArgs(it, COMPILER_PLUGIN_ID) }
          },
        )
      }

    // The app's own shipping framework, never the throwaway `hotswanReload` binary.
    //
    // The framework the leg bound to, so the refusal below can name it. Written and read only inside this
    // `configureEach`, which Gradle runs single-threaded while configuring this project.
    var boundDebugFrameworkName: String? = null
    nativeTarget.binaries.withType(Framework::class.java).configureEach { framework ->
      if (framework.buildType != NativeBuildType.DEBUG) return@configureEach
      if (framework.name.startsWith(IOS_FRAMEWORK_NAME_PREFIX)) return@configureEach
      // `framework.isStatic` is deliberately not flipped here. It would not stick (this action runs before the
      // consumer's own `binaries.framework { isStatic = true }` block, so the consumer's value wins), and it is
      // not needed: Xcode links whatever sits at the framework's output path, which is the dynamic framework
      // this leg links there. The only thing `isStatic = false` would buy is KGP's embed step, and this topology
      // cannot delegate embedding anyway, because Xcode has no build phase for the cache closure that ships
      // beside the framework. [HotSwanIosDynamicCachePackageTask] embeds, relocates and signs all of it,
      // however the consumer declared the binary.

      val frameworkTaskName = "hotswanIosDynamicFramework$targetCap"
      if (frameworkTaskName in project.tasks.names) {
        // A second debug framework on the same target. The guard above is keyed on the target, so it would
        // contribute nothing, and the winner is the declaration order in the consumer's `binaries { }` block.
        // Worse, [xcodeFrameworkTaskWaitsForDynamicFramework] matches on target and build type, not on the
        // framework name, so the second framework's `...AppleFrameworkForXcode<Target>` still waits for a
        // dynamic framework that is written into the first framework's directory and never embedded.
        // Supporting both would need a cache root, stub and package task per framework, so the leg binds to the
        // first framework and says so by name.
        project.logger.warn(
          iosMultipleDebugFrameworksWarning(
            targetName = targetName,
            boundFrameworkName = boundDebugFrameworkName ?: "(unknown)",
            ignoredFrameworkName = framework.name,
          ),
        )
        return@configureEach
      }
      boundDebugFrameworkName = framework.name
      // Captured as plain values: a Provider lambda closing over `framework` or `project` cannot be
      // stored in the configuration cache.
      val exportConfiguration = project.configurations.findByName(framework.exportConfigurationName)
      // Not `framework.outputFile` read here: this `configureEach` runs before the consumer's own
      // `binaries.framework { }` body, and `Framework.baseName` defaults to the project name, so an eager read
      // would snapshot `<projectName>.framework` and ignore a `baseName` set later (for example
      // `baseName = "Shared"` in module `shared`), linking to a path Xcode never looks at and breaking the
      // consumer's Xcode build. KGP's link task carries the same path as a lazy output, which resolves after
      // the consumer's block and is configuration-cache safe.
      val frameworkDir = project.layout.dir(
        framework.linkTaskProvider.flatMap { it.outputFile },
      )
      val frameworkTask = project.tasks.register(
        frameworkTaskName,
        HotSwanIosDynamicFrameworkTask::class.java,
      ) { task ->
        task.dependsOn(cacheTask)
        // KGP's own link writes the same directory, so ours must run after it rather than race it. KGP's link
        // stays enabled: `linkTaskProvider.configure { }` is illegal from inside a task-creation action, and the
        // extra link happens once per Xcode build, never on the reload loop.
        task.mustRunAfter(framework.linkTaskProvider)
        task.klibFiles.from(compilation.compileDependencyFiles)
        task.appKlibFiles.from(compilation.output.classesDirs)
        task.cacheRoot.set(cacheRoot)
        task.targetName.set(targetName)
        task.stubFrameworkDir.set(stubDir)
        task.backendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)
        task.outputFramework.set(frameworkDir)
        if (exportConfiguration != null) task.exportedKlibs.from(exportConfiguration)
      }
      // Xcode's build phase calls `embedAndSignAppleFrameworkForXcode`, which reaches this target's framework
      // through the `assemble...AppleFrameworkForXcode<Target>` copy; making that copy wait for the dynamic link
      // is the whole Xcode-side integration. The collection is live, so it covers tasks KGP registers later, and
      // the predicate keeps device and release Xcode builds out ([xcodeFrameworkTaskWaitsForDynamicFramework]).
      val buildTypeCap = framework.buildType.name.lowercase().replaceFirstChar { it.uppercase() }
      project.tasks
        .matching { xcodeFrameworkTaskWaitsForDynamicFramework(it.name, targetCap, buildTypeCap) }
        .configureEach { it.dependsOn(frameworkTask) }

      val packageTaskName = "hotswanIosDynamicCachePackage$targetCap"
      val packageTask = project.tasks.register(
        packageTaskName,
        HotSwanIosDynamicCachePackageTask::class.java,
      ) { task ->
        task.dependsOn(frameworkTask)
        task.cacheRoot.set(cacheRoot)
        task.stubFrameworkDir.set(stubDir)
        task.frameworkDirectory.set(frameworkDir)
        // Whether a missing `.app` is this task's failure or its skip (see
        // [IosDynamicFrameworkPackaging.packageTaskRequestedByName]). Read at configuration because
        // `startParameter` is a configuration-time fact the configuration cache already keys on.
        task.requestedByName.set(
          IosDynamicFrameworkPackaging.packageTaskRequestedByName(
            project.gradle.startParameter.taskNames,
            packageTaskName,
          ),
        )
        val bundleBaseDir = project.projectDir
        task.appBundle.set(
          project.layout.dir(
            project.providers.gradleProperty(PROP_IOS_APP_BUNDLE)
              .map { p -> java.io.File(p).takeIf { it.isAbsolute } ?: java.io.File(bundleBaseDir, p) },
          ),
        )
        // Xcode's environment as a task input rather than `System.getenv()` at execution: a Provider used only as
        // an input is obtained at execution and does not become a configuration-cache input. `.orElse("")`
        // because a MapProperty with one absent Provider has no value at all, and a missing variable must read as
        // "not under Xcode" rather than fail.
        for (name in XCODE_BUNDLE_ENVIRONMENT) {
          task.buildEnvironment.put(name, project.providers.environmentVariable(name).orElse(""))
        }
      }

      // Package from Xcode's own hook: `xcodebuild` alone leaves the previous framework in place and has no build
      // phase for the cache closure. `finalizedBy` on `embedAndSignAppleFrameworkForXcode`, so an unmodified
      // `.pbxproj` packages the closure; it must follow the embed, because KGP's embed copies its own unrelocated
      // framework over ours. Safe at `buildPhases[0]` because the step's witness is causal
      // ([IosDynamicFrameworkPackaging.nonDynamicFrameworkRefusal]) and the bundle seal is left to Xcode; a
      // destination it does not serve is a named skip.
      //
      // Registered twice: KGP creates and realizes this task before the framework binary whose block we are in, so
      // `configureEach` alone never attaches the finalizer; `named(...).configure {}` reaches the existing element.
      val hookEmbed: (org.gradle.api.Task) -> Unit = { embed -> embed.finalizedBy(packageTask) }
      project.tasks
        .matching { it.name == XCODE_EMBED_AND_SIGN_TASK_NAME }
        .configureEach(hookEmbed)
      if (XCODE_EMBED_AND_SIGN_TASK_NAME in project.tasks.names) {
        project.tasks.named(XCODE_EMBED_AND_SIGN_TASK_NAME).configure(hookEmbed)
      }

      // The delivery shape neither hook reaches. KGP registers `embedAndSignAppleFrameworkForXcode` even outside
      // Xcode, as a placeholder that only fails when executed, so finding the task proves nothing: a project
      // whose Xcode phase runs `assembleSharedDebugXCFramework` gets the finalizer attached, yet nothing in its
      // delivery graph ever runs the embed. The discriminator is graph membership, which is only known once the
      // graph is ready, hence `taskGraph.whenReady`.
      //
      // Same idiom as [registerReleaseIosInstrumentationGate]: a configuration-time callback (safe for the
      // configuration cache, not repeated on a hit), plain-String captures, reported once per project via the
      // classloader-neutral `extraProperties` key. Registers no task and adds no edge; see
      // [iosXcFrameworkDeliveryBlindSpotWarning] for why the framework half is deliberately not wired here.
      val frameworkTaskPath = qualifiedTaskPath(project.path, frameworkTaskName)
      val packageTaskPath = qualifiedTaskPath(project.path, packageTask.name)
      val projectPath = project.path
      project.gradle.taskGraph.whenReady { graph ->
        val extra = project.extensions.extraProperties
        val warning = iosXcFrameworkDeliveryBlindSpotWarning(
          // This project's own tasks only: isolated projects forbids reading the ones other projects scheduled.
          scheduledTaskPaths = (project.tasks.names.map { qualifiedTaskPath(projectPath, it) } + packageTaskPath)
            .filterTo(HashSet()) { graph.hasTask(it) },
          projectPath = projectPath,
          targetName = targetName,
          frameworkTaskPath = frameworkTaskPath,
          packageTaskPath = packageTaskPath,
          alreadyReported = extra.has(IOS_DELIVERY_BLIND_SPOT_REPORTED_KEY),
        )
        if (warning != null) {
          extra.set(IOS_DELIVERY_BLIND_SPOT_REPORTED_KEY, true)
          project.logger.warn(warning)
        }
      }
    }
  }

  /**
   * Exports dependency modules on the reload framework so their types can be rebuilt by ObjC class across a warm
   * restart. `HotSwanDomainCodecs` rebuilds an app-defined object by messaging its ObjC-exported class
   * (`objc_getClass("<prefix><stem>")`). Kotlin/Native exports a framework's own module automatically, but a type from
   * a dependency module (`:core`) is absent unless exported, and the user cannot configure a framework binary they
   * never declared.
   *
   * Only `api` project dependencies ([exportableApiProjectPaths]): KGP fails the link when an exported dependency is
   * not `api` ("Following dependencies exported in the ... binary are not specified as API dependencies").
   * `implementation` dependencies are skipped and reported at `info`; `@Serializable` types are covered by the
   * compiler-emitted registrar anyway. Only the reload framework is touched, never the consumer's own framework,
   * whose ObjC header a Swift host compiles against.
   *
   * The `api` bucket is filled by the consumer's build script, and `afterEvaluate` cannot be registered from the
   * `targets.configureEach` contexts this runs in, so the body defers to the link task's configuration. Every path is
   * wrapped in `runCatching`. Only called under `-PhotswanIosBaseName`.
   */
  private fun exportDependencyModulesOnReloadFramework(
    project: Project,
    nativeTarget: KotlinNativeTarget,
    binary: Framework,
  ) {
    val export = {
      runCatching {
        val paths = exportableApiProjectPaths(project, mainCompilationApiConfigurationNames(nativeTarget))
        if (paths.isNotEmpty()) {
          paths.forEach { binary.export(project.dependencies.project(mapOf("path" to it))) }
          project.logger.info(
            "hotswan: exported ${paths.size} dependency module(s) on the ${nativeTarget.name} reload " +
              "framework so their types can be rebuilt across a warm restart: $paths",
          )
        }
      }.onFailure { e ->
        // Never a build failure: the exports only extend rebuild-by-class, and the compiler-emitted
        // `hotSwanRegisterDomainType` registrar works without them.
        project.logger.info("hotswan: could not export dependency modules on the reload framework: ${e.message}")
      }
      Unit
    }
    // The link task's configuration action is the first moment that is both legal here and late enough:
    //  - legal: `TaskProvider.configure` may be called from any configuration context, unlike `afterEvaluate`;
    //  - late enough: it runs during task-graph realization, after every project's evaluation and therefore
    //    after `applyDefaultHierarchyTemplate()` has wired the `dependsOn` graph (earlier, only
    //    `iosSimulatorArm64MainApi` is visible and nothing is exported);
    //  - still before the export configuration is resolved at link execution, so `export(...)` takes effect.
    runCatching { binary.linkTaskProvider.configure { export() } }.onFailure { export() }
  }

  /**
   * iOS simulator link-free fast reload leg. Registers a `hotswanReload<Target>Fast` ([iosFastReloadTaskName])
   * [HotReloadIosTask] for each iOS simulator target. It depends only on the `main` compile (which produces the
   * op-stream manifest) and pushes the reload over the device socket without relinking the dynamic framework
   * that the full `hotswanReload<Target>` task links ([registerIosReloadForTarget]). On a socket miss it logs
   * "instant reload unavailable" and returns (`fastPathOnly=true`), so the caller can fall back to the full task.
   *
   * Always registered, unlike [registerIosSimulatorReloadLeg]: it links nothing, so it needs no per-reload
   * unique `baseName` (the device receiver ignores the buildId), and a constant one ([IOS_FAST_RELOAD_BUILD_ID])
   * keeps the configuration cache reusable. Native DSL types are referenced only inside the `withId` closure,
   * and registration is lazy, so a build that never runs the task pays nothing.
   */
  private fun registerIosFastReloadLeg(project: Project) {
    // Only a Kotlin Multiplatform consumer supplies the native DSL types iterated below.
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return@withId
      targets.configureEach { target ->
        // The device target gets a task that explains instead of silence; it never reloads and never fails.
        // See [HotSwanIosDeviceReloadTask] and [IosDeviceReload].
        if (IosDeviceReload.isIosDeviceReloadTarget(
            target.platformType == KotlinPlatformType.native,
            target.name,
          )
        ) {
          registerIosDeviceReloadForTarget(project, target.name)
          return@configureEach
        }
        // iOS simulator native targets only.
        if (!isIosSimulatorReloadTarget(target.platformType, target.name)) return@configureEach
        val nativeTarget = target as? KotlinNativeTarget ?: return@configureEach
        registerIosFastReloadForTarget(project, nativeTarget)
        // This target's reload tasks read their literal keys from the scope its `main` compile writes. Matched by
        // name, not by `deltaTargetName`, which the full reload never gets and nothing gets with the delta off.
        if (literalKeysScopedOf(project)) {
          val scope = nativeTarget.compilations.getByName(KOTLIN_MAIN_COMPILATION_NAME).compileTaskProvider.name
          val reloadTasks = iosReloadTaskNames(nativeTarget.name)
          project.tasks.withType(HotReloadIosTask::class.java).matching { it.name in reloadTasks }
            .configureEach { it.literalKeysScope.set(scope) }
        }
      }
    }
  }

  /**
   * Registers the explain-and-measure task for the iOS device target under both names it is looked for by.
   *
   * `hotswanReload<Target>Fast` uses the simulator's task-name shape, so the IDE and developers reach it the way
   * they already know and get an answer where they looked. [IOS_DEVICE_PROBE_TASK_NAME] is the same task under a
   * name that does not say "reload", because its real payload is a transport measurement.
   *
   * Two registrations rather than an alias `dependsOn`, which would print the answer under a task that then
   * reports up-to-date; this output is a hardware measurement and must never be cached or skipped. Neither task
   * depends on a compilation, reads build output, or is wired into any reload path.
   */
  private fun registerIosDeviceReloadForTarget(project: Project, targetName: String) {
    registerIosDeviceProbeTask(
      project,
      iosFastReloadTaskName(targetName),
      "Explains why hot reload on a physical iOS device is not available yet, and runs the " +
        "usbmux transport probe (a measurement — it reloads nothing).",
    )
    registerIosDeviceProbeTask(
      project,
      IOS_DEVICE_PROBE_TASK_NAME,
      "Measures whether usbmux relays to the hotswan reload port inside a third-party app on an " +
        "attached iPhone. A diagnostic — it reloads nothing.",
    )
  }

  /** One [HotSwanIosDeviceReloadTask] registration. Idempotent: a no-op once it exists. */
  private fun registerIosDeviceProbeTask(project: Project, taskName: String, description: String) {
    if (taskName in project.tasks.names) return
    project.tasks.register(taskName, HotSwanIosDeviceReloadTask::class.java) { task ->
      task.description = description
      task.udid.set(project.providers.gradleProperty(PROP_IOS_UDID))
      task.bundleId.set(resolveIosBundleIdProvider(project))
      // The second-stage arming flag. Absent (the normal case) reads as the stock loopback-only bind.
      task.wildcardBind.set(
        project.providers.gradleProperty(PROP_IOS_PROBE_WILDCARD_BIND).map { it.toBoolean() },
      )
      // A hardware measurement is never up to date: the device, the app and the platform are outside Gradle's
      // model of this task, so a cached result would be stale.
      task.outputs.upToDateWhen { false }
    }
  }

  /**
   * Registers the link-free `hotswanReload<Target>Fast` task for one iOS simulator target. Idempotent.
   * Depends only on the `main` compile (the op-stream manifest producer), not on the framework link or the
   * stub task, and sets no `frameworkParentDir` because there is nothing to copy.
   */
  private fun registerIosFastReloadForTarget(project: Project, nativeTarget: KotlinNativeTarget) {
    val targetName = nativeTarget.name
    val fastTaskName = iosFastReloadTaskName(targetName)
    if (fastTaskName in project.tasks.names) return
    project.tasks.register(fastTaskName, HotReloadIosTask::class.java) { task ->
      task.description =
        "Hot-reloads a booted iOS-simulator app with the latest code (instant reload: applies the " +
        "edit in-place, no rebuild)."
      // The op-stream manifest producer: the iOS simulator `main` compile writes
      // `<module>/build/generated/hotswan-v2/op-stream-manifest.json`. No link or stub dependency, so this task
      // never pays the framework relink.
      task.dependsOn(nativeTarget.compilations.getByName("main").compileTaskProvider)
      // Constant buildId: the device receiver ignores it, and a constant keeps the configuration cache reusable.
      task.baseName.set(IOS_FAST_RELOAD_BUILD_ID)
      task.udid.set(project.providers.gradleProperty(PROP_IOS_UDID))
      task.bundleId.set(resolveIosBundleIdProvider(project))
      task.projectRootPath.set(project.rootDir.path)
      // The same manifest path as the full task (kept in sync with `OpStreamManifestWriter.RELATIVE_PATH` in
      // `:interpreter-compiler-pre`, not on this classpath). Own module only; dependency projects' manifests are
      // added by [registerIosCrossModuleOpStreamManifests].
      task.manifestFile.set(
        project.layout.buildDirectory.file(OP_STREAM_MANIFEST_RELATIVE_PATH),
      )
      // Gate baseline: the same sidecar the full task promotes. The fast task only reads it (via
      // `pushOpStreamReloadOverSocket`) and never promotes, so an uncovered edit falls back.
      task.baselineFingerprintFile.set(
        project.layout.buildDirectory.file("generated/hotswan-v2/$BASELINE_SHARD_FILE_NAME"),
      )
      // Link-free: no `frameworkParentDir` (nothing to copy). On a socket miss the task logs
      // "instant reload unavailable" and returns, so the IDE can fall back to the full link+copy task.
      task.fastPathOnly.set(true)
      // The refusal must say truthfully whether a fall-back will happen. The full leg exists only when
      // `-PhotswanIosBaseName` was supplied ([registerIosSimulatorReloadLeg] returns otherwise), which the IDE
      // does in its separate phase-2 invocation and a bare CLI `hotswanReload<Target>Fast` never does. Given the
      // full task's path and whether it is registered here, [fastFallbackReport] promises the fall-back only
      // when something will perform it and names the exact command otherwise. Both are lazy providers of plain
      // values, so reading them configures nothing about the full leg.
      // `Project.path` is `:` for the root project, so a naive concat would yield `::hotswanReload...`.
      task.fullReloadTaskPath.set(
        project.path.removeSuffix(":") + ":" + iosReloadTaskName(targetName),
      )
      task.fullReloadInThisBuild.set(
        project.providers.gradleProperty(PROP_IOS_BASE_NAME).map { it.isNotBlank() }.orElse(false),
      )
    }
    registerIosPreBuildManifestSnapshot(project, nativeTarget, targetName)
    registerIosResidentReloadForTarget(project, targetName)
    registerIosResidentWarmup(project, targetName)
    // The resident one-file compile, runnable on its own. It depends on nothing, the module compile included.
    if ("hotswanIosResidentCompile" + targetName.replaceFirstChar { it.uppercaseChar() } !in project.tasks.names) {
      project.tasks.register(
        "hotswanIosResidentCompile" + targetName.replaceFirstChar { it.uppercaseChar() },
        HotSwanIosResidentCompileTask::class.java,
      ) { task ->
        task.dynamicCacheRoot.set(iosDynamicCacheRootDir(project, targetName))
        task.scratchDir.set(project.layout.buildDirectory.dir("hotswan-resident/$targetName"))
        task.liveSidecarDir.set(project.layout.buildDirectory.dir(File(OP_STREAM_MANIFEST_RELATIVE_PATH).parent))
        task.dynamicCacheOn.set(
          project.providers.gradleProperty(PROP_IOS_DYNAMIC_CACHE).map { iosDynamicCacheGateOpen(it) }
            .orElse(iosDynamicCacheGateOpen(null)),
        )
        task.preBuildSnapshot.set(
          iosPreBuildSnapshotRequested(project.gradle.startParameter.taskNames, iosResidentReloadTaskName(targetName)) &&
            project.providers.gradleProperty(PROP_IOS_RESIDENT_PRE_BUILD_SNAPSHOT).orNull?.trim() != "false",
        )
        task.optedIn.set(
          project.providers.gradleProperty(PROP_IOS_RESIDENT).map { it.trim().equals("true", ignoreCase = true) }.orElse(false),
        )
        task.addedPrivate.set(iosAddedPrivateEnabled(project))
        // The compile's own `sources`, KGP's filters applied. `@Internal`, so no edge to that compile; a KGP whose
        // compile is not a `KotlinCompileTool` leaves it empty, which the resident compile refuses by name.
        nativeTarget.compilations.findByName(KOTLIN_MAIN_COMPILATION_NAME)?.let { compilation ->
          val empty = project.objects.fileCollection()
          task.currentSources.from(
            compilation.compileTaskProvider.map {
              (it as? org.jetbrains.kotlin.gradle.tasks.KotlinCompileTool)?.sources ?: empty
            },
          )
          // The scope that compile writes its literal keys to, which the merge reads and keeps current.
          if (literalKeysScopedOf(project)) task.literalKeysScope.set(compilation.compileTaskProvider.name)
        }
      }
    }
  }

  /**
   * `hotswanReload<Target>Resident`: the Fast reload's configuration with the resident compile in place of the
   * module compile. It depends on that one task, so a save pays the unit compile and no Gradle compile of the
   * module; the delta inputs are wired with the dynamic cache ([iosResidentReloadTaskName] there), and a refused
   * unit makes it a named no-op the caller falls back from.
   */
  private fun registerIosResidentReloadForTarget(project: Project, targetName: String) {
    val name = iosResidentReloadTaskName(targetName)
    if (name in project.tasks.names) return
    project.tasks.register(name, HotReloadIosTask::class.java) { task ->
      task.description =
        "Hot-reloads a booted iOS-simulator app from a one-file compile of the changed sources, through the reload delta."
      task.dependsOn("hotswanIosResidentCompile" + targetName.replaceFirstChar { it.uppercaseChar() })
      task.baseName.set(IOS_FAST_RELOAD_BUILD_ID)
      task.udid.set(project.providers.gradleProperty(PROP_IOS_UDID))
      task.bundleId.set(resolveIosBundleIdProvider(project))
      task.projectRootPath.set(project.rootDir.path)
      task.manifestFile.set(project.layout.buildDirectory.file(OP_STREAM_MANIFEST_RELATIVE_PATH))
      task.baselineFingerprintFile.set(project.layout.buildDirectory.file("generated/hotswan-v2/$BASELINE_SHARD_FILE_NAME"))
      task.fastPathOnly.set(true)
      task.fullReloadTaskPath.set(project.path.removeSuffix(":") + ":" + iosReloadTaskName(targetName))
      task.fullReloadInThisBuild.set(
        project.providers.gradleProperty(PROP_IOS_BASE_NAME).map { it.isNotBlank() }.orElse(false),
      )
      task.residentRecordFile.set(
        project.layout.buildDirectory.file("hotswan-resident/$targetName/${IosResidentRecord.FILE_NAME}"),
      )
      task.residentInstant.set(
        project.providers.gradleProperty(PROP_IOS_RESIDENT_INSTANT).map { !it.trim().equals("false", ignoreCase = true) }.orElse(true),
      )
      task.addedPrivate.set(iosAddedPrivateEnabled(project))
    }
  }

  /**
   * Takes the pre-build manifest snapshot in a `doFirst` on the iOS simulator `main` compile, i.e. exactly when the
   * manifest is about to be overwritten, so a terminal user gets the seed the IDE writes before invoking Gradle.
   * Without it the edited module's shard cannot be seeded and the session's first save pays a full leg, whose warm
   * restart latches `delta-superseded` for the app process's life.
   *
   * Only a reload invocation takes the snapshot ([iosPreBuildSnapshotRequested]), but the action is attached to every
   * invocation and asks inside ([attachIosPreBuildManifestSnapshot]): Gradle counts actions in the up-to-date check
   * and cache key, so attaching it conditionally would flip each compile between two cache keys, and a resident save
   * reads the resulting rewritten klib as a recompiled dependency and refuses.
   */
  private fun registerIosPreBuildManifestSnapshot(
    project: Project,
    nativeTarget: KotlinNativeTarget,
    targetName: String,
  ) {
    val requested = iosPreBuildSnapshotRequested(
      project.gradle.startParameter.taskNames,
      iosFastReloadTaskName(targetName),
      iosReloadTaskName(targetName),
    )
    val manifestPath = project.layout.buildDirectory
      .file(OP_STREAM_MANIFEST_RELATIVE_PATH).get().asFile.path
    nativeTarget.compilations.getByName("main").compileTaskProvider.configure { compile ->
      attachIosPreBuildManifestSnapshot(compile, requested, manifestPath)
    }
  }

  /**
   * Adds `:interpreter-runtime-ios` as an `api` dependency and `export(...)`s it on the framework binaries of each iOS
   * target HotSwan publishes that runtime for. The Swift host calls
   * `HotSwanReloadContainerKt.hotSwanReloadContainerViewController(...)`, which resolves only if the container's ObjC
   * symbols are in the app's framework header, and Kotlin/Native puts a dependency's symbols there only when it is
   * exported. KGP validates every exported coordinate against the compilation's `api` dependencies, so the two halves
   * share one function and one predicate.
   *
   * Per target rather than `iosMain`: the runtime ships `iosArm64` and `iosSimulatorArm64` only (Compose Multiplatform
   * no longer publishes `iosX64`), and an `iosMainApi` dependency would make a consumer that still declares `iosX64()`
   * fail variant resolution. Unsupported targets are left untouched and reported by [warnUnsupportedIosTarget].
   * Kotlin/Native compiles the whole ancestor source-set closure into each target's `main` compilation, so `iosMain`
   * sources still see the runtime.
   *
   * The `export` applies to debug framework binaries only ([shouldExportIosRuntimeForBinary]), so a release header
   * carries no HotSwan symbol; a Swift host calling `HotSwanReloadContainerKt` directly must do so under `#if DEBUG`.
   * The `api` half stays compilation-wide because Kotlin/Native has one build-type-agnostic `main` compilation per
   * target; what reaches a release link is reported by [registerReleaseIosInstrumentationGate].
   *
   * Only called from the auto-add branch, so a consumer that declares the dependency and export manually is left
   * untouched. Native DSL types are referenced only inside `plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID)`.
   */
  private fun registerIosRuntimeAutoWire(project: Project) {
    // Only a Kotlin Multiplatform consumer supplies the native DSL types referenced below.
    project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN_ID) {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return@withId
      // The consumer's Kotlin decides which published runtime variant it can read; resolving it once,
      // here, keeps every target of this module on one coordinate. See [iosRuntimeVersionFor].
      val kotlinVersion = project.getKotlinPluginVersion()
      val runtimeVersion = iosRuntimeVersionFor(kotlinVersion, VERSION)
      // Likewise for Compose: once per module, from a constant in CMP's own plugin, so no configuration is
      // resolved. See [iosComposeSupportNote] for the supported range.
      iosComposeSupportNote(iosConsumerComposeVersion(javaClass.classLoader))
        ?.let { project.logger.warn(it) }
      targets.configureEach { target ->
        if (target.platformType != KotlinPlatformType.native) return@configureEach
        if (!target.name.lowercase().startsWith(IOS_TARGET_NAME_PREFIX)) return@configureEach
        // An iOS target HotSwan has no runtime variant for (today: `iosX64`). Wiring it would make the
        // module unresolvable; say so and leave the target exactly as the consumer wrote it.
        if (!isHotswanIosRuntimeTarget(target.platformType, target.name)) {
          warnUnsupportedIosTarget(project, target.name)
          return@configureEach
        }
        // A consumer Kotlin older than every published runtime variant. A KLIB carries an ABI version its reader
        // refuses when it is newer than its own, so wiring one it cannot read would break the module's compile.
        // Same contract as the target check above. See [iosRuntimeVersionFor].
        if (runtimeVersion == null) {
          warnUnsupportedIosKotlinVersion(project, target.name, kotlinVersion)
          return@configureEach
        }
        val iosCoords = "$ARTIFACT_GROUP_ID:$ARTIFACT_ID_INTERPRETER_RUNTIME_IOS:$runtimeVersion"
        val nativeTarget = target as? KotlinNativeTarget ?: return@configureEach
        // The `api` half, on this target's `main` compilation so it never reaches a sibling iOS target.
        nativeTarget.compilations.matching { it.name == KOTLIN_MAIN_COMPILATION_NAME }
          .configureEach { compilation ->
            compilation.defaultSourceSet.dependencies { api(iosCoords) }
          }
        // The `export` half, validated by KGP against the `api` dependency above at link time. Debug binaries
        // only ([shouldExportIosRuntimeForBinary]), so a release framework's ObjC surface stays free of the
        // reload runtime.
        nativeTarget.binaries.withType(Framework::class.java).configureEach { framework ->
          if (shouldExportIosRuntimeForBinary(framework.buildType)) {
            framework.export(iosCoords)
          }
        }
      }
    }
  }

  /**
   * Warns that this iOS module is instrumented alone when it is the kind of module a user applies HotSwan to
   * but not one propagation keys on.
   *
   * A module with an iOS target and no framework binary is either a Swift Export / SwiftPM app, whose Compose
   * UI modules would otherwise stay uninstrumented without a word, or an ordinary library, where the user
   * applied HotSwan on purpose or propagation did (then [PROPAGATED_MARKER] is set and this stays quiet).
   * Without the warning, every reload finds nothing to reload and the user would have to know that propagation
   * keys off `com.android.application` or a framework binary.
   */
  private fun warnIosEntryModuleWithoutPropagation(project: Project) {
    if (project.extensions.extraProperties.has(PROPAGATED_MARKER)) return
    // The settings plugin hands HotSwan to every Compose library, so this module is not alone.
    if (settingsPluginApplied(project)) return
    val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
      ?.targets ?: return
    if (targets.none { it is KotlinNativeTarget && it.name.lowercase().startsWith(IOS_TARGET_NAME_PREFIX) }) {
      return
    }
    project.logger.warn(
      "hotswan: ${project.path} declares an iOS target but no framework binary, so HotSwan instrumented " +
        "THIS MODULE ONLY — a reload will find nothing to reload in your other Compose modules. HotSwan " +
        "hands itself to a project's Compose libraries from the module that owns the app: an Android " +
        "`com.android.application` module, or a KMP module declaring `binaries.framework { }`. A Swift " +
        "Export / SwiftPM app has neither, so apply the plugin where your Compose UI lives, or add BOTH " +
        "of these to your ROOT build script: `plugins { id(\"" + PLUGIN_ID_FOR_MESSAGES + "\") apply " +
        "false }` — without it the block below fails with `Plugin with id … not found` — and " +
        "`subprojects { plugins.withId(\"org.jetbrains.compose\") { apply(plugin = \"" +
        PLUGIN_ID_FOR_MESSAGES + "\") } }`.",
    )
  }

  /**
   * Tells the consumer, once per target, that an iOS target has no HotSwan runtime and is therefore inert,
   * rather than leaving them to infer it from a reload that never fires.
   */
  private fun warnUnsupportedIosTarget(project: Project, targetName: String) {
    project.logger.warn(
      "hotswan: no iOS runtime is published for target '$targetName' " +
        "(Compose Multiplatform no longer ships an iosX64/Intel-simulator artifact), so HotSwan is " +
        "inert for it and that target builds unchanged. iOS hot reload runs on iosSimulatorArm64.",
    )
  }

  /**
   * Tells the consumer, once per target, that their Kotlin is older than every published variant of the iOS
   * runtime KLIB, so HotSwan left iOS alone. A consumer below the default line can still be served by its own
   * variant ([IOS_RUNTIME_QUALIFIED_KOTLIN_LINES]); only a Kotlin below every published line reaches here.
   *
   * Without this the consumer sees only Kotlin's own messages: a `w:` about an "incompatible ABI version" on a
   * path inside the Gradle cache, then a misleading `e:` claiming it "Could not find" that same file. Neither
   * mentions HotSwan.
   */
  private fun warnUnsupportedIosKotlinVersion(
    project: Project,
    targetName: String,
    kotlinVersion: String,
  ) {
    val supportedLines = (
      IOS_RUNTIME_QUALIFIED_KOTLIN_LINES.keys +
        "$MIN_IOS_RUNTIME_KOTLIN_MAJOR.$MIN_IOS_RUNTIME_KOTLIN_MINOR+"
      ).sorted().joinToString(", ")
    project.logger.warn(
      "hotswan: the iOS reload runtime is a Kotlin/Native KLIB, and a KLIB cannot be read by a compiler " +
        "older than the one that built it, so HotSwan publishes one per Kotlin line — $supportedLines. " +
        "This project is on Kotlin $kotlinVersion, which no published variant serves, so the runtime was " +
        "NOT wired into this module. HotSwan is inert for iOS target '$targetName' and that target builds " +
        "exactly as it did before the plugin was applied — Android and Desktop hot reload are unaffected. " +
        "To enable iOS hot reload, move this project to one of: $supportedLines.",
    )
  }

  /**
   * The app bundle id for iOS delivery: `-PhotswanIosBundleId` (the IDE's per-reload value), then the
   * `hotswan.iosBundleId` Gradle property, then `hotSwanCompiler { iosBundleId }`. If all are absent, the
   * delivery task fails at execution with a clear message.
   */
  private fun resolveIosBundleIdProvider(project: Project): Provider<String> {
    var provider = project.providers.gradleProperty(PROP_IOS_BUNDLE_ID)
      .orElse(project.providers.gradleProperty(PROP_IOS_BUNDLE_ID_DOTTED))
    val extension = project.extensions.findByType(InterpreterExtension::class.java)
    if (extension != null) provider = provider.orElse(extension.iosBundleId)
    return provider
  }

  /**
   * Registers `captureAllPreviews` on the app module: it drives the device through every `@Preview`, captures each
   * with `adb shell screencap` into [PreviewExtension.outputDir], and emits an HTML catalog. `applicationId` is read
   * from AGP's `android.defaultConfig` by reflection when possible.
   *
   * Requires the opt-in `:preview` AAR on the debug configuration
   * (`debugImplementation("com.github.skydoves.compose.hotswan:preview:<version>")`); without it each preview fails
   * with "Activity does not exist" for `HotSwanPreviewActivity`.
   */
  private fun registerCapturePreviewsTask(appProject: Project) {
    appProject.tasks.register("captureAllPreviews", CapturePreviewsTask::class.java) { task ->
      task.projectRootDir.set(appProject.rootDir.absolutePath)
      // Optional tag filter: `-Photswan.preview.tags=a,b` captures only previews whose
      // `@PreviewScreenshot(tags = [...])`, declared or inherited from a multipreview annotation, includes any
      // of these labels. Empty captures everything.
      val tagFilter = appProject.providers.gradleProperty("hotswan.preview.tags").orNull
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
      task.tags.convention(tagFilter)
      val ext = appProject.extensions.findByType(InterpreterExtension::class.java)
      if (ext != null) {
        task.outputDir.set(ext.preview.outputDir)
        task.renderDelayMs.set(ext.preview.renderDelayMs)
        task.sdkMode.set(ext.preview.sdkModeEnabled)
        task.demoMode.set(ext.preview.demoMode)
      }
      // Auto-detect applicationId from AGP's defaultConfig at configuration time.
      // Reflection so we don't take a hard compile-time dep on AGP DSL types here
      // (the task itself stays AGP-version-agnostic).
      try {
        val androidExt = appProject.extensions.findByName("android")
        if (androidExt != null) {
          val defaultConfig = androidExt.javaClass.getMethod("getDefaultConfig").invoke(androidExt)
          val appId = defaultConfig.javaClass.getMethod("getApplicationId").invoke(defaultConfig) as? String
          if (!appId.isNullOrEmpty()) task.applicationId = appId
        }
      } catch (_: Exception) {}
    }
  }

  /**
   * Applies this plugin to every Compose library subproject of the root project, so the consumer declares HotSwan
   * once: `com.android.library`, `com.android.kotlin.multiplatform.library`, and pure-KMP Compose libraries without
   * AGP (see [registerPropagationTarget]). `withPlugin` callbacks fire whether those plugins are applied before or
   * after registration. Subprojects that already apply HotSwan keep their own configuration.
   *
   * Only called from a module that owns the app (the `com.android.application` callback, or the KMP module declaring
   * the iOS `binaries.framework { }`, see [ownsIosFrameworkBinary]); [claimPropagationOnce] admits the first per build.
   *
   * Under `org.gradle.configureondemand=true` the IDE invokes only `:app:hotReload<V>`, which has no task edge to the
   * libraries, so they would never be configured and their artifacts would not exist.
   * [Project.evaluationDependsOn], run from the app's `whenEvaluated`, forces them to be configured without
   * serializing a foreign `Project` into the configuration cache.
   */
  private fun propagateToSubprojects(appProject: Project) {
    // Isolated projects forbids configuring another project, so the hand-off belongs to the settings plugin there.
    // Before the once-per-build claim: every app module (a second application, or the Android app when the iOS
    // module claimed first) must carry the note on its own reloads.
    if (IsolatedProjects.active(appProject)) {
      if (!settingsPluginApplied(appProject)) markIsolatedWithoutSettingsPlugin(appProject)
      return
    }
    // At most one propagation per build, as a correctness guard: with both an Android application module and an
    // iOS framework-owning module, two `evaluationDependsOn` walks would each reach the other module mid-walk,
    // and Gradle would throw `CircularReferenceException`. Both sources apply the plugin to the same set by the
    // same rule, so first-wins loses nothing.
    if (!claimPropagationOnce(appProject)) return
    // Paths of the subprojects this propagation applied the plugin to. Only these can be hidden by
    // configure-on-demand; a module that already had the plugin has its own route. Synchronized because Gradle
    // may configure projects in parallel. See [configureOnDemandBlindSpotWarning].
    val propagationApplied: MutableSet<String> =
      java.util.Collections.synchronizedSet(linkedSetOf<String>())
    // Android modules Gradle configured before this one: see [lateAndroidTargetsWarning].
    val lateAndroidTargets: MutableSet<String> =
      java.util.Collections.synchronizedSet(sortedSetOf<String>())
    // Read when the reload runs (or when the configuration cache is written), after `evaluationDependsOn` below has
    // configured every module, so the set is final.
    appProject.tasks.withType(HotReloadTask::class.java).configureEach { task ->
      task.lateAndroidModules.set(appProject.provider { synchronized(lateAndroidTargets) { lateAndroidTargets.toList() } })
    }
    appProject.rootProject.subprojects { sub ->
      if (sub == appProject) return@subprojects
      // Which modules: the three Compose-library shapes, gated on Compose. See [registerPropagationTarget].
      registerPropagationTarget(sub) {
        if (!sub.plugins.hasPlugin(InterpreterCompilerGradlePlugin::class.java)) {
          // A module that applied HotSwan itself from another classloader (no root `apply false`) is already
          // wired; [claimApplyOnce]'s marker is the only cross-classloader sign of that.
          if (sub.extensions.extraProperties.has(APPLIED_MARKER_KEY)) return@registerPropagationTarget
          // Decided before the apply: AGP rejects `onVariants` once a module is configured, and a module that got
          // the compiler plugin without its variant wiring would ship instrumented code without the runtime's
          // baseline. Skipping keeps the sync alive (#24); the warning below says how to include it.
          if (hasAndroidPlugin(sub)) {
            val closed = AndroidVariantWiring.variantApiClosedReason(sub)
            if (closed != null) {
              lateAndroidTargets += "${sub.path} ($closed)"
              return@registerPropagationTarget
            }
          }
          // Marks this module as reached by propagation, so it does not also warn that it is instrumented
          // alone ([warnIosEntryModuleWithoutPropagation]). Must be set before the apply: the warning is
          // decided inside `apply()` via `whenEvaluated`, which runs inline on an already-evaluated project
          // (the normal case for propagation). The two statements stay adjacent, as
          // [ConfigureOnDemandBlindSpotTest] pins.
          sub.extensions.extraProperties.set(PROPAGATED_MARKER, true)
          sub.pluginManager.apply(InterpreterCompilerGradlePlugin::class.java)
          propagationApplied += sub.path
        }
      }
    }
    // Force every subproject to be configured at the app's configuration time, so the `withPlugin` callbacks
    // above fire and every library's artifacts exist even under `configureondemand=true` when only
    // `:app:hotReload<V>` is invoked. `evaluationDependsOn` is configuration-cache safe, a no-op for an
    // already-configured project, and adds no task dependency, so the `assembleDebug` task graph is unchanged.
    // A library never calls back into the app (propagation runs only from the app path), so there is no
    // circular-evaluation hazard.
    appProject.whenEvaluated {
      appProject.rootProject.subprojects.forEach { sub ->
        if (sub == appProject) return@forEach
        try {
          appProject.evaluationDependsOn(sub.path)
        } catch (e: Exception) {
          // An unconfigurable project must never break the consumer's build: that subproject's cross-module
          // facade simply won't be wired, with one actionable warning.
          appProject.logger.warn(
            "[HotSwan v2] Could not force-configure ${sub.path} for cross-module " +
              "hot-reload wiring (${e.javaClass.simpleName}: ${e.message}). A " +
              "top-level `val`/facade edit in that module may not hot-reload " +
              "until it is configured by another task. This is non-fatal.",
          )
        }
      }
      // Run the blind-spot check after the walk, so every propagated subproject has finished evaluating and
      // its plugin set is final. See [configureOnDemandBlindSpotWarning].
      configureOnDemandBlindSpotWarning(
        configureOnDemand = appProject.gradle.startParameter.isConfigureOnDemand,
        applierPath = appProject.path,
        hiddenModules = hiddenByConfigureOnDemand(appProject, propagationApplied),
      )?.let { appProject.logger.warn(it) }
      lateAndroidTargetsWarning(
        applierPath = appProject.path,
        lateModules = synchronized(lateAndroidTargets) { lateAndroidTargets.toList() },
      )?.let { appProject.logger.warn(it) }
    }
  }

  /**
   * The modules [propagateToSubprojects] applied the plugin to that a targeted invocation would silently lose,
   * sorted.
   *
   * Only Kotlin Multiplatform modules: clients invoke tasks on them directly (Xcode's build phase,
   * `assemble<Name>XCFramework`, the IDE's iOS prewarm `:<shared>:compileKotlinIosSimulatorArm64`, a Desktop
   * `run`). A plain `com.android.library` is only built as a dependency of the app (the Android reload client
   * invokes `:app:hotReload<V>` on the applier), so warning about it would be noise.
   *
   * Modules whose own build script asks for HotSwan are excluded, since they are covered without the app. The
   * probe is textual because Gradle records no applier identity; see [buildScriptRequestsHotSwan].
   */
  private fun hiddenByConfigureOnDemand(
    appProject: Project,
    propagationApplied: Set<String>,
  ): List<String> = synchronized(propagationApplied) { propagationApplied.toList() }
    .mapNotNull { path -> appProject.rootProject.findProject(path) }
    .filter { sub ->
      isHiddenByConfigureOnDemand(
        isMultiplatform = sub.plugins.hasPlugin(KOTLIN_MULTIPLATFORM_PLUGIN_ID),
        buildScriptText = readBuildScript(sub),
      )
    }
    .map { sub -> sub.path }
    .sorted()

  /**
   * The build script's text, or `null` when there is none or it cannot be read, which
   * [isHiddenByConfigureOnDemand] treats as "not covered": a module we cannot read is a module we cannot clear.
   */
  private fun readBuildScript(sub: Project): String? = try {
    sub.buildFile.takeIf { it.isFile }?.readText()
  } catch (_: Exception) {
    null
  }

  /** Whether the settings plugin is applied to this build; it records itself under its own id. */
  private fun settingsPluginApplied(project: Project): Boolean = BuildScope.settingsPluginVersion(project) != null

  /**
   * `true` for the first caller of [propagateToSubprojects] in this build, `false` for every later one. Keyed on
   * the build's `Gradle` extra properties: classloader-neutral, so it holds even when two modules loaded this plugin
   * under different classloaders. Only reached without isolated projects, where a project may read them (from
   * Gradle 9.7 isolated projects rejects it; see [BuildScope]).
   */
  private fun claimPropagationOnce(appProject: Project): Boolean {
    val store = appProject.gradle.extensions.extraProperties
    synchronized(store) {
      if (store.has(PROPAGATION_CLAIM_KEY)) return false
      store.set(PROPAGATION_CLAIM_KEY, appProject.path)
      return true
    }
  }

  /**
   * Makes [AndroidVariantWiring.wireClassTransform] fire once per `apply()`, however many AGP plugin-id
   * callbacks resolve. Defensive against an AGP that applies both `com.android.base` and
   * `com.android.kotlin.multiplatform.library` to one module (mutually exclusive today).
   */
  private class WireGuard {
    private var fired = false
    fun fire(): Boolean = if (fired) {
      false
    } else {
      fired = true
      true
    }
  }

  // Every AGP-typed variant callback (`compilationNameForVariant`, `wireClassTransform`, `shouldFloorMinSdk`,
  // `floorMinSdkForInstrumentedVariants`) has exactly one home, [AndroidVariantWiring]. Do not add a copy here:
  // a duplicate is unreachable, so fixes applied to it never run, and `AppIdentityWiringTest` fails if an AGP
  // variant callback reappears here. An AGP type in any member this class declares is also a load-time
  // hazard, because Gradle decorates a plugin via `getDeclaredMethods()`; see [AndroidVariantWiring].

  /**
   * Like [Project.afterEvaluate], but runs the action inline when the project has already been evaluated
   * (common for propagated subprojects and convention-plugin setups), where `afterEvaluate` is ignored or throws.
   */
  private fun Project.whenEvaluated(action: Project.() -> Unit) {
    if (state.executed) {
      action()
      return
    }
    // During this project's own `afterEvaluate` phase `executed` is still false, yet Gradle refuses another
    // registration (`Project#afterEvaluate(Action) ... cannot be executed in the current context`). Running
    // inline is correct there: the build script has finished, which is all the caller waits for.
    try {
      afterEvaluate { action() }
    } catch (_: IllegalStateException) {
      action()
    } catch (_: org.gradle.api.InvalidUserCodeException) {
      action()
    }
  }

  /**
   * `true` if the project already declares `:interpreter-runtime` on any configuration, as the published GAV or
   * as `project(":interpreter-runtime")` (both surface as a `Dependency` named `interpreter-runtime`). Every
   * configuration is checked so a consumer's `debugImplementation`, `runtimeOnly` or flavor-scoped declaration
   * also suppresses the auto-add instead of producing a duplicate node.
   */
  private fun alreadyHasInterpreterRuntime(project: Project): Boolean =
    project.configurations.any { config ->
      config.dependencies.any { it.name == ARTIFACT_ID_INTERPRETER_RUNTIME }
    }

  /** JVM analogue of [alreadyHasInterpreterRuntime] for `:interpreter-runtime-core`. */
  private fun alreadyHasInterpreterRuntimeCore(project: Project): Boolean =
    project.configurations.any { config ->
      config.dependencies.any { it.name == ARTIFACT_ID_INTERPRETER_RUNTIME_CORE }
    }

  /** iOS analogue of [alreadyHasInterpreterRuntime] for `:interpreter-runtime-ios`. */
  private fun alreadyHasInterpreterRuntimeIos(project: Project): Boolean =
    project.configurations.any { config ->
      config.dependencies.any { it.name == ARTIFACT_ID_INTERPRETER_RUNTIME_IOS }
    }

  /**
   * Plugin id the compiler-side plugin
   * ([InterpreterCompilerPluginRegistrar][com.skydoves.compose.hotswan.interpreter.compiler.InterpreterCompilerPluginRegistrar])
   * registers under. Must match
   * [INTERPRETER_COMPILER_PLUGIN_ID][com.skydoves.compose.hotswan.interpreter.compiler.INTERPRETER_COMPILER_PLUGIN_ID]
   * exactly: kotlinc keys plugin options by this id.
   */
  override fun getCompilerPluginId(): String = COMPILER_PLUGIN_ID

  /**
   * Maven coordinates of the compiler-side plugin artifact, which KGP adds to each compilation's
   * `kotlinCompilerPluginClasspath`. In a composite build (`includeBuild(...)` of the HotSwan sources), Gradle
   * substitutes the project dependency automatically.
   */
  override fun getPluginArtifact(): SubpluginArtifact = SubpluginArtifact(
    groupId = ARTIFACT_GROUP_ID,
    artifactId = ARTIFACT_ID_INTERPRETER_COMPILER,
    version = VERSION,
  )

  /**
   * Passes the consumer's [InterpreterExtension] settings to the compiler plugin as [SubpluginOption]s, which
   * [InterpreterCommandLineProcessor][com.skydoves.compose.hotswan.interpreter.compiler.InterpreterCommandLineProcessor]
   * declares as `CliOption`s, and registers the per-compilation bytecode tasks.
   */
  override fun applyToCompilation(
    kotlinCompilation: KotlinCompilation<*>,
  ): Provider<List<SubpluginOption>> {
    val project = kotlinCompilation.target.project
    // Defensive for the classloader-split duplicate ([isApplicable] already returns false for it): a copy whose
    // extension is not registered contributes nothing instead of throwing UnknownDomainObjectException.
    val extension = project.extensions.findByType(InterpreterExtension::class.java)
      ?: return project.provider { emptyList() }

    // Registers a per-compilation `extract<Variant>InterpClasses` task that runs after the Kotlin compile and
    // ASM-rewrites the emitted `Foo_INTERP.class` files into `Foo.class`-keyed output under
    // `build/hotswan-v2/interp/`, which the IDE plugin ships to the device. Inputs come from
    // `compileTaskProvider.flatMap { it.destinationDirectory }`, so no AGP / kotlin-jvm / KMP specific
    // `build/intermediates/...` path is hardcoded.
    val variantSuffix = compilationTaskSuffix(
      kotlinCompilation.target.platformType,
      kotlinCompilation.target.name,
      kotlinCompilation.compilationName,
    )
    // A KMP module's `jvm()` and `androidTarget` main compilations are both named "main", so keying the output
    // dirs by compilation name would make the two platforms' tasks write to the same directory. JVM paths are
    // keyed by the unique task suffix instead; Android keeps `dirKey == compilationName`. JVM consumers read
    // these via `flatMap` task providers, so they follow the relocated dirs and their implicit dependencies.
    val dirKey = if (kotlinCompilation.target.platformType == KotlinPlatformType.jvm) {
      variantSuffix
    } else {
      kotlinCompilation.compilationName
    }
    val extractTaskName = "extract${variantSuffix}InterpClasses"
    // Idempotent: under KMP configuration ordering `applyToCompilation` can be re-entered for the same
    // compilation (the app's `evaluationDependsOn(lib)` force-configures a library whose jvm `main` compilation
    // finalizes late). Re-registering would throw DuplicateTaskException, so reuse the registered provider. The
    // literal-keys output is declared on the first entry only, for the same reason.
    val literalKeysScope = kotlinCompilation.compileTaskProvider.name.takeIf { literalKeysScopedOf(project) }
    val extractTask = if (extractTaskName in project.tasks.names) {
      project.tasks.named(extractTaskName, BytecodeExtractorTask::class.java)
    } else {
      literalKeysScope?.let { scope -> kotlinCompilation.compileTaskProvider.configure { declareLiteralKeysScope(project, it, scope) } }
      project.tasks.register(extractTaskName, BytecodeExtractorTask::class.java) { task ->
        task.dependsOn(kotlinCompilation.compileTaskProvider)
        // The compile task's output files, whichever compile task variant is wired in (AGP, kotlin-jvm or KMP).
        // `map` defers resolution to task configuration, keeping the wiring cacheable.
        task.sourceClassDirs.from(
          kotlinCompilation.compileTaskProvider.map { it.outputs.files },
        )
        task.outputDir.convention(
          project.layout.buildDirectory.dir("hotswan-v2/interp/$dirKey"),
        )
        // Verbatim user-package classes with no `_INTERP` sibling: brand-new top-level `object` / `enum` /
        // `sealed` declarations and nested, member or `$N` classes. Wired only into [HotReloadTask.classDirs].
        // [PackageInterpAssetsTask] digests it but never packages its bytes: registering them at install would
        // break the identity of DEX-resident classes, so the runtime's ART probe filters duplicates on push.
        task.extraUserClassesOutputDir.convention(
          project.layout.buildDirectory.dir("hotswan-v2/interp-userclasses/$dirKey"),
        )
        // Cross-build original-shape fingerprint store. Not under the extract `outputDir`, which is deleted at
        // task start and would wipe the previous build's shapes before the compare; its own directory also keeps
        // it out of the `.class`-only push payload.
        task.shapeFingerprintFile.convention(
          project.layout.buildDirectory.file(
            "hotswan-v2/shape-fingerprint/$dirKey.txt",
          ),
        )
        // Changed-only cross-module facade mirror. The application module's `hotReload<V>` aggregates every
        // propagated subproject's `interp-crossmodule/<compilation>/`, so a cross-module top-level `val` edit
        // reaches the device without shipping that module's unchanged R-referencing containers. Its fingerprint
        // lives outside the extract `outputDir` so it survives between builds.
        task.crossModuleChangedOutputDir.convention(
          project.layout.buildDirectory.dir(
            "hotswan-v2/interp-crossmodule/$dirKey",
          ),
        )
        // `-Photswan.incrementalMirror=false` rebuilds the mirror whole.
        task.incrementalMirror.convention(
          project.providers.gradleProperty("hotswan.incrementalMirror")
            .map { it.trim().lowercase() !in setOf("false", "0", "off", "no") }
            .orElse(true),
        )
        task.emittedFingerprintFile.convention(
          project.layout.buildDirectory.file(
            "hotswan-v2/emitted-fingerprint/$dirKey.txt",
          ),
        )
        // Cross-build merged-bytes cache, outside the wiped `outputDir`, so it survives the reload loop.
        task.mergeCacheDir.convention(
          project.layout.buildDirectory.dir(
            "hotswan-v2/merge-cache/$dirKey",
          ),
        )
        task.versionName.convention(
          project.provider {
            // `project.version` is "unspecified" when the consumer has not set one. The manifest's `version:`
            // line is for diagnostics and cache-dir disambiguation, so fall back to "0" instead.
            project.version.toString().takeIf { it != "unspecified" } ?: "0"
          },
        )
        task.interpClassSuffix.convention("_INTERP")
      }
    }

    // Publish this compilation's `interp-crossmodule/<comp>/` mirror as an artifact ([CrossModuleArtifacts]): the
    // module that pushes resolves it like a dependency, which carries the extract task with it and never reads this
    // project's model, so it holds under isolated projects. Each leg is its own channel, so neither leg of a
    // dual-target module is ever handed the other's bytecode (a KMP `jvm()` compilation is also named "main").
    val mirrorLeg = crossModuleLegFor(kotlinCompilation.target.platformType)
    if (mirrorLeg != null) {
      CrossModuleArtifacts.publish(
        project = project,
        leg = mirrorLeg,
        targetName = kotlinCompilation.target.name,
        compilationName = kotlinCompilation.compilationName,
        extractTask = extractTask,
        mirror = extractTask.flatMap { it.crossModuleChangedOutputDir },
      )
      // The desktop leg scopes by what only tests reach ([desktopTestOnlyProjectPaths]), and a module's test
      // dependencies can only be read here, in the module itself.
      if (mirrorLeg == CrossModuleLeg.JVM) {
        CrossModuleArtifacts.publishTestEdges(project, testClasspathNameOf(kotlinCompilation))
      }
    }

    // Emits `-keep class <fqn>` R8/ProGuard rules for every user class that received an `_INTERP` sibling, read
    // from the extract task's manifest. Consumers reference the output in their `proguardFiles(...)`.
    if ("emit${variantSuffix}KeepRules" !in project.tasks.names) {
      project.tasks.register(
        "emit${variantSuffix}KeepRules",
        KeepRuleEmitterTask::class.java,
      ) { task ->
        task.dependsOn(extractTask)
        task.interpManifestFile.convention(
          extractTask.flatMap { it.outputDir.file("manifest.txt") },
        )
        task.outputFile.convention(
          project.layout.buildDirectory.file("hotswan-v2/consumer-rules/$dirKey/consumer-rules.pro"),
        )
      }
    }

    // Rewrites coroutine-impl subclasses (`Foo$method$1 extends SuspendLambda`) so `invokeSuspend` dispatches
    // through `Interpreter.dispatch`, and ships the originals to a side dir for the runtime ClassTable. Gated by
    // `dispatchRewriteEnabled`. Writes side dirs only; `HotswanClassTransformTask` (wired in
    // `AndroidVariantWiring`) puts the rewritten classes into the APK.
    val shimRewriteTaskName = "rewrite${variantSuffix}SuspendLambdaShims"
    val shimRewriteTask = if (shimRewriteTaskName in project.tasks.names) {
      project.tasks.named(shimRewriteTaskName, SuspendLambdaShimRewriteTask::class.java)
    } else {
      project.tasks.register(
        shimRewriteTaskName,
        SuspendLambdaShimRewriteTask::class.java,
      ) { task ->
        task.dependsOn(kotlinCompilation.compileTaskProvider)
        task.sourceClassDirs.from(
          kotlinCompilation.compileTaskProvider.map { it.outputs.files },
        )
        task.shimRewriteEnabled.convention(project.provider { extension.dispatchRewriteEnabled.get() })
        task.originalsOutputDir.convention(
          project.layout.buildDirectory.dir("hotswan-v2/interp-coroutine/$dirKey"),
        )
        task.rewrittenOutputDir.convention(
          project.layout.buildDirectory.dir("hotswan-v2/coroutine-shim/$dirKey"),
        )
      }
    }

    // `hotReload<Variant>` pushes the extracted interp baseline (the `extract<V>InterpClasses` siblings and the
    // `rewrite<V>SuspendLambdaShims` originals, exactly what PackageInterpAssetsTask bundles into the APK) to a
    // running app over the HotSwanV2Server socket. Always registered; a no-op when the dirs are empty.
    // JetBrains Compose Hot Reload also registers `hotReload<jvmCompilation>` (e.g. `hotReloadJvmMain`), so the
    // JVM target's task is namespaced `hotswanReload...`; Android keeps `hotReload<Variant>` (e.g. `hotReloadDebug`).
    val isJvmDesktop = kotlinCompilation.target.platformType == KotlinPlatformType.jvm
    val hotReloadTaskName = if (isJvmDesktop) "hotswanReload$variantSuffix" else "hotReload$variantSuffix"
    if (hotReloadTaskName !in project.tasks.names) {
      project.tasks.register(hotReloadTaskName, HotReloadTask::class.java) { task ->
        task.lateAndroidModules.convention(emptyList())
        task.handOffNote.convention("")
        task.dependsOn(extractTask, shimRewriteTask)
        // Gate the push on the cheap `@Composable` sibling-shape check, which catches a dispatch-stub class
        // without an `_INTERP` sibling (a stale incremental compile) before a broken baseline reaches the app.
        // A string dependency, so the lazy registration order below does not matter.
        task.dependsOn("verify${variantSuffix}ComposableSiblingShape")
        task.classDirs.from(
          extractTask.flatMap { it.outputDir },
          shimRewriteTask.flatMap { it.originalsOutputDir },
          // Brand-new user-package classes without an `_INTERP` sibling; the runtime's
          // `ClassTable.artClassProbe` skips DEX-resident duplicates on register.
          extractTask.flatMap { it.extraUserClassesOutputDir },
        )
        // Cross-module facade delivery. Only the application module's `hotReload<V>` aggregates other modules: a
        // library edit (e.g. a `val` in `:core:designsystem` read by a `:feature:home` composable) builds a fresh
        // file facade that no other push would collect. Each propagated subproject's changed-only
        // `interp-crossmodule/<comp>/` mirror ([BytecodeExtractorTask.crossModuleChangedOutputDir]) holds only
        // classes changed since the last confirmed push, so a top-level `val` edit ships only `<File>Kt` and never
        // an unchanged R-referencing container.
        //
        // The mirrors arrive as resolved artifacts ([CrossModuleArtifacts]), never through another project's model,
        // and carry their extract tasks, so an isolated `:app:hotReload<V>` invocation still recompiles and
        // re-extracts the edited library first. Lazy, so `assembleDebug` is unaffected.
        if (project.pluginManager.hasPlugin(ANDROID_APPLICATION_PLUGIN_ID)) {
          // Only the modules this app variant loads, matched to it the way AGP matches them (build type, flavors), so
          // a module that merely exists in the build (a test-support module reached only from `commonTest`) is never
          // a compile dependency of the reload. See [wireAndroidCrossModuleAggregation].
          wireAndroidCrossModuleAggregation(
            project = project,
            task = task,
            compilationName = kotlinCompilation.compilationName,
            // Runtime first, compile as the fallback: a reload asks what the running app loads.
            classpathConfigurationNames = listOfNotNull(
              kotlinCompilation.runtimeDependencyConfigurationName,
              kotlinCompilation.compileDependencyConfigurationName,
            ),
          )
        }
        // The same aggregation for the desktop leg. Without it `hotswanReload<Jvm>Main` pushes only this module's
        // own output, so on a KMP app (UI in `feature:*` / `core:*` / a shared module, with a thin `jvm()` `main()`
        // module) an edit elsewhere never reaches the running desktop app. There is no app module to gate on: the
        // desktop server is in-process on a fixed port and the IDE routes each edit to the file's own `jvm()`
        // module, so every jvm module may push and every one aggregates. A pusher-keyed dependency filter would
        // be the wrong shape (see [wireDesktopCrossModuleAggregation]). Modules reached only from some module's
        // test classpath are excluded build-wide ([desktopTestOnlyProjectPaths]).
        if (isJvmDesktop) {
          wireDesktopCrossModuleAggregation(
            project = project,
            task = task,
            classpathName = kotlinCompilation.runtimeDependencyConfigurationName,
            testClasspathName = testClasspathNameOf(kotlinCompilation),
          )
        }
        // The extractor's cross-build incompatible-shape marker, in the extract `outputDir` (recreated each build,
        // so never stale). When present, the task fails with `RESTART_REQUIRED`, which the IDE plugin turns into
        // a process restart.
        task.restartMarkerFile.convention(
          extractTask.flatMap { it.outputDir.file("restart-required.txt") },
        )
        // This module's own changed-only mirror and its pending/committed emitted fingerprint.
        // [HotReloadTask.push] reads the committed fingerprint to drop own classes already delivered, pushing only
        // the changed set. Wired for every module's task.
        task.appOwnFingerprintDir.convention(
          extractTask.flatMap { it.crossModuleChangedOutputDir },
        )
        task.host.convention("127.0.0.1")
        // Which app, for every module's task. `expectedApplicationIds` is authorisation: every applicationId this
        // build installs. The push refuses anything else, because a port is not an identity (a library task has no
        // appId, and `files/hotswan_v2_port` can outlive its process). Resolved lazily; only plain Strings reach the
        // configuration cache. `applicationId` deliberately gets no convention here: a library push is addressed at
        // push time from the identity the app reports, which also works with several application modules. Kept in
        // [wireExpectedApplicationIds] so it is testable with [wireApplicationIdentity] (`AppIdentityWiringTest`).
        wireExpectedApplicationIds(project, task)
        // JVM desktop uses its own default port, 8621: an adb-forwarded Android server holds host 8601 and
        // HotSwanV2Server port-scans 8601..8620, so the desktop server sits above that window and both can run and
        // reload at once. Literals avoid a `:protocol` dependency; keep them in sync with
        // `Protocol.DEFAULT_DESKTOP_PORT` (8621) and `DEFAULT_INTERPRETER_PORT` (8601).
        task.port.convention(if (isJvmDesktop) 8621 else 8601)
        // The IDE discovers the app's real device server port with `-s <serial>` and passes it as
        // `-PhotswanDevicePort=<p>` only when it is not the default (another HotSwan app took 8601, so this app's
        // server moved to 8603 or similar). Setting `port` away from 8601 turns the task's own `discoveryActive`
        // off, so it uses exactly that port and `androidLocalForwardPort(p)` matches the IDE's forward, instead
        // of relying on its own discovery, which can diverge when the Gradle daemon cannot see `ANDROID_SERIAL`.
        // When absent, the task self-discovers and the command line and configuration-cache entry are unchanged.
        //
        // Android only: the same HotReloadTask class backs the desktop reload, and a simultaneous
        // Android + desktop reload runs both tasks in one Gradle invocation, so applying the property to the
        // desktop task would clobber its in-process port 8621.
        if (!isJvmDesktop) {
          // A Gradle property, not `findProperty`: that one falls back to the parent project's properties, which
          // isolated projects forbids. The IDE passes these with `-P`.
          project.providers.gradleProperty("hotswanDevicePort").orNull?.trim()?.toIntOrNull()
            ?.let { task.port.set(it) }
        }
        // Android bridges 127.0.0.1 to the device via adb; JVM-desktop connects to the in-process
        // server directly (no device / no adb on PATH).
        task.useAdbForwarding.convention(!isJvmDesktop)
        // A constant buildId is correct: the server's buildId guard latches only on a change within one live
        // process, and `adb install -r` starts a fresh process. Override with `-PhotswanBuildId=...`.
        task.buildId.convention(
          project.providers.gradleProperty("hotswanBuildId").orNull ?: "hotswan-gradle-dev",
        )
        task.compilerPluginVersion.convention(VERSION)
        task.readTimeoutMs.convention(60_000)
        // `none` (state-preserving: forceRecomposeScopes only) by default; `-PhotswanGroupKeys=auto`
        // (or a `k1,k2,…` list) opts into invalidateGroupsWithKey for structural edits.
        task.groupKeys.convention(project.providers.gradleProperty("hotswanGroupKeys").orNull ?: "none")
      }
    }

    // Rewrite-parity gate: asserts every coroutine-impl subclass the shim rewrite produced has its
    // `invokeSuspend(Object)Object` body dispatching through `Interpreter.dispatch`, and fails the build on any
    // miss. Up to date when its inputs are unchanged; report at `build/hotswan-v2/coroutine-shim-report/<variant>/report.txt`.
    val verifyTaskName = "verify${variantSuffix}SuspendShimRewrite"
    val verifyTask = if (verifyTaskName in project.tasks.names) {
      project.tasks.named(verifyTaskName, VerifySuspendShimRewriteTask::class.java)
    } else {
      project.tasks.register(
        verifyTaskName,
        VerifySuspendShimRewriteTask::class.java,
      ) { task ->
        task.dependsOn(shimRewriteTask)
        task.rewrittenInputDir.convention(shimRewriteTask.flatMap { it.rewrittenOutputDir })
        task.report.convention(
          project.layout.buildDirectory.file("hotswan-v2/coroutine-shim-report/$dirKey/report.txt"),
        )
      }
    }
    // `@Composable` sibling-copy gate: asserts that `@Composable` user methods are dispatch stubs in the compiled
    // `Foo.class` and keep their original bodies in the `Foo_INTERP` sibling. Catches a regression a green
    // `assembleDebug` would not (for example a `$composer` skip that drops the sibling).
    val verifyComposableTaskName = "verify${variantSuffix}ComposableSiblingShape"
    val verifyComposableTask = if (verifyComposableTaskName in project.tasks.names) {
      project.tasks.named(verifyComposableTaskName, VerifyComposableSiblingTask::class.java)
    } else {
      project.tasks.register(
        verifyComposableTaskName,
        VerifyComposableSiblingTask::class.java,
      ) { task ->
        task.dependsOn(extractTask)
        task.compiledClassDirs.from(kotlinCompilation.compileTaskProvider.map { it.outputs.files })
        task.extractedInterpDir.convention(extractTask.flatMap { it.outputDir })
        task.report.convention(
          project.layout.buildDirectory.file("hotswan-v2/composable-sibling-report/$dirKey/report.txt"),
        )
      }
    }

    // JVM desktop: package the extracted baseline and its enumeration index into the compilation's
    // `processResources`, so the desktop runtime's `ClasspathBytesSource` reads it via `getResourceAsStream`.
    // Android ships the baseline as APK assets through `wireClassTransform`'s [PackageInterpAssetsTask].
    // Idempotent for re-entry via propagateToSubprojects.
    if (kotlinCompilation.target.platformType == KotlinPlatformType.jvm) {
      val packageJvmTaskName = "package${variantSuffix}InterpAssets"
      val packageJvmTask = if (packageJvmTaskName in project.tasks.names) {
        project.tasks.named(packageJvmTaskName, PackageInterpAssetsTaskJvm::class.java)
      } else {
        project.tasks.register(packageJvmTaskName, PackageInterpAssetsTaskJvm::class.java) { task ->
          task.dependsOn(extractTask, shimRewriteTask)
          task.interpClassDir.convention(extractTask.flatMap { it.outputDir })
          task.interpCoroutineDir.convention(shimRewriteTask.flatMap { it.originalsOutputDir })
          task.outputDir.convention(
            project.layout.buildDirectory.dir("hotswan-v2/jvm-resources/$dirKey"),
          )
        }
      }
      // The `flatMap` on the output dir carries the task as producer, so `jvmProcessResources` depends on it.
      // The desktop push task is `hotswanReload<Variant>` (registered above).
      kotlinCompilation.defaultSourceSet.resources.srcDir(packageJvmTask.flatMap { it.outputDir })

      // JVM counterpart of the AGP `_INTERP`-nested real-instance carve-out. The dispatch rewrite lowers a local
      // or anonymous class declared inside a rewritten body out of the `_INTERP` sibling, so only
      // `Foo_INTERP$bar$1` is emitted, shipped as `Foo$_INTERP$bar$1` (`Foo$bar$1` can be a different class the
      // owner compiles). Android keeps it in the DEX under that name ([HotswanClassTransformTask]). Without the
      // same here, the desktop interpreter has no real class for `NEW Foo$bar$1`, falls back to an
      // `InterpreterInstance` carrier, and hands native code a `java.lang.reflect.Proxy` that cannot extend a
      // class (`ClassCastException`). See [RestoreNestedInterpClassesTask] for the derivation and its guards.
      //
      // The output goes into the compilation's `output.classesDirs`, not its resources: these are real classes
      // that must be on the runtime classpath of `run` / `hotRun`, inside the module jar, and visible to
      // consumers. The `flatMap` carries the task as producer.
      val restoreTaskName = "restore${variantSuffix}NestedInterpClasses"
      val restoreTask = if (restoreTaskName in project.tasks.names) {
        project.tasks.named(restoreTaskName, RestoreNestedInterpClassesTask::class.java)
      } else {
        project.tasks.register(restoreTaskName, RestoreNestedInterpClassesTask::class.java) { task ->
          task.dependsOn(kotlinCompilation.compileTaskProvider)
          task.compiledClassDirs.from(kotlinCompilation.compileTaskProvider.map { it.outputs.files })
          task.outputDir.convention(
            project.layout.buildDirectory.dir("hotswan-v2/jvm-restored-classes/$dirKey"),
          )
        }
      }
      kotlinCompilation.output.classesDirs.from(restoreTask.flatMap { it.outputDir })
    }

    // When the dispatch rewrite is on, run the shim rewrite-parity gate and the `@Composable` sibling gate as part
    // of `check`. Wired in `afterEvaluate` because the consumer's build script may set `dispatchRewriteEnabled`.
    project.afterEvaluate {
      if (extension.dispatchRewriteEnabled.get()) {
        project.tasks.matching { it.name == "check" }.configureEach {
          it.dependsOn(verifyTask)
          it.dependsOn(verifyComposableTask)
        }
      }
    }

    return project.provider {
      listOf(
        SubpluginOption(
          key = OPTION_DISPATCH_REWRITE_ENABLED,
          value = extension.dispatchRewriteEnabled.get().toString(),
        ),
        // PerClassRouter: the consumer's exclude patterns on the shared list-option wire format; ClassSplitter
        // (IR side) skips matching classes from both rewrite and `_INTERP` emit. Not `joinToString(",")`: the
        // Kotlin CLI comma-splits the raw `-P plugin:<id>:<key>=...` value before any `processOption` runs, so a
        // second pattern would fail with `wrong plugin option format`. [IosDeltaEntry.encodeOptionValue] is the
        // wire encoder pinned against the compiler-side decoder by `IosDeltaEntryTest`; a private copy here
        // could drift from it.
        SubpluginOption(
          key = OPTION_EXCLUDE_PATTERNS,
          value = IosDeltaEntry.encodeOptionValue(extension.excludePatterns.get()),
        ),
        // Literal-patch fast path; gates LiteralWrapTransformer (IR side).
        SubpluginOption(
          key = OPTION_LITERAL_PATCHING,
          value = extension.literalPatching.getOrElse(false).toString(),
        ),
      ) + listOfNotNull(
        // This compile's own scope of `literal-keys/`, declared as its output above.
        literalKeysScope?.let { SubpluginOption(key = OPTION_LITERAL_KEYS_SCOPE, value = it) },
      ) + listOf(
        // `object` instrumentation gate (IR side, ClassSplitter).
        SubpluginOption(
          key = OPTION_INSTRUMENT_OBJECTS,
          value = extension.instrumentObjects.getOrElse(false).toString(),
        ),
        // Compiled bodies behind the dispatch stubs, so instrumented code runs in Compose Preview (IR side,
        // ClassSplitter.keepCompiledBodiesBehindStubs). On unless `-Photswan.keepCompiledBodies=false`, an A/B
        // and escape switch, not a setting users need.
        SubpluginOption(
          key = OPTION_KEEP_COMPILED_BODIES,
          value = project.providers.gradleProperty("hotswan.keepCompiledBodies").getOrElse("true").toBoolean().toString(),
        ),
        // funKey prologue injection (RegistryPrologueInjector, IR side). On Android/JVM it rides this
        // per-compilation option flow; on Kotlin/Native [registerM0ProloguePass] delivers it (native compilations
        // never reach applyToCompilation). Default false.
        SubpluginOption(
          key = OPTION_INJECT_M0_PROLOGUE,
          value = extension.injectM0Prologue.getOrElse(false).toString(),
        ),
        // Reloadable-adapter injection (ReloadableAdapterInjector, IR side). Same Android/JVM versus native
        // delivery split as above. Default false.
        SubpluginOption(
          key = OPTION_INJECT_RELOAD_ADAPTER,
          value = extension.injectReloadAdapter.getOrElse(false).toString(),
        ),
        // Blanket targeting for the adapter (no @Reloadable marker required). Same delivery split. Default false.
        SubpluginOption(
          key = OPTION_RELOAD_ADAPTER_BLANKET,
          value = extension.reloadAdapterBlanket.getOrElse(false).toString(),
        ),
      )
    }
  }

  /**
   * Applies to production compilations only. Test compilations (`androidTest`, `unitTest`, `test`) are excluded
   * so consumer test classes are not rewritten, which would make tests depend on `interpreter-runtime` and an
   * initialized `HotSwanRoot`.
   *
   * Platforms: Android JVM ([KotlinPlatformType.androidJvm]) and JVM desktop ([KotlinPlatformType.jvm]), where
   * the injected `Interpreter.dispatch(...)` resolves from `:interpreter-runtime-core`. Every other KMP target
   * (common, native, JS, Wasm) is rejected because the symbol is absent there. The `androidJvm` branch applies
   * the `debugOnly` gate; the `jvm` branch has no debug/release split and follows [instrumentsDesktop]. KGP calls
   * [applyToCompilation] only for a compilation this admits, so a plain `jvm` `main` also gets none of its tasks
   * or its packaged baseline. See [shouldInstrumentPlatform] for the full rules.
   */
  override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
    // A missing extension means this is the classloader-split duplicate: its apply() returned early via
    // [claimApplyOnce] before creating the extension, yet KGP still discovers it by type. Returning `false`
    // keeps KGP from calling applyToCompilation on it; the first copy instruments.
    val extension = kotlinCompilation.target.project.extensions
      .findByType(InterpreterExtension::class.java) ?: return false
    return shouldInstrumentPlatform(
      platformType = kotlinCompilation.target.platformType,
      compilationName = kotlinCompilation.compilationName.lowercase(),
      targetName = kotlinCompilation.target.name.lowercase(),
      debugOnly = extension.debugOnly.get(),
      instrumentsDesktop = instrumentsDesktop(kotlinCompilation.target.project),
      hasKmpAndroidLibraryPlugin = kotlinCompilation.target.project.plugins
        .hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID),
      onlyDebugWorkRequested = instrumentsBuildTypeAgnosticLibraries(kotlinCompilation.target.project),
      profileableBuild = profileableBuild(kotlinCompilation.target.project),
    )
  }

  internal companion object {
    /**
     * Cross-classloader idempotency key for [apply], stored in the project's `extraProperties`, a String-keyed
     * store owned by Gradle core rather than any plugin classloader, so every loaded copy of this plugin sees it.
     */
    internal const val APPLIED_MARKER_KEY: String = "com.skydoves.compose.hotswan.compiler.applied"

    /**
     * Claims the single real [apply] pass for [project]: `true` for the first caller, `false` for every later
     * one, across plugin classloaders.
     *
     * HotSwan can reach a shared KMP library through `:app`'s [propagateToSubprojects] (by class, from the app's
     * build-script classloader) and the library's own plugins block (by id, from its own classloader). Without
     * `apply false` at the root those are different classloaders, so neither `hasPlugin(Class)` nor
     * `findByType(InterpreterExtension::class.java)` can dedup them. The core `Project`'s `extraProperties` is
     * the only shared state, and the stored `java.lang.Boolean` is a bootstrap type, so reads never cross the
     * boundary with a plugin-loaded class.
     *
     * The first instance runs the full body; later ones return early, so the module is wired exactly once.
     */
    internal fun claimApplyOnce(project: Project): Boolean {
      val extra = project.extensions.extraProperties
      if (extra.has(APPLIED_MARKER_KEY)) return false
      extra.set(APPLIED_MARKER_KEY, true)
      return true
    }

    /**
     * The [CrossModuleLeg] a compilation's changed-class mirror belongs to, or `null` when the platform
     * has no `.class` push leg. `js` / `wasm` / `native` / `common` push no JVM classes (iOS reloads through its
     * own legs), so they get no registry entry. See [wireDesktopCrossModuleAggregation] for the JVM leg.
     */
    internal fun crossModuleLegFor(platformType: KotlinPlatformType): CrossModuleLeg? =
      when (platformType) {
        KotlinPlatformType.androidJvm -> CrossModuleLeg.ANDROID
        KotlinPlatformType.jvm -> CrossModuleLeg.JVM
        else -> null
      }

    /**
     * The runtime classpath of [compilation]'s sibling test compilation, or `null` without one: `testRuntimeClasspath`
     * for a `kotlin("jvm")` project, `jvmTestRuntimeClasspath` for a KMP target, taken from the compilation objects.
     */
    private fun testClasspathNameOf(compilation: KotlinCompilation<*>): String? = runCatching {
      compilation.target.compilations.findByName(KotlinCompilation.TEST_COMPILATION_NAME)?.runtimeDependencyConfigurationName
    }.getOrNull()

    /**
     * Pure platform/compilation gate behind [isApplicable], testable without a live `KotlinCompilation` (see
     * [InterpreterDebugOnlyTest]). [compilationName] and [targetName] arrive lowercased.
     *
     * Rules:
     *  - any `test` / `androidTest` compilation: never;
     *  - `jvm` (Compose Desktop): the production `main` compilation when [instrumentsDesktop]; a `jvm()` target
     *    has no debug/release split, so [debugOnly] does not gate it and the requested work does instead;
     *  - `androidJvm`: everything when [debugOnly] is off. Otherwise `*debug*` variants plus the
     *    build-type-agnostic AGP-KMP library `main` (`targetName == "android"` and [hasKmpAndroidLibraryPlugin]),
     *    the latter only when [onlyDebugWorkRequested], because every consumer variant (release included) gets
     *    its classes and a release process refuses to start the runtime. Nothing at all in a [profileableBuild],
     *    whose debug variant AGP packages non-debuggable;
     *  - `native` / `js` / `wasm` / `common`: never (the injected `Interpreter.dispatch(...)` resolves only on
     *    ART and the JVM desktop runtime).
     */
    internal fun shouldInstrumentPlatform(
      platformType: KotlinPlatformType,
      compilationName: String,
      targetName: String,
      debugOnly: Boolean,
      instrumentsDesktop: Boolean,
      hasKmpAndroidLibraryPlugin: Boolean,
      onlyDebugWorkRequested: Boolean,
      profileableBuild: Boolean,
    ): Boolean {
      if (compilationName.contains("test") || compilationName.contains("androidtest")) return false
      return when (platformType) {
        KotlinPlatformType.jvm -> instrumentsDesktop && compilationName == "main"
        KotlinPlatformType.androidJvm ->
          if (!debugOnly) {
            true
          } else if (profileableBuild) {
            // Android Studio's low-overhead profiling builds the debug variant non-debuggable
            // (`android.profilingMode=profileable`), and a non-debuggable process never starts the runtime.
            false
          } else {
            compilationName.contains("debug") ||
              (
                compilationName == "main" && targetName == "android" && hasKmpAndroidLibraryPlugin &&
                  onlyDebugWorkRequested
                )
          }
        else -> false
      }
    }

    /**
     * **Whether this build was asked for debug work only**, judged from the tasks it was asked to run
     * ([requestedTaskNames]): every task that can produce something is a HotSwan task or names the `debug`
     * build type ([namesDebugBuildType]: `assembleDebug`, `:app:installPreReleaseDebug`, `compileDebugKotlin`,
     * `testDebugUnitTest`, never `assembleNoDebugRelease`). Options and the value of a value-taking option
     * (`--tests X`) are not tasks; tasks that build nothing (`clean`, `tasks`, `help`, ...) do not count,
     * and a build of only those answers true, since it packages nothing.
     *
     * It decides the one module shape whose classes cannot be told apart by variant: an AGP-KMP android
     * library compiles one `main` for every consumer variant, so what a debug build instruments is what a
     * release build ships. Anything not recognised answers false and that library compiles plain: an
     * abbreviation (`aD`), `assemble`, `build`, a release or publish task, no task at all. The task graph
     * then checks both directions ([kmpTaskGraphVerdict]): a release packaged while
     * such a library is instrumented is refused, a debug app packaged while it is plain is reported.
     */
    internal fun onlyDebugWorkRequested(requestedTasks: List<String>): Boolean {
      val (names, configurations) = requestedTaskNamesWithoutOptions(requestedTasks)
      val work = names.filterNot { it in NEUTRAL_TASKS }
      if (work.isEmpty()) return names.isNotEmpty()
      return work.all { name ->
        if (name in DEPENDENCY_REPORTS) {
          // A dependency report shows the build it is asked about: a debug classpath only when every
          // `--configuration` it is given is a debug one, never all of them (that includes release).
          configurations.isNotEmpty() && configurations.all { DEBUG_IN_CONFIGURATION.containsMatchIn(it) && !RELEASE_IN_CONFIGURATION.containsMatchIn(it) }
        } else {
          isHotSwanTask(name) || namesDebugBuildType(name)
        }
      }
    }

    /**
     * **The one decision for an AGP-KMP library in this build**, read by every site that acts on it (its
     * compilation, its runtime, its variant wiring and minSdk floor, the record the task graph checks), so they
     * cannot disagree: instrumented only when the invocation asked for debug work alone and is not a
     * [profileableBuild]. `onlyDebugWorkRequested` is called from here and from the two remedies of
     * [kmpTaskGraphVerdict], nowhere else (pinned).
     */
    internal fun instrumentsBuildTypeAgnosticLibraries(project: Project): Boolean =
      onlyDebugWorkRequested(requestedTaskNames(project.gradle)) && !profileableBuild(project)

    /**
     * Android Studio's "Profile with low overhead" passes `android.profilingMode=profileable`, and AGP then
     * packages even the `debug` build type non-debuggable (`ApplicationVariantDslInfoImpl.isDebuggable`,
     * AGP 9.4.1), so the runtime refuses to start in that process.
     */
    internal fun profileableBuild(project: Project): Boolean =
      project.providers.gradleProperty("android.profilingMode").orNull?.trim()?.lowercase() == "profileable"

    /**
     * **Whether this build was asked for desktop development work only**, judged from the tasks it was asked to
     * run ([requestedTaskNames]): every task that can produce something runs or builds the app for a developer.
     * That is a HotSwan task; a run (a `run` word anywhere in the name: `run`, `jvmRun`, `runJvm`, `jvmRunHot`;
     * Compose Hot Reload's `hotRunJvm` / `hotDevJvm` and its `reload`; the IDE's `<main class>.main()`); the classes,
     * compile and resource steps a run uses (`jvmMainClasses`, `compileKotlinJvm`, `jvmProcessResources`); or an
     * Android debug task ([namesDebugBuildType]), so Android and desktop debug work can share one invocation. Options
     * are stripped and tasks that build nothing do not count, as for [onlyDebugWorkRequested].
     *
     * A `jvm()` target compiles one `main` for running the app and for every artifact made from it, so anything
     * not recognised answers false and the target compiles plain: packaging (`createDistributable`, `package*`,
     * `proguard*`, `notarize*`, Shadow's `runShadow`, which runs a fat jar), `publish*`, jars, `assemble`, `build`,
     * tests, the release build type, an abbreviation, no task at all. A name is still a guess (a custom
     * `distributeDebug` reads as Android debug work), so the task graph refuses what it actually schedules
     * ([desktopTaskGraphRefusal]).
     */
    internal fun desktopDevelopmentWorkRequested(requestedTasks: List<String>): Boolean {
      val (names, _) = requestedTaskNamesWithoutOptions(requestedTasks)
      val work = names.filterNot { it in NEUTRAL_TASKS }
      if (work.isEmpty()) return names.isNotEmpty()
      return work.all(::isDesktopDevelopmentTask)
    }

    /** One requested task name, path stripped: whether it is desktop development work. */
    private fun isDesktopDevelopmentTask(name: String): Boolean =
      // The main class decides this name, not a build type, so the word filter does not apply.
      isHotSwanTask(name) || name.endsWith(".main()") ||
        (!NOT_DESKTOP_DEVELOPMENT.containsMatchIn(name) && (namesDebugBuildType(name) || runsOrBuildsDesktopApp(name)))

    /**
     * **The warning for a build that runs the app but compiles its `jvm()` target plain**, or `null` for a plain
     * build that runs nothing a developer would edit. Called only when [instrumentsDesktop] said plain.
     *
     * A run next to a task that is not development work (`run build`, `jvmRun jvmTest`, `run packageDmg`), or a run
     * that is not development work itself (`runShadow`), starts an app with no HotSwan in it, and every save after
     * that reaches nothing. Packaging, tests or `build` alone, and a run of a release or a distribution
     * (`runRelease`, `runDistributable`), are expected to be plain and stay at info.
     */
    internal fun desktopPlainRunWarning(module: String, requestedTasks: List<String>): String? {
      val requested = requestedTaskPathsWithoutOptions(requestedTasks).first
        .filterNot { it.substringAfterLast(':') in NEUTRAL_TASKS }
      if (requested.none { startsDesktopAppForDevelopment(it.substringAfterLast(':')) }) return null
      val blocking = requested.filterNot { isDesktopDevelopmentTask(it.substringAfterLast(':')) }.distinct()
      if (blocking.isEmpty()) return null
      // The IDE's `<main class>.main()` exists only under the IDE's init script, so it is never offered as a command.
      val run = requested.firstOrNull {
        val name = it.substringAfterLast(':')
        startsDesktopAppForDevelopment(name) && isDesktopDevelopmentTask(name) && !name.endsWith(".main()")
      }
      val remedy = if (run != null) "`./gradlew $run` alone" else "its run task alone (`./gradlew run`, or `jvmRun` for a multiplatform `jvm()` target)"
      return "[HotSwan v2] $module compiles its JVM target without HotSwan in this build, so saves will not reach an app " +
        "built this way: ${blocking.joinToString(", ") { "`$it`" }} ${if (blocking.size == 1) "is" else "are"} not " +
        "development work, and HotSwan instruments the JVM target only when every requested task runs the app, builds " +
        "its classes, or is a HotSwan task. To hot reload, run the app with Run in the IDE or with $remedy."
    }

    /** A task that starts the app ([RUN_WORD], Compose Hot Reload's `hotDev*`, the IDE's run), but not a release or a distribution. */
    private fun startsDesktopAppForDevelopment(name: String): Boolean =
      (RUN_WORD.containsMatchIn(name) || name.startsWith("hotDev") || name.endsWith(".main()")) &&
        !(name.startsWith("release") || "Release" in name || "Distributable" in name)

    /**
     * **The one decision for a `jvm()` target's `main` in this build**, read by every site that acts on it (its
     * compilation in [isApplicable], and through it everything [applyToCompilation] wires for that compilation;
     * its runtime; the log line that explains a plain build; the task-graph refusal), so they cannot disagree:
     * instrumented only when [InterpreterExtension.desktopEnabled] is on and the invocation asked for desktop
     * development work alone.
     * `desktopDevelopmentWorkRequested` is called from here and nowhere else (pinned).
     */
    internal fun instrumentsDesktop(project: Project): Boolean =
      project.extensions.getByType(InterpreterExtension::class.java).desktopEnabled.get() &&
        desktopDevelopmentWorkRequested(requestedTaskNames(project.gradle))

    /** A Kotlin/JVM module, or a KMP module declaring a `jvm()` target. */
    private fun hasJvmTarget(project: Project, isPlainKotlinJvm: Boolean): Boolean =
      isPlainKotlinJvm ||
        (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
          ?.targets?.any { it.platformType == KotlinPlatformType.jvm } == true

    /**
     * A desktop run, or a classes / compile / resources step of the production build a run uses. `runDistributable`,
     * `runRelease*` and `runShadow` are refused before this by their `Distributable` / `Release` / `Shadow` words.
     */
    private fun runsOrBuildsDesktopApp(name: String): Boolean {
      if (name.startsWith("release") || "Release" in name) return false
      return RUN_WORD.containsMatchIn(name) || name.startsWith("hotDev") || name == "reload" ||
        name == "classes" || name.endsWith("MainClasses") ||
        name.startsWith("compileKotlin") || name == "compileJava" ||
        name == "processResources" || name.endsWith("ProcessResources")
    }

    /** `run` as a camel-case word anywhere in a task name (`run`, `runJvm`, `jvmRun`, `jvmRunHot`, `hotRunJvm`), not `runner` or `prune`. */
    private val RUN_WORD = Regex("(^run|Run)(?![a-z])")

    /**
     * Test work and distributions, whatever else the name says (`testDebugUnitTest`, `packageDebug`). Shadow's tasks
     * build a fat jar, so `runShadow` runs an artifact rather than the classes a save recompiles.
     */
    private val NOT_DESKTOP_DEVELOPMENT = Regex("^(test|package|publish|proguard|notarize|shadow|jar$)|Test|Distributable|Shadow|Jar$")

    /**
     * **The task graph checks what the requested task names could only guess**, for a module whose `jvm()` `main`
     * this build instruments ([instrumentsDesktop]): any scheduled task that packages, notarizes or publishes a
     * desktop app ([DESKTOP_DISTRIBUTION_TASK]) would ship HotSwan's stubs, its runtime and its reload server, so
     * the build is refused. `null` when nothing scheduled ships.
     */
    internal fun desktopTaskGraphRefusal(
      module: String,
      scheduledTaskNames: Collection<String>,
      requestedTasks: List<String>,
    ): String? {
      val shipping = scheduledTaskNames.filter { DESKTOP_DISTRIBUTION_TASK.matches(it) }.distinct().sorted()
      if (shipping.isEmpty()) return null
      return "[HotSwan v2] refusing to run $shipping: this build ($requestedTasks) reads as development work to " +
        "HotSwan, so it instrumented the JVM target of $module, and those tasks would ship HotSwan's dispatch stubs, " +
        "its runtime and its reload server inside a distributed app. Run ${shipping.first()} in a build of its own, " +
        "which compiles the JVM target without HotSwan."
    }

    /**
     * Tasks that package, notarize or publish a desktop app: Compose Desktop's distributions, a Gradle
     * `distribution` (`application`, KGP's `jvm { binaries { } }`, Shadow), Shadow's fat jar, a `jlink` runtime
     * image and `jpackage` installers, every publication. A plain jar is not one: `run` itself schedules `jvmJar`.
     */
    private val DESKTOP_DISTRIBUTION_TASK = Regex(
      "create(Release)?Distributable|createRuntimeImage|run(Release)?Distributable|" +
        "package(Release)?(Dmg|Pkg|Msi|Exe|Deb|Rpm|AppImage|DistributionForCurrentOS|UberJarForCurrentOS)|" +
        "proguard(Release)?Jars|notarize[A-Z].*|publish([A-Z].*)?|" +
        "(install|assemble)([A-Z][A-Za-z]*)?Dist|([a-z][A-Za-z]*)?[dD]ist(Zip|Tar)|" +
        "shadowJar|jlink|jpackage([A-Z][A-Za-z]*)?",
    )

    /** Registers [desktopTaskGraphRefusal] for [project], whose `jvm()` `main` this build instruments. */
    private fun refuseDesktopDistributionInTaskGraph(project: Project) {
      val module = project.displayName
      val requested = requestedTaskNames(project.gradle)
      val isolated = IsolatedProjects.active(project)
      val projectPath = project.path
      project.gradle.taskGraph.whenReady { graph ->
        // Isolated projects forbids reading the tasks other projects scheduled, so there the refusal judges the
        // requested task names and this module's own scheduled tasks, which a packaging task usually is.
        val scheduled = if (isolated) {
          isolatedScheduledTaskNames(
            requested = requested,
            ownScheduled = project.tasks.names.filter { graph.hasTask(qualifiedTaskPath(projectPath, it)) },
          )
        } else {
          graph.allTasks.map { it.name }
        }
        desktopTaskGraphRefusal(module, scheduled, requested)?.let { throw GradleException(it) }
      }
    }

    /**
     * What the desktop refusal sees under isolated projects: the task names requested on the command line, without
     * options or the value an option takes (`--args publish` names no task), plus this module's own tasks in the graph.
     */
    internal fun isolatedScheduledTaskNames(requested: List<String>, ownScheduled: List<String>): List<String> =
      (requestedTaskNamesWithoutOptions(requested).first + ownScheduled).distinct()

    /**
     * The requested task that names [projectPath]'s Android reload task (`hotReloadMain`, qualified or not), or `null`.
     * Only for an Android KMP library compiled plain in this build, where that task does not exist.
     */
    internal fun requestedPlainKmpLibraryReload(projectPath: String, requested: List<String>): String? =
      requestedTaskPathsWithoutOptions(requested).first.firstOrNull { name ->
        if (name.substringAfterLast(':') != KMP_LIBRARY_RELOAD_TASK) return@firstOrNull false
        when {
          // A bare name selects the task in every project.
          ':' !in name -> true
          // `ui:hotReloadMain` is relative to the root project, where every invocation starts.
          !name.startsWith(":") -> ":" + name.substringBeforeLast(':') == projectPath
          else -> name.substringBeforeLast(':').ifEmpty { ":" } == projectPath
        }
      }

    internal fun plainKmpLibraryReloadRefusal(projectPath: String, requested: String, all: List<String>, profileable: Boolean): String {
      val head = "[HotSwan v2] `$requested` cannot run in this build: $projectPath is an Android KMP library, whose " +
        "classes every variant shares, so HotSwan instruments it (and registers its reload task) only in a build asked " +
        "for debug work alone"
      return if (profileable) {
        "$head, and this build profiles the app (`android.profilingMode=profileable` packages every variant " +
          "non-debuggable). Run the reload without profiling."
      } else {
        "$head, and this one also asked for ${requestedTaskPathsWithoutOptions(all).first.filterNot { it == requested }}. " +
          "Run the reload on its own: `./gradlew ${projectPath.trimEnd(':')}:$KMP_LIBRARY_RELOAD_TASK`."
      }
    }

    /** An Android KMP library's reload task: its Kotlin compilation is `main`. */
    private const val KMP_LIBRARY_RELOAD_TASK: String = "hotReloadMain"

    /** The task names this invocation asked for: the root build's, which an included build cannot see in its own. */
    internal fun requestedTaskNames(gradle: org.gradle.api.invocation.Gradle): List<String> =
      generateSequence(gradle) { it.parent }.last().startParameter.taskNames

    /**
     * Task names, path stripped, without options or the value a value-taking option consumes; and the
     * `--configuration` values given, which decide a dependency report.
     */
    private fun requestedTaskNamesWithoutOptions(requestedTasks: List<String>): Pair<List<String>, List<String>> {
      val (paths, configurations) = requestedTaskPathsWithoutOptions(requestedTasks)
      return paths.map { it.substringAfterLast(':') } to configurations
    }

    /** [requestedTaskNamesWithoutOptions] with each task's path kept as it was requested. */
    private fun requestedTaskPathsWithoutOptions(requestedTasks: List<String>): Pair<List<String>, List<String>> {
      val names = ArrayList<String>(requestedTasks.size)
      val configurations = ArrayList<String>()
      var optionValueOf: String? = null
      for (token in requestedTasks) {
        if (optionValueOf != null) {
          if (optionValueOf == "--configuration") configurations += token
          optionValueOf = null
          continue
        }
        if (token.startsWith("-")) {
          val option = token.substringBefore('=')
          if ('=' in token) {
            if (option == "--configuration") configurations += token.substringAfter('=')
          } else if (option in VALUE_TAKING_OPTIONS) {
            optionValueOf = option
          }
          continue
        }
        names += token
      }
      return names to configurations
    }

    /** HotSwan's own tasks: they exist only for an instrumented compilation, so they are debug work. */
    private fun isHotSwanTask(name: String): Boolean =
      name.startsWith("hotReload") || name.startsWith("hotswan") || name == "captureAllPreviews" ||
        HOTSWAN_TASK_SUFFIXES.any { name.endsWith(it) }

    /**
     * Whether a task name names the `debug` build type: its last `Debug` / `Release` word decides, because a
     * variant name ends with its build type (`installPreReleaseDebug`, `assembleNoDebugRelease`). A word is not
     * the start of a longer one (`attachDebugger`), and AGP's `DebugSymbols` / `NativeDebugMetadata` task
     * suffixes name no build type (`stripReleaseDebugSymbols`).
     */
    private fun namesDebugBuildType(name: String): Boolean = BUILD_TYPE_WORD.findAll(name).lastOrNull()?.value == "Debug"

    private val BUILD_TYPE_WORD = Regex("(Debug|Release)(?![a-z])(?!Symbols|Metadata)")

    private val HOTSWAN_TASK_SUFFIXES = listOf(
      "InterpClasses",
      "InterpAssets",
      "SuspendLambdaShims",
      "HotswanClasses",
      "ComposableSiblingShape",
      "SuspendShimRewrite",
    )

    /** Tasks that build nothing, so they neither make a build debug work nor stop it being so. */
    private val NEUTRAL_TASKS = setOf(
      "clean", "tasks", "help", "properties", "projects", "buildEnvironment", "outgoingVariants",
      "resolvableConfigurations", "javaToolchains", "components", "model", "init", "wrapper",
      "prepareKotlinBuildScriptModel",
    )

    /**
     * Reports whose answer depends on this decision: `dependencies --configuration releaseRuntimeClasspath`
     * is how a user checks a release, and it must not show HotSwan there.
     */
    private val DEPENDENCY_REPORTS = setOf("dependencies", "dependencyInsight", "androidDependencies")
    private val DEBUG_IN_CONFIGURATION = Regex("(?i)debug")
    private val RELEASE_IN_CONFIGURATION = Regex("(?i)release")

    /**
     * Task options that consume the next token (`--tests com.example.FooTest`, `run --args "a b"`, Compose Hot
     * Reload's `hotRunJvm --mainClass com.example.MainKt`, `hotDevJvm --className X --funName Y` and
     * `hotRunJvmAsync --stdout out.txt --stderr err.txt`).
     */
    private val VALUE_TAKING_OPTIONS = setOf(
      "--tests",
      "--configuration",
      "--dependency",
      "--task",
      "--args",
      "--mainClass",
      "--className",
      "--funName",
      "--stdout",
      "--stderr",
    )

    /**
     * [BuildScope.sharedSet] keys holding the AGP-KMP library paths this invocation instrumented / compiled plain,
     * shared with included builds and with every classloader copy of this plugin.
     */
    internal const val KMP_LIBRARIES_INSTRUMENTED_KEY: String = "com.skydoves.compose.hotswan.kmpLibrariesInstrumented"
    internal const val KMP_LIBRARIES_PLAIN_KEY: String = "com.skydoves.compose.hotswan.kmpLibrariesPlain"

    /** Records [modulePath] under [key] for the application module's task-graph checks. */
    internal fun recordKmpLibrary(project: Project, key: String, modulePath: String) {
      BuildScope.sharedSet(project, key) += modulePath
    }

    /** The AGP-KMP library paths recorded under [key] in this invocation, sorted. */
    internal fun recordedKmpLibraries(project: Project, key: String): List<String> =
      BuildScope.sharedSet(project, key).sorted()

    /** What the task graph check concludes for one application variant ([kmpTaskGraphVerdict]). */
    internal sealed class KmpGraphVerdict {
      object Pass : KmpGraphVerdict()
      class Refuse(val message: String) : KmpGraphVerdict()
      class Warn(val message: String) : KmpGraphVerdict()
    }

    /**
     * **The task graph checks what the requested task names could only guess**, for one application variant
     * of [appPath] ([debuggable] as AGP will package it), given the scheduled task paths and the AGP-KMP
     * libraries the invocation recorded as instrumented / plain:
     *
     *  - not debuggable, packaged (`package<V>`, `package<V>Bundle`, `bundle<V>`, `install<V>`) while any library
     *    is instrumented: refuse, it would ship dispatch stubs into a process that never starts HotSwan;
     *  - debuggable, `hotReload<V>` scheduled while any library is plain: refuse, the reload cannot reach it;
     *  - debuggable, packaged while any library is plain: warn once, with the remedy.
     */
    /** The application tasks [kmpTaskGraphVerdict] asks about, which the caller looks up in the task graph. */
    internal fun kmpTaskGraphCandidatePaths(appPath: String, variantName: String): List<String> {
      val cap = variantName.replaceFirstChar { it.uppercase() }
      return listOf("package$cap", "package${cap}Bundle", "bundle$cap", "install$cap", "hotReload$cap")
        .map { qualifiedTaskPath(appPath, it) }
    }

    internal fun kmpTaskGraphVerdict(
      appPath: String,
      variantName: String,
      debuggable: Boolean,
      scheduledTaskPaths: Set<String>,
      instrumentedLibraries: List<String>,
      plainLibraries: List<String>,
      requestedTasks: List<String>,
    ): KmpGraphVerdict {
      val cap = variantName.replaceFirstChar { it.uppercase() }
      val packaging = listOf("package$cap", "package${cap}Bundle", "bundle$cap", "install$cap")
        .map { qualifiedTaskPath(appPath, it) }
        .filter { it in scheduledTaskPaths }
      if (!debuggable) {
        if (packaging.isEmpty() || instrumentedLibraries.isEmpty()) return KmpGraphVerdict.Pass
        // The way out depends on why this build read as debug work: a name that says Debug keeps reading so.
        val remedy = if (onlyDebugWorkRequested(listOf(packaging.first()))) {
          "Its name reads as debug work to HotSwan, so build it with " +
            "`-Photswan.dispatchRewriteEnabled=false -Photswan.literalPatching=false`."
        } else {
          "Run ${packaging.first()} in its own build, which compiles those libraries plain."
        }
        return KmpGraphVerdict.Refuse(
          "[HotSwan v2] refusing to package `$variantName`, which is not debuggable: this build " +
            "($requestedTasks) reads as debug work to HotSwan, so it instrumented the Android KMP libraries " +
            "$instrumentedLibraries, whose one compilation every variant gets, and `$variantName` would ship them " +
            "as stubs into a process that never starts HotSwan (a crash at launch). $remedy",
        )
      }
      if (plainLibraries.isEmpty()) return KmpGraphVerdict.Pass
      val reload = qualifiedTaskPath(appPath, "hotReload$cap")
      if (reload in scheduledTaskPaths) {
        return KmpGraphVerdict.Refuse(
          "[HotSwan v2] refusing $reload: this build ($requestedTasks) compiles the Android KMP libraries " +
            "$plainLibraries without HotSwan, because it also asks for work that is not debug work, so the " +
            "reload could not reach them. Run $reload on its own.",
        )
      }
      if (packaging.isEmpty()) return KmpGraphVerdict.Pass
      // A command is offered only when it reads as debug work; otherwise it would compile them plain again.
      val install = qualifiedTaskPath(appPath, "install$cap")
      val remedy = if (onlyDebugWorkRequested(listOf(install))) {
        "build it on its own (Run in the IDE, or `$install`)"
      } else {
        "HotSwan instruments them in builds of a variant whose build type is `debug` (Run in the IDE, `installDebug`)"
      }
      return KmpGraphVerdict.Warn(
        "[HotSwan v2] the `$variantName` app this build packages carries $plainLibraries without HotSwan: " +
          "they are Android KMP libraries, one compilation for every variant, and HotSwan instruments them only " +
          "in a build it reads as debug work alone, which $requestedTasks is not. Hot reload into that install " +
          "cannot reach them; $remedy.",
      )
    }

    /**
     * Pure gate for the iOS simulator warm-restart reload leg, testable without a live `KotlinNativeTarget`.
     *
     * `true` iff [platformType] is [KotlinPlatformType.native] and [targetName] is an iOS simulator target HotSwan
     * ships a runtime for (`iosSimulatorArm64`). Rejected:
     *  - the `iosArm64` device target: a physical device cannot `dlopen` an unsigned framework;
     *  - `iosX64` (Intel simulator): no `:interpreter-runtime-ios` variant exists ([IOS_RUNTIME_TARGET_NAMES]);
     *  - non-iOS native (`macosArm64`, `linuxX64`, ...): no simulator container to deliver into;
     *  - `androidJvm` / `jvm` / `js` / `wasm` / `common`: handled by their own legs, if any.
     *
     * Independent of [shouldInstrumentPlatform], which stays `false` for native: the iOS leg links and delivers,
     * it does not instrument.
     */
    internal fun isIosSimulatorReloadTarget(
      platformType: KotlinPlatformType,
      targetName: String,
    ): Boolean =
      platformType == KotlinPlatformType.native &&
        targetName.lowercase() in IOS_SIMULATOR_TARGET_NAMES

    /**
     * [KotlinTarget] overload of [isIosSimulatorReloadTarget], used for the Kotlin/Native adapter defaults
     * ([registerM0ProloguePass]) so they apply to exactly the targets the reload leg serves.
     */
    internal fun isIosSimulatorTarget(target: KotlinTarget): Boolean =
      isIosSimulatorReloadTarget(target.platformType, target.name)

    /**
     * The delivery task id for an iOS simulator target: `hotswanReload<TargetNameCapitalised>` (e.g.
     * `iosSimulatorArm64` to `hotswanReloadIosSimulatorArm64`), namespaced like the desktop leg's
     * `hotswanReload<Jvm>Main` and distinct from Android's `hotReload...`.
     */
    internal fun iosReloadTaskName(targetName: String): String =
      "hotswanReload" + targetName.replaceFirstChar { it.uppercase() }

    /**
     * The dynamic-cache reload-delta task id for an iOS-simulator target
     * (`iosSimulatorArm64` → `hotswanIosReloadDeltaIosSimulatorArm64`). Distinct from
     * [iosReloadTaskName] because the two legs coexist: the warm-restart leg relinks a framework,
     * this one builds a per-file delta against the cache closure.
     */
    internal fun iosReloadDeltaTaskName(targetName: String): String =
      "hotswanIosReloadDelta" + targetName.replaceFirstChar { it.uppercase() }

    /** Opts in to resident saves; see [HotSwanIosResidentCompileTask.optedIn]. */
    internal const val PROP_IOS_RESIDENT: String = "hotswanIosResident"

    /** Kill switch: `false` keeps a resident save from taking the pre-build snapshot. */
    internal const val PROP_IOS_RESIDENT_PRE_BUILD_SNAPSHOT: String = "hotswanIosResidentPreBuildSnapshot"

    /** Kill switch: `false` sends every resident save through the delta instead of the instant path. */
    internal const val PROP_IOS_RESIDENT_INSTANT: String = "hotswanIosResidentInstant"

    /**
     * Kill switch: `false` sends a resident save that adds or removes a private declaration to the delta instead of
     * the instant path.
     */
    internal const val PROP_IOS_ADDED_PRIVATE: String = "hotswanIosAddedPrivate"

    /**
     * Kill switch: `false` stops the op-streams paying Compose's lambda-memoization slots. A resident save replays the
     * installed build's command line, so there it takes effect from the next install; a Fast or full reload compiles
     * with the value set now.
     */
    internal const val PROP_IOS_MEMO_SLOTS: String = "hotswanIosMemoSlots"

    /** Whether the op-streams pay the memoization slots ([PROP_IOS_MEMO_SLOTS]); on unless turned off. */
    internal fun iosMemoSlotsEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_MEMO_SLOTS).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * `true` makes the compiled body take the keys the producer gives the groups it re-opens (`if` arms, loops, `key()`,
     * content and local lambdas), so their state survives the first switch and the revert. Off unless asked for: a
     * shared key promises that both bodies write the same own slots in that group, which nothing checks at run time
     * below the root, and there are known shapes where a revert would hand the compiled body slots the interpreter
     * wrote. A resident save replays the installed build's command line, so there it takes effect from the next
     * install; a Fast or full reload compiles with the value set now.
     */
    internal const val PROP_IOS_GROUP_KEYS: String = "hotswanIosGroupKeys"

    /**
     * Kill switch: `false` stops the adapter keying every memoized lambda by each of its captures. It rides the
     * installed build's command line, so it takes effect from the next install.
     */
    internal const val PROP_IOS_MEMO_EVERY_CAPTURE: String = "hotswanIosMemoEveryCapture"

    /** Whether the adapter keys every capture ([PROP_IOS_MEMO_EVERY_CAPTURE]); on unless turned off. */
    internal fun iosMemoEveryCaptureEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_MEMO_EVERY_CAPTURE).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /** Whether the producer keys its groups for the compiled body ([PROP_IOS_GROUP_KEYS]); off unless turned on. */
    internal fun iosGroupKeysEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_GROUP_KEYS).orNull?.trim()?.lowercase() in IOS_OPT_IN_SPELLINGS

    /**
     * Kill switch: `false` hands a callee every content the group keys do not anchor as the bare function, which runs
     * in the callee's own group, so a `remember` in it can read a slot the callee's own state owns. A resident save
     * replays the installed build's command line, so there it takes effect from the next install; a Fast or full
     * reload compiles with the value set now. The first save after a flip pushes every body with a content as changed.
     */
    internal const val PROP_IOS_WRAP_CONTENT: String = "hotswanIosWrapContent"

    /** Whether contents are built as `ComposableLambdaImpl`s ([PROP_IOS_WRAP_CONTENT]); on unless turned off. */
    internal fun iosWrapContentEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_WRAP_CONTENT).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * Kill switch: `false` keys the groups an interpreted body re-opens by their ordinal alone, so an edit that moves a
     * group's own slots re-enters it with every later slot one off. Takes effect like [PROP_IOS_WRAP_CONTENT].
     */
    internal const val PROP_IOS_LAYOUT_KEYS: String = "hotswanIosLayoutKeys"

    /** Whether group keys are salted with their own-slot layout ([PROP_IOS_LAYOUT_KEYS]); on unless turned off. */
    internal fun iosLayoutKeysEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_LAYOUT_KEYS).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * Kill switch: `false` leaves an inline callee's content (`Column {}`, `Row {}`, `Box {}`) without the layout-keyed
     * group both bodies open around it, so an edit that moves its slots re-enters the constant-key group Compose runs
     * it in and reads them one off. Takes effect like [PROP_IOS_WRAP_CONTENT].
     */
    internal const val PROP_IOS_INLINE_WRAP: String = "hotswanIosInlineWrap"

    /** Whether each inline content is wrapped in a layout-keyed group ([PROP_IOS_INLINE_WRAP]); on unless turned off. */
    internal fun iosInlineWrapEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_INLINE_WRAP).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * Kill switch: `false` keys a composable conditional's arms by their ordinal among the function's conditionals, so
     * an arm inserted above same-layout siblings re-enters the first one's group and each moved arm takes its
     * neighbour's state. Takes effect like [PROP_IOS_WRAP_CONTENT].
     */
    internal const val PROP_IOS_ELEMENT_KEYS: String = "hotswanIosElementKeys"

    /** Whether conditional arms are keyed by their condition ([PROP_IOS_ELEMENT_KEYS]); on unless turned off. */
    internal fun iosElementKeysEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_ELEMENT_KEYS).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * Kill switch: `false` leaves each compiled call that writes into its caller's group (`rememberLazyListState()`,
     * `Column`, and with [PROP_IOS_EFFECT_GROUPS] `LaunchedEffect`) without a group of its own, found by position, so
     * a line added above one makes it read another call's slots on the first switch, which can crash the app.
     * Replayed by a resident save like the other keys.
     */
    internal const val PROP_IOS_CALL_GROUPS: String = "hotswanIosCallGroups"

    /** Whether each such call runs in a group named by the call ([PROP_IOS_CALL_GROUPS]); on unless turned off. */
    internal fun iosCallGroupsEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_CALL_GROUPS).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * Kill switch: `false` leaves `LaunchedEffect` and `DisposableEffect` without a call group, so an instant reload that
     * edits only an effect's block leaves the old block running (Compose keeps an effect whose keys did not change).
     * When on, each runs in a call group whose object key carries its block's source, so an edited block replaces the
     * group and the new block runs. Needs [PROP_IOS_CALL_GROUPS]. Replayed by a resident save like the other keys; set
     * it in `gradle.properties`, since Xcode's own compile never sees a `-P`.
     */
    internal const val PROP_IOS_EFFECT_GROUPS: String = "hotswanIosEffectGroups"

    /** Whether the effect calls run in call groups keyed by their keys and block ([PROP_IOS_EFFECT_GROUPS]); on unless turned off. */
    internal fun iosEffectGroupsEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_EFFECT_GROUPS).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * Kill switch: `false` makes an interpreted body push its literals as constants, which a literal patch never
     * reaches, so the IDE sends every literal edit of such a file through the structural reload. Set it in
     * `gradle.properties`, since Xcode's own compile never sees a `-P`.
     */
    internal const val PROP_IOS_LITERAL_READS: String = "hotswanIosLiteralReads"

    /** Whether interpreted bodies read literals through the patch overlay ([PROP_IOS_LITERAL_READS]); on unless turned off. */
    internal fun iosLiteralReadsEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_LITERAL_READS).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /** Read per save: on unless [PROP_IOS_ADDED_PRIVATE] is an off spelling. */
    internal fun iosAddedPrivateEnabled(project: Project): Provider<Boolean> =
      project.providers.gradleProperty(PROP_IOS_ADDED_PRIVATE).map { it.trim().lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS }
        .orElse(true)

    /**
     * Kill switch: `false` writes every promoted `rememberSaveable` without the type fingerprint input and the typed
     * key, so an edit that changes a state's type at the same place is handed the old value (an `Int` read as a
     * `String`, or a `ClassCastException` on revert). Saved values have one form either way, so a mismatch between
     * builds only changes keys (a state resets, it is never cast). Set it in `gradle.properties` and reinstall: a
     * resident save replays the installed build's command line while a Fast or full reload uses the value set now,
     * and a `-P` never reaches Xcode's own Gradle call, so until the reinstall an edit and its revert cross between
     * the two values and reset a state at each crossing.
     */
    internal const val PROP_IOS_TYPED_STATE: String = "hotswanIosTypedState"

    /** Whether a promoted state's type is part of its identity ([PROP_IOS_TYPED_STATE]); on unless turned off. */
    internal fun iosTypedStateEnabled(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_TYPED_STATE).orNull?.trim()?.lowercase() !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS

    /**
     * The pre-plugin arguments an iOS simulator `main` compile carries: the promote pass (with its typed-state switch)
     * and the manifest pass, de-duplicated. The compile hook and `IosOptOutNotInertTest` both call this, so the test
     * reads the command line the compile is handed and a switch this drops reads as inert there.
     */
    internal fun iosSimPreCompilerArgs(project: Project, manifestEnabled: Boolean): List<String> =
      dedupePluginOptionArgs(
        iosRememberPromoteCompilerArgsIfEnabled(iosPromoteRememberEnabled(project), iosTypedStateEnabled(project)) +
          iosSimOpStreamManifestCompilerArgs(project, manifestEnabled),
      )

    /**
     * The manifest pass's arguments for an iOS-simulator `main` compile, resolved from [project]'s switches. The compile
     * hook and `IosOptOutNotInertTest` both call this, so the gate reads the command line the compile is handed.
     */
    internal fun iosSimOpStreamManifestCompilerArgs(project: Project, manifestEnabled: Boolean): List<String> =
      opStreamManifestCompilerArgsIfEnabled(
        manifestEnabled,
        memoSlots = iosMemoSlotsEnabled(project),
        memoReinitArm = effectivePromoteFileLocalRefs(project, isIosSim = true),
        // Group keys re-enter compiled groups, which is safe only where the adapter makes every memo site one slot per
        // capture ([PROP_IOS_MEMO_EVERY_CAPTURE]); with that switch off the keys go too.
        groupKeys = iosGroupKeysEnabled(project) && iosMemoEveryCaptureEnabled(project),
        wrapContent = iosWrapContentEnabled(project),
        layoutKeys = iosLayoutKeysEnabled(project),
        elementKeys = iosElementKeysEnabled(project),
        // A shared wrapper key re-enters a compiled group, so it needs what group keys need.
        inlineWrap = iosInlineWrapEnabled(project) && iosMemoEveryCaptureEnabled(project),
        // So does a call group: the call's lambda arguments pay their memoization inside it on both bodies.
        callGroups = iosCallGroupsEnabled(project) && iosMemoEveryCaptureEnabled(project),
        effectGroups = iosEffectGroupsEnabled(project),
        // Exactly where the literal wrap runs, so a stream reads a literal under the key a patch is sent for.
        literalReads = effectiveLiteralPatchingForNative(project, isIosSim = true) && iosLiteralReadsEnabled(project),
      )

    /**
     * The link-free fast delivery task id for an iOS simulator target: [iosReloadTaskName] + `Fast` (e.g.
     * `hotswanReloadIosSimulatorArm64Fast`). It depends only on the op-stream manifest producer (the `main`
     * compile), never on the framework link.
     */
    internal fun iosFastReloadTaskName(targetName: String): String =
      iosReloadTaskName(targetName) + "Fast"

    /** `hotswanReload<Target>Resident`: the reload of a one-file compile, without the module compile. */
    internal fun iosResidentReloadTaskName(targetName: String): String =
      iosReloadTaskName(targetName) + "Resident"

    /** Every [HotReloadIosTask] a target registers: the full, the Fast and the resident reload. */
    internal fun iosReloadTaskNames(targetName: String): Set<String> =
      setOf(iosReloadTaskName(targetName), iosFastReloadTaskName(targetName), iosResidentReloadTaskName(targetName))

    /**
     * Which reload task a produced delta is attached to, and the key its cost is reported under. The fast task, because
     * the full leg depends on the framework link the delta exists to avoid, and the fast leg is the one that decides to
     * fall back ([FastDecision.FALLBACK]). The key is the delta task's own path, which [HotSwanIosReloadDeltaTask]
     * records under ([recordIosReloadDeltaStage]) and [HotReloadIosTask.deltaStageKey] reads, so one value feeds both;
     * the root project's `:` is stripped before joining.
     */
    internal fun iosDeltaReloadGraphEdge(projectPath: String, targetName: String): IosDeltaGraphEdge =
      IosDeltaGraphEdge(
        deltaTaskName = iosReloadDeltaTaskName(targetName),
        reloadTaskName = iosFastReloadTaskName(targetName),
        stageKey = projectPath.removeSuffix(":") + ":" + iosReloadDeltaTaskName(targetName),
      )

    /**
     * Whether `-PhotswanIosDynamicCache` asks for the dynamic-cache leg; everything in [registerIosDynamicCacheLeg]
     * depends on this, so it is a named, tested function. Default on for iOS simulator targets: arming needs no app
     * relaunch, a no-op build stays fast, the cold closure builds level by level in parallel
     * ([IosKlibClosure.dependencyLevels]), and every failure degrades to a named refusal with the existing framework
     * untouched. Release and device builds never reach it. Unset or empty means on; `false`, `0`, `no` and `off` (any
     * case, whitespace ignored) mean off.
     */
    internal fun iosDynamicCacheGateOpen(rawProperty: String?): Boolean {
      val raw = rawProperty?.trim()?.lowercase() ?: return true
      if (raw.isEmpty()) return true
      return raw !in IOS_DYNAMIC_CACHE_OFF_SPELLINGS
    }

    /** Every spelling that closes [iosDynamicCacheGateOpen]. Compared lower-cased and trimmed. */
    internal val IOS_DYNAMIC_CACHE_OFF_SPELLINGS: Set<String> = setOf("false", "0", "no", "off")

    /** Every spelling that turns on an iOS switch that is off by default. Compared lower-cased and trimmed. */
    internal val IOS_OPT_IN_SPELLINGS: Set<String> = setOf("true", "1", "yes", "on")

    /**
     * The JVM system property that links the reload framework into the delta tier's Kotlin world.
     *
     * A system property rather than a Gradle one, matching `IosKonanWorkers.enabled()`: this is an
     * internal A/B knob, not something a user is ever told to type.
     */
    internal const val PROP_IOS_SHARED_WORLD_RELOAD: String = "hotswan.iosSharedWorldReload"

    /** Every spelling that opens [iosSharedWorldReloadEnabled]. Compared lower-cased and trimmed. */
    internal val IOS_SHARED_WORLD_RELOAD_ON_SPELLINGS: Set<String> = setOf("true", "1", "yes", "on")

    /**
     * Whether the reload framework reads the delta tier's `deps/` caches. Default off.
     *
     * Sharing `deps/` shares `HotSwanBlocks` with the world that rendered before the warm restart, whose installed
     * bodies would then render over the new image's own code while reporting success. It also shares `Interpreter`'s
     * literal overlay, which has no clear at all.
     * TODO: flip this default only together with device-side warm-restart resets for both (the registry needs a
     *  `HotSwanBlocks.resetForWarmRestart()`; `clear()` does not reset keys and is only sound for test tear-downs).
     *
     * Unset, empty or unrecognised means off; `true`, `1`, `yes` and `on` (any case, whitespace ignored) mean on.
     */
    internal fun iosSharedWorldReloadEnabled(rawProperty: String?): Boolean {
      val raw = rawProperty?.trim()?.lowercase() ?: return false
      return raw in IOS_SHARED_WORLD_RELOAD_ON_SPELLINGS
    }

    /**
     * Everything the shared-world gate contributes to the reload framework's link, as one value, so a test can settle
     * that "off" contributes nothing (an empty list keeps the `konanc` argv unchanged) without a Kotlin/Native
     * toolchain.
     *
     * [dynamicCacheGateOpen] is a second, independent condition: nothing creates `<root>/deps` unless the
     * dynamic-cache leg registered, so without it this would hand `konanc` a `-Xcache-directory` for a tree that was
     * never built.
     */
    internal fun iosReloadFrameworkSharedWorldArgs(
      rawProperty: String?,
      cacheRoot: File,
      dynamicCacheGateOpen: Boolean,
    ): List<String> = if (dynamicCacheGateOpen && iosSharedWorldReloadEnabled(rawProperty)) {
      IosKonanInvocation.reloadFrameworkExtraArguments(IosDynamicCacheLayout(cacheRoot))
    } else {
      emptyList()
    }

    /**
     * `build/hotswan-ios-dyncache/<target>`: the one derivation of the `deps/` `app/` `reload/` layout root, shared by
     * [registerIosDynamicCacheLeg] and the reload-framework registration so the two readers cannot drift apart.
     */
    internal fun iosDynamicCacheRootDir(project: Project, targetName: String): Provider<Directory> =
      project.layout.buildDirectory.dir("$IOS_DYNAMIC_CACHE_ROOT_DIR/$targetName")

    /** The build-directory child [iosDynamicCacheRootDir] resolves under. */
    internal const val IOS_DYNAMIC_CACHE_ROOT_DIR: String = "hotswan-ios-dyncache"

    /**
     * The worker warm-up the IDE's pre-warm runs when resident saves are on: the unit step, then the delta step, whose
     * cache inputs [registerIosDynamicCacheForTarget] sets. Two tasks, because a cancelled build finishes the task it
     * is in and starts no other. Both write only `build/hotswan-resident/<target>/warmup`.
     */
    internal fun registerIosResidentWarmup(project: Project, targetName: String) {
      val residentWarmupName = "hotswanIosResidentWarmup" + targetName.replaceFirstChar { it.uppercaseChar() }
      if (residentWarmupName in project.tasks.names) return
      val scratch = project.layout.buildDirectory.dir("hotswan-resident/$targetName")
      // The file the IDE's pre-warm names: the one its selected editor shows.
      val source = project.providers.gradleProperty("hotswanIosWarmupSource")
      val unitStep = project.tasks.register(
        "hotswanIosResidentWarmupUnit" + targetName.replaceFirstChar { it.uppercaseChar() },
        HotSwanIosResidentWarmupUnitTask::class.java,
      ) { task ->
        task.dynamicCacheRoot.set(iosDynamicCacheRootDir(project, targetName))
        task.scratchDir.set(scratch)
        task.preferredSource.set(source)
      }
      project.tasks.register(residentWarmupName, HotSwanIosResidentWarmupTask::class.java) { task ->
        task.dynamicCacheRoot.set(iosDynamicCacheRootDir(project, targetName))
        task.scratchDir.set(scratch)
        task.dependsOn(unitStep)
      }
      // The parity report: every file compiled alone against the installed build, compared with its streams.
      project.tasks.register(
        "hotswanIosResidentParity" + targetName.replaceFirstChar { it.uppercaseChar() },
        HotSwanIosResidentParityTask::class.java,
      ) { task ->
        task.dynamicCacheRoot.set(iosDynamicCacheRootDir(project, targetName))
        task.scratchDir.set(scratch)
        task.onlyFiles.set(project.providers.gradleProperty("hotswanIosParityFiles"))
      }
    }

    /**
     * The warning for a module with more than one debug framework on one iOS target, pure so a test pins the
     * wording. The dynamic-cache leg registers `hotswanIosDynamicFramework<Target>`, keyed on the target, so the
     * second framework contributes nothing; and [xcodeFrameworkTaskWaitsForDynamicFramework] ignores the framework
     * name, so the ignored framework's Xcode assemble task still waits for a dynamic framework built into the other
     * framework's directory. The message says which framework HotSwan bound to, which it did not, and that the
     * unbound one builds without the dynamic-cache topology (it links exactly as it would without HotSwan).
     */
    internal fun iosMultipleDebugFrameworksWarning(
      targetName: String,
      boundFrameworkName: String,
      ignoredFrameworkName: String,
    ): String =
      "hotswan: iOS target '$targetName' declares more than one DEBUG framework binary, and the " +
        "dynamic-cache reload topology supports exactly one per target — there is a single cache root, " +
        "a single stub and a single package task. HotSwan bound to '$boundFrameworkName' (the first one " +
        "declared) and did NOT configure '$ignoredFrameworkName': that framework still links exactly as " +
        "it would without this plugin, but it gets no dynamic-cache framework, so an Xcode build that " +
        "embeds '$ignoredFrameworkName' will not hot-reload. Declare the framework you reload as the " +
        "FIRST DEBUG binary of this target, or split the second one into its own module."

    /**
     * A note about the consumer's Compose Multiplatform version, or `null` when there is nothing worth saying. The
     * bands reflect what has been run, not a policy:
     *
     *  - 1.11.x and 1.12.x: no note. `hotswan-ios` compiles against 1.11.0 (Compose is compile-only there, so the
     *    oldest verified line is the link floor), its suites also pass against 1.12.0, and a 1.12.0 app reloads on the
     *    simulator through the instant path. On 1.12 the delta tier can be off where Kotlin/Native cannot cache a library
     *    (`No inline function reference` for `DisposableEffectScope.onDispose`); the topology-off warning says so at
     *    build time, which is where it can name the libraries.
     *  - 1.10.x: works, degraded. `RecomposerInfo.errorState` arrived in the androidx Compose runtime 1.11, so below
     *    it the shape-moved keep gate cannot prove safety and falls back to the full reload (the fail-closed path).
     *  - anything else: unknown, and said so.
     *
     * The note speaks only in CMP versions, never androidx runtime versions. The caller reads the version
     * reflectively from CMP's own plugin, so no dependency is resolved ([iosConsumerComposeVersion]).
     */
    internal fun iosComposeSupportNote(version: String?): String? {
      if (version.isNullOrBlank()) return null // the plugin is not applied, or is a shape we cannot read
      val parts = version.trim().split('.', '-')
      val major = parts.getOrNull(0)?.toIntOrNull() ?: return unknownComposeNote(version)
      val minor = parts.getOrNull(1)?.toIntOrNull() ?: return unknownComposeNote(version)
      return when {
        major == 1 && minor in 11..12 -> null // the verified band: say nothing
        major == 1 && minor == 10 ->
          "hotswan: Compose Multiplatform $version is BELOW the 1.11 line where " +
            "`RecomposerInfo.errorState` exists, so the iOS keep gate cannot prove a shape-moved reload " +
            "is safe and takes the full reload instead. Nothing breaks — this is the documented " +
            "fail-closed path, and it has been observed working on a 1.10.3 app. Move to " +
            "1.11 or 1.12 for the instant path on shape-moving edits."
        else -> unknownComposeNote(version)
      }
    }

    private fun unknownComposeNote(version: String): String =
      "hotswan: Compose Multiplatform $version is outside every version HotSwan has been run against " +
        "(the tested range is 1.10.0 to 1.12.x, verified at 1.11.x and 1.12.x). HotSwan will not change your " +
        "Compose version and does not gate on it; this is a heads-up, not a refusal."

    /**
     * The consumer's CMP version from CMP's own Gradle plugin constant, or `null` when it cannot be read. The
     * reflection avoids resolving `androidx.compose.runtime:runtime` off the compile classpath, which would cost a
     * configuration resolution at configuration time. Fails soft in every direction (absent plugin, renamed class,
     * changed field): `null` makes [iosComposeSupportNote] say nothing.
     */
    internal fun iosConsumerComposeVersion(loader: ClassLoader): String? = runCatching {
      loader.loadClass("org.jetbrains.compose.ComposeBuildConfig")
        .getField("composeVersion")
        .get(null) as? String
    }.getOrNull()

    /**
     * Whether a KGP Xcode task must wait for this target's debug dynamic framework. KGP names the per-target half with
     * the target appended (`assemble<BuildType>AppleFrameworkForXcode<TargetCap>`, ...) and the Xcode-driven half with
     * no suffix (`embedAndSignAppleFrameworkForXcode`); the latter already depends on the per-target half of the target
     * Xcode selected, so wiring the suffixed half suffices without reading `SDK_NAME` / `CONFIGURATION`, and keeps device
     * and release Xcode builds from waiting on the simulator cache.
     *
     * The build type is part of the predicate because [HotSwanIosDynamicFrameworkTask] exists only for the debug
     * framework. It is a substring check, so a framework base name containing `Debug` keeps an over-wide edge on its
     * release task, never a narrower one. The first clause is a readability guard: `substringAfterLast` returns the
     * whole name when the marker is absent, which never equals a non-empty [targetCap].
     */
    internal fun xcodeFrameworkTaskWaitsForDynamicFramework(
      taskName: String,
      targetCap: String,
      buildTypeCap: String,
    ): Boolean =
      taskName.contains(XCODE_FRAMEWORK_TASK_MARKER) &&
        taskName.substringAfterLast(XCODE_FRAMEWORK_TASK_MARKER) == targetCap &&
        taskName.contains(buildTypeCap)

    /**
     * Whether this compile may emit the delta install entry. Same session constants as
     * [iosDeltaAutoDerivationEnabled], but the task-name clause is widened by the IDE's phase-2 flag; see
     * [iosDeltaDeclsRequested] for why the witness predicate must not widen with it.
     */
    internal fun iosDeltaDeclsEnabled(
      project: Project,
      isIosSim: Boolean,
      targetName: String,
    ): Boolean = isIosSim &&
      iosDynamicCacheGateOpen(project.providers.gradleProperty(PROP_IOS_DYNAMIC_CACHE).orNull) &&
      iosDeltaDeclsRequested(
        project.gradle.startParameter.taskNames,
        iosFastReloadTaskName(targetName),
        reuseFastCompile = project.providers.gradleProperty(PROP_IOS_REUSE_FAST_COMPILE)
          .orNull?.trim()?.equals("true", ignoreCase = true) == true,
      )

    /**
     * Whether this compile may derive its own reload-delta set. All three conditions are load-bearing:
     *
     *  1. The iOS simulator target, as in [effectiveDeltaInstallDecls]: the entry has a fixed `CallableId` and a fixed
     *     containing-file name, so it must never be generated into another target's klib, least of all the shipping
     *     `iosArm64` one.
     *  2. An open dynamic-cache gate ([iosDynamicCacheGateOpen]): a delta only loads into the dynamic-cache topology,
     *     and the gate also enables the file-local promotion a carried body needs.
     *  3. This invocation asked for the fast reload task ([iosDeltaAutoDerivationRequested]); otherwise an Xcode
     *     build, an `assemble` or an IDE sync would put an install entry into the klib that ships. It is the request
     *     rather than the task graph because `freeCompilerArgs` is configured long before the graph exists.
     *
     * None of these moves between two saves of the same file, so none costs a configuration-cache entry.
     */
    internal fun iosDeltaAutoDerivationEnabled(
      project: Project,
      isIosSim: Boolean,
      targetName: String,
    ): Boolean = isIosSim &&
      iosDynamicCacheGateOpen(project.providers.gradleProperty(PROP_IOS_DYNAMIC_CACHE).orNull) &&
      iosDeltaAutoDerivationRequested(
        project.gradle.startParameter.taskNames,
        iosFastReloadTaskName(targetName),
      )

    /**
     * The `freeCompilerArgs` the iOS simulator promote pass ([registerIosRememberPromotePass]) adds to the `main`
     * compile:
     *
     *  - `promoteRememberSaveable=true` turns the promote pass on;
     *  - `injectIosReloadableRoot=true` swaps `ComposeUIViewController { }` for `hotSwanComposeUIViewController { }`;
     *  - `enabled=false` turns the pre-pass's `@Composable` key-wrap off (it trips the K/N backend with
     *    `NoSuchElementException: List is empty`);
     *  - `-Xcompiler-plugin-order=<pre> > <compose>` runs the promote before Compose lowers `remember` into
     *    `composer.cache(...)`, after which there is no call to rewrite;
     *  - `typedState=false` only when [PROP_IOS_TYPED_STATE] is off, so the default list is unchanged.
     *
     * Each `-P` and its `plugin:<id>:<key>=<value>` payload are separate argv tokens.
     */
    internal fun iosRememberPromoteCompilerArgs(typedState: Boolean = true): List<String> = listOf(
      "-P",
      "plugin:$PRE_COMPILER_PLUGIN_ID:promoteRememberSaveable=true",
      // Swaps `ComposeUIViewController { }` for `hotSwanComposeUIViewController { }` so the entry content is wrapped
      // in HotSwanReloadableRoot with no source change. Runs before Compose lowering like the promote pass; inert if
      // `hotswan-ios` is absent.
      "-P",
      "plugin:$PRE_COMPILER_PLUGIN_ID:injectIosReloadableRoot=true",
      "-P",
      "plugin:$PRE_COMPILER_PLUGIN_ID:enabled=false",
      "-Xcompiler-plugin-order=$PRE_COMPILER_PLUGIN_ID>$COMPOSE_COMPILER_PLUGIN_INTERNAL_ID",
    ) + if (typedState) emptyList() else listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:typedState=false")

    /**
     * [iosRememberPromoteCompilerArgs] gated on the [InterpreterExtension.iosPromoteRemember] opt-out: empty when
     * disabled, so the compile carries no promote flags.
     */
    internal fun iosRememberPromoteCompilerArgsIfEnabled(promoteEnabled: Boolean, typedState: Boolean = true): List<String> =
      if (promoteEnabled) iosRememberPromoteCompilerArgs(typedState) else emptyList()

    /**
     * Whether [registerM0ProloguePass] adds the main `:interpreter-compiler` jar to a native `main` plugin classpath:
     * the union of every pass that hook can drive. Extracted so [IosOptOutNotInertTest] calls the same decision the
     * attachment site uses instead of restating it.
     */
    internal fun mainPluginJarRequestedForNative(project: Project, isIosSim: Boolean): Boolean =
      injectM0PrologueEnabled(project) ||
        effectiveInjectM1Adapter(project, isIosSim) ||
        effectiveReloadAdapterBlanket(project, isIosSim) ||
        effectiveLiteralPatchingForNative(project, isIosSim) ||
        effectiveDeltaInstallDecls(project, isIosSim).isNotEmpty() ||
        effectivePromoteFileLocalRefs(project, isIosSim)

    /**
     * Whether [registerIosRememberPromotePass] adds the `:interpreter-compiler-pre` jar to the iOS simulator `main`
     * plugin classpath. Two independent passes attach it, the promote/root-wrap pass and the op-stream manifest pass,
     * which is why each emits the key-wrap kill switch (`enabled=false`) itself; see
     * [opStreamManifestCompilerArgsIfEnabled]. The caller is already simulator-scoped, hence no `isIosSim`.
     */
    internal fun prePluginJarRequestedForIosSim(project: Project): Boolean =
      iosPromoteRememberEnabled(project) || effectiveEmitOpStreamManifest(project, isIosSim = true)

    /**
     * Resolves the [InterpreterExtension.iosPromoteRemember] opt-out, defaulting to `true` when the extension is
     * absent. Read lazily inside [registerIosRememberPromotePass]'s blocks so an opt-out evaluated after this plugin's
     * `apply` is honoured.
     */
    internal fun iosPromoteRememberEnabled(project: Project): Boolean =
      project.extensions.findByType(InterpreterExtension::class.java)
        ?.iosPromoteRemember?.getOrElse(true) ?: true

    /**
     * Drops repeated `-P plugin:<id>:<key>=<value>` pairs and repeated `-Xcompiler-plugin-order` edges.
     *
     * Both iOS simulator pre-plugin passes emit `pre:enabled=false` and the same plugin-order edge, because either can
     * attach the jar alone, but kotlinc rejects a repeated plugin option ("Multiple values are not allowed for plugin
     * option ...compiler.pre:enabled"). `-P` and its payload are separate argv tokens, so a flat `distinct()` would
     * collapse the `-P` markers and re-pair the survivors wrongly; pairs are consumed together, and every other token
     * keeps its position and first occurrence.
     */
    internal fun dedupePluginOptionArgs(args: List<String>): List<String> {
      val out = mutableListOf<String>()
      val seenPairs = mutableSetOf<String>()
      val seenOrders = mutableSetOf<String>()
      var i = 0
      while (i < args.size) {
        val token = args[i]
        when {
          token == "-P" && i + 1 < args.size -> {
            val payload = args[i + 1]
            if (seenPairs.add(payload)) {
              out += token
              out += payload
            }
            i += 2
          }
          token.startsWith("-Xcompiler-plugin-order=") -> {
            if (seenOrders.add(token)) out += token
            i += 1
          }
          else -> {
            out += token
            i += 1
          }
        }
      }
      return out
    }

    /**
     * The op-stream manifest pass's arguments for the iOS simulator `main` compile, empty when not [enabled]. It runs
     * before Compose lowering because the producer matches pre-lowering source shapes, and carries its own plugin-order
     * edge and `enabled=false`: the pre-plugin's key-wrap defaults to on and trips the K/N backend, and this pass can
     * attach the jar without the promote pass. [dedupePluginOptionArgs] removes the duplicates when both are on;
     * [IosOptOutNotInertTest] pins the invariant.
     *
     * [memoSlots] makes the streams pay Compose's lambda-memoization slots and [memoReinitArm] says the adapter arms
     * each lambda cache site (exactly when [effectivePromoteFileLocalRefs] is on). A resident compile replays this list
     * with the installed build's command line, so a resident save and its installed build agree. [wrapContent] and
     * [layoutKeys] need no memo model.
     */
    internal fun opStreamManifestCompilerArgsIfEnabled(
      enabled: Boolean,
      memoSlots: Boolean = false,
      memoReinitArm: Boolean = false,
      groupKeys: Boolean = false,
      wrapContent: Boolean = false,
      layoutKeys: Boolean = false,
      inlineWrap: Boolean = false,
      elementKeys: Boolean = false,
      callGroups: Boolean = false,
      literalReads: Boolean = false,
      effectGroups: Boolean = false,
    ): List<String> =
      if (!enabled) {
        emptyList()
      } else {
        listOf(
          "-P",
          "plugin:$PRE_COMPILER_PLUGIN_ID:emitOpStreamManifest=true",
          "-P",
          "plugin:$PRE_COMPILER_PLUGIN_ID:enabled=false",
          "-Xcompiler-plugin-order=$PRE_COMPILER_PLUGIN_ID>$COMPOSE_COMPILER_PLUGIN_INTERNAL_ID",
        ) + (if (wrapContent) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:wrapContent=true") else emptyList()) +
          (if (literalReads) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:literalReads=true") else emptyList()) +
          (if (layoutKeys) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:layoutKeys=true") else emptyList()) +
          (if (elementKeys) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:elementKeys=true") else emptyList()) + if (memoSlots) {
            listOf(
              "-P",
              "plugin:$PRE_COMPILER_PLUGIN_ID:memoSlots=true",
              "-P",
              "plugin:$PRE_COMPILER_PLUGIN_ID:memoReinitArm=$memoReinitArm",
            ) + if (memoReinitArm) {
              (if (groupKeys) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:groupKeys=true") else emptyList()) +
                (if (inlineWrap) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:inlineWrap=true") else emptyList()) +
                (if (callGroups) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:callGroups=true") else emptyList()) +
                (if (callGroups && effectGroups) listOf("-P", "plugin:$PRE_COMPILER_PLUGIN_ID:effectGroups=true") else emptyList())
            } else {
              // Without the arm the adapter keys no memo site by its captures, so a re-entered group's memo slots
              // would not match the model.
              emptyList()
            }
          } else {
            // Group keys need the memo model: a re-entered compiled group must find its interior slots paid.
            emptyList()
          }
      }

    /**
     * Resolves the [InterpreterExtension.emitOpStreamManifest] opt-in, defaulting to `false` when the extension is
     * absent. Read lazily inside [registerIosRememberPromotePass]'s blocks so an opt-in evaluated after `apply` is
     * honoured.
     */
    internal fun emitOpStreamManifestEnabled(project: Project): Boolean =
      project.extensions.findByType(InterpreterExtension::class.java)
        ?.emitOpStreamManifest?.getOrElse(false) ?: false

    /**
     * The project dependencies a framework binary may legally `export(...)`: the paths of every `ProjectDependency`
     * declared in one of [apiConfigurationNames], sorted and de-duplicated so two builds export the same set.
     *
     * Only `api`, because KGP validates each exported coordinate against the compilation's api bucket and fails the
     * link ("Following dependencies exported in the ... binary are not specified as API dependencies") otherwise.
     *
     * Reads `Configuration.dependencies` only (never resolves) and tolerates a missing configuration, so it is safe at
     * configuration time and unit-testable with `ProjectBuilder`.
     */
    internal fun exportableApiProjectPaths(project: Project, apiConfigurationNames: Collection<String>): Set<String> {
      val out = sortedSetOf<String>()
      apiConfigurationNames.forEach { name ->
        val cfg = project.configurations.findByName(name) ?: return@forEach
        cfg.dependencies.withType(ProjectDependency::class.java).forEach { dep ->
          // Never the project itself: a framework's own module is already its ObjC surface.
          if (dep.path != project.path) out.add(dep.path)
        }
      }
      return out
    }

    /**
     * The `api` configuration names of every source set that contributes to [nativeTarget]'s `main` compilation; the
     * KGP-shaped half of [exportableApiProjectPaths], kept separate so the walk stays unit-testable.
     *
     * The `dependsOn` closure is walked explicitly: when this runs, `compilation.allKotlinSourceSets` can yield only
     * the leaf set (`iosSimulatorArm64Main`), missing an `api(...)` declared in `commonMainApi`. The KMP hierarchy is
     * the `dependsOn` graph (`iosSimulatorArm64Main` to `iosMain` to `appleMain` to `nativeMain` to `commonMain`),
     * which is exactly the closure KGP validates an export against.
     */
    internal fun mainCompilationApiConfigurationNames(nativeTarget: KotlinNativeTarget): List<String> {
      val compilation = nativeTarget.compilations.findByName(KOTLIN_MAIN_COMPILATION_NAME) ?: return emptyList()
      val seen = LinkedHashSet<KotlinSourceSet>()
      val queue = ArrayDeque<KotlinSourceSet>()
      queue += compilation.allKotlinSourceSets
      queue += compilation.defaultSourceSet
      while (queue.isNotEmpty()) {
        val sourceSet = queue.removeFirst()
        if (!seen.add(sourceSet)) continue
        queue += sourceSet.dependsOn
      }
      return seen.map { it.apiConfigurationName }
    }

    /**
     * Aggregate the registrar fqNames across the dependency modules' `exit-registrars.json` contents
     * ([jsonContents], one entry per dependency; a `null`/blank/absent/malformed file tolerated) into a
     * single de-duplicated, deterministically-sorted list. Pure → unit-tested.
     */
    internal fun aggregateCrossModuleExitRegistrars(jsonContents: List<String?>): List<String> =
      jsonContents.flatMap { parseExitRegistrarsJson(it) }.toSortedSet().toList()

    /**
     * Parse an `exit-registrars.json` document (a plain JSON array of fqName strings, the schema
     * `ExitRegistrarManifestWriter` writes) into the list of fqNames. Tolerant: a `null`/blank input yields
     * an empty list (never throws). Hand-rolled (no kotlinx.serialization on the plugin classpath), mirroring
     * the manifest readers in `HotReloadIosTask`. Pure → unit-tested.
     */
    internal fun parseExitRegistrarsJson(text: String?): List<String> {
      if (text.isNullOrBlank()) return emptyList()
      return EXIT_REGISTRAR_QUOTED.findAll(text).map { unescapeJsonString(it.groupValues[1]) }.toList()
    }

    /**
     * The `freeCompilerArgs` tokens carrying the aggregated [fqNames] to the pre-plugin's
     * [OPTION_CROSS_MODULE_EXIT_REGISTRARS] option: a single `-P` + `plugin:<id>:<key>=<fq1>;<fq2>;...` pair, or an
     * empty list when [fqNames] is empty.
     *
     * `;` rather than a comma: the Kotlin CLI splits every `-P` value on `,` with no escape mechanism
     * (`PluginsOptionsParser`), so a CSV would parse as several plugin options and fail with
     * `Wrong plugin option format`, and repeated `-P` occurrences are rejected because the option does not allow
     * multiple occurrences. The pre-plugin's `processOption` splits on `;` (and `,` for callers that bypass the CLI).
     * A fully qualified name never contains `;`.
     */
    internal fun crossModuleExitRegistrarArgs(fqNames: List<String>): List<String> =
      if (fqNames.isEmpty()) {
        emptyList()
      } else {
        listOf(
          "-P",
          "plugin:$PRE_COMPILER_PLUGIN_ID:$OPTION_CROSS_MODULE_EXIT_REGISTRARS=${fqNames.joinToString(";")}",
        )
      }

    /** Matches one JSON string literal (its escaped body captured in group 1). */
    private val EXIT_REGISTRAR_QUOTED = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** Reverse `ExitRegistrarManifestWriter.jsonString`'s escaping (fqNames are plain, but stay robust). */
    private fun unescapeJsonString(s: String): String {
      if ('\\' !in s) return s
      val out = StringBuilder(s.length)
      var i = 0
      while (i < s.length) {
        val c = s[i]
        if (c == '\\' && i + 1 < s.length) {
          when (s[i + 1]) {
            '"' -> out.append('"')
            '\\' -> out.append('\\')
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'u' -> if (i + 6 <= s.length) {
              out.append(s.substring(i + 2, i + 6).toInt(16).toChar())
              i += 4
            }
            else -> out.append(s[i + 1])
          }
          i += 2
        } else {
          out.append(c)
          i++
        }
      }
      return out.toString()
    }

    /**
     * The `freeCompilerArgs` the funKey-prologue pass ([registerM0ProloguePass]) adds to a native `main` compile:
     *
     *  - `injectM0Prologue=true` turns the [RegistryPrologueInjector] pass on;
     *  - `-Xcompiler-plugin-order=<compose> > <hotswan-main>` runs the injection after Compose lowers `@Composable`,
     *    so the prologue lands before `$composer.startRestartGroup(K)` and stays balanced.
     *
     * Each `-P` and its `plugin:<id>:<key>=<value>` payload are separate argv tokens.
     */
    internal fun injectM0PrologueCompilerArgs(): List<String> = listOf(
      "-P",
      "plugin:$COMPILER_PLUGIN_ID:$OPTION_INJECT_M0_PROLOGUE=true",
      "-Xcompiler-plugin-order=$COMPOSE_COMPILER_PLUGIN_INTERNAL_ID>$COMPILER_PLUGIN_ID",
    )

    /**
     * [injectM0PrologueCompilerArgs] when [enabled] ([InterpreterExtension.injectM0Prologue]), otherwise an empty list
     * so the native `main` compile carries no prologue flags.
     */
    internal fun injectM0PrologueCompilerArgsIfEnabled(enabled: Boolean): List<String> =
      if (enabled) injectM0PrologueCompilerArgs() else emptyList()

    /**
     * Resolves the [InterpreterExtension.injectM0Prologue] opt-in, defaulting to `false` when the extension is absent.
     * Read lazily inside [registerM0ProloguePass]'s blocks so an opt-in evaluated after `apply` is honoured.
     */
    internal fun injectM0PrologueEnabled(project: Project): Boolean =
      project.extensions.findByType(InterpreterExtension::class.java)
        ?.injectM0Prologue?.getOrElse(false) ?: false

    /**
     * Resolves the [InterpreterExtension.injectReloadAdapter] flag, defaulting to `false` when the extension is absent
     * or the flag is unset. Read lazily inside [registerM0ProloguePass]'s blocks so a value set after `apply` is
     * honoured.
     */
    internal fun injectReloadAdapterEnabled(project: Project): Boolean =
      project.extensions.findByType(InterpreterExtension::class.java)
        ?.injectReloadAdapter?.getOrElse(false) ?: false

    /**
     * Resolves the [InterpreterExtension.reloadAdapterBlanket] flag, defaulting to `false` when the extension is absent
     * or the flag is unset. Read lazily inside [registerM0ProloguePass]'s blocks so a value set after `apply` is
     * honoured.
     */
    internal fun reloadAdapterBlanketEnabled(project: Project): Boolean =
      project.extensions.findByType(InterpreterExtension::class.java)
        ?.reloadAdapterBlanket?.getOrElse(false) ?: false

    /**
     * Resolves the [InterpreterExtension.literalPatching] flag. Its convention is `true` (set in [apply]), so a module
     * with the plugin resolves `true` unless it opts out; `false` when the extension is absent. Read lazily inside
     * [registerM0ProloguePass]'s blocks so an opt-out evaluated after `apply` is honoured.
     */
    internal fun literalPatchingEnabled(project: Project): Boolean =
      project.extensions.findByType(InterpreterExtension::class.java)
        ?.literalPatching?.getOrElse(false) ?: false

    /**
     * The effective literal-wrap decision for a native `main` compile: only for an iOS simulator target and when
     * [literalPatchingEnabled]. The shipping iosArm64 device framework and other native targets are unaffected; the
     * literal fast path is only pushed to a booted simulator.
     */
    internal fun effectiveLiteralPatchingForNative(project: Project, isIosSim: Boolean): Boolean =
      isIosSim && literalPatchingEnabled(project)

    /**
     * The consumer's explicit value for a 3-state flag, or `null` when unset. Non-null iff the consumer set it via
     * `hotSwanCompiler { <flag>.set(x) }` or the seeding Gradle property `-Photswan.<flag>=x` (an explicit `.set`
     * wins). The conventions are seeded without `.orElse(false)` in [apply] so this stays 3-state, while
     * `getOrElse(false)` reads still resolve unset to `false`. `null` means the caller applies the per-target default.
     */
    private fun explicitFlag(
      project: Project,
      select: (InterpreterExtension) -> org.gradle.api.provider.Property<Boolean>,
    ): Boolean? =
      project.extensions.findByType(InterpreterExtension::class.java)?.let { select(it).orNull }

    /**
     * Per-target effective `injectReloadAdapter`: default on for an iOS simulator target, default off elsewhere, and an
     * explicit consumer value (either channel) wins everywhere. For non-simulator targets this is exactly
     * [injectReloadAdapterEnabled], so the iosArm64 device, other native targets and (through the `getOrElse(false)`
     * SubpluginOption path) Android/JVM keep the default-off behaviour. Read lazily inside [registerM0ProloguePass]'s
     * blocks.
     */
    internal fun effectiveInjectM1Adapter(project: Project, isIosSim: Boolean): Boolean =
      if (!isIosSim) injectReloadAdapterEnabled(project) else explicitFlag(project) { it.injectReloadAdapter } ?: true

    /**
     * Per-target effective `reloadAdapterBlanket`, with the same rule as [effectiveInjectM1Adapter], so blanket mode
     * runs on the iOS simulator reload leg without a consumer marker or knob.
     */
    internal fun effectiveReloadAdapterBlanket(project: Project, isIosSim: Boolean): Boolean =
      if (!isIosSim) reloadAdapterBlanketEnabled(project) else explicitFlag(project) { it.reloadAdapterBlanket } ?: true

    /**
     * Per-target effective `emitOpStreamManifest`: default on for the iOS simulator reload leg (the pass only adds a
     * build output and never changes emitted code), default off ([emitOpStreamManifestEnabled]) elsewhere; an explicit
     * value wins. [registerIosRememberPromotePass] is simulator-scoped, so it passes `isIosSim = true`.
     */
    internal fun effectiveEmitOpStreamManifest(project: Project, isIosSim: Boolean): Boolean =
      if (!isIosSim) emitOpStreamManifestEnabled(project) else explicitFlag(project) { it.emitOpStreamManifest } ?: true

    /**
     * The `freeCompilerArgs` for the prologue and reloadable-adapter passes on a native `main` compile; see the full
     * overload. Both share one plugin jar and one `-Xcompiler-plugin-order` edge (after Compose lowering), emitted once
     * when either is on; empty when both are off.
     */
    internal fun nativeHotReloadCompilerArgs(
      m0PrologueEnabled: Boolean,
      m1AdapterEnabled: Boolean,
    ): List<String> = nativeHotReloadCompilerArgs(m0PrologueEnabled, m1AdapterEnabled, false, false)

    /**
     * As [nativeHotReloadCompilerArgs], also threading the blanket-targeting flag
     * ([InterpreterExtension.reloadAdapterBlanket]).
     */
    internal fun nativeHotReloadCompilerArgs(
      m0PrologueEnabled: Boolean,
      m1AdapterEnabled: Boolean,
      reloadAdapterBlanketEnabled: Boolean,
    ): List<String> =
      nativeHotReloadCompilerArgs(m0PrologueEnabled, m1AdapterEnabled, reloadAdapterBlanketEnabled, false)

    /**
     * As above, plus the literal-patch wrap ([InterpreterExtension.literalPatching]). All passes share the plugin jar
     * attached by [registerM0ProloguePass] and one `-Xcompiler-plugin-order` edge after Compose lowering (the literal
     * wrap needs the lowered body). Each `-P plugin:<id>:<key>=true` payload is added only when its flag is on, and the
     * edge once when any is on; all off gives an empty list. Threading `literalPatching` here is what lets the native
     * compile wrap literals at all: without it the plugin loads for the adapter but `LiteralWrapTransformer` stays
     * dormant.
     */
    internal fun nativeHotReloadCompilerArgs(
      m0PrologueEnabled: Boolean,
      m1AdapterEnabled: Boolean,
      reloadAdapterBlanketEnabled: Boolean,
      literalPatchingEnabled: Boolean,
    ): List<String> =
      nativeHotReloadCompilerArgs(
        m0PrologueEnabled,
        m1AdapterEnabled,
        reloadAdapterBlanketEnabled,
        literalPatchingEnabled,
        emptyList(),
      )

    /**
     * As above, plus the `deltaInstallDecls` option that makes the compiler generate `hotswanInstallDeltaV1()` into this
     * module's klib.
     *
     * Only a delta build passes a non-empty [deltaInstallDecls] ([PROP_IOS_DELTA_DECLS]); an empty list adds no option.
     * That matters: the entry is generated by a FIR top-level-callable extension, which disables incremental
     * compilation for its module (KT-66735), a cost an ordinary build must not pay. The option is the same value
     * [HotSwanIosReloadDeltaTask.installDecls] receives.
     */
    internal fun nativeHotReloadCompilerArgs(
      m0PrologueEnabled: Boolean,
      m1AdapterEnabled: Boolean,
      reloadAdapterBlanketEnabled: Boolean,
      literalPatchingEnabled: Boolean,
      deltaInstallDecls: List<String>,
    ): List<String> = nativeHotReloadCompilerArgs(
      m0PrologueEnabled,
      m1AdapterEnabled,
      reloadAdapterBlanketEnabled,
      literalPatchingEnabled,
      deltaInstallDecls,
      promoteFileLocalRefs = false,
    )

    /**
     * Full overload, adding `promoteFileLocalRefs`, which decides how much of the module a delta can reach.
     *
     * Separate from [deltaInstallDecls] on purpose: the ordinary app build (no declarations named) and a delta build
     * must promote identically, or the delta would import a symbol under a name the installed image does not export.
     * So this flag tracks the topology (the iOS simulator dynamic cache), never the reload. Off adds no option.
     */
    internal fun nativeHotReloadCompilerArgs(
      m0PrologueEnabled: Boolean,
      m1AdapterEnabled: Boolean,
      reloadAdapterBlanketEnabled: Boolean,
      literalPatchingEnabled: Boolean,
      deltaInstallDecls: List<String>,
      promoteFileLocalRefs: Boolean,
      deltaLiteralOverlayDrop: Boolean = true,
      /** Off sends `memoEveryCapture=false`: the kill switch, and every compile whose streams pay no slots. */
      memoEveryCapture: Boolean = true,
      /** The compile task's name, sent with literal patching: its keys also go under `literal-keys/<scope>`. */
      literalKeysScope: String? = null,
    ): List<String> {
      if (!m0PrologueEnabled && !m1AdapterEnabled && !reloadAdapterBlanketEnabled &&
        !literalPatchingEnabled && deltaInstallDecls.isEmpty() && !promoteFileLocalRefs
      ) {
        return emptyList()
      }
      val args = mutableListOf<String>()
      if (m0PrologueEnabled) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_INJECT_M0_PROLOGUE=true"
      }
      if (m1AdapterEnabled) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_INJECT_RELOAD_ADAPTER=true"
      }
      if (reloadAdapterBlanketEnabled) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_RELOAD_ADAPTER_BLANKET=true"
      }
      if (literalPatchingEnabled) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_LITERAL_PATCHING=true"
        if (literalKeysScope != null) {
          args += "-P"
          args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_LITERAL_KEYS_SCOPE=$literalKeysScope"
        }
      }
      if (promoteFileLocalRefs) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_PROMOTE_FILE_LOCAL_REFS=true"
      }
      // Sent only to turn it off. Not gated on [deltaInstallDecls]: a reload's set usually arrives on the lazy
      // auto-derivation path, where that list is empty, so such a gate would keep the switch from reaching any delta.
      if (!deltaLiteralOverlayDrop) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_DELTA_LITERAL_OVERLAY_DROP=false"
      }
      // Only when it applies at all: the keys ride the memo re-init arm, which only a promoting compile builds.
      if (!memoEveryCapture && promoteFileLocalRefs) {
        args += "-P"
        args += "plugin:$COMPILER_PLUGIN_ID:$OPTION_MEMO_EVERY_CAPTURE=false"
      }
      args += IosDeltaEntry.installDeclsOption(COMPILER_PLUGIN_ID, deltaInstallDecls)
      args += "-Xcompiler-plugin-order=$COMPOSE_COMPILER_PLUGIN_INTERNAL_ID>$COMPILER_PLUGIN_ID"
      return args
    }

    /**
     * The declarations the current invocation's reload delta is to carry, from [PROP_IOS_DELTA_DECLS]. Empty unless a
     * delta build asked for them. Read lazily inside [registerM0ProloguePass]'s configure blocks.
     */
    internal fun deltaInstallDeclsOf(project: Project): List<String> =
      IosDeltaEntry.parseDecls(project.providers.gradleProperty(PROP_IOS_DELTA_DECLS).orNull)

    /**
     * [deltaInstallDeclsOf] scoped to the iOS simulator target, the only one a reload delta is built for. The entry has a
     * fixed `CallableId` and a fixed containing-file name, so generating it into a second target's compile of the same
     * sources would give two klib files one identity (see `FirExitRegistrarGenerationExtension`), and it would put a
     * dev-only install entry into the shipping `iosArm64` klib.
     */
    internal fun effectiveDeltaInstallDecls(project: Project, isIosSim: Boolean): List<String> =
      if (isIosSim) deltaInstallDeclsOf(project) else emptyList()

    /**
     * Kill switch for the literal-overlay drop, `-P$PROP_IOS_DELTA_LITERAL_OVERLAY_DROP=false`. On otherwise: a delta's
     * entry drops the overlay keys of each body it installs, so a literal patch made before the edit cannot shadow the
     * recompiled default. Anything but a literal `false` keeps it on.
     */
    internal fun deltaLiteralOverlayDropOf(project: Project): Boolean =
      project.providers.gradleProperty(PROP_IOS_DELTA_LITERAL_OVERLAY_DROP).orNull?.trim() != "false"

    /** [deltaLiteralOverlayDropOf] scoped to the iOS-simulator target, the only one a reload delta is built for. */
    internal fun effectiveDeltaLiteralOverlayDrop(project: Project, isIosSim: Boolean): Boolean =
      !isIosSim || deltaLiteralOverlayDropOf(project)

    /**
     * Whether this compile promotes its file-local declarations: the iOS simulator target and an open dynamic-cache
     * gate, nothing else.
     *
     *  - The target, because a promoted name is baked into the klib, and a dev-only rename in the shipping `iosArm64`
     *    klib would change what is released.
     *  - The gate, because promotion is only sound where the running image and the delta come from the same settings.
     *    In the dynamic-cache topology the app module is cached from this klib and a delta is a per-file cache of the
     *    same klib; under any other topology the device image was linked by a different build, and a promoted symbol
     *    it does not export would be missing at `dlopen`.
     *
     * It deliberately does not read `PROP_IOS_DELTA_DECLS`; see the 6-arg [nativeHotReloadCompilerArgs].
     */
    internal fun effectivePromoteFileLocalRefs(project: Project, isIosSim: Boolean): Boolean =
      isIosSim && iosDynamicCacheGateOpen(project.providers.gradleProperty(PROP_IOS_DYNAMIC_CACHE).orNull)

    // Dev-only build-type gate for the Kotlin/Native (iOS) leg. Android refuses to instrument non-debuggable variants
    // outright; Kotlin/Native cannot, so the functions below implement the strongest gate its compilation model
    // allows: [shouldFailReleaseIosInstrumentationAtConfiguration] (configuration-time CI gate) and
    // [shouldWarnForScheduledReleaseIosLink] (task-graph-time, once-per-project warning). See
    // IosReleaseBuildTypeGateTest.

    /**
     * Whether the iOS reload runtime may be `export(...)`ed on a framework binary of [buildType]: debug only, so a
     * release framework header never contains `HotSwanReloadContainerKt` (a Swift host calling it directly must use
     * `#if DEBUG`).
     *
     * This plus report-or-fail is the most Kotlin/Native allows. Android compiles per variant, so release variants get
     * no instrumentation at all. A native target has one build-type-agnostic `main` klib that both debug and release
     * frameworks link, and build types only appear at the link. So the per-binary `export` is debug-only, the `api`
     * dependency stays compilation-wide (unreferenced code is dead-stripped at the release link), and the residual is
     * reported ([shouldWarnForScheduledReleaseIosLink], [shouldFailReleaseIosInstrumentationAtConfiguration]).
     */
    internal fun shouldExportIosRuntimeForBinary(buildType: NativeBuildType): Boolean =
      buildType == NativeBuildType.DEBUG

    /**
     * `true` iff any HotSwan pass that changes what the iOS simulator `main` compilation emits is active: everything
     * riding the shared klib and therefore reaching a release framework link (the funKey prologue, the reloadable
     * adapter, the blanket flag, the literal-patch wrap, and the promote / root-wrap pre-pass).
     * [InterpreterExtension.emitOpStreamManifest] is not counted: it only adds a build output.
     *
     * Uses the same lazy resolvers as the attachment sites (simulator defaults included), so the gate reports exactly
     * what they do and a consumer that opted every pass out sees nothing. Read after project evaluation: in
     * `whenEvaluated` (fail path) and in `taskGraph.whenReady` (warn path).
     */
    internal fun iosSimHotswanInstrumentationRequested(project: Project): Boolean =
      injectM0PrologueEnabled(project) ||
        effectiveInjectM1Adapter(project, isIosSim = true) ||
        effectiveReloadAdapterBlanket(project, isIosSim = true) ||
        effectiveLiteralPatchingForNative(project, isIosSim = true) ||
        iosPromoteRememberEnabled(project)

    /**
     * [PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION] from its raw value: `true` only for an explicit `true` (case and
     * whitespace insensitive), so a mistyped value never fails a build the user did not ask to gate.
     */
    internal fun failOnReleaseIosInstrumentationRequested(rawProperty: String?): Boolean =
      rawProperty?.trim()?.equals("true", ignoreCase = true) == true

    /**
     * Configuration-time half of [registerReleaseIosInstrumentationGate]: `true` iff configuring this framework binary
     * must throw, i.e. a release binary, an instrumented compilation, and [PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION]
     * explicitly requested. Deliberately independent of the task graph, so a release CI lane can prove an instrumented
     * release framework cannot even be configured, whatever tasks it runs. Debug binaries and fully opted-out consumers
     * never fail: the property gates instrumented release frameworks, not release frameworks.
     */
    internal fun shouldFailReleaseIosInstrumentationAtConfiguration(
      binaryBuildType: NativeBuildType,
      instrumentationRequested: Boolean,
      failOnReleaseRequested: Boolean,
    ): Boolean =
      binaryBuildType == NativeBuildType.RELEASE &&
        instrumentationRequested &&
        failOnReleaseRequested

    /**
     * Task-graph-time half of [registerReleaseIosInstrumentationGate]: `true` iff the once-per-project warning must be
     * emitted for this binary: a release binary, an instrumented compilation, not yet reported ([alreadyReported], the
     * [RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY] dedup), and its own link task ([releaseLinkTaskPath], see
     * [qualifiedTaskPath]) is in [scheduledTaskPaths].
     *
     * The scheduled-link condition matters because the standard KMP template creates a release framework next to the
     * debug one, so warning on configuration would fire on nearly every build and sync. The fail path deliberately does
     * not share it (see [shouldFailReleaseIosInstrumentationAtConfiguration]).
     */
    internal fun shouldWarnForScheduledReleaseIosLink(
      scheduledTaskPaths: Set<String>,
      releaseLinkTaskPath: String,
      binaryBuildType: NativeBuildType,
      instrumentationRequested: Boolean,
      alreadyReported: Boolean,
    ): Boolean =
      binaryBuildType == NativeBuildType.RELEASE &&
        instrumentationRequested &&
        !alreadyReported &&
        releaseLinkTaskPath in scheduledTaskPaths

    /**
     * The absolute task path of [taskName] in the project at [projectPath] (`:shared` + `linkX` gives `:shared:linkX`;
     * the root project gives `:linkX`, never `::linkX`), matching the paths `TaskExecutionGraph.allTasks` reports.
     */
    internal fun qualifiedTaskPath(projectPath: String, taskName: String): String =
      if (projectPath == ":") ":$taskName" else "$projectPath:$taskName"

    /**
     * The `hotSwanCompiler { }` block that strips every pass riding an iOS simulator `main` compile: the five flags
     * [iosSimHotswanInstrumentationRequested] resolves, set to `false` (a no-op for default-off flags, but listing all
     * five keeps remedy and resolver in lockstep). Shared by the warning and failure messages so the remedies cannot
     * drift; the DSL form covers every pass in one block.
     */
    private val IOS_RELEASE_STRIP_REMEDY: String = listOf(
      "  hotSwanCompiler {",
      "    injectM0Prologue.set(false)",
      "    injectReloadAdapter.set(false)",
      "    reloadAdapterBlanket.set(false)",
      "    literalPatching.set(false)",
      "    iosPromoteRemember.set(false)",
      "  }",
    ).joinToString("\n")

    /**
     * The once-per-project warning of [registerReleaseIosInstrumentationGate], emitted at task-graph time
     * ([shouldWarnForScheduledReleaseIosLink]). Its first sentence states the trigger: this build is about to link the
     * instrumented release binary, not merely configure one. It names the binary, target and project, explains the
     * shared-compilation constraint, states what stays clean (no export on release), gives the strip remedy, names the
     * CI property, and states when it is emitted.
     */
    internal fun releaseIosInstrumentationWarning(
      projectPath: String,
      targetName: String,
      binaryName: String,
    ): String =
      "hotswan: this build is scheduled to LINK the RELEASE iOS framework binary '$binaryName' " +
        "(target '$targetName', project '$projectPath') from a HotSwan-INSTRUMENTED compilation. " +
        "HotSwan hot reload is a DEVELOPMENT-ONLY " +
        "tool, but Kotlin/Native compiles ONE build-type-agnostic 'main' klib per target and links BOTH " +
        "the Debug and the Release framework from it — so, unlike Android (where instrumentation is " +
        "scoped to debuggable variants and a release APK carries zero HotSwan), the reload adapters / " +
        "funKey prologues / literal-patch wraps / remember-promotion in that klib also reach this " +
        "Release binary. HotSwan does keep the Release framework's PUBLIC surface clean: the reload " +
        "runtime is export()ed on DEBUG framework binaries ONLY, so no HotSwan ObjC symbol appears in " +
        "the Release header (Swift code that references HotSwanReloadContainerKt must live under " +
        "#if DEBUG). To ship a Release framework with ZERO HotSwan in it, strip the passes for that " +
        "build:\n$IOS_RELEASE_STRIP_REMEDY\n(or run the release lane without applying the HotSwan " +
        "plugin). To make CI FAIL instead of warn when this happens, set " +
        "-P$PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION=true. This warning is emitted once per project, " +
        "and only when a Release framework link task is actually scheduled — configuring a Release " +
        "binary alone (which the default KMP template always does) never warns."

    /**
     * The configuration error of the CI gate ([PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION],
     * [shouldFailReleaseIosInstrumentationAtConfiguration]). Names the property that triggered it, the binary, the
     * Kotlin/Native constraint, and every way out.
     */
    internal fun releaseIosInstrumentationFailureMessage(
      projectPath: String,
      targetName: String,
      binaryName: String,
    ): String =
      "hotswan: $PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION=true, and the RELEASE iOS framework binary " +
        "'$binaryName' (target '$targetName', project '$projectPath') is configured while HotSwan's iOS " +
        "hot-reload instrumentation is active. Kotlin/Native links Debug and Release framework binaries " +
        "from ONE shared 'main' compilation, so the instrumented klib would reach this Release binary. " +
        "Either strip the passes for this build:\n$IOS_RELEASE_STRIP_REMEDY\nor run this lane without " +
        "the HotSwan plugin applied, or drop -P$PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION to downgrade " +
        "this to the once-per-project warning."

    /**
     * `hotswan.failOnReleaseIosInstrumentation`: when `true`, [registerReleaseIosInstrumentationGate] throws a
     * configuration [GradleException] ([releaseIosInstrumentationFailureMessage]) instead of warning, for a release CI
     * lane that must prove no instrumented release iOS framework can be configured.
     *
     * The failure fires whenever an instrumented release framework binary is configured, before any task selection
     * ([shouldFailReleaseIosInstrumentationAtConfiguration]); the warning only fires when that binary's link task is
     * scheduled ([shouldWarnForScheduledReleaseIosLink]). Absent means warn-only; only an explicit `true` fails
     * ([failOnReleaseIosInstrumentationRequested]).
     */
    internal const val PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION: String =
      "hotswan.failOnReleaseIosInstrumentation"

    /**
     * `extraProperties` marker for the once-per-project warning of [registerReleaseIosInstrumentationGate], in the same
     * classloader-neutral store [APPLIED_MARKER_KEY] uses, so a plugin loaded by two classloaders still warns at most
     * once per project.
     */
    internal const val RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY: String =
      "com.skydoves.compose.hotswan.compiler.releaseIosInstrumentationReported"

    /**
     * The iOS simulator native target names the reload leg supports (lowercased for matching). `iosX64` is not here:
     * `:interpreter-runtime-ios` ships arm64 only ([IOS_RUNTIME_TARGET_NAMES]), so a reload task for it could never
     * work and the iOS compiler passes would reference a runtime missing from its compile classpath.
     */
    internal val IOS_SIMULATOR_TARGET_NAMES: Set<String> =
      setOf("iossimulatorarm64")

    /**
     * The iOS native target names `:interpreter-runtime-ios` publishes a variant for, i.e. the targets HotSwan can be
     * wired onto. Must mirror the target list in `hotswan-ios/build.gradle.kts`; `iosX64` is absent because Compose
     * Multiplatform no longer publishes an `iosX64` artifact. Any other iOS target is left untouched (HotSwan inert)
     * rather than wired to a coordinate that cannot resolve. See [registerIosRuntimeAutoWire].
     */
    internal val IOS_RUNTIME_TARGET_NAMES: Set<String> =
      setOf("iossimulatorarm64", "iosarm64")

    /** Lowercased name prefix shared by every iOS native target (`iosArm64`, `iosSimulatorArm64`, `iosX64`). */
    internal const val IOS_TARGET_NAME_PREFIX: String = "ios"

    /**
     * The default Kotlin `major`.`minor` line, which `hotswan-ios` builds `:interpreter-runtime-ios` with and publishes
     * under the plain version. Consumers at or above it resolve that artifact; older lines resolve a qualified
     * coordinate from [IOS_RUNTIME_QUALIFIED_KOTLIN_LINES], or nothing. See [iosRuntimeVersionFor].
     *
     * A KLIB records an `abi_version`, and a consuming compiler refuses one newer than itself in the KLIB resolver,
     * before any HotSwan code runs, so a real per-line build is the only fix. `-Xklib-abi-version` relabelling only
     * moves the failure into the older IR deserializer (`InvalidProtocolBufferException` in `linkKlibs`).
     *
     * Bump together with `hotswanIosKotlinVersion` in `hotswan-ios/gradle.properties` (a separate build).
     */
    internal const val MIN_IOS_RUNTIME_KOTLIN_MAJOR: Int = 2

    /** Minor half of [MIN_IOS_RUNTIME_KOTLIN_MAJOR]. */
    internal const val MIN_IOS_RUNTIME_KOTLIN_MINOR: Int = 4

    /** KGP's invariant name for a target's production compilation. */
    internal const val KOTLIN_MAIN_COMPILATION_NAME: String = "main"

    /**
     * `true` iff HotSwan publishes an `:interpreter-runtime-ios` variant for this native target, i.e. iff
     * the runtime may be wired onto it. Pure → unit-tested. See [IOS_RUNTIME_TARGET_NAMES].
     */
    internal fun isHotswanIosRuntimeTarget(
      platformType: KotlinPlatformType,
      targetName: String,
    ): Boolean =
      platformType == KotlinPlatformType.native &&
        targetName.lowercase() in IOS_RUNTIME_TARGET_NAMES

    /**
     * The Kotlin `major.minor` lines older than the default one that get a dedicated `:interpreter-runtime-ios` build,
     * each keyed to the version qualifier its coordinate carries.
     *
     * The default line ([MIN_IOS_RUNTIME_KOTLIN_MAJOR].[MIN_IOS_RUNTIME_KOTLIN_MINOR]) publishes under the plain version
     * and needs no entry: a newer consumer reads it fine (a compiler accepts any ABI `<=` its own). `2.3` is here
     * because many Compose Multiplatform iOS projects are on Kotlin 2.3.x, which cannot read a 2.4.0-ABI KLIB.
     *
     * Must stay in sync with the publishing matrix in `hotswan-ios`; the guard in `hotswan-ios/build.gradle.kts`
     * derives the same qualifier from the Kotlin version it builds with and fails the publish if the two disagree.
     * That separate Gradle build cannot share this constant.
     */
    internal val IOS_RUNTIME_QUALIFIED_KOTLIN_LINES: Map<String, String> =
      mapOf("2.3" to "-kotlin2.3")

    /**
     * The published `:interpreter-runtime-ios` version a consumer on [kotlinVersion] can read, derived from
     * [baseVersion], or `null` when HotSwan publishes no variant that old (the caller then leaves iOS alone). Older
     * compilers refuse a KLIB with a newer `abi_version`, so the runtime is built once per Kotlin line.
     *
     * A version qualifier rather than a classifier or Gradle attribute: the runtime is several per-target artifacts
     * (`interpreter-runtime-ios`, `-native`, `-compose`) that must move together, and the publishing build stamps one
     * `VERSION_NAME`, so every sibling coordinate in every POM already matches. A classifier or artifactId rename would
     * also break the name-based `alreadyHasInterpreterRuntimeIos` opt-out.
     *
     * Compares only `major.minor` (a 2.4.10 compiler stamps `abi_version=2.4.0`) and ignores qualifiers. Fails open on
     * an unparseable version: a resolution error naming HotSwan beats HotSwan going silently inert.
     */
    internal fun iosRuntimeVersionFor(kotlinVersion: String, baseVersion: String): String? {
      val parts = kotlinVersion.substringBefore('-').split('.')
      val major = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return baseVersion
      val minor = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return baseVersion
      // At or above the default line: the plain coordinate.
      if (major > MIN_IOS_RUNTIME_KOTLIN_MAJOR ||
        (major == MIN_IOS_RUNTIME_KOTLIN_MAJOR && minor >= MIN_IOS_RUNTIME_KOTLIN_MINOR)
      ) {
        return baseVersion
      }
      // Below it: only a line we publish for. Anything older stays inert rather than pointing at a coordinate that
      // does not exist.
      val qualifier = IOS_RUNTIME_QUALIFIED_KOTLIN_LINES["$major.$minor"] ?: return null
      return qualifyIosRuntimeVersion(baseVersion, qualifier)
    }

    /**
     * Inserts [qualifier] into [baseVersion], keeping `-SNAPSHOT` last so Maven still reads the result as a snapshot
     * (`2.0.0-SNAPSHOT` + `-kotlin2.3` gives `2.0.0-kotlin2.3-SNAPSHOT`). A release version just takes the suffix
     * (`2.0.0-beta05` gives `2.0.0-beta05-kotlin2.3`).
     */
    internal fun qualifyIosRuntimeVersion(baseVersion: String, qualifier: String): String =
      if (baseVersion.endsWith(SNAPSHOT_VERSION_SUFFIX)) {
        baseVersion.removeSuffix(SNAPSHOT_VERSION_SUFFIX) + qualifier + SNAPSHOT_VERSION_SUFFIX
      } else {
        baseVersion + qualifier
      }

    /** Maven's snapshot marker, which must stay the last component of a version to keep its meaning. */
    internal const val SNAPSHOT_VERSION_SUFFIX: String = "-SNAPSHOT"

    /**
     * Platform gate for the pre-Compose key-wrap pass ([ARTIFACT_ID_INTERPRETER_COMPILER_PRE]): `true` iff
     * [pluginClasspathDependencies] already contains the main `interpreter-compiler` plugin
     * ([ARTIFACT_ID_INTERPRETER_COMPILER]). KGP adds that artifact exactly when [isApplicable] is true (Android JVM and
     * JVM desktop `main`), so keying the pre-pass off it keeps the two together and never attaches the pre-pass to a
     * Kotlin/Native, JS or Wasm compilation, where its key-wrapped IR trips the K/N backend body lowering
     * (`NoSuchElementException: List is empty`) and hot reload does not use it.
     */
    internal fun dependenciesContainMainInterpreterPlugin(
      pluginClasspathDependencies: Iterable<org.gradle.api.artifacts.Dependency>,
    ): Boolean = pluginClasspathDependencies.any {
      it.group == ARTIFACT_GROUP_ID && it.name == ARTIFACT_ID_INTERPRETER_COMPILER
    }

    /**
     * Whether this module gets the Android `:interpreter-runtime` AAR auto-added. [isAndroidModule] matters because an
     * AAR is meaningless elsewhere: a pure `kotlin("jvm")` Compose Desktop module has a plain `implementation`
     * configuration and would otherwise get an AAR on a JVM classpath (or, with `debugOnly`, a misleading warning).
     * Every `com.android.application` / `com.android.library` module applies `com.android.base`, and AGP-KMP modules
     * are matched by their own plugin id.
     */
    internal fun shouldAddAndroidRuntime(
      needsRuntime: Boolean,
      isAndroidModule: Boolean,
      alreadyDeclared: Boolean,
    ): Boolean = needsRuntime && isAndroidModule && !alreadyDeclared

    /**
     * Whether this module gets the pure-JVM `:interpreter-runtime-core` auto-added: whenever [desktopEnabled], not only
     * in builds that instrument ([instrumentsDesktop]). A `main()` that calls `installInterpreterBaselineDesktop()` has
     * to compile in packaging builds and resolve in the IDE, whose sync requests no task. In a plain build the runtime
     * stays inert: no class dispatches into it, and its server needs the `hotswan-v2/classes.index` that only an
     * instrumented build packages.
     */
    internal fun shouldAddJvmRuntime(
      needsRuntime: Boolean,
      desktopEnabled: Boolean,
      alreadyDeclared: Boolean,
    ): Boolean = needsRuntime && desktopEnabled && !alreadyDeclared

    /**
     * Configurations to try, in order, when auto-adding `:interpreter-runtime-core`. KMP routes a `jvm()` target's
     * dependencies through `jvmMainImplementation` and a `jvm("desktop")` target's through `desktopMainImplementation`;
     * a non-KMP `kotlin("jvm")` module uses plain `implementation`. That one is appended only for the plain shape, so
     * an Android module (whose `implementation` must carry the AAR) can never match it.
     */
    internal fun jvmRuntimeConfigCandidates(isPlainKotlinJvm: Boolean): List<String> =
      if (isPlainKotlinJvm) {
        listOf("jvmMainImplementation", "desktopMainImplementation", "implementation")
      } else {
        listOf("jvmMainImplementation", "desktopMainImplementation")
      }

    /**
     * The unique per-compilation suffix for HotSwan's task ids (`extract<S>InterpClasses`,
     * `rewrite<S>SuspendLambdaShims`, `hotReload<S>`, ...).
     *
     * A KMP `jvm()` target's production compilation is also named `main`, like the AGP-KMP Android library's only
     * compilation, so a compilation-name-only suffix would collide within one module (`DuplicateTaskException`). The
     * JVM suffix is prefixed with the capitalized target name; Android suffixes stay plain, so every task id and the
     * wiring that references it by name (`wireClassTransform`, `hotReload<V>`, the verify gates) is unaffected.
     */
    internal fun compilationTaskSuffix(
      platformType: KotlinPlatformType,
      targetName: String,
      compilationName: String,
    ): String = buildString {
      if (platformType == KotlinPlatformType.jvm) {
        append(targetName.replaceFirstChar { it.uppercase() })
      }
      append(compilationName.replaceFirstChar { it.uppercase() })
    }

    /** Plugin id of Kotlin's Compose Compiler plugin (Kotlin 2.0+). */
    const val COMPOSE_PLUGIN_ID: String = "org.jetbrains.kotlin.plugin.compose"

    /**
     * Applied by both `com.android.application` and `com.android.library`: the single hook for "this is an AGP
     * project", so the [HotswanClassTransformTask] wiring works for app and library modules alike.
     */
    private const val ANDROID_BASE_PLUGIN_ID: String = "com.android.base"

    /**
     * The non-KMP Kotlin/JVM plugin. Distinguishes the single-module Compose Desktop shape (plain
     * `implementation`, no per-source-set configurations) from a KMP module, which applies
     * [KOTLIN_MULTIPLATFORM_PLUGIN_ID] instead and routes JVM dependencies through
     * `jvmMainImplementation`.
     */
    private const val KOTLIN_JVM_PLUGIN_ID: String = "org.jetbrains.kotlin.jvm"

    /**
     * The app-module AGP plugin, distinguished from [ANDROID_BASE_PLUGIN_ID] because [propagateToSubprojects] runs only
     * from the application-module path; library modules do not re-propagate.
     */
    private const val ANDROID_APPLICATION_PLUGIN_ID: String = "com.android.application"

    /** Classic Android library AGP plugin, one of the shapes [propagateToSubprojects] applies the plugin to. */
    private const val ANDROID_LIBRARY_PLUGIN_ID: String = "com.android.library"

    /**
     * AGP-KMP library plugin, the `androidLibrary { }` target shape of KMP shared modules. Recognized by
     * [propagateToSubprojects] alongside [ANDROID_LIBRARY_PLUGIN_ID].
     */
    private const val ANDROID_KMP_LIBRARY_PLUGIN_ID: String =
      "com.android.kotlin.multiplatform.library"

    /**
     * The Kotlin Multiplatform plugin id. The iOS legs hang off `plugins.withId(this)` so they run only for a KMP
     * consumer; those callbacks are the only place this plugin references Kotlin/Native DSL types, so a non-KMP
     * consumer never loads them.
     */
    private const val KOTLIN_MULTIPLATFORM_PLUGIN_ID: String =
      "org.jetbrains.kotlin.multiplatform"

    /** The Kotlin MP extension name (`kotlin { }`), cast to [KotlinTargetsContainer] to iterate targets. */
    private const val KOTLIN_DSL_EXTENSION_NAME: String = "kotlin"

    /** This plugin's own id, for the remedies the messages hand out. */
    private const val PLUGIN_ID_FOR_MESSAGES: String = "com.github.skydoves.compose.hotswan.compiler"

    /**
     * The settings plugin (`:interpreter-settings-gradle`), which applies this plugin to every Compose library when
     * [propagateToSubprojects] may not. It stores its version in the build's extra properties under this same id.
     */
    internal const val SETTINGS_PLUGIN_ID: String = "com.github.skydoves.compose.hotswan.settings"

    /**
     * Why the hand-off to the other modules did not happen under isolated projects, and the one line that restores it.
     */
    internal fun isolatedProjectsWithoutSettingsPluginWarning(applierPath: String, version: String): String =
      "hotswan: this build uses Gradle isolated projects, which forbids $applierPath from applying HotSwan to " +
        "your other modules, and this plugin sees no HotSwan settings plugin. Without one, only modules that apply " +
        "HotSwan themselves are instrumented, so a reload misses edits everywhere else. Add the HotSwan settings " +
        "plugin to settings.gradle.kts, or update it to this version if it is there (from Gradle 9.7 an older one " +
        "is hidden from this plugin): " +
        "`plugins { id(\"$SETTINGS_PLUGIN_ID\") version \"$version\" }`."

    /** Root-project extra-property key holding the path of the module that propagated this build. */
    private const val PROPAGATION_CLAIM_KEY: String = "com.skydoves.compose.hotswan.propagation.claimed"

    /** Extra-property key marking a module the propagation reached. See [propagateToSubprojects]. */
    private const val PROPAGATED_MARKER: String = "com.skydoves.compose.hotswan.propagated"

    /**
     * The module shapes [propagateToSubprojects] hands the plugin to, each named by the plugin that identifies it: the
     * two AGP library shapes, and a pure-KMP Compose library without AGP (an iOS-only or iOS + desktop feature or
     * design-system module). On a Compose Multiplatform iOS product the UI lives in exactly those modules, so without
     * the third entry propagation from the framework-owning module ([ownsIosFrameworkBinary]) would reach none of them,
     * and [warnIosEntryModuleWithoutPropagation] could not warn because they never get the plugin.
     */
    private val PROPAGATION_SHAPE_PLUGIN_IDS: List<String> = listOf(
      ANDROID_LIBRARY_PLUGIN_ID,
      ANDROID_KMP_LIBRARY_PLUGIN_ID,
      KOTLIN_MULTIPLATFORM_PLUGIN_ID,
    )

    /**
     * Registers [propagateToSubprojects]'s decision for one subproject: run [applyToTarget] iff [sub] is a Compose
     * library of a propagated shape. The Compose gate is load-bearing: a module without Compose would still get the
     * main compiler plugin through [isApplicable] while [apply] skips its runtime, so its rewritten bodies would call an
     * `Interpreter.dispatch` its classpath lacks. `withPlugin` replays past events, so the gate is order-independent.
     * The KMP shape is admitted only without AGP, so a sibling `com.android.application` module is never instrumented
     * by another module's propagation.
     */
    internal fun registerPropagationTarget(sub: Project, applyToTarget: () -> Unit) {
      PROPAGATION_SHAPE_PLUGIN_IDS.forEach { shapePluginId ->
        sub.pluginManager.withPlugin(shapePluginId) {
          sub.pluginManager.withPlugin(COMPOSE_PLUGIN_ID) {
            if (propagationAdmitsShape(shapePluginId, hasAndroidPlugin(sub))) applyToTarget()
          }
        }
      }
    }

    /**
     * Pure half of [registerPropagationTarget]: may a Compose module that reached [shapePluginId]'s callback be handed
     * the plugin?
     *
     * @param hasAndroidPlugin whether any AGP plugin is on the module ([hasAndroidPlugin]).
     */
    internal fun propagationAdmitsShape(shapePluginId: String, hasAndroidPlugin: Boolean): Boolean =
      shapePluginId != KOTLIN_MULTIPLATFORM_PLUGIN_ID || !hasAndroidPlugin

    /**
     * Whether any AGP plugin is applied to [sub]. `com.android.base` covers `com.android.application` and
     * `com.android.library`; `com.android.kotlin.multiplatform.library` applies neither and is named explicitly.
     *
     * Read when the Compose callback fires, inside the module's own `plugins { }` block, so an AGP plugin declared
     * after Compose is not yet visible. For a library that is harmless (the AGP entry would apply the same plugin a
     * moment later). The one shape it can misjudge is an application module that applies Compose before AGP.
     */
    private fun hasAndroidPlugin(sub: Project): Boolean =
      sub.pluginManager.hasPlugin(ANDROID_BASE_PLUGIN_ID) ||
        sub.pluginManager.hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID)

    /**
     * The iOS equivalent of `com.android.application`: does this module declare the framework Xcode embeds? A framework
     * binary on an iOS target is what `embedAndSignAppleFrameworkForXcode` runs against, and a library module never
     * declares one (it is compiled into someone else's framework).
     *
     * The DSL rather than a task name: the Swift Export task may not be registered yet when a plugin's `afterEvaluate`
     * runs (so an app module would read as a library), and a library module can register `embedSwiftExportForXcode`
     * and `integrateEmbedAndSign` too (so a library would read as an app). The binary declaration lives in the
     * consumer's `kotlin { }` block and is final at `afterEvaluate`.
     *
     * Returns `false` for a Swift-Export-only module, which has no framework for the full or delta legs to link; it
     * gets a named warning instead ([warnIosEntryModuleWithoutPropagation]).
     */
    internal fun ownsIosFrameworkBinary(project: Project): Boolean {
      val targets = (project.extensions.findByName(KOTLIN_DSL_EXTENSION_NAME) as? KotlinTargetsContainer)
        ?.targets ?: return false
      return targets.any { target ->
        target is KotlinNativeTarget &&
          target.name.lowercase().startsWith(IOS_TARGET_NAME_PREFIX) &&
          target.binaries.any { it is Framework }
      }
    }

    /**
     * Recognises a build script that asks for HotSwan on its own, for [configureOnDemandBlindSpotWarning]: the plugin id
     * or a version-catalog alias whose accessor contains `hotswan` (`alias(libs.plugins.hotswan.compiler)`, ...).
     *
     * A text probe because Gradle records no applier identity: `hasPlugin(<id>)` is also `true` for a module that got
     * the plugin from [propagateToSubprojects]' `apply(Class)`, and propagation fires mid-`plugins { }`, so ordering
     * cannot tell either. Any mention keeps the warning off: a false quiet is plain silence, a false alarm would be a
     * warning its own remedy cannot clear.
     */
    private val HOTSWAN_PLUGIN_ALIAS_REGEX: Regex =
      Regex("""alias\s*\(\s*libs\.plugins\.[A-Za-z0-9_.]*hotswan""", RegexOption.IGNORE_CASE)

    /**
     * Per-module half of the blind-spot check: is this propagation-reached module one a targeted invocation would
     * silently lose? Only Kotlin Multiplatform modules qualify (see [hiddenByConfigureOnDemand] for why a plain
     * `com.android.library` would only be noise).
     *
     * @param buildScriptText the module's own build script, or `null` if absent or unreadable.
     */
    internal fun isHiddenByConfigureOnDemand(
      isMultiplatform: Boolean,
      buildScriptText: String?,
    ): Boolean =
      isMultiplatform && !(buildScriptText != null && buildScriptRequestsHotSwan(buildScriptText))

    /**
     * Pure half of the [HOTSWAN_PLUGIN_ALIAS_REGEX] probe: does this build-script text request HotSwan for its own
     * module? Line comments are ignored so a commented-out alias does not silence a real blind spot.
     */
    internal fun buildScriptRequestsHotSwan(scriptText: String): Boolean =
      scriptText.lineSequence()
        .map { line -> line.substringBefore("//") }
        .any { line ->
          line.contains(COMPILER_PLUGIN_ID) || HOTSWAN_PLUGIN_ALIAS_REGEX.containsMatchIn(line)
        }

    /**
     * The warning for Android modules propagation had to leave out.
     *
     * Gradle configures projects by depth, then path, so a Compose library such as `:analytics` (or `:feature-a`
     * beside `:apps:androidApp`) is configured before the module that propagates. Its AGP has then run its variant
     * callbacks, and HotSwan's wiring can no longer be registered; applying the plugin anyway failed the whole sync
     * with "It is too late to add actions as the callbacks already executed" (#24, #29). The module is
     * skipped instead, and either remedy applies the plugin while it is still being configured.
     *
     * @param lateModules the skipped modules (path and AGP's reason), sorted; empty means silence.
     * @return the warning text, or `null` when there is nothing to say.
     */
    internal fun lateAndroidTargetsWarning(applierPath: String, lateModules: List<String>): String? {
      if (lateModules.isEmpty()) return null
      return buildString {
        append("[HotSwan v2] Hot reload is OFF in this build for ")
        append(lateModules.size)
        append(" module(s): ")
        append(lateModules.joinToString(", "))
        append("\n  This build configured them before ")
        append(applierPath)
        append(", the module HotSwan is applied to, and Android no longer accepts\n")
        append("  HotSwan's wiring once a module is configured. Your build is unaffected; edits in these modules\n")
        append("  need a rebuild instead of a hot reload. (Which modules come first depends on the build: with\n")
        append("  `org.gradle.configureondemand=true` a build of ")
        append(applierPath)
        append(" itself may configure them later and include them.)\n")
        append("  FIX: one block in the ROOT build.gradle.kts, which applies HotSwan to each Compose module as\n")
        append("  it is configured:\n")
        append("      subprojects {\n")
        append("          plugins.withId(\"")
        append(COMPOSE_PLUGIN_ID)
        append("\") {\n              apply(plugin = \"")
        append(COMPILER_PLUGIN_ID)
        append("\")\n          }\n      }\n")
        append("  (the root `plugins { }` block must carry the plugin itself, e.g. `id(\"")
        append(COMPILER_PLUGIN_ID)
        append("\")\n  version \"<version>\" apply false`.)\n")
        append("  PER-MODULE ALTERNATIVE: declare `id(\"")
        append(COMPILER_PLUGIN_ID)
        append("\")` in each listed module's own `plugins { }` block.")
      }
    }

    /**
     * The configure-on-demand blind-spot warning.
     *
     * With `org.gradle.configureondemand=true` and HotSwan applied to the app module only, a build that targets a
     * propagated module directly (for example Xcode's `:shared:assemble<Name>XCFramework`) never configures the app
     * module, so propagation never runs and the module silently gets no instrumentation and no `hotswan*` tasks.
     * Android is unaffected because its client invokes `:app:hotReload<V>` on the applier itself.
     *
     * The warning can only be raised from a build that configures the applier (an app build, an IDE sync); in the
     * failing build HotSwan runs no code at all. Both remedies clear it: a root
     * `subprojects { plugins.withId(compose) { apply(hotswan) } }` block, or a per-module plugin declaration
     * ([buildScriptRequestsHotSwan]). It is a configuration-time message, so `--quiet` and configuration-cache reuse
     * hide it; it reappears on every reconfiguration.
     *
     * @param configureOnDemand `gradle.startParameter.isConfigureOnDemand`, which covers both the `gradle.properties`
     *   line and the `--configure-on-demand` flag.
     * @param applierPath the module HotSwan is actually applied to (`:app-android`).
     * @param hiddenModules propagation-reached KMP modules that do not request HotSwan themselves, sorted; empty means
     *   silence.
     * @return the warning text, or `null` when there is nothing to say.
     */
    internal fun configureOnDemandBlindSpotWarning(
      configureOnDemand: Boolean,
      applierPath: String,
      hiddenModules: List<String>,
    ): String? {
      if (!configureOnDemand || hiddenModules.isEmpty()) return null
      val first = hiddenModules.first()
      return buildString {
        append("[HotSwan v2] `org.gradle.configureondemand=true` DISABLES HotSwan for ")
        append(hiddenModules.size)
        append(" module(s):\n      ")
        append(hiddenModules.joinToString(", "))
        append("\n  They have HotSwan here only because this build configured ")
        append(applierPath)
        append(" — the module the plugin\n  is applied to — and it propagated. A build that TARGETS one ")
        append("of them never configures\n  ")
        append(applierPath)
        append(", so HotSwan is not applied there at all: no instrumentation in the\n")
        append("  compiled output and no `hotswan*` tasks. Xcode's Kotlin build phase\n")
        append("  (`$first:$XCODE_EMBED_AND_SIGN_TASK_NAME`, `$first:assemble<Name>XCFramework`)\n")
        append("  and the IDE's iOS prewarm are exactly that shape — they succeed, and hot reload is\n")
        append("  silently absent.\n")
        append("  FIX — one block in the ROOT build.gradle.kts. It covers every Compose module, and a\n")
        append("  targeted build still configures only the modules it needs:\n")
        append("      subprojects {\n")
        append("          plugins.withId(\"")
        append(COMPOSE_PLUGIN_ID)
        append("\") {\n              apply(plugin = \"")
        append(COMPILER_PLUGIN_ID)
        append("\")\n          }\n      }\n")
        append("  (the root `plugins { }` block must carry the plugin itself, e.g. `id(\"")
        append(COMPILER_PLUGIN_ID)
        append("\")\n  version \"<version>\" apply false`.)\n")
        append("  PER-MODULE ALTERNATIVE: declare `id(\"")
        append(COMPILER_PLUGIN_ID)
        append("\")` in each listed\n  module's own `plugins { }` block.")
        append("\n")
        append("  Either fix clears this warning, and neither disturbs the app-side propagation.\n")
        append("  (`org.gradle.configureondemand=false` also works, but hands back the configuration ")
        append("time\n  you chose to save.)\n")
        append("  Reported from ")
        append(applierPath)
        append("'s configuration because that is the only build that can see it:\n")
        append("  in the targeted build HotSwan runs no code at all, so it cannot report on itself.")
      }
    }

    /**
     * Prefix of KGP's per-compilation compiler-plugin classpath configuration
     * (`kotlinCompilerPluginClasspath<Target><Compilation>`, e.g.
     * `kotlinCompilerPluginClasspathIosSimulatorArm64Main`). [registerIosRememberPromotePass] matches
     * on this to attach the pre-plugin to exactly the iOS-sim `main` compile.
     */
    private const val KOTLIN_COMPILER_PLUGIN_CLASSPATH_PREFIX: String = "kotlinCompilerPluginClasspath"

    /**
     * The `namePrefix` of the dynamic reload framework binary
     * (`framework("hotswanReload") { … }`). Yields the DEBUG binary + its link task
     * `linkHotswanReloadDebugFramework<Target>`, whose output dir defaults to
     * `bin/<target>/hotswanReloadDebugFramework/` and is then narrowed, per reload, to
     * `bin/<target>/hotswanReloadDebugFramework/<baseName>/` (see [registerIosReloadForTarget]).
     * Must match the IDE plugin's expectation (`HotReloadService`) exactly.
     */
    private const val IOS_FRAMEWORK_NAME_PREFIX: String = "hotswanReload"

    /** `binaryOption("bundleId", …)` stamped into the reload framework's Info.plist. */
    private const val IOS_RELOAD_FRAMEWORK_BUNDLE_ID: String = "com.skydoves.hotswan.reload"

    /** `-PhotswanIosBaseName`: the per-reload, all-lowercase framework base name. Gates the whole leg. */
    private const val PROP_IOS_BASE_NAME: String = "hotswanIosBaseName"

    /**
     * `-PhotswanIosReuseFastCompile`: set by the IDE on the phase-2 full leg only, never by a user. It says a fast leg
     * already compiled this module in this save, which makes it correct to hand the full leg the same compiler
     * arguments, so Gradle's up-to-date check reuses the fast leg's klib instead of recompiling identical sources.
     */
    private const val PROP_IOS_REUSE_FAST_COMPILE: String = "hotswanIosReuseFastCompile"

    /**
     * KGP's single Xcode entry point, the task the consumer's `Compile Kotlin` build phase runs
     * (`./gradlew :app:shared:embedAndSignAppleFrameworkForXcode`). It has no target or build-type suffix because it
     * reads both from Xcode's environment, which is why the dynamic-cache packaging step hangs off it and then decides
     * whether this destination is one it applies to.
     */
    internal const val XCODE_EMBED_AND_SIGN_TASK_NAME: String = "embedAndSignAppleFrameworkForXcode"

    /** [HotSwanIosXcodeBuildCaptureTask], a finalizer of [XCODE_EMBED_AND_SIGN_TASK_NAME]. */
    internal const val IOS_XCODE_BUILD_CAPTURE_TASK_NAME: String = "hotswanIosKeepXcodeBuildManifests"

    /**
     * The Xcode variables the packaging step needs to find the `.app` and to know whether the simulator dynamic-cache
     * topology applies. Xcode exports them to every build phase and they are absent elsewhere, which is how the step
     * tells a run from Xcode from a manual one.
     */
    internal val XCODE_BUNDLE_ENVIRONMENT: List<String> =
      listOf("BUILT_PRODUCTS_DIR", "TARGET_BUILD_DIR", "WRAPPER_NAME", "PLATFORM_NAME", "SDK_NAME", "CONFIGURATION")

    /**
     * The constant `baseName` (buildId) the link-free fast task ([registerIosFastReloadLeg]) stamps into its op-stream
     * push. The device receiver ignores the buildId and the fast task links no framework, so a constant keeps the
     * configuration cache reusable. Lowercase like the full leg's `-PhotswanIosBaseName`.
     */
    private const val IOS_FAST_RELOAD_BUILD_ID: String = "hotswanfast"

    /** `-PhotswanIosUdid`: the booted simulator UDID the framework is delivered to. */
    private const val PROP_IOS_UDID: String = "hotswanIosUdid"

    /**
     * The descriptive name for [HotSwanIosDeviceReloadTask]. It is also registered under the simulator's
     * `hotswanReload<Target>Fast` shape, where a developer who pressed Run looks, but a task whose payload is a
     * measurement must also be reachable by a name that says so.
     */
    internal const val IOS_DEVICE_PROBE_TASK_NAME: String = "hotswanIosDeviceProbe"

    /** `-PhotswanIosBundleId`: the installed app bundle id whose container receives the framework. */
    private const val PROP_IOS_BUNDLE_ID: String = "hotswanIosBundleId"

    /** `hotswan.iosBundleId`: Gradle-property fallback for the app bundle id (manual CLI). */
    private const val PROP_IOS_BUNDLE_ID_DOTTED: String = "hotswan.iosBundleId"

    /** `-PhotswanIosFrameworkSearch`: extra `-F` framework search dirs, colon-separated. */
    private const val PROP_IOS_FRAMEWORK_SEARCH: String = "hotswanIosFrameworkSearch"

    /**
     * `-PhotswanIosDynamicCache`: the dynamic-cache topology gate ([registerIosDynamicCacheLeg], see
     * [iosDynamicCacheGateOpen]). Dot-free so Xcode's Gradle-invoking build phase can pass it as
     * `ORG_GRADLE_PROJECT_hotswanIosDynamicCache`.
     */
    internal const val PROP_IOS_DYNAMIC_CACHE: String = "hotswanIosDynamicCache"

    /** `-PhotswanIosAppBundle`: the built `<App>.app` the cache closure is packaged into. */
    internal const val PROP_IOS_APP_BUNDLE: String = "hotswanIosAppBundle"

    /**
     * `-PhotswanIosDeltaDecls=<fqName>(<paramTypeFqNames>)[;...]`: the declarations a reload delta carries, in install
     * order.
     *
     * One property, read twice on purpose: the app module's compile must receive it (as the `deltaInstallDecls` plugin
     * option) for the compiler to generate the `hotswanInstallDeltaV1()` entry into the klib, and the delta task then
     * caches that entry file. Deriving them separately could build a delta from a klib that carries no entry, which
     * succeeds and produces an image the device refuses. The delta is a per-file cache of the generated entry, never
     * of the edited source; see [IosDeltaEntry].
     */
    internal const val PROP_IOS_DELTA_DECLS: String = "hotswanIosDeltaDecls"

    /** See [deltaLiteralOverlayDropOf]. */
    internal const val PROP_IOS_DELTA_LITERAL_OVERLAY_DROP: String = "hotswanIosDeltaLiteralOverlayDrop"

    /** `-Xbackend-threads` for every dynamic-cache `konanc` invocation. */
    private const val IOS_DYNAMIC_CACHE_BACKEND_THREADS: Int = 8

    /**
     * Part of KGP's Xcode integration task names: `assemble<BuildType>AppleFrameworkForXcode<Target>` (the `cp` into
     * `BUILT_PRODUCTS_DIR`) and `embedAndSignAppleFrameworkForXcode` (the signing). The `assemble` half must wait for
     * the dynamic link, or it races a link that starts by deleting the framework directory
     * (`cp: .../shared.framework: No such file or directory`).
     *
     * The marker alone is not the predicate: it matches every target and build type, so device and release Xcode
     * builds would wait on the simulator dynamic cache. [xcodeFrameworkTaskWaitsForDynamicFramework] is the predicate;
     * this is only its first clause.
     */
    private const val XCODE_FRAMEWORK_TASK_MARKER: String = "AppleFrameworkForXcode"

    /**
     * Part of KGP's `.xcframework` delivery task names: `assemble<Name><BuildType>XCFramework` and its per-Apple-target
     * feeders `assemble<BuildType><AppleTarget>FatFrameworkFor<Name>XCFramework`, none of which carries
     * [XCODE_FRAMEWORK_TASK_MARKER]. A project whose Xcode phase runs `:<module>:assemble<Name>DebugXCFramework` and
     * consumes the result as a SwiftPM `binaryTarget` matches neither hook the dynamic-cache topology attaches to
     * ([xcodeFrameworkTaskWaitsForDynamicFramework], [XCODE_EMBED_AND_SIGN_TASK_NAME]).
     *
     * Only used to recognise and report that shape ([iosXcFrameworkDeliveryBlindSpotWarning]), never to attach a
     * `dependsOn`; that function explains why wiring the framework half alone would be harmful.
     */
    private const val XCFRAMEWORK_DELIVERY_TASK_MARKER: String = "XCFramework"

    /**
     * CocoaPods delivery: `kotlin("native.cocoapods")`'s `syncFramework`, the task Xcode's `Pods-*` script phase runs to
     * place the framework. Reported by the same warning because the consequence is identical: the dynamic-cache
     * topology is not in that graph, the app ships the ordinary static framework, and every reload takes the full
     * relink.
     */
    private const val COCOAPODS_DELIVERY_TASK_MARKER: String = "syncFramework"

    /** Every delivery shape HotSwan can recognise but cannot wire, in reporting order. */
    internal val IOS_UNWIRABLE_DELIVERY_MARKERS: List<String> =
      listOf(XCFRAMEWORK_DELIVERY_TASK_MARKER, COCOAPODS_DELIVERY_TASK_MARKER)

    /**
     * Reports, by name, a delivery shape the dynamic-cache topology cannot be wired into (an `.xcframework` / SwiftPM
     * `binaryTarget`, or CocoaPods). Returns the warning only when not [alreadyReported]
     * ([IOS_DELIVERY_BLIND_SPOT_REPORTED_KEY]), the ready graph contains a task of this project carrying one of
     * [IOS_UNWIRABLE_DELIVERY_MARKERS], and [packageTaskPath] ([HotSwanIosDynamicCachePackageTask], the only step that
     * puts the cache closure inside the `.app`) is not in the graph. Through KGP's Xcode integration the packaging task
     * is a finalizer of `embedAndSignAppleFrameworkForXcode`, so the supported chain never triggers this.
     *
     * A warning rather than a repair: wiring only the framework half through an `.xcframework` would ship a dynamic
     * framework whose `@rpath` cache dylibs nothing copies, so the app would fail to launch instead of merely not
     * hot-reloading, and the packaging half has no host because the framework enters the bundle after the single
     * pre-build Gradle invocation has exited. It never fails a build or changes what is compiled.
     *
     * @param scheduledTaskPaths `TaskExecutionGraph.allTasks` paths, exactly as Gradle reports them.
     * @param projectPath the framework module's path, so another module's delivery tasks do not speak for this one.
     */
    internal fun iosXcFrameworkDeliveryBlindSpotWarning(
      scheduledTaskPaths: Set<String>,
      projectPath: String,
      targetName: String,
      frameworkTaskPath: String,
      packageTaskPath: String,
      alreadyReported: Boolean,
    ): String? {
      if (alreadyReported) return null
      if (packageTaskPath in scheduledTaskPaths) return null
      val deliveries = scheduledTaskPaths
        .filter { path ->
          path.substringBeforeLast(':').ifEmpty { ":" } == projectPath &&
            path.substringAfterLast(':').let { name ->
              IOS_UNWIRABLE_DELIVERY_MARKERS.any { marker -> name.contains(marker) }
            }
        }
        .sorted()
      if (deliveries.isEmpty()) return null
      return buildString {
        append("[HotSwan v2] `$PROP_IOS_DYNAMIC_CACHE=true`, but this build delivers ")
        append(projectPath)
        append("'s iOS framework through a shape the reload topology cannot be wired into, and the ")
        append("dynamic-cache\n  topology is NOT in that graph:\n      ")
        append(deliveries.joinToString(", "))
        append("\n  Missing from it: ")
        append(packageTaskPath)
        append(" — the only step that\n  copies the cache closure into the .app — and ")
        append(frameworkTaskPath)
        append(",\n  which links the '")
        append(targetName)
        append("' framework dynamically. HotSwan hooks KGP's Xcode integration\n  (`")
        append(XCODE_EMBED_AND_SIGN_TASK_NAME)
        append("` and `assemble<BuildType>$XCODE_FRAMEWORK_TASK_MARKER<Target>`),\n")
        append("  and no ")
        append(XCFRAMEWORK_DELIVERY_TASK_MARKER)
        append(" task is either of those. CONSEQUENCE: the app is built and runs exactly as\n")
        append("  without the flag — it ships the ordinary STATIC framework — and every iOS reload falls\n")
        append("  back to the full relink leg. Nothing is broken; the tier is simply unreachable here.\n")
        append("  WHY IT CANNOT BE WIRED FROM GRADLE ON THIS SHAPE: the closure has to land after the\n")
        append("  framework is inside the .app and before Xcode seals it. With Embed & Sign that moment\n")
        append("  is INSIDE the Gradle invocation, which is why the packaging step can finalise it. With\n")
        append("  an .xcframework consumed as a SwiftPM binaryTarget there is no Embed & Sign phase at\n")
        append("  all: the framework enters the bundle from Xcode's own xcframework processing, after\n")
        append("  the single pre-build Gradle invocation has exited, and no Gradle task can be scheduled\n")
        append("  in that window.\n")
        append("  FIX: give the Xcode target KGP's Embed & Sign integration — a Run Script phase calling\n")
        append("  `./gradlew ")
        append(projectPath)
        append(':')
        append(XCODE_EMBED_AND_SIGN_TASK_NAME)
        append("` plus the framework in\n  \"Embed & Sign\" — which is the delivery shape the tier is ")
        append("built for. Otherwise drop\n  `")
        append(PROP_IOS_DYNAMIC_CACHE)
        append("` from gradle.properties: on this shape it only registers tasks nothing runs.\n")
        append("  Reported once per project, at configuration time (a reused configuration-cache entry ")
        append("does\n  not reprint it), and only for a delivery HotSwan can recognise. Recognised today: ")
        append(IOS_UNWIRABLE_DELIVERY_MARKERS.joinToString(", "))
        append(".\n  A HAND-ROLLED copy of the framework — a Run Script phase doing its own `cp` — is still ")
        append("not\n  detected and stays silent, because it leaves no task in the graph to recognise. That ")
        append("is a\n  stated limit, not coverage.")
      }
    }

    /**
     * `extraProperties` marker for the once-per-project dedup of [iosXcFrameworkDeliveryBlindSpotWarning], in the same
     * classloader-neutral store as [RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY], so a plugin loaded by two classloaders
     * still warns at most once per project.
     */
    internal const val IOS_DELIVERY_BLIND_SPOT_REPORTED_KEY: String =
      "com.skydoves.compose.hotswan.compiler.iosDeliveryBlindSpotReported"

    /**
     * `hotswan.iosReloadFastLink`: opt-out for [IOS_RELOAD_FAST_LINK_LINKER_OPTS] on the `hotswanReload` framework
     * link. Default on; only an explicit `false` disables it.
     */
    internal const val PROP_IOS_RELOAD_FAST_LINK: String = "hotswan.iosReloadFastLink"

    /**
     * Fast-link ld flags for the per-reload throwaway `hotswanReload` framework only, never an app-shipping binary.
     *
     *  - `-S`: emit no debug-map stabs into the linked dylib. konanc always runs dsymutil after a `debug` link (no
     *    public switch), which would otherwise re-read the large temporary `.framework.o` and write a large `.dSYM` per
     *    reload; with no debug map dsymutil is a near no-op ("warning: no debug symbols in executable" is expected).
     *    Kotlin/Native uses the same flag for non-debug links (`linkerNoDebugFlags` in konan.properties). Compilation
     *    keeps `-g` (the Kotlin/Native dependency caches are keyed on it), and `-S` keeps the nlist symbol table, so
     *    `dladdr`-based symbolication of Kotlin stack traces still shows function names. Only lldb source-level
     *    debugging inside a reloaded framework degrades.
     *  - `-no_deduplicate`: skip ld64's dedup pass. Xcode passes it for Debug builds through the clang driver, but
     *    Kotlin/Native invokes `ld` directly.
     *  - `-random_uuid`: skip content-hashing the output for `LC_UUID`. `dlopen` never validates the UUID; it only
     *    pairs the binary with a dSYM or debugger, both meaningless for a throwaway image.
     */
    internal val IOS_RELOAD_FAST_LINK_LINKER_OPTS: List<String> =
      listOf("-S", "-no_deduplicate", "-random_uuid")

    /**
     * Whether the reload framework's link gets [IOS_RELOAD_FAST_LINK_LINKER_OPTS]. Default on; only an explicit
     * `-Photswan.iosReloadFastLink=false` (case and whitespace insensitive) opts out.
     */
    internal fun iosReloadFastLinkEnabled(project: Project): Boolean =
      iosReloadFastLinkEnabled(project.providers.gradleProperty(PROP_IOS_RELOAD_FAST_LINK).orNull)

    /** Pure resolution over the raw property value (`null` when absent). */
    internal fun iosReloadFastLinkEnabled(rawProperty: String?): Boolean =
      rawProperty?.trim()?.equals("false", ignoreCase = true) != true

    /**
     * Must match `INTERPRETER_COMPILER_PLUGIN_ID` in `:interpreter-compiler`. Consumers apply the Gradle plugin under the
     * same id.
     */
    internal const val COMPILER_PLUGIN_ID: String =
      "com.github.skydoves.compose.hotswan.compiler"

    /**
     * Plugin id the pre-Compose IR pass registers under; the `-Xcompiler-plugin-order` edges reference it. Must match
     * `INTERPRETER_PRE_COMPILER_PLUGIN_ID` in `:interpreter-compiler-pre`.
     */
    internal const val PRE_COMPILER_PLUGIN_ID: String =
      "com.github.skydoves.compose.hotswan.compiler.pre"

    /**
     * The plugin id Compose's compiler plugin registers under internally (its `ComposeCommandLineProcessor.pluginId`),
     * as opposed to the Gradle plugin id [COMPOSE_PLUGIN_ID]. `-Xcompiler-plugin-order` keys off the internal id.
     */
    private const val COMPOSE_COMPILER_PLUGIN_INTERNAL_ID: String =
      "androidx.compose.compiler.plugins.kotlin"

    private const val ARTIFACT_GROUP_ID: String =
      "com.github.skydoves.compose.hotswan"
    private const val ARTIFACT_ID_INTERPRETER_COMPILER: String =
      "interpreter-compiler"

    /** Maven artifact id of the pre-Compose plugin (auto-added to the compiler plugin classpath). */
    private const val ARTIFACT_ID_INTERPRETER_COMPILER_PRE: String =
      "interpreter-compiler-pre"

    /** The runtime artifact auto-added to consumers (holds `Interpreter.dispatch`). */
    private const val ARTIFACT_ID_INTERPRETER_RUNTIME: String =
      "interpreter-runtime"

    /**
     * The platform-neutral interpreter core, auto-added to a KMP `jvm()` (Compose Desktop) compilation, where the
     * Android AAR [ARTIFACT_ID_INTERPRETER_RUNTIME] cannot apply, so `Interpreter.dispatch` resolves on the JVM. On
     * Android it arrives transitively through the AAR's POM.
     */
    private const val ARTIFACT_ID_INTERPRETER_RUNTIME_CORE: String =
      "interpreter-runtime-core"

    /**
     * The iOS reload container library (Compose Multiplatform, Kotlin/Native), auto-added to a KMP module's iOS targets
     * so the root-wrap pass's callee-swap target (`HotSwanReloadableRoot` / `hotSwanComposeUIViewController`) and the
     * savers the promote pass emits resolve without a manual dependency. Published as a separate build.
     */
    private const val ARTIFACT_ID_INTERPRETER_RUNTIME_IOS: String =
      "interpreter-runtime-ios"

    /**
     * Pure scoping decision for the minSdk auto-floor: does a variant with build type [buildTypeName] and debuggable flag
     * [isDebuggable] receive the floor?
     *
     * @param buildTypeName the variant's build type, or `null` for an AGP-KMP Android library variant (no build types),
     *   floored exactly when it is instrumented in this build ([agnosticLibraryInstrumented]), because that one variant
     *   is what every consumer variant gets, release included.
     * @param isDebuggable the build type's `debuggable` flag when known (application modules expose it), or `null` when
     *   unknown (library build types have none). When known it decides (floors `debug` and any custom debuggable type,
     *   excludes `release`); when unknown, every build type except `release` is floored.
     */
    internal fun shouldFloorMinSdk(
      buildTypeName: String?,
      isDebuggable: Boolean?,
      agnosticLibraryInstrumented: Boolean,
    ): Boolean =
      when {
        buildTypeName == null -> agnosticLibraryInstrumented
        isDebuggable != null -> isDebuggable
        else -> buildTypeName != "release"
      }

    /**
     * The published version, generated from the root `gradle.properties` `VERSION_NAME` at build time (see
     * `generateBuildConfig` in `interpreter-compiler-gradle/build.gradle.kts`), so the compiler plugin and runtime
     * coordinates this plugin requests always match the version it was published at.
     */
    private val VERSION: String = HotswanBuildConfig.VERSION

    /**
     * SubpluginOption key for the [InterpreterExtension.dispatchRewriteEnabled] kill switch. Must match the `optionName`
     * in [InterpreterCommandLineProcessor][com.skydoves.compose.hotswan.interpreter.compiler.InterpreterCommandLineProcessor]
     * exactly: kotlinc keys plugin options by string.
     */
    internal const val OPTION_DISPATCH_REWRITE_ENABLED: String = "dispatchRewriteEnabled"

    /**
     * SubpluginOption key for the PerClassRouter exclude patterns. Must match `OPTION_EXCLUDE_PATTERNS` in
     * [InterpreterCommandLineProcessor][com.skydoves.compose.hotswan.interpreter.compiler.InterpreterCommandLineProcessor]
     * exactly. The value uses the list-option wire encoding ([IosDeltaEntry.encodeOptionValue]).
     */
    internal const val OPTION_EXCLUDE_PATTERNS: String = "excludePatterns"

    /**
     * SubpluginOption key for the literal-patch fast path. Must match `OPTION_LITERAL_PATCHING` in
     * `InterpreterCommandLineProcessor` exactly.
     */
    internal const val OPTION_LITERAL_PATCHING: String = "literalPatching"

    /** Must match `OPTION_LITERAL_KEYS_SCOPE` in `InterpreterCommandLineProcessor` exactly. */
    internal const val OPTION_LITERAL_KEYS_SCOPE: String = "literalKeysScope"

    /** Kill switch: `false` keeps the literal keys in the shared directory only. */
    internal const val PROP_LITERAL_KEYS_SCOPED: String = "hotswanLiteralKeysScoped"

    /** `generated/hotswan-v2/literal-keys`, under the module's build directory. */
    internal const val LITERAL_KEYS_RELATIVE_DIR: String = "generated/hotswan-v2/literal-keys"

    internal fun literalKeysScopedOf(project: Project): Boolean =
      project.providers.gradleProperty(PROP_LITERAL_KEYS_SCOPED).orNull?.trim()?.equals("false", ignoreCase = true) != true

    /** The output [declareLiteralKeysScope] gives a compile: a directory of its own under the shared one. */
    internal fun literalKeysScopeOutput(scope: String): Pair<String, String> =
      "hotswanLiteralKeysScope" to "$LITERAL_KEYS_RELATIVE_DIR/$scope"

    /**
     * SubpluginOption key for the reload delta's file-local promotion. Must match `OPTION_PROMOTE_FILE_LOCAL_REFS` in
     * `InterpreterCommandLineProcessor` exactly; a mismatch is a `wrong plugin option` failure on the app module's own
     * compile, not a silent no-op.
     */
    internal const val OPTION_PROMOTE_FILE_LOCAL_REFS: String = "promoteFileLocalRefs"

    /** Must match `OPTION_MEMO_EVERY_CAPTURE` in `InterpreterCommandLineProcessor`. */
    internal const val OPTION_MEMO_EVERY_CAPTURE: String = "memoEveryCapture"

    /** Must match `InterpreterCommandLineProcessor.OPTION_DELTA_LITERAL_OVERLAY_DROP`. */
    internal const val OPTION_DELTA_LITERAL_OVERLAY_DROP: String = "deltaLiteralOverlayDrop"

    /**
     * SubpluginOption key for the `object` instrumentation gate. Must match `OPTION_INSTRUMENT_OBJECTS` in
     * `InterpreterCommandLineProcessor` exactly.
     */
    internal const val OPTION_INSTRUMENT_OBJECTS: String = "instrumentObjects"

    /**
     * SubpluginOption key for compiled bodies behind the stubs. Must match `OPTION_KEEP_COMPILED_BODIES` in
     * `InterpreterCommandLineProcessor` exactly.
     */
    internal const val OPTION_KEEP_COMPILED_BODIES: String = "keepCompiledBodies"

    /**
     * SubpluginOption key for the Kotlin/Native funKey-prologue injection. Must match `OPTION_INJECT_M0_PROLOGUE` in
     * `InterpreterCommandLineProcessor` exactly.
     */
    internal const val OPTION_INJECT_M0_PROLOGUE: String = "injectM0Prologue"

    /**
     * SubpluginOption key for the reloadable-adapter injection. Must match `OPTION_INJECT_RELOAD_ADAPTER` in
     * `InterpreterCommandLineProcessor` exactly.
     */
    internal const val OPTION_INJECT_RELOAD_ADAPTER: String = "injectReloadAdapter"

    /**
     * SubpluginOption key for blanket targeting (adapter for every eligible @Composable). Must match
     * `OPTION_RELOAD_ADAPTER_BLANKET` in `InterpreterCommandLineProcessor` exactly.
     */
    internal const val OPTION_RELOAD_ADAPTER_BLANKET: String = "reloadAdapterBlanket"

    /**
     * CLI option key for the cross-module exit-registry aggregation (a `;`-separated name list, see
     * [crossModuleExitRegistrarArgs]). Must match the `crossModuleExitRegistrars` option in `:interpreter-compiler-pre`
     * ([InterpreterPreCompilerCommandLineProcessor][com.skydoves.compose.hotswan.interpreter.compiler.pre.InterpreterPreCompilerCommandLineProcessor])
     * exactly.
     */
    internal const val OPTION_CROSS_MODULE_EXIT_REGISTRARS: String = "crossModuleExitRegistrars"

    /**
     * Path tail (relative to a module's `build/` dir) of the exit-registrar manifest the main interpreter-compiler plugin
     * writes (`ExitRegistrarManifestWriter.RELATIVE_PATH` in `:interpreter-compiler`, not on this classpath, so kept in
     * sync by hand like the other path literals here).
     */
    internal const val EXIT_REGISTRARS_MANIFEST_RELATIVE_PATH: String =
      "generated/hotswan-v2/exit-registrars.json"

    /**
     * Path tail of the registered-id sidecar the adapter pass writes next to `exit-registrars.json`
     * (`ExitRegistrarManifestWriter.IDS_RELATIVE_PATH` in `:interpreter-compiler`, kept in sync by hand). Declared as a
     * compile output like its siblings: undeclared, it would vanish on a build-cache hit, and a stale or missing id set
     * would silently invalidate the covered-versus-registered diff it exists for.
     */
    internal const val EXIT_REGISTRY_IDS_MANIFEST_RELATIVE_PATH: String =
      "generated/hotswan-v2/exit-registry-ids.json"

    /**
     * Path tail of the op-stream manifest the pre-plugin writes (`OpStreamManifestWriter.RELATIVE_PATH` in
     * `:interpreter-compiler-pre`, kept in sync by hand).
     */
    internal const val OP_STREAM_MANIFEST_RELATIVE_PATH: String =
      "generated/hotswan-v2/op-stream-manifest.json"

    /**
     * Path tail of the adapter-subjects manifest the main interpreter-compiler plugin writes
     * (`AdapterSubjectsManifestWriter.RELATIVE_PATH` in `:interpreter-compiler`, kept in sync by hand; the file name is
     * also mirrored by `ADAPTER_SUBJECTS_FILE_NAME` in `HotReloadIosTask`).
     */
    internal const val ADAPTER_SUBJECTS_MANIFEST_RELATIVE_PATH: String =
      "generated/hotswan-v2/op-stream-adapter-subjects.json"

    /**
     * Path tail of the adapter-exclusions sidecar written next to the subjects manifest
     * (`AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH` in `:interpreter-compiler`, kept in sync by hand).
     * Diagnostic only: the IDE's pre-gate reads it to name why a composable is not fast-leg reloadable. Declared as a
     * compile output like its siblings (see [m1SideEffectOutputs]); a cache hit that did not restore it would leave the
     * IDE with an unexplained "no reloadable composable" message.
     */
    internal const val ADAPTER_EXCLUSIONS_MANIFEST_RELATIVE_PATH: String =
      "generated/hotswan-v2/op-stream-adapter-exclusions.json"

    /**
     * The `(outputPropertyName, buildDirRelativePath)` pairs the iOS simulator `main` compile declares for the
     * pre-plugin's side-effect manifest: the op-stream manifest when the manifest pass is on, otherwise nothing.
     */
    internal fun opStreamManifestOutputs(manifestEnabled: Boolean): List<Pair<String, String>> =
      if (manifestEnabled) {
        listOf("hotswanOpStreamManifest" to OP_STREAM_MANIFEST_RELATIVE_PATH)
      } else {
        emptyList()
      }

    /**
     * The `(outputPropertyName, buildDirRelativePath)` pairs of the two files a resident save reads as the installed
     * build's: the recorded argv (iOS simulator only, where the `doLast` writes it) and the promotion set (only when the
     * promotion pass runs).
     */
    internal fun residentSideEffectOutputs(isIosSim: Boolean, promoteFileLocalRefs: Boolean): List<Pair<String, String>> =
      listOfNotNull(
        ("hotswanResidentArgv" to IosResidentArgv.RELATIVE_PATH).takeIf { isIosSim },
        ("hotswanPromotionSet" to PROMOTION_SET_MANIFEST_RELATIVE_PATH).takeIf { promoteFileLocalRefs },
      )

    /** Path tail of the promotion set `AdapterSubjectsManifestWriter.PROMOTION_RELATIVE_PATH` writes (kept in sync). */
    internal const val PROMOTION_SET_MANIFEST_RELATIVE_PATH: String = "generated/hotswan-v2/op-stream-promotion-set.json"

    /**
     * The `(outputPropertyName, buildDirRelativePath)` pairs a native `main` compile declares for the main plugin's
     * side-effect manifests (`exit-registrars.json`, its registered-id sidecar, `op-stream-adapter-subjects.json` and
     * the exclusions sidecar) when the adapter or blanket pass, their writer, is on; otherwise nothing. The exclusions
     * sidecar is diagnostic only, but it is written by the same pass into the same directory and disappears on a cache
     * hit the same way, so it belongs in the same cache entry.
     */
    internal fun m1SideEffectOutputs(
      m1AdapterEnabled: Boolean,
      reloadAdapterBlanketEnabled: Boolean,
    ): List<Pair<String, String>> =
      if (m1AdapterEnabled || reloadAdapterBlanketEnabled) {
        listOf(
          "hotswanExitRegistrarsManifest" to EXIT_REGISTRARS_MANIFEST_RELATIVE_PATH,
          "hotswanExitRegistryIdsManifest" to EXIT_REGISTRY_IDS_MANIFEST_RELATIVE_PATH,
          "hotswanAdapterSubjectsManifest" to ADAPTER_SUBJECTS_MANIFEST_RELATIVE_PATH,
          "hotswanAdapterExclusionsManifest" to ADAPTER_EXCLUSIONS_MANIFEST_RELATIVE_PATH,
        )
      } else {
        emptyList()
      }
  }
}
