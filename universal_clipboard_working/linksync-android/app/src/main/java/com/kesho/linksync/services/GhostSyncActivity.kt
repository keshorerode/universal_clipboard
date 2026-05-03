package com.kesho.linksync.services

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * An invisible "Ghost Activity" used exclusively for bypassing Android's background clipboard restrictions.
 * Android 10+ restricts background apps from reading the clipboard. By launching this transparent
 * activity, we momentarily acquire a foreground context, perform clipboard operations, and vanish.
 *
 * ⚡ FIX: On Android 15, background-launched translucent activities may never receive
 * onWindowFocusChanged(true). Moved clipboard logic to onResume() which is always called.
 * Uses a short delay to let the window settle before accessing the clipboard.
 */
class GhostSyncActivity : Activity() {
    companion object {
        const val EXTRA_ACTION = "action"
        const val ACTION_READ = "read"
        const val ACTION_WRITE = "write"
        const val EXTRA_CONTENT = "content"
        const val EXTRA_MIME = "mime"
        const val EXTRA_HASH = "hash"
        private const val TAG = "GhostSyncActivity"
    }

    private var hasProcessed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.getStringExtra(EXTRA_ACTION) ?: ACTION_READ
        Log.i(TAG, "👻 Ghost Activity launched. Action: $action")
    }

    override fun onResume() {
        super.onResume()
        if (hasProcessed) {
            // Already processed, just finish
            finish()
            overridePendingTransition(0, 0)
            return
        }

        // ⚡ FIX: Small delay to let the Activity fully surface as a foreground context.
        // On Android 15, clipboard access requires the calling context to be fully "resumed".
        Handler(Looper.getMainLooper()).postDelayed({
            processClipboard()
        }, 150)
    }

    /**
     * ⚡ FIX: Moved from onWindowFocusChanged to a direct call from onResume.
     * onWindowFocusChanged never fires on Android 15 for background-launched translucent activities.
     */
    private fun processClipboard() {
        hasProcessed = true
        try {
            val action = intent.getStringExtra(EXTRA_ACTION) ?: ACTION_READ
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager

            if (action == ACTION_WRITE) {
                val content = intent.getStringExtra(EXTRA_CONTENT) ?: ""
                val mime = intent.getStringExtra(EXTRA_MIME) ?: "text/plain"
                val hash = intent.getStringExtra(EXTRA_HASH) ?: ""

                if (content.isNotEmpty()) {
                    val clip = if (mime == "image/png") {
                        // Images are saved to cache by the service first
                        val uri = android.net.Uri.parse(content)
                        android.content.ClipData.newUri(contentResolver, "LinkSync", uri)
                    } else {
                        android.content.ClipData.newPlainText("LinkSync", content)
                    }

                    if (clip != null) {
                        clipboard.setPrimaryClip(clip)
                        Log.i(TAG, "👻 Silent Sync: Successfully wrote to clipboard (hash=${hash.take(8)})")
                    }
                } else {
                    Log.w(TAG, "👻 WRITE requested but content is empty")
                }
            } else {
                // Default Read Flow — used by GhostSyncActivity pulse for Phone→PC sync
                if (clipboard.hasPrimaryClip()) {
                    val clip = clipboard.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        // ⚡ FIX: Skip image clipboards — Samsung sets item.text to the URI string
                        // for screenshots, which would get sent as plain text and pasted as
                        // "content://..." on the PC. The MediaStore screenshot observer is the
                        // authoritative source for image sync.
                        val text = clip.getItemAt(0).text?.toString()
                        when {
                            clip.description.hasMimeType("image/*") -> {
                                Log.v(TAG, "👻 Skipping image clipboard — screenshot observer will handle it")
                            }
                            !text.isNullOrEmpty() && LinkSyncService.looksLikeBase64Image(text) -> {
                                // Samsung/Pixel: mime type is text/plain but content is raw base64 image bytes.
                                Log.v(TAG, "👻 Skipping base64 image content in text field — screenshot observer will handle it")
                            }
                            !text.isNullOrEmpty() -> {
                                Log.d(TAG, "👻 Grabbed clipboard: ${text.take(10)}...")
                                LinkSyncService.processLocalClipboard(text, force = false)
                            }
                        }
                    }
                } else {
                    Log.v(TAG, "👻 Clipboard is empty, nothing to read")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "👻 Failed to process clipboard: ${e.message}")
        }

        // Immediately terminate this transparent window
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // ⚡ FIX: Keep this as a fallback — if the window DOES gain focus and we haven't
        // processed yet, process now. This handles older Android versions where
        // onWindowFocusChanged fires normally.
        if (hasFocus && !hasProcessed) {
            Log.d(TAG, "👻 Window focus gained (fallback path)")
            processClipboard()
        }
    }
}
