package com.kesho.linksync.services

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.launch

class LinkSyncAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "LinkSyncAccessibility"
        private var instance: LinkSyncAccessibilityService? = null

        /**
         * Master switch for clipboard capture via Accessibility events.
         * When false, the service still handles injectText() for PC→Phone text injection,
         * but does NOT read the clipboard on UI events.
         * The GhostSyncActivity pulse is used for Phone→PC clipboard sync instead.
         */
        private const val CLIPBOARD_CAPTURE_ENABLED = false

        /**
         * Attempts to inject text into the currently focused input field.
         * Returns true if injection was successful.
         * NOTE: This is independent of CLIPBOARD_CAPTURE_ENABLED and always works.
         */
        fun injectText(text: String): Boolean {
            val service = instance ?: run {
                Log.w(TAG, "Service instance is null. Is LinkSync enabled in Accessibility Settings?")
                return false
            }
            
            // Priority 1: Search for traditionally focused input field
            val rootNode = service.rootInActiveWindow
            var targetNode = rootNode?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            
            // Priority 2: If no focus, search actively for any editable node in current window
            if (targetNode == null && rootNode != null) {
                targetNode = findEditableNode(rootNode)
            }

            return if (targetNode != null) {
                Log.d(TAG, "Target node found: ${targetNode.className}")
                val arguments = Bundle()
                arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                
                // Try direct set text
                var success = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
                
                // Fallback: try to just focus and then global paste if SET_TEXT failed
                if (!success) {
                    targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    // GLOBAL_ACTION_PASTE is 9
                    success = service.performGlobalAction(9)
                }

                if (success) {
                    Log.i(TAG, "✅ Successfully injected text into target field")
                } else {
                    Log.w(TAG, "❌ All injection methods failed node=${targetNode.className}")
                }
                success
            } else {
                Log.w(TAG, "⚠️ No editable field found in active window. Ensure an input is focused.")
                // Last ditch effort: Try global paste anyway, maybe something has "hidden" focus
                service.performGlobalAction(9) // GLOBAL_ACTION_PASTE
            }
        }

        private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isEditable && node.isFocused) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findEditableNode(child)
                if (found != null) return found
            }
            // Second pass: any editable even if not focused (risky but better than nothing)
            if (node.isEditable) return node
            return null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "🔴🔴 ACCESSIBILITY CONNECTED 🔴🔴")
        Log.i(TAG, "LinkSync Accessibility Service is now active and monitoring for events.")
        Log.i(TAG, "📋 Clipboard capture via Accessibility: ${if (CLIPBOARD_CAPTURE_ENABLED) "ENABLED" else "DISABLED (using GhostSyncActivity pulse instead)"}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // ⚡ Clipboard capture is disabled — GhostSyncActivity pulse is used instead.
        // Set CLIPBOARD_CAPTURE_ENABLED = true to re-enable.
        if (!CLIPBOARD_CAPTURE_ENABLED) return

        val type = event?.eventType ?: return
        
        // 📋 Direct Clipboard Sync Trigger
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || 
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            type == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_SELECTED ||
            type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            
            // Log interaction but use verbose for noise reduction
            Log.v(TAG, "[ACCESSIBILITY] Interaction detected (${AccessibilityEvent.eventTypeToString(type)})")
            
            // On Android 15+, the clipboard update might be slightly delayed.
            // We'll perform up to 3 attempts with small delays to capture the correct content.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                
                var success = false
                var attempts = 0
                while (!success && attempts < 3) {
                    if (clipboard.hasPrimaryClip()) {
                        val clip = clipboard.primaryClip
                        if (clip != null && clip.itemCount > 0) {
                            val text = clip.getItemAt(0).text?.toString() ?: ""
                            if (text.isNotEmpty()) {
                                Log.i(TAG, "[ACCESSIBILITY] 📋 Captured clipboard: ${text.take(15)}...")
                                LinkSyncService.processLocalClipboard(text)
                                success = true
                            }
                        }
                    }
                    if (!success) {
                        attempts++
                        // Wait another 200ms before next attempt if it's empty
                        Thread.sleep(200) 
                    }
                }
            }, 300) // Initial 300ms delay after interaction
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "LinkSync Accessibility Service interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
    }
}
