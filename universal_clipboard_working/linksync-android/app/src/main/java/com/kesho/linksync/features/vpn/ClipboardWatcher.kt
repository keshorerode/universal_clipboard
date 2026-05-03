package com.kesho.linksync.features.vpn

import android.content.*
import android.os.*
import android.util.Log
import java.security.MessageDigest

/**
 * ClipboardWatcher monitors the system clipboard for changes.
 * Used inside the VpnService to capture copy events.
 */
class ClipboardWatcher(
    private val context: Context,
    private val onTextCopied: (String) -> Unit
) {
    private val TAG = "ClipboardWatcher"
    private val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private var lastSentHash = ""
    private var lastSentTime = 0L
    private val DEDUPE_WINDOW_MS = 2000L

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboardManager.primaryClip ?: return@OnPrimaryClipChangedListener
        
        // Skip hidden/sensitive contents if marked by other apps
        if (clip.description.hasMimeType("text/password")) return@OnPrimaryClipChangedListener

        val text = clip.getItemAt(0)?.text?.toString()?.trim() ?: return@OnPrimaryClipChangedListener
        if (text.isEmpty()) return@OnPrimaryClipChangedListener

        val now = System.currentTimeMillis()
        val currentHash = sha256(text)

        // Deduplicate using hash and time window
        if (currentHash == lastSentHash && (now - lastSentTime) < DEDUPE_WINDOW_MS) {
            return@OnPrimaryClipChangedListener
        }

        lastSentHash = currentHash
        lastSentTime = now

        Log.d(TAG, "📋 Clipboard change detected: ${currentHash.take(8)}")
        onTextCopied(text)
    }

    fun start() {
        Handler(Looper.getMainLooper()).post {
            clipboardManager.addPrimaryClipChangedListener(clipListener)
            Log.i(TAG, "Watching clipboard...")
        }
    }

    fun stop() {
        Handler(Looper.getMainLooper()).post {
            clipboardManager.removePrimaryClipChangedListener(clipListener)
            Log.i(TAG, "Stopped watching clipboard")
        }
    }

    private fun sha256(text: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
