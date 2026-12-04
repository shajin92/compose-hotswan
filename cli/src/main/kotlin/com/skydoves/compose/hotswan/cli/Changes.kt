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
package com.skydoves.compose.hotswan.cli

import java.io.File

/** What a reload should cover: the changed source files and the modules that own them. */
internal class ChangeSet(
  val files: List<File>,
  val modules: List<ModuleInfo>,
  /** Changed files in modules that have no HotSwan reload task, with why. */
  val skipped: List<String>,
  /** Edits the reload cannot carry (resource values, build scripts), each with its remedy. */
  val warnings: List<String>,
  /** How the set was chosen, when it was not from explicit files. */
  val note: String?,
  /** Modules with changed files that do not apply HotSwan. */
  val withoutHotswan: List<String> = emptyList(),
)

internal object Changes {
  private val CODE = setOf("kt", "java")

  /**
   * Chooses what to reload, in order: the files the user named; `--module`; files modified since the last
   * reload started; git's uncommitted files (first reload); the app module (nothing else to go on).
   */
  fun detect(
    model: ProjectModel,
    root: File,
    explicit: List<File>,
    moduleArg: String?,
    sinceMs: Long?,
    gitDirty: () -> List<File>?,
    /** What to reload when there is nothing to go on (first reload, clean tree): the target's own modules. */
    fallback: List<ModuleInfo> = model.appModules.filter { it.hasHotswan },
    /** Module file-list signatures at the last baseline; a module whose list changed had a file added, deleted or moved. */
    previousTree: Map<String, String>? = null,
    currentTree: Map<String, String>? = null,
  ): ChangeSet {
    if (moduleArg != null) {
      val module = model.module(moduleArg) ?: throw CliFailure(
        ExitCode.USAGE,
        "No module $moduleArg in this build.",
        "Modules with HotSwan: ${model.hotswanModules.joinToString { it.path }.ifEmpty { "none" }}.",
      )
      return ChangeSet(emptyList(), listOf(module), emptyList(), emptyList(), "module ${module.path} (--module)")
    }
    val (files, note) = when {
      explicit.isNotEmpty() -> {
        val missing = explicit.filterNot { it.isFile }
        if (missing.isNotEmpty()) {
          throw CliFailure(ExitCode.USAGE, "No such file: ${missing.joinToString { relativize(it.path, root) }}.")
        }
        explicit to null
      }
      sinceMs != null -> scan(model, sinceMs) to null
      else -> {
        val dirty = gitDirty()
        if (!dirty.isNullOrEmpty()) dirty to "first reload: uncommitted files from git" else emptyList<File>() to null
      }
    }
    // A delete or a move (which keeps the mtime) changes no file's timestamp, only the module's file list.
    val treeChanged = if (explicit.isEmpty() && previousTree != null && currentTree != null) {
      model.modules.filter { it.hasHotswan && previousTree[it.path] != currentTree[it.path] && (it.path in previousTree || it.path in currentTree) }
    } else {
      emptyList()
    }
    if (files.isEmpty() && explicit.isEmpty() && treeChanged.isEmpty()) {
      if (sinceMs == null) {
        return ChangeSet(emptyList(), fallback, emptyList(), emptyList(), "first reload: no change history yet, reloading ${fallback.joinToString { it.path }.ifEmpty { "nothing" }}")
      }
      return ChangeSet(emptyList(), emptyList(), emptyList(), emptyList(), null)
    }
    val set = classify(model, root, files, note, named = explicit.isNotEmpty())
    if (treeChanged.isEmpty()) return set
    val modules = (set.modules + treeChanged).distinctBy { it.path }
    val treeNote = "files were added, removed or moved in ${treeChanged.joinToString { it.path }}"
    return ChangeSet(set.files, modules, set.skipped, set.warnings, listOfNotNull(set.note, treeNote).joinToString("; "), set.withoutHotswan)
  }

  /** Per module, a hash of its source files' relative paths: it moves when a file is added, deleted or renamed. */
  fun signatures(model: ProjectModel): Map<String, String> = model.modules.filter { it.hasHotswan }.mapNotNull { module ->
    val src = File(module.dir, "src")
    if (!src.isDirectory) return@mapNotNull null
    val paths = src.walkTopDown().onEnter { it.name != "build" && !it.name.startsWith(".") }
      .filter { it.isFile && it.extension.lowercase() in CODE }
      .map { it.relativeTo(src).path }
      .sorted()
      .toList()
    module.path to Integer.toHexString(paths.joinToString("\n").hashCode()) + ":" + paths.size
  }.toMap()

  fun encodeSignatures(map: Map<String, String>): String = map.entries.joinToString(";") { "${it.key}=${it.value}" }

  fun decodeSignatures(raw: String?): Map<String, String>? = raw?.takeIf { it.isNotEmpty() }?.split(';')?.mapNotNull { e ->
    val k = e.substringBefore('=', "")
    val v = e.substringAfter('=', "")
    if (k.isEmpty() || v.isEmpty()) null else k to v
  }?.toMap()

  /**
   * [named]: the files came from the command line. Only then is a file HotSwan does not reload (a test resource, an
   * unknown kind) answered by name; found by the scan or by git, such a file says nothing, or every save of an
   * unrelated file (an XML file under `.idea`, a test fixture) would turn the reload into NOT_RELOADABLE.
   */
  internal fun classify(model: ProjectModel, root: File, files: List<File>, note: String?, named: Boolean = false): ChangeSet {
    val modules = LinkedHashMap<String, ModuleInfo>()
    val skipped = ArrayList<String>()
    val warnings = ArrayList<String>()
    val code = ArrayList<File>()
    val withoutHotswan = LinkedHashSet<String>()
    for (file in files) {
      val rel = relativize(file.path, root)
      val ext = file.extension.lowercase()
      val where = sourcePlace(rel)
      when {
        ext in CODE -> {
          val module = model.moduleOf(file)
          when {
            module == null -> skipped += "$rel is not inside any Gradle module"
            !module.hasHotswan -> {
              skipped += "$rel: module ${module.path} does not apply HotSwan, so it cannot be hot reloaded"
              withoutHotswan += module.path
            }
            else -> {
              code += file
              modules.putIfAbsent(module.path, module)
            }
          }
        }
        where == SourcePlace.TEST_RESOURCE -> if (named) skipped += "$rel is in a test source set, which the running app does not use"
        where == SourcePlace.COMPOSE_RESOURCE ->
          warnings += "$rel: Compose Multiplatform resources are not hot reloaded; rebuild and relaunch the app " +
            "(on Android: `hotswan run` or `hotswan reload --restart`)"
        where == SourcePlace.ANDROID_RESOURCE ->
          warnings += "$rel: resource edits are not hot reloaded from the CLI yet; run `hotswan run` to reinstall"
        ext == "kts" || file.name.endsWith(".gradle") || file.name.endsWith(".versions.toml") ->
          warnings += "$rel: build files are not hot reloadable; run `hotswan run` to rebuild and reinstall"
        file.name == "AndroidManifest.xml" ->
          warnings += "$rel: manifest edits need a reinstall; run `hotswan run`"
        // A file named on the command line is answered, never dropped into "no source file changed".
        named -> skipped += "$rel is not a source, resource or build file, so HotSwan does not reload it"
      }
    }
    return ChangeSet(code, modules.values.toList(), skipped, warnings, note, withoutHotswan.toList())
  }

  /** Files under each module's `src/` modified after [sinceMs]. */
  internal fun scan(model: ProjectModel, sinceMs: Long): List<File> {
    val out = ArrayList<File>()
    for (module in model.modules) {
      val src = File(module.dir, "src")
      if (!src.isDirectory) continue
      src.walkTopDown()
        .onEnter { it.name != "build" && !it.name.startsWith(".") }
        .filter { it.isFile && it.lastModified() > sinceMs && interesting(it, "src/" + it.relativeTo(src).path) }
        .forEach { out += it }
    }
    return out.distinctBy { it.canonicalPath }
  }

  private fun interesting(f: File, relativePath: String): Boolean {
    val ext = f.extension.lowercase()
    return ext in CODE || ext == "xml" ||
      (sourcePlace(relativePath) in RELOAD_RELEVANT_RESOURCES && !isEditorDebris(f.name))
  }

  private val RELOAD_RELEVANT_RESOURCES = setOf(SourcePlace.COMPOSE_RESOURCE, SourcePlace.ANDROID_RESOURCE)

  /** Files an editor or the OS leaves beside the real ones: `.DS_Store`, Vim's `.x.swp`, Emacs' `#x#` and `x~`. */
  private fun isEditorDebris(name: String): Boolean =
    name.startsWith('.') || name.startsWith('#') || name.endsWith('~') || name.endsWith(".swp") || name.endsWith(".tmp")

  internal enum class SourcePlace { COMPOSE_RESOURCE, ANDROID_RESOURCE, TEST_RESOURCE, OTHER }

  /**
   * Where a resource sits, judged on the path below the project (`a/src/commonMain/composeResources/...`): an absolute
   * path would call every file a resource once the checkout lives under a directory named `res`. Test source sets
   * (`test`, `androidTest`, `commonTest`, ...) are not part of the running app.
   */
  internal fun sourcePlace(relativePath: String): SourcePlace {
    val path = "/" + relativePath.replace('\\', '/')
    // The last `src/<set>/` before the resource directory, so a module under a top-level `src/` still reads its own set.
    val match = RESOURCE_PATH.findAll(path).lastOrNull() ?: return SourcePlace.OTHER
    val (sourceSet, dir) = match.destructured
    return when {
      isTestSourceSet(sourceSet) -> SourcePlace.TEST_RESOURCE
      dir == "composeResources" -> SourcePlace.COMPOSE_RESOURCE
      else -> SourcePlace.ANDROID_RESOURCE
    }
  }

  private val RESOURCE_PATH = Regex("/src/([^/]+)/(res|composeResources)/")

  /** `test`, `androidTest`, `commonTest`, `androidUnitTest`, `iosSimulatorArm64Test`, `testFixtures`; not `latest`. */
  private fun isTestSourceSet(name: String): Boolean = name.startsWith("test") || name.endsWith("Test")

  /**
   * Uncommitted files under [root] from `git status`, or `null` when git is unavailable. NUL-separated
   * (`-z`) so a path with spaces or non-ASCII characters arrives unquoted, and limited to [root]: in a
   * monorepo the sibling projects' edits are not this build's.
   */
  fun gitDirty(root: File): List<File>? {
    val result = Proc.run(listOf("git", "-C", root.path, "status", "--porcelain", "-z", "--untracked-files=all", "--", "."), 10_000)
    if (!result.ok) return null
    val top = Proc.run(listOf("git", "-C", root.path, "rev-parse", "--show-toplevel"), 5_000).text.trim()
    val base = if (top.isNotEmpty()) File(top) else root
    return parsePorcelainZ(result.text).map { File(base, it) }
      .filter { it.isFile && it.canonicalPath.startsWith(root.canonicalPath + File.separator) }
      .filter { interesting(it, it.canonicalFile.relativeTo(root.canonicalFile).path) }
  }

  /** Paths from `git status --porcelain -z`; a rename's entry is followed by its source path, which is skipped. */
  internal fun parsePorcelainZ(text: String): List<String> {
    val fields = text.split('\u0000')
    val out = ArrayList<String>()
    var i = 0
    while (i < fields.size) {
      val entry = fields[i]
      i++
      if (entry.length < 4) continue
      val status = entry.substring(0, 2)
      if (status[0] == 'R' || status[0] == 'C') i++
      if ('D' in status) continue
      out += entry.substring(3)
    }
    return out
  }
}
