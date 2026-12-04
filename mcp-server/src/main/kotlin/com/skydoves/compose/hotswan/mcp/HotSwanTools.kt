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
package com.skydoves.compose.hotswan.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

object HotSwanTools {

  private val emptySchema = ToolSchema()
  private val emptyArgs = buildJsonObject {}

  fun register(server: Server, client: BridgeClient) {
    server.addTool(
      Tool(
        name = "hotswan_get_status",
        inputSchema = emptySchema,
        description = "Get the IDE plugin's current HotSwan state. Call this first to see what the plugin thinks is going on. Returns {state,emulatorRunning,appInstalled,hotswanActive,connected,snapshotCapturing,deviceSerials,connectedDevices,totalDevices,appPackageName,buildVariant,appModulePath}. Read four of those fields with care, because they do NOT mean what their names suggest: `connected` is ALWAYS false and `connectedDevices`/`totalDevices` are ALWAYS 0 (HotSwan holds no persistent device bridge — they are not a liveness signal, so never conclude from them that nothing is running); `appInstalled` only means an application id is known (set in settings, or read from the built APK), NOT that an APK is installed anywhere, and when the id is unknown `appPackageNameUnknown` says how to set it; and `emulatorRunning` is a bare `adb devices` check, so it is true whenever ANY Android device is attached, including during a Desktop-only or iOS-only session. The fields that are real: `state`/`hotswanActive` (the watcher), `snapshotCapturing`, `deviceSerials` (what you selected), and the three settings echoes. For what is actually attached, call hotswan_list_devices.",
      ),
    ) { _ ->
      handleGetStatus(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_start",
        inputSchema = emptySchema,
        description = "Start the HotSwan watcher: the plugin begins watching for file changes and enables hot reload. The gate it actually applies is that at least one adb device is attached (not that your app is installed or running). READ THE `state` FIELD, NOT `status`: the reply says status:\"started\" unconditionally — a start refused because no device was connected still answers \"started\" — and only `state` reveals the truth (WATCHING = the watcher is up, IDLE = it refused and the reason went to the IDE log). Call hotswan_start_snapshot separately to enable snapshot capturing.",
      ),
    ) { _ ->
      handleStart(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_start_snapshot",
        inputSchema = emptySchema,
        description = "Start snapshot capturing: screenshots are saved to the project's snapshot directory after each hot reload, and the play button in the IDE Snapshot tab changes to stop. ANDROID ONLY — every capture path resolves an adb device first, so on a Desktop-only or iOS-only session this replies snapshotCapturing:true and then captures nothing, ever, with no further warning. Two side effects worth knowing: it PERSISTS the snapshot directory into the project's settings (hotswan_stop_snapshot does not undo that), and while capturing is on, every human save in the IDE also pays for a blocking device screenshot.",
      ),
    ) { _ ->
      handleStartSnapshot(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_stop_snapshot",
        inputSchema = emptySchema,
        description = "Stop snapshot capturing: no more screenshots are saved after hot reloads. This clears the in-memory capturing flag only — the snapshot directory hotswan_start_snapshot wrote into the project's settings stays there. Already-captured snapshots are not deleted.",
      ),
    ) { _ ->
      handleStopSnapshot(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_take_screenshot",
        inputSchema = emptySchema,
        description = "Capture a screenshot of the selected target: an Android device via adb, or — when the selection is a booted iOS simulator (iossim:<UDID>) — host-side via xcrun simctl io screenshot. Returns the screenshot file path and snapshot ID (iOS replies add target:\"ios(<8>)\"). View the screenshot in the IDE Snapshot tab. NOT AVAILABLE ON COMPOSE DESKTOP: there is no desktop capture path at all, and a Desktop-only selection is refused by name (\"No adb device for this session\"). Two targeting caveats: with several Android devices selected it shoots the FIRST one and the reply does not say which; with NOTHING selected it shoots adb's default device. The snapshot this creates has no \"before\" image, so it cannot be diffed by hotswan_screen_delta.",
      ),
    ) { _ ->
      handleTakeScreenshot(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_dispatch_stats",
        inputSchema = emptySchema,
        description = "Get the live dispatch-counter / recompose-pressure telemetry: total interpreter dispatches, number of tracked user classes, current dispatch rate (Hz), and the top-N hottest-dispatching classes. Use after a reload to detect a recompose-storm regression (a class dispatching at a very high rate). Returns {available,total,tracked,rateHz,receivedAtMs,topN:[{class,count}]}; available=false until the app has connected and the first ~2s poll lands. When an iOS simulator (iossim:<UDID>) is selected the reply also carries ios:[{target,available,stats|reason}] — the KN runtime has no per-dispatch counter, so its stats payload reports honest zeros for total/tracked/topN plus the iOS-real counters (reloadGeneration, installedStreams, installedKeys, installedTopN, containedCount).",
      ),
    ) { _ ->
      handleGetDispatchStats(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_list_snapshots",
        inputSchema = emptySchema,
        description = "List the snapshots the plugin has recorded, and — the point of the tool — which of their ids hotswan_screen_delta will actually accept. It is the only way to discover a snapshotId other than the one hotswan_reload returns for its own call, so without it a delta on any earlier reload is unreachable. The reply is split into DIFFABLE ids (a before AND an after image were both captured, which is exactly hotswan_screen_delta's precondition) and ids that are NOT diffable, each with the reason the plugin recorded — for example a standalone hotswan_take_screenshot, which has no \"before\" and never will. A diffable entry also names the anchor that timed its after-image, and you should read it before trusting a delta: under render-confirm-settled the device reported its composition went quiescent, so visiblyChanged:false is a real finding, while under reload-returned the shot was timed only by \"the reload call returned, plus the capture delay\" and a false there proves nothing. A \"before\" image is captured through adb only, so on a Desktop-only or iOS-simulator session NO snapshot is ever diffable (an iOS standalone screenshot is still listed). Ids are handed out in increasing order, so the highest id is the most recently recorded.",
      ),
    ) { _ ->
      handleListSnapshots(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_screen_delta",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "snapshotId",
              buildJsonObject {
                put("type", "integer")
                put("description", "The snapshot id whose before/after screenshots to diff. Two sources give an id this call can actually use: the snapshotId hotswan_reload returns for its own reload, and hotswan_list_snapshots, which says outright which recorded ids are diffable. An id from hotswan_take_screenshot is NOT one of them — a standalone screenshot has no \"before\" and never will, so it is refused by name.")
              },
            )
          },
          required = listOf("snapshotId"),
        ),
        description = "Compute the pixel delta between a snapshot's BEFORE (pre-reload) and AFTER (post-reload) screenshots, to verify whether your edit visibly changed the screen and by how much. Returns {changedPercent,changedPixels,totalPixels,maxChannelDelta,visiblyChanged}. visiblyChanged=false right after an 'applied' reload is a red flag the edit did not reflect in place (e.g. a measure-policy literal ceiling).",
      ),
    ) { request ->
      handleScreenDelta(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_reload_health",
        inputSchema = emptySchema,
        description = "Check whether the LAST reload silently degraded — i.e. Compose caught a live-edit recompose exception (a ClassCastException / ArrayIndexOutOfBounds) and left a subtree stale/frozen WITHOUT a crash (a structural live-edit ceiling). Call this ~2-3s AFTER an 'applied' hotswan_reload (the failing recompose runs after the reload returns). Returns {available,caughtCount,degraded,firstClass,recoverable,reloadAttributable}, plus reason when unavailable, plus a per-target legs[] array only when the session has MORE THAN ONE target (a single-target session has no legs key — its absence does not mean one leg). degraded=true means your edit applied but a subtree did NOT render correctly — recommend the user navigate away/back or apply the change as one shot. Works on all three legs, but caughtCount does not mean the same thing on each: on Android and Compose Desktop it counts Compose recompose exceptions the runtime caught, while on an iOS simulator it counts crash-backstop containments, so do not compare the numbers across legs.",
      ),
    ) { _ ->
      handleGetReloadHealth(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_reload",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "filePaths",
              buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("description", "List of absolute file paths that were modified. These files should already be written using your file editing tools before calling this.")
              },
            )
          },
          required = listOf("filePaths"),
        ),
        description = "Trigger hot reload for the specified files. Write/edit files first using your own tools, then call this to reload. Call hotswan_take_screenshot separately to capture the result. Answers one of THREE outcomes, not two: SUCCESS (health=applied/applied_fast), FAILED (health=failed/nothing_applied/restart_required, or partial_reinstall where only part of the edit is live), and NOT MEASURED (health=unknown) — meaning HotSwan recorded no outcome for this request, so whether the edit applied is UNKNOWN. Never treat NOT MEASURED as a failure of the edit: re-check with hotswan_get_reload_health or save again. Reloads reach every selected leg (Android + Compose Desktop + one or more iOS simulators) in one Gradle invocation, but only ONE Android device — a multi-Android selection is not pushed to in parallel.",
      ),
    ) { request ->
      handleReload(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_revert_change",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "filePaths",
              buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("description", "Absolute paths to revert to git HEAD. They must live inside the project directory the IDE published; a path outside it is refused by name rather than reverted somewhere else.")
              },
            )
          },
          required = listOf("filePaths"),
        ),
        description = "Revert files to their git HEAD state with `git checkout HEAD -- <path>`, run inside the project directory, then trigger hot reload for whatever was actually reverted. Use this to undo changes that didn't work out. Each path gets its own verdict: the reply names every file that could NOT be reverted and quotes git's own message, and a file that git refused is never counted as reverted. If nothing could be reverted, no reload is triggered. The whole call is refused by name — before touching anything — when this MCP server cannot identify the project directory (no .hotswan/bridge.json under it) or when that directory is not inside a git repository.",
      ),
    ) { request ->
      handleRevertChange(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_build_and_install",
        inputSchema = emptySchema,
        description = "Run a full Gradle build, install the APK on the device, and auto-start the HotSwan watcher. Use this when the app is not installed or when a full rebuild is needed. The task is HARDCODED to `<appModule>:assembleDebug` — the configured buildVariant is used only to locate the APK afterwards, not to build it, so a non-debug variant setting will not find its APK. ANDROID ONLY: on a Desktop-only or iOS-only session it runs the entire Gradle build FIRST and only then refuses with \"No adb device for this session\", so the refusal costs you a full build.",
      ),
    ) { _ ->
      handleBuildAndInstall(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_logs",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "count",
              buildJsonObject {
                put("type", "integer")
                put("description", "Number of recent entries to return (default 50). The buffer itself holds at most 500, so a larger count simply returns everything it has.")
              },
            )
          },
        ),
        description = "Read HOTSWAN'S OWN IDE-SIDE LOG — not your application's log. Returns the newest `count` entries of the plugin's in-memory ring buffer as [{timestamp,message,isError,isWarning,isSuccess}]; the ring holds 500 entries and is empty again after an IDE restart. WHAT IS IN IT: HotSwan's compile/reload lifecycle lines, the Gradle lines it echoes (`hotReload:` / `hotswan-ios:` markers, and your `e:` compiler errors when a build fails), adb command results, the bridge's own echoes of agent actions, and — on an iOS simulator only — device log lines whose text contains HOTSWAN, prefixed `[sim] `. WHAT IS NOT IN IT: adb logcat, in any form. This NEVER contains your app's stack traces or any line your app logged — call hotswan_get_device_logs for those. On Compose Desktop neither tool reaches the app's output, so read the console you launched it from. The one app-side fact that does surface here is the exception CLASS NAME on a reload marker when the composition threw while re-composing your edit (\"not-rendered\" / \"NOT on screen\") — the stack behind it is only in logcat. Useful for debugging why a reload FAILED; not for debugging what your app did afterwards.",
      ),
    ) { request ->
      handleGetLogs(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_device_logs",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "target",
              buildJsonObject {
                put("type", "string")
                put("description", "Which leg to read: \"all\" (default), \"android\", \"ios\" or \"desktop\". On \"all\", legs this session's device selection does not include are reported under `skipped` rather than dropped.")
              },
            )
            put(
              "count",
              buildJsonObject {
                put("type", "integer")
                put("description", "Maximum lines PER LEG (default 200, clamped 1-1000). It bounds the Android read directly. It does NOT bound the iOS leg, whose volume is set by a time window instead, so a large iOS result is capped afterwards and reports `truncated`.")
              },
            )
            put(
              "filter",
              buildJsonObject {
                put("type", "string")
                put("description", "Case-insensitive substring; only matching lines are returned. Applied BEFORE the cap, so `matched` tells you how many lines existed and `lineCount` how many survived it. Pass your package name, an exception class, or a tag.")
              },
            )
          },
        ),
        description = "Read THE DEVICE'S OWN LOG — your application's output, which hotswan_get_logs has never carried. This is where a stack trace lives. Use it when the app crashed, went blank, or misbehaved AFTER a reload landed; use hotswan_get_logs when the reload itself failed. Answers one entry per leg, each naming the exact command it ran (`source`) and how the read was scoped, with lines oldest first. ANDROID: `adb logcat` narrowed to the app's pid when one can be resolved; if the process is gone — which is exactly the case after a crash — it falls back to a device-wide read and says so in `note`, rather than refusing. IOS SIMULATOR: `simctl log show` over a time window, so `count` does not bound it; the window does. COMPOSE DESKTOP: always refused by name. HotSwan does not launch your desktop app, so it has no handle on its stdout — read the console you started it from. ⚠ A leg with available:true and zero lines means THE READ SUCCEEDED AND NOTHING MATCHED. It is not evidence that the app is healthy, and it is not the same as a refusal. Check `matched` and `truncated` before concluding anything from a short result, and check `skipped` for legs this session's device selection excluded entirely.",
      ),
    ) { request ->
      handleGetDeviceLogs(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_list_devices",
        inputSchema = emptySchema,
        description = "List selectable targets: connected Android devices/emulators via ADB, plus booted iOS simulators (serial iossim:<UDID>, macOS host only). Returns serials, models and display names; pass any serial to hotswan_select_devices. IT DOES NOT LIST THE COMPOSE DESKTOP TARGET. The desktop pseudo-serial is the literal string \"desktop\" and it is only ever offered in the IDE tool window (and only while a desktop app is reachable on port 8621) — if you want the Desktop leg you must pass \"desktop\" to hotswan_select_devices yourself, and an empty list here does not mean a desktop app is absent.",
      ),
    ) { _ ->
      handleListDevices(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_select_devices",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "serials",
              buildJsonObject {
                put("type", "array")
                put("description", "Device serials to broadcast hot reload to. Use serials from hotswan_list_devices, plus the literal \"desktop\" for the Compose Desktop app (hotswan_list_devices never returns it). Serials are NOT validated: a typo is accepted silently and becomes a target that answers nothing.")
                put("items", buildJsonObject { put("type", "string") })
              },
            )
          },
          required = listOf("serials"),
        ),
        description = "Select which targets to broadcast hot reload to; the selection persists in project settings. One reload reaches every selected LEG at once — Android, the Compose Desktop app (literal serial \"desktop\"), and one or more booted iOS simulators (iossim:<UDID>) — but NOT two Android devices: the push resolves a single Android endpoint, so selecting several does not verify your edit on all of them. Every observation tool (screenshot, semantics, input) also acts on just one target and does not say which. Pass an empty array to auto-detect all connected Android devices.",
      ),
    ) { request ->
      handleSelectDevices(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_connected_devices",
        inputSchema = emptySchema,
        description = "DO NOT USE THIS AS A LIVENESS CHECK — it cannot answer one. It reports {totalDevices,connectedDevices,devices,selectedSerials}, and the first three are CONSTANT: totalDevices:0, connectedDevices:0, devices:[], on every platform, however many devices are attached and running. HotSwan keeps no persistent device bridge for them to describe. Only `selectedSerials` (an echo of your own selection) is real. For what is attached call hotswan_list_devices; for whether the app is answering, call hotswan_get_dispatch_stats or hotswan_get_reload_health, which reach the running app.",
      ),
    ) { _ ->
      handleGetConnectedDevices(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_select_variant",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "snapshotId",
              buildJsonObject {
                put("type", "integer")
                put("description", "ID of the selected snapshot to keep")
              },
            )
            put(
              "reason",
              buildJsonObject {
                put("type", "string")
                put("description", "Reason for selecting this variant")
              },
            )
          },
          required = listOf("snapshotId", "reason"),
        ),
        description = "Record a UI variant choice by snapshot ID, after exploring variants with repeated hotswan_reload + hotswan_take_screenshot rounds. ⚠ DESTRUCTIVE AND UNSCOPED: it does not delete only the variants you were comparing — it deletes EVERY other snapshot on disk (image, before-image and metadata), including snapshots from unrelated earlier work in this project. The decision-history entry keeps each rejected snapshot's id and its diff map, but a snapshot created through MCP carries an EMPTY diff map, so for MCP-driven rounds nothing survives that identifies what was rejected. Returns {round,selectedId,rejectedCount}.",
      ),
    ) { request ->
      handleSelectVariant(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_decision_history",
        inputSchema = emptySchema,
        description = "Get the decision-history chain written by hotswan_select_variant — the newest 50 rounds. Each entry carries {round,timestamp,selectedSnapshotId,selectedScreenshotFile,reason,rejectedCount,selectedDiffs,rejected:[{snapshotId,diffs}]}. What \"what was rejected\" amounts to in practice: only ids and diff maps — the rejected screenshots were deleted when the variant was selected, and diffs are empty for snapshots created through MCP, so a rejected entry from an MCP-driven round is an id and nothing else.",
      ),
    ) { _ ->
      handleGetDecisionHistory(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_clear_decisions",
        inputSchema = emptySchema,
        description = "Clear all decision history. Use when starting a completely new topic or when the previous decision context is no longer relevant.",
      ),
    ) { _ ->
      handleClearDecisions(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_hierarchy",
        inputSchema = emptySchema,
        description = "Get the current Compose composition tree from the running app: {compositionCount,totalGroups,timestamp,nodes} where each node is exactly {groupIndex,key,parentIndex,size,sourceInfo,name}. That is the whole payload — there is NO recompose/changed flag on any node. The device cannot supply one (a group that re-composed to the same shape is byte-identical in the slot table to one that was skipped), so do not look for it and do not infer it from repeated calls; the IDE's own panel derives a weaker \"changed shape\" verdict that this endpoint does not carry. `timestamp` is when the IDE parsed the reply, not when the device sampled it. This is slot-table structure for debugging a reload — for something an agent can click, use hotswan_get_semantic_tree instead. ANDROID ONLY in practice. An iOS-only session refuses by name. A Compose Desktop session is the dangerous case: the desktop runtime has no inspector, so instead of refusing it answers a well-formed {compositionCount:0,totalGroups:0,nodes:[]} that is indistinguishable from a real app with no compositions — on Desktop, treat 0/0/[] as \"cannot see\", never as \"nothing is composed\". Failures answer {available:false, reason}.",
      ),
    ) { _ ->
      handleGetHierarchy(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_get_semantic_tree",
        inputSchema = emptySchema,
        description = "Get the Compose semantics tree of the running app: every on-screen UI element with its stable nodeId, text/contentDescription/testTag/role, screen-pixel bounds [left,top,right,bottom], and available actions (OnClick, OnLongClick, ScrollBy, SetText, ScrollToIndex, ...). Call this after a hot reload or screenshot to decide what to interact with, then pass a node's id to hotswan_click / hotswan_long_click / hotswan_scroll / hotswan_type_text to drive the app. Pairs with hotswan_take_screenshot. ANDROID ONLY today: the app must be running on a selected adb device and built with the HotSwan Gradle plugin. On an iOS simulator this call DOES NOT WORK YET — the runtime has the transport but nothing registers a semantics provider, so it always answers available=false with reason \"this app's HotSwan runtime is not exposing a semantics tree — take a screenshot instead\"; use hotswan_take_screenshot (host-side, and it does work on iOS). On Compose Desktop there is no semantics leg at all and the call is refused by name. Every failure answers {available:false, reason} naming the cause — read the reason rather than retrying.",
      ),
    ) { _ ->
      handleGetSemanticTree(client)
    }

    server.addTool(
      Tool(
        name = "hotswan_click",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "nodeId",
              buildJsonObject {
                put("type", "integer")
                put("description", "Semantics node id from hotswan_get_semantic_tree. The plugin re-resolves the node's current screen bounds and taps its center. Preferred over raw coordinates.")
              },
            )
            put(
              "x",
              buildJsonObject {
                put("type", "integer")
                put("description", "Raw screen x in pixels (use instead of nodeId).")
              },
            )
            put(
              "y",
              buildJsonObject {
                put("type", "integer")
                put("description", "Raw screen y in pixels (use instead of nodeId).")
              },
            )
          },
        ),
        description = "Tap a UI element on the target. Pass a nodeId from hotswan_get_semantic_tree (recommended), or raw x,y screen pixels. ANDROID ONLY today: a nodeId taps through the in-app OnClick semantics action, and if that action does not apply the plugin re-reads the tree, resolves the node's bounds and taps its centre through adb; raw x,y always taps through adb. There is NO working input path on an iOS simulator — the in-app action needs a semantics provider no iOS runtime registers yet, and the host has no gesture injection (simctl has none, and CGEventPostToPid does not reach the simulated app), so an iOS call always answers {success:false, reason}. There is no input path on Compose Desktop either: a nodeId is refused by name and raw x,y answers \"No adb device for this session\". Take a screenshot afterward to confirm the result.",
      ),
    ) { request ->
      handleClick(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_long_click",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "nodeId",
              buildJsonObject {
                put("type", "integer")
                put("description", "Semantics node id from hotswan_get_semantic_tree.")
              },
            )
            put(
              "x",
              buildJsonObject {
                put("type", "integer")
                put("description", "Raw screen x in pixels (use instead of nodeId).")
              },
            )
            put(
              "y",
              buildJsonObject {
                put("type", "integer")
                put("description", "Raw screen y in pixels (use instead of nodeId).")
              },
            )
          },
        ),
        description = "Long-press a UI element (context menus, drag handles, selection). Pass a nodeId from hotswan_get_semantic_tree, or raw x,y screen pixels. ANDROID ONLY today — see hotswan_click for why an iOS simulator has no input path at all and always answers {success:false, reason}.",
      ),
    ) { request ->
      handleLongClick(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_type_text",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "text",
              buildJsonObject {
                put("type", "string")
                put("description", "Text to type into the focused field.")
              },
            )
            put(
              "nodeId",
              buildJsonObject {
                put("type", "integer")
                put("description", "Optional: a text-field node id from hotswan_get_semantic_tree to focus (tap) before typing.")
              },
            )
          },
          required = listOf("text"),
        ),
        description = "Type text into a text field. Optionally pass the field's nodeId — with one, the text lands via the in-app SetText semantics action (arbitrary text, exact); without one it goes through adb, which encodes spaces but is unreliable for special characters. ANDROID ONLY today — see hotswan_click for why an iOS simulator has no input path at all and always answers {success:false, reason}.",
      ),
    ) { request ->
      handleTypeText(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_scroll",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "nodeId",
              buildJsonObject {
                put("type", "integer")
                put("description", "Semantics node id of the scrollable container (or any node inside the scroll area) from hotswan_get_semantic_tree.")
              },
            )
            put(
              "x",
              buildJsonObject {
                put("type", "integer")
                put("description", "Raw screen x to swipe around (use instead of nodeId).")
              },
            )
            put(
              "y",
              buildJsonObject {
                put("type", "integer")
                put("description", "Raw screen y to swipe around (use instead of nodeId).")
              },
            )
            put(
              "direction",
              buildJsonObject {
                put("type", "string")
                put("description", "Direction to advance through content: \"down\" (default), \"up\", \"left\", or \"right\".")
              },
            )
            put(
              "distancePx",
              buildJsonObject {
                put("type", "integer")
                put("description", "Swipe distance in pixels (default 600).")
              },
            )
          },
        ),
        description = "Scroll a scrollable area. Pass a nodeId inside the scrollable region (the in-app ScrollBy semantics action — deterministic, no fling) or x,y for the adb swipe fallback, plus a direction and optional distance. ANDROID ONLY today — see hotswan_click for why an iOS simulator has no input path at all and always answers {success:false, reason}. Call hotswan_get_semantic_tree again afterward to see newly revealed elements.",
      ),
    ) { request ->
      handleScroll(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_scroll_to_index",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "nodeId",
              buildJsonObject {
                put("type", "integer")
                put("description", "Semantics node id of a lazy scrollable container (LazyColumn/LazyRow/grid) from hotswan_get_semantic_tree.")
              },
            )
            put(
              "index",
              buildJsonObject {
                put("type", "integer")
                put("description", "Item index to scroll to.")
              },
            )
          },
          required = listOf("nodeId", "index"),
        ),
        description = "Scroll a lazy list or grid directly to a given item index using the in-app ScrollToIndex action. Requires the scrollable container's nodeId from hotswan_get_semantic_tree. More reliable than repeated swipes for jumping to a known position, and unlike the other input tools it has NO coordinate fallback — the action either exists on that node or the call answers {success:false, reason}. ANDROID ONLY today — see hotswan_click for why an iOS simulator has no input path at all.",
      ),
    ) { request ->
      handleScrollToIndex(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_run_preview",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "composable",
              buildJsonObject {
                put("type", "string")
                put("description", "Fully qualified name of the @Preview composable to run (e.g., com.example.app.ScreenKt.MyPreview)")
              },
            )
          },
          required = listOf("composable"),
        ),
        description = "Run a specific @Preview composable function on an Android device in isolation. The preview renders in a dedicated Activity with full app context (DI, network, database). ⚠ IT IGNORES YOUR DEVICE SELECTION: the target is whatever `adb devices` lists FIRST, not what you passed to hotswan_select_devices, and the reply names the device it used — check it. An iOS-ONLY session is refused by name (`Preview is not available for iOS simulator sessions yet …`) rather than silently launching on an incidentally attached Android device and reporting success — the endpoint uses the same guard as the IDE's gutter action. A Compose DESKTOP-only session is still NOT refused, and a mixed session (iOS or Desktop plus any Android device) is not either: the guard fires only when the selection is iOS and nothing else. Use it only with exactly one Android device attached.",
      ),
    ) { request ->
      handleRunPreview(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_capture_previews",
        inputSchema = emptySchema,
        description = "Scan the project for @Preview functions, run each one on an Android device, and capture a screenshot of each. Returns the list of captured preview images. Useful for component catalogues or visual regression checks. It inherits every caveat of hotswan_run_preview — it targets `adb devices` FIRST entry rather than your selection, and while an iOS-only session is refused by name, a Desktop-only or mixed session is not. Two more: discovery is a source scan for @Preview, so previews declared through a multipreview annotation are missed; and it drives the device serially at roughly two seconds per preview with no cap, so on a project with dozens of previews the call exceeds this client's read timeout while the device keeps being driven.",
      ),
    ) { _ ->
      handleCapturePreviews(client)
    }
  }

  private fun handleStartSnapshot(client: BridgeClient): CallToolResult {
    return try {
      val response = client.startSnapshot()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleStopSnapshot(client: BridgeClient): CallToolResult {
    return try {
      val response = client.stopSnapshot()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetStatus(client: BridgeClient): CallToolResult {
    return try {
      val response = client.getStatus()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      CallToolResult(
        content = listOf(TextContent(text = """{"error":"${e.message}","hint":"Make sure IntelliJ is running with the HotSwan plugin and a project is open."}""")),
        isError = true,
      )
    }
  }

  private fun handleStart(client: BridgeClient): CallToolResult {
    return try {
      val response = client.start()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleTakeScreenshot(client: BridgeClient): CallToolResult {
    return try {
      val response = client.takeScreenshot()
      val json = Json.parseToJsonElement(response).jsonObject
      val screenshotPath = json["screenshotPath"]?.jsonPrimitive?.content
      val snapshotId = json["snapshotId"]?.jsonPrimitive?.intOrNull ?: -1
      val error = json["error"]?.jsonPrimitive?.content

      if (error != null) {
        CallToolResult(content = listOf(TextContent(text = "Screenshot failed: $error")), isError = true)
      } else {
        val text = buildString {
          append("Screenshot captured")
          if (snapshotId >= 0) append("\nSnapshot ID: $snapshotId")
          if (screenshotPath != null) append("\nScreenshot: $screenshotPath")
        }
        CallToolResult(content = listOf(TextContent(text = text)))
      }
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleReload(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val filePaths = args["filePaths"]?.jsonArray?.map { it.jsonPrimitive.content }
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: filePaths")), isError = true)

      CallToolResult(content = listOf(TextContent(text = renderReloadSummary(client.triggerReloadFiles(filePaths)))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  /**
   * Turns `/api/reload`'s JSON into the text the agent reads. Any tool it names must be a registered tool.
   *
   * `health` values: applied · applied_fast · partial_reinstall · nothing_applied · restart_required ·
   * failed · unknown. `unknown` means nothing was recorded for this request and is rendered as "not
   * measured", never as a failure.
   *
   * `snapshotId` (for `hotswan_screen_delta`) and `evidence` (literal fast path only, see
   * [renderReloadEvidence]) are rendered only when present, so an older bridge gets the same text as before.
   */
  internal fun renderReloadSummary(response: String): String {
    val json = Json.parseToJsonElement(response).jsonObject
    fun field(k: String): String? = json[k]?.jsonPrimitive?.content
    val success = field("success") == "true"
    val state = field("state") ?: "unknown"
    val health = field("health") ?: "unknown"
    val reloadedCount = field("reloadedCount") ?: "-1"
    val message = field("message") ?: ""
    // `as?`, because `jsonObject` on a JsonNull throws; "no evidence" must not look like a malformed reply.
    val evidence = json["evidence"] as? JsonObject
    val legs = (evidence?.get("legs") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    val verdict = when {
      health == "unknown" -> "NOT MEASURED"
      success -> "SUCCESS"
      else -> "FAILED"
    }
    return buildString {
      append("Reload $verdict — health=$health, reloadedCount=$reloadedCount, state=$state")
      // Line 2: a caught recompose error changes what the agent does next.
      evidenceHeadline(legs)?.let { append("\n").append(it) }
      if (message.isNotEmpty()) append("\n$message")
      when (health) {
        "nothing_applied" -> append("\n⚠️ Your edit did NOT take effect — a reinstall is required.")
        "restart_required" -> append("\n⚠️ Incompatible class change — the app was relaunched; state was NOT preserved.")
        "partial_reinstall" -> append("\n⚠️ Applied partially — some classes need a reinstall to take effect.")
        "unknown" -> append(
          "\n⚠️ UNKNOWN, not failed — HotSwan measured nothing for this call, so it can neither " +
            "confirm nor deny that your edit is live. Do NOT revert the edit on the strength of this " +
            "line: call hotswan_get_reload_health, or take a screenshot, to find out what is on screen.",
        )
      }
      renderSnapshotPointer(json)?.let { append("\n").append(it) }
      renderReloadEvidence(evidence, legs)?.let { append("\n\n").append(it) }
      append("\n\nraw: $response")
    }
  }

  /**
   * Points the agent from the reload to `hotswan_screen_delta`, or says why there is no snapshot pair. Says
   * nothing when the reply carries neither field (an older bridge).
   */
  private fun renderSnapshotPointer(json: JsonObject): String? {
    val id = json.int("snapshotId")
    val note = json.text("snapshotNote")
    return when {
      id != null && id >= 0 ->
        "Snapshot #$id captured a before AND an after image — call hotswan_screen_delta with " +
          "snapshotId=$id to find out whether the screen actually changed."
      id != null || note != null -> buildString {
        // The note already explains the missing pair; the lead-in only names the consequence.
        append("hotswan_screen_delta has no id from this reload")
        if (note != null) append(" — $note") else append(": the bridge recorded no before/after pair for it.")
        // The note points at an HTTP endpoint the agent cannot call; name the tool instead.
        append(" Call hotswan_list_snapshots for the ids that do have a pair.")
      }
      else -> null
    }
  }

  /**
   * Renders the `evidence` object's per-leg facts. `evidence` is attached only on the literal fast path, so
   * its absence is normal and nothing is said. Only fields that change what an agent does next are shown;
   * the rest stays in the raw dump. "Not measured" outcomes get no warning marker, which is reserved for
   * bad news (a thrown recompose, a refused push, a patch that did not settle).
   */
  private fun renderReloadEvidence(evidence: JsonObject?, legs: List<JsonObject>): String? {
    if (evidence == null) return null
    if (legs.isEmpty()) {
      return "Evidence: the literal fast path recorded a result for this reload but named no target legs."
    }
    return buildString {
      append(
        "Evidence — what the running composition did with this patch (the literal fast path records " +
          "this; a full Gradle reload records none):",
      )
      legs.forEach { append("\n").append(evidenceLegLine(it)) }
    }
  }

  /** One leg, one line; carries the warning marker only when a measurement says something went wrong. */
  private fun evidenceLegLine(leg: JsonObject): String {
    val target = leg.text("target") ?: "(unnamed leg)"
    val outcome = leg.text("outcome")
    val patched = leg.int("keysPatched")
    val observed = leg.int("keysObserved")
    val firstErrorClass = leg.text("firstErrorClass")
    val invalidationError = leg.text("invalidationError")
    val settledRefuted = leg.text("settled") == "refuted"

    // A refused push outranks every screen fact.
    if (leg.flag("pushAccepted") == false) {
      return "  ⚠️ $target — the target REFUSED the push, so nothing was patched on this leg."
    }

    val body = when (outcome) {
      "hotswan_recompose_threw" ->
        "⚠️ $target — HotSwan's own recompose THREW: ${invalidationError ?: "(no message reported)"}. " +
          "The new value is in the overlay; the screen still shows the pre-edit UI."
      "composition_threw" ->
        "⚠️ $target — the app's composition THREW while re-composing this patch" +
          (firstErrorClass?.let { ": firstErrorClass=$it" } ?: "") +
          ". The new value is in the overlay; the screen can still show the pre-edit UI."
      "all_keys_read" ->
        "$target — all ${patched ?: "?"} patched literal(s) were READ by the running composition " +
          "(a read, not a pixel)."
      "some_keys_read" ->
        "$target — ${observed ?: "?"} of ${patched ?: "?"} patched literal(s) were read by the running " +
          "composition; the rest were not re-composed, usually because they are off-screen."
      // Not a warning: `observed == 0` is often just an off-screen literal, which the device cannot tell
      // apart from an unwrapped call site.
      "no_keys_read" ->
        "$target — none of the ${patched ?: "?"} patched literal(s) was read while re-composing: this " +
          "edit is either off-screen right now, or was never wrapped by the compiler (a literal inside " +
          "remember{}, or an unwrapped resource call site). Not a failure on its own — if the screen " +
          "you are looking at should have changed, it is the latter and a rebuild is what makes it live."
      "settle_not_reported" ->
        "$target — the device has no settle record for this push (the confirm wait expired), so NOTHING " +
          "about the screen was measured here. Not measured is neither success nor failure."
      "not_measured" ->
        if (settledRefuted) {
          "⚠️ $target — the device answered for THIS reload and reported that the patch did NOT settle, " +
            "so no screen fact could be measured."
        } else {
          "$target — nothing about the screen was measured on this leg" +
            (leg.text("attribution")?.let { " (attribution=$it)" } ?: "") +
            ". Not measured is neither success nor failure."
        }
      null -> "$target — the leg reported no outcome."
      else -> "$target — outcome=$outcome."
    }

    return buildString {
      append("  ").append(body)
      // An error class can accompany any outcome and is the most actionable string here.
      if (firstErrorClass != null && outcome != "composition_threw") {
        append(" ⚠️ firstErrorClass=$firstErrorClass.")
      }
      if (invalidationError != null && outcome != "hotswan_recompose_threw") {
        append(" ⚠️ invalidationError=$invalidationError.")
      }
      leg.int("caughtCount")?.takeIf { it > 0 && outcome != "composition_threw" }
        ?.let { append(" Compose caught $it throwable(s) while re-composing this patch.") }
      // The drain hit its poll cap, so the counts above are a floor.
      if (leg.text("recomposerIdle") == "refuted" && (patched != null || observed != null)) {
        append(" The composition had not gone quiescent when the device stopped waiting, so these counts are a floor.")
      }
      // The `0x10` map receipt, named only where no screen fact exists.
      if (outcome == "not_measured" || outcome == "settle_not_reported") {
        leg.int("keysAccepted")?.let {
          append(" The device did merge $it key(s) into its literal overlay, which is a map receipt, not a statement about the screen.")
        }
      }
    }
  }

  /** The line-2 headline for a caught error or refuted settle; null when nothing warrants it. */
  private fun evidenceHeadline(legs: List<JsonObject>): String? {
    val errored = legs.filter { it.text("firstErrorClass") != null || it.text("invalidationError") != null }
    if (errored.isNotEmpty()) {
      val first = errored.first()
      val what = first.text("firstErrorClass") ?: first.text("invalidationError")
      val where = first.text("target") ?: "an unnamed leg"
      val others = if (errored.size > 1) " (and ${errored.size - 1} other leg(s))" else ""
      return "⚠️ An error was caught while re-composing this edit: $what on $where$others — see Evidence below."
    }
    val notSettled = legs.filter { it.text("settled") == "refuted" }
    if (notSettled.isNotEmpty()) {
      val where = notSettled.mapNotNull { it.text("target") }.joinToString(", ").ifEmpty { "an unnamed leg" }
      return "⚠️ The device reported that this patch did NOT settle on $where — see Evidence below."
    }
    return null
  }

  // ── JSON field readers ────────────────────────────────────────────────────────────────────────
  // JSON `null` reads as absent ("nobody measured it"), never as "null" or `false`.

  private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

  private fun JsonObject.int(key: String): Int? = text(key)?.toIntOrNull()

  private fun JsonObject.long(key: String): Long? = text(key)?.toLongOrNull()

  private fun JsonObject.flag(key: String): Boolean? = when (text(key)) {
    "true" -> true
    "false" -> false
    else -> null
  }

  private fun handleGetDispatchStats(client: BridgeClient): CallToolResult {
    return try {
      CallToolResult(content = listOf(TextContent(text = "Dispatch stats (recompose / interpret pressure):\n${client.getStats()}")))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleScreenDelta(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val id = args["snapshotId"]?.jsonPrimitive?.content?.toIntOrNull()
        ?: return CallToolResult(
          content = listOf(TextContent(text = "Missing or invalid required parameter: snapshotId (int)")),
          isError = true,
        )
      CallToolResult(content = listOf(TextContent(text = "Screen delta for snapshot $id:\n${client.screenDelta(id)}")))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetDeviceLogs(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val target = args["target"]?.jsonPrimitive?.contentOrNull ?: "all"
      val count = args["count"]?.jsonPrimitive?.intOrNull ?: 200
      val filter = args["filter"]?.jsonPrimitive?.contentOrNull ?: ""
      CallToolResult(content = listOf(TextContent(text = renderDeviceLogs(client.getDeviceLogs(target, count, filter)))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  /**
   * Turns `/api/device-logs` into readable text without letting silence read as health: an available leg
   * with no lines says the read succeeded and nothing matched, a refused leg prints its reason and no lines,
   * skipped legs are listed, and truncation or scope widening is stated next to the lines. Unexpected
   * replies pass through verbatim.
   */
  internal fun renderDeviceLogs(response: String): String {
    val json = runCatching { Json.parseToJsonElement(response).jsonObject }.getOrNull()
      ?: return response
    json.text("error")?.let { return "Device logs unavailable: $it" }

    val legs = (json["legs"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    val skipped = (json["skipped"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    return buildString {
      val target = json.text("target") ?: "all"
      append("Device logs (target=$target)")
      json.text("filter")?.takeIf { it.isNotEmpty() }?.let { append(", filter=\"$it\"") }
      if (legs.isEmpty()) {
        // `reason` is only sent when there are no legs.
        append("\n").append(json.text("reason") ?: "No legs answered, and the bridge gave no reason.")
      }
      if (skipped.isNotEmpty()) {
        append("\nNOT READ (outside this session's device selection, so nothing was checked there): ")
        append(skipped.joinToString(", "))
      }
      legs.forEach { append("\n\n").append(renderDeviceLogLeg(it)) }
    }
  }

  /** One leg: its header, the qualifiers that change how its lines must be read, then the lines. */
  private fun renderDeviceLogLeg(leg: JsonObject): String = buildString {
    val label = leg.text("label") ?: leg.text("leg") ?: "(unnamed leg)"
    if (leg.flag("available") != true) {
      // No counts beside a refusal: "0 lines" would read as a quiet leg.
      append("── $label: NOT AVAILABLE\n")
      append(leg.text("reason") ?: "The bridge refused this leg without naming a reason.")
      return@buildString
    }

    val lines = (leg["lines"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val matched = leg.int("matched")
    append("── $label: ${lines.size} line(s)")
    leg.text("scope")?.let { append(", scope=$it") }
    leg.text("scopedTo")?.let { append(" ($it)") }
    leg.int("pid")?.let { append(", pid=$it") }
    leg.text("window")?.let { append(", window=$it") }

    if (leg.flag("truncated") == true && matched != null) {
      append("\n⚠️ Truncated: $matched line(s) matched and the newest ${lines.size} are shown. Raise count, or narrow filter, to see the rest.")
    }
    // The bridge's caveat goes above the lines it qualifies (e.g. a device-wide fallback).
    leg.text("note")?.let { append("\n⚠️ ").append(it) }
    leg.text("source")?.let { append("\n$ ").append(it) }

    if (lines.isEmpty()) {
      append("\nThe read SUCCEEDED and returned nothing. That is not evidence the app is healthy: it means no line survived this leg's scope and filter. Widen or drop the filter before concluding anything.")
    } else {
      append("\n").append(lines.joinToString("\n"))
    }
  }

  private fun handleListSnapshots(client: BridgeClient): CallToolResult {
    return try {
      CallToolResult(content = listOf(TextContent(text = renderSnapshotList(client.getSnapshots()))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  /**
   * Turns `/api/snapshots` into a list an agent can pick an id from. The DIFFABLE group is exactly the ids
   * `hotswan_screen_delta` accepts (`hasPair`). Fields are printed only when present, entries keep the
   * bridge's order, and the highest diffable id (ids only increase) is named. A non-array reply passes
   * through verbatim.
   */
  internal fun renderSnapshotList(response: String): String {
    val array = (Json.parseToJsonElement(response) as? JsonArray)
      ?: return "Unexpected reply from /api/snapshots — it is not a snapshot array.\n\nraw: $response"
    if (array.isEmpty()) {
      return "No snapshots recorded. hotswan_reload captures a before/after pair (adb only), and " +
        "hotswan_take_screenshot records a single image; until one of those runs there is no id for " +
        "hotswan_screen_delta to diff."
    }
    val entries = array.mapNotNull { it as? JsonObject }
    val (diffable, undiffable) = entries.partition { it.flag("hasPair") == true }

    return buildString {
      append("${entries.size} snapshot(s) recorded — ${diffable.size} diffable, ${undiffable.size} not.")
      if (diffable.isEmpty()) {
        append(
          "\n\nNONE of them can be diffed: hotswan_screen_delta needs a before AND an after image, " +
            "and the \"before\" is only ever captured by a reload on an adb device.",
        )
      } else {
        val highest = diffable.mapNotNull { it.int("id") }.maxOrNull()
        append("\n\nDIFFABLE — hotswan_screen_delta accepts these ids:")
        diffable.forEach { append("\n").append(snapshotLine(it)) }
        if (highest != null) {
          append("\nHighest diffable id: $highest (ids increase over time, so this is the most recently recorded of them).")
        }
      }
      if (undiffable.isNotEmpty()) {
        append("\n\nNOT DIFFABLE — hotswan_screen_delta refuses these ids (no before/after pair):")
        undiffable.forEach { append("\n").append(snapshotLine(it)) }
      }
    }
  }

  /** One snapshot in at most two lines: identity, then whatever qualifies it. */
  private fun snapshotLine(snapshot: JsonObject): String = buildString {
    append("  #${snapshot.int("id") ?: "?"}")
    snapshot.long("timestamp")?.let { append("  ").append(java.time.Instant.ofEpochMilli(it)) }
    // The anchor decides whether a delta's `visiblyChanged:false` means anything.
    snapshot.text("afterAnchor")?.takeIf { it.isNotEmpty() }?.let { append("  anchor=").append(it) }
    snapshot.int("classCount")?.takeIf { it > 0 }?.let { append("  classes=").append(it) }
    snapshot.long("compileTimeMs")?.takeIf { it > 0 }?.let { append("  compile=").append(it).append("ms") }
    val changed = (snapshot["changedFiles"] as? JsonArray)
      ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
      .orEmpty()
    if (changed.isNotEmpty()) append("\n       changed: ").append(changed.joinToString(", "))
    // Only when present; an empty reason is not a diagnosis.
    snapshot.text("beforeSkipReason")?.takeIf { it.isNotEmpty() }?.let { append("\n       why: ").append(it) }
  }

  private fun handleGetReloadHealth(client: BridgeClient): CallToolResult {
    return try {
      CallToolResult(content = listOf(TextContent(text = "Reload health (silent live-edit ceilings):\n${client.getReloadHealth()}")))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleRevertChange(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val filePaths = args["filePaths"]?.jsonArray?.map { it.jsonPrimitive.content }
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: filePaths")), isError = true)
      if (filePaths.isEmpty()) {
        return CallToolResult(content = listOf(TextContent(text = "filePaths was empty — nothing to revert.")), isError = true)
      }

      when (val report = revertFilesToHead(client.projectDir, filePaths)) {
        is RevertReport.Refused ->
          CallToolResult(content = listOf(TextContent(text = "Revert refused: ${report.reason}")), isError = true)

        is RevertReport.Attempted -> {
          val reverted = report.outcomes.filter { it.reverted }.map { it.path }
          val failed = report.outcomes.filterNot { it.reverted }
          // Only reload what was actually restored.
          val reload = if (reverted.isEmpty()) null else client.triggerReloadFiles(reverted)
          val text = buildString {
            append("Reverted ${reverted.size} of ${report.outcomes.size} file(s) to git HEAD in ${client.projectDir}.")
            if (failed.isNotEmpty()) {
              append("\nNOT reverted — these files are unchanged:")
              failed.forEach { append("\n  ${it.path}: ${it.detail}") }
            }
            if (reload == null) {
              append("\nNo reload was triggered: nothing was reverted, so the running app is unchanged.")
            } else {
              append("\n\n${renderReloadSummary(reload)}")
            }
          }
          CallToolResult(content = listOf(TextContent(text = text)), isError = failed.isNotEmpty())
        }
      }
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  /** What `git checkout HEAD -- <path>` did to one requested file. */
  internal data class RevertOutcome(val path: String, val reverted: Boolean, val detail: String)

  internal sealed interface RevertReport {
    /** The call was refused before any file was touched. */
    data class Refused(val reason: String) : RevertReport

    /** Every requested path was attempted; each carries its own verdict. */
    data class Attempted(val outcomes: List<RevertOutcome>) : RevertReport
  }

  /**
   * Runs `git checkout HEAD -- <path>` for each file inside [projectDir], checking each exit code. Refuses
   * unless [projectDir] contains `.hotswan/bridge.json` (written only by the plugin into the open project),
   * because `Main.kt` falls back to the working directory and a wrong guess would rewrite an unrelated
   * repository. Paths outside the repository are refused individually.
   */
  internal fun revertFilesToHead(projectDir: String, paths: List<String>): RevertReport {
    val project = File(projectDir)
    if (!File(project, ".hotswan/bridge.json").isFile) {
      return RevertReport.Refused(
        "this MCP server cannot identify the project directory, so it will not run `git checkout` " +
          "anywhere. It was given \"$projectDir\", which contains no .hotswan/bridge.json — that is " +
          "the fallback directory the MCP process was launched from, not a project the HotSwan " +
          "plugin published, and reverting there could rewrite files in an unrelated repository. " +
          "Launch the MCP server with `--project-dir <project>` and open that project in IntelliJ " +
          "with the HotSwan plugin so the bridge file exists, then retry. Revert the files with your " +
          "own tools in the meantime.",
      )
    }

    val topLevel = runGit(project, listOf("rev-parse", "--show-toplevel"))
    if (topLevel.exitCode != 0) {
      return RevertReport.Refused(
        "\"$projectDir\" is not inside a git repository, and hotswan_revert_change has nothing to " +
          "revert to. `git rev-parse --show-toplevel` exited ${topLevel.exitCode}: " +
          topLevel.output.trim().ifEmpty { "(no output)" },
      )
    }
    val root = File(topLevel.output.trim()).canonicalFileOrSelf()

    return RevertReport.Attempted(
      paths.map { path ->
        val target = File(path).let { if (it.isAbsolute) it else File(project, path) }.canonicalFileOrSelf()
        if (!target.toPath().startsWith(root.toPath())) {
          return@map RevertOutcome(
            path,
            reverted = false,
            detail = "outside the project's git repository ($root) — refused rather than reverted elsewhere",
          )
        }
        val run = runGit(project, listOf("checkout", "HEAD", "--", target.absolutePath))
        if (run.exitCode == 0) {
          RevertOutcome(path, reverted = true, detail = "")
        } else {
          RevertOutcome(
            path,
            reverted = false,
            detail = "git checkout exited ${run.exitCode}: " + run.output.trim().ifEmpty { "(no output)" },
          )
        }
      },
    )
  }

  private class GitRun(val exitCode: Int, val output: String)

  /**
   * Waits (with a timeout) before reading, so a hung child cannot block forever; safe because these commands
   * print only a line or two. On timeout the process is killed and the timeout is reported.
   */
  private fun runGit(directory: File, args: List<String>): GitRun {
    val process = ProcessBuilder(listOf("git") + args)
      .directory(directory)
      .redirectErrorStream(true)
      .apply {
        environment()["GIT_TERMINAL_PROMPT"] = "0"
        environment()["GIT_PAGER"] = "cat"
      }
      .start()
    process.outputStream.close()
    if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
      process.destroyForcibly()
      return GitRun(-1, "`git ${args.joinToString(" ")}` did not finish within 10s and was killed")
    }
    val output = runCatching { process.inputStream.readBytes().toString(Charsets.UTF_8) }.getOrDefault("")
    return GitRun(process.exitValue(), output.take(2000))
  }

  private fun File.canonicalFileOrSelf(): File = runCatching { canonicalFile }.getOrDefault(absoluteFile)

  private fun handleBuildAndInstall(client: BridgeClient): CallToolResult {
    return try {
      val response = client.buildAndInstall()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetLogs(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val count = args["count"]?.jsonPrimitive?.intOrNull ?: 50
      val response = client.getLogs(count)
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleListDevices(client: BridgeClient): CallToolResult {
    return try {
      val response = client.listDevices()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleSelectDevices(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val serials = args["serials"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
      val response = client.selectDevices(serials)
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetConnectedDevices(client: BridgeClient): CallToolResult {
    return try {
      val response = client.getConnectedDevices()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleSelectVariant(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val snapshotId = args["snapshotId"]?.jsonPrimitive?.intOrNull
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: snapshotId")), isError = true)
      val reason = args["reason"]?.jsonPrimitive?.content ?: ""
      val response = client.selectSnapshot(snapshotId, reason)
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetDecisionHistory(client: BridgeClient): CallToolResult {
    return try {
      val response = client.getDecisionHistory()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleClearDecisions(client: BridgeClient): CallToolResult {
    return try {
      val response = client.clearDecisions()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetHierarchy(client: BridgeClient): CallToolResult {
    return try {
      val response = client.getInspectorTree()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleGetSemanticTree(client: BridgeClient): CallToolResult {
    return try {
      val response = client.getSemanticTree()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleClick(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val nodeId = args["nodeId"]?.jsonPrimitive?.intOrNull
      val x = args["x"]?.jsonPrimitive?.intOrNull
      val y = args["y"]?.jsonPrimitive?.intOrNull
      if (nodeId == null && (x == null || y == null)) {
        return CallToolResult(content = listOf(TextContent(text = "Provide either nodeId, or both x and y")), isError = true)
      }
      CallToolResult(content = listOf(TextContent(text = client.click(nodeId, x, y))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleLongClick(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val nodeId = args["nodeId"]?.jsonPrimitive?.intOrNull
      val x = args["x"]?.jsonPrimitive?.intOrNull
      val y = args["y"]?.jsonPrimitive?.intOrNull
      if (nodeId == null && (x == null || y == null)) {
        return CallToolResult(content = listOf(TextContent(text = "Provide either nodeId, or both x and y")), isError = true)
      }
      CallToolResult(content = listOf(TextContent(text = client.longClick(nodeId, x, y))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleTypeText(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val text = args["text"]?.jsonPrimitive?.content
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: text")), isError = true)
      val nodeId = args["nodeId"]?.jsonPrimitive?.intOrNull
      CallToolResult(content = listOf(TextContent(text = client.typeText(text, nodeId))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleScroll(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val nodeId = args["nodeId"]?.jsonPrimitive?.intOrNull
      val x = args["x"]?.jsonPrimitive?.intOrNull
      val y = args["y"]?.jsonPrimitive?.intOrNull
      if (nodeId == null && (x == null || y == null)) {
        return CallToolResult(content = listOf(TextContent(text = "Provide either nodeId, or both x and y")), isError = true)
      }
      val direction = args["direction"]?.jsonPrimitive?.content ?: "down"
      val distancePx = args["distancePx"]?.jsonPrimitive?.intOrNull ?: 600
      CallToolResult(content = listOf(TextContent(text = client.scroll(nodeId, x, y, direction, distancePx))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleScrollToIndex(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val nodeId = args["nodeId"]?.jsonPrimitive?.intOrNull
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: nodeId")), isError = true)
      val index = args["index"]?.jsonPrimitive?.intOrNull
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: index")), isError = true)
      CallToolResult(content = listOf(TextContent(text = client.scrollToIndex(nodeId, index))))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleRunPreview(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val composable = args["composable"]?.jsonPrimitive?.content
        ?: return CallToolResult(content = listOf(TextContent(text = "Missing required parameter: composable")), isError = true)
      val response = client.runPreview(composable)
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun handleCapturePreviews(client: BridgeClient): CallToolResult {
    return try {
      val response = client.capturePreviews()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResult(e)
    }
  }

  private fun errorResult(e: Exception): CallToolResult =
    CallToolResult(content = listOf(TextContent(text = "Error: ${e.message}")), isError = true)
}
