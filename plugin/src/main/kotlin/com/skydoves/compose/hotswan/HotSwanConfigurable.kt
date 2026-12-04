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
package com.skydoves.compose.hotswan

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.skydoves.compose.hotswan.bridge.McpConfigHelper
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Font
import java.awt.Insets
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import com.intellij.ui.JBColor
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSeparator
import javax.swing.JTextField

class HotSwanConfigurable(private val project: Project) : Configurable {

  private var appModulePathField: JTextField? = null
  private var appPackageNameField: JTextField? = null
  private var buildVariantField: JTextField? = null
  private var iosBundleIdField: JTextField? = null
  private var iosDiagnosticsCheckbox: JCheckBox? = null
  private var iosNativeBlocksCheckbox: JCheckBox? = null
  private var iosResidentSavesCheckbox: JCheckBox? = null
  private var gradleToolingApiCheckbox: JCheckBox? = null
  private var iosEntryModulePathField: JTextField? = null
  private var deviceSerialsField: JTextField? = null
  private var autoRestartOnBuildConfigCheckbox: JCheckBox? = null
  private var literalPatchingCheckbox: JCheckBox? = null
  private var customEnvVarsField: javax.swing.JTextArea? = null

  // Hot reload module / port (the `v2` field prefix matches the persisted setting names)
  private var v2ModulePathField: JTextField? = null
  private var v2PortField: JTextField? = null

  private var appModulePathWarning: JLabel? = null
  private var appPackageNameWarning: JLabel? = null

  // Snapshot settings fields
  private var timelineScreenshotFormatCombo: JComboBox<String>? = null
  private var timelineJpegQualityField: JTextField? = null
  private var timelineJpegQualityLabel: JLabel? = null
  private var timelineScreenshotDirField: TextFieldWithBrowseButton? = null
  private var timelineMaxSnapshotsField: JTextField? = null
  private var timelineCaptureDelayField: JTextField? = null

  private val settings: HotSwanSettings
    get() = HotSwanSettings.getInstance(project)

  override fun getDisplayName(): String = "Compose HotSwan"

  override fun createComponent(): JComponent {
    val panel = JPanel(GridBagLayout())
    val gbc = GridBagConstraints().apply {
      fill = GridBagConstraints.HORIZONTAL
      insets = Insets(4, 8, 4, 8)
      anchor = GridBagConstraints.WEST
    }

    var row = 0

    // App Module Path
    appModulePathField = JTextField(settings.appModulePath, 30).apply {
      toolTipText = "<html>Gradle module path of the Android app that produces the APK.<br>" +
        "For KMP projects with nested modules, use the full path (e.g. <b>:app:androidApp</b>).<br>" +
        "Standard projects typically use <b>:app</b>.</html>"
    }
    addLabelAndField(panel, gbc, row++, "App Module Path:", appModulePathField!!)
    appModulePathWarning = createWarningLabel()
    addWarningLabel(panel, gbc, row++, appModulePathWarning!!)
    addHintLabel(panel, gbc, row++, "e.g. :app, :app:androidApp, :app-android")
    appModulePathField?.document?.addDocumentListener(SimpleDocumentListener { validateAppModulePath() })

    // Application ID
    appPackageNameField = JTextField(settings.appPackageName, 30).apply {
      toolTipText = "<html>The <b>applicationId</b> from build.gradle.kts (used for adb commands).<br>" +
        "This may differ from the Kotlin package name.<br>" +
        "Leave empty to auto-detect from the built APK (build/outputs), or else a literal in the build file.</html>"
    }
    setPlaceholder(appPackageNameField!!, "auto-detect from the built APK")
    addLabelAndField(panel, gbc, row++, "Application ID:", appPackageNameField!!)
    appPackageNameWarning = createWarningLabel()
    addWarningLabel(panel, gbc, row++, appPackageNameWarning!!)
    addHintLabel(panel, gbc, row++, "e.g. com.example.app — from applicationId in build.gradle.kts, not Kotlin package")
    appPackageNameField?.document?.addDocumentListener(SimpleDocumentListener { validateAppPackageName() })

    // Build Variant
    buildVariantField = JTextField(settings.buildVariant, 30)
    buildVariantField?.toolTipText = "<html>Build variant for DEX merging and compilation.<br>" +
      "For projects with flavors, use the full variant name (e.g. <b>demoDebug</b>).<br>" +
      "Leave empty to auto-detect from existing build outputs.</html>"
    buildVariantField?.let { setPlaceholder(it, "auto-detect (e.g. debug, demoDebug)") }
    addLabelAndField(panel, gbc, row++, "Build Variant:", buildVariantField!!)

    // iOS Bundle ID (iOS-simulator hot reload), passed to the reload task as -PhotswanIosBundleId. Leave
    // empty to auto-detect: the literal fast path finds the running app on the booted simulator (the one
    // owning `Documents/hotswan_v2_port`), and the Gradle leg scans the single .xcodeproj.
    iosBundleIdField = JTextField(settings.iosBundleId, 30)
    iosBundleIdField?.toolTipText = "<html>App bundle id for iOS-simulator hot reload " +
      "(e.g. <b>com.example.app</b>).<br>Leave empty to auto-detect: the running app on the booted " +
      "simulator, else a single <b>.xcodeproj</b>.<br>You can also set " +
      "<b>hotSwanCompiler { iosBundleId.set(\"…\") }</b> in the shared module's build.</html>"
    iosBundleIdField?.let { setPlaceholder(it, "auto-detect from the running sim app (e.g. com.example.app)") }
    addLabelAndField(panel, gbc, row++, "iOS Bundle ID:", iosBundleIdField!!)

    // iOS verbose reload diagnostics, so users need not export SIMCTL_CHILD_HOTSWAN_DIAG and launch the app
    // from a terminal. Off by default; the cost and the required relaunch are stated on the checkbox.
    iosDiagnosticsCheckbox = JCheckBox(
      "Verbose iOS reload diagnostics (relaunches the simulator app)",
      settings.iosDiagnosticsLogging,
    ).apply {
      toolTipText = "<html>Arms the iOS runtime's reload-seam tracer (<b>HOTSWAN_DIAG</b>) and streams it " +
        "into the HotSwan tool window: every install, consult, gate verdict and revert, stamped with the " +
        "image that produced it.<br><br>" +
        "<b>Cost:</b> very verbose (many lines per reload) and it slightly slows recomposition — leave it " +
        "off unless you are chasing a reload that reports success but does not appear on screen.<br><br>" +
        "<b>Needs a relaunch:</b> the flag is read once when the app starts, so HotSwan terminates and " +
        "relaunches the simulator app when you change this <b>and again whenever you Start an " +
        "iOS session</b> — the app's env is the only place the flag can live, and an Xcode re-run " +
        "clears it. Reverts and contained crashes reach the log either way.</html>"
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(iosDiagnosticsCheckbox, gbc)
    gbc.gridwidth = 1
    addHintLabel(panel, gbc, row++, "Off by default. Relaunches the app on the selected simulator — when you change this, and at every Start.")

    // The reload-delta tier's app-process switch. Without it the device refuses every delta as
    // `delta-off`, because the simulator launch HotSwan owns must set the variable. On by default; the
    // reasoning is on [HotSwanSettings.iosNativeBlocks].
    iosNativeBlocksCheckbox = JCheckBox(
      "iOS reload delta (relaunches the simulator app)",
      settings.iosNativeBlocks,
    ).apply {
      toolTipText = "<html>Lets an eligible iOS save be applied by loading a small <b>reload delta</b> into " +
        "the running app (<b>HOTSWAN_NATIVE_BLOCKS</b>) instead of relinking the whole framework and " +
        "restarting it. A delta reload is usually several times faster than the full path, and the " +
        "process and composition survive it.<br><br>" +
        "<b>Also needs:</b> the dynamic-cache topology, which is <b>on by default</b>. It is off only if " +
        "your project's <b>gradle.properties</b> sets <b>hotswanIosDynamicCache=false</b> — every build of " +
        "the project reads that (this IDE's reload and Xcode's Compile Kotlin phase alike), while a " +
        "<b>-P</b> reaches only one command. With it off, no delta is produced and this switch does " +
        "nothing.<br><br>" +
        "<b>What it costs:</b> an edit a delta cannot carry takes the full reload, and the next save " +
        "tries the delta again whenever the running app can take one; an edit inside a memoised lambda " +
        "may install without re-running that memo.<br><br>" +
        "<b>Needs a relaunch:</b> the flag is read once when the app starts, so HotSwan terminates and " +
        "relaunches the simulator app when you change this and at every iOS Start. Nothing is silent " +
        "either way: with it off the reload says so by name and takes the full path.</html>"
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(iosNativeBlocksCheckbox, gbc)
    gbc.gridwidth = 1
    addHintLabel(panel, gbc, row++, "On by default, as is the dynamic-cache topology it needs — set hotswanIosDynamicCache=false in the project's gradle.properties to turn that off; with either half off the reload falls back and says why.")

    // Resident saves: the reasoning is on [HotSwanSettings.iosResidentSaves].
    iosResidentSavesCheckbox = JCheckBox(
      "iOS resident saves: compile only the changed files",
      settings.iosResidentSaves,
    ).apply {
      toolTipText = "<html>An iOS-only save first compiles <b>just the files you changed</b>, in a warm compiler, " +
        "against the build the app runs, instead of compiling the whole module in Gradle. An edit the instant " +
        "reload covers is pushed straight from that compile; anything else reaches the app through the " +
        "<b>reload delta</b>.<br><br>" +
        "<b>Needs:</b> the reload delta above, and one app build from Xcode with it on (that build keeps the " +
        "snapshot these saves compile against).<br><br>" +
        "<b>Never costs a save:</b> anything it cannot take is named in the log and the instant reload runs as " +
        "before, one Gradle invocation later.</html>"
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(iosResidentSavesCheckbox, gbc)
    gbc.gridwidth = 1
    addHintLabel(panel, gbc, row++, "On by default. If a save says there is no snapshot of the installed build yet, build the app once from Xcode.")

    // The reasoning is on [HotSwanSettings.gradleToolingApi].
    gradleToolingApiCheckbox = JCheckBox(
      "Launch Gradle through a kept connection (faster start)",
      settings.gradleToolingApi,
    ).apply {
      toolTipText = "<html>Each save's Gradle build goes through one <b>Tooling API connection</b> the IDE keeps open, " +
        "instead of starting a new <code>./gradlew</code> client every time (about a quarter second per save).<br><br>" +
        "<b>Never costs a save:</b> without the IDE's Gradle plugin, or when the connection cannot run a build, the " +
        "save spawns <code>./gradlew</code> as before and the log says so.</html>"
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(gradleToolingApiCheckbox, gbc)
    gbc.gridwidth = 1

    // Device Serial
    deviceSerialsField = JTextField(settings.deviceSerials, 30)
    // An empty field is not a broadcast: Start auto-detects the connected devices, selects them all and
    // writes them back here. See [singleAndroidTargetNotice] for what a reload then reaches.
    deviceSerialsField?.toolTipText = "<html>Comma-separated reload targets: ADB device serials, " +
      "<b>desktop</b>, and <b>iossim:&lt;UDID&gt;</b> simulators. HotSwan's device popup (the chips in " +
      "the tool window) writes this same field.<br><br>" +
      "<b>Leave empty</b> and Start auto-detects the connected ADB devices, selects them all and fills " +
      "this field in for you.<br><br>" +
      "<b>Android reloads ONE device per save</b> — the first serial here that is also in " +
      "<code>adb devices</code>; the others keep running the code they were last installed with. " +
      "Desktop and every selected <b>iossim:</b> simulator DO reload together in the same save.</html>"
    deviceSerialsField?.let { setPlaceholder(it, "auto-detect connected devices on Start") }
    addLabelAndField(panel, gbc, row++, "Device Serials:", deviceSerialsField!!)

    // No "Pre-warm Gradle daemon after IDE Run" control (`enableDaemonWarmUp`): Android has no daemon
    // pre-warm, and `PersistedSettingsHaveReadersTest` rejects a control no production code reads.

    // Auto-restart on build config change
    autoRestartOnBuildConfigCheckbox = JCheckBox("Auto-restart on build config change", settings.autoRestartOnBuildConfigChange).apply {
      toolTipText = "Automatically restart when build.gradle.kts, libs.versions.toml, or gradle.properties change"
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(autoRestartOnBuildConfigCheckbox, gbc)
    gbc.gridwidth = 1

    // Literal hot-patch fast path
    literalPatchingCheckbox = JCheckBox("Enable literal hot patching (fast path)", settings.literalPatching).apply {
      toolTipText = "<html>When enabled, edits that touch only literal constants " +
        "(<code>Text(\"...\")</code>, padding, color, font size) bypass Gradle and apply directly " +
        "to the device for sub-second feedback.<br><br>" +
        "Disable to always go through the normal Gradle compile path. To also remove the " +
        "runtime wrapper calls from bytecode, set <code>hotSwanCompiler { literalPatching.set(false) }</code> " +
        "in your <code>build.gradle.kts</code>.</html>"
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(literalPatchingCheckbox, gbc)
    gbc.gridwidth = 1

    // Custom Environment Variables
    customEnvVarsField = javax.swing.JTextArea(settings.customEnvVars, 3, 30).apply {
      toolTipText = "<html>Custom environment variables for Gradle processes (one per line).<br>" +
        "Format: <b>KEY=VALUE</b><br>" +
        "Example:<br><b>PATH=/usr/local/google-cloud-sdk/bin:\$PATH</b></html>"
      lineWrap = true
      wrapStyleWord = true
    }
    gbc.gridx = 0; gbc.gridy = row++; gbc.weightx = 0.0; gbc.fill = GridBagConstraints.NONE
    panel.add(JLabel("Environment Variables:"), gbc)
    gbc.gridx = 1; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.BOTH
    panel.add(javax.swing.JScrollPane(customEnvVarsField), gbc)
    addHintLabel(panel, gbc, row++, "One per line: KEY=VALUE (e.g. PATH=/opt/bin:\$PATH)")

    // ── Hot reload (module / port) section ──
    gbc.gridx = 0
    gbc.gridy = row++
    gbc.gridwidth = 2
    gbc.weightx = 1.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    gbc.insets = Insets(12, 8, 4, 8)
    panel.add(JSeparator(), gbc)
    gbc.insets = Insets(4, 8, 4, 8)
    gbc.gridwidth = 1

    gbc.gridx = 0; gbc.gridy = row++; gbc.gridwidth = 2; gbc.weightx = 1.0
    val hotReloadLabel = JLabel("Hot Reload")
    hotReloadLabel.font = hotReloadLabel.font.deriveFont(Font.BOLD, 13f)
    panel.add(hotReloadLabel, gbc)
    gbc.gridwidth = 1

    v2ModulePathField = JTextField(settings.v2GradleModulePath, 30).apply {
      toolTipText = "Gradle module the hotReload task runs on (e.g. :feature:home). Empty = auto-detect from the active editor file."
    }
    v2ModulePathField?.let { setPlaceholder(it, "auto-detect from active file (e.g. :feature:home)") }
    addLabelAndField(panel, gbc, row++, "Gradle module path:", v2ModulePathField!!)

    v2PortField = JTextField(settings.v2HotReloadPort.toString(), 30).apply {
      toolTipText = "Port the device's HotSwanV2Server listens on (default 8601). adb forward is issued before each push."
    }
    addLabelAndField(panel, gbc, row++, "Hot reload port:", v2PortField!!)

    // iOS entry module (full warm-restart leg). Auto-detected from the sources; this overrides an ambiguous
    // detection (several modules declare a Compose iOS entry).
    iosEntryModulePathField = JTextField(settings.iosEntryGradleModulePath, 30).apply {
      toolTipText = "<html>Module whose <b>iosMain</b> declares the Compose iOS entry " +
        "(<b>ComposeUIViewController { … }</b>), e.g. <b>:shared</b>.<br>The FULL iOS reload links its " +
        "framework from this module — a framework linked from a leaf module has no entry and the " +
        "simulator refuses it.<br>Leave empty to auto-detect; set it only if HotSwan reports the " +
        "detection as ambiguous.</html>"
    }
    iosEntryModulePathField?.let { setPlaceholder(it, "auto-detect (e.g. :shared)") }
    addLabelAndField(panel, gbc, row++, "iOS entry module path:", iosEntryModulePathField!!)

    // ── Snapshot section ──
    gbc.gridx = 0
    gbc.gridy = row++
    gbc.gridwidth = 2
    gbc.weightx = 1.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    gbc.insets = Insets(12, 8, 4, 8)
    panel.add(JSeparator(), gbc)
    gbc.insets = Insets(4, 8, 4, 8)
    gbc.gridwidth = 1

    gbc.gridx = 0
    gbc.gridy = row++
    gbc.gridwidth = 2
    gbc.weightx = 1.0
    val timelineLabel = JLabel("Snapshot")
    timelineLabel.font = timelineLabel.font.deriveFont(Font.BOLD, 13f)
    panel.add(timelineLabel, gbc)
    gbc.gridwidth = 1

    // Screenshot Format
    timelineScreenshotFormatCombo = JComboBox(arrayOf("PNG", "JPEG")).apply {
      selectedItem = settings.timelineScreenshotFormat
      toolTipText = "PNG: lossless, larger files. JPEG: smaller files, configurable quality."
      addActionListener { updateJpegQualityVisibility() }
    }
    addLabelAndField(panel, gbc, row++, "Screenshot Format:", timelineScreenshotFormatCombo!!)

    // JPEG Quality
    timelineJpegQualityLabel = JLabel("JPEG Quality:")
    timelineJpegQualityField = JTextField(settings.timelineJpegQuality.toString(), 30).apply {
      toolTipText = "1-100 (higher = better quality, larger files)"
    }
    val jpegRow = row++
    gbc.gridx = 0; gbc.gridy = jpegRow; gbc.weightx = 0.0; gbc.weighty = 0.0; gbc.fill = GridBagConstraints.NONE
    panel.add(timelineJpegQualityLabel, gbc)
    gbc.gridx = 1; gbc.weightx = 1.0; gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(timelineJpegQualityField, gbc)
    updateJpegQualityVisibility()

    // Screenshot Directory
    timelineScreenshotDirField = TextFieldWithBrowseButton().apply {
      text = settings.timelineScreenshotDir
      addActionListener {
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
          .withTitle("Select Screenshot Directory")
          .withDescription("Choose a directory to save snapshot screenshots")
        val chosen = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, null)
        if (chosen != null) text = chosen.path
      }
      textField.toolTipText = "Leave empty to keep screenshots in memory only"
    }
    addLabelAndBrowseField(panel, gbc, row++, "Screenshot Directory:", timelineScreenshotDirField!!)

    // Max Snapshots
    timelineMaxSnapshotsField = JTextField(settings.timelineMaxSnapshots.toString(), 30)
    timelineMaxSnapshotsField?.toolTipText = "Maximum number of snapshots to keep (FIFO)"
    addLabelAndField(panel, gbc, row++, "Max Snapshots:", timelineMaxSnapshotsField!!)

    // Capture Delay
    timelineCaptureDelayField = JTextField(settings.timelineCaptureDelayMs.toString(), 30)
    timelineCaptureDelayField?.toolTipText = "Delay before screenshot capture (ms)"
    addLabelAndField(panel, gbc, row++, "Capture Delay (ms):", timelineCaptureDelayField!!)

    // ── MCP section ──
    gbc.gridx = 0
    gbc.gridy = row++
    gbc.gridwidth = 2
    gbc.weightx = 1.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    gbc.insets = Insets(12, 8, 4, 8)
    panel.add(JSeparator(), gbc)
    gbc.insets = Insets(4, 8, 4, 8)
    gbc.gridwidth = 1

    gbc.gridx = 0
    gbc.gridy = row++
    gbc.gridwidth = 2
    gbc.weightx = 1.0
    val mcpLabel = JLabel("MCP Integration")
    mcpLabel.font = mcpLabel.font.deriveFont(Font.BOLD, 13f)
    panel.add(mcpLabel, gbc)
    gbc.gridwidth = 1

    val mcpButtonPanel = javax.swing.JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0))
    mcpButtonPanel.isOpaque = false
    mcpButtonPanel.add(JButton("Copy Global MCP Config").apply {
      toolTipText = "Copy global config (works with any project, configure once)"
      addActionListener { McpConfigHelper.copyGlobalToClipboard(project) }
    })
    mcpButtonPanel.add(JButton("Copy Project MCP Config").apply {
      toolTipText = "Copy per-project config (includes this project's path)"
      addActionListener { McpConfigHelper.copyToClipboard(project) }
    })
    gbc.gridx = 0
    gbc.gridy = row++
    gbc.gridwidth = 2
    gbc.weightx = 1.0
    gbc.fill = GridBagConstraints.NONE
    gbc.anchor = GridBagConstraints.WEST
    panel.add(mcpButtonPanel, gbc)
    gbc.fill = GridBagConstraints.HORIZONTAL
    gbc.gridwidth = 1

    // Spacer to push everything to the top
    gbc.gridx = 0
    gbc.gridy = row
    gbc.weighty = 1.0
    gbc.fill = GridBagConstraints.BOTH
    panel.add(JPanel(), gbc)

    // Run initial validation
    validateAppModulePath()
    validateAppPackageName()

    return panel
  }

  override fun isModified(): Boolean {
    return (appModulePathField?.text ?: "") != settings.appModulePath ||
      (appPackageNameField?.text ?: "") != settings.appPackageName ||
      (buildVariantField?.text ?: "") != settings.buildVariant ||
      (iosBundleIdField?.text ?: "") != settings.iosBundleId ||
      (iosDiagnosticsCheckbox?.isSelected ?: false) != settings.iosDiagnosticsLogging ||
      (iosNativeBlocksCheckbox?.isSelected ?: false) != settings.iosNativeBlocks ||
      (iosResidentSavesCheckbox?.isSelected ?: false) != settings.iosResidentSaves ||
      (gradleToolingApiCheckbox?.isSelected ?: false) != settings.gradleToolingApi ||
      (deviceSerialsField?.text ?: "") != settings.deviceSerials ||
      (autoRestartOnBuildConfigCheckbox?.isSelected ?: false) != settings.autoRestartOnBuildConfigChange ||
      (literalPatchingCheckbox?.isSelected ?: true) != settings.literalPatching ||
      (customEnvVarsField?.text ?: "") != settings.customEnvVars ||
      (v2ModulePathField?.text ?: "") != settings.v2GradleModulePath ||
      (iosEntryModulePathField?.text ?: "") != settings.iosEntryGradleModulePath ||
      (v2PortField?.text?.toIntOrNull() ?: 8601) != settings.v2HotReloadPort ||
      (timelineScreenshotFormatCombo?.selectedItem as? String ?: "PNG") != settings.timelineScreenshotFormat ||
      (timelineJpegQualityField?.text?.toIntOrNull() ?: 85) != settings.timelineJpegQuality ||
      (timelineScreenshotDirField?.text ?: "") != settings.timelineScreenshotDir ||
      (timelineMaxSnapshotsField?.text?.toIntOrNull() ?: 50) != settings.timelineMaxSnapshots ||
      (timelineCaptureDelayField?.text?.toLongOrNull() ?: 500L) != settings.timelineCaptureDelayMs
  }

  override fun apply() {
    // Captured before the writes below overwrite `settings.deviceSerials`; compared at the end.
    val previousDeviceSerials = settings.deviceSerials
    appModulePathField?.text?.let { settings.appModulePath = it }
    appPackageNameField?.text?.let { settings.appPackageName = it }
    buildVariantField?.text?.let { settings.buildVariant = it }
    iosBundleIdField?.text?.let { settings.iosBundleId = it }
    deviceSerialsField?.text?.let { settings.deviceSerials = it }
    autoRestartOnBuildConfigCheckbox?.isSelected?.let { settings.autoRestartOnBuildConfigChange = it }
    literalPatchingCheckbox?.isSelected?.let { settings.literalPatching = it }
    iosResidentSavesCheckbox?.isSelected?.let { settings.iosResidentSaves = it }
    gradleToolingApiCheckbox?.isSelected?.let { settings.gradleToolingApi = it }
    customEnvVarsField?.text?.let { settings.customEnvVars = it }
    v2ModulePathField?.text?.let { settings.v2GradleModulePath = it.trim() }
    iosEntryModulePathField?.text?.let { settings.iosEntryGradleModulePath = it.trim() }
    v2PortField?.text?.toIntOrNull()?.let { settings.v2HotReloadPort = it }
    (timelineScreenshotFormatCombo?.selectedItem as? String)?.let { settings.timelineScreenshotFormat = it }
    timelineJpegQualityField?.text?.toIntOrNull()?.let { settings.timelineJpegQuality = it.coerceIn(1, 100) }
    timelineScreenshotDirField?.text?.let { settings.timelineScreenshotDir = it }
    timelineMaxSnapshotsField?.text?.toIntOrNull()?.let { settings.timelineMaxSnapshots = it }
    timelineCaptureDelayField?.text?.toLongOrNull()?.let { settings.timelineCaptureDelayMs = it }
    // iOS diagnostics last and only on a real change: the flag is read once at app start, so applying it
    // relaunches the simulator app (async inside the service; this runs on the EDT). Both simulator-env
    // switches are applied together in one relaunch, since they live in the same app process and applying
    // one alone would clear the other (see `buildIosDiagRelaunchPlan`). Stored first, then applied.
    val wantedDiag = iosDiagnosticsCheckbox?.isSelected ?: settings.iosDiagnosticsLogging
    val wantedBlocks = iosNativeBlocksCheckbox?.isSelected ?: settings.iosNativeBlocks
    if (wantedDiag != settings.iosDiagnosticsLogging || wantedBlocks != settings.iosNativeBlocks) {
      settings.iosDiagnosticsLogging = wantedDiag
      settings.iosNativeBlocks = wantedBlocks
      runCatching {
        HotSwanService.getInstance(project).applyIosSimulatorEnvSettings(wantedDiag, wantedBlocks)
      }
    }
    // Re-point a running session at the new selection, as the tool window's device popup does; otherwise
    // screenshots and the single-Android reach notice keep naming deselected devices. Runs after the
    // writes so the service reads what was saved; `onDeviceSelectionChanged` is a no-op while idle and
    // forks nothing, so it is safe on the EDT.
    if (settings.deviceSerials != previousDeviceSerials) {
      runCatching { HotSwanService.getInstance(project).onDeviceSelectionChanged() }
    }
  }

  override fun reset() {
    appModulePathField?.apply { text = settings.appModulePath }
    appPackageNameField?.apply { text = settings.appPackageName }
    buildVariantField?.apply { text = settings.buildVariant }
    iosBundleIdField?.apply { text = settings.iosBundleId }
    iosDiagnosticsCheckbox?.isSelected = settings.iosDiagnosticsLogging
    iosNativeBlocksCheckbox?.isSelected = settings.iosNativeBlocks
    iosResidentSavesCheckbox?.isSelected = settings.iosResidentSaves
    gradleToolingApiCheckbox?.isSelected = settings.gradleToolingApi
    deviceSerialsField?.apply { text = settings.deviceSerials }
    autoRestartOnBuildConfigCheckbox?.isSelected = settings.autoRestartOnBuildConfigChange
    literalPatchingCheckbox?.isSelected = settings.literalPatching
    customEnvVarsField?.text = settings.customEnvVars
    v2ModulePathField?.apply { text = settings.v2GradleModulePath }
    iosEntryModulePathField?.apply { text = settings.iosEntryGradleModulePath }
    v2PortField?.apply { text = settings.v2HotReloadPort.toString() }
    timelineScreenshotFormatCombo?.selectedItem = settings.timelineScreenshotFormat
    timelineJpegQualityField?.apply { text = settings.timelineJpegQuality.toString() }
    timelineScreenshotDirField?.text = settings.timelineScreenshotDir
    timelineMaxSnapshotsField?.apply { text = settings.timelineMaxSnapshots.toString() }
    timelineCaptureDelayField?.apply { text = settings.timelineCaptureDelayMs.toString() }
    updateJpegQualityVisibility()
    validateAppModulePath()
    validateAppPackageName()
  }

  private fun updateJpegQualityVisibility() {
    val isJpeg = (timelineScreenshotFormatCombo?.selectedItem as? String) == "JPEG"
    timelineJpegQualityField?.isEnabled = isJpeg
    timelineJpegQualityLabel?.isEnabled = isJpeg
  }

  private fun validateAppModulePath() {
    val text = appModulePathField?.text ?: return
    appModulePathWarning?.apply {
      isVisible = text.isNotEmpty() && !text.startsWith(":")
      if (isVisible) {
        this.text = "Module path should start with ':' (e.g. :app)"
      }
    }
  }

  private fun validateAppPackageName() {
    val text = appPackageNameField?.text ?: return
    val packagePattern = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$")
    appPackageNameWarning?.apply {
      isVisible = text.isNotEmpty() && !packagePattern.matches(text)
      if (isVisible) {
        this.text = "Package name format looks invalid (expected e.g. com.example.app)"
      }
    }
  }

  private fun addLabelAndField(
    panel: JPanel,
    gbc: GridBagConstraints,
    row: Int,
    label: String,
    field: JTextField,
  ) {
    gbc.gridx = 0
    gbc.gridy = row
    gbc.weightx = 0.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.NONE
    panel.add(JLabel(label), gbc)

    gbc.gridx = 1
    gbc.weightx = 1.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(field, gbc)
  }

  private fun addLabelAndField(
    panel: JPanel,
    gbc: GridBagConstraints,
    row: Int,
    label: String,
    field: JComboBox<*>,
  ) {
    gbc.gridx = 0
    gbc.gridy = row
    gbc.weightx = 0.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.NONE
    panel.add(JLabel(label), gbc)

    gbc.gridx = 1
    gbc.weightx = 1.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(field, gbc)
  }

  private fun addLabelAndBrowseField(
    panel: JPanel,
    gbc: GridBagConstraints,
    row: Int,
    label: String,
    field: TextFieldWithBrowseButton,
  ) {
    gbc.gridx = 0
    gbc.gridy = row
    gbc.weightx = 0.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.NONE
    panel.add(JLabel(label), gbc)

    gbc.gridx = 1
    gbc.weightx = 1.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(field, gbc)
  }

  private fun addHintLabel(panel: JPanel, gbc: GridBagConstraints, row: Int, text: String) {
    gbc.gridx = 1
    gbc.gridy = row
    gbc.weightx = 1.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(JLabel(text).apply {
      foreground = JBColor.GRAY
      font = font.deriveFont(font.size2D - 2f)
    }, gbc)
  }

  private fun addWarningLabel(panel: JPanel, gbc: GridBagConstraints, row: Int, label: JLabel) {
    gbc.gridx = 1
    gbc.gridy = row
    gbc.weightx = 1.0
    gbc.weighty = 0.0
    gbc.fill = GridBagConstraints.HORIZONTAL
    panel.add(label, gbc)
  }

  private fun createWarningLabel(): JLabel {
    return JLabel().apply {
      foreground = JBColor(java.awt.Color(0xCC, 0x77, 0x00), java.awt.Color(0xE8, 0xA3, 0x40))
      font = font.deriveFont(font.size2D - 1f)
      isVisible = false
    }
  }

  private fun setPlaceholder(field: JTextField, placeholder: String) {
    field.putClientProperty("JTextField.placeholderText", placeholder)
  }
}

/** Simple listener that fires on any document change. */
private class SimpleDocumentListener(private val onChange: () -> Unit) :
  javax.swing.event.DocumentListener {
  override fun insertUpdate(e: javax.swing.event.DocumentEvent) = onChange()
  override fun removeUpdate(e: javax.swing.event.DocumentEvent) = onChange()
  override fun changedUpdate(e: javax.swing.event.DocumentEvent) = onChange()
}
