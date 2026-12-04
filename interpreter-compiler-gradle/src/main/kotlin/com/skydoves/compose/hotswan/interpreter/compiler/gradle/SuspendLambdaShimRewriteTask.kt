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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.ChangeType
import org.gradle.work.DisableCachingByDefault
import org.gradle.work.Incremental
import org.gradle.work.InputChanges
import org.objectweb.asm.ClassReader
import java.io.File

/**
 * Gradle/ASM post-processing of every Kotlin coroutine state-machine subclass in the consumer's compiled output.
 *
 * Done in Gradle/ASM rather than IR because at `IrGenerationExtension.generate(...)` time suspend lambdas are
 * still `IrFunctionExpression(IrSimpleFunction[isSuspend])`, not `IrClass extends SuspendLambda`. The class shape
 * (`<Enclosing>$<method>$N extends SuspendLambda`, fields `label`/`L$0`/`I$0`/…, methods
 * `invokeSuspend`/`create`/`invoke`) is emitted by the JVM coroutine lowering, which runs after the extension. So
 * kotlinc emits the class with its spilled-field layout, and ASM then rewrites the method bodies to dispatch
 * through `Interpreter.dispatch`.
 *
 * When [shimRewriteEnabled] is on, the task:
 *  1. walks [sourceClassDirs] for every `.class` whose direct super is one of
 *     `ClassFileAsmUtils.COROUTINE_IMPL_PARENTS_INTERNAL`;
 *  2. writes the original subclass bytecode to [originalsOutputDir]: the runtime `ClassTable` needs the original
 *     `invokeSuspend` state machine registered under the subclass's internal name (e.g. `Foo$method$1`) for
 *     `Interpreter.dispatch` to resolve. It is not renamed; its internal name already is the dispatch key;
 *  3. writes the rewritten subclass to [rewrittenOutputDir]: `invokeSuspend(Object)Object` and every
 *     `create`/`invoke` override and erased `FunctionN.invoke` bridge become
 *     `Interpreter.dispatch(this, "<name+desc>", arrayOf(this, args…))` (see
 *     `ClassFileAsmUtils.coroutineRewriteTargets`). Rewriting `create` means an edit to the lambda's captured
 *     variables hot-reloads too, not only an edit to the suspending body.
 *
 * The consumer's compiled `.class` files are never overwritten. `HotswanClassTransformTask` substitutes the
 * rewritten classes into the APK (`AndroidVariantWiring`), so a coroutine in non-composable code is an ART object
 * that resumes through the interpreter.
 */
@DisableCachingByDefault(because = "Outputs are copies of the module's coroutine classes and incremental runs reprocess only changed ones; not made cacheable yet")
public abstract class SuspendLambdaShimRewriteTask : DefaultTask() {

  /**
   * The consumer Kotlin compilation's output directories, the same input `BytecodeExtractorTask` reads.
   */
  @get:InputFiles
  @get:Incremental
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val sourceClassDirs: ConfigurableFileCollection

  /**
   * Kill switch, mirroring `InterpreterExtension.dispatchRewriteEnabled` (default `true`). When `false` the task
   * is a no-op (no rewrite, no originals shipped).
   */
  @get:Input
  public abstract val shimRewriteEnabled: Property<Boolean>

  /**
   * Where the original coroutine-impl subclass bytes are copied so the extract/push pipeline ships them to the
   * runtime. Default `<projectDir>/build/hotswan-v2/interp-coroutine/<variant>/`. Written under their
   * internal-name path without renaming.
   */
  @get:OutputDirectory
  public abstract val originalsOutputDir: DirectoryProperty

  /**
   * Where the rewritten coroutine-impl subclass bytes (dispatch bodies) are written. Default
   * `<projectDir>/build/hotswan-v2/coroutine-shim/<variant>/`, never the consumer's compiled output.
   * `HotswanClassTransformTask` substitutes these into the APK's DEX instead of the originals.
   */
  @get:OutputDirectory
  public abstract val rewrittenOutputDir: DirectoryProperty

  @TaskAction
  internal fun rewrite(inputChanges: InputChanges) {
    val originalsDir = originalsOutputDir.get().asFile
    val rewrittenDir = rewrittenOutputDir.get().asFile
    val enabled = shimRewriteEnabled.get()

    // Safe to run incrementally: for coroutine-impl subclasses the relative path under the source root is the
    // class's own internal name + ".class" (kotlinc never renames them, and they do not get the `_INTERP` rename),
    // so output is 1:1 with input: no rename, no merge, no cross-build union. Only changed inputs need
    // processing. (The extract task's outputs are renamed and merged across builds, so it cannot do this.)
    //
    // A non-incremental run (first build, cleaned outputs, an input-property change) or the kill switch off
    // takes the full path: wipe both side directories and re-emit every coroutine subclass.
    // VerifySuspendShimRewriteTask reads the full rewrittenOutputDir, so both paths must leave a complete
    // directory.
    if (!inputChanges.isIncremental || !enabled) {
      originalsDir.deleteRecursively()
      originalsDir.mkdirs()
      rewrittenDir.deleteRecursively()
      rewrittenDir.mkdirs()
      if (!enabled) {
        // Kill switch off: ship nothing. Consumer classes are never touched (output is side directories).
        return
      }

      var rewrittenCount = 0
      var templateCount = 0
      val roots = sourceRoots()
      sourceClassDirs.asFileTree.files.forEach { f ->
        if (!f.isFile || !f.name.endsWith(".class")) return@forEach
        val originalBytes = f.readBytes()
        if (!ClassFileAsmUtils.isCoroutineImplSubclass(originalBytes)) return@forEach
        if (isCompiledFallback(originalBytes)) return@forEach
        if (isInlineTemplate(originalBytes)) {
          templateCount += 1
          return@forEach
        }
        if (emitClass(originalBytes, originalsDir, rewrittenDir, roots)) rewrittenCount += 1
      }
      // No `project.*` access here: it breaks the configuration cache at execution time.
      logger.lifecycle(
        "[HotSwan v2] rewrote $rewrittenCount coroutine-impl subclass(es) " +
          "(invokeSuspend + create/invoke) → $rewrittenDir; originals → $originalsDir; " +
          "left $templateCount inline-function template(s) native.",
      )
      return
    }

    // Incremental: keep unchanged outputs so VerifySuspendShimRewriteTask still sees every class. For each
    // change, delete the matching output first (so a class that is no longer a coroutine-impl subclass, or was
    // removed, leaves no orphan), then re-emit it if it still qualifies. `normalizedPath` locates the file to
    // delete; the write still keys off `ClassReader(bytes).className`, as on the full path.
    var rewrittenCount = 0
    val roots = sourceRoots()
    inputChanges.getFileChanges(sourceClassDirs).forEach { change ->
      val relPath = change.normalizedPath
      if (!relPath.endsWith(".class")) return@forEach
      // Delete first: a removed input, or one that no longer compiles to a coroutine subclass, must not leave an
      // orphaned shim or original in the verified directory.
      File(originalsDir, relPath).delete()
      File(rewrittenDir, relPath).delete()
      if (change.changeType == ChangeType.REMOVED) return@forEach
      val f = change.file
      if (!f.isFile) return@forEach
      val originalBytes = f.readBytes()
      if (!ClassFileAsmUtils.isCoroutineImplSubclass(originalBytes)) return@forEach
      if (isCompiledFallback(originalBytes)) return@forEach
      if (isInlineTemplate(originalBytes)) return@forEach
      if (emitClass(originalBytes, originalsDir, rewrittenDir, roots)) rewrittenCount += 1
    }
    logger.lifecycle(
      "[HotSwan v2] [incremental]: re-rewrote $rewrittenCount changed " +
        "coroutine-impl subclass(es) (invokeSuspend + create/invoke) → $rewrittenDir; " +
        "originals → $originalsDir.",
    )
  }

  /**
   * A coroutine inside a rewritten method's compiled twin (`ClassFileAsmUtils.isCompiledFallbackClass`). It never
   * runs on a device, so it gets neither a shim nor a shipped original; where it does run (Compose Preview) it
   * runs as compiled.
   */
  private fun isCompiledFallback(bytes: ByteArray): Boolean =
    ClassFileAsmUtils.isCompiledFallbackClass(ClassReader(bytes).className)

  /**
   * A coroutine inside a non-private inline function's body: the template kotlinc copies into every caller, where
   * the copy is rewritten under the caller's own name. Rewriting the template itself leaks into callers compiled
   * against this module's classes (#46), so it gets neither a shim nor a shipped original. Test-only A/B
   * for an in-process task run: `-Dhotswan.test.rewriteInlineTemplates=true` rewrites it again (it is not a task
   * input, so a real build keeps its cached output).
   */
  private fun isInlineTemplate(bytes: ByteArray): Boolean =
    System.getProperty("hotswan.test.rewriteInlineTemplates") != "true" && ClassFileAsmUtils.isInlineTemplate(bytes)

  /**
   * Emits one coroutine-impl subclass's outputs; shared by the full and incremental paths. Ships the original
   * bytes to [originalsDir] and the rewritten dispatch shim to [rewrittenDir], both under
   * `ClassReader(originalBytes).className + ".class"`. Returns `true` if the rewrite changed the bytes (a target
   * method was found), so callers can count rewritten classes.
   *
   * Precondition: [originalBytes] is a coroutine-impl subclass (`ClassFileAsmUtils.isCoroutineImplSubclass`).
   */
  private fun emitClass(originalBytes: ByteArray, originalsDir: File, rewrittenDir: File, roots: List<File>): Boolean {
    val internalName = ClassReader(originalBytes).className
    // 1. Ship the original bytes under the internal-name path, so the runtime ClassTable registers them under
    //    `internalName` and `Interpreter.dispatch("Foo$method$1", …)` resolves.
    //    Not for a class lowered out of an `_INTERP` sibling: its raw bytes name the sibling, which does not exist at
    //    runtime, and BytecodeExtractorTask already ships it renamed. Its shim is still written below: it never reaches
    //    the DEX (HotswanClassTransformTask strips genuine siblings before any shim lookup), but
    //    VerifySuspendShimRewriteTask checks the rewrite against it.
    if (!isGenuineSiblingDerived(internalName, roots)) {
      originalsDir.resolve("$internalName.class").apply {
        parentFile.mkdirs()
        writeBytes(originalBytes)
      }
    }

    // 2. Rewrite `invokeSuspend(Object)Object` and every `create`/`invoke` override and bridge to dispatch
    //    (see `ClassFileAsmUtils.coroutineRewriteTargets`), written to the rewritten directory.
    val rewrittenBytes = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(
      bytes = originalBytes,
      targetMethods = ClassFileAsmUtils.coroutineRewriteTargets(originalBytes),
    )
    rewrittenDir.resolve("$internalName.class").apply {
      parentFile.mkdirs()
      writeBytes(rewrittenBytes)
    }
    return !rewrittenBytes.contentEquals(originalBytes)
  }

  private fun sourceRoots(): List<File> = sourceClassDirs.files.filter { it.isDirectory }

  /**
   * The genuine-sibling guard of BytecodeExtractorTask and HotswanClassTransformTask: an `_INTERP`-bearing class
   * counts only when its outermost owner is in the same compile output. A user class merely named `…_INTERP` still
   * ships its original.
   */
  private fun isGenuineSiblingDerived(internalName: String, roots: List<File>): Boolean {
    val owner = ClassFileAsmUtils.userEquivalentOfInterpClass(internalName)?.substringBefore('$') ?: return false
    return roots.any { File(it, "$owner.class").isFile }
  }
}
