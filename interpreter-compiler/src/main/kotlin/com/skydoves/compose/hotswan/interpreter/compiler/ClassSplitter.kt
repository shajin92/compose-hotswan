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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.backend.jvm.lower.getFileClassInfo
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.addConstructor
import org.jetbrains.kotlin.ir.builders.declarations.addField
import org.jetbrains.kotlin.ir.builders.declarations.addFunction
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallOp
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irNotEquals
import org.jetbrains.kotlin.ir.builders.irReturnUnit
import org.jetbrains.kotlin.ir.builders.irSetField
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.declarations.IrAnonymousInitializer
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationContainer
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrCallableReference
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrInstanceInitializerCall
import org.jetbrains.kotlin.ir.expressions.IrRichFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrDelegatingConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrInstanceInitializerCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.copyParametersFrom
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.isAnonymousObject
import org.jetbrains.kotlin.ir.util.isFakeOverride
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.validation.IrValidatorConfig
import org.jetbrains.kotlin.ir.validation.validateIr
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.isJvm

/**
 * Splits user classes into a dispatch stub and an `_INTERP` sibling so their method bodies can be
 * hot-reloaded through the interpreter.
 *
 *  - [rewriteUserClassBodies] replaces each eligible method body in place with a single
 *    `Interpreter.dispatch(...)` call. The class FQN, supertype and shape are unchanged; only bodies
 *    change. The original bodies are kept in [originalBodies].
 *  - [emitInterpSiblings] builds a top-level `Foo_INTERP` class for each user class `Foo` and copies the
 *    original method bodies and field initializers into it. The sibling is IR-phase synthetic and
 *    invisible to FIR, so no annotation processor ever sees it; its `.class` file is routed to
 *    `build/hotswan-v2/interp/` instead of the APK DEX.
 *  - Both outputs are deterministic: two clean builds produce identical `.class` bytes.
 *
 * A class counts as user code when its FQN does not start with one of [FRAMEWORK_PREFIXES]. The list is
 * conservative: skipping a user class that happens to live in a framework package is cheaper than
 * splitting a library class and breaking the build. Other packages can be excluded with
 * `hotSwanCompiler { exclude(...) }`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class ClassSplitter(
  private val pluginContext: IrPluginContext,
  /**
   * FQN patterns whose matching classes bypass the split entirely (no rewrite, no sibling):
   *  - `com.foo.**` matches any FQN starting with `com.foo.`
   *  - `com.foo.*` matches a single segment under `com.foo` (no further dots)
   *  - anything else is an exact match
   *
   * Classes annotated `@HotPathArt` bypass the split as well.
   */
  private val excludePatterns: List<String> = emptyList(),
  /**
   * When `true`, top-level Kotlin `object` declarations are admitted into `_INTERP` sibling
   * instrumentation. When `false`, objects are rejected by the `kind != CLASS` check and the output is
   * byte-identical to a build without this option. Companions stay excluded either way (the
   * `parent !is IrFile` gate), as do interfaces, enums and annotation classes.
   */
  private val instrumentObjects: Boolean = false,
  /** Keep each rewritten method's compiled body reachable behind its stub; see [keepCompiledBodiesBehindStubs]. */
  private val keepCompiledBodies: Boolean = true,
) {

  private val dispatchBuilder: DispatchBodyBuilder by lazy { DispatchBodyBuilder(pluginContext) }

  /**
   * Each stub [rewriteUserClassBodies] installed, with its owner's internal name. Insertion-ordered, so the twins
   * are appended in source order and the class bytes are the same from one compile to the next.
   */
  private val installedStubs = LinkedHashMap<IrSimpleFunction, Pair<IrBody, String>>()

  /**
   * Every user class the splitter could not safely sibling (a throw inside this extension, or IR the
   * backend would reject) is recorded here instead of failing the build. [InterpreterIrGenerationExtension]
   * drains it into `skipped-patterns.json` and one `INFO` line per skip. A skipped class is left
   * byte-identical to the native build (rewritten bodies restored, no sibling), so it still runs from its
   * real class but is not hot-reloadable. Empty when every class succeeds.
   */
  val skipRecords: MutableList<SkipRecord> = mutableListOf()

  /**
   * Original bodies captured by [rewriteUserClassBodies] before each body is replaced with a dispatch
   * stub; [emitInterpSiblings] copies them into the siblings. A plain [HashMap] is enough because the
   * splitter lives for one `IrGenerationExtension.generate(...)` call and rewrite + emit run back to back
   * inside it.
   */
  internal val originalBodies: MutableMap<IrSimpleFunction, IrBody> = HashMap()

  /**
   * @return list of user-defined `IrClass` nodes in [moduleFragment], filtered
   * via [FRAMEWORK_PREFIXES]. Read-only: does not mutate IR.
   */
  fun collectUserClasses(moduleFragment: IrModuleFragment): List<IrClass> {
    val collected = mutableListOf<IrClass>()
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }
      override fun visitClass(declaration: IrClass) {
        val fqn = declaration.fqNameWhenAvailable?.asString()
        if (fqn != null && !isFrameworkClass(fqn)) {
          collected += declaration
        } else if (fqn != null) {
          // A user class in a framework-prefixed package is dropped before it becomes a candidate, so
          // nothing else would report it as unreloadable. Record it here.
          recordIneligibility(declaration, SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX)
        }
        // Recurse into nested classes. A user class nested in a framework class is rare, but the walk is
        // cheap.
        declaration.acceptChildrenVoid(this)
      }
    }
    moduleFragment.acceptChildrenVoid(visitor)
    return collected
  }

  /**
   * Rewrites every eligible top-level and user-class method body in place into a dispatch stub built by
   * [DispatchBodyBuilder], stashing the original body in [originalBodies]. Eligibility is decided by
   * [shouldRewrite]; a class is only touched when [emitInterpSiblings] will also emit its sibling.
   *
   * @return counters the caller logs to show what the filter picked up.
   */
  fun rewriteUserClassBodies(moduleFragment: IrModuleFragment): RewriteStats {
    var seenClasses = 0
    var seenMethods = 0
    var rewrittenMethods = 0
    var skippedMethods = 0

    // Per file: (a) top-level functions, which the JVM backend moves into the `<File>Kt` facade class;
    // (b) class declarations, including nested ones.
    for (file in moduleFragment.files) {
      // (a) Top-level functions → synthetic file facade class
      val topLevelFns = splittableFunctionsOf(file.declarations)
      val packageFqn = file.packageFqName.asString()
      val fileClassFqn = "$packageFqn.${fileFacadeSimpleName(file)}"
      // An excluded or framework-packaged file facade loses top-level @Composable reload entirely, so it
      // is recorded here, with the same condition as the admission check below.
      //
      // `any { shouldRewrite(it) }`, not `isNotEmpty()`: the skip is only attributed to the build config
      // when the file holds a function this pass would otherwise have rewritten. Operand order matters:
      // `shouldRewrite` can traverse a body several times, while the cheap left-hand test is false for
      // nearly every file.
      if ((isFrameworkClass("$packageFqn.") || matchesAnyPattern(fileClassFqn, excludePatterns)) &&
        topLevelFns.any { shouldRewrite(it) }
      ) {
        recordFacadeIneligibility(
          file,
          if (matchesAnyPattern(fileClassFqn, excludePatterns)) {
            SkipReasonCode.EXCLUDED_FILE_FACADE
          } else {
            SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX
          },
        )
      }
      if (topLevelFns.isNotEmpty() &&
        !isFrameworkClass("$packageFqn.") &&
        !matchesAnyPattern(fileClassFqn, excludePatterns)
      ) {
        val fileClassInternalName = fileFacadeInternalName(file)
        seenClasses += 1
        for (fn in topLevelFns) {
          seenMethods += 1
          if (!shouldRewrite(fn)) {
            skippedMethods += 1
            recordGenericDeclarationSkipIfGeneric(fileClassInternalName, fn)
            recordEscapingLocalClassSkipIfEscaping(fileClassInternalName, fn)
            continue
          }
          fn.body?.let { originalBodies.putIfAbsent(fn, it) }
          fn.body = dispatchBuilder.buildDispatchBody(
            fn = fn,
            internalName = fileClassInternalName,
            nameAndDesc = JvmDescriptors.jvmNameAndDescOf(fn),
          ).also { installedStubs[fn] = it to fileClassInternalName }
          rewrittenMethods += 1
        }
      }

      // (b) IrClass declarations on this file + nested recursion
      val classVisitor = object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
          element.acceptChildrenVoid(this)
        }
        override fun visitClass(declaration: IrClass) {
          val fqn = declaration.fqNameWhenAvailable?.asString()
          // Only rewrite a class's bodies when [emitInterpSiblings] will also emit its `_INTERP` sibling;
          // otherwise the stub has no target and the screen blanks at first paint with "class '…' not
          // registered". Classes `shouldEmitSibling` rejects (companions, nested and inner classes,
          // synthetic origins, excluded classes) stay native: correct, just not hot-reloadable.
          if (fqn != null && !isFrameworkClass(fqn) && shouldEmitSibling(declaration)) {
            val internalName = JvmDescriptors.internalNameOf(declaration)
            if (internalName != null) {
              seenClasses += 1
              // One super-chain walk per class, hoisted out of the member loop. It is `null` for almost
              // every class, which keeps [viewReceiverMemberHazard]'s body traversals off the hot path.
              val externalSuper = firstExternalNonAnyClassSupertype(declaration)
              val userSuper = if (externalSuper == null) firstNonAnyClassSupertype(declaration) else null
              for (member in splittableFunctionsOf(declaration.declarations, declaration)) {
                seenMethods += 1
                if (!shouldRewrite(member)) {
                  skippedMethods += 1
                  recordGenericDeclarationSkipIfGeneric(internalName, member)
                  recordEscapingLocalClassSkipIfEscaping(internalName, member)
                  continue
                }
                // Per-member framework-receiver guard: the hazard belongs to the member that reaches
                // into the external super, not to the whole class. Refusing it here leaves only that
                // member native (no stub, and `copyMethodsToSibling` skips it because it never enters
                // `originalBodies`) while the rest of the class keeps its sibling. See
                // [viewReceiverMemberHazard].
                val hazard = when {
                  externalSuper != null -> viewReceiverMemberHazard(member, declaration, externalSuper)
                  userSuper != null -> crossPackageInheritedMemberHazard(member, declaration, userSuper)
                  else -> null
                }
                if (hazard != null) {
                  val hazardSuper = (externalSuper ?: userSuper)!!
                  skippedMethods += 1
                  recordViewReceiverMemberSkip(
                    ownerInternalName = internalName,
                    member = member,
                    why = hazard,
                    superFqn = hazardSuper.fqNameWhenAvailable?.asString()
                      ?: hazardSuper.name.asString(),
                  )
                  continue
                }
                member.body?.let { originalBodies.putIfAbsent(member, it) }
                member.body = dispatchBuilder.buildDispatchBody(
                  fn = member,
                  internalName = internalName,
                  nameAndDesc = JvmDescriptors.jvmNameAndDescOf(member),
                ).also { installedStubs[member] = it to internalName }
                rewrittenMethods += 1
              }
            }
          }
          declaration.acceptChildrenVoid(this)
        }
      }
      file.acceptChildrenVoid(classVisitor)
    }

    return RewriteStats(
      seenClasses = seenClasses,
      seenMethods = seenMethods,
      rewrittenMethods = rewrittenMethods,
      skippedMethods = skippedMethods,
    )
  }

  /**
   * Keeps each rewritten method's compiled body reachable behind its stub, so the method still works where no
   * dispatcher exists (#30: Android Studio's Compose Preview renders through layoutlib with no app
   * and no baseline). The body moves to a private twin, `<jvmName>`[COMPILED_FALLBACK_SUFFIX], in the same
   * class, and the method becomes `if (dispatchReady) return <stub>; return <twin>(...)`
   * ([DispatchBodyBuilder.buildGuardedBody]).
   *
   * Why a twin and not the statements in place: every class the backend generates from the body (anonymous
   * objects, suspend lambdas, function references, `$$inlined$` copies) is named after the enclosing function,
   * so the twin's carry the suffix. On a device the guard always dispatches and those classes never load; the
   * suffix is how the build tells them apart and keeps them out of the push, the baseline and the coroutine
   * shim (`ClassFileAsmUtils.isCompiledFallbackClass`). Pushed, a changed one was registered or refused as if
   * it were live code.
   *
   * Must run after [emitInterpSiblings], which deep-copies the originals into the siblings. A method whose stub
   * was already replaced (restored for a skipped class) is left alone.
   *
   * @return how many methods kept their compiled body.
   */
  fun keepCompiledBodiesBehindStubs(): Int {
    if (!keepCompiledBodies || !dispatchBuilder.canGuard) return 0
    var kept = 0
    for ((fn, installed) in installedStubs) {
      val (stub, internalName) = installed
      if (fn.body !== stub) continue
      val original = originalBodies[fn] ?: continue
      val container = fn.parent as? IrDeclarationContainer ?: continue
      val twin = compiledTwinOf(fn, original)
      val guarded = dispatchBuilder.buildGuardedBody(fn, internalName, stub, twin) ?: continue
      container.declarations += twin
      fn.body = guarded
      kept += 1
    }
    return kept
  }

  /**
   * `true` when bodies were rewritten and asked to keep their compiled twin, but the `interpreter-runtime` on the
   * classpath predates `Interpreter.dispatchReady`, so every one stays a bare stub and cannot run in Compose
   * Preview.
   */
  fun compiledBodiesUnsupported(): Boolean = keepCompiledBodies && installedStubs.isNotEmpty() && !dispatchBuilder.canGuard

  /**
   * A private, final copy of [fn] named `<jvmName>`[COMPILED_FALLBACK_SUFFIX] with [original] as its body, not
   * yet added to its parent. No annotations, overrides or property: it is called once, from [fn], with every
   * argument, so it needs no default values either, except for a `tailrec` [fn] (see below). Same class, so the
   * copy needs only its parameters and returns retargeted.
   */
  private fun compiledTwinOf(fn: IrSimpleFunction, original: IrBody): IrSimpleFunction {
    val twin = pluginContext.irFactory.buildFun {
      startOffset = fn.startOffset
      endOffset = fn.endOffset
      name = Name.identifier(JvmDescriptors.jvmNameOf(fn) + COMPILED_FALLBACK_SUFFIX)
      visibility = DescriptorVisibilities.PRIVATE
      modality = Modality.FINAL
      returnType = fn.returnType
      origin = fn.origin
    }.also { it.parent = fn.parent }
    twin.copyParametersFrom(fn)
    val paramMap = HashMap<IrValueParameter, IrValueParameter>()
    for ((src, dst) in fn.parameters.zip(twin.parameters)) {
      dst.defaultValue = null
      dst.isAssignable = src.isAssignable
      paramMap[src] = dst
    }
    val retargeter = SiblingBodyRetargeter(
      srcFn = fn,
      dstFn = twin,
      srcThisReceiver = null,
      dstThisReceiver = null,
      paramMap = paramMap,
    )
    twin.body = original.deepCopyWithSymbols(twin).ownAttributes(localClasses = true).transform(retargeter, null)
    if (fn.isTailrec) {
      // The body's self-calls name [fn], whose guard is not a tail call, so the backend would not loop and a deep
      // recursion would overflow where the twin runs. `tailrec` forbids `open`, so calling the twin directly
      // skips no virtual dispatch. A self-call may leave defaulted arguments out (`root(node.parent)`), which
      // `TailrecLowering` and the default-argument stub fill from the callee's defaults, so the twin keeps [fn]'s.
      twin.isTailrec = true
      for ((src, dst) in fn.parameters.zip(twin.parameters)) {
        val default = src.defaultValue ?: continue
        dst.defaultValue = default.deepCopyWithSymbols(twin).ownAttributes(localClasses = true)
          .transform(retargeter, null) as IrExpressionBody
      }
      twin.body?.transformChildrenVoid(
        object : IrElementTransformerVoid() {
          override fun visitCall(expression: IrCall): IrExpression {
            expression.transformChildrenVoid(this)
            if (expression.symbol != fn.symbol || expression.superQualifierSymbol != null) return expression
            return IrCallImpl.fromSymbolOwner(expression.startOffset, expression.endOffset, twin.symbol).also { call ->
              for (i in expression.arguments.indices) call.arguments[i] = expression.arguments[i]
            }
          }
        },
      )
    }
    return twin
  }

  /**
   * The functions the split operates on in [declarations]. This is the single enumeration shared by
   * [rewriteUserClassBodies], [buildSiblingFor] and [restoreOriginalBodies]; the rewrite-set ⊆ sibling-set
   * invariant only holds if all of them walk the same list.
   *
   * Two sources, in declaration order:
   *  1. declared [IrSimpleFunction]s;
   *  2. custom-bodied property accessors admitted by [admitAccessor].
   *
   * Accessors need their own branch because they are not entries in `declarations`: they hang off an
   * [IrProperty] as `getter`/`setter`. Without it, `object AppTheme { val colors: Colors @Composable
   * get() = LocalColors.current }`, the usual way a Compose design system exposes tokens, would never get
   * a stub or a sibling, and a class whose only members are accessors would get no sibling at all.
   *
   * Only `DEFINED` accessors are admitted here. A compiler-synthesised `DEFAULT_PROPERTY_ACCESSOR` has no
   * user-authored body to reload (field initializers are siblinged by [copyUserFieldsToSibling]), and
   * routing it through the interpreter would add a hop to every property read. Delegated accessors
   * (`by lazy`, `by Delegates.observable`) are excluded by the same origin test.
   *
   * An accessor's IR name is `<get-x>`, which is not a legal JVM method name, so the sibling copy and the
   * stub's dispatch key must use [JvmDescriptors.jvmNameOf] / [JvmDescriptors.jvmNameAndDescOf], never
   * [JvmDescriptors.nameAndDescOf].
   */
  private fun splittableFunctionsOf(
    declarations: List<IrDeclaration>,
    owner: IrClass? = null,
  ): List<IrSimpleFunction> {
    // A set, not a list: some toolchains list a property accessor both under its `IrProperty` and
    // directly in `declarations`. A duplicate would stash the stub over the original in
    // `originalBodies`, so the sibling copy would be the stub calling itself (`StackOverflowError` at
    // first paint) or two identically named sibling methods.
    val out = LinkedHashSet<IrSimpleFunction>()
    for (decl in declarations) {
      when (decl) {
        is IrSimpleFunction -> out += decl
        is IrProperty -> {
          decl.getter?.takeIf { admitAccessor(it, owner) }?.let { out += it }
          decl.setter?.takeIf { admitAccessor(it, owner) }?.let { out += it }
        }
        else -> Unit
      }
    }
    // A JVM name still carrying an angle bracket is not a legal method name. `jvmNameOf` falls back to
    // the IR name when the frontend did not link the accessor to its property; for a key that is merely
    // degraded, but for `addFunction` it is a backend failure no try/catch here can reach. Drop it so
    // both halves agree.
    out.removeAll { JvmDescriptors.jvmNameOf(it).let { n -> '<' in n || '>' in n } }
    // The sibling's name space is flatter than the JVM's: every copy is re-emitted public under
    // `jvmNameOf`, which drops `internal`'s `$module` mangle and ignores `@JvmName` on ordinary functions.
    // `internal fun getLabel(): String` and `val label: String get()` would both become
    // `getLabel()Ljava/lang/String;`: a duplicate method (`CONFLICTING_JVM_DECLARATIONS` on a class the
    // user never wrote) and one dispatch key for two bodies. Keep the first claimant and leave the rest
    // native; over-skipping is cheap, a build break is not.
    val claimed = HashSet<String>()
    out.removeAll { !claimed.add(JvmDescriptors.jvmNameAndDescOf(it)) }
    return out.toList()
  }

  /**
   * Whether a property accessor is admitted into [splittableFunctionsOf].
   *
   * Besides requiring `DEFINED` origin, an accessor that would trip the framework-receiver hazard (a
   * `super` call, or a non-public inherited member reached through an external supertype) is refused
   * here, so the accessor stays native and the rest of the class keeps its sibling. Typical shape:
   *
   * ```
   * abstract class BaseViewModel : ViewModel() { protected val repo = … }
   * class HomeViewModel : BaseViewModel() { val items get() = repo.items }
   * ```
   *
   * [viewReceiverMemberHazard] applies the same "refuse the member, keep the class" rule to ordinary
   * methods. Refusing accessors one stage earlier also hides them from [restoreOriginalBodies] and from
   * the class-level backstop.
   *
   * The body inspected is `originalBodies[fn] ?: fn.body`, in that order: during
   * [rewriteUserClassBodies] `fn.body` is the original, afterwards it is the dispatch stub. Reading
   * `fn.body` alone would make the callers of [splittableFunctionsOf] disagree about the same member.
   */
  private fun admitAccessor(fn: IrSimpleFunction, owner: IrClass?): Boolean {
    if (fn.origin != IrOrigins.DEFINED) return false
    if (owner == null) return true
    if (firstExternalNonAnyClassSupertype(owner) == null) {
      if (firstNonAnyClassSupertype(owner) == null) return true
      val userBody = originalBodies[fn] ?: fn.body ?: return true
      return !bodyAccessesNonPublicInheritedMember(userBody, owner, crossPackageOnly = true)
    }
    val body = originalBodies[fn] ?: fn.body ?: return true
    return !bodyIssuesSuperCall(body) && !bodyAccessesNonPublicInheritedMember(body, owner)
  }

  /**
   * The [IrFile] [fn] is a top-level member of, or `null` for a class member.
   *
   * A top-level property's accessor may be parented on its [IrProperty] rather than on the file,
   * depending on how the frontend linked it. Both must resolve to the same facade, or the accessor would
   * get a stub in [rewriteUserClassBodies] but no copy in the `<File>Kt_INTERP` pass: an orphan stub that
   * paints nothing. Current FIR2IR parents top-level accessors on the file; the [IrProperty] arm guards
   * against a frontend change that would otherwise fail silently.
   */
  private fun topLevelFileOf(fn: IrSimpleFunction): IrFile? = when (val p = fn.parent) {
    is IrFile -> p
    is IrProperty -> p.parent as? IrFile
    else -> null
  }

  /**
   * JVM internal name of the package-part class that hosts [file]'s top-level declarations after
   * `FileClassLowering`. The package is taken from the resolved FQN because `@file:JvmPackageName(...)`
   * can override it; see [fileFacadeSimpleName] for the naming rules.
   */
  private fun fileFacadeInternalName(file: IrFile): String =
    file.getFileClassInfo().fileClassFqName.asString().replace('.', '/')

  /**
   * The simple name of the JVM package-part class the backend emits for [file]'s top-level declarations.
   *
   * This must match what the backend actually emits, so it delegates to [getFileClassInfo], the helper
   * `FileClassLowering` itself uses. That covers capitalisation (`goAsync.kt` -> `GoAsyncKt`), identifier
   * sanitising, `@file:JvmName(...)`, `@file:JvmMultifileClass` and `@file:JvmPackageName(...)`, so the
   * `_INTERP` sibling name pairs with the stub's host class and `BytecodeExtractorTask` can find it.
   *
   * Uses `fileClassFqName` (for `@JvmMultifileClass`, the mangled part class that carries the bodies),
   * not `facadeClassFqName` (the shared facade, which holds no bodies).
   */
  private fun fileFacadeSimpleName(file: IrFile): String =
    file.getFileClassInfo().fileClassFqName.shortName().asString()

  /**
   * Whether [fn]'s body is replaced with a dispatch stub. The rewrite-set must stay a subset of the
   * sibling-set: a method [whyCannotCopyToSibling] would refuse has to be refused here too, or its stub
   * is left with no `_INTERP` target.
   */
  private fun shouldRewrite(fn: IrSimpleFunction): Boolean = rewritableBeforeReturnChecks(fn) &&
    // A local or anonymous class in the return type stays native, with its class in the original body; see
    // [SkipReasonCode.ESCAPING_LOCAL_CLASS]. Not rewritten means not copied, so no sibling copy names the class.
    escapingLocalClassOf(fn) == null &&
    // A return the runtime on the classpath cannot bridge (an older `interpreter-runtime`) keeps the function native.
    dispatchBuilder.canBridgeReturn(fn.returnType)

  /** Every [shouldRewrite] rule but the return-type ones, so a return-type refusal is recorded only when it decided. */
  private fun rewritableBeforeReturnChecks(fn: IrSimpleFunction): Boolean {
    // No body (abstract, external, expect, fake override): nothing to rewrite.
    if (fn.body == null) return false
    // `@HotPathArt` on the function keeps it off the interpreted path, like the class-level check in
    // [isClassExcluded]. The FQN is compared as a string because the annotation always comes from a
    // separately compiled module, where comparing symbols would never match.
    if (fn.annotationsCompat.any { it.type.classFqName?.asString() == HOT_PATH_ART_FQN }) return false
    // Admitted origins:
    //  - `DEFINED`: user-source methods.
    //  - `GENERATED_DATA_CLASS_MEMBER`: a data class's `equals`/`hashCode`/`toString`/`componentN`/`copy`.
    //    Their bodies read private backing fields as same-class `IrGetField`s; once copied to `_INTERP`
    //    the reads become cross-class and the later `SyntheticAccessorLowering` generates `access$getX$p`
    //    on the user class (plus a `checkcast` the interpreter ignores). `copy$default` stays on the user
    //    class and reaches the sibling's `copy` through the stub. There is no `IrOrigins` constant for
    //    this origin, so it is matched by `origin.toString()`.
    //  - `DEFAULT_PROPERTY_ACCESSOR` of a property with a backing field ([isDefaultBackingFieldAccessor]).
    //    A class added during a hot reload is absent from the APK DEX, so an abstract base's synthetic
    //    getter would otherwise have neither a native home nor a sibling entry, and a new subclass
    //    calling the inherited getter could not resolve it. The body is the same same-class field
    //    access as a data-class member, so the same lowering handles it.
    //
    // `IrOrigins.DEFINED` is resolved reflectively instead of using `IrDeclarationOrigin.DEFINED`:
    // Kotlin 2.3.20 changed the return type of the companion's `getDEFINED()`, which is part of the JVM
    // descriptor, so a direct reference throws `NoSuchMethodError` across that boundary (see IrOrigins.kt).
    // Origins are singletons, so equality still holds.
    if (fn.origin != IrOrigins.DEFINED &&
      fn.origin.toString() != GENERATED_DATA_CLASS_MEMBER_ORIGIN &&
      !isDefaultBackingFieldAccessor(fn)
    ) {
      return false
    }
    // Inline bodies are copied into their callers; a stub here would be inlined as well and reload
    // nothing.
    if (fn.isInline) return false
    // @Composable functions are rewritten and siblinged. After Compose lowering they carry a `$composer`
    // parameter the body reassigns (`$composer = $composer.startRestartGroup(...)`), so the copy must
    // propagate `isAssignable` and remap `IrSetValue` targets, which `copyMethodsToSibling` and
    // `SiblingBodyRetargeter` do. The hoisted `ComposableSingletons` getters are public, so the copy can
    // call them without accessor promotion. Nested lambdas in the copy become private static methods on
    // the sibling or `_INTERP$…$N` classes, which `BytecodeExtractorTask` renames and the AGP transform
    // strips.
    //
    // `<init>` and `<clinit>` stay native: they carry field-initializer side effects a dispatch-only body
    // would drop, and object identity relies on the real constructor running.
    val name = fn.name.asString()
    if (name == "<init>" || name == "<clinit>") return false
    // `@JvmInline` value classes: `InlineClassLowering` runs after this extension, mangles the method name
    // (`foo-<hash>`) and erases value-class parameters to their underlying type. It runs over both the
    // rewritten method and the sibling copy, so they get the same JVM name and descriptor and an
    // interpreted caller resolves the sibling directly. Only the dispatch-key string baked into the stub
    // is pre-lowering (`foo(LColor;…)V`); [InterpretedClass.findDeclaredMethod] tolerates that by
    // stripping the mangle suffix and matching a value-class parameter by its underlying type.
    //
    // Value-class returns: the stub wraps the dispatch result (the boxed underlying value) in a call to
    // the value class's primary constructor, and `InlineClassLowering` then erases the stub's signature so
    // the JVM-level return matches what callers expect. Nullable value-class returns stay boxed and go
    // through the `irAs` path. See [DispatchBodyBuilder.buildDispatchBody].
    //
    // Suspend functions stay native. Coroutine lowering runs after this extension and turns
    // `suspend fun X(): Y` into `fun X(Continuation): Object`, so a key built now would carry the wrong
    // descriptor, and the args array would miss the continuation the interpreter needs to resume.
    if (fn.isSuspend) return false
    // Methods that capture a suspend lambda (`LaunchedEffect { … }`, `produceState { … }`,
    // `scope.launch { … }`) are rewritten. The sibling keeps the original body, so coroutine lowering
    // emits `<Enclosing>_INTERP$<m>$N` for it; the build tasks extract and rename it like any other
    // `_INTERP$…` nested class, and the runtime registers it as an interpreter-resident class whose
    // `invokeSuspend` is driven natively through the proxy. The stub has no lambda, so no subclass is
    // emitted for it.
    //
    // Methods calling `super.foo()` are rewritten. The stub drops the super call from the user class,
    // and in the sibling copy `SiblingBodyRetargeter`'s `superCallRewriter` turns it into a
    // `super#`-keyed dispatch: the sibling extends `Any`, so a raw `invokespecial <super>.foo` there would
    // fail verification. The runtime resolves `super#` to a real `invokespecial` (interpreting the
    // declaring class when it is interpreter-resident, otherwise `ReflectionArtBridge` with `findSpecial`).
    //
    // Bodies already calling a synthetic `access$…` accessor stay native: copied to `<ClassName>_INTERP`
    // they would pass the sibling as `this` to an accessor typed on `<ClassName>`, which is ill-typed IR.
    // At this point most cross-class private access is still a plain `IrGetField`/`IrSetField` (accessor
    // lowering runs later), so this rarely fires; otherwise `SyntheticAccessorLowering` generates the
    // accessor on the user class after the copy.
    if (containsSyntheticAccessorCall(fn.body)) return false
    // Generic functions stay native: `whyCannotCopyToSibling` rejects them because the deep copy cannot
    // remap type-parameter symbols cleanly.
    if (genericRefusalPositionOf(fn) != null) return false
    // Parameterized value classes (`kotlin.Result<T>`, `value class Box<T>(val v: T)`) in a signature or
    // body make the sibling copy crash `JvmInlineClassLowering`: a call to a generic callee carries a null
    // `typeArguments` slot that `getTypeSubstitutionMap` dereferences. That internal compiler error
    // happens in a backend phase after this extension returns, beyond its try/catch and `validateIr`, so it
    // has to be refused up front. Non-generic value classes (`Color`, `Dp`, `UInt`, `Duration`) are fine.
    // TODO: back-fill the null `typeArguments` in the sibling copy so these methods can be admitted.
    if (touchesParameterizedValueClass(fn)) return false
    // A property accessor whose body declares a local or anonymous class would lift it to
    // `<Owner>_INTERP$<get-x>$N`, whose angle brackets fail the backend's class-name validation.
    // `whyCannotCopyToSibling` rejects it too. See [wouldEmitInvalidSiblingClassName].
    if (wouldEmitInvalidSiblingClassName(fn, fn.body)) return false
    // A body whose copy would need a synthetic accessor the backend cannot build (`…_INTERP is not a
    // subtype of …`). Mirrored in `whyCannotCopyToSibling`; see [wouldRequireSyntheticAccessorAfterCopy].
    if (wouldRequireSyntheticAccessorAfterCopy(fn, fn.body)) return false
    // A member call without a dispatch-receiver argument, which the backend can only generate inside the
    // declaring class. Mirrored in `whyCannotCopyToSibling`; see [bodyCallsMemberWithoutReceiver].
    if (bodyCallsMemberWithoutReceiver(fn.body)) return false
    return true
  }

  /**
   * The local or anonymous class [fn]'s return type names, through type arguments and arrays included
   * (`make() = object : X {}`, `wrap() = make()`, `boxed() = listOf(object : X {})`), or `null`.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun escapingLocalClassOf(fn: IrSimpleFunction): IrClass? {
    fun find(type: IrType): IrClass? {
      val simple = type as? IrSimpleType ?: return null
      val owner = (simple.classifier as? IrClassSymbol)?.owner
      if (owner != null && isLocalClass(owner)) return owner
      return simple.arguments.firstNotNullOfOrNull { (it as? IrTypeProjection)?.type?.let(::find) }
    }
    return find(fn.returnType)
  }

  /**
   * A local or anonymous class. A class nested in one (an `inner class` of an `object` expression) is LOCAL itself
   * (pinned by `EscapingLocalClassTest`'s `innerOf`).
   */
  private fun isLocalClass(cls: IrClass): Boolean = cls.visibility == DescriptorVisibilities.LOCAL || cls.isAnonymousObject

  /** Records [member]'s [SkipReasonCode.ESCAPING_LOCAL_CLASS] refusal when that is why it stayed native. */
  private fun recordEscapingLocalClassSkipIfEscaping(ownerInternalName: String?, member: IrSimpleFunction) {
    if (member.isFakeOverride || !rewritableBeforeReturnChecks(member) || escapingLocalClassOf(member) == null) return
    val ownerFqn = ownerInternalName?.replace('/', '.') ?: "<unknown>"
    val methodName = JvmDescriptors.jvmNameOf(member)
    skipRecords += SkipRecord(
      fqClassName = "$ownerFqn.$methodName",
      reasonCode = SkipReasonCode.ESCAPING_LOCAL_CLASS,
      detail = "Method '$methodName' on '$ownerFqn' returns a local or anonymous class, which only its original " +
        "body may build. Left native: it keeps working, but edits to its body need a full build to take effect. " +
        "Declare its return type as an interface or class (`: X`) to make it hot-reloadable.",
      sourceFile = runCatching { member.fileOrNull?.fileEntry?.name }.getOrNull(),
      superClass = null,
      stage = "validation",
      exceptionClass = null,
    )
  }

  /**
   * `true` if [this] is a parameterized `@JvmInline value class` (one with type parameters, such as
   * `kotlin.Result<T>`). Non-generic value classes return `false` and stay hot-reloadable.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun IrType.isParameterizedValueClass(): Boolean {
    val owner = classOrNull?.owner ?: return false
    return owner.isValue && owner.typeParameters.isNotEmpty()
  }

  /**
   * `true` if [fn]'s signature or body references a parameterized value class. Copying such a method into
   * a sibling crashes `JvmInlineClassLowering` in a later phase, so it must stay native. It is refused in
   * [shouldRewrite] so that no stub is ever built for it.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun touchesParameterizedValueClass(fn: IrSimpleFunction): Boolean {
    if (fn.returnType.isParameterizedValueClass()) return true
    if (fn.parameters.any { it.type.isParameterizedValueClass() }) return true
    val body = fn.body ?: return false
    var found = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrExpression && element.type.isParameterizedValueClass()) {
          found = true
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * `true` if [fn] is a compiler-synthesised default accessor (`get-x()`/`set-x(v)`) of a property with
   * a backing field, i.e. a plain field read or write. That is the same shape as a data-class member
   * body, so it is safe to rewrite and sibling (see [shouldRewrite]).
   *
   * Delegated accessors and accessors without a backing field are excluded: they route through a
   * delegate object that does not survive the deep copy. Custom-bodied accessors are `DEFINED` and never
   * reach here.
   */
  private fun isDefaultBackingFieldAccessor(fn: IrSimpleFunction): Boolean {
    if (fn.origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR) return false
    val property = fn.correspondingPropertySymbol?.owner ?: return false
    return property.backingField != null
  }

  /**
   * `true` if [body] calls a synthetic `access$…` accessor. Those are typed to the original class and
   * cannot be retargeted to the `_INTERP` sibling.
   */
  private fun containsSyntheticAccessorCall(body: IrBody?): Boolean {
    if (body == null) return false
    var found = false
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrCall && element.symbol.owner.name.asString().startsWith("access$")) {
          found = true
          return
        }
        element.acceptChildrenVoid(this)
      }
    }
    body.acceptChildrenVoid(visitor)
    return found
  }

  /**
   * `true` if copying [fn]'s body to the `_INTERP` sibling would make the JVM backend need a synthetic
   * accessor it cannot build. That is a deterministic `Backend Internal error` that fails the whole
   * module.
   *
   * [containsSyntheticAccessorCall] looks for an `access$…` call already in the IR; here there is none,
   * because the original body needs no accessor. The copy creates the need: `SyntheticAccessorLowering`
   * runs later, when the body sits in a sibling of the class declaring the private target (never a
   * subclass), so the accessor cannot type-check:
   *
   * ```
   * java.lang.AssertionError: Dispatch receiver type …DetailsViewModel_INTERP
   *   is not a subtype of …DetailsViewModel
   *   at IrUtilsKt.copyValueParametersToStatic(IrUtils.kt:977)
   *   at SyntheticAccessorGenerator.makeSimpleFunctionAccessor(SyntheticAccessorGenerator.kt:175)
   * ```
   *
   * Two shapes trigger it, both a callable reference to a `private` function of the class being
   * siblinged (in a class or an `object`):
   *  - a direct reference, `::privateFun`;
   *  - an ADAPTED reference under a SAM conversion, `flow.collect(::privateFun)` or `Clicker(::privateFun)`
   *    (#32). Its symbol is a local adapter and the private fun is only its `reflectionTarget`
   *    (the conversion wraps the bare reference or, for a SAM constructor, the adapter block); the SAM lowering
   *    folds a simple adapter (suspend conversion, Unit coercion) back into a handle on the private fun,
   *    bound to the sibling's `this`. Measured: Kotlin `fun interface` targets crash; a Java SAM target, an
   *    adapter with a default argument and one inside a non-suspend lambda compile, and are still kept native
   *    here, since which adapters fold is a backend detail.
   *
   * Calling a private function, reading or writing a private field (also from a lambda), references to
   * protected, internal or public functions or to a private property, and adapted references without a SAM
   * conversion (`flow.map(::privateFun)`) all copy fine, so the predicate is deliberately no wider.
   *
   * Asked of the original body, before the rewrite.
   */
  /**
   * The function reference [expression] evaluates to: itself, or the result of an `ADAPTED_FUNCTION_REFERENCE` block.
   * An argument-position SAM (`register(::f)`) converts the bare reference, while a SAM constructor
   * (`Clicker(::f)`) converts the whole block with the adapter in it.
   */
  private fun referenceOf(expression: IrExpression): IrExpression? = when (expression) {
    is IrFunctionReference, is IrRichFunctionReference -> expression
    is IrBlock -> (expression.statements.lastOrNull() as? IrExpression)?.let(::referenceOf)
    else -> null
  }

  private fun reflectionTargetOf(reference: IrExpression?): IrFunction? = when (reference) {
    is IrFunctionReference -> reference.reflectionTarget?.owner
    is IrRichFunctionReference -> reference.reflectionTargetSymbol?.owner
    else -> null
  }

  private fun wouldRequireSyntheticAccessorAfterCopy(fn: IrSimpleFunction, body: IrBody?): Boolean {
    if (body == null) return false
    val owner = fn.parent as? IrClass ?: return false
    fun isPrivateMemberOfOwner(target: IrFunction): Boolean =
      target.parent === owner &&
        (
          target.visibility == DescriptorVisibilities.PRIVATE ||
            target.visibility == DescriptorVisibilities.PRIVATE_TO_THIS
          )
    var found = false
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrFunctionReference && isPrivateMemberOfOwner(element.symbol.owner)) {
          found = true
          return
        }
        // Kotlin 2.5's Fir2Ir builds every reference as an `IrRichFunctionReference` (2.3/2.4 upgrade to it
        // only after the IR plugins). Its `invokeFunction` is an `ADAPTER_FOR_CALLABLE_REFERENCE` exactly when
        // 2.3/2.4 would have built the adapted block, so a plain one is the direct `::privateFun` above. 2.5's
        // backend compiles that copy, but into accessors and reference classes no device run has covered;
        // the same source keeps the same verdict on every Kotlin line.
        if (element is IrRichFunctionReference &&
          element.invokeFunction.origin != IrDeclarationOrigin.ADAPTER_FOR_CALLABLE_REFERENCE
        ) {
          val target = element.reflectionTargetSymbol?.owner
          if (target != null && isPrivateMemberOfOwner(target)) {
            found = true
            return
          }
        }
        if (element is IrTypeOperatorCall && element.operator == IrTypeOperator.SAM_CONVERSION) {
          val adapted = reflectionTargetOf(referenceOf(element.argument))
          if (adapted != null && isPrivateMemberOfOwner(adapted)) {
            found = true
            return
          }
        }
        element.acceptChildrenVoid(this)
      }
    }
    body.acceptChildrenVoid(visitor)
    return found
  }

  /**
   * `true` if [body] contains an [IrCall] whose callee takes a dispatch receiver but whose
   * dispatch-receiver argument is absent. Such a call can only be generated inside the declaring class;
   * relocated to the `_INTERP` sibling it is a `Backend Internal error` that fails the whole module:
   *
   * ```
   * e: java.lang.RuntimeException: Exception while generating code for:
   * FUN name:getLambda-1 … declared in …ComposableSingletons$PlaylistGridKt_INTERP
   *   RETURN
   *     CALL 'internal final fun <get-lambda$-1195403241> () … declared in
   *           …ComposableSingletons$PlaylistGridKt'
   * Caused by: java.lang.IllegalStateException: No argument for parameter
   *   VALUE_PARAMETER INSTANCE_RECEIVER kind:DispatchReceiver name:<this> index:0
   *   type:…ComposableSingletons$PlaylistGridKt
   *   at …codegen.ExpressionCodegen.visitCall(ExpressionCodegen.kt:542)
   * ```
   *
   * The receiver is already missing in the IR the Compose plugin builds. When a capture-free
   * `@Composable` lambda sits in a non-private `inline` function (`isInPublicInlineScope`),
   * `ComposerLambdaMemoization` adds an alias property `lambda-N` on `ComposableSingletons$<File>Kt`
   * and builds its getter with the one-argument `irCall(builder, callee)`, which sets no arguments at
   * all. The original compiles only because the backend first folds that call to a default accessor into
   * a read of the backing field on the same class, so codegen never asks for a receiver:
   *
   * ```
   * public final … getLambda-1$probe();
   *   0: getstatic  Field lambda$1328588934:Lkotlin/jvm/functions/Function3;
   *   3: areturn
   * ```
   *
   * On the sibling the fold does not happen, so codegen reaches the call and fails on the missing
   * argument. The trigger is the enclosing declaration: the lambda fails inside an `internal inline fun`
   * or a `public inline fun` and compiles inside a non-inline or `private inline fun`. The lambda's own
   * shape (extension receiver, arity) does not matter. See `RealComposeReceiverlessCallGuardTest`.
   *
   * The callee's parameter list is inspected, not just "the call has no receiver": a call to a top-level
   * (static) function is receiver-less by design, and refusing it would refuse nearly every method in an
   * app. Only [IrCall] is checked; a constructor call needs a dispatch receiver only for an inner class.
   *
   * Asked of the original body and wired into [shouldRewrite], which is the operative gate: a declined
   * member never enters `originalBodies`, so no orphan stub is left. The matching arm in
   * [whyCannotCopyToSibling] is a backstop for callers that populate `originalBodies` differently, which
   * is why [EmitStats.skippedByReceiverlessCall] is normally 0.
   */
  private fun bodyCallsMemberWithoutReceiver(body: IrBody?): Boolean {
    if (body == null) return false
    if (!receiverlessCallGuardEnabled()) return false
    var found = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrCall && element.dispatchReceiver == null) {
          val callee = element.symbol.owner
          if (callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) {
            found = true
            return
          }
        }
        element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * `true` if copying [fn] to its sibling would make the backend emit a synthetic class with an invalid
   * JVM name (`IllegalStateException: Generating class with invalid name '…_INTERP$<get-x>$1'`). Both
   * must hold:
   *
   *  1. [fn]'s name carries an angle-bracket segment other than `<init>`/`<clinit>`, i.e. it is a
   *     property accessor (`<get-x>`/`<set-x>`); see [hasInvalidSiblingNameSegment].
   *  2. [fn]'s original body declares a local or anonymous class (`val mediaItems get() = object :
   *     AbstractList<MediaItem>() { … }`). On the copy the method is a plain function rather than an
   *     accessor, so `JvmInventNamesForLocalClasses` names the lifted class `<Owner>_INTERP$<get-x>$N`
   *     with the accessor segment verbatim, and `ClassCodegen` rejects the angle brackets.
   *
   * Requiring both avoids over-skipping: angle brackets are legal in a method name, only not in a class
   * name. Pass the original [body], not the dispatch stub.
   */
  private fun wouldEmitInvalidSiblingClassName(fn: IrSimpleFunction, body: IrBody?): Boolean {
    if (!hasInvalidSiblingNameSegment(fn.name.asString())) return false
    return bodyDeclaresLocalClass(body)
  }

  /**
   * `true` if [name] contains an angle bracket and is not `<init>`/`<clinit>`, the only angle-bracketed
   * names that never enclose a lifted local class on the sibling.
   */
  private fun hasInvalidSiblingNameSegment(name: String): Boolean {
    if (name == "<init>" || name == "<clinit>") return false
    return name.any { it == '<' || it == '>' }
  }

  /**
   * `true` if [body] declares a local or anonymous [IrClass]. At this point such a class is still a child
   * of the body (before `LocalDeclarationsLowering`); copied into the sibling it later lifts to
   * `<Owner>_INTERP$<enclosing>$N`. A mere class reference does not count.
   */
  private fun bodyDeclaresLocalClass(body: IrBody?): Boolean {
    if (body == null) return false
    var found = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrClass) {
          found = true
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * Emits an `_INTERP` sibling for each eligible user class, plus a `<File>Kt_INTERP` sibling for each
   * file whose top-level functions were rewritten. Must run after [rewriteUserClassBodies], whose
   * [originalBodies] it copies; that order also means the rewrite pass never walks a sibling.
   *
   * Sibling shape (see [buildInterpShell]):
   * - FQN `<package>.<UserName>_INTERP`, public and final, superclass `kotlin.Any`. Copying the user's
   *   super would impose constructor contracts the sibling cannot honour (`Activity(Context)`, sealed or
   *   abstract parents); `super.foo()` goes through the dispatch facade instead. Visibility does not
   *   matter at runtime because the class lives outside the APK DEX.
   * - No annotations, so KAPT/KSP/Hilt/Room never see it.
   * - Same file as the user class, so the `SourceFile` attribute and line numbers stay correct.
   *
   * Eligibility is decided by [shouldEmitSibling]. Siblings are sorted by FQN within each file so the
   * frontend's walk order cannot leak into the class-file order.
   *
   * JVM only: KMP metadata compilations skip emission, since emitting into a klib would corrupt
   * downstream platform compilations.
   *
   * @return counters for the caller to log.
   */
  fun emitInterpSiblings(moduleFragment: IrModuleFragment): EmitStats {
    if (!pluginContext.platform.isJvm()) {
      return EmitStats.NONE
    }

    val candidates = collectUserClasses(moduleFragment)
    val seen = candidates.size
    // Do not return early when `candidates` is empty: a file with no user classes (under incremental
    // compilation, possibly the only recompiled file) can still have top-level functions that
    // `rewriteUserClassBodies` rewrote, and those need the `<File>Kt_INTERP` sibling emitted below.
    // Skipping it would leave orphan stubs, which `VerifyComposableSiblingTask` fails the build on.

    // Bucket by file so siblings are appended next to their user classes after a per-file sort, with no
    // coupling to cross-file walk order.
    val byFile = LinkedHashMap<IrFile, MutableList<IrClass>>()
    var skipped = 0
    for (cls in candidates) {
      val ineligible = ineligibilityOf(cls)
      if (ineligible != null) {
        skipped += 1
        recordIneligibility(cls, ineligible)
        continue
      }
      val file = cls.parent as IrFile
      byFile.getOrPut(file) { mutableListOf() }.add(cls)
    }

    var emitted = 0
    var droppedEmpty = 0
    val methodStats = CopyMethodStats()
    val fieldStats = CopyFieldStats()
    val ctorHelperStats = CtorHelperStats()
    for ((file, classes) in byFile) {
      // Sort by FQN for deterministic output.
      val sorted = classes.sortedBy { it.fqNameWhenAvailable?.asString() ?: it.name.asString() }
      for (userClass in sorted) {
        // Fail-safe guard, part 0: framework supertype. A class extending an external base (Activity,
        // View, ViewModel, …) whose copied body accesses a non-public inherited member makes the
        // backend's `SyntheticAccessorLowering` fail with `Dispatch receiver type <Class>_INTERP is not a
        // subtype of <externalSuper>`. That lowering runs after this extension, beyond the try/catch and
        // `validateIr` below, so the shape has to be detected up front. See [wouldTripViewReceiverSubtype].
        val viewSkip = wouldTripViewReceiverSubtype(userClass)
        if (viewSkip != null) {
          restoreOriginalBodies(userClass)
          recordSkip(userClass, viewSkip)
          continue
        }
        // Fail-safe guard, part 1a: if any step of building the sibling throws, drop it, restore the user
        // class's original bodies, record the skip and continue. One class must never fail the build.
        val sibling: IrClass = try {
          buildSiblingFor(userClass, file, methodStats, fieldStats, ctorHelperStats)
        } catch (t: Throwable) {
          restoreOriginalBodies(userClass)
          recordSkip(userClass, classifyThrow(t))
          continue
        }
        // Drop a sibling with nothing worth shipping (only the synthetic constructor), e.g. a data class
        // whose generated members stay native and whose fields are all constructor-parameter
        // initialized. An empty `Foo_INTERP` would be registered at runtime as an empty `Foo`, and an
        // interpreted caller would miss on its empty method table. This is not a skip: nothing was
        // rewritten, so there is nothing to restore or report.
        //
        // `$hotswanOriginalShape` is shell scaffolding added by [stampOriginalShape], not content, so it
        // does not count. Otherwise a class whose members were all refused by [viewReceiverMemberHazard]
        // would ship a stamped but empty sibling instead of staying fully native.
        val hasCopiedMembers = sibling.declarations.any { d ->
          (d is IrSimpleFunction && d.name.asString() != "<init>") ||
            (d is IrField && d.name.asString() != ORIGINAL_SHAPE_FIELD_NAME)
        }
        // Not recorded as a skip: an empty sibling means no method was copied, and since the rewrite-set
        // is a subset of the sibling-set, none was rewritten either. Most of these are Compose's own
        // `ComposableSingletons$…Kt` lambda holders; reporting them would add noise to every reload.
        if (!hasCopiedMembers) {
          droppedEmpty += 1
          continue
        }
        // Fail-safe guard, part 1c: a local class the sibling copied out of the constructor that no copy can
        // compile to the APK's class; see [uncopyableLocalClassIn].
        val uncopyable = if (uncopyableLocalClassGuardEnabled()) uncopyableLocalClassIn(userClass, sibling) else null
        if (uncopyable != null) {
          restoreOriginalBodies(userClass)
          recordSkip(userClass, uncopyable)
          continue
        }
        // Fail-safe guard, part 1b: the sibling built without throwing, but the backend may still reject
        // it later ("0 delegating ctor calls", verifier "Expected value generated with NEW", ill-typed or
        // unbound nodes). Run `validateIr` plus targeted structural checks before adding it; on failure,
        // drop, restore and record.
        val invalid = validateSibling(sibling, "${userClass.name.asString()}$INTERP_SUFFIX")
        if (invalid != null) {
          restoreOriginalBodies(userClass)
          recordSkip(userClass, invalid)
          continue
        }
        file.declarations.add(sibling)
        emitted += 1
      }
    }

    // File-facade `<File>Kt_INTERP` siblings for top-level functions. `rewriteUserClassBodies` rewrote
    // each qualifying function in the `<File>Kt` facade and stashed the original; the sibling holds the
    // originals as static methods (`srcClassThisReceiver = null`, so no `this` slot), so
    // `Interpreter.dispatch("<pkg>/<File>Kt", "fn(...)...", args)` resolves at runtime. The AGP transform
    // renames `<File>Kt_INTERP` to `<File>Kt` for the runtime and strips it from the DEX; the nested
    // `<File>Kt_INTERP$fn$N` lambda classes are handled the same way by `BytecodeExtractorTask`.
    // @Composable top-level functions are included. The hoisted `ComposableSingletons$<File>Kt` lambdas
    // stay native, so an edit inside a hoisted lambda body does not reload on its own; the enclosing
    // function's body does.
    val topLevelFnsByFile = LinkedHashMap<IrFile, MutableList<IrSimpleFunction>>()
    for (fn in originalBodies.keys) {
      topLevelFileOf(fn)?.let { topLevelFnsByFile.getOrPut(it) { mutableListOf() }.add(fn) }
    }
    for ((file, fns) in topLevelFnsByFile) {
      // Same two fail-safe guards for the file-facade pass: a throw or an invalid `<File>Kt_INTERP`
      // restores the file's top-level bodies and records a skip keyed by the facade name.
      val sibling: IrClass = try {
        val s = buildFileFacadeInterpShell(file)
        copyMethodsToSibling(
          // Deterministic: sort by name+desc so file-walk order can't leak.
          members = fns.sortedBy { JvmDescriptors.jvmNameAndDescOf(it) },
          srcClassThisReceiver = null,
          ownerInternalName = fileFacadeInternalName(file),
          sibling = s,
          stats = methodStats,
        )
        s
      } catch (t: Throwable) {
        restoreTopLevelBodies(fns)
        recordFacadeSkip(file, classifyThrow(t))
        continue
      }
      val hasCopiedMembers = sibling.declarations.any { d ->
        d is IrSimpleFunction && d.name.asString() != "<init>"
      }
      if (!hasCopiedMembers) {
        droppedEmpty += 1
        continue
      }
      val invalid = validateSibling(sibling, "${fileFacadeSimpleName(file)}$INTERP_SUFFIX")
      if (invalid != null) {
        restoreTopLevelBodies(fns)
        recordFacadeSkip(file, invalid)
        continue
      }
      file.declarations.add(sibling)
      emitted += 1
    }

    return EmitStats(
      seenUserClasses = seen,
      emittedSiblings = emitted,
      skippedByFilter = skipped,
      droppedEmptySiblings = droppedEmpty,
      copiedMethods = methodStats.copied,
      skippedByTypeParam = methodStats.skippedByTypeParam,
      skippedBySuper = methodStats.skippedBySuper,
      skippedByVisibility = methodStats.skippedByVisibility,
      skippedByNestedClass = methodStats.skippedByNestedClass,
      skippedByReceiverlessCall = methodStats.skippedByReceiverlessCall,
      copiedComposable = methodStats.copiedComposable,
      copiedFields = fieldStats.copied,
      skippedFieldsNoBacking = fieldStats.skippedNoBacking,
      skippedFieldsNoInit = fieldStats.skippedNoInit,
      skippedFieldsStatic = fieldStats.skippedStatic,
      skippedFieldsCtorParam = fieldStats.skippedCtorParam,
      skippedFieldsElidedDelegate = fieldStats.skippedElidedDelegate,
      skippedCtorHelperElidedDelegateWrites = ctorHelperStats.skippedElidedDelegateWrites,
      ctorHelpersEmitted = ctorHelperStats.emitted,
      ctorHelpersFailed = ctorHelperStats.failed + ctorHelperStats.skippedNonBlockBody,
    )
  }

  /**
   * Builds the complete `_INTERP` sibling for [userClass] (shell, methods, fields, constructor helpers),
   * so the whole per-class build runs inside the caller's single try/catch.
   */
  private fun buildSiblingFor(
    userClass: IrClass,
    file: IrFile,
    methodStats: CopyMethodStats,
    fieldStats: CopyFieldStats,
    ctorHelperStats: CtorHelperStats,
  ): IrClass {
    val sibling = buildInterpShell(userClass, file)
    copyMethodsToSibling(
      members = splittableFunctionsOf(userClass.declarations, userClass),
      srcClassThisReceiver = userClass.thisReceiver,
      ownerInternalName = JvmDescriptors.internalNameOf(userClass),
      sibling = sibling,
      stats = methodStats,
    )
    // Object siblings carry methods only: the backend makes an object's fields static (an instance-field
    // copy would be dead weight and a crash surface), and constructor-helper synthesis assumes CLASS
    // kind. An object's `<init>`/`init {}` stays native, so edits to an object's init block do not
    // hot-reload.
    if (userClass.kind == ClassKind.CLASS) {
      copyUserFieldsToSibling(userClass, sibling, fieldStats)
      // A class accepted by [isInstanceShadowEligibleForCtorCopy] gets its constructors copied as
      // `hotswanInit` static helpers (see [copyConstructorsAsStaticHelpers]). The helpers are not named
      // `<init>`, so `hasCopiedMembers` counts them and a sibling holding only helpers is kept.
      if (isInstanceShadowEligibleForCtorCopy(userClass)) {
        copyConstructorsAsStaticHelpers(userClass, sibling, ctorHelperStats)
      }
    }
    return sibling
  }

  /**
   * Restores the original bodies of a class that is being skipped, so it is byte-identical to the native
   * build: no `_INTERP` sibling and no dispatch stub. The class then runs from its real bytecode and is
   * simply not hot-reloadable. Without this it would keep stubs with no registered sibling and paint
   * nothing at runtime.
   *
   * Restores exactly what [rewriteUserClassBodies] rewrote, because both walk [splittableFunctionsOf]; a
   * member visible to one and not the other would be left as an orphan stub. The stash entry is removed
   * so the later file-facade pass and the [EmitStats] accounting do not handle it twice.
   */
  private fun restoreOriginalBodies(userClass: IrClass) {
    for (member in splittableFunctionsOf(userClass.declarations, userClass)) {
      val original = originalBodies.remove(member) ?: continue
      member.body = original
    }
  }

  /**
   * Maps a throw during sibling construction to a [SkipDecision]. Most throws are opaque
   * `AssertionError`/`IllegalStateException`s from the copy and retarget machinery and become
   * [SkipReasonCode.EXTENSION_EXCEPTION], with the exception class and first message line kept in the
   * detail. Recognisable ones get a specific code: a dispatch-receiver subtype assertion becomes
   * [SkipReasonCode.VIEW_RECEIVER_SUBTYPE], a missing delegating constructor call
   * [SkipReasonCode.CTOR_NO_DELEGATION].
   */
  private fun classifyThrow(t: Throwable): SkipDecision {
    val msg = (t.message ?: "").trim()
    val code = when {
      msg.contains("is not a subtype of", ignoreCase = true) ||
        msg.contains("Dispatch receiver type", ignoreCase = true) ->
        SkipReasonCode.VIEW_RECEIVER_SUBTYPE
      msg.contains("delegating constructor call", ignoreCase = true) ->
        SkipReasonCode.CTOR_NO_DELEGATION
      else -> SkipReasonCode.EXTENSION_EXCEPTION
    }
    val detail = buildString {
      append(t::class.java.simpleName)
      if (msg.isNotEmpty()) append(": ").append(msg.lineSequence().firstOrNull().orEmpty())
    }
    return SkipDecision(code, detail, stage = "extension", exceptionClass = t::class.java.name)
  }

  /**
   * Class-level detector for the framework-receiver hazard. Returns a
   * [SkipReasonCode.VIEW_RECEIVER_SUBTYPE] decision when [userClass] would fail in the backend after this
   * extension returns, else `null`.
   *
   * The failure comes from `SyntheticAccessorLowering`, part of Kotlin's JVM backend: it builds the
   * `access$<member>` accessors for cross-class non-public access in a later phase, and its
   * `copyValueParametersToStatic` asserts "Dispatch receiver type `<Class>_INTERP` is not a subtype of
   * …". There is no HotSwan call site to wrap, and both the extension-time try/catch and `validateIr`
   * have already passed the sibling by then, so the shape has to be recognised before the sibling is
   * built.
   *
   * Precondition: an external (non-user-source) class supertype. Hazards, checked over the original
   * bodies in [originalBodies] that [copyMethodsToSibling] would copy:
   *
   *  (a) a `super.<method>()` call ([bodyIssuesSuperCall]), a runtime hazard;
   *  (b) access to a non-public member inherited from the external super
   *      ([bodyAccessesNonPublicInheritedMember]), the compile-time trigger for the accessor.
   *
   * A class with neither is admitted. A false positive only leaves one class native.
   *
   * This is a backstop. Both hazards are decided per member by [viewReceiverMemberHazard] in
   * [rewriteUserClassBodies], and a refused member never enters [originalBodies], so in a normal build
   * this returns `null` for every class. It stays because any future path that stashes an original body
   * without the member gate would otherwise reach a backend error no try/catch here can catch.
   *
   * Tests for this detector must use a real `android.jar` supertype (as `FailSafeGuardTest` does), not
   * only a Kotlin stand-in: Java members carry their own `JavaDescriptorVisibilities` singletons, which a
   * Kotlin super never exercises. Cover both the skipped and the admitted side.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun wouldTripViewReceiverSubtype(userClass: IrClass): SkipDecision? {
    // (1) Precondition: the class super-chain reaches a non-user class (View, ViewGroup, ViewModel,
    //     Activity, Service, Fragment, or any other library base), decided uniformly without an FQN list.
    val externalSuper = firstExternalNonAnyClassSupertype(userClass) ?: return null
    // (2) Hazards, checked over the original bodies `copyMethodsToSibling` would copy:
    //
    //  (a) Runtime: an interpreted override that calls `super.<method>()`. The call leaves the
    //      interpreter through `ReflectionArtBridge` and `Lookup.findSpecial`, which re-applies JVMS
    //      method selection relative to the `specialCaller` it is given. When the receiver's runtime
    //      class sits below the class that lexically holds the call (`Concrete : BaseFragment :
    //      Fragment`), the search starts too low and selects `BaseFragment`'s override, which is
    //      HotSwan's own dispatch stub; the stub re-enters the interpreted body and recurses until
    //      `StackOverflowError`. `ReflectionArtBridge.invokespecialCurrentClassFor` addresses this, and
    //      [CtorHelperTransformer] folds `init {}` and field-initializer super calls into `super#`
    //      dispatch, but this axis stays until one remaining gap is closed: `invokespecialCurrentClassFor`
    //      derives the JVMS current class from the receiver chain, which is wrong when a bytecode
    //      transform (Hilt's `@AndroidEntryPoint`) inserts a class after kotlinc.
    //
    //  (b) Compile: a copied body reads a non-public member inherited from the external super. The later
    //      `SyntheticAccessorLowering` synthesizes an `access$<member>` whose receiver,
    //      `<userClass>_INTERP` (which extends `Any`), is not a subtype of the super. A member declared on
    //      `userClass` itself is fine, because the retargeter casts the receiver back to `userClass`.
    //
    // (b) alone is not sufficient: `Fragment.onViewCreated` is public, so a subclass whose only hazard is
    // `super.onViewCreated()` reads no non-public inherited member, and only (a) catches it.
    //
    // Refusing is cheap (the class stays native); admitting wrongly is a crash. A class whose supertypes
    // are all user classes (`RadialEmitter : Emitter`) returned early above and stays hot-reloadable.
    val superFqn = externalSuper.fqNameWhenAvailable?.asString()
      ?: externalSuper.name.asString()
    // [splittableFunctionsOf], not `filterIsInstance<IrSimpleFunction>()`: a member this guard cannot see
    // is a member whose hazard it silently clears, e.g. an accessor `val x get() = super.foo()`.
    val splittable = splittableFunctionsOf(userClass.declarations, userClass)
    val superCallFn = splittable
      .firstOrNull { fn ->
        val body = originalBodies[fn] ?: return@firstOrNull false
        bodyIssuesSuperCall(body)
      }
    val nonPublicInheritedFn = splittable
      .firstOrNull { fn ->
        val body = originalBodies[fn] ?: return@firstOrNull false
        bodyAccessesNonPublicInheritedMember(body, userClass)
      }
    // Neither hazard: admit. Most `ViewModel`, `Modifier.Node`, `RoomDatabase` and cross-module
    // subclasses land here and stay hot-reloadable.
    if (superCallFn == null && nonPublicInheritedFn == null) return null
    val why = when {
      superCallFn != null && nonPublicInheritedFn != null ->
        "body ${superCallFn.name.asString()} issues a `super.<method>()` call, and body " +
          "${nonPublicInheritedFn.name.asString()} accesses a non-public inherited member"
      superCallFn != null ->
        "body ${superCallFn.name.asString()} issues a `super.<method>()` call, which would cross " +
          "into $superFqn through the interpreter"
      else ->
        "body ${nonPublicInheritedFn!!.name.asString()} accesses a non-public member inherited " +
          "from $superFqn"
    }
    return SkipDecision(
      SkipReasonCode.VIEW_RECEIVER_SUBTYPE,
      detail = "class extends a non-user (framework/library) supertype ($superFqn) AND $why. " +
        "Skipping (left native).",
      stage = "extension",
      exceptionClass = null,
    )
  }

  /**
   * Per-member half of [wouldTripViewReceiverSubtype], and the half that normally fires. Returns the
   * reason phrase when [fn] itself carries one of the two hazards, or `null` when it is safe to rewrite
   * and sibling. [externalSuper] is the class's external supertype, passed in so the caller can hoist
   * that walk out of its member loop.
   *
   * Deciding per member keeps the rest of the class hot-reloadable. Activities and Fragments routinely
   * have one member that calls `super` or touches a protected framework member next to @Composable
   * members that are perfectly safe; refusing the whole class would make edits to those composables
   * apply with no visible change. It is sound because:
   *
   *  1. The hazard cannot survive the refusal. `copyMethodsToSibling` copies out of [originalBodies] and a
   *     refused member never enters it, so its body never reaches the sibling and
   *     `SyntheticAccessorLowering` never sees a `<userClass>_INTERP` receiver for it. The class-level
   *     check still runs afterwards as a backstop.
   *  2. A copied member calling a native one is the normal case. [SiblingBodyRetargeter] leaves calls
   *     pointing at the original `<userClass>.foo` and only casts the receiver back to `<userClass>`, and
   *     at runtime `Interpreter.dispatch` has already put the real instance in local 0, so a native callee
   *     runs on ART and a rewritten one re-enters the interpreter. Suspend, generic, inline,
   *     parameterized-value-class, `<init>` and `::privateFun` members already work this way.
   *  3. [admitAccessor] applies the same rule to property accessors.
   *  4. The class-level surfaces are out of reach. [isInstanceShadowEligibleForCtorCopy] returns `false`
   *     for any class whose super-chain reaches a non-user class, so constructor and `init {}` bodies are
   *     never copied. [copyUserFieldsToSibling] drops any initializer that reads a value parameter, and an
   *     inherited member access reads `this`, so a hazardous initializer is already skipped.
   *  5. If every member is refused, nothing is copied, the `hasCopiedMembers` gate drops the empty
   *     sibling, and the class is fully native: the same outcome as a class-level skip.
   */
  private fun viewReceiverMemberHazard(
    fn: IrSimpleFunction,
    userClass: IrClass,
    externalSuper: IrClass,
  ): String? {
    // During [rewriteUserClassBodies] `fn.body` is the original; the stash lookup keeps this correct for a
    // later caller. Same fallback order as [admitAccessor].
    val body = originalBodies[fn] ?: fn.body ?: return null
    val superFqn = externalSuper.fqNameWhenAvailable?.asString() ?: externalSuper.name.asString()
    if (bodyIssuesSuperCall(body)) {
      return "issues a `super.<method>()` call, which would cross into $superFqn through the " +
        "interpreter"
    }
    if (bodyAccessesNonPublicInheritedMember(body, userClass)) {
      return "accesses a non-public member inherited from $superFqn"
    }
    return null
  }

  /**
   * `true` if [body] contains a super-qualified call (`super.foo(...)`), hazard (a) of
   * [wouldTripViewReceiverSubtype].
   *
   * Counts every super call, not only those into the external supertype. A super call into a user
   * supertype is normally resolved inside the interpreter by `StackInterpreter.walkInterpreterDispatch`,
   * but only while that supertype is registered, and it is not when it was itself refused (an
   * `exclude(...)`, a later gate, an incremental compile that did not re-emit it). The fallback is the
   * hazardous ART-bridge path, so over-counting is the safe direction.
   *
   * Walks the whole body: a super call inside a lambda, local function or anonymous object is copied to
   * the sibling too.
   */
  private fun bodyIssuesSuperCall(body: IrBody): Boolean {
    var found = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrCall && element.superQualifierSymbol != null) {
          found = true
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * Walks [cls]'s class super-chain and returns the first supertype that is neither `kotlin.Any` nor a
   * user-source class of this module (for example `android.view.View`, `androidx.lifecycle.ViewModel`,
   * `androidx.fragment.app.Fragment`). Returns `null` when the chain is all user classes down to `Any`;
   * those hierarchies stay hot-reloadable.
   *
   * "User-source" means [IrOrigins.isDefined]: classes compiled in this module have origin `DEFINED`,
   * while classpath classes (the SDK, AARs, other modules, and `kotlin.Any`) are
   * `IR_EXTERNAL_DECLARATION_STUB`. [shouldEmitSibling] uses the same signal, so the detector and the
   * emitter agree on what user code is.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun firstNonAnyClassSupertype(cls: IrClass): IrClass? {
    val superOwner = cls.superTypes
      .firstOrNull { it.classOrNull?.owner?.kind == ClassKind.CLASS }
      ?.classOrNull?.owner
      ?: return null
    return superOwner.takeIf { it.symbol != pluginContext.irBuiltIns.anyClass }
  }

  private fun crossPackageInheritedMemberHazard(
    fn: IrSimpleFunction,
    userClass: IrClass,
    userSuper: IrClass,
  ): String? {
    val body = originalBodies[fn] ?: fn.body ?: return null
    if (!bodyAccessesNonPublicInheritedMember(body, userClass, crossPackageOnly = true)) return null
    val superFqn = userSuper.fqNameWhenAvailable?.asString() ?: userSuper.name.asString()
    return "accesses a non-public member inherited from $superFqn in another package"
  }

  private fun isInOtherPackage(declClass: IrClass, userClass: IrClass): Boolean =
    declClass.getPackageFragment().packageFqName != userClass.getPackageFragment().packageFqName

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun firstExternalNonAnyClassSupertype(cls: IrClass): IrClass? {
    val anyClass = pluginContext.irBuiltIns.anyClass
    val visited = HashSet<IrClass>()
    var current: IrClass? = cls
    while (current != null) {
      if (!visited.add(current)) return null
      val classSuperType = current.superTypes
        .firstOrNull { it.classOrNull?.owner?.kind == ClassKind.CLASS }
        ?: return null
      val superOwner = classSuperType.classOrNull?.owner ?: return null
      // `Any` is the terminal: no external class above it.
      if (superOwner.symbol == anyClass) return null
      // A non-`Any`, non-user class supertype: report it.
      if (!IrOrigins.isDefined(superOwner.origin)) return superOwner
      // User-source super (itself siblinged): keep walking up.
      current = superOwner
    }
    return null
  }

  /**
   * `true` if [body] accesses a non-public member (a function via [IrCall] or [IrFunctionReference], or a
   * field via `IrGetField`/`IrSetField`) declared on a supertype of [userClass] rather than on
   * [userClass] itself. Non-public includes `private`, `protected`, `internal` and every Java visibility
   * (`protected`, `protected static`, package-private).
   *
   * Only inherited members matter. The retargeter casts the receiver of a call to a member declared on
   * [userClass] back to `<userClass>`, so the accessor the backend synthesizes type-checks; a real `View`
   * subclass reading its own private field or method compiles and links, and must stay siblinged. For a
   * member declared on a supertype no such cast applies, the receiver stays `<userClass>_INTERP`, and the
   * backend fails with "Dispatch receiver type <userClass>_INTERP is not a subtype of <super>".
   *
   * `protected` counts even though same-class access needs no accessor: relocated into the sibling, which
   * does not extend the declaring super, the access is no longer from a subtype, so the backend bridges
   * it like a private one. Public members never need an accessor.
   *
   * Inherited members are usually referenced through a fake override declared on [userClass] whose
   * `overriddenSymbols` lead to the real declaration (`MainActivityViewModel : ViewModel` setting `state`
   * goes through a fake-override `<set-state>` parented on the subclass), so each referenced member is
   * resolved to its root declaration first. An `access$…` call already present in the IR is handled
   * separately by [containsSyntheticAccessorCall].
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun bodyAccessesNonPublicInheritedMember(
    body: IrBody,
    userClass: IrClass,
    crossPackageOnly: Boolean = false,
  ): Boolean {
    fun counts(declClass: IrClass): Boolean = !crossPackageOnly || isInOtherPackage(declClass, userClass)

    // Phrased as "not public", never as a list of non-public singletons. A `DescriptorVisibility` is
    // compared by identity, and Java visibilities have their own singletons:
    //
    //   java `protected`        → `JavaDescriptorVisibilities.PROTECTED_AND_PACKAGE`
    //   java `protected static` → `JavaDescriptorVisibilities.PROTECTED_STATIC_VISIBILITY`
    //   java package-private    → `JavaDescriptorVisibilities.PACKAGE_VISIBILITY`
    //
    // A list of `DescriptorVisibilities.*` values would answer `false` for every member of every Java
    // supertype, i.e. the whole Android framework (`View.setMeasuredDimension` is
    // `PROTECTED_AND_PACKAGE`, not `DescriptorVisibilities.PROTECTED`). This also matches the backend:
    // `SyntheticAccessorLowering.isAccessible` treats only `ACC_PUBLIC` as accessible. `internal` is
    // JVM-public and so over-counted here, deliberately; since the verdict is per member and limited to
    // members inherited from a supertype ([rootDeclaringClassIsInheritedSuper]), the over-count costs at
    // most one method.
    fun isNonPublic(v: org.jetbrains.kotlin.descriptors.DescriptorVisibility?): Boolean =
      v != null && v != DescriptorVisibilities.PUBLIC
    var found = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        when (element) {
          is IrCall -> {
            val callee = element.symbol.owner
            if (isNonPublic(callee.visibility) &&
              rootDeclaringClassIsInheritedSuper(callee, userClass) &&
              rootDeclaringClassOf(callee)?.let(::counts) == true
            ) {
              found = true
              return
            }
          }
          // A callable reference (`::setMeasuredDimension`) to an inherited member is the same hazard
          // through a different node: it lowers to a class whose `invoke` calls the target with the
          // sibling as receiver, and the backend bridges it with the same unbuildable `access$…`.
          // Constructors cannot be inherited, so narrowing to `IrSimpleFunction` loses nothing.
          is IrFunctionReference -> {
            val target = element.symbol.owner as? IrSimpleFunction
            if (target != null &&
              isNonPublic(target.visibility) &&
              rootDeclaringClassIsInheritedSuper(target, userClass) &&
              rootDeclaringClassOf(target)?.let(::counts) == true
            ) {
              found = true
              return
            }
          }
          is org.jetbrains.kotlin.ir.expressions.IrFieldAccessExpression -> {
            val field = element.symbol.owner
            val declParent = field.parent
            // Fields are not fake-overridden (only their accessors are), so a field declared on another
            // class is genuinely inherited. Most inherited field reads go through a fake-override
            // accessor call handled above; this catches a direct cross-class field access.
            if (declParent is IrClass &&
              isStrictSupertypeOfUser(declParent, userClass) &&
              isNonPublic(field.visibility) &&
              counts(declParent)
            ) {
              found = true
              return
            }
          }
        }
        element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * `true` if the root declaration of [fn] (following fake overrides through `overriddenSymbols`) lives
   * on a strict supertype of [userClass], i.e. [fn] is an inherited member. A member [userClass]
   * declares itself, or one on an unrelated class, returns `false`. The walk is transitive because a fake
   * override can chain through several intermediate supers.
   *
   * "Is a supertype", not "is not [userClass]": the assertion this guard pre-empts needs the accessor's
   * dispatch-receiver argument to be the sibling's own `this`, and `this` only reaches members the class
   * inherits. A call on any other receiver (`helper.internalFun()`, or Compose's
   * `ComposableSingletons$<File>Kt.getLambda$<id>$<module>()`, which is `internal` and therefore not
   * public) passes that receiver's own type, which matches the parameter by construction. Counting those
   * would refuse every composable inside a framework subclass for no benefit. `Any` is excluded in
   * [isStrictSupertypeOfUser] for the same reason: the sibling is an `Any`.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun rootDeclaringClassIsInheritedSuper(fn: IrSimpleFunction, userClass: IrClass): Boolean {
    val declClass = rootDeclaringClassOf(fn) ?: return false
    return isStrictSupertypeOfUser(declClass, userClass)
  }

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun rootDeclaringClassOf(fn: IrSimpleFunction): IrClass? {
    val seen = HashSet<IrSimpleFunction>()
    var current: IrSimpleFunction = fn
    while (current.isFakeOverride) {
      if (!seen.add(current)) break
      // Take the first overridden symbol: single class inheritance means at most one class-declared
      // root, and an interface default is external anyway.
      val next = current.overriddenSymbols.firstOrNull()?.owner ?: break
      current = next
    }
    return current.parent as? IrClass
  }

  /**
   * `true` if [declClass] is a strict supertype of [userClass]: the only relation that lets a non-public
   * member of [declClass] be reached through [userClass]'s own `this`, and so hand
   * `SyntheticAccessorLowering` a `<userClass>_INTERP` receiver for a `<declClass>`-typed parameter.
   *
   * `Any` is excluded: it is the sibling's only supertype, so an accessor for a protected `Object` member
   * (`clone`, `finalize`) type-checks against the sibling.
   *
   * Compares symbols rather than `IrClass` identity, because an external declaration can be deserialized
   * more than once in one compilation. Walks the whole supertype closure, interfaces included, because a
   * fake override's root can sit on an interface.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun isStrictSupertypeOfUser(declClass: IrClass, userClass: IrClass): Boolean {
    if (declClass.symbol == userClass.symbol) return false
    if (declClass.symbol == pluginContext.irBuiltIns.anyClass) return false
    val seen = HashSet<IrClassSymbol>()
    val queue = ArrayDeque<IrClass>()
    queue += userClass
    while (queue.isNotEmpty()) {
      val current = queue.removeFirst()
      if (!seen.add(current.symbol)) continue
      if (current.symbol != userClass.symbol && current.symbol == declClass.symbol) return true
      for (t in current.superTypes) {
        t.classOrNull?.owner?.let { queue += it }
      }
    }
    return false
  }

  /**
   * Validates a fully built [sibling] before it is added to the module (fail-safe guard part 1b):
   *
   *  1. Kotlin's [validateIr] with a conservative config (`checkTreeConsistency` and
   *     `checkUnboundSymbols` only, no type or scope checkers). This catches IR the backend would choke on
   *     (unbound symbols, broken parents, dangling references) without flagging the deliberate
   *     cross-class reads that `SyntheticAccessorLowering` legalizes later, so a working sibling reports
   *     no errors.
   *  2. Backend invariants the validator does not cover; see [checkBackendCtorInvariants].
   *
   * @return a [SkipDecision] for the first problem found, or `null` if the sibling is safe to emit.
   */
  private fun validateSibling(sibling: IrClass, siblingLabel: String): SkipDecision? {
    // Layer 1: the general IR validator.
    var firstError: String? = null
    runCatching {
      validateIr(
        sibling,
        pluginContext.irBuiltIns,
        IrValidatorConfig(checkTreeConsistency = true, checkUnboundSymbols = true),
      ) { error ->
        if (firstError == null) firstError = error.message
      }
    }.onFailure { t ->
      // The validator itself threw on a malformed node, which also means the IR is bad.
      if (firstError == null) firstError = "${t::class.java.simpleName}: ${t.message}"
    }
    val err = firstError
    if (err != null) {
      return SkipDecision(
        SkipReasonCode.INVALID_IR,
        detail = err.lineSequence().firstOrNull().orEmpty().take(400),
        stage = "validation",
        exceptionClass = null,
      )
    }

    // Layer 2: backend invariants the validator does not cover.
    return checkBackendCtorInvariants(sibling, siblingLabel)
  }

  /**
   * Checks backend invariants that [validateIr] does not:
   *
   *  - Every real constructor on the sibling has exactly one `IrDelegatingConstructorCall` among the
   *    direct statements of its body (the backend's `delegationKind` check). The synthetic primary
   *    constructor from [buildInterpShell] always does; this guards future paths. Only direct children
   *    count, so a local class's own delegation inside a constructor body is not miscounted.
   *  - `hotswanInit` static helpers must not combine a re-emitted super delegation with shapes the
   *    verifier or kotlinc's coroutine codegen rejects (see the checks below).
   *
   * Static helpers are deliberately not required to have zero delegating calls: a helper re-emits a user
   * super's `super(...)` as an `IrDelegatingConstructorCall`, which lowers to a valid
   * `INVOKESPECIAL <super>.<init>` on the carrier that the runtime redirects to the super's own helper.
   * Such a rule would wrongly skip every `RadialEmitter : Emitter` chain of new classes.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun checkBackendCtorInvariants(sibling: IrClass, siblingLabel: String): SkipDecision? {
    for (decl in sibling.declarations) {
      // (1) Real constructors: exactly one delegation.
      if (decl is IrConstructor) {
        val body = decl.body as? IrBlockBody ?: continue
        val delegations = body.statements.count { it is IrDelegatingConstructorCall }
        if (delegations != 1) {
          return SkipDecision(
            SkipReasonCode.CTOR_NO_DELEGATION,
            detail = "constructor on $siblingLabel has $delegations delegating " +
              "constructor call(s) in its body; the JVM backend requires exactly 1 " +
              "(delegationKind invariant)",
            stage = "validation",
            exceptionClass = null,
          )
        }
        continue
      }
      // (2) `hotswanInit` static helpers: a re-emitted non-`Any` super delegation plus an object
      //     construction anywhere in the same helper is verifier-invalid ("Expected value generated
      //     with NEW"), whether the `NEW` is in the delegation's arguments, a copied `init {}` or a field
      //     initializer. It is a backend exception, so it would fail the user's build. The class's own
      //     delegation sits alone in `hotswanInit$super`, so (2) and (2c) only find a local class's; (2b)
      //     still checks it.
      if (decl is IrSimpleFunction &&
        (decl.name.asString() == CTOR_STATIC_HELPER_NAME || decl.name.asString() == CTOR_SUPER_HELPER_NAME)
      ) {
        if (helperHasSuperDelegationConstructingAnObject(decl.body)) {
          return SkipDecision(
            SkipReasonCode.HELPER_SUPER_CTOR_NEW_ARG,
            detail = "static helper $CTOR_STATIC_HELPER_NAME on $siblingLabel re-emits a " +
              "super-constructor delegation AND constructs an object (a `new`, including " +
              "a `throw`) in the same helper — in the delegation's arguments, an `init{}` " +
              "block or a field initialiser; lowered that is NEW…INVOKESPECIAL <init> " +
              "beside an uninitialized carrier in a static method, which the JVM verifier " +
              "rejects (Expected value generated with NEW)",
            stage = "validation",
            exceptionClass = null,
          )
        }
        // (2b) Backstop: a helper that re-emits a non-`Any` super `<init>` delegation lowers to
        //      `aload <self>; …; INVOKESPECIAL <super>.<init>`, which the verifier rejects on a carrier
        //      parameter. The primary fix is the `superYieldsCtorHelperBody` check in
        //      `isInstanceShadowEligibleForCtorCopy`, which prevents building such a helper when the super
        //      has no redirectable helper, so this normally never fires. A super that does carry its own
        //      helper (`RadialEmitter : Emitter(val cfg)`) is intentionally not flagged: that bytecode is
        //      only interpreted, never loaded by the JVM, and the runtime redirects the carrier `<init>`
        //      to the registered super helper.
        // (2c) The same redirectable carrier `<init>`, but with a suspend construct in the same helper.
        //      (2b)'s exemption assumes nothing verifies the helper; kotlinc's coroutine codegen analyses
        //      `hotswanInit` at compile time with the verifier's rule, so the build would fail. Checked
        //      before (2b), which only fires for an unredirectable super.
        val coroutineSuper = helperCarrierSuperDelegationWithCoroutine(decl.body)
        if (coroutineSuper != null) {
          return SkipDecision(
            SkipReasonCode.HELPER_SUPER_CTOR_COROUTINE_ANALYSED,
            detail = "static helper $CTOR_STATIC_HELPER_NAME on $siblingLabel re-emits an " +
              "INVOKESPECIAL $coroutineSuper.<init> on the carrier (self) param AND the same " +
              "helper carries a suspend construct (a coroutine in a field initialiser or " +
              "`init{}`). kotlinc's coroutine codegen runs an ASM analysis over the helper at " +
              "COMPILE time and rejects the carrier receiver (Expected value generated with " +
              "NEW), which surfaces as `Couldn't transform method node: " +
              "$CTOR_STATIC_HELPER_NAME` and fails the BUILD; skipping (left native)",
            stage = "validation",
            exceptionClass = null,
          )
        }
        val danglingSuper = helperSuperDelegationWithUnredirectableTarget(decl.body)
        if (danglingSuper != null) {
          return SkipDecision(
            SkipReasonCode.HELPER_SUPER_CTOR_ON_CARRIER,
            detail = "static helper $CTOR_STATIC_HELPER_NAME on $siblingLabel re-emits an " +
              "INVOKESPECIAL $danglingSuper.<init> on the carrier (self) param — the JVM " +
              "verifier requires an <init> receiver produced by NEW, not a pre-existing " +
              "carrier (Expected value generated with NEW). The super yields no " +
              "interpreter-redirectable hotswanInit, so this delegation is also dangling " +
              "at runtime; skipping (left native).",
            stage = "validation",
            exceptionClass = null,
          )
        }
      }
    }
    return null
  }

  /**
   * The internal name of the super whose `<init>` this helper re-emits on the carrier, but only when the
   * same body also carries a suspend construct; `null` otherwise.
   *
   * Both halves are required. A suspend lambda in a property initializer compiles on its own, and so does
   * a defaulted constructor parameter forwarded to a superclass; only both in one class produce
   * `Couldn't transform method node: hotswanInit`. Flagging the super delegation alone would drop the
   * sibling of every working `Sub : Super(arg)` whose super carries its own helper.
   *
   * "Suspend construct" is deliberately broad (a suspend function declared or referenced anywhere in the
   * helper), because what matters is whether kotlinc's coroutine codegen will walk this method.
   * Over-matching leaves one class native; under-matching fails the user's build.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun helperCarrierSuperDelegationWithCoroutine(body: IrBody?): String? {
    if (body == null) return null
    var superName: String? = null
    var sawSuspend = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (superName == null && element is IrDelegatingConstructorCall) {
          val targetClass = element.symbol.owner.parentAsClass
          if (targetClass.symbol != pluginContext.irBuiltIns.anyClass) {
            superName = JvmDescriptors.internalNameOf(targetClass) ?: targetClass.name.asString()
          }
        }
        if (!sawSuspend) {
          when {
            element is IrSimpleFunction && element.isSuspend -> sawSuspend = true
            element is IrFunctionExpression && element.function.isSuspend -> sawSuspend = true
            element is IrCall && element.symbol.owner.isSuspend -> sawSuspend = true
          }
        }
        // Keep walking after each hit: the delegation and the suspend lambda live in different subtrees,
        // so returning early would miss the second fact.
        element.acceptChildrenVoid(this)
      }
    })
    return superName?.takeIf { sawSuspend }
  }

  /**
   * The internal name of the non-`Any` super whose `<init>` this helper re-emits when that super yields
   * no `hotswanInit` helper of its own, so the runtime has nowhere to redirect the carrier `<init>`: the
   * dangling, verifier-invalid case. `null` for an `Any` super (never re-emitted) or a super with its own
   * helper (interpreter-redirectable, kept).
   */
  private fun helperSuperDelegationWithUnredirectableTarget(body: IrBody?): String? {
    if (body == null) return null
    var result: String? = null
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (result != null) return
        if (element is IrDelegatingConstructorCall) {
          val targetClass = element.symbol.owner.parentAsClass
          if (targetClass.symbol != pluginContext.irBuiltIns.anyClass &&
            !superYieldsCtorHelperBody(targetClass)
          ) {
            result = JvmDescriptors.internalNameOf(targetClass) ?: targetClass.name.asString()
            return
          }
        }
        element.acceptChildrenVoid(this)
      }
    })
    return result
  }

  /**
   * `true` if [body] (a `hotswanInit` helper) re-emits a non-`Any` `IrDelegatingConstructorCall` and also
   * constructs an object (a real `NEW`) anywhere in the same body. Lowered, that is
   * `NEW … INVOKESPECIAL <init>` next to a delegation on an uninitialized carrier inside a static method,
   * which `UninitializedStoresProcessor` rejects with "Expected value generated with NEW".
   *
   * The whole body is scanned, not only the delegation's arguments: the processor tracks uninitialized
   * values across the method, so a `NEW` in an `init {}` block (including a `throw`) or a field
   * initializer is just as fatal. The backend error happens after this extension returns, so it would
   * fail the user's build. The delegation test is still required: an `Any`-super class that constructs
   * something in `init {}` re-emits no delegation and compiles fine.
   *
   * This is a refusal, not a repair: the class stays native and keeps working. It no longer fires for
   * the class's own delegation, which lives alone in [CTOR_SUPER_HELPER_NAME]; it still fires for a
   * local class declared in the constructor body whose own constructor delegates to a non-`Any` super
   * (conservative, and the nested-fold guard relies on it).
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun helperHasSuperDelegationConstructingAnObject(body: IrBody?): Boolean {
    if (body == null) return false
    var hasNonAnyDelegation = false
    var constructsAnObject = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrDelegatingConstructorCall) {
          // An `Any` super delegation is dropped, never re-emitted, so it cannot pair with a `NEW`.
          if (element.symbol.owner.parentAsClass.symbol != pluginContext.irBuiltIns.anyClass) {
            hasNonAnyDelegation = true
          }
        }
        if (element is org.jetbrains.kotlin.ir.expressions.IrConstructorCall &&
          emitsRealNewInstruction(element)
        ) {
          constructsAnObject = true
        }
        if (hasNonAnyDelegation && constructsAnObject) return
        element.acceptChildrenVoid(this)
      }
    })
    return hasNonAnyDelegation && constructsAnObject
  }

  /**
   * `true` if [call] lowers to a JVM `NEW` instruction. An `IrConstructorCall` of a `@JvmInline value
   * class` (`W("")`) erases to its underlying value and emits no `NEW`, so it cannot take part in the
   * uninitialized-stores hazard; counting it would refuse shapes such as
   * `class Sub(c: Int) : Base(c) { var v: W = W("") }` that compile fine (see `CtorHelperSuperCallTest`).
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun emitsRealNewInstruction(
    call: org.jetbrains.kotlin.ir.expressions.IrConstructorCall,
  ): Boolean {
    return !call.symbol.owner.parentAsClass.isValue
  }

  /** `true` iff [expr] contains an `IrConstructorCall` (a `NEW <Class>(…)`). */
  private fun containsConstructorCall(expr: IrExpression): Boolean {
    var found = false
    expr.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is org.jetbrains.kotlin.ir.expressions.IrConstructorCall) {
          found = true
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    if (!found && expr is org.jetbrains.kotlin.ir.expressions.IrConstructorCall) found = true
    return found
  }

  /**
   * Keys of every ineligibility already recorded in this compilation. The emit filter is consulted more
   * than once per class ([rewriteUserClassBodies] mirrors [emitInterpSiblings], and
   * [isInstanceShadowEligibleForCtorCopy] consults it on a super), so recording must be idempotent, as
   * [serializableObjectSkipsRecorded] is.
   */
  private val ineligibilityRecorded = HashSet<String>()

  /**
   * The dedup key, which also decides how many rows a verdict produces per file.
   *
   * Normally `code|source|fqn`. The source path is included because the manifest is per file: keying on
   * the FQN alone would let one file's record swallow another's and leave the second reporting
   * `count: 0`, a false clean result (see [SkipManifest.writeAll]).
   *
   * [SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX] is keyed per file only. It applies to every class in a
   * vendor-prefixed package with the same remedy each time, so one row per file states it once instead
   * of one row per class.
   */
  private fun ineligibilityKey(code: SkipReasonCode, sourceFile: String?, fqn: String): String =
    if (code == SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX) {
      "${code.code}|${sourceFile ?: fqn}"
    } else {
      "${code.code}|${sourceFile ?: "?"}|$fqn"
    }

  /**
   * Records a refused file facade (`<File>Kt`), which carries every top-level function in [file]. It has
   * no `IrClass`, so it cannot go through [recordSkip].
   */
  private fun recordFacadeIneligibility(file: IrFile, code: SkipReasonCode) {
    runCatching {
      if (!code.reportedToUser) return
      // Report the facade name kotlinc will actually emit. Re-deriving it from `packageFqName` and
      // `fileFacadeSimpleName` disagrees under `@file:JvmPackageName`/`@file:JvmMultifileClass` and would
      // name a class that does not exist; `recordFacadeSkip` resolves it the same way.
      val fqn = runCatching { fileFacadeInternalName(file).replace('/', '.') }.getOrNull()
        ?: return
      val source = runCatching { file.fileEntry.name }.getOrNull()
      if (!ineligibilityRecorded.add(ineligibilityKey(code, source, fqn))) return
      skipRecords += SkipRecord(
        fqClassName = fqn,
        reasonCode = code,
        detail = "The top-level functions in this file are not hot-reloadable: HotSwan does " +
          "not rewrite the '$fqn' file facade (${code.code}), so every top-level function it " +
          "carries — including every top-level @Composable — stays native.",
        sourceFile = source,
        superClass = null,
        stage = "filter",
        exceptionClass = null,
      )
    }
  }

  /**
   * Turns one emit-filter verdict into a [SkipRecord], or into nothing.
   *
   * [ineligibilityOf] names every gate; only codes whose [SkipReasonCode.reportedToUser] is `true` reach
   * `skipped-patterns.json`, the `SKIPPED` compiler line and the per-source-file refusal manifest the IDE reads.
   * That flag, not this call site, decides what is reported, so each new code states its own answer. The
   * high-population gates (nested or local classes, unsupported kinds, value classes, synthetic origins)
   * stay silent on purpose; the reasoning is next to each constant.
   *
   * The flag is read here and in [recordFacadeIneligibility], the two recorders the structural gates use.
   * The fail-safe codes go to [recordSkip], `recordFacadeSkip` and `recordInvalidSiblingNameSkip` directly
   * and are not filtered by it, so the flag is a policy for structural verdicts, not a global switch.
   */
  private fun recordIneligibility(cls: IrClass, code: SkipReasonCode) {
    // Best-effort, like `reportSkips` and `writeRefusalManifests`: a diagnostic must never break a build
    // that would otherwise succeed, and `InterpreterIrGenerationExtension.generate` does not wrap this
    // pass in a catch. The `collectUserClasses` call site passes framework-packaged classes, whose
    // supertype walk in `structuralIneligibilityOf` can throw on an unbound symbol.
    runCatching { recordIneligibilityOrThrow(cls, code) }
  }

  private fun recordIneligibilityOrThrow(cls: IrClass, code: SkipReasonCode) {
    // Attribution before the gate. A config gate ([configIneligibilityOf]) claims "this could have
    // hot-reloaded, and here is what stopped it", which is only true when no shape gate would have
    // refused it anyway. So shape gates win (and they are silent, so the record disappears); for example
    // `ComposableSingletons$…Kt` must not be reported as `EXCLUDED_BY_CONFIG`. Then the other config
    // gate: a framework-packaged `Application` must be told that Android creates it before HotSwan
    // starts, not to rename its package, because renaming would not make it hot-reloadable either.
    val attributed = structuralIneligibilityOf(cls) ?: configIneligibilityOf(cls) ?: code
    // [SkipReasonCode.reportedToUser] decides, per code, whether a structural verdict reaches the user.
    if (!attributed.reportedToUser) return
    // OBJECT_SERIALIZABLE_IDENTITY records itself at its own gate, with its own detail.
    if (attributed == SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY) return
    // Passing the emit filter is necessary but not sufficient: `emitInterpSiblings` drops a sibling that
    // would carry nothing (`droppedEmpty`). Telling the user their `exclude(...)` cost them such a class
    // (`class Holder { class Nested { … } }`, empty sibling) would be false. Both tests below guard that;
    // the `$` name test catches `ComposableSingletons$<File>Kt`, which has members and so passes the
    // emptiness test.
    if ('$' in cls.name.asString()) return
    if (!couldYieldNonEmptySibling(cls)) return
    val fqn = cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()
    val source = runCatching { (cls.parent as? IrFile)?.fileEntry?.name }.getOrNull()
    if (!ineligibilityRecorded.add(ineligibilityKey(attributed, source, fqn))) return
    recordSkip(
      cls,
      SkipDecision(
        code = attributed,
        detail = ineligibilityDetail(fqn, attributed),
        stage = "filter",
        exceptionClass = null,
      ),
    )
  }

  /**
   * A conservative pre-build approximation of `hasCopiedMembers` in [emitInterpSiblings]: could a
   * sibling for [cls] carry anything at all?
   *
   * Used only to decide whether a config refusal is worth reporting, never to decide what is emitted.
   * A class with a non-`Any` class supertype is always treated as possibly non-empty. Note that
   * `hasCopiedMembers` does not count the `$hotswanOriginalShape` stamp, so that branch can name a class
   * whose sibling would be dropped as empty.
   */
  private fun couldYieldNonEmptySibling(cls: IrClass): Boolean {
    val hasClassSuper = cls.superTypes.any {
      it != pluginContext.irBuiltIns.anyType && it.classOrNull?.owner?.kind == ClassKind.CLASS
    }
    if (hasClassSuper) return true
    return cls.declarations.any { d ->
      (d is IrSimpleFunction && !d.isFakeOverride) ||
        // A property contributes a copied backing field or a copied custom-bodied accessor;
        // `object AppTheme { val colors @Composable get() = … }` has only the latter.
        (d is IrProperty && (d.backingField != null || splittableFunctionsOf(listOf(d)).isNotEmpty())) ||
        d is IrField
    }
  }

  private fun ineligibilityDetail(fqn: String, code: SkipReasonCode): String = when (code) {
    SkipReasonCode.EXCLUDED_BY_CONFIG ->
      "'$fqn' matches a `hotSwanCompiler { exclude(\"…\") }` pattern in this build, or " +
        "carries @HotPathArt. HotSwan honours that and leaves it entirely native, so edits " +
        "to it need a rebuild. Remove the pattern/annotation to make it hot-reloadable."
    SkipReasonCode.FRAMEWORK_ENTRY_SUBCLASS ->
      "'$fqn' is a subclass/implementor of the framework-entry family (Application, " +
        "Service, BroadcastReceiver, ContentProvider, AppComponentFactory, " +
        "androidx.startup.Initializer). Android instantiates these BEFORE " +
        "HotSwanV2Initializer installs the v2 dispatcher, so HotSwan leaves them native " +
        "rather than risk a pre-Root dispatch at first launch."
    SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX ->
      "'$fqn' lives in a package HotSwan treats as a framework package (java./kotlin./" +
        "android./androidx./com.google.android./org.jetbrains.*), so it is never collected " +
        "as user code. Move it to a non-vendor package to make it hot-reloadable."
    else -> "'$fqn' was refused by the ${code.code} emit-filter gate."
  }

  /** Append a structured skip record + mirror it to the optional test sink. */
  private fun recordSkip(userClass: IrClass, decision: SkipDecision) {
    val record = SkipRecord(
      fqClassName = userClass.fqNameWhenAvailable?.asString() ?: userClass.name.asString(),
      reasonCode = decision.code,
      detail = decision.detail,
      sourceFile = (userClass.parent as? IrFile)?.let { runCatching { it.fileEntry.name }.getOrNull() },
      superClass = userClass.superTypes
        .firstOrNull {
          it != pluginContext.irBuiltIns.anyType &&
            it.classOrNull?.owner?.kind == ClassKind.CLASS
        }
        ?.classFqName?.asString(),
      stage = decision.stage,
      exceptionClass = decision.exceptionClass,
    )
    skipRecords += record
  }

  /**
   * Restores the rewritten top-level function bodies (and removes their stash entries) when a
   * `<File>Kt_INTERP` sibling is dropped, so the facade keeps no orphan dispatch stub.
   */
  private fun restoreTopLevelBodies(fns: List<IrSimpleFunction>) {
    for (fn in fns) {
      val original = originalBodies.remove(fn) ?: continue
      fn.body = original
    }
  }

  /** Record a skip keyed by a file-facade `<File>Kt` (no user IrClass). */
  private fun recordFacadeSkip(file: IrFile, decision: SkipDecision) {
    skipRecords += SkipRecord(
      fqClassName = runCatching { fileFacadeInternalName(file).replace('/', '.') }
        .getOrNull() ?: file.fileEntry.name,
      reasonCode = decision.code,
      detail = decision.detail,
      sourceFile = runCatching { file.fileEntry.name }.getOrNull(),
      superClass = null,
      stage = decision.stage,
      exceptionClass = decision.exceptionClass,
    )
  }

  /**
   * Which generic position makes [fn] unsiblingable, as a user-readable phrase, or `null` if it is not
   * generic. The single definition of "generic" for the splitter, shared by [shouldRewrite],
   * [whyCannotCopyToSibling] and the refusal recorder so the predicate and its message cannot drift.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun genericRefusalPositionOf(fn: IrSimpleFunction): String? = when {
    fn.typeParameters.isNotEmpty() ->
      "declares type parameter(s) <${fn.typeParameters.joinToString { it.name.asString() }}>"
    fn.returnType.classifierOrNull is IrTypeParameterSymbol -> "returns a type variable"
    fn.parameters.any { it.type.classifierOrNull is IrTypeParameterSymbol } ->
      "takes a type-variable parameter"
    else -> null
  }

  /**
   * Records a generic refusal for [member] if it is generic. Called from the `!shouldRewrite(...)` sites,
   * where these declarations are actually filtered: `originalBodies` only holds functions [shouldRewrite]
   * accepted, and `copyMethodsToSibling` starts with `originalBodies[member] ?: continue`, so
   * `whyCannotCopyToSibling`'s `SkipReason.TypeParam` never sees them. That reason only covers a member
   * whose genericity becomes visible after rewriting.
   */
  private fun recordGenericDeclarationSkipIfGeneric(
    ownerInternalName: String?,
    member: IrSimpleFunction,
  ) {
    // Fake overrides are inherited framework members (`findViewById`, `getSystemService`, …) the user
    // never wrote and cannot change. A refusal row must name something the reader wrote.
    if (member.isFakeOverride) return
    val where = genericRefusalPositionOf(member) ?: return
    recordGenericDeclarationSkip(ownerInternalName, member, where)
  }

  /**
   * Records a method-level refusal for a generic declaration, so the manifest shows that one function in
   * an otherwise reloadable file is not hot-reloadable instead of reporting the file as clean. Same
   * `Owner.method` naming and `stage = "validation"` as [recordInvalidSiblingNameSkip].
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun recordGenericDeclarationSkip(
    ownerInternalName: String?,
    member: IrSimpleFunction,
    where: String = genericRefusalPositionOf(member) ?: "is generic",
  ) {
    val ownerFqn = ownerInternalName?.replace('/', '.') ?: "<unknown>"
    val methodName = JvmDescriptors.jvmNameOf(member)
    val sourceFile = runCatching { member.fileOrNull?.fileEntry?.name }.getOrNull()
    skipRecords += SkipRecord(
      fqClassName = "$ownerFqn.$methodName",
      reasonCode = SkipReasonCode.GENERIC_DECLARATION,
      detail = "Method '$methodName' on '$ownerFqn' $where, so it cannot be copied to the " +
        "'${INTERP_SUFFIX.trimStart('_')}' sibling (the deep copy cannot remap type-parameter " +
        "symbols). Left native: it keeps working, but edits to its body need a full build to " +
        "take effect. Other declarations in this file are unaffected.",
      sourceFile = sourceFile,
      superClass = null,
      stage = "validation",
      exceptionClass = null,
    )
  }

  /**
   * Per-member counterpart of the class-level `VIEW_RECEIVER_SUBTYPE` row: this one method stays native,
   * the class keeps its sibling and everything else in it still hot-reloads.
   *
   * It uses the same [SkipReasonCode] because it is the same hazard, so `skipped-patterns.json`, the `w:`
   * warning and the per-source refusal manifest keep their schema and the IDE recognises the code. The
   * row is keyed `<owner>.<method>` like [recordGenericDeclarationSkip] and
   * [recordInvalidSiblingNameSkip], which tells the two granularities apart.
   */
  private fun recordViewReceiverMemberSkip(
    ownerInternalName: String?,
    member: IrSimpleFunction,
    why: String,
    superFqn: String,
  ) {
    val ownerFqn = ownerInternalName?.replace('/', '.') ?: "<unknown>"
    val methodName = JvmDescriptors.jvmNameOf(member)
    val sourceFile = runCatching { member.fileOrNull?.fileEntry?.name }.getOrNull()
    skipRecords += SkipRecord(
      fqClassName = "$ownerFqn.$methodName",
      reasonCode = SkipReasonCode.VIEW_RECEIVER_SUBTYPE,
      detail = "method '$methodName' on '$ownerFqn' $why — which the " +
        "'${INTERP_SUFFIX.trimStart('_')}' sibling (it extends `Any`) cannot carry. Skipping " +
        "this METHOD (left native): it keeps working, but edits to its body need a full build " +
        "to take effect. The REST of '$ownerFqn' is unaffected and still hot-reloads.",
      sourceFile = sourceFile,
      // Carried even though the row is member-keyed: the refusal manifest shows this column, and the
      // framework type HotSwan could not follow is the part of the answer the user can act on.
      superClass = superFqn,
      stage = "validation",
      exceptionClass = null,
    )
  }

  /**
   * Records a per-method [SkipReasonCode.INVALID_SIBLING_NAME] refusal. Unlike [recordSkip] and
   * [recordFacadeSkip], which key a whole class or facade, this keys the method that stayed native as
   * `<dottedOwner>.<methodName>`, so it cannot collide with a class-level row for the same owner.
   * [ownerInternalName] is the JVM internal name the caller already computed (`a/b/PlayerExtKt`).
   */
  private fun recordInvalidSiblingNameSkip(ownerInternalName: String?, member: IrSimpleFunction) {
    val ownerFqn = ownerInternalName?.replace('/', '.') ?: "<unknown>"
    val methodName = member.name.asString()
    val sourceFile = runCatching { member.fileOrNull?.fileEntry?.name }.getOrNull()
    skipRecords += SkipRecord(
      fqClassName = "$ownerFqn.$methodName",
      reasonCode = SkipReasonCode.INVALID_SIBLING_NAME,
      detail = "Method '$methodName' on '$ownerFqn' lifts a local/anonymous class inside a " +
        "property accessor; its '${INTERP_SUFFIX.trimStart('_')}'-sibling copy would lower to the " +
        "JVM-invalid class name '$ownerFqn$INTERP_SUFFIX\$$methodName\$N' (angle brackets in a " +
        "synthetic class name). Left native (artBridge-dispatched); not hot-reloadable.",
      sourceFile = sourceFile,
      superClass = null,
      stage = "validation",
      exceptionClass = null,
    )
  }

  /** Internal carrier for a guard verdict before it's turned into a [SkipRecord]. */
  private data class SkipDecision(
    val code: SkipReasonCode,
    val detail: String,
    val stage: String,
    val exceptionClass: String?,
  )

  /** Mutable counters [copyMethodsToSibling] reports back to [emitInterpSiblings]. */
  private data class CopyMethodStats(
    var copied: Int = 0,
    var skippedByTypeParam: Int = 0,
    var skippedBySuper: Int = 0,
    var skippedByVisibility: Int = 0,
    var skippedByNestedClass: Int = 0,
    /** [SkipReason.ReceiverlessCall]: bodies left native because a member call had no receiver. */
    var skippedByReceiverlessCall: Int = 0,
    /** Of [copied], how many carried Compose's `$composer` parameter. */
    var copiedComposable: Int = 0,
  )

  /**
   * Copies [members] (whose original bodies are in [originalBodies]) into [sibling] as deep-copied,
   * retargeted methods. [SiblingBodyRetargeter] then fixes the references `deepCopyWithSymbols` leaves
   * pointing at the source: return targets, the source `this` receiver and the source parameters.
   *
   *  - Class members: [srcClassThisReceiver] is the user class's `thisReceiver`, and a member with a
   *    dispatch receiver becomes an instance method on the sibling.
   *  - File-facade top-level functions: [srcClassThisReceiver] is `null` and the copies are static,
   *    matching the original `<File>Kt` method shape that the interpreter loads without a `this` slot.
   *
   * [ownerInternalName] is baked into the `super#` dispatch keys of `super.foo()` calls in the copied
   * bodies; it only matters for class members, since top-level functions cannot call `super`.
   *
   * Members [whyCannotCopyToSibling] refuses are counted in [stats] and left native.
   */
  private fun copyMethodsToSibling(
    members: Iterable<IrSimpleFunction>,
    srcClassThisReceiver: IrValueParameter?,
    ownerInternalName: String?,
    sibling: IrClass,
    stats: CopyMethodStats,
  ) {
    val dstThisReceiver = sibling.thisReceiver

    for (member in members) {
      val originalBody = originalBodies[member] ?: continue
      val skipReason = whyCannotCopyToSibling(member)
      if (skipReason != null) {
        when (skipReason) {
          SkipReason.TypeParam -> {
            stats.skippedByTypeParam += 1
            // The only silent method-level gate with a real population (generic @Composables), so it is
            // reported. See [SkipReasonCode.GENERIC_DECLARATION] for why the other reasons stay silent.
            recordGenericDeclarationSkip(ownerInternalName, member)
          }
          SkipReason.Super -> stats.skippedBySuper += 1
          SkipReason.Visibility -> stats.skippedByVisibility += 1
          SkipReason.NestedClass -> stats.skippedByNestedClass += 1
          // Only this body stays native. The one known shape is Compose's alias accessor, compiler glue
          // with no reload value, so it is counted rather than reported.
          SkipReason.ReceiverlessCall -> stats.skippedByReceiverlessCall += 1
          SkipReason.InvalidSiblingName -> {
            // Only this method stays native (`shouldRewrite` never rewrote it, so there is no orphan
            // stub). Counted with body-declared local classes and reported as
            // [SkipReasonCode.INVALID_SIBLING_NAME].
            stats.skippedByNestedClass += 1
            recordInvalidSiblingNameSkip(ownerInternalName, member)
          }
        }
        continue
      }

      // No dispatch receiver means a static method (top-level function). `addFunction(isStatic = false)`
      // would add a dispatch receiver typed to `sibling`; `isStatic = true` matches the facade's shape.
      val isStaticMethod = member.parameters.none { it.kind == IrParameterKind.DispatchReceiver }
      val copy = sibling.addFunction(
        // The JVM spelling, not the IR one: an accessor's IR name `<get-x>` is not a valid method name.
        // [JvmDescriptors.jvmNameOf] also builds the dispatch key, so the two cannot disagree.
        name = JvmDescriptors.jvmNameOf(member),
        returnType = member.returnType,
        visibility = DescriptorVisibilities.PUBLIC,
        modality = Modality.FINAL,
        isStatic = isStaticMethod,
        origin = IrOrigins.DEFINED,
      )
      // Carry `@FunctionKeyMeta(key=…)` onto the sibling: it is this @Composable's `startRestartGroup`
      // group key, and the IDE reads it from the shipped (renamed) `.class` to compute `changedGroupKeys`
      // for structural edits (`invalidateGroupsWithKey`). It is Compose-internal with binary retention, so
      // no processor sees it; all other annotations stay off the sibling.
      member.annotationsCompat
        .filter { it.type.classFqName?.asString() == FUNCTION_KEY_META_FQN }
        .forEach { copy.addAnnotationCompat(it.deepCopyWithSymbols()) }

      val paramMap = HashMap<IrValueParameter, IrValueParameter>()
      for (p in member.parameters) {
        when (p.kind) {
          IrParameterKind.Regular,
          IrParameterKind.ExtensionReceiver,
          IrParameterKind.Context,
          -> {
            // Propagate `isAssignable`: Compose makes a @Composable's `$composer` a `var`, and the
            // retargeted `IrSetValue` in the copy would otherwise assert "Only assignable IrValues can be
            // set". `varargElementType` is carried for later lowerings. `defaultValue` is deliberately not
            // copied: the sibling method is only invoked through `Interpreter.dispatch` with all
            // arguments, and a default expression could reference symbols outside the sibling.
            val newP = copy.addValueParameter {
              name = p.name
              type = p.type
              isAssignable = p.isAssignable
              varargElementType = p.varargElementType
            }
            paramMap[p] = newP
          }
          IrParameterKind.DispatchReceiver -> {
            // `addFunction` created a dispatch receiver on `copy`; the body's `<this>` refers to the
            // source method's own receiver, so map it to the copy's. (The class `thisReceiver`, which
            // only field initializers reference, is handled by the retargeter's receiver arguments.)
            val dstDispatch = copy.parameters.firstOrNull {
              it.kind == IrParameterKind.DispatchReceiver
            }
            if (dstDispatch != null) paramMap[p] = dstDispatch
          }
        }
      }

      copy.isSuspend = member.isSuspend
      copy.isOperator = member.isOperator
      copy.isInfix = member.isInfix

      val copied = originalBody.deepCopyWithSymbols(copy)
      val retargeter = SiblingBodyRetargeter(
        srcFn = member,
        dstFn = copy,
        srcThisReceiver = srcClassThisReceiver,
        dstThisReceiver = dstThisReceiver,
        paramMap = paramMap,
        // Rewrite `super.foo(...)` into a `super#`-keyed dispatch.
        superCallRewriter = { superCall ->
          dispatchBuilder.buildSuperDispatchExpression(
            superCall = superCall,
            enclosingFn = copy,
            userClassInternalName = ownerInternalName.orEmpty(),
          )
        },
        // Cast `Foo_INTERP`-typed dispatch receivers back to `Foo` before `SyntheticAccessorLowering`
        // runs. Null on the file-facade path, where members are static.
        srcClassType = srcClassThisReceiver?.type,
      )
      copy.body = copied.transform(retargeter, null)
      stats.copied += 1
      if (member.parameters.any { it.name.asString() == "\$composer" }) stats.copiedComposable += 1
    }
  }

  private enum class SkipReason {
    TypeParam,
    Super,
    Visibility,
    NestedClass,
    InvalidSiblingName,

    /** [bodyCallsMemberWithoutReceiver]: a member call the copy cannot supply a receiver for. */
    ReceiverlessCall,
  }

  /** Mutable counters for [copyUserFieldsToSibling]; see [EmitStats] for what each skip means. */
  private data class CopyFieldStats(
    var copied: Int = 0,
    var skippedNoBacking: Int = 0,
    var skippedNoInit: Int = 0,
    var skippedStatic: Int = 0,
    var skippedCtorParam: Int = 0,
    /** Delegated properties whose backing field the JVM backend deletes. See [JvmDelegateElision]. */
    var skippedElidedDelegate: Int = 0,
  )

  /**
   * For each property of [userClass] whose backing field has an initializer, adds a matching [IrField] to
   * [sibling] with a deep copy of the initializer. The backend's lowering of the sibling constructor's
   * [IrInstanceInitializerCallImpl] inlines every field initializer into the constructor, so populating
   * the fields is enough.
   *
   * Skipped, each with its own counter: properties without a backing field (computed properties), fields
   * without an initializer (`lateinit`, abstract, assigned only in a constructor), static fields, fields
   * initialized from a constructor parameter, and delegated properties whose field the backend elides.
   *
   * The initializer is deep-copied with the new field as parent (so nested local declarations get the
   * right scope), then [SiblingBodyRetargeter] fixes the surviving `thisReceiver` references. `init { }`
   * blocks are not copied here; see [copyConstructorsAsStaticHelpers].
   */
  private fun copyUserFieldsToSibling(
    userClass: IrClass,
    sibling: IrClass,
    stats: CopyFieldStats,
  ) {
    val srcThisReceiver = userClass.thisReceiver
    val dstThisReceiver = sibling.thisReceiver
    for (decl in userClass.declarations) {
      if (decl !is IrProperty) continue
      // A delegated property the backend optimizes has no field on the emitted user class, and the
      // sibling is renamed onto that class, so declaring it here would make the baseline's `<init>` store
      // into a field the ART instance does not have.
      if (JvmDelegateElision.elidesBackingField(decl)) {
        stats.skippedElidedDelegate += 1
        continue
      }
      val srcField = decl.backingField
      if (srcField == null) {
        stats.skippedNoBacking += 1
        continue
      }
      val srcInit = srcField.initializer
      if (srcInit == null) {
        stats.skippedNoInit += 1
        continue
      }
      if (srcField.isStatic) {
        stats.skippedStatic += 1
        continue
      }
      // A primary-constructor property (`data class Foo(val x: T)`) is initialized from a constructor
      // parameter (origin INITIALIZE_PROPERTY_FROM_PARAMETER). The sibling's synthetic constructor has no
      // such parameter, so a copy would dangle and codegen would fail. The sibling does not need the
      // field: copied methods reference `Foo.x`, which resolves against the real instance once
      // `Foo_INTERP` is renamed to `Foo`.
      if (initializerReferencesValueParameter(srcInit.expression)) {
        stats.skippedCtorParam += 1
        continue
      }

      val dstField = sibling.addField {
        name = srcField.name
        type = srcField.type
        visibility = DescriptorVisibilities.PRIVATE
        isFinal = srcField.isFinal
        isStatic = false
        origin = IrOrigins.DEFINED
      }
      val copiedExpr = srcInit.expression.deepCopyWithSymbols(dstField).ownAttributes()
      val retargeter = SiblingBodyRetargeter(
        srcFn = null,
        dstFn = null,
        srcThisReceiver = srcThisReceiver,
        dstThisReceiver = dstThisReceiver,
        paramMap = emptyMap(),
      )
      dstField.initializer = pluginContext.irFactory.createExpressionBody(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        expression = copiedExpr.transform(retargeter, null),
      )
      stats.copied += 1
    }
  }

  /**
   * The reason [fn] cannot be copied to the sibling, or `null` if the copy is safe. [shouldRewrite]
   * refuses the same shapes, so a member refused here has no orphan stub.
   */
  private fun whyCannotCopyToSibling(fn: IrSimpleFunction): SkipReason? {
    if (fn.typeParameters.isNotEmpty()) return SkipReason.TypeParam
    if (fn.returnType.classifierOrNull is IrTypeParameterSymbol) return SkipReason.TypeParam
    if (fn.parameters.any { it.type.classifierOrNull is IrTypeParameterSymbol }) {
      return SkipReason.TypeParam
    }
    // Visibility is not a copy blocker: the sibling method is re-emitted public, and the dispatch key
    // (name plus JVM descriptor) matches it for `private` members (no mangling) and for `internal` ones
    // (the `$module` mangle is dropped on the public sibling). `shouldRewrite` rewrites private and
    // internal members, so refusing them here would leave orphan stubs. `LOCAL` functions never reach
    // here (they are not in `originalBodies`); this is a defensive guard.
    if (fn.visibility == DescriptorVisibilities.LOCAL) return SkipReason.NestedClass
    // `copyMethodsToSibling` only calls this for members in `originalBodies`, so `!!` states that
    // contract. Falling back to `fn.body` would inspect the dispatch stub instead of the original body
    // and miss every hazard.
    val sourceBody = originalBodies[fn]!!
    // `super.foo()` is copied (the `superCallRewriter` folds it into a `super#` dispatch).
    // `SkipReason.Super` covers an `access$…` call already present in the IR: the copy would pass the
    // sibling to an accessor typed on the user class, which is ill-typed IR.
    if (containsSyntheticAccessorCall(sourceBody)) return SkipReason.Super
    // The same failure one phase later: an accessor `SyntheticAccessorLowering` would have to build
    // because the copy moved a private member access across a class boundary.
    if (wouldRequireSyntheticAccessorAfterCopy(fn, sourceBody)) return SkipReason.Super
    // A property accessor whose body declares a local class lowers to the invalid class name
    // `<Owner>_INTERP$<get-x>$N`. `shouldRewrite` refuses it too; the caller records
    // [SkipReasonCode.INVALID_SIBLING_NAME].
    if (wouldEmitInvalidSiblingClassName(fn, sourceBody)) return SkipReason.InvalidSiblingName
    // A member call with no dispatch-receiver argument; see [bodyCallsMemberWithoutReceiver].
    // `shouldRewrite` refuses it too.
    if (bodyCallsMemberWithoutReceiver(sourceBody)) return SkipReason.ReceiverlessCall
    // Suspend-lambda captures are copied; see the note in `shouldRewrite`.
    return null
  }

  /**
   * `true` if [body] contains a suspend lambda (an `IrFunctionExpression` of a suspend function), a local
   * suspend function, or a local class declaration. Not currently called: methods capturing suspend
   * lambdas are copied, and the sibling's own coroutine lowering emits their `SuspendLambda` classes
   * (see [shouldRewrite]).
   */
  private fun containsSuspendLambdaCapture(body: IrBody?): Boolean {
    if (body == null) return false
    var found = false
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        when {
          element is IrFunctionExpression && element.function.isSuspend -> {
            found = true
            return
          }
          element is IrSimpleFunction && element.isSuspend -> {
            found = true
            return
          }
          element is IrClass -> {
            found = true
            return
          }
        }
        element.acceptChildrenVoid(this)
      }
    }
    body.acceptChildrenVoid(visitor)
    return found
  }

  /**
   * `true` if [expr] reads a value parameter. In a field initializer the only parameters in scope are the
   * constructor's (`this.x = x` for a primary-constructor property), and the sibling's synthetic
   * constructor has none, so such an initializer cannot be copied.
   */
  private fun initializerReferencesValueParameter(expr: org.jetbrains.kotlin.ir.expressions.IrExpression): Boolean {
    var found = false
    expr.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is org.jetbrains.kotlin.ir.expressions.IrGetValue &&
          element.symbol is org.jetbrains.kotlin.ir.symbols.IrValueParameterSymbol
        ) {
          found = true
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    // `acceptChildrenVoid` skips the root, so check it too.
    if (!found && expr is org.jetbrains.kotlin.ir.expressions.IrGetValue &&
      expr.symbol is org.jetbrains.kotlin.ir.symbols.IrValueParameterSymbol
    ) {
      found = true
    }
    return found
  }

  /** Whether [cls] gets an `_INTERP` sibling; see [ineligibilityOf] for the gates. */
  private fun shouldEmitSibling(cls: IrClass): Boolean = ineligibilityOf(cls) == null

  /**
   * The ordered emit filter, expressed as which gate refused rather than a bare `false`.
   * [shouldEmitSibling] is the boolean view; [emitInterpSiblings] records the reason.
   *
   * Split into a config half ([configIneligibilityOf]) and a structural half
   * ([structuralIneligibilityOf]). The config half names something the user did and could undo; the
   * structural half names a shape HotSwan does not handle. When reporting, [recordIneligibility]
   * attributes a class refused by both to the structural half: telling a user "your build excludes it"
   * about a compiler-synthesised class that would not have reloaded anyway is wrong.
   */
  private fun ineligibilityOf(cls: IrClass): SkipReasonCode? {
    configIneligibilityOf(cls)?.let { return it }
    val structural = structuralIneligibilityOf(cls) ?: return null
    // Only an object that got past the config gates records the Parcelable skip.
    if (structural == SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY) {
      recordObjectSerializableIdentitySkip(cls)
    }
    return structural
  }

  /** The two gates the user controls: `exclude(...)`/`@HotPathArt`, and the OS's own entry points. */
  private fun configIneligibilityOf(cls: IrClass): SkipReasonCode? {
    // Excluded classes (FQN pattern or @HotPathArt) get no sibling, matching the rewrite pass.
    if (isClassExcluded(cls)) return SkipReasonCode.EXCLUDED_BY_CONFIG
    // Classes Android or Jetpack instantiate before `Application.onCreate`, which is when
    // `androidx.startup.InitializationProvider` runs `HotSwanV2Initializer` and installs the dispatcher.
    // A dispatch stub in one of these throws "Interpreter.dispatch called before HotSwanRoot was
    // initialized" at first launch. The family:
    //
    //   - `AppComponentFactory`           (Metro DI, Hilt entry points)
    //   - `Initializer`                   (androidx.startup components)
    //   - `ContentProvider`               (manifest `<provider>` entries, including Hilt's)
    //   - `Application`                   (defensive)
    //   - `Service` / `BroadcastReceiver` (manifest-declared; can start on `BOOT_COMPLETED` or a push
    //                                      broadcast before any UI exists)
    //
    // This is framework glue with no hot-reload value, and skipping it automatically means users never
    // need an `exclude(...)` for it.
    if (isFrameworkEntrySubclass(cls)) return SkipReasonCode.FRAMEWORK_ENTRY_SUBCLASS
    return null
  }

  /**
   * The shape gates. Pure: [ineligibilityOf] owns the one side effect, so this can also answer "would
   * this have been hot-reloadable if the user had not excluded it?" without recording anything.
   */
  private fun structuralIneligibilityOf(cls: IrClass): SkipReasonCode? {
    // Top-level classes only: nested, inner, local and anonymous classes are not siblinged.
    if (cls.parent !is IrFile) return SkipReasonCode.NESTED_OR_LOCAL_CLASS
    if (cls.isInner) return SkipReasonCode.NESTED_OR_LOCAL_CLASS
    if (cls.name.isSpecial) return SkipReasonCode.NESTED_OR_LOCAL_CLASS
    // `class` always; `object` only with `instrumentObjects`. Interfaces, enums, enum entries and
    // annotation classes are not handled. Companions were already rejected by `parent !is IrFile`.
    val kindOk = cls.kind == ClassKind.CLASS ||
      (instrumentObjects && cls.kind == ClassKind.OBJECT)
    if (!kindOk) return SkipReasonCode.UNSUPPORTED_CLASS_KIND
    // Objects only: a Serializable/Parcelable object can be re-materialized outside the interpreter
    // (deserialization, `Parcel.readParcelable`), breaking the single-identity contract the pinned
    // `INSTANCE` relies on. Pure insurance; see [SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY].
    if (cls.kind == ClassKind.OBJECT && hasSerializableIdentitySupertype(cls)) {
      return SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY
    }
    // `@JvmInline value class`es get no sibling. `InlineClassLowering` mangles every member name and
    // erases value-class parameters (`foo(LSessionId;)V` -> `foo-MXsVg4M(Ljava/lang/String;)V`), while
    // the stub's dispatch key is the pre-lowering descriptor. [InterpretedClass.findValueClassToleratedMethod]
    // is meant to reconcile the two, but under KMP with the AGP KMP plugin the runtime still fails with
    // "method not found". Value classes are inlined at every call site, so reloading their own methods
    // has little value; code that uses them still hot-reloads.
    // TODO: harden the value-class lookup fallback and admit value classes.
    if (cls.isValue) return SkipReasonCode.VALUE_CLASS
    // Compiler-synthesized classes (lowered suspend lambdas and the like) are out of scope.
    if (!IrOrigins.isDefined(cls.origin)) return SkipReasonCode.SYNTHETIC_ORIGIN
    // Never emit `Foo_INTERP_INTERP` if earlier output somehow ends up on the source path.
    if (cls.name.asString().endsWith(INTERP_SUFFIX)) return SkipReasonCode.SYNTHETIC_ORIGIN
    return null
  }

  /**
   * A [SkipReasonCode.UNCOPYABLE_LOCAL_CLASS] refusal when [sibling] holds a copy of a local class from [userClass]'s
   * constructor code (a property initializer, an `init` block, a constructor default) that cannot compile to the
   * APK's class, else `null`.
   *
   * Such a copy keeps the original's attribute owner on purpose, so it compiles under the original's name and the
   * helper builds the class the APK has (see `ownAttributes`); the last copy compiled then owns that class file.
   * Two things inside it break that, and only a copy the sibling really holds is refused, so a constructor HotSwan
   * does not copy (an external super, state set only in `init`, an initializer reading `this`) keeps its sibling:
   *  - A suspend function: the JVM backend keys its lowered form on the attribute owner, so every copy writes its
   *    state machine into one continuation class, which D8 rejects (#39).
   *  - From Kotlin 2.4, a suspend lambda or a callable reference: it lowers to a class named after the copy's own
   *    path (`Foo_INTERP$hotswanInit$1$…`), which the APK strips, so the method that uses it throws
   *    `NoClassDefFoundError`. Kotlin 2.3 names it after the original, so it is left alone there.
   */
  private fun uncopyableLocalClassIn(userClass: IrClass, sibling: IrClass): SkipDecision? {
    val lambdasNamedPerCopy = COMPILER_NAMES_COPIED_LAMBDAS_APART
    val originals = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<IrElement, Boolean>())
    userClass.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrClass && compilesApartPerCopy(element, lambdasNamedPerCopy)) originals += element.attributeOwnerId
        element.acceptChildrenVoid(this)
      }
    })
    if (originals.isEmpty()) return null
    var copied: IrClass? = null
    sibling.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (copied != null) return
        if (element is IrClass && element.attributeOwnerId in originals) {
          copied = element
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    if (copied == null) return null
    val fqn = userClass.fqNameWhenAvailable?.asString() ?: userClass.name.asString()
    return SkipDecision(
      SkipReasonCode.UNCOPYABLE_LOCAL_CLASS,
      detail = "'$fqn' creates a local class or anonymous object in its constructor code (a property " +
        "initializer, an init block or a constructor default) that holds a suspend function or, from Kotlin " +
        "2.4, a coroutine lambda or a function reference. HotSwan reruns constructor code after a reload from a " +
        "copy, and a copy of such an object cannot compile to the class the app already has, so '$fqn' stays " +
        "native: it runs as usual, and edits to it need a rebuild. Declaring the object as a named nested class " +
        "makes it hot-reloadable.",
      stage = "validation",
      exceptionClass = null,
    )
  }

  /**
   * `true` if [cls] holds a construct the JVM backend compiles differently in each copy; see [uncopyableLocalClassIn].
   *
   * A lambda or reference passed to an inline function is inlined into the copy's own (shared) class, and a reference
   * converted to a SAM type compiles to invokedynamic, so neither gets a class of its own and both are left alone
   * (measured: no dangling class without the guard). A suspend function that only tail-calls is refused although its
   * continuation class is never written, because tail calls are decided in bytecode, after this pass.
   */
  private fun compilesApartPerCopy(cls: IrClass, lambdasNamedPerCopy: Boolean): Boolean {
    val inlinedOrSam = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<IrElement, Boolean>())
    var found = false
    cls.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found) return
        if (element is IrCall && element.symbol.owner.isInline) {
          val parameters = element.symbol.owner.parameters
          element.arguments.forEachIndexed { index, argument ->
            if (argument != null && parameters.getOrNull(index)?.isNoinline == false) inlinedOrSam += argument
          }
        }
        if (element is IrTypeOperatorCall && element.operator == IrTypeOperator.SAM_CONVERSION &&
          element.argument is IrCallableReference<*>
        ) {
          inlinedOrSam += element.argument
        }
        found = when {
          element is IrFunctionExpression -> lambdasNamedPerCopy && element.function.isSuspend && element !in inlinedOrSam
          element is IrSimpleFunction ->
            element.isSuspend && element.body != null && element.origin != IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
          element is IrCallableReference<*> -> lambdasNamedPerCopy && element !in inlinedOrSam
          else -> false
        }
        if (!found) element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * Whether [cls]'s constructors are copied into its sibling as `hotswanInit` static helpers; the
   * compile-time mirror of the runtime `ClassTable.isInstanceShadowEligibleClass`. With a helper, the
   * runtime's `<init>` intercept in `StackInterpreter.invokeWithReceiver` can run the interpreted
   * constructor, so hot-reloaded default arguments and field initializers take effect (for example
   * `AppColorScheme(val primary: Color = BrandPrimary)`), and a class added during a hot reload can be
   * constructed at all.
   *
   * The caller ([shouldEmitSibling]) already guarantees a top-level, `DEFINED`, non-value, non-inner
   * class. On top of that:
   *  - A class whose only class supertype is `Any` (interfaces have no constructor and are ignored) is
   *    always admitted: the helper is pure field initialization against an Unsafe-allocated or
   *    interpreter-resident carrier, and drops the no-op `Any.<init>()` delegation.
   *  - Otherwise the class super must itself be a sibling-eligible user class that yields a helper body
   *    without non-parameter field initializers, recursively, so the subclass helper's re-emitted
   *    `super.<init>(…)` can be redirected to the super's helper at runtime. A framework super keeps
   *    its native `<init>`.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun isInstanceShadowEligibleForCtorCopy(cls: IrClass): Boolean {
    // The class supertype other than `Any`, if any. Interfaces have no constructor, so they do not
    // matter here.
    val classSuper = cls.superTypes
      .firstOrNull {
        it != pluginContext.irBuiltIns.anyType &&
          it.classOrNull?.owner?.kind == ClassKind.CLASS
      }
      ?.classOrNull?.owner
    if (classSuper == null) {
      // Flat class (super is `Any`). Every such class needs the helper, not only data classes: a new
      // plain class with ordinary constructor parameters (`class NebulaConfig(density: Int)`) built from a
      // hot-reloaded `remember {}` would otherwise reach the runtime's carrier-`<init>` redirect with no
      // constructor to run ("interp <init>: … not in methodTable") and drop its subtree.
      return true
    }
    // Non-flat: admit only when the super is itself a sibling-eligible user class that will get its own
    // helper, so the subclass helper's re-emitted `INVOKESPECIAL <super>.<init>` on the carrier resolves
    // the super's helper in the interpreter at runtime. A framework or DEX-resident super (androidx
    // `ViewModel`, …) is not admitted: an interpreted helper cannot reproduce its constructor state, so
    // the native `<init>` runs. The recursion ends at a flat base, admitted above.
    if (!shouldEmitSibling(classSuper)) return false
    // The super must actually yield a helper body. A super such as `ConfigStore(context, name)` with
    // plain (non-`val`) parameters and state assigned in `init { }` passes `shouldEmitSibling`, but
    // [copyConstructorsAsStaticHelpers] emits no helper for it. The subclass helper's re-emitted
    // `INVOKESPECIAL ConfigStore.<init>` on the carrier would then be both verifier-invalid (an `<init>`
    // receiver must come from `NEW`) and dangling at runtime (no registered helper to redirect to).
    // Refusing keeps the subclass's native `<init>` while its methods still get a sibling. A super like
    // `Emitter(val cfg)` does yield a helper and stays admitted.
    if (!superYieldsCtorHelperBody(classSuper)) return false
    // Also refuse when the super's helper carries a non-parameter field initializer (for example
    // `private val prefs = context.getSharedPreferences(...)`): that side-effecting initialization cannot
    // be reconstructed from the forwarded super arguments, so the carrier `INVOKESPECIAL` would again be
    // verifier-invalid with no redirect target. The class keeps its native `<init>` and a method-only
    // sibling.
    if (hasNonParamFieldInitializer(classSuper)) return false
    return isInstanceShadowEligibleForCtorCopy(classSuper)
  }

  /**
   * `true` if [copyConstructorsAsStaticHelpers] would emit at least one non-empty `hotswanInit` helper
   * for [cls], i.e. a runtime carrier-`<init>` redirect target. It predicts that function's early return,
   * so the two must use the same conditions: a `val`/`var` primary-constructor parameter backing a field,
   * a non-parameter property with a backing-field initializer, or a non-`Any` class-super delegation. A
   * class whose state is set only in `init { }` (an `IrAnonymousInitializer`, not a field initializer at
   * this phase) yields no helper.
   *
   * Used by [isInstanceShadowEligibleForCtorCopy] to refuse a subclass whose super would not yield one.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun superYieldsCtorHelperBody(cls: IrClass): Boolean {
    val primaryCtor = cls.declarations.filterIsInstance<IrConstructor>()
      .firstOrNull { it.isPrimary }
      ?: cls.declarations.filterIsInstance<IrConstructor>().firstOrNull()
      ?: return false

    val primaryParams = primaryCtor.parameters.filter {
      it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context
    }
    // (1) Any primary-ctor `val`/`var` param backing a field initialized from it,
    //     OR (2) any non-ctor-param property with a backing-field initializer.
    for (prop in cls.declarations.filterIsInstance<IrProperty>()) {
      val bf = prop.backingField ?: continue
      if (bf.isStatic) continue
      val initExpr = bf.initializer?.expression ?: continue
      val paramSym = (initExpr as? IrGetValue)?.symbol
      if (paramSym != null && primaryParams.any { it.symbol == paramSym }) {
        return true // param→field
      }
      return true // non-param field initializer
    }
    // (3) A non-`Any` class-super delegation in the primary ctor body.
    val body = primaryCtor.body as? IrBlockBody ?: return false
    val superCall = body.statements.filterIsInstance<IrDelegatingConstructorCall>()
      .firstOrNull() ?: return false
    val superTargetClass = superCall.symbol.owner.parentAsClass
    return superTargetClass.symbol != pluginContext.irBuiltIns.anyClass
  }

  /**
   * `true` if [cls] has a property whose backing field is initialized by something other than a direct
   * read of a primary-constructor parameter, i.e. a computed or side-effecting initializer such as
   * `private val prefs = context.getSharedPreferences(...)`. Such state can only be produced by [cls]'s
   * real `<init>`, never by forwarding super arguments into an interpreted helper, so a subclass must not
   * constructor-copy across such a super. Mirrors [superYieldsCtorHelperBody]'s walk.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun hasNonParamFieldInitializer(cls: IrClass): Boolean {
    val primaryCtor = cls.declarations.filterIsInstance<IrConstructor>()
      .firstOrNull { it.isPrimary }
      ?: cls.declarations.filterIsInstance<IrConstructor>().firstOrNull()
      ?: return false
    val primaryParams = primaryCtor.parameters.filter {
      it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context
    }
    for (prop in cls.declarations.filterIsInstance<IrProperty>()) {
      val bf = prop.backingField ?: continue
      if (bf.isStatic) continue
      val initExpr = bf.initializer?.expression ?: continue
      val paramSym = (initExpr as? IrGetValue)?.symbol
      if (paramSym == null || primaryParams.none { it.symbol == paramSym }) {
        return true // non-param (computed / side-effecting) field initializer
      }
    }
    return false
  }

  /**
   * `true` if [cls]'s primary constructor has a `@JvmInline value class` parameter. That is exactly when
   * `InlineClassLowering` also emits a mask-less synthetic `$default` constructor
   * (`(args…, DefaultConstructorMarker)V`), which needs the MARKER_ONLY helper shape in
   * [copyConstructorsAsStaticHelpers].
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun hasValueClassPrimaryCtorParam(cls: IrClass): Boolean {
    val primaryCtor = cls.declarations.filterIsInstance<IrConstructor>()
      .firstOrNull { it.isPrimary }
      ?: cls.declarations.filterIsInstance<IrConstructor>().firstOrNull()
      ?: return false
    return primaryCtor.parameters.any { p ->
      (p.kind == IrParameterKind.Regular || p.kind == IrParameterKind.Context) &&
        p.type.classOrNull?.owner?.isValue == true
    }
  }

  /**
   * Copies [userClass]'s construction logic into [sibling] as static helpers named
   * [CTOR_STATIC_HELPER_NAME], taking the would-be receiver as the first parameter (`self`) followed by
   * the primary constructor's value parameters: JVM descriptor `(L<owner>;<originalCtorArgs>)V`.
   *
   * Why a static helper rather than a constructor on the sibling: [shouldRewrite] leaves `<init>` native
   * so `new Foo()` from non-interpreted code is unaffected, which means the sibling carries no
   * constructor and the runtime's `<init>` intercept in `StackInterpreter.invokeWithReceiver` would fall
   * through to the stale native `<init>`; an edit to a default argument such as
   * `AppColorScheme(val primary: Color = BrandPrimary)` would never take effect. A real `IrConstructor`
   * on a sibling that extends `Any` is fragile (delegating-call retargeting, cross-class private field
   * writes, constructor lowering). A static function reuses the sibling-copy machinery; the interpreter
   * Unsafe-allocates the real instance and runs the helper's field writes against it.
   *
   * The helper body is synthesized from the primary constructor (see the comments below): defaulted
   * parameters are resolved first, then the super delegation (if any) is re-emitted, then field
   * initializers and `init { }` blocks run in declaration order. Copied expressions go through
   * [CtorHelperTransformer], which maps constructor parameters to helper parameters and the class's
   * `thisReceiver` to `self`. Reads of top-level `val`s (`BrandPrimary`) stay calls, so at interpret time
   * they return the hot-reloaded value.
   *
   * Best-effort: a synthesis failure skips that helper and the runtime falls back to the native `<init>`.
   *
   * Restricted by [isInstanceShadowEligibleForCtorCopy]. A flat class drops the super delegation; a class
   * whose super is itself a new, helper-eligible class re-emits the delegation as
   * `INVOKESPECIAL <super>.<init>`, which the runtime redirects to the super's own `hotswanInit` helper.
   * That delegation is emitted alone in [CTOR_SUPER_HELPER_NAME] (see `splitSuperDelegation`).
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun copyConstructorsAsStaticHelpers(
    userClass: IrClass,
    sibling: IrClass,
    stats: CtorHelperStats,
  ) {
    // The `$default` constructor (`<init>(…, int mask, DefaultConstructorMarker)V`) does not exist yet at
    // this phase (`DefaultArgumentStubGenerator` creates it in a later lowering), so both helper shapes
    // are synthesized from the primary constructor, whose parameters carry the default expressions:
    //   1. `hotswanInit(self, p0..pN)`               primary shape; field_i = p_i
    //   2. `hotswanInit(self, p0..pN, int…, Marker)` `$default` shape; field_i =
    //        (bit i of $mask set) ? <default_i> : p_i
    //
    // The mask is decoded exactly like kotlinc's own `$default` bridge (`CtorHelperDefaultMaskTest`
    // re-derives these rules from the `$default` constructor kotlinc emits next to the helper):
    //   * bit `i % 32` of mask word `i / 32` set means argument i was omitted, so the default is used;
    //     clear means the passed value is used. `i` indexes the source value parameters, so an inner
    //     class's outer `this` does not shift it (`Outer$In(Outer, x, y, mask, marker)` guards `x` with
    //     bit 0).
    //   * kotlinc emits `ceil(n / 32)` mask words: a 33-parameter constructor gets two, and bit 31 is
    //     `1 shl 31`. Emitting only one would desync the helper's descriptor from the `$default`
    //     constructor the call site names, and the runtime lookup would miss.
    //   * selection runs in declaration order before the field initializers, so a default that
    //     references an earlier parameter reads that parameter's selected value; and a default
    //     expression only runs when its bit is set, so a side-effecting default does not run for a
    //     supplied argument.
    //
    // Ignoring the mask would be wrong: a call that supplies some defaulted arguments and omits others
    // (`Shape(seed, roughness, cornerRadius = …)`) would reset the supplied ones to their defaults in
    // interpreted compositions.
    val primaryCtor = userClass.declarations.filterIsInstance<IrConstructor>()
      .firstOrNull { it.isPrimary }
      ?: userClass.declarations.filterIsInstance<IrConstructor>().firstOrNull()
      ?: return

    // Map each primary-constructor parameter to the backing field it initializes (the field's
    // initializer is `IrGetValue(thatParam)`). Other properties with initializers (`val y = expr`) are
    // collected separately so both helpers run them too.
    val primaryParams = primaryCtor.parameters.filter {
      it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context
    }
    val paramToField = HashMap<IrValueSymbol, IrField>()
    val nonParamInitFields = ArrayList<IrField>()
    for (prop in userClass.declarations.filterIsInstance<IrProperty>()) {
      // An elided delegate field is not an initializer this helper can run, so it must not keep the
      // helper alive either; the real `<init>` serves such a class better than a helper that stores
      // nothing.
      if (JvmDelegateElision.elidesBackingField(prop)) continue
      val bf = prop.backingField ?: continue
      if (bf.isStatic) continue
      val initExpr = bf.initializer?.expression ?: continue
      val paramSym = (initExpr as? IrGetValue)?.symbol
      if (paramSym != null && primaryParams.any { it.symbol == paramSym }) {
        paramToField[paramSym] = bf
      } else {
        nonParamInitFields += bf
      }
    }
    // The primary constructor's `super(...)` delegation to a non-`Any` class super (which
    // [isInstanceShadowEligibleForCtorCopy] only admits for a new, helper-eligible base). The helper must
    // re-run it so the super's helper initializes the same carrier; otherwise `Emitter.cfg` in
    // `class RadialEmitter(cfg) : Emitter(cfg)` would stay unset. It is re-emitted as an
    // `IrDelegatingConstructorCall` to the super's real `<init>`; at runtime
    // `StackInterpreter.invokeWithReceiver` sees the interpreter-resident carrier and redirects to the
    // super's `hotswanInit`. Its argument expressions go through [CtorHelperTransformer] like the rest of
    // the body. A delegation to `Any` is left out.
    val superDelegation: IrDelegatingConstructorCall? = run {
      val body = primaryCtor.body as? IrBlockBody ?: return@run null
      val call = body.statements.filterIsInstance<IrDelegatingConstructorCall>()
        .firstOrNull() ?: return@run null
      val targetClass = call.symbol.owner.parentAsClass
      if (targetClass.symbol == pluginContext.irBuiltIns.anyClass) null else call
    }
    if (paramToField.isEmpty() && nonParamInitFields.isEmpty() && superDelegation == null) return

    // The super delegation runs in its own static method, [CTOR_SUPER_HELPER_NAME]. kotlinc's
    // `UninitializedStoresProcessor` rejects a method that holds both the carrier `<init>` and any `NEW`
    // ("Expected value generated with NEW"), and most `NEW`s only appear after lowering: an inlined
    // `map {}` / `require` / `mutableListOf()`, `0..n`, a captured `var`, a JVM 1.8 string template
    // (#33). No IR predicate sees them all, so no method may hold both. `hotswanInit` still
    // evaluates the arguments first, so the order is unchanged, and the runtime's carrier `<init>`
    // redirect keys on the instruction, not the method holding it.
    val splitSuperDelegation = superDelegation != null && splitSuperDelegationEnabled()
    var superInitFn: IrSimpleFunction? = null

    /**
     * Moves [copied]'s value arguments into a call to the shared [CTOR_SUPER_HELPER_NAME] method, whose
     * body is the delegation itself with each argument read from a parameter. Built from the first
     * helper; the other tails delegate to the same constructor with the same argument types.
     */
    fun callSuperInit(copied: IrDelegatingConstructorCall, self: IrValueParameter): IrExpression {
      val passed = copied.arguments.withIndex().mapNotNull { (i, arg) -> arg?.let { i to it } }
      val target = superInitFn ?: sibling.addFunction(
        name = CTOR_SUPER_HELPER_NAME,
        returnType = pluginContext.irBuiltIns.unitType,
        visibility = DescriptorVisibilities.PUBLIC,
        modality = Modality.FINAL,
        isStatic = true,
        origin = IrOrigins.DEFINED,
      ).also { fn ->
        // First, so the delegation's implicit receiver (local 0) is the carrier.
        fn.addValueParameter {
          name = Name.identifier("self")
          type = userClass.defaultType
        }
        val params = passed.map { (i, arg) ->
          fn.addValueParameter {
            name = Name.identifier("p$i")
            type = arg.type
          }
        }
        val delegation = copied.deepCopyWithSymbols(fn)
        passed.forEachIndexed { k, (i, _) ->
          delegation.arguments[i] = IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, params[k].type, params[k].symbol)
        }
        fn.body = DeclarationIrBuilder(pluginContext, fn.symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET)
          .irBlockBody {
            +delegation
            +irReturnUnit()
          }
        superInitFn = fn
      }
      return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, target.symbol).apply {
        arguments[0] = IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, self.type, self.symbol)
        passed.forEachIndexed { k, (_, arg) -> arguments[k + 1] = arg }
      }
    }

    // Three helper tail shapes, matching the constructors a call site's `INVOKESPECIAL <init>` can name:
    //  - NONE             `(self, p0..pN)`                  direct `Foo(a, b)`
    //  - MASK_AND_MARKER  `(self, p0..pN, int, Marker)`     kotlinc's `$default`
    //  - MARKER_ONLY      `(self, p0..pN, Marker)`          the mask-less synthetic `$default` constructor
    //        `InlineClassLowering` emits in addition to the masked one when a primary parameter is a
    //        `@JvmInline value class` (`Badge(label, accent: Color, rank = 0)` ->
    //        `<init>(String,J,I,DefaultConstructorMarker)V`). Without a matching helper the runtime's
    //        descriptor lookup misses and the recomposed subtree is dropped.
    fun buildHelper(tail: CtorHelperTail) {
      val withDefaultArgsTail = tail != CtorHelperTail.NONE
      val fn = sibling.addFunction(
        name = CTOR_STATIC_HELPER_NAME,
        returnType = pluginContext.irBuiltIns.unitType,
        visibility = DescriptorVisibilities.PUBLIC,
        modality = Modality.FINAL,
        isStatic = true,
        origin = IrOrigins.DEFINED,
      )
      val self = fn.addValueParameter {
        name = Name.identifier("self")
        type = userClass.defaultType
      }
      // primary params, in order
      val paramMap = HashMap<IrValueSymbol, IrValueParameter>()
      val orderedHelperParams = ArrayList<Pair<IrValueParameter, IrValueParameter>>()
      for (p in primaryParams) {
        // In the `$default`-tail helpers, kotlinc's `$default` call site passes the type default for an
        // omitted parameter, which for a non-null reference is a literal `null` (never read, since the
        // mask selects the default). A non-null parameter would make the backend inject
        // `Intrinsics.checkNotNullParameter(p)` and throw as soon as `Foo()` is interpreted, so those
        // parameters are made nullable. Value classes and primitives are left alone: nullability would
        // box them (`Color` from `J` to `LColor;`) and break the runtime's descriptor match, and they never
        // get a null check anyway.
        val relax = withDefaultArgsTail &&
          p.defaultValue != null &&
          p.type.isNullCheckSuppressibleReference()
        val np = fn.addValueParameter {
          name = p.name
          type = if (relax) p.type.makeNullable() else p.type
          varargElementType = p.varargElementType
        }
        paramMap[p.symbol] = np
        orderedHelperParams += p to np
      }
      // The `$mask` words of the MASK_AND_MARKER shape, in declaration order; empty for the other tails.
      val maskParams = ArrayList<IrValueParameter>()
      if (withDefaultArgsTail) {
        // Match the tail of kotlinc's `$default` constructor descriptor so the runtime's
        // `hotswanInit(L<owner>;<ctorArgs>[I…]L…DefaultConstructorMarker;)V` lookup resolves and the body
        // can decode the bits kotlinc encoded. MARKER_ONLY has no mask parameter.
        if (tail == CtorHelperTail.MASK_AND_MARKER) {
          // `ceil(n / 32)`, kotlinc's own word count (32 params: 1 word, 33: 2, 65: 3). At least one,
          // so a zero-parameter constructor keeps its descriptor and cannot collide with MARKER_ONLY.
          val maskWordCount = maxOf(1, (primaryParams.size + 31) / 32)
          repeat(maskWordCount) { word ->
            maskParams += fn.addValueParameter {
              // Word 0 is named `$mask`, so the single-word case (every constructor with up to 32
              // parameters) keeps a stable shape.
              name = Name.identifier(if (word == 0) "\$mask" else "\$mask$word")
              type = pluginContext.irBuiltIns.intType
            }
          }
        }
        val markerType = pluginContext.referenceClass(DEFAULT_CTOR_MARKER_CLASS_ID)?.owner?.defaultType
        if (markerType == null) {
          // The marker class is missing (not expected on JVM): drop this helper and let the runtime
          // use the native `<init>`.
          sibling.declarations.remove(fn)
          stats.failed += 1
          return
        }
        fn.addValueParameter {
          name = Name.identifier("\$marker")
          // Must be nullable: kotlinc's `$default` call sites pass the marker as a literal `null`, and a
          // non-null parameter would make the backend inject `Intrinsics.checkNotNullParameter($marker)`,
          // which throws as soon as a no-arg `Foo()` is interpreted. Nullability does not change the JVM
          // descriptor of a plain class, so the runtime lookup still resolves.
          type = markerType.makeNullable()
        }
      }

      try {
        val b = DeclarationIrBuilder(pluginContext, fn.symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET)
        val paramRemap = CtorHelperTransformer(
          pluginContext = pluginContext,
          userClass = userClass,
          helperFn = fn,
          selfParam = self,
          paramMap = paramMap,
          ctorToHelper = emptyMap(),
          initBackingFields = emptyList(),
          // The same super-call lowering `copyMethodsToSibling` uses, so `init { super.f() }` or
          // `val d = super.g()` reaches the sibling as a `super#` dispatch instead of relying on a
          // kotlinc-synthesised `access$…` the installed APK may not have. See
          // [CtorHelperTransformer.visitCall].
          superCallRewriter = { superCall ->
            // Decline when the key would not resolve: the unfolded call still works through kotlinc's
            // own `access$…`, while folding it would trade a working call for a `NoSuchMethodError`
            // (seen with `internal val`, a value-class-typed `val` and a value-class-returning `fun`).
            if (!JvmDescriptors.superDispatchKeyResolves(superCall.symbol.owner)) {
              null
            } else {
              dispatchBuilder.buildSuperDispatchExpression(
                superCall = superCall,
                enclosingFn = fn,
                userClassInternalName = JvmDescriptors.internalNameOf(userClass).orEmpty(),
              )
            }
          },
        )
        // Whether this helper may substitute a defaulted parameter's default for the passed argument,
        // decided per tail:
        //  - MASK_AND_MARKER is kotlinc's masked `$default` constructor: the call site passes the type
        //    default for an omitted parameter and sets its bit in `$mask`. The mask is decoded, so the
        //    default is substituted per parameter exactly when its bit is set.
        //  - MARKER_ONLY is the mask-less value-class `$default` constructor. kotlinc routes a
        //    construction whose trailing parameter is passed explicitly through it
        //    (`Planet("J", CosmicColor(…), size = 7)` -> `<init>(String,J,I,Marker)V`) with the real
        //    value, while a truly omitted parameter goes through the masked constructor. So MARKER_ONLY
        //    passes arguments through like NONE; inlining the default would turn `size = 7` into the
        //    default.
        val inlineDefaults = tail == CtorHelperTail.MASK_AND_MARKER
        // In the masked helper every defaulted parameter's selected value is materialized once into a
        // temp, and every read of that parameter in the helper body is remapped to the temp. Remapping
        // only the field-set site is not enough: a defaulted parameter without a backing field
        // (`repo: Repository = Locator.get()`) is also read by other property initializers and
        // super-delegation arguments, and the raw parameter is `null` when omitted. Non-defaulted
        // parameters, and the NONE / MARKER_ONLY helpers, pass through unchanged.
        val defaultTemps = HashMap<IrValueSymbol, IrVariable>()
        // The mask selector's own `else` reads, the one place a defaulted helper parameter is read raw.
        // Identity-keyed, so the invariant check below exempts exactly these nodes.
        val maskSelectorPassedReads: MutableSet<IrExpression> =
          java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        val tempRemap = object : IrElementTransformerVoid() {
          override fun visitGetValue(expression: IrGetValue): IrExpression {
            val tmp = defaultTemps[expression.symbol]
              ?: return super.visitGetValue(expression)
            return IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, tmp.type, tmp.symbol)
          }
        }

        // Deep-copy into the helper and remap constructor-parameter reads to helper parameters (and, in
        // the masked helper, defaulted-parameter reads to their temps).
        fun IrExpression.copiedForHelper(): IrExpression {
          var e = deepCopyWithSymbols(fn).ownAttributes().transform(paramRemap, null) as IrExpression
          if (inlineDefaults) e = e.transform(tempRemap, null) as IrExpression
          return e
        }

        // Copy an `init { }` block's whole body with one `deepCopyWithSymbols` call, never per
        // statement, so a local declared in one statement stays bound to its reads in later statements;
        // a per-statement copy would leave those reads pointing at the original `<init>` local, which the
        // backend rejects. Retargeted like [copiedForHelper].
        fun IrAnonymousInitializer.copiedBlockStmts(): List<IrStatement> {
          var copied: org.jetbrains.kotlin.ir.IrElement =
            body.deepCopyWithSymbols(fn).ownAttributes().transform(paramRemap, null)
          if (inlineDefaults) copied = copied.transform(tempRemap, null)
          return (copied as IrBlockBody).statements
        }
        fn.body = b.irBlockBody {
          if (inlineDefaults) {
            // Temps in declaration order, before the super delegation, like kotlinc's `$default`
            // bridge, which resolves every argument into its slot before `<init>` runs. Kotlin only
            // allows a default to reference earlier parameters, so a chained default reads the earlier
            // temp, i.e. the selected value.
            for ((index, entry) in orderedHelperParams.withIndex()) {
              val (srcParam, helperParam) = entry
              val dv = srcParam.defaultValue ?: continue
              // `if (($mask_w and (1 shl b)) != 0) <default_i> else p_i`, a literal transcription of
              // kotlinc's bridge. Keeping the default in the `then` branch preserves Kotlin's rule that
              // a default expression only runs when its argument is absent.
              val maskWord = maskParams.getOrNull(index / 32)
              val selected: IrExpression = if (maskWord == null) {
                // No mask word covers this index (only if kotlinc's word count disagreed with ours):
                // use the default rather than emitting a broken read.
                dv.expression.copiedForHelper()
              } else {
                val passed = irGet(helperParam).also { maskSelectorPassedReads += it }
                irIfThenElse(
                  type = srcParam.type,
                  condition = irNotEquals(
                    irCallOp(
                      callee = pluginContext.irBuiltIns.intAndSymbol,
                      type = pluginContext.irBuiltIns.intType,
                      dispatchReceiver = irGet(maskWord),
                      argument = irInt(1 shl (index % 32)),
                    ),
                    irInt(0),
                  ),
                  thenPart = dv.expression.copiedForHelper(),
                  elsePart = passed,
                )
              }
              defaultTemps[helperParam.symbol] = irTemporary(
                selected,
                nameHint = srcParam.name.asString(),
              )
            }
          }
          // Super delegation first (Kotlin/JVM runs the super `<init>` before this class's field
          // initializers). `CtorHelperTransformer.visitDelegatingConstructorCall` targets the super's
          // real `<init>`, which the runtime redirects to the super's `hotswanInit`. A flat class has
          // none.
          if (superDelegation != null) {
            val copied = superDelegation.copiedForHelper()
            +if (splitSuperDelegation && copied is IrDelegatingConstructorCall) callSuperInit(copied, self) else copied
          }
          // Field initializers and `init { }` blocks in declaration order, as Kotlin's `<init>`
          // interleaves them (a later initializer may depend on an earlier init block). Parameter-backed
          // `val`s use the helper parameter (or its temp in the masked helper); other initializers and
          // init-block statements are deep-copied and retargeted.
          val fieldToHelperParam: Map<IrField, Pair<IrValueParameter, IrValueParameter>> =
            orderedHelperParams.mapNotNull { (src, helper) ->
              paramToField[src.symbol]?.let { field -> field to (src to helper) }
            }.toMap()
          for (member in userClass.declarations) {
            when (member) {
              is IrProperty -> {
                // `val input by _input` keeps a `PROPERTY_DELEGATE` backing field in this IR, but the
                // backend deletes it and reads the delegate source directly. The store below would be a
                // `putfield` to a field no class declares, and the interpreter's reflective write would
                // throw `NoSuchFieldError` on first composition.
                if (JvmDelegateElision.elidesBackingField(member)) {
                  stats.skippedElidedDelegateWrites += 1
                  continue
                }
                val bf = member.backingField ?: continue
                if (bf.isStatic || bf.initializer?.expression == null) continue
                val pe = fieldToHelperParam[bf]
                if (pe != null) {
                  val (srcParam, helperParam) = pe
                  val value: IrExpression =
                    if (inlineDefaults && srcParam.defaultValue != null) {
                      irGet(defaultTemps.getValue(helperParam.symbol))
                    } else {
                      irGet(helperParam)
                    }
                  +irSetField(irGet(self), bf, value)
                } else {
                  // Non-ctor-param property initializer (e.g. `val y = computed()`).
                  +irSetField(irGet(self), bf, bf.initializer!!.expression.copiedForHelper())
                }
              }
              is IrAnonymousInitializer -> {
                // A static initializer is `<clinit>` work and must never re-run per instance (defensive;
                // class-kind shapes that reach here have none).
                if (!member.isStatic) for (stmt in member.copiedBlockStmts()) +stmt
              }
              else -> {}
            }
          }
          +irReturnUnit()
        }
        // Invariant (masked helper only): outside its own mask selector, a defaulted parameter must
        // never be read raw; every read goes through its temp. If a future body shape slips a raw read
        // past the remap, the bridge's `null` or type-default argument would leak into user code
        // unguarded by the mask. Throwing lands in the catch below (`stats.failed`), and the runtime falls
        // back to the native `<init>`. The selector's own `else` reads are exempt by identity.
        if (inlineDefaults) {
          val defaultedHelperParamSyms = orderedHelperParams
            .filter { it.first.defaultValue != null }
            .mapTo(HashSet()) { it.second.symbol }
          if (defaultedHelperParamSyms.isNotEmpty()) {
            fn.body!!.acceptChildrenVoid(object : IrVisitorVoid() {
              override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
              }

              override fun visitGetValue(expression: IrGetValue) {
                check(
                  expression in maskSelectorPassedReads ||
                    expression.symbol !in defaultedHelperParamSyms,
                ) {
                  "ctor-helper invariant violated: raw read of defaulted param " +
                    "'${expression.symbol.owner.name}' survived default inlining in " +
                    "${userClass.fqNameWhenAvailable}.$CTOR_STATIC_HELPER_NAME ($tail)"
                }
                super.visitGetValue(expression)
              }
            })
          }
        }
        stats.emitted += 1
      } catch (t: Throwable) {
        // One malformed body must not abort the emit: drop the half-built helper so the runtime falls
        // back to the native `<init>`.
        sibling.declarations.remove(fn)
        stats.failed += 1
      }
    }

    buildHelper(CtorHelperTail.NONE) // direct `Foo(a, b, …)` calls
    buildHelper(CtorHelperTail.MASK_AND_MARKER) // `Foo()` / kotlinc `$default`
    // `InlineClassLowering` emits the mask-less value-class `$default` constructor only when a primary
    // parameter is a `@JvmInline value class`, so the matching `(self, args…, Marker)V` helper is emitted
    // exactly then; for other classes it would be dead weight and could alias another descriptor.
    val hasValueClassPrimaryParam = hasValueClassPrimaryCtorParam(userClass)
    if (hasValueClassPrimaryParam) {
      buildHelper(CtorHelperTail.MARKER_ONLY) // value-class `$default` (no mask)
    }
  }

  /** Tail shape of a generated `hotswanInit` constructor helper. */
  private enum class CtorHelperTail { NONE, MASK_AND_MARKER, MARKER_ONLY }

  /**
   * `true` if making this type nullable leaves its JVM descriptor unchanged, i.e. a plain
   * (non-`@JvmInline`) reference type. Primitives and value classes box when nullable, which would break
   * the runtime's `hotswanInit(...)V` lookup, and they never get a backend null-check assertion anyway.
   */
  private fun IrType.isNullCheckSuppressibleReference(): Boolean {
    if (isPrimitiveType()) return false
    val owner = classOrNull?.owner ?: return false
    return !owner.isValue
  }

  /** Diagnostic counters for [copyConstructorsAsStaticHelpers]. */
  internal data class CtorHelperStats(
    var emitted: Int = 0,
    var failed: Int = 0,
    var skippedNonBlockBody: Int = 0,
    /**
     * Field stores left out of a `hotswanInit` helper because the backend deletes the delegate field
     * they would target. Counted per helper, so one property counts once per emitted tail shape. See
     * [JvmDelegateElision].
     */
    var skippedElidedDelegateWrites: Int = 0,
  )

  /**
   * Builds an empty `<UserName>_INTERP` shell: a public final class extending `Any` with a single no-arg
   * primary constructor delegating to `Any.<init>()`, then stamps the user class's real shape on it (see
   * [stampOriginalShape]).
   */
  private fun buildInterpShell(userClass: IrClass, file: IrFile): IrClass {
    // The sibling extends `Any`, not the user class's real super. Extending `ComponentActivity` or
    // `ViewModel` would not make `super.foo()` work: the backend compiles a super call from another class
    // through a synthetic accessor typed to the original class, which the sibling's `this` cannot
    // satisfy. Super calls are folded into `super#` dispatch instead (see [copyMethodsToSibling]), and
    // members the user class inherits without overriding resolve natively against its real parent.
    val sibling = pluginContext.irFactory.buildClass {
      name = Name.identifier("${userClass.name.identifier}$INTERP_SUFFIX")
      kind = ClassKind.CLASS
      visibility = DescriptorVisibilities.PUBLIC
      modality = Modality.FINAL
      origin = IrOrigins.DEFINED
    }.apply {
      parent = file
      superTypes = listOf(pluginContext.irBuiltIns.anyType)
      createThisReceiverParameter()
    }

    val anyCtor = pluginContext.irBuiltIns.anyClass.owner.constructors.first()
    sibling.addConstructor {
      isPrimary = true
      visibility = DescriptorVisibilities.PUBLIC
    }.apply {
      body = DeclarationIrBuilder(pluginContext, symbol).irBlockBody {
        +IrDelegatingConstructorCallImpl.fromSymbolOwner(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          pluginContext.irBuiltIns.unitType,
          anyCtor.symbol,
        )
        +IrInstanceInitializerCallImpl(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          sibling.symbol,
          pluginContext.irBuiltIns.unitType,
        )
      }
    }

    stampOriginalShape(userClass, sibling)
    return sibling
  }

  /**
   * The shell extends `Any` (see [buildInterpShell]), which erases the user class's real `superName` and
   * `interfaces` from the bytecode the runtime registers. A carrier of a class added during a hot reload
   * (`class RadialEmitter(cfg) : Emitter(cfg)`) would then fail `CHECKCAST Emitter` / `INSTANCEOF
   * Emitter` in `StackInterpreter.interpreterInstanceMatches`, which walks the registered super chain.
   *
   * So the real super and interface internal names are stamped onto the shell as a
   * `private static final String $hotswanOriginalShape` constant (`"<superInternal>|<i1>,<i2>,…"`, an
   * empty super meaning `java/lang/Object`). ASM exposes a `static final` String constant as
   * `FieldNode.value`, so there is no `<clinit>` to interpret and no annotation class to ship;
   * [InterpretedClass] seeds `superName`/`interfaces` from it at registration. Omitted when the real
   * shape already matches the shell (`Any` super, no interfaces).
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun stampOriginalShape(userClass: IrClass, sibling: IrClass) {
    val superInternal = userClass.superTypes
      .firstOrNull {
        it != pluginContext.irBuiltIns.anyType &&
          it.classOrNull?.owner?.kind == ClassKind.CLASS
      }
      ?.classOrNull?.let { JvmDescriptors.internalNameOf(it.owner) }
      .orEmpty()
    val ifaceInternals = userClass.superTypes
      .filter { it.classOrNull?.owner?.kind == ClassKind.INTERFACE }
      .mapNotNull { it.classOrNull?.let { c -> JvmDescriptors.internalNameOf(c.owner) } }
    // Same shape as the shell (`Any` super, no interfaces): no field needed.
    if (superInternal.isEmpty() && ifaceInternals.isEmpty()) return
    val encoded = superInternal + "|" + ifaceInternals.joinToString(",")
    sibling.addField {
      name = Name.identifier(ORIGINAL_SHAPE_FIELD_NAME)
      type = pluginContext.irBuiltIns.stringType
      visibility = DescriptorVisibilities.PRIVATE
      isFinal = true
      isStatic = true
      origin = IrOrigins.DEFINED
    }.apply {
      initializer = pluginContext.irFactory.createExpressionBody(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        expression = IrConstImpl.string(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          pluginContext.irBuiltIns.stringType,
          encoded,
        ),
      )
    }
  }

  /**
   * Builds an empty `<File>Kt_INTERP` shell in [file], extending `Any` with a single no-arg primary
   * constructor. [copyMethodsToSibling] adds [file]'s top-level function bodies to it as static methods.
   */
  private fun buildFileFacadeInterpShell(file: IrFile): IrClass {
    val sibling = pluginContext.irFactory.buildClass {
      name = Name.identifier("${fileFacadeSimpleName(file)}$INTERP_SUFFIX")
      kind = ClassKind.CLASS
      visibility = DescriptorVisibilities.PUBLIC
      modality = Modality.FINAL
      origin = IrOrigins.DEFINED
    }.apply {
      parent = file
      superTypes = listOf(pluginContext.irBuiltIns.anyType)
      createThisReceiverParameter()
    }

    val anyCtor = pluginContext.irBuiltIns.anyClass.owner.constructors.first()
    sibling.addConstructor {
      isPrimary = true
      visibility = DescriptorVisibilities.PUBLIC
    }.apply {
      body = DeclarationIrBuilder(pluginContext, symbol).irBlockBody {
        +IrDelegatingConstructorCallImpl.fromSymbolOwner(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          pluginContext.irBuiltIns.unitType,
          anyCtor.symbol,
        )
        +IrInstanceInitializerCallImpl(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          sibling.symbol,
          pluginContext.irBuiltIns.unitType,
        )
      }
    }

    return sibling
  }

  /**
   * Counters returned by [rewriteUserClassBodies], logged by the caller through its message collector.
   */
  internal data class RewriteStats(
    val seenClasses: Int,
    val seenMethods: Int,
    val rewrittenMethods: Int,
    val skippedMethods: Int,
  )

  /**
   * Counters returned by [emitInterpSiblings].
   *
   * Classes:
   *  - [seenUserClasses]: user-class candidates after the [FRAMEWORK_PREFIXES] filter.
   *  - [emittedSiblings]: `_INTERP` classes added to the module, file facades included.
   *  - [skippedByFilter]: candidates refused by [shouldEmitSibling].
   *  - [droppedEmptySiblings]: siblings dropped because nothing was copied into them.
   *
   * Methods:
   *  - [copiedMethods]: methods whose original bodies were copied into a sibling.
   *  - [skippedByTypeParam]: generic methods (type parameters, or a type-variable return or parameter).
   *  - [skippedBySuper]: bodies that already call, or would need, a synthetic `access$…` accessor.
   *  - [skippedByVisibility]: currently always 0; visibility does not block a copy.
   *  - [skippedByNestedClass]: local functions, and accessors that would lift a local class to an
   *    invalid name.
   *
   * Fields:
   *  - [copiedFields]: backing fields whose initializers were copied.
   *  - [skippedFieldsNoBacking]: properties without a backing field.
   *  - [skippedFieldsNoInit]: backing fields without an initializer (`lateinit`, abstract,
   *    constructor-assigned).
   *  - [skippedFieldsStatic]: static fields.
   *  - [skippedFieldsCtorParam]: fields initialized from a constructor parameter.
   */
  internal data class EmitStats(
    val seenUserClasses: Int,
    val emittedSiblings: Int,
    val skippedByFilter: Int,
    val droppedEmptySiblings: Int = 0,
    val copiedMethods: Int = 0,
    val skippedByTypeParam: Int = 0,
    val skippedBySuper: Int = 0,
    val skippedByVisibility: Int = 0,
    val skippedByNestedClass: Int = 0,
    /**
     * Methods left native by [bodyCallsMemberWithoutReceiver] on the copy path. Normally 0, because
     * [shouldRewrite] already refuses them; reported so a future caller that bypasses it is visible.
     */
    val skippedByReceiverlessCall: Int = 0,
    /** Of [copiedMethods], how many were `@Composable` (carried `$composer`). */
    val copiedComposable: Int = 0,
    val copiedFields: Int = 0,
    val skippedFieldsNoBacking: Int = 0,
    val skippedFieldsNoInit: Int = 0,
    val skippedFieldsStatic: Int = 0,
    val skippedFieldsCtorParam: Int = 0,
    /**
     * Delegated properties whose backing field the backend deletes, so neither the sibling's fields nor
     * its `<init>` may name it. Reported so that 0 is distinguishable from the elision check being
     * unavailable (see [JvmDelegateElision.unavailableReason]).
     */
    val skippedFieldsElidedDelegate: Int = 0,
    /** The same properties, as stores left out of the `hotswanInit` helpers. */
    val skippedCtorHelperElidedDelegateWrites: Int = 0,
    /** `hotswanInit` constructor helpers emitted. */
    val ctorHelpersEmitted: Int = 0,
    val ctorHelpersFailed: Int = 0,
  ) {
    companion object {
      val NONE: EmitStats = EmitStats(0, 0, 0)
    }
  }

  /**
   * `true` if [cls] transitively extends or implements one of [FRAMEWORK_ENTRY_FQNS], the classes
   * Android and Jetpack instantiate before `Application.onCreate` and so before `HotSwanV2Initializer`
   * installs the dispatcher.
   *
   * Walks classes and interfaces (interfaces matter for `androidx.startup.Initializer`). External
   * supertypes resolve to stubs whose `fqNameWhenAvailable` is populated, which is enough for the match.
   */
  private fun isFrameworkEntrySubclass(cls: IrClass): Boolean {
    val visited = HashSet<String>()
    val queue = ArrayDeque<IrClass>().apply { add(cls) }
    while (queue.isNotEmpty()) {
      val current = queue.removeFirst()
      val fqn = current.fqNameWhenAvailable?.asString()
      if (fqn != null) {
        if (!visited.add(fqn)) continue
        if (fqn in FRAMEWORK_ENTRY_FQNS) return true
      }
      for (sup in current.superTypes) {
        // Check the supertype's FQN before dereferencing its owner, which also works for external stubs
        // (same pattern as [isClassExcluded]).
        val supFqn = sup.classFqName?.asString()
        if (supFqn != null && supFqn in FRAMEWORK_ENTRY_FQNS) return true
        sup.classOrNull?.owner?.let { queue.add(it) }
      }
    }
    return false
  }

  /**
   * Objects only: `true` if [cls]'s supertype closure contains `java.io.Serializable` or
   * `android.os.Parcelable`. Same walk as [isFrameworkEntrySubclass].
   */
  private fun hasSerializableIdentitySupertype(cls: IrClass): Boolean {
    val visited = HashSet<String>()
    val queue = ArrayDeque<IrClass>().apply { add(cls) }
    while (queue.isNotEmpty()) {
      val current = queue.removeFirst()
      val fqn = current.fqNameWhenAvailable?.asString()
      if (fqn != null) {
        if (!visited.add(fqn)) continue
        if (fqn in SERIALIZABLE_IDENTITY_FQNS) return true
      }
      for (sup in current.superTypes) {
        val supFqn = sup.classFqName?.asString()
        if (supFqn != null && supFqn in SERIALIZABLE_IDENTITY_FQNS) return true
        sup.classOrNull?.owner?.let { queue.add(it) }
      }
    }
    return false
  }

  /**
   * [shouldEmitSibling] runs more than once per class, so the OBJECT_SERIALIZABLE_IDENTITY record is
   * deduplicated by FQN: one record per skipped object per compilation.
   */
  private val serializableObjectSkipsRecorded = HashSet<String>()

  private fun recordObjectSerializableIdentitySkip(cls: IrClass) {
    val fqn = cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()
    if (!serializableObjectSkipsRecorded.add(fqn)) return
    recordSkip(
      cls,
      SkipDecision(
        code = SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY,
        detail = "Kotlin `object` '$fqn' implements java.io.Serializable or " +
          "android.os.Parcelable — its identity can be re-materialized outside the " +
          "interpreter, so it is left native (not hot-reloadable) even with " +
          "instrumentObjects on.",
        stage = "validation",
        exceptionClass = null,
      ),
    )
  }

  /**
   * `true` if [cls] matches one of [excludePatterns] or carries `@HotPathArt`. Excluded classes are not
   * rewritten and get no `_INTERP` sibling; they stay native.
   */
  private fun isClassExcluded(cls: IrClass): Boolean {
    val fqn = cls.fqNameWhenAvailable?.asString() ?: return false
    if (matchesAnyPattern(fqn, excludePatterns)) return true
    // Compare `classFqName`, which does not dereference the annotation class's owner symbol:
    // `classOrNull?.owner?.fqNameWhenAvailable` can be null for an annotation from a separately compiled
    // module, which `@HotPathArt` always is (it ships in the published runtime).
    if (cls.annotationsCompat.any { it.type.classFqName?.asString() == HOT_PATH_ART_FQN }) {
      return true
    }
    return false
  }

  internal companion object {

    /**
     * Kill switch for the [bodyCallsMemberWithoutReceiver] guard. On.
     *
     * Off, a body containing a receiver-less member call is rewritten and copied to the sibling, and the
     * backend fails with `No argument for parameter … kind:DispatchReceiver`. That breaks the build, so
     * off is not a supported configuration; it exists so both paths can be exercised through
     * [RECEIVERLESS_CALL_GUARD_OVERRIDE_PROPERTY].
     */
    private const val RECEIVERLESS_CALL_GUARD_ENABLED: Boolean = true

    /**
     * Test-only system property overriding [RECEIVERLESS_CALL_GUARD_ENABLED]. Read at call time, never
     * cached; only `"true"`/`"false"` count, and anything else (including absent) defers to the
     * constant, so a real build (kotlinc or the Kotlin daemon, which never sees this property) behaves as
     * the constant says. Deliberately not a compiler-plugin option: an option whose off state cannot
     * compile is not a useful option.
     */
    private const val RECEIVERLESS_CALL_GUARD_OVERRIDE_PROPERTY: String =
      "hotswan.test.receiverlessCallGuard"

    /**
     * [RECEIVERLESS_CALL_GUARD_ENABLED], or its [RECEIVERLESS_CALL_GUARD_OVERRIDE_PROPERTY] test
     * override.
     */
    private fun receiverlessCallGuardEnabled(): Boolean =
      when (System.getProperty(RECEIVERLESS_CALL_GUARD_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> RECEIVERLESS_CALL_GUARD_ENABLED
      }

    /**
     * Test-only A/B switch for the [CTOR_SUPER_HELPER_NAME] split; `"false"` restores the single-method
     * helper. Read at call time; anything but `"false"` (including absent, as in every real build) keeps
     * the split.
     */
    private const val SPLIT_SUPER_DELEGATION_OVERRIDE_PROPERTY: String = "hotswan.test.splitSuperDelegation"

    private fun splitSuperDelegationEnabled(): Boolean =
      System.getProperty(SPLIT_SUPER_DELEGATION_OVERRIDE_PROPERTY) != "false"

    /**
     * Test-only A/B switch for the [SkipReasonCode.UNCOPYABLE_LOCAL_CLASS] refusal; `"false"` keeps the sibling.
     * Read at call time; absent in every real build.
     */
    private fun uncopyableLocalClassGuardEnabled(): Boolean =
      System.getProperty("hotswan.test.uncopyableLocalClassGuard") != "false"

    /**
     * From Kotlin 2.4, `JvmUpgradeCallableReferences` runs before the local class names are invented and builds a
     * new reference node without the original's attribute owner, so a lambda class or reference class in a copy is
     * named after the copy. Kotlin 2.3 copied the owner over.
     */
    private val COMPILER_NAMES_COPIED_LAMBDAS_APART: Boolean = run {
      // An unstamped compiler reports "@snapshot@": read it as the newer behavior, which only refuses more.
      val parts = org.jetbrains.kotlin.config.KotlinCompilerVersion.VERSION.split('.', '-').map { it.toIntOrNull() }
      val major = parts.getOrNull(0) ?: return@run true
      val minor = parts.getOrNull(1) ?: return@run true
      major > 2 || (major == 2 && minor >= 4)
    }

    /**
     * Suffix appended to a user class name to form its sibling class name. Must match the default
     * `interpClassSuffix` of `BytecodeExtractorTask` in interpreter-compiler-gradle, which filters
     * extracted classes by it.
     */
    const val INTERP_SUFFIX: String = "_INTERP"

    /**
     * Name of the static constructor helper [copyConstructorsAsStaticHelpers] emits. Must stay identical
     * to `StackInterpreter.CTOR_STATIC_HELPER_NAME`: the runtime looks up
     * `hotswanInit(L<owner>;<ctorArgs>)V` when the real `<init>` is not in the sibling's method table.
     * The two modules share no artifact, so the literal string is the contract.
     */
    const val CTOR_STATIC_HELPER_NAME: String = "hotswanInit"

    /**
     * Name of the static method holding a JVM helper's super delegation, `(L<owner>;<superArgs>)V`, called
     * from [CTOR_STATIC_HELPER_NAME]. The runtime needs no knowledge of it: it is an ordinary static call
     * on the sibling, and the delegation inside is the same carrier `<init>` it already redirects.
     */
    const val CTOR_SUPER_HELPER_NAME: String = "hotswanInit\$super"

    /**
     * Suffix of the private twin holding a rewritten method's compiled body ([keepCompiledBodiesBehindStubs]),
     * and so of every class the backend generates inside it. Must stay identical to
     * `ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX` in the Gradle plugin, which filters those classes by name.
     */
    const val COMPILED_FALLBACK_SUFFIX: String = "\$hotswanCompiled"

    /**
     * Name of the `private static final String` field [stampOriginalShape] emits to carry the user
     * class's real `superName`/`interfaces`. Must stay identical to
     * `InterpretedClass.ORIGINAL_SHAPE_FIELD_NAME`, which the runtime reads to restore the hierarchy for
     * `CHECKCAST`/`INSTANCEOF`. The two modules share no artifact, so the literal string is the contract.
     * The `$` prefix keeps it from colliding with a Kotlin backing field.
     */
    const val ORIGINAL_SHAPE_FIELD_NAME: String = "\$hotswanOriginalShape"

    /** `kotlin.jvm.internal.DefaultConstructorMarker`, the last parameter type of a `$default` constructor. */
    val DEFAULT_CTOR_MARKER_CLASS_ID: ClassId =
      ClassId(FqName("kotlin.jvm.internal"), Name.identifier("DefaultConstructorMarker"))

    /**
     * `IrDeclarationOrigin` name of a data class's generated members (`equals`/`hashCode`/`toString`/
     * `componentN`/`copy`). There is no public constant for it in the API surface we depend on, so
     * [shouldRewrite] matches `origin.toString()`, like [IrOrigins.isDefined].
     */
    const val GENERATED_DATA_CLASS_MEMBER_ORIGIN: String = "GENERATED_DATA_CLASS_MEMBER"

    /**
     * Framework-entry supertypes whose subclasses and implementors are skipped by
     * [isFrameworkEntrySubclass]. The OS or AndroidX instantiate each of these before
     * `Application.onCreate`, when `HotSwanV2Initializer` installs the dispatcher, so a dispatch stub in
     * a subclass would throw at first launch.
     *
     * Only classes created before the `Application` belong here. Activity, Fragment, ViewModel and
     * `ServiceConnection` run after `Application.onCreate`, when the dispatcher is up.
     */
    private val FRAMEWORK_ENTRY_FQNS: Set<String> = setOf(
      // AppComponentFactory family (Android 9+ `<application android:appComponentFactory>`).
      "androidx.core.app.AppComponentFactory",
      "android.app.AppComponentFactory",
      // androidx.startup `Initializer<T>` interface. `InitializationProvider`
      // (a manifest-merged ContentProvider) instantiates these in
      // `attachBaseContext`, before `Application.onCreate`.
      "androidx.startup.Initializer",
      // ContentProviders (manifest `<provider>`) are created before Application.onCreate, including
      // Hilt's wrapped components.
      "android.content.ContentProvider",
      // Application subclasses, defensively: the user's Application is normally not rewritten, but this
      // covers builds where the plugin is applied to the `:app` module.
      "android.app.Application",
      // Created on demand by the framework, possibly before any Activity (BOOT_COMPLETED broadcasts,
      // push notifications, JobScheduler).
      "android.app.Service",
      "android.content.BroadcastReceiver",
    )

    /**
     * Supertypes that veto sibling emission for an `object` under `instrumentObjects`, because its
     * identity can be re-materialized outside the interpreter. See [hasSerializableIdentitySupertype] and
     * [SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY].
     */
    private val SERIALIZABLE_IDENTITY_FQNS: Set<String> = setOf(
      // `java.io.Serializable` is deliberately not listed: Voyager's `Screen` interface extends it, so
      // listing it would reject every Voyager `object X : Screen` and `Tab`, the main use case of
      // `instrumentObjects`. Instrumentation never touches `<init>`, `<clinit>`, fields, `readResolve` or
      // `serialVersionUID`, so Java serialization behaves exactly as before; a deserialized duplicate is
      // just another receiver, and the pinned `INSTANCE` only concerns `getstatic`. Parcelable stays as
      // insurance, since its CREATOR machinery depends more heavily on class shape.
      "android.os.Parcelable",
    )

    /** Annotation that opts a class or function out of the split. Defined in `interpreter-runtime`. */
    const val HOT_PATH_ART_FQN: String = "com.skydoves.compose.hotswan.interpreter.runtime.HotPathArt"

    /**
     * Compose's `@FunctionKeyMeta(key, startOffset, endOffset)`, emitted on every @Composable; `key` is
     * the function's `startRestartGroup` group key. It is the one annotation copied onto the sibling, so
     * the IDE can read it from the shipped class and pass it as `changedGroupKeys`.
     */
    const val FUNCTION_KEY_META_FQN: String = "androidx.compose.runtime.internal.FunctionKeyMeta"

    /**
     * Whether [fqn] matches any of the exclude [patterns]. This is the only implementation of the
     * matching; the Gradle DSL just collects the patterns.
     *
     *  - `com.foo.**` matches any FQN starting with `com.foo.`
     *  - `com.foo.*` matches `com.foo.X` (a single segment under `com.foo`, no further dots)
     *  - anything else is an exact match
     */
    fun matchesAnyPattern(fqn: String, patterns: List<String>): Boolean =
      patterns.any { pattern -> matchesPattern(fqn, pattern) }

    private fun matchesPattern(fqn: String, pattern: String): Boolean {
      return when {
        pattern.endsWith(".**") -> fqn.startsWith(pattern.removeSuffix("**"))
        pattern.endsWith(".*") -> {
          val prefix = pattern.removeSuffix("*")
          fqn.startsWith(prefix) && '.' !in fqn.substring(prefix.length)
        }
        else -> fqn == pattern
      }
    }

    /**
     * FQN prefixes treated as framework, stdlib or build infrastructure rather than user code. Biased
     * towards skipping a user class that happens to live in one of these packages rather than splitting
     * a framework class. Further packages can be excluded with `hotSwanCompiler { exclude(...) }`.
     */
    val FRAMEWORK_PREFIXES: List<String> = listOf(
      "java.",
      "javax.",
      "kotlin.",
      "kotlinx.",
      "android.",
      "androidx.",
      "dalvik.",
      "com.android.",
      "com.google.android.",
      // Specific JetBrains library packages rather than all of `org.jetbrains.`, so user code under
      // `org.jetbrains.*` is still rewritten. Value-class arguments crossing the native/interpreter
      // boundary are coerced by `ValueClassCoercion` and `ReflectionArtBridge.coerceArgsForMethodHandle`.
      "org.jetbrains.annotations.",
      "org.jetbrains.androidx.",
      "org.jetbrains.compose.",
      "org.jetbrains.kotlin.",
      "org.jetbrains.kotlinx.",
      "org.jetbrains.skia.",
      "org.jetbrains.skiko.",
      "sun.",
      "jdk.",
    )

    fun isFrameworkClass(fqn: String): Boolean = FRAMEWORK_PREFIXES.any { fqn.startsWith(it) }
  }
}

/**
 * Rewrites copied constructor code into its static-helper form for
 * [ClassSplitter.copyConstructorsAsStaticHelpers]; see that function for the design. Children are
 * transformed before each node-specific rewrite, so rewritten delegation arguments and initializer
 * expressions already have their parameter references remapped.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class CtorHelperTransformer(
  private val pluginContext: IrPluginContext,
  private val userClass: IrClass,
  private val helperFn: IrSimpleFunction,
  private val selfParam: IrValueParameter,
  /** Original ctor value-param symbol → this helper's matching param. */
  private val paramMap: Map<IrValueSymbol, IrValueParameter>,
  /** Every same-class ctor → its emitted static helper (for `this(...)`). */
  private val ctorToHelper: Map<IrConstructor, IrSimpleFunction>,
  /** Backing fields with initializers, in declaration order, for instance-initializer expansion. */
  private val initBackingFields: List<IrField>,
  /**
   * Folds a `super.<method>()` carried by the copy into a `super#`-keyed `Interpreter.dispatch`, the
   * same lowering [ClassSplitter.copyMethodsToSibling] uses for method bodies (the caller passes the
   * same `buildSuperDispatchExpression` lambda). `null` leaves super calls alone.
   *
   * Returning `null` for an individual call declines that call: the caller decided its `super#` key
   * would not resolve, and leaving the IR untouched lets `SyntheticAccessorLowering` handle it. See
   * [JvmDescriptors.superDispatchKeyResolves].
   */
  private val superCallRewriter: ((IrCall) -> IrExpression?)? = null,
) : IrElementTransformerVoid() {

  private fun builder() =
    DeclarationIrBuilder(pluginContext, helperFn.symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET)

  /**
   * Greater than zero while transforming inside a local class or anonymous object declared in the
   * copied constructor code (`val cb = object : Callback { … }`). Dropping the delegating constructor
   * call and expanding the instance initializer are only valid for the user class's own constructor,
   * which the static helper replaces. A nested class keeps a real `<init>` in the bytecode, so its
   * delegation and instance initializer must stay, or the backend's `delegationKind` check fails
   * ("Expected exactly one delegating constructor call but 0 encountered"). Value remapping
   * (`this@User`, captured constructor parameters) still applies inside the nested class.
   */
  private var nestedClassDepth: Int = 0

  override fun visitClass(declaration: IrClass): IrStatement {
    nestedClassDepth += 1
    return try {
      super.visitClass(declaration)
    } finally {
      nestedClassDepth -= 1
    }
  }

  /**
   * Folds super calls in constructor code. `init { super.setup() }` and an initializer like
   * `val d = super.compute()` are copied into the static `hotswanInit` helper on a sibling that extends
   * `Any`, where `invokespecial` cannot be expressed. Left alone, `SyntheticAccessorLowering` would
   * synthesize `access$<name>$s<hash>(<User>)` on the user class and call it from the helper. That only
   * works in a build whose source already contained the super call: a reload that introduces one would
   * ship a helper calling an accessor the installed class does not have, and fail with
   * `NoSuchMethodError` when the interpreter constructs the class.
   *
   * Folding into `super#<owner>#<name><desc>` removes that dependency: the key is resolved at runtime
   * against the loaded class (interpreted super chain first, then `ReflectionArtBridge`'s
   * `findSpecial`).
   *
   * Only at `nestedClassDepth == 0`: a super call inside a nested local class belongs to that class,
   * which keeps a real supertype and can express `invokespecial` natively, so that IR is left untouched.
   */
  override fun visitCall(expression: IrCall): IrExpression {
    // Children first (`this@User` -> `self`, constructor params -> helper params), so the rewriter sees
    // the helper's `self` as `arguments[0]`, matching the runtime's `args[0] = receiver` contract.
    val transformed = super.visitCall(expression)
    val rewriter = superCallRewriter ?: return transformed
    if (nestedClassDepth > 0) return transformed
    if (transformed !is IrCall || transformed.superQualifierSymbol == null) return transformed
    // `null` declines: for a callee with a mangled JVM name (`getSecret$module`, `make-I4z7-u8`) the
    // `super#` key would not resolve, while leaving the call alone lets `SyntheticAccessorLowering` emit
    // a correctly mangled `access$…`.
    return rewriter.invoke(transformed) ?: transformed
  }

  override fun visitGetValue(expression: IrGetValue): IrExpression {
    paramMap[expression.symbol]?.let { hp ->
      return IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, hp.type, hp.symbol)
    }
    if (expression.symbol == userClass.thisReceiver?.symbol) {
      return IrGetValueImpl(
        SYNTHETIC_OFFSET,
        SYNTHETIC_OFFSET,
        selfParam.type,
        selfParam.symbol,
      )
    }
    return super.visitGetValue(expression)
  }

  override fun visitSetValue(expression: IrSetValue): IrExpression {
    val mapped = paramMap[expression.symbol]
    if (mapped != null) {
      val newValue = expression.value.transform(this, null)
      return builder().run {
        org.jetbrains.kotlin.ir.expressions.impl.IrSetValueImpl(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          pluginContext.irBuiltIns.unitType,
          mapped.symbol,
          newValue,
          expression.origin,
        )
      }
    }
    return super.visitSetValue(expression)
  }

  override fun visitInstanceInitializerCall(
    expression: IrInstanceInitializerCall,
  ): IrExpression {
    // Only the user class's own instance initializer is expanded into `self.<field> = …`; one inside a
    // nested local class belongs to that class's real `<init>` (see [nestedClassDepth]).
    if (nestedClassDepth > 0) return super.visitInstanceInitializerCall(expression)
    // The initializer of a constructor-parameter-backed `val` is `IrGetValue(primaryCtorParam)`, which
    // `transform(this)` remaps to the helper parameter.
    val b = builder()
    return b.irBlock(resultType = pluginContext.irBuiltIns.unitType) {
      for (bf in initBackingFields) {
        val initExpr = bf.initializer?.expression ?: continue
        val copied = initExpr.deepCopyWithSymbols(helperFn).ownAttributes()
          .transform(this@CtorHelperTransformer, null) as IrExpression
        +irSetField(
          irGet(selfParam),
          bf,
          copied,
        )
      }
    }
  }

  override fun visitDelegatingConstructorCall(
    expression: IrDelegatingConstructorCall,
  ): IrExpression {
    // A delegating call inside a nested local class or anonymous object belongs to that class's real
    // `<init>`, which stays in the bytecode; dropping it would trip the backend's `delegationKind`
    // check. Only the user class's own delegation is rewritten (see [nestedClassDepth]).
    if (nestedClassDepth > 0) return super.visitDelegatingConstructorCall(expression)
    // Transform arguments first (parameter references to helper parameters, nested calls, …).
    expression.transformChildrenVoid()
    val targetCtor = expression.symbol.owner
    val targetClass = targetCtor.parentAsClass

    // `super.<init>()` to `Any`: drop it (the allocation already set up the object).
    if (targetClass.symbol == pluginContext.irBuiltIns.anyClass) {
      return builder().irBlock(resultType = pluginContext.irBuiltIns.unitType) {}
    }

    // `this(...)` to a same-class constructor: call that constructor's helper with `self` and the
    // transformed arguments.
    val targetHelper = ctorToHelper[targetCtor]
    if (targetHelper != null) {
      val b = builder()
      val call = b.irCall(targetHelper.symbol)
      call.arguments[0] = IrGetValueImpl(
        SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, selfParam.type, selfParam.symbol,
      )
      // `expression.arguments` aligns with `targetCtor.parameters`; the helper takes `self` followed by
      // the same parameters.
      for (i in expression.arguments.indices) {
        call.arguments[i + 1] = expression.arguments[i]
      }
      return call
    }

    // Delegation to a non-`Any` super: a new subclass of a new base class (`class RadialEmitter(cfg) :
    // Emitter(cfg)`). [isInstanceShadowEligibleForCtorCopy] only admits this when the super has its own
    // `hotswanInit` helper. Re-emit the delegation to the super's real `<init>`; the backend lowers it to
    // `INVOKESPECIAL <super>.<init>(…)V` on `self`, and at runtime `StackInterpreter.invokeWithReceiver`
    // redirects it to the super's helper. Each helper re-emits its own super delegation the same way,
    // down to the flat `Any`-super base.
    val recall = IrDelegatingConstructorCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      pluginContext.irBuiltIns.unitType,
      expression.symbol,
      typeArgumentsCount = expression.typeArguments.size,
    )
    for (i in expression.arguments.indices) {
      recall.arguments[i] = expression.arguments[i]
    }
    for (i in expression.typeArguments.indices) {
      recall.typeArguments[i] = expression.typeArguments[i]
    }
    return recall
  }
}
