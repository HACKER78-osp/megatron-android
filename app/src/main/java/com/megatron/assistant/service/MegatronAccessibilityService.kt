package com.megatron.assistant.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class MegatronAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Only acts on explicit owner commands; never logs or uploads screen content.
    }

    override fun onInterrupt() {
        // Cleanly release resources on interrupt
    }
}
