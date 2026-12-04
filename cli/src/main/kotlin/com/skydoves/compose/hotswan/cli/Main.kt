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

import java.io.Console
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

public fun main(args: Array<String>) {
  System.setProperty("java.awt.headless", "true")
  val stdout = if (isTerminal(System.console())) System.out else PrintStream(FileOutputStream(FileDescriptor.out), true, "UTF-8")
  val code = Cli(stdout, System.err, File(System.getProperty("user.dir"))).run(args.toList())
  stdout.flush()
  System.out.flush()
  System.err.flush()
  exitProcess(code)
}

/**
 * Whether stdout is a terminal. On one, human-readable output keeps the console's encoding (a cp850 console needs it);
 * piped or redirected, which is how an agent or a script reads `ui tree`, `logs` or `report`, it is UTF-8 like
 * `--json` (#40). JDK 22 returns a [Console] for a redirected stdout too, and says so in `isTerminal()`.
 */
internal fun isTerminal(console: Console?): Boolean =
  console != null && runCatching { console.javaClass.getMethod("isTerminal").invoke(console) as Boolean }.getOrDefault(true)
