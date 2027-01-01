package com.codex.mobile

import android.content.Context
import android.util.AttributeSet
import android.util.Base64
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import org.json.JSONObject

/**
 * WebView that accepts images inserted by the keyboard (clipboard panel,
 * screenshots, GIFs). Each image reaches the page as a normal "paste" event.
 */
class PasteWebView(context: Context, attrs: AttributeSet?) : WebView(context, attrs) {

    // May run on WebView's keyboard thread: do not call WebView methods here.
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        EditorInfoCompat.setContentMimeTypes(outAttrs, arrayOf("image/*"))
        val listener = InputConnectionCompat.OnCommitContentListener { content, flags, _ ->
            insertImage(content, flags)
        }
        @Suppress("DEPRECATION")
        return InputConnectionCompat.createWrapper(base, outAttrs, listener)
    }

    private fun insertImage(content: InputContentInfoCompat, flags: Int): Boolean {
        val needsPermission =
            flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
        if (needsPermission) {
            try {
                content.requestPermission()
            } catch (e: Exception) {
                Log.e(TAG, "No access to keyboard image", e)
                return false
            }
        }
        Thread {
            try {
                val uri = content.contentUri
                val mime = context.contentResolver.getType(uri)?.takeIf { it.startsWith("image/") }
                    ?: content.description.filterMimeTypes("image/*")?.firstOrNull()
                    ?: "image/png"
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("empty content")
                val data = Base64.encodeToString(bytes, Base64.NO_WRAP)
                post { pasteIntoPage(mime, data) }
            } catch (e: Exception) {
                Log.e(TAG, "Cannot read keyboard image", e)
            } finally {
                if (needsPermission) content.releasePermission()
            }
        }.start()
        return true
    }

    private fun pasteIntoPage(mime: String, data: String) {
        if (url?.startsWith("http://127.0.0.1:") != true) return
        evaluateJavascript("($PASTE_JS)(${JSONObject.quote(mime)},${JSONObject.quote(data)})", null)
    }

    private companion object {
        const val TAG = "PasteWebView"
        const val PASTE_JS = """function (mime, data) {
  var raw = atob(data), bytes = new Uint8Array(raw.length);
  for (var i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
  var ext = mime.split('/')[1].split('+')[0];
  var dt = new DataTransfer();
  dt.items.add(new File([bytes], 'imagine.' + ext, { type: mime }));
  (document.activeElement || document.body).dispatchEvent(
    new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));
}"""
    }
}
