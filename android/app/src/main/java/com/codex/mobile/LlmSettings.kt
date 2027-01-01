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

    /** Agents send several thousand tokens before the first message. */
    const val MIN_CONTEXT = 8192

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

    fun ollamaContext(ctx: Context): Int =
        prefs(ctx).getInt(K_CTX, DEFAULT_CONTEXT).coerceAtLeast(MIN_CONTEXT)

    // ── Per-agent provider ("codex", "openclaw") ──────────────────────────
    const val AGENT_CODEX = "codex"
    const val AGENT_OPENCLAW = "openclaw"

    /** ollama | openai-login | openai-key | openrouter */
    const val P_OLLAMA = "ollama"
    const val P_OPENAI_LOGIN = "openai-login"
    const val P_OPENAI_KEY = "openai-key"
    const val P_OPENROUTER = "openrouter"
    val ALL_PROVIDERS = listOf(P_OLLAMA, P_OPENAI_LOGIN, P_OPENAI_KEY, P_OPENROUTER)

    const val DEFAULT_OPENROUTER_MODEL = "qwen/qwen3-coder"
    const val DEFAULT_OPENAI_MODEL = "gpt-5.1-codex-mini"

    fun agentProvider(ctx: Context, agent: String): String {
        val v = prefs(ctx).getString("provider_$agent", null)
        if (v != null && v in ALL_PROVIDERS) return v
        // Migrate the old single choice.
        return when (provider(ctx)) {
            PROVIDER_OPENAI -> P_OPENAI_LOGIN
            else -> P_OLLAMA
        }
    }

    fun setAgentProvider(ctx: Context, agent: String, p: String) {
        require(p in ALL_PROVIDERS)
        prefs(ctx).edit().putString("provider_$agent", p).apply()
    }

    fun usesOllama(ctx: Context, agent: String) = agentProvider(ctx, agent) == P_OLLAMA
    fun anyUsesOllama(ctx: Context) = usesOllama(ctx, AGENT_CODEX) || usesOllama(ctx, AGENT_OPENCLAW)

    fun openaiKey(ctx: Context) = prefs(ctx).getString("openai_key", "") ?: ""
    fun openrouterKey(ctx: Context) = prefs(ctx).getString("openrouter_key", "") ?: ""
    fun openrouterModel(ctx: Context) =
        (prefs(ctx).getString("openrouter_model", "") ?: "").ifBlank { DEFAULT_OPENROUTER_MODEL }
    fun openaiModel(ctx: Context) =
        (prefs(ctx).getString("openai_model", "") ?: "").ifBlank { DEFAULT_OPENAI_MODEL }

    fun saveKeys(ctx: Context, openaiKey: String?, openrouterKey: String?, openrouterModel: String?, openaiModel: String?) {
        val e = prefs(ctx).edit()
        openaiKey?.let { e.putString("openai_key", it.trim()) }
        openrouterKey?.let { e.putString("openrouter_key", it.trim()) }
        openrouterModel?.let { e.putString("openrouter_model", it.trim()) }
        openaiModel?.let { e.putString("openai_model", it.trim()) }
        e.apply()
    }

    /** Model label shown on the dashboard for an agent. */
    fun modelLabel(ctx: Context, agent: String): String = when (agentProvider(ctx, agent)) {
        P_OLLAMA -> ollamaModel(ctx)
        P_OPENROUTER -> openrouterModel(ctx)
        P_OPENAI_KEY -> openaiModel(ctx)
        else -> if (agent == AGENT_CODEX) "implicit (cont ChatGPT)" else "openai-codex/gpt-5.3-codex"
    }

    fun saveOpenAi(ctx: Context) {
        prefs(ctx).edit().putString(K_PROVIDER, PROVIDER_OPENAI).apply()
    }

    fun saveOllama(ctx: Context, url: String, model: String, contextTokens: Int) {
        prefs(ctx).edit()
            .putString(K_PROVIDER, PROVIDER_OLLAMA)
            .putString(K_URL, normalizeUrl(url))
            .putString(K_MODEL, model.trim())
            .putInt(K_CTX, contextTokens.coerceIn(MIN_CONTEXT, 131072))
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
