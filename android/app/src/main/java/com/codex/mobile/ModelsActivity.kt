package com.codex.mobile

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * "Modele locale" screen: install/start the built-in Ollama engine, browse a
 * catalog of coding models, download them with progress, delete them and
 * activate one for Codex + OpenClaw. UI is assets/models/index.html; all
 * Ollama traffic goes through Kotlin (no CORS issues with external hosts).
 */
class ModelsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RESULT = "result"
        const val RESULT_ACTIVATED = "activated"
        const val RESULT_ADVANCED = "advanced"
    }

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Native")
        web.loadUrl("file:///android_asset/models/index.html")
    }

    override fun onDestroy() {
        OllamaManager.cancelPull()
        super.onDestroy()
    }

    private fun js(fn: String, payload: Any) {
        val arg = JSONObject.quote(payload.toString())
        runOnUiThread { web.evaluateJavascript("window.AC && AC.$fn(JSON.parse($arg))", null) }
    }

    private fun bg(block: () -> Unit) = Thread {
        try { block() } catch (e: Exception) { js("onError", JSONObject().put("message", e.message ?: e.toString())) }
    }.start()

    private fun ramGb(): Double {
        val mi = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return mi.totalMem / 1_073_741_824.0
    }

    private fun stateJson(): JSONObject {
        val url = LlmSettings.ollamaUrl(this)
        val up = OllamaManager.isServerUp(url)
        val s = JSONObject()
            .put("ramGb", ramGb())
            .put("url", url)
            .put("builtIn", OllamaManager.usesBuiltIn(this))
            .put("engineInstalled", OllamaManager.isInstalled(this))
            .put("serverUp", up)
            .put("provider", LlmSettings.provider(this) ?: "")
            .put("activeModel", if (LlmSettings.isOllama(this)) LlmSettings.ollamaModel(this) else "")
            .put("ctx", LlmSettings.ollamaContext(this))
        if (up) s.put("installed", OllamaManager.listInstalled(url))
        return s
    }

    private fun finishWith(result: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, result))
        finish()
    }

    inner class Bridge {
        @JavascriptInterface
        fun refresh() = bg { js("onState", stateJson()) }

        @JavascriptInterface
        fun startEngine() = bg {
            val ctx = this@ModelsActivity
            if (!OllamaManager.usesBuiltIn(ctx)) {
                // Switch an external URL back to the built-in engine.
                LlmSettings.saveOllama(ctx, OllamaManager.LOCAL_URL, LlmSettings.ollamaModel(ctx), LlmSettings.ollamaContext(ctx))
            }
            val ok = OllamaManager.ensureRunning(ctx) { line -> js("onLog", JSONObject().put("line", line)) }
            if (!ok) js("onError", JSONObject().put("message",
                "Ollama nu a pornit. Verifică conexiunea la internet (prima instalare) și încearcă din nou."))
            js("onState", stateJson())
        }

        @JavascriptInterface
        fun pull(model: String) = bg {
            val url = LlmSettings.ollamaUrl(this@ModelsActivity)
            var last = 0L
            val err = OllamaManager.pull(url, model.trim()) { status, done, total ->
                val now = System.currentTimeMillis()
                if (now - last > 300 || status == "success") {
                    last = now
                    js("onPull", JSONObject().put("model", model).put("status", status)
                        .put("completed", done).put("total", total))
                }
            }
            js("onPullDone", JSONObject().put("model", model).put("error", err ?: ""))
            js("onState", stateJson())
        }

        @JavascriptInterface
        fun cancelPull() = OllamaManager.cancelPull()

        @JavascriptInterface
        fun remove(model: String) = bg {
            val err = OllamaManager.delete(LlmSettings.ollamaUrl(this@ModelsActivity), model)
            if (err != null) js("onError", JSONObject().put("message", "Nu am putut șterge: $err"))
            js("onState", stateJson())
        }

        @JavascriptInterface
        fun activate(model: String, ctxTokens: Int) {
            val ctx = this@ModelsActivity
            LlmSettings.saveOllama(ctx, LlmSettings.ollamaUrl(ctx), model, ctxTokens)
            runOnUiThread { finishWith(RESULT_ACTIVATED) }
        }

        @JavascriptInterface
        fun advanced() = runOnUiThread { finishWith(RESULT_ADVANCED) }

        @JavascriptInterface
        fun close() = runOnUiThread { finish() }
    }
}
