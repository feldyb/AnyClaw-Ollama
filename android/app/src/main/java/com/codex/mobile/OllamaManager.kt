package com.codex.mobile

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * Ollama built into AnyClaw: installs the Termux `ollama` package into the
 * app's own Linux prefix, runs `ollama serve` as a child process and talks to
 * its HTTP API (list / pull with progress / delete). No Termux app needed.
 *
 * All network/process calls block: call them off the UI thread.
 */
object OllamaManager {

    private const val TAG = "OllamaManager"
    const val LOCAL_URL = "http://127.0.0.1:11434"

    @Volatile private var serveProcess: Process? = null
    /** Context size our running server was started with. */
    @Volatile private var serveContext = 0
    @Volatile private var activePull: HttpURLConnection? = null

    private fun bin(ctx: Context) = File(BootstrapInstaller.getPaths(ctx).prefixDir, "bin/ollama")

    fun isInstalled(ctx: Context) = bin(ctx).exists()

    /** True when the configured URL is this phone (so we may start our own server). */
    fun usesBuiltIn(ctx: Context): Boolean {
        val u = LlmSettings.ollamaUrl(ctx)
        return u == LOCAL_URL || u == "http://localhost:11434"
    }

    /** Download the Termux `ollama` package (+ its dependencies) into the prefix. */
    fun install(ctx: Context, onProgress: (String) -> Unit): Boolean {
        val sm = CodexServerManager(ctx)
        val prefix = BootstrapInstaller.getPaths(ctx).prefixDir
        val termuxPrefix = "/data/data/com.termux/files/usr"
        onProgress("Descarc Ollama (pachet Termux)…")
        val cmd = """
            cd $prefix/tmp &&
            apt-get update --allow-insecure-repositories 2>&1;
            DEPS=${'$'}(apt-cache depends ollama 2>/dev/null | awk '/Depends:/{print ${'$'}2}' | tr -d '<>' | tr '\n' ' ');
            echo "Dependențe: ${'$'}DEPS";
            apt-get download --allow-unauthenticated ollama ${'$'}DEPS 2>&1;
            mkdir -p _ollama_stage &&
            for deb in *.deb; do
                [ -f "${'$'}deb" ] && echo "Extrag ${'$'}deb" && dpkg-deb -x "${'$'}deb" _ollama_stage/ 2>&1
            done &&
            if [ -d "_ollama_stage$termuxPrefix" ]; then
                cp -a _ollama_stage$termuxPrefix/* "$prefix/" 2>&1
            elif [ -d "_ollama_stage/usr" ]; then
                cp -a _ollama_stage/usr/* "$prefix/" 2>&1
            fi;
            chmod 700 "$prefix/bin/ollama" 2>/dev/null;
            rm -rf _ollama_stage *.deb 2>/dev/null;
            "$prefix/bin/ollama" --version 2>&1
        """.trimIndent()
        val code = sm.runInPrefix(cmd, onOutput = onProgress)
        Log.i(TAG, "ollama install exit=$code installed=${isInstalled(ctx)}")
        return isInstalled(ctx)
    }

    fun isServerUp(url: String): Boolean = try {
        val c = open("$url/api/version", "GET", 1500, 2000)
        val ok = c.responseCode == 200
        c.disconnect(); ok
    } catch (_: Exception) { false }

    /**
     * Kill every Ollama process of this app, including one that outlived a
     * previous app run. Other apps' processes (e.g. Termux) are not visible here.
     */
    private fun killOwnServers() {
        stop()
        File("/proc").listFiles { f -> f.name.all(Char::isDigit) }?.forEach { dir ->
            val cmd = try { File(dir, "cmdline").readText().split('\u0000') } catch (_: Exception) { return@forEach }
            if (cmd.first().endsWith("/ollama") && cmd.drop(1).any { it == "serve" || it == "runner" }) {
                android.os.Process.killProcess(dir.name.toInt())
            }
        }
    }

    /**
     * Start `ollama serve` if it is ours to run. The context size is fixed when
     * the server starts, so restart it when the chosen size is different.
     */
    @Synchronized
    fun ensureRunning(ctx: Context, onProgress: (String) -> Unit = {}): Boolean {
        val url = LlmSettings.ollamaUrl(ctx)
        if (!usesBuiltIn(ctx)) return isServerUp(url)
        val contextTokens = LlmSettings.ollamaContext(ctx)
        if (isServerUp(url)) {
            if (serveProcess != null && serveContext == contextTokens) return true
            killOwnServers()
            for (i in 1..20) {
                if (!isServerUp(url)) break
                Thread.sleep(250)
            }
            if (isServerUp(url)) return true // another app's server, not ours to restart
        }
        if (!isInstalled(ctx) && !install(ctx, onProgress)) return false

        onProgress("Pornesc Ollama…")
        val paths = BootstrapInstaller.getPaths(ctx)
        val env = CodexServerManager(ctx).buildEnvironment(paths).toMutableMap()
        env["OLLAMA_HOST"] = "127.0.0.1:11434"
        env["OLLAMA_MODELS"] = File(paths.homeDir, ".ollama/models").absolutePath
        // Without this Ollama uses 4096 and rejects the agents' requests.
        env["OLLAMA_CONTEXT_LENGTH"] = contextTokens.toString()
        // Half the memory for the context, so larger sizes fit on a phone.
        env["OLLAMA_FLASH_ATTENTION"] = "1"
        env["OLLAMA_KV_CACHE_TYPE"] = "q8_0"
        env["OLLAMA_KEEP_ALIVE"] = "15m"
        env["OLLAMA_NUM_PARALLEL"] = "1"
        env["OLLAMA_MAX_LOADED_MODELS"] = "1"
        env["OLLAMA_ORIGINS"] = "*"

        val pb = ProcessBuilder(bin(ctx).absolutePath, "serve")
        pb.environment().clear()
        pb.environment().putAll(env)
        pb.directory(File(paths.homeDir))
        pb.redirectErrorStream(true)
        pb.redirectOutput(File(paths.homeDir, "ollama.log"))
        serveProcess = pb.start()
        serveContext = contextTokens

        repeat(40) {
            Thread.sleep(500)
            if (isServerUp(url)) return true
        }
        Log.e(TAG, "ollama serve did not come up; see ~/ollama.log")
        return false
    }

    fun stop() {
        serveProcess?.destroy()
        serveProcess = null
    }

    /** JSON array of installed models: [{name, size}] */
    fun listInstalled(url: String): JSONArray {
        val c = open("$url/api/tags", "GET", 3000, 8000)
        try {
            val body = c.inputStream.bufferedReader().readText()
            val src = JSONObject(body).optJSONArray("models") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until src.length()) {
                val m = src.getJSONObject(i)
                out.put(JSONObject().put("name", m.optString("name")).put("size", m.optLong("size")))
            }
            return out
        } finally { c.disconnect() }
    }

    /**
     * POST /api/pull with streaming. [onProgress] gets (status, completed, total).
     * Returns null on success, or an error message.
     */
    fun pull(url: String, model: String, onProgress: (String, Long, Long) -> Unit): String? {
        val c = open("$url/api/pull", "POST", 5000, 0)
        activePull = c
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use {
                it.write(JSONObject().put("model", model).put("stream", true).toString().toByteArray())
            }
            if (c.responseCode != 200) {
                return "HTTP ${c.responseCode}: " + (c.errorStream?.bufferedReader()?.readText() ?: "")
            }
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    val j = JSONObject(line)
                    if (j.has("error")) return j.getString("error")
                    onProgress(j.optString("status"), j.optLong("completed"), j.optLong("total"))
                }
            }
            return null
        } catch (e: Exception) {
            return if (activePull == null) "Descărcare oprită" else (e.message ?: e.toString())
        } finally {
            activePull = null
            c.disconnect()
        }
    }

    fun cancelPull() {
        val c = activePull
        activePull = null
        try { c?.disconnect() } catch (_: Exception) { }
    }

    fun delete(url: String, model: String): String? {
        val c = open("$url/api/delete", "DELETE", 3000, 15000)
        return try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("model", model).toString().toByteArray()) }
            if (c.responseCode == 200) null else "HTTP ${c.responseCode}"
        } catch (e: Exception) { e.message } finally { c.disconnect() }
    }

    private fun open(url: String, method: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val c = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = connectMs
        c.readTimeout = readMs
        return c
    }
}
