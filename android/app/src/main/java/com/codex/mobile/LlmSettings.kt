package com.codex.mobile

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Persistent choice of LLM backend: OpenAI (original behaviour) or a local
 * Ollama server (e.g. Ollama running in Termux on the same phone, reachable
 * at http://127.0.0.1:11434, or on a PC in the same Wi-Fi network).
 */
object LlmSettings {

    const val PROVIDER_OPENAI = "openai"
    const val PROVIDER_OLLAMA = "ollama"

    const val DEFAULT_OLLAMA_URL = "http://127.0.0.1:11434"
    const val DEFAULT_OLLAMA_MODEL = "qwen2.5-coder:3b"
    const val DEFAULT_CONTEXT = 8192

    private const val PREFS = "llm_settings"
    private const val K_PROVIDER = "provider"
    private const val K_URL = "ollama_url"
    private const val K_MODEL = "ollama_model"
    private const val K_CTX = "ollama_ctx"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** null = user has not chosen yet (first run). */
    fun provider(ctx: Context): String? = prefs(ctx).getString(K_PROVIDER, null)

    fun isOllama(ctx: Context) = provider(ctx) == PROVIDER_OLLAMA

    fun ollamaUrl(ctx: Context): String =
        normalizeUrl(prefs(ctx).getString(K_URL, DEFAULT_OLLAMA_URL) ?: DEFAULT_OLLAMA_URL)

    fun ollamaModel(ctx: Context): String =
        prefs(ctx).getString(K_MODEL, DEFAULT_OLLAMA_MODEL) ?: DEFAULT_OLLAMA_MODEL

    fun ollamaContext(ctx: Context): Int = prefs(ctx).getInt(K_CTX, DEFAULT_CONTEXT)

    fun saveOpenAi(ctx: Context) {
        prefs(ctx).edit().putString(K_PROVIDER, PROVIDER_OPENAI).apply()
    }

    fun saveOllama(ctx: Context, url: String, model: String, contextTokens: Int) {
        prefs(ctx).edit()
            .putString(K_PROVIDER, PROVIDER_OLLAMA)
            .putString(K_URL, normalizeUrl(url))
            .putString(K_MODEL, model.trim())
            .putInt(K_CTX, contextTokens.coerceIn(2048, 131072))
            .apply()
    }

    /** Strip trailing slashes and a mistaken "/v1" suffix; add http:// if missing. */
    fun normalizeUrl(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (u.endsWith("/v1")) u = u.removeSuffix("/v1")
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        return u
    }

    /**
     * GET {url}/api/tags. Returns the installed model names, or throws with a
     * human-readable message. Must be called off the UI thread.
     */
    fun listOllamaModels(url: String): List<String> {
        val conn = URL("${normalizeUrl(url)}/api/tags").openConnection(java.net.Proxy.NO_PROXY)
            as HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 8000
        try {
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("Ollama a răspuns cu HTTP $code")
            val body = conn.inputStream.bufferedReader().readText()
            val arr = JSONObject(body).optJSONArray("models") ?: return emptyList()
            return (0 until arr.length()).mapNotNull {
                arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() }
            }
        } catch (e: java.io.IOException) {
            throw RuntimeException(
                "Nu mă pot conecta la Ollama pe ${normalizeUrl(url)}.\n" +
                    "Pornește-l în Termux cu: ollama serve"
            )
        } finally {
            conn.disconnect()
        }
    }
}
