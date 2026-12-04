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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.StringReader

class JourneyAndMcpTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val tree = UiTree.parse(
    """
    {"nodes":[
      {"id":1,"parentId":-1,"bounds":[0,0,1080,2400],"actions":[]},
      {"id":2,"parentId":1,"testTag":"Pokemon","bounds":[0,100,540,500],"actions":["OnClick"]},
      {"id":3,"parentId":2,"text":"Bulbasaur","bounds":[0,400,540,450],"actions":[]},
      {"id":4,"parentId":1,"testTag":"Pokemon","bounds":[540,100,1080,500],"actions":["OnClick"]},
      {"id":5,"parentId":4,"text":"Ivysaur","bounds":[540,400,1080,450],"actions":[]},
      {"id":6,"parentId":1,"contentDescription":"Settings","bounds":[900,0,1000,80],"actions":["OnClick"]},
      {"id":7,"parentId":1,"bounds":[0,600,200,700],"actions":["OnClick"]}
    ],"available":true}
    """.trimIndent(),
  )

  @Test
  fun stableSelectorsAvoidIdsAndAmbiguousTags() {
    // The tag is shared by every card, so the card is named by the label inside it.
    assertEquals("text=Bulbasaur", Journeys.stableSelector(tree, tree.node(2)!!))
    assertEquals("desc=Settings", Journeys.stableSelector(tree, tree.node(6)!!))
    // Nothing names node 7: its centre is the last resort.
    assertEquals("@100,650", Journeys.stableSelector(tree, tree.node(7)!!))
  }

  @Test
  fun aTrailBelongsToOneAppSession() {
    val j = Journeys(Workspace(tmp.newFolder("p")))
    j.record("s1", "com.example", Step.of("tap", positionals = listOf("text=Bulbasaur")))
    j.record("s1", "com.example", Step.of("type", positionals = listOf("tag=search", "pika chu")))
    assertEquals(2, j.trail("s1").size)
    // A restarted app opens on its first screen: its trail starts over.
    j.record("s2", "com.example", Step.of("press", positionals = listOf("home")))
    assertEquals(listOf("ui press -- home"), j.trail("s2").map { it.toString() })
    assertTrue(j.trail("s1").isEmpty())
    // Detours stay: whether a `back` undid the tap before it cannot be told from the trail.
    j.record("s2", "com.example", Step.of("tap", positionals = listOf("text=Ivysaur")))
    j.record("s2", "com.example", Step.of("press", positionals = listOf("back")))
    assertEquals(3, j.trail("s2").size)
  }

  @Test
  fun journeysRoundTripAndRefuseOddNames() {
    val j = Journeys(Workspace(tmp.newFolder("p2")))
    val steps = listOf(Step.of("tap", positionals = listOf("text=Bulbasaur")), Step.of("scroll-to", listOf("--up"), listOf("text=Pikachu")))
    j.save("details", steps)
    assertEquals(steps, j.load("details"))
    assertEquals(listOf("details"), j.names())
    assertNull(j.load("missing"))
    try {
      j.save("../escape", steps)
      throw AssertionError("expected a refusal")
    } catch (_: IllegalArgumentException) {
    }
  }

  @Test
  fun aStepWaitsForTheNodeItActsOnButNeverForAScrollTarget() {
    assertEquals("text=Bulbasaur", Step.of("tap", positionals = listOf("text=Bulbasaur")).waitFor)
    assertEquals("tag=search", Step.of("type", positionals = listOf("tag=search", "-5")).waitFor)
    assertNull(Step.of("tap", positionals = listOf("@10,20")).waitFor)
    assertNull(Step.of("press", positionals = listOf("back")).waitFor)
    assertNull(Step.of("scroll", listOf("--down", "--distance", "900")).waitFor)
    // Off screen until the step itself scrolls to it.
    assertNull(Step.of("scroll-to", positionals = listOf("text=Charizard")).waitFor)
  }

  @Test
  fun aRecordedTextStartingWithADashReplaysAsText() {
    // The step's `--` keeps `-5` positional; options go before it (InProcess puts its own first).
    val step = Step.of("type", positionals = listOf("tag=amount", "-5"))
    val args = Args.parse(listOf("--json", "--project", "/p") + step.argv)
    assertEquals(listOf("ui", "type", "tag=amount", "-5"), args.positionals)
  }

  @Test
  fun staleLegsFollowTheIdeRules() {
    fun leg(outcome: String, accepted: Int = 1, reached: Boolean? = null, declined: Int = 0, caveat: String? = null) =
      ReceiptLeg("ios", outcome, ":shared", ":shared:x", 1, accepted, declined, reached, caveat, "", emptyMap(), null)
    assertTrue(ReloadVerdict.isStale(leg("INSTANT", accepted = 0)))
    assertFalse(ReloadVerdict.isStale(leg("INSTANT", accepted = 2)))
    assertTrue(ReloadVerdict.isStale(leg("UNCONSUMED")))
    assertFalse(ReloadVerdict.isStale(leg("NO_CLASSES", reached = false)))
    val g = GradleRun(listOf("g"), 0, false, emptyList(), 0, 1, emptyMap())
    fun verdict(vararg legs: ReceiptLeg) = ReloadVerdict.of(Receipt(1, "i", 0, 0, 1, legs.toList()), g)
    assertEquals(ReloadOutcome.NOTHING_APPLIED, verdict(leg("INSTANT", accepted = 0)).outcome)
    assertEquals(ReloadOutcome.PARTIAL, verdict(leg("APPLIED"), leg("UNCONSUMED")).outcome)
    assertEquals(ReloadOutcome.PARTIAL, verdict(leg("APPLIED", declined = 2)).outcome)
    val caveated = verdict(leg("INSTANT", caveat = "the device could not confirm the render"))
    assertEquals(ReloadOutcome.APPLIED, caveated.outcome)
    assertTrue(caveated.message, caveated.message.contains("could not confirm"))
  }

  @Test
  fun onlyPluginsFrom230ServeTheCli() {
    val s = Session(Out.create(Args.parse(emptyList()), PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream())), Args.parse(emptyList()), tmp.root)
    assertNotNull(s.pluginProblem("2.2.0"))
    assertNotNull(s.pluginProblem("1.2.0"))
    assertNotNull(s.pluginProblem("0.2.0-SNAPSHOT"))
    assertNull(s.pluginProblem("2.3.0"))
    assertNull(s.pluginProblem("2.4.0-SNAPSHOT"))
    assertNull(s.pluginProblem("3.0.0"))
    assertNull(s.pluginProblem(null))
  }

  @Test
  fun aDeleteOrMoveChangesTheModulesFileList() {
    val root = tmp.newFolder("proj").canonicalFile
    val app = File(root, "app").apply { mkdirs() }
    val model = ProjectModel(
      root,
      null,
      null,
      null,
      listOf(ModuleInfo(":app", app, listOf("com.android.application", HOTSWAN_PLUGIN_ID), listOf("hotReloadDebug"), "com.example", "2.3.0")),
      0,
    )
    val a = File(app, "src/main/kotlin/A.kt").apply {
      parentFile.mkdirs()
      writeText("x")
      setLastModified(1_000)
    }
    val before = Changes.signatures(model)
    a.renameTo(File(app, "src/main/kotlin/B.kt"))
    val after = Changes.signatures(model)
    assertTrue(before != after)
    val set = Changes.detect(model, root, emptyList(), null, sinceMs = 5_000, gitDirty = { null }, previousTree = before, currentTree = after)
    assertEquals(listOf(":app"), set.modules.map { it.path })
    assertTrue(set.note!!.contains("added, removed or moved"))
    assertEquals(before, Changes.decodeSignatures(Changes.encodeSignatures(before)))
  }

  @Test
  fun mcpMessagesAreUtf8WhateverTheConsoleEncodingIs() {
    val out = ByteArrayOutputStream()
    val input = """{"jsonrpc":"2.0","id":1,"method":"Straße"}""" + "\n"
    McpCommand(tmp.root, PrintStream(out, true, "windows-1252")).run(BufferedReader(StringReader(input)))
    val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
    assertTrue(text, text.contains("Straße"))
    assertTrue(text, text.contains("-32601"))
  }

  @Test
  fun mcpAnswersTheHandshakeAndListsTools() {
    val out = ByteArrayOutputStream()
    val input = listOf(
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""",
      """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
      """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
      """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"hotswan_ui_tap","arguments":{}}}""",
      """{"jsonrpc":"2.0","id":4,"method":"nope"}""",
      """not json""",
    ).joinToString("\n")
    McpCommand(tmp.root, PrintStream(out, true)).run(BufferedReader(StringReader(input)))
    val replies = out.toString().trim().lines().map { Json.parseToJsonElement(it).jsonObject }
    assertEquals(5, replies.size)
    // Tool calls answer from a worker, so replies are matched by id, not by order.
    fun byId(id: String) = replies.single { it["id"].toString() == id }
    val init = byId("1")["result"]!!.jsonObject
    assertEquals("2025-03-26", init["protocolVersion"]!!.jsonPrimitive.content)
    val tools = byId("2")["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    assertTrue(tools.containsAll(listOf("hotswan_reload", "hotswan_screenshot", "hotswan_ui_tree", "hotswan_ui_tap", "hotswan_journey")))
    // A missing required argument is a JSON-RPC error, not a crash.
    assertEquals("-32602", (byId("3")["error"] as JsonObject)["code"]!!.jsonPrimitive.content)
    assertEquals("-32601", (byId("4")["error"] as JsonObject)["code"]!!.jsonPrimitive.content)
    assertEquals("-32700", (byId("null")["error"] as JsonObject)["code"]!!.jsonPrimitive.content)
  }

  @Test
  fun mcpToolCallsRunTheCliAndReportFailuresAsToolErrors() {
    val out = ByteArrayOutputStream()
    val input = """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"hotswan_reload","arguments":{"verify":false}}}"""
    // No Gradle project in the temp folder: the call itself succeeds, and the tool result says what is missing.
    McpCommand(tmp.root, PrintStream(out, true)).run(BufferedReader(StringReader(input)))
    val result = Json.parseToJsonElement(out.toString().trim()).jsonObject["result"]!!.jsonObject
    assertEquals("true", result["isError"]!!.jsonPrimitive.content)
    val text = (result["content"] as JsonArray).first().jsonObject["text"]!!.jsonPrimitive.content
    assertTrue(text, text.contains("\"ok\":false"))
  }

  @Test
  fun agentInitCanRegisterTheMcpServerBesideOthers() {
    val root = tmp.newFolder("proj2")
    File(root, "settings.gradle.kts").writeText("")
    File(root, ".mcp.json").writeText("""{"mcpServers":{"other":{"command":"x"}}}""")
    val code = Cli(PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream()), root).run(listOf("agent", "init", "--mcp", "--no-skill"))
    assertEquals(0, code)
    val servers = Json.parseToJsonElement(File(root, ".mcp.json").readText()).jsonObject["mcpServers"]!!.jsonObject
    assertEquals(setOf("other", "hotswan-cli"), servers.keys)
    assertEquals("mcp", servers["hotswan-cli"]!!.jsonObject["args"]!!.jsonArray.single().jsonPrimitive.content)
    // A file that does not parse is refused, never overwritten.
    File(root, ".mcp.json").writeText("{ not json")
    val refused = Cli(PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream()), root).run(listOf("agent", "init", "--mcp", "--no-skill"))
    assertEquals(ExitCode.FAILED, refused)
    assertEquals("{ not json", File(root, ".mcp.json").readText())
  }

  @Test
  fun appIsAcceptedByEveryCommandSoMcpCanForwardIt() {
    // `hotswan mcp --app X` passes --app to every tool; a command that rejected it would break that tool.
    for (command in listOf("screenshot", "devices", "doctor", "status", "logs", "journey", "watch", "report", "version")) {
      Args.parse(listOf("--app", "com.example")).requireKnown(command, emptySet())
    }
  }

  @Test
  fun aBadRequestNeverEndsTheMcpSession() {
    val out = ByteArrayOutputStream()
    val input = listOf(
      """{"jsonrpc":"2.0","id":1,"method":{"not":"a string"}}""",
      """{"jsonrpc":"2.0","id":2,"method":"ping"}""",
    ).joinToString("\n")
    McpCommand(tmp.root, PrintStream(out, true)).run(BufferedReader(StringReader(input)))
    val replies = out.toString().trim().lines().map { Json.parseToJsonElement(it).jsonObject }
    assertTrue(replies.any { it["id"].toString() == "2" && it["result"] != null })
  }
}
