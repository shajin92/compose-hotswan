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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **Two compiler crashes on ordinary non-Compose shapes.**
 *
 * Both shapes matter even in a module that never applies the plugin itself: the plugin propagates to
 * subprojects, so a KMP `:shared` module nobody applied it to is still compiled with it:
 *
 *  1. `AssertionError: class in initializer should have been moved out by LocalDeclarationPopupLowering:
 *     CLASS SUSPEND_LAMBDA` at `InitializersLowering.kt:49`: a coroutine chain in a property
 *     initializer, i.e. a suspend lambda whose class is synthesised inside `<init>`;
 *  2. `Couldn't transform method node: hotswanInit (…ILkotlin/jvm/internal/DefaultConstructorMarker;)V`:
 *     a plain non-Compose class with a defaulted constructor parameter passed to its superclass
 *     constructor. `hotswanInit` is HotSwan's own ctor helper.
 *
 * Both are compile-time, so they need no device and no Compose: the gate is simply that the module
 * compiles with the plugin active.
 */
class NonComposeShapeCompilerCrashTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private fun compile(dir: String, source: String): InProcessKotlinCompiler.Result = try {
    InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source),
    )
  } catch (t: Throwable) {
    val chain = generateSequence(t) { it.cause }.mapNotNull { it.message?.lineSequence()?.firstOrNull() }
    throw AssertionError("$dir: the JVM backend threw, so HotSwan broke the user's BUILD: ${chain.joinToString(" | ")}", t)
  }

  /**
   * The build must succeed. Checks compiler error severity rather than substring-matching prose:
   * HotSwan's own refusal text quotes `Couldn't transform method node` to explain itself, so a substring
   * match would fail on the very refusal that keeps the build alive.
   */
  private fun assertBuilds(r: InProcessKotlinCompiler.Result, what: String) {
    val errors = r.messages.filter { it.startsWith("ERROR") }
    assertTrue("$what must compile without ERROR:\n" + errors.joinToString("\n"), errors.isEmpty())
    assertTrue("$what must compile: ${r.messages.takeLast(4)}", r.success)
  }

  private fun skippedForCoroutineSuper(r: InProcessKotlinCompiler.Result): Boolean =
    r.messages.any { it.contains("HELPER_SUPER_CTOR_COROUTINE_ANALYSED") }

  /** Crash 1: a suspend lambda synthesised inside a property initializer. */
  @Test fun `a suspend lambda in a property initializer compiles`() {
    val r = compile(
      "initializer-suspend-lambda",
      """
        package demo
        class SomeDataSourceImpl {
          private val loader: suspend () -> Int = { 41 }
          private val chained: suspend () -> Int = { loader() + 1 }
          suspend fun value(): Int = chained()
        }
      """.trimIndent(),
    )
    assertBuilds(r, "a suspend lambda in a property initializer")
    // Narrowness, half 1: no superclass, so the guard must not fire.
    assertFalse("a coroutine alone must keep its ctor helper", skippedForCoroutineSuper(r))
  }

  /** Crash 2: a defaulted ctor parameter forwarded to the superclass constructor. */
  @Test fun `a defaulted constructor parameter passed to a superclass constructor compiles`() {
    val r = compile(
      "super-default-ctor",
      """
        package demo
        open class Base(val tag: String, val level: Int)
        class SomeDataSourceImpl(
          tag: String = "default",
          level: Int = 3,
          val extra: String = tag + level,
      ) : Base(tag, level)
      """.trimIndent(),
    )
    assertBuilds(r, "a defaulted ctor parameter forwarded to super")
    // Narrowness, half 2: a carrier super-<init> with no coroutine keeps its helper; this is the
    // working inheritance shape HELPER_SUPER_CTOR_ON_CARRIER's note exists to preserve.
    assertFalse("a superclass alone must keep its ctor helper", skippedForCoroutineSuper(r))
  }

  /** Both shapes in one module, as they appear together in practice. */
  @Test fun `both reported shapes in one module compile together`() {
    val r = compile(
      "both-shapes",
      """
        package demo
        open class Base(val tag: String)
        class SomeDataSourceImpl(tag: String = "d", val n: Int = 1) : Base(tag) {
          private val loader: suspend () -> Int = { n }
          suspend fun value(): Int = loader()
        }
      """.trimIndent(),
    )
    // The combination used to be refused (HELPER_SUPER_CTOR_COROUTINE_ANALYSED): the suspend lambda's
    // `NEW` and the carrier super `<init>` met in one `hotswanInit`. On JVM the delegation now lives alone
    // in `hotswanInit$super` (#33), so the class compiles with its sibling.
    assertBuilds(r, "both reported shapes together")
    assertFalse("the combination no longer needs a refusal", skippedForCoroutineSuper(r))
    assertTrue("and keeps its sibling", r.emittedClassInternalNames().contains("demo/SomeDataSourceImpl_INTERP"))
  }

  // ── #28 / #31: copies of a property initializer shared backend attributes ─────────
  //
  // `deepCopyWithSymbols` keeps every copied element's `attributeOwnerId` on the ORIGINAL, and the JVM
  // backend stores attributes such as a local class's JVM name (`localClassType`) and
  // `isEnclosedInConstructor` on that owner. The `hotswanInit` and sibling-field copies of an initializer
  // therefore shared them with the original: #31's lambda classes got one name (three `invoke`s in one
  // class), and #28's suspend lambda in the original initializer was never popped out.

  @Test fun `issue 28 - a suspend lambda inside an inline lambda in a property initializer compiles`() {
    val r = compile(
      "issue28",
      """
        package demo
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.ExperimentalCoroutinesApi
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.MutableSharedFlow
        import kotlinx.coroutines.flow.SharingStarted
        import kotlinx.coroutines.flow.StateFlow
        import kotlinx.coroutines.flow.flatMapLatest
        import kotlinx.coroutines.flow.flowOf
        import kotlinx.coroutines.flow.scan
        import kotlinx.coroutines.flow.stateIn

        class FeatureToggle(val enabled: Flow<Boolean>)

        @OptIn(ExperimentalCoroutinesApi::class)
        class RefreshTracker(toggle: FeatureToggle, scope: CoroutineScope) {
          private val events = MutableSharedFlow<Unit>()
          val generation: StateFlow<Int> = toggle.enabled.flatMapLatest { enabled ->
            if (enabled) events.scan(0) { count, _ -> count + 1 } else flowOf(0)
          }.stateIn(scope, SharingStarted.Eagerly, 0)
        }
      """.trimIndent(),
    )
    assertBuilds(r, "#28 RefreshTracker")
    assertTrue("and keeps its sibling", r.emittedClassInternalNames().contains("demo/RefreshTracker_INTERP"))
  }

  /**
   * The reporter's second shape (a comment on #28): a plain lambda inside the suspend lambda, as
   * `pagingSourceFactory = { ... }` inside `flatMapLatest { }` with AndroidX Paging. The class left in the initializer
   * was the `LAMBDA_IMPL`, not the suspend lambda.
   */
  @Test fun `issue 28 - a plain lambda inside a suspend lambda in a property initializer compiles`() {
    val r = compile(
      "issue28nested",
      """
        package demo
        import kotlinx.coroutines.ExperimentalCoroutinesApi
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.flatMapLatest
        import kotlinx.coroutines.flow.flowOf

        @OptIn(ExperimentalCoroutinesApi::class)
        class Repro(source: Flow<Int>) {
          val factories: Flow<() -> Int> = source.flatMapLatest { value -> flowOf({ value + 1 }) }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        class ReproField {
          val factories: Flow<() -> Int> = flowOf(1).flatMapLatest { value -> flowOf({ value + 1 }) }
          fun touch(): Int = 1
        }
      """.trimIndent(),
    )
    assertBuilds(r, "#28 plain lambda inside a suspend lambda")
  }

  @Test fun `issue 28 - the same initializer copied to a sibling field compiles`() {
    // No constructor parameter in the initializer, so it is also copied onto the sibling's own field.
    val r = compile(
      "issue28field",
      """
        package demo
        import kotlinx.coroutines.ExperimentalCoroutinesApi
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.flatMapLatest
        import kotlinx.coroutines.flow.flowOf
        import kotlinx.coroutines.flow.scan

        @OptIn(ExperimentalCoroutinesApi::class)
        class Tracker {
          val generation: Flow<Int> = flowOf(true).flatMapLatest { _ -> flowOf(Unit).scan(0) { _, _ -> 1 } }
          fun touch(): Int = 1
        }
      """.trimIndent(),
    )
    assertBuilds(r, "#28 sibling-field copy")
    assertTrue("and keeps its sibling", r.emittedClassInternalNames().contains("demo/Tracker_INTERP"))
  }

  private fun issue31(ref: String) = """
    package demo
    import kotlinx.coroutines.ExperimentalCoroutinesApi
    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.flatMapLatest
    import kotlinx.coroutines.flow.flowOf
    import kotlinx.coroutines.flow.mapLatest

    class GeneratorDsl { fun analyticsData(input: String): Int = input.length }

    interface CreateItemsUseCase { val create: GeneratorDsl.(String) -> Flow<List<Int>> }

    @OptIn(ExperimentalCoroutinesApi::class)
    class DefaultCreateItemsUseCase : CreateItemsUseCase {
      override val create: GeneratorDsl.(String) -> Flow<List<Int>> = { data ->
        flowOf(true).flatMapLatest { expanded ->
          if (expanded) {
            flowOf(data).mapLatest { value -> errorItems(analyticsData = $ref, data = value) }
          } else {
            flowOf(errorItems(analyticsData = $ref, data = data))
          }
        }
      }

      private fun errorItems(analyticsData: (String) -> Int, data: String): List<Int> = listOf(analyticsData(data))
    }
  """.trimIndent()

  private val issue50Base = """
    package demo.common
    open class BaseStore(val name: String) {
      private val values = HashMap<String, Any?>()
      @Suppress("UNCHECKED_CAST")
      protected fun <T> getValue(key: String): T? = values[key] as T?
      protected suspend fun <T> setValue(key: String, value: T) { values[key] = value }
      protected var hits: Int = 0
    }
  """.trimIndent()

  private val issue50Child = """
    package demo.feature
    import demo.common.BaseStore
    class ChannelStore : BaseStore("channel") {
      fun syncTime(): Long? = getValue("sync_time")
      suspend fun updateSyncTime(time: Long) = setValue("sync_time", time)
      fun bump(): Int { hits += 1; return hits }
      val doubled: Int get() = hits * 2
      fun label(): String = "store:" + name
    }
  """.trimIndent()

  @Test fun `issue 50 - protected members inherited from a user superclass in another package compile`() {
    val r = try {
      InProcessKotlinCompiler.compile(
        workDir = tmp.newFolder("issue50"),
        sources = mapOf(
          "Interpreter.kt" to interpreterStub,
          "BaseStore.kt" to issue50Base,
          "ChannelStore.kt" to issue50Child,
        ),
      )
    } catch (t: Throwable) {
      val chain = generateSequence(t) { it.cause }.mapNotNull { it.message?.lineSequence()?.firstOrNull() }
      throw AssertionError("issue50: the JVM backend threw, so HotSwan broke the user's BUILD: ${chain.joinToString(" | ")}", t)
    }
    assertBuilds(r, "#50 protected members inherited across packages")
    assertTrue(
      "#50 keeps the sibling for the members that touch no inherited non-public member",
      r.emittedClassInternalNames().contains("demo/feature/ChannelStore_INTERP"),
    )
  }

  @Test fun `issue 50 - protected members inherited from a user superclass in the same package compile`() {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("issue50same"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "BaseStore.kt" to issue50Base,
        "ChannelStore.kt" to issue50Child
          .replace("package demo.feature", "package demo.common")
          .replace("import demo.common.BaseStore\n", ""),
      ),
    )
    assertBuilds(r, "#50 protected members inherited within one package")
    assertTrue(
      "#50 (same package) keeps the sibling",
      r.emittedClassInternalNames().contains("demo/common/ChannelStore_INTERP"),
    )
  }

  @Test fun `issue 31 - a bound reference inside nested suspend lambdas in an initializer compiles`() {
    for ((label, ref) in listOf("ref" to "::analyticsData", "lambda" to "{ analyticsData(it) }")) {
      val r = compile("issue31$label", issue31(ref))
      assertBuilds(r, "#31 ($label)")
      assertTrue(
        "#31 ($label) keeps its sibling",
        r.emittedClassInternalNames().contains("demo/DefaultCreateItemsUseCase_INTERP"),
      )
    }
  }
}
