package com.akashic.shell

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

// 本地面板能做的全部原生动作；远程页面拿不到这个接口。
interface PanelHost {
    fun panelState(): String
    fun connect(address: String, autoConnect: Boolean)
    fun addServer(address: String)
    fun removeServer(address: String)
    fun probeServers()
    fun setAutoConnect(enabled: Boolean)
    fun finishSetup()
    fun closePanel()
    fun changeServer()
    fun retry()
    fun openSettings()
    fun requestNotificationPermission()
    fun openNotificationSettings()
    fun requestBatteryExemption()
    fun finishOnboarding(enable: Boolean)
    fun setNotifications(enable: Boolean)
    fun setPhoneUse(enable: Boolean)
    fun setForegroundControl(enable: Boolean)
    fun openAccessibilitySettings()
    fun openWirelessDebuggingSettings()
    fun openNotificationListenerSettings()
    fun openUsageAccessSettings()
    fun pairWirelessDebugging(code: String, portText: String)
    fun setNavHandleAssist(enable: Boolean)
    fun openAssistantSettings()
    fun setLocationTracking(enable: Boolean)
    fun requestLocationPermission()
    fun requestBackgroundLocationPermission()
    fun reportLocationNow()
    fun checkAppUpdate()
    fun installAppUpdate()
    fun openInstallPermissionSettings()
}

// JS 回调运行在 WebView 的桥线程上，这里统一切回主线程。
class PanelBridge(private val host: PanelHost) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface fun state(): String = host.panelState()
    @JavascriptInterface fun connect(address: String, autoConnect: Boolean) = post { host.connect(address, autoConnect) }
    @JavascriptInterface fun addServer(address: String) = post { host.addServer(address) }
    @JavascriptInterface fun removeServer(address: String) = post { host.removeServer(address) }
    @JavascriptInterface fun probeServers() = post { host.probeServers() }
    @JavascriptInterface fun setAutoConnect(enabled: Boolean) = post { host.setAutoConnect(enabled) }
    @JavascriptInterface fun finishSetup() = post { host.finishSetup() }
    @JavascriptInterface fun close() = post { host.closePanel() }
    @JavascriptInterface fun changeServer() = post { host.changeServer() }
    @JavascriptInterface fun retry() = post { host.retry() }
    @JavascriptInterface fun openSettings() = post { host.openSettings() }
    @JavascriptInterface fun requestNotificationPermission() = post { host.requestNotificationPermission() }
    @JavascriptInterface fun openNotificationSettings() = post { host.openNotificationSettings() }
    @JavascriptInterface fun requestBatteryExemption() = post { host.requestBatteryExemption() }
    @JavascriptInterface fun finishOnboarding(enable: Boolean) = post { host.finishOnboarding(enable) }
    @JavascriptInterface fun setNotifications(enable: Boolean) = post { host.setNotifications(enable) }
    @JavascriptInterface fun setPhoneUse(enable: Boolean) = post { host.setPhoneUse(enable) }
    @JavascriptInterface fun setForegroundControl(enable: Boolean) = post { host.setForegroundControl(enable) }
    @JavascriptInterface fun openAccessibilitySettings() = post { host.openAccessibilitySettings() }
    @JavascriptInterface fun openWirelessDebuggingSettings() = post { host.openWirelessDebuggingSettings() }
    @JavascriptInterface fun openNotificationListenerSettings() = post { host.openNotificationListenerSettings() }
    @JavascriptInterface fun openUsageAccessSettings() = post { host.openUsageAccessSettings() }
    @JavascriptInterface fun pairWirelessDebugging(code: String, portText: String) = post { host.pairWirelessDebugging(code, portText) }
    @JavascriptInterface fun setNavHandleAssist(enable: Boolean) = post { host.setNavHandleAssist(enable) }
    @JavascriptInterface fun openAssistantSettings() = post { host.openAssistantSettings() }
    @JavascriptInterface fun setLocationTracking(enable: Boolean) = post { host.setLocationTracking(enable) }
    @JavascriptInterface fun requestLocationPermission() = post { host.requestLocationPermission() }
    @JavascriptInterface fun requestBackgroundLocationPermission() = post { host.requestBackgroundLocationPermission() }
    @JavascriptInterface fun reportLocationNow() = post { host.reportLocationNow() }
    @JavascriptInterface fun checkAppUpdate() = post { host.checkAppUpdate() }
    @JavascriptInterface fun installAppUpdate() = post { host.installAppUpdate() }
    @JavascriptInterface fun openInstallPermissionSettings() = post { host.openInstallPermissionSettings() }

    private fun post(action: () -> Unit) {
        main.post(action)
    }
}
