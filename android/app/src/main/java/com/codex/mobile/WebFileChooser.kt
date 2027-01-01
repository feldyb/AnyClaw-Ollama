package com.codex.mobile

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File

/**
 * Opens the Android file picker or camera for <input type="file"> in a WebView.
 * Without this, WebView silently ignores such inputs. Create it before the
 * activity is started (it registers an activity result launcher).
 */
class WebFileChooser(private val activity: AppCompatActivity) {

    private var callback: ValueCallback<Array<Uri>>? = null
    private var cameraFile: File? = null
    private var cameraUri: Uri? = null

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { onResult(it) }

    fun show(
        newCallback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        finish(null) // WebView blocks later choosers until the old callback is answered
        callback = newCallback
        return try {
            launcher.launch(if (params.isCaptureEnabled) cameraIntent() else pickerIntent(params))
            true
        } catch (e: Exception) {
            Log.e("WebFileChooser", "Cannot open file chooser", e)
            finish(null)
            true
        }
    }

    private fun pickerIntent(params: WebChromeClient.FileChooserParams): Intent {
        val types = params.acceptTypes.orEmpty().map { it.trim() }.filter { it.contains('/') }
        val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = types.singleOrNull() ?: "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            putExtra(
                Intent.EXTRA_ALLOW_MULTIPLE,
                params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            )
        }
        return Intent.createChooser(pick, null)
    }

    private fun cameraIntent(): Intent {
        val dir = File(activity.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "foto-${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        cameraFile = file
        cameraUri = uri
        return Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun onResult(result: ActivityResult) {
        if (result.resultCode != Activity.RESULT_OK) return finish(null)
        val photo = cameraUri
        if (photo != null) {
            return finish(if ((cameraFile?.length() ?: 0L) > 0L) arrayOf(photo) else null)
        }
        val clip = result.data?.clipData
        val uris = if (clip != null && clip.itemCount > 0) {
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        } else {
            listOfNotNull(result.data?.data)
        }
        finish(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private fun finish(uris: Array<Uri>?) {
        val cb = callback
        callback = null
        cameraFile = null
        cameraUri = null
        cb?.onReceiveValue(uris)
    }
}
