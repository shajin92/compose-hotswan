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
package com.skydoves.compose.hotswan.preview

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.skydoves.compose.hotswan.HotSwanService
import com.skydoves.compose.hotswan.HotSwanSettings
import com.skydoves.compose.hotswan.IosUnsupportedFeature
import com.skydoves.compose.hotswan.LogEntry
import com.skydoves.compose.hotswan.iosUnsupportedFeatureRefusal
import com.skydoves.compose.hotswan.planReloadTargets


object PreviewLauncher {

  fun launch(project: Project, fqName: String, displayName: String) {
    // Preview is `adb shell am start` of the app's preview Activity; an iOS simulator has no adb, Activity
    // or preview entry point. Refuse an iOS-only session by name, and first, so the user is not sent to an
    // Android emulator that happens to be attached. See
    // [IosUnsupportedFeature.PREVIEW].
    val plan = planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials())
    iosUnsupportedFeatureRefusal(IosUnsupportedFeature.PREVIEW, plan)?.let { refusal ->
      HotSwanService.getInstance(project).addLogEntry(LogEntry(message = refusal, isWarning = true))
      NotificationGroupManager.getInstance()
        .getNotificationGroup("Compose HotSwan")
        ?.createNotification(refusal, NotificationType.WARNING)
        ?.notify(project)
      return
    }

    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)

    // Use existing bridge if available, otherwise create a temporary one for ADB access
    val bridge = service.deviceBridge
      ?: com.skydoves.compose.hotswan.device.DeviceBridge(project) {}

    val basePackageName = service.appPackageNameOrDetect()
    if (basePackageName.isEmpty()) {
      NotificationGroupManager.getInstance()
        .getNotificationGroup("Compose HotSwan")
        .createNotification(
          com.skydoves.compose.hotswan.AppIdDetection.UNKNOWN_REMEDY,
          NotificationType.WARNING,
        )
        .notify(project)
      return
    }

    // Check if app is running on device
    val devices = bridge.listDevices()
    if (devices.isEmpty()) {
      NotificationGroupManager.getInstance()
        .getNotificationGroup("Compose HotSwan")
        .createNotification(
          "No device connected. Connect a device and run the app first.",
          NotificationType.WARNING,
        )
        .notify(project)
      return
    }

    val serial = service.deviceBridges.entries.firstOrNull()?.key
      ?: devices.firstOrNull() ?: ""

    // Use the configured package name directly. Skip process check since
    // pidof/ps can fail to match when flavors or custom process names are used.
    // If the app isn't running, am start will fail and we handle it below.
    val packageName = basePackageName

    // Launch the preview Activity on device via ADB
    ApplicationManager.getApplication().executeOnPooledThread {
      try {
        val error = bridge.launchPreview(fqName, serial, packageName)
        if (error != null) {
          val message = if (error.contains("does not exist") || error.contains("not found")) {
            if (error.contains("HotSwanPreviewActivity") || error.contains("hotswan.dev")) {
              "Preview library not found. Check the setup guide: https://hotswan.dev/docs/preview"
            } else {
              "App is not running. Run the app from Android Studio first, then click the Preview button."
            }
          } else {
            "Preview launch failed: $error"
          }
          NotificationGroupManager.getInstance()
            .getNotificationGroup("Compose HotSwan")
            .createNotification(message, NotificationType.WARNING)
            .notify(project)
        }
      } catch (e: Exception) {
        NotificationGroupManager.getInstance()
          .getNotificationGroup("Compose HotSwan")
          .createNotification(
            "Preview launch failed: ${e.message}",
            NotificationType.ERROR,
          )
          .notify(project)
      }
    }
  }
}
