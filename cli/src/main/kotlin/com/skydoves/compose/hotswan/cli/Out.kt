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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.PrintStream

/**
 * Where everything the CLI says goes.
 *
 * Human mode: results on stdout, progress on stderr. JSON mode (`--json`): exactly one JSON document on
 * stdout and nothing else, so an agent can parse stdout whole; progress is dropped unless `--verbose`,
 * because every extra line costs an agent tokens.
 */
internal class Out(
  val json: Boolean,
  private val color: Boolean,
  val verbose: Boolean,
  val quiet: Boolean,
  private val stdout: PrintStream,
  private val stderr: PrintStream,
  private val interactive: Boolean,
) {
  private var statusShown = false
  private val lock = Any()

  /** A result line (human mode only). */
  fun line(text: String = "") {
    if (json) return
    synchronized(lock) {
      clearStatusLocked()
      stdout.println(text)
    }
  }

  /** A progress note on stderr; hidden in JSON mode unless verbose, and under `--quiet`. */
  fun progress(text: String) {
    if ((json && !verbose) || quiet) return
    synchronized(lock) {
      clearStatusLocked()
      stderr.println(dim(text))
    }
  }

  /** Debug detail, only with `--verbose`. */
  fun debug(text: String) {
    if (!verbose) return
    synchronized(lock) {
      clearStatusLocked()
      stderr.println(dim("· $text"))
    }
  }

  /** A transient one-line status on an interactive terminal; a no-op anywhere else. */
  fun status(text: String) {
    if (!interactive || json || quiet) return
    synchronized(lock) {
      val width = 100
      val shown = if (text.length > width) text.take(width - 1) + "…" else text
      stderr.print("\r\u001B[2K" + dim(shown))
      stderr.flush()
      statusShown = true
    }
  }

  fun clearStatus() = synchronized(lock) { clearStatusLocked() }

  private fun clearStatusLocked() {
    if (statusShown) {
      stderr.print("\r\u001B[2K")
      stderr.flush()
      statusShown = false
    }
  }

  /**
   * Prints the one JSON document of this run (JSON mode only), compact: an agent pays for every byte. Every
   * document carries the same envelope: `schema`, `command`, `ok`, `exitCode`. A second call is ignored, so
   * a command that fails after emitting can never print two documents.
   */
  fun emit(command: String, ok: Boolean, exitCode: Int, body: JsonObjectBuilder.() -> Unit = {}) {
    if (!json) return
    val document = buildJsonObject {
      put("schema", 1)
      put("command", command)
      put("ok", ok)
      put("exitCode", exitCode)
      body()
    }
    synchronized(lock) {
      if (emitted) return
      emitted = true
      clearStatusLocked()
      stdout.printlnUtf8(COMPACT.encodeToString(JsonObject.serializer(), document))
    }
  }

  /** True once [emit] printed this run's document. */
  @Volatile
  var emitted: Boolean = false
    private set

  /** An error the user must read, in both modes (stderr). */
  fun error(text: String) {
    synchronized(lock) {
      clearStatusLocked()
      stderr.println(red(text))
    }
  }

  fun green(s: String) = paint(s, "32")
  fun red(s: String) = paint(s, "31")
  fun yellow(s: String) = paint(s, "33")
  fun cyan(s: String) = paint(s, "36")
  fun bold(s: String) = paint(s, "1")
  fun dim(s: String) = paint(s, "2")

  val okMark: String get() = green("✓")
  val failMark: String get() = red("✗")
  val warnMark: String get() = yellow("!")

  private fun paint(s: String, code: String) = if (color) "\u001B[${code}m$s\u001B[0m" else s

  companion object {
    private val COMPACT = Json { prettyPrint = false }

    fun create(args: Args, stdout: PrintStream = System.out, stderr: PrintStream = System.err): Out =
      create(args.has("json"), args.has("no-color"), args.has("verbose"), args.has("quiet"), stdout, stderr)

    fun create(json: Boolean, noColor: Boolean, verbose: Boolean, quiet: Boolean, stdout: PrintStream, stderr: PrintStream): Out {
      val tty = isTerminal() && System.getenv("TERM").orEmpty() != "dumb"
      val color = tty && !noColor && System.getenv("NO_COLOR") == null && !json
      return Out(json = json, color = color, verbose = verbose, quiet = quiet, stdout = stdout, stderr = stderr, interactive = tty)
    }

    /**
     * Whether stdout is a terminal. From JDK 22 `System.console()` is non-null even when output is piped, so
     * `Console.isTerminal()` (JDK 22+) is asked when it exists.
     */
    private fun isTerminal(): Boolean {
      val console = System.console() ?: return false
      return runCatching { console.javaClass.getMethod("isTerminal").invoke(console) as Boolean }.getOrDefault(true)
    }
  }
}

/** `1.2s`, `840ms`. */
internal fun formatMs(ms: Long): String = when {
  ms < 0 -> "?"
  ms < 1_000 -> "${ms}ms"
  ms < 60_000 -> String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)
  else -> "${ms / 60_000}m${(ms % 60_000) / 1000}s"
}

/**
 * Writes [text] and a newline as UTF-8 bytes, whatever the JVM's console encoding. JSON documents and MCP messages are
 * read by programs that expect UTF-8, while `System.out` encodes with `stdout.encoding`, which is the native code page
 * when stdout is a pipe or a file on Windows (#40), and that property does not exist before JDK 19.
 */
internal fun PrintStream.printlnUtf8(text: String) {
  write((text + "\n").toByteArray(Charsets.UTF_8))
  flush()
}
