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

import com.skydoves.compose.hotswan.protocol.Version
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * `hotswan mcp`: a Model Context Protocol server on stdio that needs no IDE. Each tool runs the matching
 * `hotswan` command in this process; reload and screenshot answers carry their images inline, so a model
 * sees the screen in the same turn instead of opening a file.
 *
 * Messages are newline-delimited JSON-RPC 2.0 on stdin/stdout; stdout carries nothing else.
 */
internal class McpCommand(
  private val cwd: File,
  private val stdout: PrintStream,
  /** The server's own `--project` / `--device` / `--app`, passed to every tool call. */
  private val common: List<String> = emptyList(),
  /** The server's `--target`, passed to the tools that take one (reload, screenshot). */
  private val target: String? = null,
) {

  private class Tool(
    val name: String,
    val description: String,
    val properties: Map<String, JsonObject>,
    val required: List<String> = emptyList(),
    val argv: (JsonObject) -> List<String>,
    val json: Boolean = true,
    val images: (JsonObject) -> List<String> = { emptyList() },
  )

  private fun prop(type: String, description: String, extra: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("type", type)
    put("description", description)
    extra()
  }

  private val tools: List<Tool> = listOf(
    Tool(
      "hotswan_reload",
      "Push the edits made since the last reload into the running app and verify the screen. Returns the outcome " +
        "(APPLIED, COMPILE_ERROR with file:line errors, RESTART_REQUIRED, ...), what changed on screen, and the " +
        "before|after|diff image. Call it after editing Compose code.",
      mapOf(
        "files" to prop("array", "Only these files (paths relative to the project).") { putJsonObject("items") { put("type", "string") } },
        "verify" to prop("boolean", "Compare screenshots before and after (default true)."),
        "restart" to prop("boolean", "When the change needs a restart, rebuild, relaunch and return to the same screen (default false)."),
      ),
      argv = { a ->
        listOf("reload") +
          (if (a.bool("verify") == false) listOf("--no-verify") else emptyList()) +
          (if (a.bool("restart") == true) listOf("--restart") else emptyList()) +
          a.strings("files").let { if (it.isEmpty()) it else listOf("--") + it }
      },
      images = { doc -> listOfNotNull(doc.path("screen", "images", "compare"), doc.path("screen", "images", "zoom")) },
    ),
    Tool(
      "hotswan_run",
      "Build, install and launch the app, then wait until it can be hot reloaded. Use first, and when a reload says RESTART_REQUIRED.",
      mapOf(
        "noBuild" to prop("boolean", "Relaunch the installed app without building."),
        "journey" to prop("string", "After launch, replay this saved journey to reach a screen."),
      ),
      argv = { a ->
        listOf("run") + (if (a.bool("noBuild") == true) listOf("--no-build") else emptyList()) +
          (a.string("journey")?.let { listOf("--journey", it) } ?: emptyList())
      },
    ),
    Tool(
      "hotswan_screenshot",
      "Capture the current screen of the running app.",
      emptyMap(),
      argv = { listOf("screenshot") },
      images = { doc -> listOfNotNull(doc.str("path")) },
    ),
    Tool(
      "hotswan_ui_tree",
      "Read the current screen as an indented outline: #id, role, \"text\", test tag, [actions] and @x,y. Cheaper than a screenshot for finding what to tap.",
      mapOf("all" to prop("boolean", "Include nodes without text or actions.")),
      argv = { a -> listOf("ui", "tree") + (if (a.bool("all") == true) listOf("--all") else emptyList()) },
      json = false,
    ),
    Tool(
      "hotswan_ui_tap",
      "Tap a node by its visible text, `tag=...`, `desc=...`, `#id`, or a point `@x,y`. A label taps its clickable parent.",
      mapOf(
        "selector" to prop("string", "What to tap."),
        "index" to prop("integer", "Which match when several do (1-based)."),
        "long" to prop("boolean", "Long-press instead."),
      ),
      required = listOf("selector"),
      argv = { a ->
        listOf("ui", if (a.bool("long") == true) "long-tap" else "tap") +
          (a.int("index")?.let { listOf("--index", it.toString()) } ?: emptyList()) + "--" + a.string("selector").orEmpty()
      },
    ),
    Tool(
      "hotswan_ui_type",
      "Type text into a text field (the only one on screen when no field is named).",
      mapOf("text" to prop("string", "The text."), "field" to prop("string", "Selector of the field.")),
      required = listOf("text"),
      argv = { a -> listOf("ui", "type", "--") + listOfNotNull(a.string("field")) + a.string("text").orEmpty() },
    ),
    Tool(
      "hotswan_ui_scroll",
      "Scroll the main list (or a named container) by about one screen.",
      mapOf(
        "direction" to prop("string", "up, down, left or right (default down).") { put("enum", JsonArray(listOf("up", "down", "left", "right").map(::JsonPrimitive))) },
        "selector" to prop("string", "The container to scroll."),
      ),
      argv = { a -> listOf("ui", "scroll", "--${a.string("direction") ?: "down"}", "--") + listOfNotNull(a.string("selector")) },
    ),
    Tool(
      "hotswan_ui_scroll_to",
      "Scroll until a node is on screen.",
      mapOf("selector" to prop("string", "What to bring on screen."), "up" to prop("boolean", "Scroll up instead of down.")),
      required = listOf("selector"),
      argv = { a -> listOf("ui", "scroll-to") + (if (a.bool("up") == true) listOf("--up") else emptyList()) + "--" + a.string("selector").orEmpty() },
    ),
    Tool(
      "hotswan_ui_wait",
      "Wait until a node appears (or disappears with gone=true).",
      mapOf(
        "selector" to prop("string", "What to wait for."),
        "timeoutMs" to prop("integer", "Give up after this long (default 10000)."),
        "gone" to prop("boolean", "Wait for it to disappear."),
      ),
      required = listOf("selector"),
      argv = { a ->
        listOf("ui", "wait", "--timeout", "${a.int("timeoutMs") ?: 10_000}ms") +
          (if (a.bool("gone") == true) listOf("--gone") else emptyList()) + "--" + a.string("selector").orEmpty()
      },
    ),
    Tool(
      "hotswan_ui_press",
      "Press a key: back, home, enter, tab, menu, recents or a KEYCODE_ name.",
      mapOf("key" to prop("string", "The key.")),
      required = listOf("key"),
      argv = { a -> listOf("ui", "press", a.string("key").orEmpty()) },
    ),
    Tool(
      "hotswan_journey",
      "Journeys are recorded paths to a screen (every ui action is recorded). save: keep the path to the current " +
        "screen under a name; run: walk a saved one again (for example after a restart); show: the steps of one, or of " +
        "the current path without a name; list: saved names; clear: forget the current path.",
      mapOf(
        "action" to prop("string", "save, run, show, list or clear.") { put("enum", JsonArray(listOf("save", "run", "show", "list", "clear").map(::JsonPrimitive))) },
        "name" to prop("string", "The journey's name (required for save and run)."),
      ),
      required = listOf("action"),
      argv = { a ->
        val action = a.string("action").orEmpty()
        if (action in setOf("save", "run") && a.string("name").isNullOrBlank()) throw RpcError(-32602, "hotswan_journey $action needs 'name'")
        listOf("journey", action) + listOfNotNull(a.string("name"))
      },
    ),
    Tool(
      "hotswan_logs",
      "The app's HotSwan log lines and warnings, or its crash.",
      mapOf("crash" to prop("boolean", "Only the crash buffer.")),
      argv = { a -> listOf("logs") + (if (a.bool("crash") == true) listOf("--crash") else emptyList()) },
    ),
    Tool("hotswan_status", "The device, the running app and the last reload.", emptyMap(), argv = { listOf("status") }),
    Tool("hotswan_doctor", "Check everything a reload needs (Java, adb, device, plugin, app, versions), with fixes.", emptyMap(), argv = { listOf("doctor") }),
  )

  /**
   * Reads requests until stdin closes. Tool calls run one at a time on a worker, so `ping` and cancellation are
   * answered while a build runs; `notifications/cancelled` interrupts the call, which stops its Gradle build.
   */
  fun run(input: BufferedReader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))): Int {
    val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "hotswan-mcp-tool").apply { isDaemon = true } }
    val running = ConcurrentHashMap<String, Future<*>>()
    try {
      while (true) {
        val line = input.readLine() ?: break
        if (line.isBlank()) continue
        // One bad message must never end the session: every failure becomes a JSON-RPC error.
        try {
          val request = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
          if (request == null) {
            send(error(JsonNull, -32700, "parse error"))
            continue
          }
          val id = request["id"]
          val method = (request["method"] as? JsonPrimitive)?.contentOrNull.orEmpty()
          val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
          if (id == null) {
            if (method == "notifications/cancelled") {
              params["requestId"]?.toString()?.let { running.remove(it)?.cancel(true) }
            }
            continue
          }
          if (method == "tools/call") {
            val key = id.toString()
            running[key] = worker.submit {
              try {
                send(respond(id) { call(params) })
              } finally {
                running.remove(key)
              }
            }
          } else {
            send(respond(id) { handle(method, params) })
          }
        } catch (e: Exception) {
          send(error(JsonNull, -32603, e.message ?: "internal error"))
        }
      }
    } finally {
      worker.shutdown()
      // Let a call already running answer before the process ends.
      worker.awaitTermination(10, TimeUnit.MINUTES)
    }
    return ExitCode.OK
  }

  private fun respond(id: JsonElement, block: () -> JsonElement): JsonObject = runCatching(block).fold(
    onSuccess = { result ->
      buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
      }
    },
    onFailure = { e ->
      if (e is InterruptedException || e.cause is InterruptedException) {
        error(id, -32800, "request cancelled")
      } else {
        error(id, (e as? RpcError)?.code ?: -32603, e.message ?: "internal error")
      }
    },
  )

  private class RpcError(val code: Int, message: String) : RuntimeException(message)

  private fun handle(method: String, params: JsonObject): JsonElement = when (method) {
    "initialize" -> buildJsonObject {
      val asked = params.str("protocolVersion")
      put("protocolVersion", if (asked in SUPPORTED) asked!! else SUPPORTED.first())
      putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
      putJsonObject("serverInfo") {
        put("name", "hotswan")
        put("version", Version.LIBRARY_VERSION)
      }
      put(
        "instructions",
        "Hot reload for the running Compose app in ${cwd.absolutePath}. Typical loop: edit code, call hotswan_reload, " +
          "check the returned image and outcome; use hotswan_ui_tree / hotswan_ui_tap to reach the screen that shows the edit.",
      )
    }
    "ping" -> JsonObject(emptyMap())
    "tools/list" -> buildJsonObject {
      put(
        "tools",
        buildJsonArray {
          for (t in tools) {
            add(
              buildJsonObject {
                put("name", t.name)
                put("description", t.description)
                putJsonObject("inputSchema") {
                  put("type", "object")
                  put("properties", JsonObject(t.properties))
                  if (t.required.isNotEmpty()) put("required", JsonArray(t.required.map(::JsonPrimitive)))
                }
              },
            )
          }
        },
      )
    }
    "tools/call" -> call(params)
    else -> throw RpcError(-32601, "method not found: $method")
  }

  private fun call(params: JsonObject): JsonElement {
    val name = params.str("name") ?: throw RpcError(-32602, "missing tool name")
    val tool = tools.firstOrNull { it.name == name } ?: throw RpcError(-32602, "unknown tool: $name")
    val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
    for (r in tool.required) if (arguments[r] == null) throw RpcError(-32602, "$name needs '$r'")
    val targeted = tool.name == "hotswan_reload" || tool.name == "hotswan_screenshot"
    val extra = if (targeted && target != null) listOf("--target", target) else emptyList()
    val result = InProcess(cwd, common + extra).run(tool.argv(arguments), json = tool.json)
    val text = if (tool.json) result.doc?.toString() ?: (result.stdout + result.stderr).trim() else (result.stdout.ifBlank { result.stderr }).trim()
    val images = result.doc?.let(tool.images).orEmpty().mapNotNull { path ->
      val f = File(path)
      if (!f.isFile || f.length() > MAX_IMAGE_BYTES) return@mapNotNull null
      buildJsonObject {
        put("type", "image")
        put("data", Base64.getEncoder().encodeToString(f.readBytes()))
        put("mimeType", "image/png")
      }
    }
    return buildJsonObject {
      put(
        "content",
        buildJsonArray {
          add(
            buildJsonObject {
              put("type", "text")
              put("text", text)
            },
          )
          images.forEach { add(it) }
        },
      )
      put("isError", result.code != ExitCode.OK)
    }
  }

  private fun error(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    putJsonObject("error") {
      put("code", code)
      put("message", message)
    }
  }

  @Synchronized
  private fun send(message: JsonObject) {
    stdout.printlnUtf8(message.toString())
  }

  companion object {
    /** Newest first; an older client is answered in its own version. */
    val SUPPORTED: List<String> = listOf("2025-06-18", "2025-03-26", "2024-11-05")

    /** Images above this are left out of an answer; the text still names the file. */
    const val MAX_IMAGE_BYTES: Long = 3L * 1024 * 1024
  }
}

private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.bool(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull ?: this[key]?.jsonPrimitive?.longOrNull?.toInt()
private fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()

/** A nested string field, `doc.path("screen", "images", "compare")`. */
private fun JsonObject.path(vararg keys: String): String? {
  var cur: JsonElement? = this
  for (k in keys) cur = (cur as? JsonObject)?.get(k)
  return (cur as? JsonPrimitive)?.contentOrNull
}
