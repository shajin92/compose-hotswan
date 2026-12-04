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

import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.work.FileChange
import org.gradle.work.InputChanges
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode
import java.io.File

/**
 * A coroutine inside a non-private inline function (#46) is not rewritten to dispatch: kotlinc copies its
 * methods into every caller, and a caller in another module compiles against this module's rewritten classes, so the
 * copy dispatched to the template's name with the caller's object (`Expected receiver of type
 * UiExtensionsKt$watchOnLifecycle$1, but got MainActivity$onCreate$$inlined$watchOnLifecycle$1`, or a `null`
 * captured lambda when the caller is interpreted). The `xi` values are the ones kotlinc 2.4 wrote for that
 * reproduction: 944 on the templates, 816 on the call sites' copies.
 */
class InlineTemplateShimTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fullRun = object : InputChanges {
    override fun isIncremental(): Boolean = false
    override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = emptyList()
    override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
  }

  private fun coroutine(name: String, xi: Int): ByteArray = ClassNode().apply {
    version = Opcodes.V17
    access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER or Opcodes.ACC_FINAL
    this.name = name
    superName = "kotlin/coroutines/jvm/internal/SuspendLambda"
    sourceFile = "UiExtensions.kt"
    visibleAnnotations = mutableListOf(AnnotationNode("Lkotlin/Metadata;").apply { values = listOf("k", 3, "xi", xi) })
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null).apply {
        instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }.let { cn -> ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray() }

  private fun shipped(dir: File): Set<String> =
    dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.map { it.relativeTo(dir).path.removeSuffix(".class") }.toSet()

  private fun rewrite(): Pair<Set<String>, Set<String>> {
    val compiled = tmp.newFolder("classes")
    fun write(name: String, bytes: ByteArray) = compiled.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    write(TEMPLATE, coroutine(TEMPLATE, 944))
    write(CALL_SITE, coroutine(CALL_SITE, 816))
    val out = tmp.newFolder("out")
    ProjectBuilder.builder().withProjectDir(tmp.newFolder("project")).build()
      .tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
        sourceClassDirs.from(compiled)
        shimRewriteEnabled.set(true)
        originalsOutputDir.set(out.resolve("originals"))
        rewrittenOutputDir.set(out.resolve("rewritten"))
      }.rewrite(fullRun)
    return shipped(out.resolve("rewritten")) to shipped(out.resolve("originals"))
  }

  @Test fun `an inline function's template stays native while its call site's copy is rewritten`() {
    val (rewritten, originals) = rewrite()
    assertEquals(setOf(CALL_SITE), rewritten)
    assertEquals(setOf(CALL_SITE), originals)
  }

  @Test fun `with the template switch on the template is rewritten again`() {
    System.setProperty("hotswan.test.rewriteInlineTemplates", "true")
    val (rewritten, _) = try {
      rewrite()
    } finally {
      System.clearProperty("hotswan.test.rewriteInlineTemplates")
    }
    assertEquals(setOf(TEMPLATE, CALL_SITE), rewritten)
  }

  private companion object {
    const val TEMPLATE = "com/example/util/extensions/UiExtensionsKt\$watchOnLifecycle\$1"
    const val CALL_SITE = "com/example/app/MainActivity\$onCreate\$\$inlined\$watchOnLifecycle\$1"
  }
}
