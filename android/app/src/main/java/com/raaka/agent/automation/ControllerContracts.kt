package com.raaka.agent.automation

import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.ActionResultPayload
import com.raaka.agent.data.ScreenStatePayload

/**
 * Phase 1 architecture contracts preserved for backward compatibility.
 * Phase 2 live implementations live in RaakaAccessibilityService, ScreenCaptureService,
 * AppManager, and AndroidController.
 */
interface AccessibilityControllerContract {
    fun isEnabled(): Boolean
    suspend fun getScreenState(): ScreenStatePayload
    suspend fun executeAction(request: ActionRequestPayload): ActionResultPayload
}

interface ScreenCaptureContract {
    fun hasSessionConsent(): Boolean
    suspend fun capturePngBase64(): String?
    fun release()
}

interface AppDiscoveryContract {
    suspend fun listLaunchablePackages(): List<Pair<String, String>>
    suspend fun openApp(packageName: String): Boolean
}
