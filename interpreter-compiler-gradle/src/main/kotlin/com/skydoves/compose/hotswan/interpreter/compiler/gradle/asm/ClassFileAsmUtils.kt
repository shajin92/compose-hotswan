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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Shared ASM read/write utilities for the Gradle plugin's bytecode post-processing tasks, such as
 * `BytecodeExtractorTask` (read `ClassNode.name`, rename `Foo_INTERP` to `Foo`, merge sibling state).
 *
 * Stateless: every function is a pure `(ByteArray) -> ByteArray` or `(ByteArray) -> X` transformation
 * with no I/O.
 */
internal object ClassFileAsmUtils {

  /**
   * Reads the JVM internal class name (`com/example/Foo`) from the class header in [bytes]. This is
   * the authoritative identity; the file name can disagree for nested classes or `@file:JvmName`.
   * Parses only the header.
   */
  fun readInternalName(bytes: ByteArray): String = ClassReader(bytes).className

  /**
   * Reads the JVM internal superclass name from [bytes], or `null` for `java.lang.Object`. Only the
   * direct superclass is returned.
   */
  fun readSuperName(bytes: ByteArray): String? = ClassReader(bytes).superName

  /**
   * Reads the internal names of the interfaces directly declared on [bytes] (not transitive). Callers
   * that do not care about order should sort.
   *
   * For shape detection this must be read from the original user class bytes: the `_INTERP`
   * normalization forces `super=java/lang/Object` and strips interfaces.
   */
  fun readInterfaces(bytes: ByteArray): List<String> =
    ClassReader(bytes).interfaces?.toList() ?: emptyList()

  /**
   * Restores the source-level interfaces onto the renamed (`Foo_INTERP` to `Foo`) top-level sibling.
   *
   * `ClassSplitter.buildInterpShell` builds the sibling with `superTypes = listOf(anyType)`, dropping
   * the real superclass and every interface, and that interface-less form ships as the interpreter
   * baseline for a new class. Without this, `InterpretedClass.interfaces` is empty at runtime, so
   * `val n: Iface = newClassInstance` or `CHECKCAST Iface` fails in `interpreterInstanceMatches` with a
   * `ClassCastException`.
   *
   * Interfaces are pure type markers at the class-file level (no `<init>` chain, no vtable obligation;
   * the interpreter dispatches by `name+desc` and never verifies registered classes), so re-stamping
   * [interfaces] restores `instanceof`/`CHECKCAST` identity without touching the superclass or any
   * method body. `superName` stays `java/lang/Object`; for a class with another superclass, the
   * runtime's `interpreterInstanceMatches` walks `superName` via ART.
   *
   * A header-only `ClassNode` round-trip with `ClassWriter(0)`, as in [renameClass]: frames stay
   * structurally identical. Returns [bytes] unchanged when [interfaces] is empty or already present.
   */
  fun restoreUserInterfaces(bytes: ByteArray, interfaces: List<String>): ByteArray {
    if (interfaces.isEmpty()) return bytes
    val cn = ClassNode().also { ClassReader(bytes).accept(it, 0) }
    val current = cn.interfaces.orEmpty()
    // Idempotent: already carries exactly the source-level set (order-insensitive).
    if (current.toSet() == interfaces.toSet()) return bytes
    // Union: source-level order first, then any sibling-side extras (the sibling is built without
    // interfaces, but a union stays safe if a lowering ever adds one).
    val merged = LinkedHashSet<String>().apply {
      addAll(interfaces)
      addAll(current)
    }
    cn.interfaces = merged.toMutableList()
    val cw = ClassWriter(0)
    cn.accept(cw)
    return cw.toByteArray()
  }

  /**
   * The `_INTERP` sibling-class suffix (`<File>Kt_INTERP` / `<Class>_INTERP`). Hard-coded so
   * [userEquivalentOfInterpClass] stays dependency-free; `BytecodeExtractorTask` passes its own
   * `interpClassSuffix` input through.
   */
  const val INTERP_SUFFIX: String = "_INTERP"

  /**
   * Suffix of the private twin that holds a rewritten method's compiled body (#30). Must stay
   * identical to `ClassSplitter.COMPILED_FALLBACK_SUFFIX` in the compiler plugin.
   */
  const val COMPILED_FALLBACK_SUFFIX: String = "\$hotswanCompiled"

  /**
   * The twin's suffix wherever the backend writes it: after `$` in the twin's own name and in classes named after
   * it (`Foo$bar$hotswanCompiled$1`), after `_` where a lambda method's name spells `$` and `-` as `_`
   * (`bar_hotswanCompiled$lambda$0`), and followed by `-<hash>` when a value-class parameter mangles the twin
   * (`bar$hotswanCompiled-kYxFqcQ`, `Foo$bar$hotswanCompiled-kYxFqcQ$$inlined$items$1`,
   * `bar_hotswanCompiled_kYxFqcQ$lambda$0`). Those spellings are what kotlinc emits, pinned by
   * `CompiledBodyFallbackTest` in interpreter-compiler.
   */
  private val COMPILED_FALLBACK_MARK = Regex("[\$_]${COMPILED_FALLBACK_SUFFIX.drop(1)}(?:[\$_-]|$)")

  /**
   * `true` for a class generated inside a compiled twin: an anonymous object, suspend lambda, function
   * reference or `$$inlined$` copy of a rewritten method's kept body, named after the twin
   * ([COMPILED_FALLBACK_MARK]). On a device the method always dispatches and such a class never loads, so it is
   * kept out of the push, the baseline and the coroutine shim: pushed, a changed one would be swapped in or
   * refused as if it were live code.
   */
  fun isCompiledFallbackClass(internalName: String): Boolean =
    COMPILED_FALLBACK_MARK.containsMatchIn(internalName.substringAfterLast('/'))

  /**
   * `true` for the twin itself and for code generated for it: a lambda body inside it and that body's accessor
   * (`bar$hotswanCompiled`, `bar_hotswanCompiled$lambda$0`, `access$bar_hotswanCompiled$lambda$0`), mangled or
   * not ([COMPILED_FALLBACK_MARK]).
   */
  fun isCompiledFallbackMethod(name: String): Boolean = COMPILED_FALLBACK_MARK.containsMatchIn(name)

  /**
   * The classes of [classes] (a compile output, by internal name) that only fallback code reaches: those named
   * after a compiled twin ([isCompiledFallbackClass]), and every class whose referencing code is all fallback,
   * meaning a twin, a lambda inside one ([isCompiledFallbackMethod]) or a class already in the set. The second
   * kind are the synthetics the backend emits once per class rather than per function, such as
   * `Foo$WhenMappings` for a `when` over an enum in a kept body; the sibling's copy of that body uses its own.
   * A class nothing in [classes] references stays out: another module or reflection may reach it.
   */
  fun compiledFallbackClasses(classes: Map<String, ByteArray>): Set<String> {
    val fallback = classes.keys.filterTo(HashSet()) { isCompiledFallbackClass(it) }
    // For each referenced class of the output, its referencing sites: (owner class, inside a fallback method).
    val sitesOf = HashMap<String, MutableList<Pair<String, Boolean>>>()
    for ((owner, bytes) in classes) {
      val cn = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
      for (mn in cn.methods) {
        val inFallbackMethod = isCompiledFallbackMethod(mn.name)
        for (ref in referencedClassesOf(mn)) {
          if (ref != owner && ref in classes) sitesOf.getOrPut(ref) { ArrayList() } += owner to inFallbackMethod
        }
      }
    }
    do {
      val added = sitesOf.keys.filter { ref ->
        ref !in fallback && sitesOf.getValue(ref).all { (owner, inFallbackMethod) -> inFallbackMethod || owner in fallback }
      }
      fallback += added
    } while (added.isNotEmpty())
    return fallback
  }

  /** The classes [mn]'s instructions name as an owner, an allocated or checked type, a constant or a handle. */
  private fun referencedClassesOf(mn: org.objectweb.asm.tree.MethodNode): Set<String> {
    val out = HashSet<String>()
    fun addType(t: Type) {
      when (t.sort) {
        Type.OBJECT -> out += t.internalName
        Type.ARRAY -> addType(t.elementType)
        Type.METHOD -> {
          addType(t.returnType)
          t.argumentTypes.forEach { addType(it) }
        }
      }
    }
    fun addName(name: String) = if (name.startsWith("[")) addType(Type.getType(name)) else out += name
    for (insn in mn.instructions) {
      when (insn) {
        is org.objectweb.asm.tree.FieldInsnNode -> addName(insn.owner)
        is MethodInsnNode -> addName(insn.owner)
        is TypeInsnNode -> addName(insn.desc)
        is LdcInsnNode -> (insn.cst as? Type)?.let { addType(it) }
        is org.objectweb.asm.tree.MultiANewArrayInsnNode -> addType(Type.getType(insn.desc))
        is org.objectweb.asm.tree.InvokeDynamicInsnNode -> insn.bsmArgs.forEach { arg ->
          when (arg) {
            is org.objectweb.asm.Handle -> addName(arg.owner)
            is Type -> addType(arg)
          }
        }
      }
    }
    mn.tryCatchBlocks?.forEach { tcb -> tcb.type?.let { addName(it) } }
    return out
  }

  /**
   * If [internalName] is an `_INTERP`-derived class, either the sibling itself
   * (`com/example/FooKt_INTERP`) or a class generated inside its deep-copied body by a later lowering
   * (an anonymous `@Composable` lambda `com/example/FooKt_INTERP$Bar$1`, a lifted `composableLambda`
   * impl, ...), returns the user-equivalent internal name (`com/example/FooKt`,
   * `com/example/FooKt$Bar$1`); otherwise `null`.
   *
   * `emitInterpSiblings` appends [suffix] to a top-level class name, and nested lambdas inherit it as a
   * `<...>_INTERP$` prefix. So the marker is the leftmost `<suffix>$` (a nested class, keep the `$...`
   * tail), else the suffix at the end (the sibling itself). Checking `<suffix>$` first stays correct
   * even for a user class named `*_INTERP` declared inside a siblinged body. Rejects
   * `Foo_INTERPolated` (not at a boundary) and `MyInterpreter`.
   *
   * For a nested class this is not the name it ships under (see [renameClass]); callers use it to
   * recognize a sibling-derived class and find its outermost owner.
   */
  fun userEquivalentOfInterpClass(internalName: String, suffix: String = INTERP_SUFFIX): String? {
    val idx = siblingMarkerIndex(internalName, suffix)
    if (idx >= 0) return internalName.substring(0, idx) + internalName.substring(idx + suffix.length)
    if (endsWithSiblingSuffix(internalName, suffix)) return internalName.dropLast(suffix.length)
    return null
  }

  /**
   * The leftmost `<suffix>$` that marks a sibling, or -1. The suffix is appended to a top-level simple
   * name, so one preceded by `$` or `/` is not a marker: that is the shipped `Foo$_INTERP$...` namespace,
   * or a user's own class.
   */
  private fun siblingMarkerIndex(internalName: String, suffix: String): Int {
    var from = 0
    while (true) {
      val idx = internalName.indexOf("$suffix$", from)
      if (idx < 0) return -1
      if (idx > 0 && internalName[idx - 1] != '$' && internalName[idx - 1] != '/') return idx
      from = idx + 1
    }
  }

  private fun endsWithSiblingSuffix(internalName: String, suffix: String): Boolean {
    if (!internalName.endsWith(suffix) || internalName.length == suffix.length) return false
    return internalName[internalName.length - suffix.length - 1].let { it != '$' && it != '/' }
  }

  /**
   * Superclass internal names that mean "this user class is purely an interpreted carrier, and its
   * `_INTERP`-nested class does not need to exist in the artifact under its user-equivalent name".
   *
   * Anything outside this set extends a framework or library class with state (`AppComponentFactory`,
   * `ContentProvider`, `androidx.compose.ui.Modifier$Node`, a DI view model factory, ...). Those must
   * stay real instances: the interpreter's carrier for an interpreter-resident class is a
   * [java.lang.reflect.Proxy] over its interfaces (`InterpreterInstance.toArtProxy`), and a `Proxy`
   * cannot extend a class, so every `CHECKCAST` to the concrete supertype and every inherited method
   * the framework calls would fail.
   *
   * Shared by both legs: [HotswanClassTransformTask] on the Android `ScopedArtifacts` leg (rename and
   * keep in the DEX) and [RestoreNestedInterpClassesTask] on the JVM/desktop leg (rename into the class
   * output). Keep a single copy so the legs cannot drift apart.
   *
   * The contents cover every concrete base class kotlinc emits as the superclass of a synthetic lambda,
   * function reference, property reference, suspend lambda or continuation state machine (see the
   * stdlib's `kotlin/{jvm,coroutines/jvm}/internal/`). If kotlinc adds a new synthetic base, add it
   * here: a missing entry selects the real-instance path, and the carrier hooks in
   * `dispatchOnInterpreterInstance` (`getReceiver`/`getContext`/`getArity`/...) become unreachable.
   */
  val CARRIER_ELIGIBLE_ART_SUPERS: Set<String> = setOf(
    // Plain `Any` / `Object`: no inheritance, carrier-safe.
    "java/lang/Object",

    // Lambda hierarchy.
    "kotlin/jvm/internal/Lambda",
    "kotlin/jvm/internal/FunctionImpl", // older Function0..N base

    // Function reference and adapted / SAM-constructor variants. `Foo::bar` lowers to
    // `class ... extends FunctionReferenceImpl`; type-adapted refs use `AdaptedFunctionReference`;
    // `fun interface` constructor refs use `FunInterfaceConstructorReference`.
    "kotlin/jvm/internal/CallableReference", // common root, defensive
    "kotlin/jvm/internal/FunctionReference",
    "kotlin/jvm/internal/FunctionReferenceImpl",
    "kotlin/jvm/internal/AdaptedFunctionReference",
    "kotlin/jvm/internal/FunInterfaceConstructorReference",

    // Property reference bases (all arities). Subclasses are handled by the `invoke` to `get` bridge
    // in `StackInterpreter.dispatchOnInterpreterInstance`.
    "kotlin/jvm/internal/PropertyReference",
    "kotlin/jvm/internal/PropertyReference0",
    "kotlin/jvm/internal/PropertyReference0Impl",
    "kotlin/jvm/internal/PropertyReference1",
    "kotlin/jvm/internal/PropertyReference1Impl",
    "kotlin/jvm/internal/PropertyReference2",
    "kotlin/jvm/internal/PropertyReference2Impl",
    "kotlin/jvm/internal/MutablePropertyReference",
    "kotlin/jvm/internal/MutablePropertyReference0",
    "kotlin/jvm/internal/MutablePropertyReference0Impl",
    "kotlin/jvm/internal/MutablePropertyReference1",
    "kotlin/jvm/internal/MutablePropertyReference1Impl",
    "kotlin/jvm/internal/MutablePropertyReference2",
    "kotlin/jvm/internal/MutablePropertyReference2Impl",

    // Local-variable refs `::localVar` (extends PropertyReference0 family).
    "kotlin/jvm/internal/LocalVariableReference",
    "kotlin/jvm/internal/MutableLocalVariableReference",

    // Coroutine state-machine bases.
    "kotlin/coroutines/jvm/internal/SuspendLambda",
    "kotlin/coroutines/jvm/internal/RestrictedSuspendLambda",
    "kotlin/coroutines/jvm/internal/ContinuationImpl",
    "kotlin/coroutines/jvm/internal/BaseContinuationImpl",
    "kotlin/coroutines/jvm/internal/RestrictedContinuationImpl",
  )

  /**
   * Rewrites [bytes] so [oldInternalName] (e.g. `com/example/Foo_INTERP`) becomes [newInternalName]
   * (`com/example/Foo`, the dispatch and ClassTable key), and any class nested under it
   * (`com/example/Foo_INTERP$Bar$1`) becomes `com/example/Foo$_INTERP$Bar$1`.
   *
   * Not `Foo$Bar$1`: Kotlin numbers local classes per function name, so when the original class keeps
   * a native member sharing a copied member's name, it compiles a different class under that very name
   * (for example, a private suspend overload's continuation on the original and the public overload's
   * lambda on the sibling). Not `Foo_INTERP$Bar$1` either: the desktop leg runs on the raw compile
   * output, where that name is the raw class. `Foo$_INTERP$Bar$1` is neither, and keeps `Foo` as the
   * outermost segment that owner and source-file lookups read.
   *
   * The rename covers the class header, super class and interface references, method and field owners,
   * descriptors (`Lcom/example/Foo_INTERP;` to `Lcom/example/Foo;`), inner-class attributes (including
   * a nested lambda's enclosing-class reference), and LocalVariableTable slot types. Only
   * [oldInternalName] and names under `oldInternalName$` are mapped; everything else passes through.
   *
   * No `COMPUTE_FRAMES`: a pure rename keeps every stack-map frame structurally identical, and
   * `ClassRemapper` already remaps the type names inside the `StackMapTable`. `COMPUTE_FRAMES` would call
   * `getCommonSuperClass(...)` at every branch merge, which the default `ClassWriter` resolves with
   * `Class.forName(...)` on the Gradle classpath. That classpath has no Android SDK or
   * `kotlin.coroutines` classes, so it would throw for any Android sibling with control flow.
   * `ClassWriter(0)` also drops dead constant-pool entries.
   *
   * Deterministic: the same input and arguments produce byte-equal output.
   */
  fun renameClass(
    bytes: ByteArray,
    oldInternalName: String,
    newInternalName: String,
  ): ByteArray {
    require(oldInternalName.length > newInternalName.length && oldInternalName.startsWith(newInternalName)) {
      "renameClass maps a sibling `<owner><suffix>` to `<owner>`, got $oldInternalName -> $newInternalName"
    }
    val reader = ClassReader(bytes)
    val writer = ClassWriter(0)
    val nestedPrefix = "$oldInternalName$"
    // `<owner>$<suffix>$`: a nested class keeps the suffix as a segment of its own (see the KDoc).
    val nestedTarget = "$newInternalName$" + oldInternalName.substring(newInternalName.length) + "$"
    val remapper = object : Remapper() {
      override fun map(internalName: String): String = when {
        internalName == oldInternalName -> newInternalName
        internalName.startsWith(nestedPrefix) -> nestedTarget + internalName.substring(nestedPrefix.length)
        else -> internalName
      }
    }
    reader.accept(ClassRemapper(writer, remapper), 0)
    return writer.toByteArray()
  }

  /**
   * Lifts the JVM backend's synthetic `private`-member forwarders (`access$X(...)`, `X$default(...)`)
   * from [originalClassBytes] onto [siblingBytes] (the sibling, already renamed to the user name), but
   * only those the sibling does not declare and whose body touches no field the sibling lacks. So a
   * `private val`'s `access$getFoo$p`, which reads a field that stays on the original class, is left
   * behind instead of causing a `NoSuchFieldError`.
   *
   * `ClassSplitter` deep-copies a user method's body into the sibling, and calls in it to a `private`
   * peer (a private function, a private companion member, an overload with default args) are lowered to
   * `invokestatic OriginalFoo.access$Helper(...)` / `OriginalFoo.Helper$default(...)`. Those forwarders
   * exist only on the original class. The interpreter baseline ships only the sibling-renamed `Foo`, so
   * the call resolves to nothing in the `ClassTable`, and the ART fall-through fails too when `Helper`
   * is new (the on-device DEX predates it): a `NoSuchMethodError`, seen as "the new composable shows no
   * change". The copied forwarder resolves in the interpreter and calls the sibling's real `Helper`.
   *
   * Bodies are copied verbatim: `access$Helper` is `invokestatic Foo.Helper(args); return` and `Helper`
   * exists on the sibling; `*$default` bodies call the base overload with the defaults filled in.
   *
   * Returns [siblingBytes] unchanged if there is nothing to merge.
   */
  fun mergeSyntheticAccessors(siblingBytes: ByteArray, originalClassBytes: ByteArray): ByteArray {
    val sibling = ClassNode().also { ClassReader(siblingBytes).accept(it, 0) }
    val original = ClassNode().also { ClassReader(originalClassBytes).accept(it, ClassReader.SKIP_FRAMES) }
    val siblingMethodKeys = sibling.methods.mapTo(HashSet()) { it.name + it.desc }
    val siblingMethodNames = sibling.methods.mapTo(HashSet()) { it.name }
    val siblingFieldNames = sibling.fields.orEmpty().mapTo(HashSet()) { it.name }
    val originalInternalName = original.name

    fun bodyTouchesMissingField(mn: org.objectweb.asm.tree.MethodNode): Boolean {
      val it = mn.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn is org.objectweb.asm.tree.FieldInsnNode &&
          insn.owner == originalInternalName &&
          insn.name !in siblingFieldNames
        ) {
          return true
        }
      }
      return false
    }

    fun isSyntheticForwarder(mn: org.objectweb.asm.tree.MethodNode): Boolean {
      val isStatic = (mn.access and Opcodes.ACC_STATIC) != 0
      if (!isStatic) return false // every forwarder handled here (file class / object companion bridge) is static
      // An accessor for a compiled twin's lambda (#30): only the twin reaches it, never the baseline.
      if (isCompiledFallbackMethod(mn.name)) return false
      if (mn.name.startsWith("access$")) return true
      if (mn.name.endsWith("\$default")) {
        // The base overload `X` must exist on the sibling (a user-declared method ClassSplitter copies).
        return mn.name.removeSuffix("\$default") in siblingMethodNames
      }
      return false
    }

    val toAdd = original.methods.filter { mn ->
      isSyntheticForwarder(mn) &&
        (mn.name + mn.desc) !in siblingMethodKeys &&
        !bodyTouchesMissingField(mn)
    }
    if (toAdd.isEmpty()) return siblingBytes

    sibling.methods.addAll(toAdd)
    // The copied forwarders are linear with their own small frames, and the owning class is unchanged
    // (the accessor already referenced `Foo`, and the sibling is `Foo` now), so a straight copy keeps
    // every StackMapTable entry valid. COMPUTE_MAXS only, no class loading (see renameClass).
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    sibling.accept(cw)
    return cw.toByteArray()
  }

  /**
   * `<clinit>` calls to these factories mark a class whose static state must not be lifted; see
   * [mergeStaticInitState].
   */
  private val COMPOSITION_LOCAL_FACTORY_NAMES: Set<String> = setOf(
    "staticCompositionLocalOf",
    "compositionLocalOf",
    "compositionLocalWithComputedDefaultOf",
  )

  /**
   * `true` when [originalClassBytes] has the shape of a Kotlin `object`: a static field named `INSTANCE`
   * with descriptor `L<ownInternalName>;`. Mirrors the runtime's `ClassTable.selfInstanceFieldName`
   * heuristic (the modules share no artifact, so the structural shape is the contract). Parses the header
   * and fields only (`SKIP_CODE`).
   */
  fun isObjectShaped(originalClassBytes: ByteArray): Boolean {
    val node = ClassNode().also { ClassReader(originalClassBytes).accept(it, ClassReader.SKIP_CODE) }
    val selfDesc = "L${node.name};"
    return node.fields.orEmpty().any {
      (it.access and Opcodes.ACC_STATIC) != 0 && it.name == "INSTANCE" && it.desc == selfDesc
    }
  }

  /**
   * The full top-level sibling merge pipeline: lift `<clinit>` and static fields, then user `<init>`
   * bodies and backing instance fields, then instance fields a new subclass needs independently, then
   * the `access$X` / `X$default` forwarders, and finally re-stamp the original interfaces. Each merge
   * function documents its own rationale; the ordering is explained at the call site in
   * `BytecodeExtractorTask`.
   *
   * `object`-shaped originals ([isObjectShaped]) skip `mergeUserCtors` and
   * `mergeNewSubclassInstanceFields`:
   *  - the sibling keeps its trivial shell `<init>` (super `java/lang/Object`, calls `Object.<init>`
   *    only), so the interpreted `<clinit>` re-run's `new self; invokespecial <init>` creates a
   *    side-effect-free carrier through the runtime's Object-super `<init>` intercept, and the object's
   *    real `<init>` (with any `init {}` side effects) never re-runs interpreted. As a consequence,
   *    edits to an object's `<init>` / `init {}` do not hot-reload.
   *  - an object's state is static (the JVM backend makes its `val`s static), so instance-field lifts
   *    would be dead weight.
   * `mergeStaticInitState` still runs for objects (their `val` putstatics live in `<clinit>`, which a
   * `val` edit needs, and the CompositionLocal carve-out applies unchanged), as do
   * `mergeSyntheticAccessors` and [restoreUserInterfaces].
   */
  fun mergeSiblingWithOriginal(
    siblingBytes: ByteArray,
    originalClassBytes: ByteArray,
    originalInterfaces: List<String>,
  ): ByteArray {
    val objectShaped = isObjectShaped(originalClassBytes)
    var merged = mergeStaticInitState(siblingBytes, originalClassBytes)
    if (!objectShaped) {
      merged = mergeUserCtors(merged, originalClassBytes)
      merged = mergeNewSubclassInstanceFields(merged, originalClassBytes)
    }
    merged = mergeSyntheticAccessors(merged, originalClassBytes)
    return restoreUserInterfaces(merged, originalInterfaces)
  }

  /**
   * Whether [mn] is an instance method whose whole body is `GETSTATIC <own lifted final field>` plus a
   * value return: the bytecode the JVM backend emits for a Kotlin `object`'s default `val` getter.
   *
   * [mergeStaticInitState]'s accessor lift targets file facades, where a top-level `val`'s getter is
   * `ACC_STATIC`. An `object`'s state is static too, but its getter is an ordinary instance method. If
   * it were not lifted, the instrumented copy of `object X { val y = 8.dp; @Composable val z get() = ... }`
   * would carry the fields and `<clinit>` but not `getY`: an interpreted `INVOKEVIRTUAL X.getY()` would
   * miss the overlay method table, fall through to ART's native getter and read ART's un-swapped static.
   * The reload would report success and change nothing on screen.
   *
   * The test is deliberately identical to the runtime's `ClassTable.isTrivialStaticAccessor`, which
   * `isStaticStateObjectClass` uses to decide that a verbatim object is shadow-safe, so both routes to
   * the same value agree. Any `INVOKE*`, `NEW`, branch, array op or `VarInsnNode` returns `false`; in
   * particular `this` and parameters never appear, so the lifted body cannot observe the sibling's
   * shell `<init>` carrier.
   *
   * Restricting to `ACC_FINAL` fields (a `val`, not a `var`) is essential. Setters are already rejected
   * (`PUTSTATIC`, their `VarInsnNode`s, the void return), so lifting a `var`'s getter would make reads
   * hit the overlay while writes still land on ART. The runtime declines such an object for the same
   * reason (a `var`'s setter fails `isStaticStateObjectClass`).
   */
  private fun isTrivialImmutableStaticGetter(
    mn: org.objectweb.asm.tree.MethodNode,
    originalInternalName: String,
    liftedFinalFieldNames: Set<String>,
  ): Boolean {
    if ((mn.access and Opcodes.ACC_STATIC) != 0) return false
    var sawLiftedRead = false
    var insn = mn.instructions?.first
    while (insn != null) {
      when (insn) {
        is org.objectweb.asm.tree.LabelNode, is org.objectweb.asm.tree.LineNumberNode -> Unit
        is org.objectweb.asm.tree.FieldInsnNode -> {
          if (insn.opcode != Opcodes.GETSTATIC) return false
          if (insn.owner != originalInternalName) return false
          if (insn.name !in liftedFinalFieldNames) return false
          sawLiftedRead = true
        }
        is InsnNode -> when (insn.opcode) {
          // A value return only: `RETURN` (void) would mean a setter, which must never be lifted.
          Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN,
          Opcodes.DRETURN, Opcodes.ARETURN,
          -> Unit
          else -> return false
        }
        else -> return false
      }
      insn = insn.next
    }
    return sawLiftedRead
  }

  /**
   * Lifts the static init state from [originalClassBytes] onto [siblingBytes] (the sibling, already
   * renamed to the user name): `<clinit>`, every static field `<clinit>` writes, and the default
   * property accessors (`getX`/`setX`, including a value-class-returning `getX()J`) for those fields.
   *
   * [ClassSplitter] copies user method bodies into the sibling, but not `<clinit>`, static fields or
   * default property accessors (origin `DEFAULT_PROPERTY_ACCESSOR`, not `DEFINED`; value-class getters
   * are explicitly skipped). So a `@Composable` body reading a top-level `private val Foo = Color(0x...)`
   * has the call site (`invokestatic <File>Kt.getFoo()J`, `getstatic <File>Kt.Foo` or
   * `access$getFoo$p()J`) but not the field, getter or `<clinit>`. The interpreter's method table then
   * lacks `getFoo()J`, falls through to ART, and the pre-edit DEX lacks the new `val`:
   * `NoSuchMethodError` (or `0L`, transparent black, when unknown methods are ignored). An object-typed
   * static such as `private val CardShape: Shape = RoundedCornerShape(22.dp)` would read a field nobody
   * set, because the `<clinit>` never ran on the sibling.
   *
   * CompositionLocal carve-out: a static built by `staticCompositionLocalOf`, `compositionLocalOf` or
   * `compositionLocalWithComputedDefaultOf` is identity-sensitive (`CompositionLocalProvider(LocalX
   * provides ...)` keys on the instance). Lifting `<clinit>` would create a second instance: native
   * `provides` writes to the DEX one while interpreted `.current` reads the sibling's. So if `<clinit>`
   * calls any of those factories, nothing is lifted and the field stays with ART, whose own `<clinit>`
   * is already correct. Initializers such as `Color(0x...)` or `RoundedCornerShape(22.dp)` are
   * idempotent and identity-irrelevant, so the interpreted copy is as good as the DEX one.
   *
   * The lifted getters and `<clinit>` reference `OriginalFoo.<field>`, which is this sibling after the
   * rename, so they resolve in-class once the fields are lifted too. `<clinit>`'s calls into framework
   * classes (such as `ColorKt.Color(J)J`) go through ART. Frames are copied verbatim (their type identity
   * is unchanged by the rename) and the writer uses `COMPUTE_MAXS` only, with no class loading.
   *
   * The DEX original keeps its own `<clinit>`, and the lifted copy runs interpreted on the sibling's first
   * use (re-run on swap through `ClinitGuard.reset`), so there are two independent static field sets.
   * That is fine for value `val`s; the carve-out excludes the unsafe ones.
   *
   * Returns [siblingBytes] unchanged if there is nothing to lift.
   */
  fun mergeStaticInitState(siblingBytes: ByteArray, originalClassBytes: ByteArray): ByteArray {
    val sibling = ClassNode().also { ClassReader(siblingBytes).accept(it, 0) }
    // Keep frames and debug info on the original: the lifted methods bring their own StackMapTable
    // entries (type identity unchanged by the rename), so no COMPUTE_FRAMES or class loading is needed.
    val original = ClassNode().also { ClassReader(originalClassBytes).accept(it, 0) }
    val originalInternalName = original.name
    val siblingMethodKeys = sibling.methods.mapTo(HashSet()) { it.name + it.desc }
    val siblingFieldNames = sibling.fields.orEmpty().mapTo(HashSet()) { it.name }

    val clinit = original.methods.firstOrNull { it.name == "<clinit>" }
      ?: return siblingBytes
    if ("<clinit>()V" in siblingMethodKeys) return siblingBytes

    // Carve-out: a `<clinit>` that builds an identity-sensitive CompositionLocal must not be duplicated
    // onto the sibling (see KDoc); leave the whole class to ART. The no-arg overloads desugar to
    // `compositionLocalOf$default` / `staticCompositionLocalOf$default`, so strip a trailing `$default`.
    run {
      val it = clinit.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn is org.objectweb.asm.tree.MethodInsnNode &&
          insn.name.removeSuffix("\$default") in COMPOSITION_LOCAL_FACTORY_NAMES
        ) {
          return siblingBytes
        }
      }
    }

    // Static fields `<clinit>` writes (`putstatic OriginalFoo.<f>`) that the sibling lacks: the
    // top-level `val`s it initializes.
    val writtenFieldNames = HashSet<String>().apply {
      val it = clinit.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn is org.objectweb.asm.tree.FieldInsnNode &&
          insn.opcode == Opcodes.PUTSTATIC &&
          insn.owner == originalInternalName
        ) {
          add(insn.name)
        }
      }
    }
    val staticFieldsToLift = original.fields.orEmpty().filter { fn ->
      (fn.access and Opcodes.ACC_STATIC) != 0 && fn.name in writtenFieldNames && fn.name !in siblingFieldNames
    }
    val liftedFieldNames = staticFieldsToLift.mapTo(HashSet()) { it.name }
    if (staticFieldsToLift.isEmpty()) return siblingBytes
    // The `val` (ACC_FINAL) subset: the only fields whose accessor may be lifted from an instance
    // method. See [isTrivialImmutableStaticGetter] for why mutability is the line.
    val liftedFinalFieldNames = staticFieldsToLift
      .filter { (it.access and Opcodes.ACC_FINAL) != 0 }
      .mapTo(HashSet()) { it.name }

    // Default property accessors (`getX()<t>` / `setX(<t>)V`, including mangled value-class getters) for
    // the lifted fields. Skips `access$...` / `...$default` synthetics (`mergeSyntheticAccessors` lifts
    // those afterwards, once the fields exist) and any body that touches an unlifted field of
    // `originalInternalName` (it would `NoSuchFieldError` after the merge).
    fun bodyOnlyTouchesLiftedFields(mn: org.objectweb.asm.tree.MethodNode): Boolean {
      val it = mn.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn is org.objectweb.asm.tree.FieldInsnNode &&
          insn.owner == originalInternalName &&
          insn.name !in liftedFieldNames
        ) {
          return false
        }
      }
      return true
    }
    val accessorMethods = original.methods.filter { mn ->
      // Static: a file facade's top-level `val` getter. Instance: a Kotlin `object`'s default `val`
      // getter, which reads the same static state without the ACC_STATIC bit.
      (
        (mn.access and Opcodes.ACC_STATIC) != 0 ||
          isTrivialImmutableStaticGetter(mn, originalInternalName, liftedFinalFieldNames)
        ) &&
        (mn.access and Opcodes.ACC_ABSTRACT) == 0 &&
        mn.name != "<clinit>" &&
        (mn.name + mn.desc) !in siblingMethodKeys &&
        (mn.name.startsWith("get") || mn.name.startsWith("set")) &&
        '$' !in mn.name &&
        '<' !in mn.name && // never an IR accessor name like `<get-x>` (illegal in dex format)
        !mn.desc.contains("Landroidx/compose/runtime/Composer;") && // not a @Composable getter
        bodyOnlyTouchesLiftedFields(mn) &&
        // Must actually read or write a lifted field, not just contain some field instruction. A
        // `@Composable val Foo get() = ...` getter (with a Composer parameter) that only reads other
        // classes' fields (`CardDefaults.INSTANCE`) would otherwise pass the vacuous checks above and
        // leave an un-stubbed @Composable in the sibling, which the sibling verify gate rejects.
        mn.instructions.toArray().any {
          it is org.objectweb.asm.tree.FieldInsnNode &&
            it.owner == originalInternalName && it.name in liftedFieldNames
        }
    }

    if (sibling.fields == null) sibling.fields = ArrayList()
    sibling.fields.addAll(staticFieldsToLift)
    sibling.methods.addAll(accessorMethods)
    sibling.methods.add(clinit)
    // COMPUTE_MAXS only; frames are copied verbatim (their type identity `OriginalFoo` is the sibling now).
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    sibling.accept(cw)
    return cw.toByteArray()
  }

  /**
   * Lifts the user `<init>(...)V` constructor bodies and their backing instance fields from
   * [originalClassBytes] (the dispatch-rewritten user class) onto [siblingBytes] (the sibling, already
   * renamed to the user name).
   *
   * [ClassSplitter]'s `rewriteUserClassBodies` skips `<init>` / `<clinit>`, so `<init>` never lands on
   * the sibling. For a new top-level `data class Foo(val x: Int, val s: String)` registered
   * interpreter-resident (through `extraUserClassesOutputDir`), `NEW Foo` allocates an
   * `InterpreterInstance` carrier (`Foo` is absent from ART), and the following
   * `INVOKESPECIAL Foo.<init>(IL...)V` reaches [StackInterpreter.invokeWithReceiver], which fails with
   * `IllegalStateException: interp <init>: ... not in methodTable`. Lifting the constructor (with the
   * instance fields it writes) lets the interpreter dispatch into it. Frames carry over verbatim: the
   * only owner reference in the body is `OriginalFoo`, which is the sibling after [renameClass], and the
   * `COMPUTE_MAXS`-only writer needs no class loading.
   *
   * Carve-outs (each leaves the sibling unchanged, so a new class that hits one still fails loudly with
   * `not in methodTable` instead of a verifier error):
   *
   *  1. The super-init must be `java/lang/Object.<init>()V`. The sibling extends `Object`
   *     (`buildInterpShell`), so a lifted constructor calling `Bar.<init>(...)V` would fail verification.
   *     This covers data classes and plain classes without an explicit superclass and rejects
   *     `class Foo : Bar(x)`; existing classes are on ART and never take this path.
   *  2. Every field the body reads or writes on `OriginalFoo` must exist as an instance field on the
   *     original (or already be on the sibling); those fields are lifted.
   *  3. Every method the body calls must resolve on the merged sibling or on another class. A call to a
   *     `private` helper the sibling lacks (and that `mergeSyntheticAccessors` would not lift) would
   *     `NoSuchMethodError`, so such constructors are skipped. The common calls
   *     (`Intrinsics.checkNotNullParameter`, `Object.<init>()V`, `PUTFIELD self.<f>`) all resolve.
   *  4. Existing `<init>` keys are not trampled, except that a user-declared `<init>()V` replaces the
   *     synthetic no-arg shell from `buildInterpShell` (the user's constructor is the source of truth).
   *
   * Existing classes are unaffected. An instrumented class already on ART before the reload keeps its
   * `<init>` there: `StackInterpreter.NEW` finds the ART class, allocates an `UninitializedToken`, and
   * the `INVOKESPECIAL <init>` runs `Constructor.newInstance` against the real class without consulting
   * the sibling. The lifted constructor is then harmless dead weight.
   *
   * Returns [siblingBytes] unchanged if there is nothing to lift.
   */
  fun mergeUserCtors(siblingBytes: ByteArray, originalClassBytes: ByteArray): ByteArray {
    val sibling = ClassNode().also { ClassReader(siblingBytes).accept(it, 0) }
    // Keep frames and debug info on the original: the lifted constructor brings its own StackMapTable
    // entries, so no COMPUTE_FRAMES or class loading is needed.
    val original = ClassNode().also { ClassReader(originalClassBytes).accept(it, 0) }
    val originalInternalName = original.name
    val siblingMethodKeys = sibling.methods.mapTo(HashSet()) { it.name + it.desc }
    val siblingFieldNames = sibling.fields.orEmpty().mapTo(HashSet()) { it.name }

    // User `<init>` candidates on the original. The synthetic no-arg shell on the sibling stays keyed
    // `<init>()V`; a user-declared no-arg `<init>()V` may replace it (carve-out 4).
    val candidateCtors = original.methods.filter { it.name == "<init>" }
    if (candidateCtors.isEmpty()) return siblingBytes

    // Instance fields on the original (name to FieldNode), for the lift.
    val originalInstanceFields = original.fields.orEmpty()
      .filter { (it.access and Opcodes.ACC_STATIC) == 0 }
      .associateBy { it.name }
    // Methods on the original (name+desc), for the "body calls a method of the original" check.
    val originalMethodKeys = original.methods.mapTo(HashSet()) { it.name + it.desc }

    val ctorsToLift = mutableListOf<org.objectweb.asm.tree.MethodNode>()
    val fieldsToLiftNames = LinkedHashSet<String>()

    for (ctor in candidateCtors) {
      // Carve-out 4: a user `<init>()V` with the same key as the synthetic shell is allowed (the user's
      // wins). Any other clash is skipped (the shell is the only `<init>` on the sibling before the merge).
      val key = ctor.name + ctor.desc
      if (key != "<init>()V" && key in siblingMethodKeys) continue

      // Carve-out 1: the first INVOKESPECIAL `<init>` must target Object.<init>()V. (The JVMS guarantees
      // a super or this constructor call before any PUTFIELD.)
      var superInitOk = false
      var superInitFound = false
      run {
        val it = ctor.instructions.iterator()
        while (it.hasNext()) {
          val insn = it.next()
          if (insn is MethodInsnNode &&
            insn.opcode == Opcodes.INVOKESPECIAL &&
            insn.name == "<init>"
          ) {
            superInitFound = true
            if (insn.owner == "java/lang/Object" && insn.desc == "()V") superInitOk = true
            break
          }
        }
      }
      if (!superInitFound || !superInitOk) continue

      // Carve-outs 2 and 3: collect every field of the original the body references (to lift), and reject
      // any call to a method of the original that is neither on the sibling nor liftable later.
      // `access$...` / `...$default` statics and other methods of the original are accepted, as are calls
      // to other classes.
      var bodyOk = true
      val bodyFieldRefs = LinkedHashSet<String>()
      run {
        val it = ctor.instructions.iterator()
        while (it.hasNext()) {
          val insn = it.next()
          when (insn) {
            is org.objectweb.asm.tree.FieldInsnNode -> {
              if (insn.owner == originalInternalName) {
                bodyFieldRefs.add(insn.name)
              }
            }
            is MethodInsnNode -> {
              // Allowed: the super-init, calls to other classes, methods already on the sibling, and
              // `access$...` / `...$default` statics (lifted later by mergeSyntheticAccessors).
              if (insn.opcode == Opcodes.INVOKESPECIAL && insn.name == "<init>" &&
                insn.owner == "java/lang/Object"
              ) {
                // Super-init, checked above.
              } else if (insn.owner != originalInternalName) {
                // Another class: ART resolves it.
              } else if ((insn.name + insn.desc) in siblingMethodKeys) {
                // Already on the sibling.
              } else if (insn.name.startsWith("access$") ||
                insn.name.endsWith("\$default") ||
                (insn.name + insn.desc) in originalMethodKeys
              ) {
                // mergeSyntheticAccessors lifts the forwarders later. A plain method of the original is
                // accepted on a best-effort basis: if it is still missing at runtime the interpreter fails
                // loudly with NoSuchMethodError. Tighten to the forwarder name patterns if that happens.
              } else {
                bodyOk = false
              }
            }
          }
        }
      }
      if (!bodyOk) continue

      // Every referenced field must exist on the original as an instance field (or already be on the
      // sibling). A reference to a field missing from the original, which a well-formed `<init>` never
      // has, is a hard skip: lifting it would `NoSuchFieldError` at runtime.
      var fieldsOk = true
      for (fname in bodyFieldRefs) {
        if (fname in siblingFieldNames) continue
        if (originalInstanceFields[fname] == null) {
          fieldsOk = false
          break
        }
        fieldsToLiftNames.add(fname)
      }
      if (!fieldsOk) continue

      ctorsToLift.add(ctor)
    }

    if (ctorsToLift.isEmpty()) return siblingBytes

    // Default instance property accessors (`getX()<t>` / `setX(<t>)V`) for the lifted fields: reading
    // `dataInstance.label` compiles to `INVOKEVIRTUAL getLabel()<t>`, which must resolve in the sibling's
    // method table; for a new data class the on-device DEX has no such class to fall back to. Default
    // getters have origin `DEFAULT_PROPERTY_ACCESSOR`, which `ClassSplitter.shouldRewrite` does not copy,
    // so this ASM pass fills the gap.
    //
    // Same filter shape as mergeStaticInitState's static accessors:
    //  - instance method, not abstract, not `<init>` / `<clinit>`;
    //  - named `get...` / `set...` without `$` (the `access$...` / `...$default` forwarders belong to
    //    `mergeSyntheticAccessors`);
    //  - touches only lifted instance fields of the original (else `NoSuchFieldError`);
    //  - not already on the sibling;
    //  - contains at least one `FieldInsnNode` (rules out an unrelated `getX()` utility).
    val liftedFieldNames = fieldsToLiftNames + siblingFieldNames
    fun instanceAccessorBodyOnlyTouchesLiftedFields(mn: org.objectweb.asm.tree.MethodNode): Boolean {
      val it = mn.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn is org.objectweb.asm.tree.FieldInsnNode &&
          insn.owner == originalInternalName &&
          insn.name !in liftedFieldNames
        ) {
          return false
        }
      }
      return true
    }
    val defaultInstanceAccessors = original.methods.filter { mn ->
      (mn.access and Opcodes.ACC_STATIC) == 0 &&
        (mn.access and Opcodes.ACC_ABSTRACT) == 0 &&
        mn.name != "<init>" &&
        mn.name != "<clinit>" &&
        (mn.name + mn.desc) !in siblingMethodKeys &&
        (mn.name.startsWith("get") || mn.name.startsWith("set")) &&
        '$' !in mn.name &&
        // Never an IR accessor name like `<get-x>`: illegal in the dex format, and the sibling's own
        // copies are JVM-named.
        '<' !in mn.name &&
        // Same exclusion as the static accessor filter: a `@Composable val Foo get() = ...` that only reads
        // other classes' fields would pass the weak checks and leave an un-stubbed @Composable in the
        // sibling, which `VerifyComposableSiblingTask` rejects. Custom-bodied accessors are siblinged
        // and stubbed by the IR side, so any accessor reaching here was left native on purpose.
        !mn.desc.contains("Landroidx/compose/runtime/Composer;") &&
        instanceAccessorBodyOnlyTouchesLiftedFields(mn) &&
        mn.instructions.toArray().any { it is org.objectweb.asm.tree.FieldInsnNode }
    }

    // Lift the fields first (so the lifted constructors' PUTFIELDs resolve), then the constructors. The
    // synthetic shell `<init>()V` is removed only when a user `<init>()V` is lifted (carve-out 4).
    val liftingUserNoArgCtor = ctorsToLift.any { it.name + it.desc == "<init>()V" }
    if (liftingUserNoArgCtor) {
      sibling.methods.removeAll { it.name + it.desc == "<init>()V" }
    }
    if (sibling.fields == null) sibling.fields = ArrayList()
    for (fname in fieldsToLiftNames) {
      val f = originalInstanceFields[fname] ?: continue
      sibling.fields.add(f)
    }
    sibling.methods.addAll(ctorsToLift)
    sibling.methods.addAll(defaultInstanceAccessors)

    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    sibling.accept(cw)
    return cw.toByteArray()
  }

  /**
   * Lifts instance fields independently of the constructor lift.
   *
   * [mergeUserCtors]'s carve-out 1 refuses to lift a new subclass's `<init>` whose super-init is not
   * `java/lang/Object.<init>()V` (for example `class RadialEmitter : Emitter` calling
   * `Emitter.<init>(LConfig;)V`); on the `Object`-extending shell that would fail verification, so the
   * carve-out must stay. As a side effect, a backing private instance field (such as
   * `private val spokes: Int = cfg.spokeCount`) is never lifted, because [mergeUserCtors] lifts fields
   * only with the constructor that writes them, [copyUserFieldsToSibling] skips initializers that read
   * constructor parameters, and [mergeStaticInitState] lifts only static fields. Yet the sibling's
   * constructor helper (`hotswanInit...`) writes the field and a surviving method body reads it through
   * `INVOKESTATIC <class>.access$getSpokes$p(L<class>;)I`. [mergeSyntheticAccessors] then drops that
   * accessor (the field is missing), the interpreter falls through to ART, and the new class is absent
   * from the DEX: `ClassNotFoundException`.
   *
   * This pass lifts an instance field of the original onto the sibling when a sibling method body
   * references it, a sibling constructor or constructor helper writes it, and the sibling does not have
   * it yet. It lifts no `<init>`, so carve-out 1's protection is untouched, and once the field exists
   * [mergeSyntheticAccessors] lifts `access$getSpokes$p` normally. Classes already on ART never reach
   * this path; for them the lifted field is harmless. Field types are unchanged by the rename, so the
   * copied [FieldNode] is valid verbatim and the `COMPUTE_MAXS`-only writer needs no class loading.
   *
   * Returns [siblingBytes] unchanged if there is nothing to lift.
   */
  fun mergeNewSubclassInstanceFields(siblingBytes: ByteArray, originalClassBytes: ByteArray): ByteArray {
    val sibling = ClassNode().also { ClassReader(siblingBytes).accept(it, 0) }
    val original = ClassNode().also { ClassReader(originalClassBytes).accept(it, ClassReader.SKIP_FRAMES) }
    val siblingInternalName = sibling.name
    val originalInternalName = original.name
    val siblingFieldNames = sibling.fields.orEmpty().mapTo(HashSet()) { it.name }

    // Instance fields on the original (name to FieldNode). Static state belongs to [mergeStaticInitState];
    // constructor-lifted fields are already on the sibling and skipped below.
    val originalInstanceFields = original.fields.orEmpty()
      .filter { (it.access and Opcodes.ACC_STATIC) == 0 }
      .associateBy { it.name }
    if (originalInstanceFields.isEmpty()) return siblingBytes

    // (a) every instance field a sibling method body reads or writes through a FieldInsnNode owned by
    //     the sibling (the original name; [renameClass] already ran);
    // (b) every field a sibling `<init>` / constructor helper writes (`PUTFIELD sibling.<f>`).
    // A field is lifted only if it is in both sets, so no lifted field stays default-zero or unused.
    val referencedBySibling = HashSet<String>()
    val writtenBySiblingInit = HashSet<String>()
    for (mn in sibling.methods) {
      val isCtorLike = mn.name == "<init>" || mn.name == "<clinit>" ||
        mn.name.startsWith("hotswanInit")
      val it = mn.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn !is org.objectweb.asm.tree.FieldInsnNode) continue
        if (insn.owner != siblingInternalName) continue
        referencedBySibling.add(insn.name)
        if (isCtorLike &&
          (insn.opcode == Opcodes.PUTFIELD || insn.opcode == Opcodes.PUTSTATIC)
        ) {
          writtenBySiblingInit.add(insn.name)
        }
      }
    }
    if (referencedBySibling.isEmpty()) return siblingBytes

    val fieldsToLift = ArrayList<org.objectweb.asm.tree.FieldNode>()
    for ((fname, fnode) in originalInstanceFields) {
      if (fname in siblingFieldNames) continue // already present (ctor-lift / IR pipeline)
      if (fname !in referencedBySibling) continue // no surviving sibling body needs it
      if (fname !in writtenBySiblingInit) continue // not populated by a sibling ctor body
      fieldsToLift.add(fnode)
    }
    if (fieldsToLift.isEmpty()) return siblingBytes

    if (sibling.fields == null) sibling.fields = ArrayList()
    sibling.fields.addAll(fieldsToLift)

    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    sibling.accept(cw)
    return cw.toByteArray()
  }

  /**
   * @return `true` if [bytes] is a `.class` file whose direct superclass is in
   *   [COROUTINE_IMPL_PARENTS_INTERNAL], i.e. a coroutine implementation class to rewrite.
   */
  fun isCoroutineImplSubclass(bytes: ByteArray): Boolean {
    val sup = readSuperName(bytes) ?: return false
    return sup in COROUTINE_IMPL_PARENTS_INTERNAL
  }

  /**
   * `true` if [bytes] is a class inside a non-private inline function: kotlinc sets `METADATA_PUBLIC_ABI_FLAG`
   * (`1 shl 7`) in `@kotlin.Metadata(xi)` for it, and the inliner copies its methods into each call site's own class
   * and clears the flag there. Rewriting such a template leaks the rewrite into every caller compiled against it,
   * where it dispatches to the template's name with the caller's object (#46).
   */
  fun isInlineTemplate(bytes: ByteArray): Boolean {
    var extraInt = 0
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? =
          if (descriptor != KOTLIN_METADATA_DESCRIPTOR) {
            null
          } else {
            object : AnnotationVisitor(Opcodes.ASM9) {
              override fun visit(name: String?, value: Any?) {
                if (name == "xi" && value is Int) extraInt = value
              }
            }
          }
      },
      ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
    )
    return extraInt and METADATA_PUBLIC_ABI_FLAG != 0
  }

  private const val KOTLIN_METADATA_DESCRIPTOR: String = "Lkotlin/Metadata;"
  private const val METADATA_PUBLIC_ABI_FLAG: Int = 1 shl 7

  /**
   * @return `true` if [internalName] is a Compose hoisted-lambda holder class
   *   (`<pkg>/ComposableSingletons$<File>Kt`). The Compose compiler creates these for capture-free
   *   `@Composable {}` lambdas (a `Crossfade { ... }` content lambda, an `item { ... }` in `LazyColumn`,
   *   a preview body, ...): each body is hoisted into a `private static final ...$lambda$<idx>(...)` method,
   *   and a `ComposableLambdaImpl` (in the `lambda$<keyHash>` static field) wraps it through a
   *   LambdaMetafactory `MethodHandle`. Kotlin 2.3/2.4 build that instance in `<clinit>`, Kotlin 2.5 in the
   *   field's getter on first read.
   *
   * Used by [hoistedLambdaBodyMethods] to find the bodies to rewrite into `Interpreter.dispatch(...)`
   * stubs, so capture-free lambda bodies hot-reload.
   */
  fun isComposableSingletonsClass(internalName: String): Boolean {
    val csIdx = internalName.lastIndexOf("ComposableSingletons$")
    if (csIdx < 0) return false
    // The marker must be the base class name segment `ComposableSingletons$<File>Kt` (no further `$`).
    // Older Kotlin/Compose emitted nested holders like `...ComposableSingletons$<File>Kt$lambda$1$1`;
    // in 2.3+ the bodies are static methods on the base class. Nested names are refused to keep the
    // rewrite surface predictable.
    val afterCs = internalName.substring(csIdx + "ComposableSingletons$".length)
    return '$' !in afterCs
  }

  /**
   * Hoisted-lambda body methods on a [ComposableSingletons class][isComposableSingletonsClass]: the
   * `private static final ...$lambda$<idx>(...)` methods holding the user's `@Composable {}` lambda content.
   * Returns `name + desc` strings, the input format of [rewriteMethodBodiesToDispatch].
   *
   * Filter:
   *  - `ACC_PRIVATE | ACC_STATIC`: the public getters (`getLambda$<N>$<accessor>`, public final instance
   *    methods) and `<clinit>` (package-private static) do not have both flags, so this alone is a strong
   *    discriminator;
   *  - the name contains `$lambda$`, the JVM backend's lambda-body infix. The part before it is the
   *    declaration the lambda sat in, which Compose changed: `lambda_<keyHash>$lambda$<idx>` through Kotlin 2.4
   *    (the field initializer), `_get_lambda_<keyHash>_$lambda$<idx>` on 2.5 (the lazy getter). A negative
   *    hash adds a `_` (`lambda__724216976$lambda$0`), and nested suffixes (`...$lambda$0$1$0`) are lambdas
   *    inside the outer hoisted one, such as an `onClick = { ... }`, which benefit from the same rewrite;
   *  - `<init>` / `<clinit>` are excluded defensively.
   *
   * The prefix is deliberately not matched. A body this misses runs its DEX bytecode whenever ART built the
   * lambda instance, and an edit inside it then renders stale with no message. A `startsWith("lambda")` test
   * missed every body on Kotlin 2.5, and a lambda a native caller read first (a generic composable, which gets
   * no sibling) stayed stale on the emulator. Every private static lambda body on the holder is user lambda
   * content that the rewrite serves.
   *
   * Header-only parse (`SKIP_CODE | SKIP_DEBUG | SKIP_FRAMES`).
   */
  fun hoistedLambdaBodyMethods(bytes: ByteArray): Set<String> {
    val cn = ClassNode()
    ClassReader(bytes).accept(cn, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    val out = LinkedHashSet<String>()
    val mask = Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC
    for (mn in cn.methods) {
      if ((mn.access and mask) != mask) continue
      if (mn.name == "<init>" || mn.name == "<clinit>") continue
      if ("\$lambda\$" !in mn.name) continue
      out += mn.name + mn.desc
    }
    return out
  }

  /**
   * Coroutine state-machine parent classes (internal names). Kotlin's coroutine codegen emits subclasses
   * with one of these as the direct superclass:
   *  - `SuspendLambda`: a `suspend (...) -> X` lambda;
   *  - `RestrictedSuspendLambda`: `sequence { ... }` / `iterator { ... }`;
   *  - `ContinuationImpl`: a `suspend fun foo()` state-machine continuation;
   *  - `BaseContinuationImpl`: a raw continuation (rare in user code).
   */
  val COROUTINE_IMPL_PARENTS_INTERNAL: Set<String> = setOf(
    "kotlin/coroutines/jvm/internal/SuspendLambda",
    "kotlin/coroutines/jvm/internal/RestrictedSuspendLambda",
    "kotlin/coroutines/jvm/internal/ContinuationImpl",
    "kotlin/coroutines/jvm/internal/BaseContinuationImpl",
  )

  /**
   * `name + desc` of `invokeSuspend`, the state-machine entry every coroutine implementation class
   * overrides. `create` / `invoke` descriptors vary by lambda arity (plus the erased `FunctionN.invoke`
   * bridge), so those are matched by name.
   */
  const val INVOKE_SUSPEND_NAME_DESC = "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;"

  /**
   * The `name + desc` of every method on the coroutine implementation class [bytes] whose body the shim
   * rewrite replaces with `Interpreter.dispatch(...)`:
   *  - `invokeSuspend(Object)Object`, the state machine;
   *  - every concrete `create(...)` override (returns a fresh continuation with the captured values set);
   *  - every concrete `invoke(...)` override and the erased `FunctionN.invoke` bridge.
   * Rewriting all three makes an edit to the lambda's captured variables (which changes `create`'s field
   * assignments) hot-reload too, not only an edit to the suspending body. Abstract methods are skipped.
   * Header-only parse.
   */
  fun coroutineRewriteTargets(bytes: ByteArray): Set<String> {
    val cn = ClassNode()
    ClassReader(bytes).accept(cn, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    val targets = LinkedHashSet<String>()
    for (mn in cn.methods) {
      if ((mn.access and Opcodes.ACC_ABSTRACT) != 0) continue
      when (mn.name) {
        "invokeSuspend", "create", "invoke" -> targets += mn.name + mn.desc
      }
    }
    return targets
  }

  /** Internal name of the runtime's `Interpreter` Kotlin `object`. */
  internal const val INTERPRETER_OWNER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"

  /**
   * JVM descriptor of the `@JvmStatic Interpreter.dispatch(internalName: String, nameAndDesc: String,
   * args: Array<Any?>): Any?` facade. `@JvmStatic` makes it a `public static` method on `Interpreter`,
   * so `INVOKESTATIC` resolves it.
   */
  private const val DISPATCH_DESC = "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"

  /**
   * Rewrites the body of each method in [targetMethods] on the class in [bytes] to a single
   * `Interpreter.dispatch(<internalName>, <nameAndDesc>, <argsArray>) [as <returnType>]` call. This is
   * the IR phase's in-place rewrite done at the ASM layer, needed because coroutine implementation
   * classes do not exist yet when the `IrGenerationExtension` runs (K2's coroutine lowering emits them
   * later).
   *
   * The args array packs every parameter in declaration order, with `this` (slot 0) first for an
   * instance method (the `arrayOf(this, p0, p1, ...)` shape). Primitives are boxed for `Object[]`
   * storage.
   *
   * Return handling:
   *  - `V`: pop the dispatch result, `return`;
   *  - reference: `checkcast`, `areturn`;
   *  - primitive: `checkcast` to the boxed wrapper, unbox (`intValue()` etc.), primitive return.
   *
   * No `COMPUTE_FRAMES` (see [renameClass]): the new body is linear (no branches, no try-catch), so it
   * needs no StackMapTable frames. Existing frame nodes, try-catch blocks and local variable tables are
   * cleared and `maxStack` / `maxLocals` set here; the writer uses `COMPUTE_MAXS` only, so other
   * methods keep their frames.
   *
   * @param bytes the `.class` bytes
   * @param targetMethods the `name + desc` strings whose bodies to rewrite
   *   (e.g. `{"invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;"}`)
   * @return the rewritten `.class` bytes, or [bytes] unchanged if none of [targetMethods] is present.
   */
  fun rewriteMethodBodiesToDispatch(
    bytes: ByteArray,
    targetMethods: Set<String>,
  ): ByteArray {
    val cn = ClassNode()
    ClassReader(bytes).accept(cn, 0)
    val internalName = cn.name
    var rewroteAny = false
    for (mn in cn.methods) {
      val nameAndDesc = mn.name + mn.desc
      if (nameAndDesc !in targetMethods) continue
      val isStatic = (mn.access and Opcodes.ACC_STATIC) != 0
      val argTypes = Type.getArgumentTypes(mn.desc)
      val returnType = Type.getReturnType(mn.desc)

      // Build the new body.
      val il = InsnList()
      // ldc <internalName>
      il.add(LdcInsnNode(internalName))
      // ldc <nameAndDesc>
      il.add(LdcInsnNode(nameAndDesc))
      // Compute the args-array length: this (if instance) + all declared params.
      val argCount = (if (isStatic) 0 else 1) + argTypes.size
      il.add(pushInt(argCount))
      il.add(TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"))
      // Pack each arg.
      var slot = 0
      var idx = 0
      if (!isStatic) {
        // dup; iconst_0; aload_0; aastore
        il.add(InsnNode(Opcodes.DUP))
        il.add(pushInt(idx))
        il.add(VarInsnNode(Opcodes.ALOAD, 0))
        il.add(InsnNode(Opcodes.AASTORE))
        slot = 1
        idx = 1
      }
      for (t in argTypes) {
        il.add(InsnNode(Opcodes.DUP))
        il.add(pushInt(idx))
        // load + box
        il.add(VarInsnNode(t.getOpcode(Opcodes.ILOAD), slot))
        boxIfPrimitive(t)?.let { il.add(it) }
        il.add(InsnNode(Opcodes.AASTORE))
        slot += t.size
        idx += 1
      }
      // invokestatic Interpreter.dispatch
      il.add(
        MethodInsnNode(
          Opcodes.INVOKESTATIC,
          INTERPRETER_OWNER,
          "dispatch",
          DISPATCH_DESC,
          false,
        ),
      )
      // Return-type handling.
      var maxStack = 6 + argTypes.size // generous; recomputed by COMPUTE_MAXS anyway
      when (returnType.sort) {
        Type.VOID -> {
          il.add(InsnNode(Opcodes.POP))
          il.add(InsnNode(Opcodes.RETURN))
        }
        Type.OBJECT, Type.ARRAY -> {
          il.add(TypeInsnNode(Opcodes.CHECKCAST, returnType.internalName))
          il.add(InsnNode(Opcodes.ARETURN))
        }
        else -> {
          // primitive: checkcast to boxed wrapper, unbox, primitive return
          val boxed = boxedInternalName(returnType)
          val (unboxName, unboxDesc) = unboxAccessor(returnType)
          il.add(TypeInsnNode(Opcodes.CHECKCAST, boxed))
          il.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, boxed, unboxName, unboxDesc, false))
          il.add(InsnNode(returnType.getOpcode(Opcodes.IRETURN)))
        }
      }
      mn.instructions = il
      mn.tryCatchBlocks?.clear()
      mn.localVariables?.clear()
      // Local-variable type annotations (JSR-308) hold `start`/`end` labels into the old instruction list,
      // which ClassWriter cannot serialize once `instructions` is replaced, so clear them too.
      mn.visibleLocalVariableAnnotations = null
      mn.invisibleLocalVariableAnnotations = null
      // The new list has no LabelNode/LineNumberNode/FrameNode, so nothing else needs stripping.
      mn.maxStack = maxStack
      // maxLocals: slot count of the parameters (this + args). COMPUTE_MAXS recomputes it; this is a floor.
      mn.maxLocals = slot
      rewroteAny = true
    }
    if (!rewroteAny) return bytes
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cn.accept(cw)
    return cw.toByteArray()
  }

  private fun pushInt(v: Int) = when {
    v in -1..5 -> InsnNode(Opcodes.ICONST_0 + v)
    v in Byte.MIN_VALUE..Byte.MAX_VALUE -> IntInsnNode(Opcodes.BIPUSH, v)
    v in Short.MIN_VALUE..Short.MAX_VALUE -> IntInsnNode(Opcodes.SIPUSH, v)
    else -> LdcInsnNode(v)
  }

  private fun boxIfPrimitive(t: Type): MethodInsnNode? = when (t.sort) {
    Type.BOOLEAN -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
    Type.BYTE -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false)
    Type.CHAR -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false)
    Type.SHORT -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false)
    Type.INT -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
    Type.LONG -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false)
    Type.FLOAT -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false)
    Type.DOUBLE -> MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false)
    else -> null
  }

  private fun boxedInternalName(t: Type): String = when (t.sort) {
    Type.BOOLEAN -> "java/lang/Boolean"
    Type.BYTE -> "java/lang/Byte"
    Type.CHAR -> "java/lang/Character"
    Type.SHORT -> "java/lang/Short"
    Type.INT -> "java/lang/Integer"
    Type.LONG -> "java/lang/Long"
    Type.FLOAT -> "java/lang/Float"
    Type.DOUBLE -> "java/lang/Double"
    else -> error("not a primitive: $t")
  }

  private fun unboxAccessor(t: Type): Pair<String, String> = when (t.sort) {
    Type.BOOLEAN -> "booleanValue" to "()Z"
    Type.BYTE -> "byteValue" to "()B"
    Type.CHAR -> "charValue" to "()C"
    Type.SHORT -> "shortValue" to "()S"
    Type.INT -> "intValue" to "()I"
    Type.LONG -> "longValue" to "()J"
    Type.FLOAT -> "floatValue" to "()F"
    Type.DOUBLE -> "doubleValue" to "()D"
    else -> error("not a primitive: $t")
  }
}
