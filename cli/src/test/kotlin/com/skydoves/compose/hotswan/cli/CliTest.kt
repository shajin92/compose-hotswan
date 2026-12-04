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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class CliTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private class Result(val code: Int, val out: String, val err: String)

  private fun cli(cwd: File, vararg args: String): Result {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val code = Cli(PrintStream(out, true), PrintStream(err, true), cwd).run(args.toList())
    return Result(code, out.toString(), err.toString())
  }

  @Test
  fun helpAndUnknownCommands() {
    val dir = tmp.root
    val help = cli(dir, "help")
    assertEquals(0, help.code)
    assertTrue(help.out.contains("hotswan reload") || help.out.contains("reload [files"))
    assertEquals(0, cli(dir, "reload", "--help").code)
    assertEquals(ExitCode.USAGE, cli(dir, "frobnicate").code)
    assertEquals(ExitCode.USAGE, cli(dir, "reload", "--no-verfy").code)
  }

  @Test
  fun aRedirectedStdoutIsNoTerminal() {
    // `System.console()` is null for a pipe or a file up to JDK 21; the human-readable stream is then UTF-8.
    assertTrue(!isTerminal(null))
  }

  @Test
  fun jsonIsUtf8WhateverTheConsoleEncodingIs() {
    // Windows hands a piped `System.out` the native code page (cp1252 here); `ß` would arrive as the byte 0xDF.
    val out = ByteArrayOutputStream()
    Cli(PrintStream(out, true, "windows-1252"), PrintStream(ByteArrayOutputStream(), true), tmp.root).run(listOf("Straße", "--json"))
    val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
    assertTrue(text, text.contains("Straße"))
    Json.parseToJsonElement(text)
  }

  @Test
  fun jsonFailuresAreOneObjectOnStdoutWithTheExitCode() {
    val r = cli(tmp.root, "reload", "--json")
    assertEquals(ExitCode.NOT_READY, r.code)
    val doc = Json.parseToJsonElement(r.out).jsonObject
    assertEquals("false", doc["ok"]!!.jsonPrimitive.content)
    assertEquals(ExitCode.NOT_READY.toString(), doc["exitCode"]!!.jsonPrimitive.content)
    assertTrue(doc["remedy"]!!.jsonPrimitive.content.contains("--project"))
  }

  @Test
  fun everyJsonAnswerIsExactlyOneObjectWithTheEnvelope() {
    for (args in listOf(arrayOf("reload", "--json"), arrayOf("--timeout", "--json"), arrayOf("help", "--json"), arrayOf("nope", "--json"), arrayOf("--version", "--json"))) {
      val r = cli(tmp.root, *args)
      val lines = r.out.trim().lines()
      assertEquals(args.joinToString(" ") + ": " + r.out, 1, lines.size)
      val doc = Json.parseToJsonElement(lines.single()).jsonObject
      for (key in listOf("schema", "command", "ok", "exitCode")) assertTrue("$key missing in ${r.out}", key in doc)
      assertEquals(r.code.toString(), doc["exitCode"]!!.jsonPrimitive.content)
    }
  }

  @Test
  fun versionFlagPrintsTheVersion() {
    val r = cli(tmp.root, "--version")
    assertEquals(0, r.code)
    assertTrue(r.out, r.out.startsWith("hotswan "))
  }

  @Test
  fun agentInitWritesTheSkillAndReplacesItsAgentsSectionInPlace() {
    val root = tmp.newFolder("proj")
    File(root, "settings.gradle.kts").writeText("")
    File(root, "AGENTS.md").writeText("# Rules\n\nkeep me\n")
    assertEquals(0, cli(root, "agent", "init", "--agents-md").code)
    assertEquals(0, cli(root, "agent", "init", "--agents-md").code)
    val skill = File(root, ".claude/skills/hotswan/SKILL.md").readText()
    assertTrue(skill.startsWith("---\nname: hotswan\n"))
    val setup = File(root, ".claude/skills/hotswan-setup/SKILL.md").readText()
    assertTrue(setup.startsWith("---\nname: hotswan-setup\n"))
    val agents = File(root, "AGENTS.md").readText()
    assertTrue(agents.startsWith("# Rules\n\nkeep me\n"))
    assertEquals(1, Regex(Regex.escape(AgentCommand.BEGIN)).findAll(agents).count())
    assertTrue(agents.contains("hotswan reload"))
    assertTrue("the setup steps come first", agents.indexOf("hotswan setup") < agents.indexOf("## The loop"))
  }

  @Test
  fun reportNeedsARun() {
    val root = tmp.newFolder("proj2")
    File(root, "settings.gradle.kts").writeText("")
    assertEquals(ExitCode.NOT_FOUND, cli(root, "report").code)
  }
}
