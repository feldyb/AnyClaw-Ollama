package com.codex.mobile

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * Setup installs the Linux environment once, then shows the AnyClaw home
 * screen (assets/dashboard). Each agent (Codex, OpenClaw) is started from its
 * card with a provider chosen at Start time: Ollama (local), OpenAI account,
 * OpenAI API key or OpenRouter. No sign-in is required unless the chosen
 * provider needs one.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CodexMainActivity"
        private const val DASHBOARD_URL = "file:///android_asset/dashboard/index.html"
        private const val TERMINAL_URL = "file:///android_asset/terminal/index.html"
        private const val PREFS = "anyclaw_setup"
    }

    private lateinit var webView: WebView
    private lateinit var loadingOverlay: View
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var serverManager: CodexServerManager

    @Volatile private var setupDone = false
    @Volatile private var busyAgent: String? = null
    @Volatile private var terminalProc: Process? = null

    private val modelsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        when (res.data?.getStringExtra(ModelsActivity.EXTRA_RESULT)) {
            ModelsActivity.RESULT_ADVANCED -> showOllamaUrlDialog()
            ModelsActivity.RESULT_ACTIVATED -> useActivatedModel()
            else -> pushState()
        }
    }

    private val fileChooser = WebFileChooser(this)

    /**
     * A model was activated in "Modele locale": preselect Ollama for Codex and
     * stop a running Codex, which would otherwise keep the previous model.
     */
    private fun useActivatedModel() {
        LlmSettings.setAgentProvider(this, LlmSettings.AGENT_CODEX, LlmSettings.P_OLLAMA)
        Thread {
            serverManager.stopCodexServer()
            pushState()
        }.start()
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        statusText = findViewById(R.id.statusText)
        statusDetail = findViewById(R.id.statusDetail)
        progressBar = findViewById(R.id.progressBar)

        serverManager = CodexServerManager(this)

        requestBatteryOptimizationExemption()
        startForegroundService()
        setupWebView()
        startSetupFlow()
    }

    override fun onDestroy() {
        super.onDestroy()
        terminalProc?.destroy()
        serverManager.stopServer()
        OllamaManager.stop()
        stopService(Intent(this, CodexForegroundService::class.java))
    }

    @Deprecated("Use onBackPressedDispatcher")
    override fun onBackPressed() {
        val url = webView.url ?: ""
        when {
            webView.canGoBack() && !url.startsWith(DASHBOARD_URL) -> webView.goBack()
            setupDone && !url.startsWith(DASHBOARD_URL) -> showDashboard()
            else -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        try {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (e: Exception) {
            Log.w(TAG, "Could not request battery optimization exemption: ${e.message}")
        }
    }

    private fun startForegroundService() {
        val intent = Intent(this, CodexForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true // only for file:///android_asset pages
            setSupportZoom(false)
        }
        webView.addJavascriptInterface(Bridge(), "AnyClawNative")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = false
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (url.startsWith("http://127.0.0.1")) view.evaluateJavascript(HOME_BUTTON_JS, null)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                Log.d(TAG, "[WebView] ${msg.sourceId()}:${msg.lineNumber()} ${msg.message()}")
                return true
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: WebChromeClient.FileChooserParams
            ): Boolean = fileChooser.show(callback, params)
        }
    }

    // ── One-time environment setup ───────────────────────────────────────────

    private fun startSetupFlow() {
        showLoading(true)
        setStatus("Pornesc…")
        Thread {
            try {
                runSetup()
                setupDone = true
                runOnUiThread { showDashboard() }
            } catch (e: Exception) {
                Log.e(TAG, "Setup failed", e)
                runOnUiThread { showError(e.message ?: "Eroare necunoscută") }
            }
        }.start()
    }

    private fun runSetup() {
        if (!BootstrapInstaller.isBootstrapInstalled(this)) {
            updateStatus("Extrag mediul Linux…")
            BootstrapInstaller.install(this) { msg -> updateStatus(msg) }
        }

        if (!serverManager.isProotInstalled()) {
            updateStatus("Instalez proot…")
            if (!serverManager.installProot { updateDetail(it) }) throw RuntimeException("Failed to install proot")
        }

        if (!serverManager.isNodeInstalled()) {
            updateStatus("Instalez Node.js (prima pornire)…", "Poate dura câteva minute")
            if (!serverManager.installNode { updateDetail(it) }) throw RuntimeException("Failed to install Node.js")
        }
        if (!serverManager.repairNodeIfBroken { updateDetail(it) }) {
            throw RuntimeException("Node.js nu pornește pe acest telefon:\n" + serverManager.nodeDiagnostics())
        }
        updateStatus("Node.js gata", serverManager.nodeDiagnostics().replace('\n', ' '))

        if (!serverManager.isPythonInstalled()) {
            updateStatus("Instalez Python…")
            if (!serverManager.installPython { updateDetail(it) }) Log.w(TAG, "Python install failed")
        }

        serverManager.ensureBionicCompat()

        // OpenClaw is big: try once automatically, later only from its card.
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (!serverManager.isOpenClawInstalled() && !prefs.getBoolean("openclaw_tried", false)) {
            prefs.edit().putBoolean("openclaw_tried", true).apply()
            installOpenClawNow()
        }

        if (!serverManager.isCodexInstalled()) {
            updateStatus("Instalez Codex…")
            if (!serverManager.installCodex { updateDetail(it) }) throw RuntimeException("Failed to install Codex")
        }
        serverManager.ensureCodexWrapperScript()

        updateStatus("Actualizez interfața…")
        serverManager.installServerBundle { updateDetail(it) }

        if (!serverManager.isPlatformBinaryInstalled()) {
            updateStatus("Instalez binarul Codex…")
            if (!serverManager.installPlatformBinary { updateDetail(it) }) {
                throw RuntimeException("Failed to install Codex platform binary")
            }
        }

        serverManager.ensureDefaultWorkspace()

        updateStatus("Pornesc proxy-ul de rețea…")
        if (!serverManager.startProxy()) throw RuntimeException("Failed to start network proxy")
    }

    private fun installOpenClawNow(): Boolean {
        updateStatus("Instalez dependențe OpenClaw…")
        serverManager.installOpenClawDeps { updateDetail(it) }
        updateStatus("Instalez OpenClaw…", "Poate dura câteva minute")
        val ok = serverManager.installOpenClaw { updateDetail(it) }
        if (!ok) Log.w(TAG, "OpenClaw install failed")
        return ok
    }

    // ── Dashboard ──────────────────────────────────────────────────────────

    private fun showDashboard() {
        showLoading(false)
        webView.visibility = View.VISIBLE
        webView.loadUrl(DASHBOARD_URL)
    }

    private fun js(fn: String, payload: Any) {
        val arg = JSONObject.quote(payload.toString())
        runOnUiThread { webView.evaluateJavascript("window.AC && AC.$fn && AC.$fn(JSON.parse($arg))", null) }
    }

    private fun progress(agent: String, msg: String) {
        remember("[$agent] $msg")
        js("onProgress", JSONObject().put("agent", agent).put("msg", msg))
    }

    private fun stateJson(): JSONObject {
        val c = LlmSettings.AGENT_CODEX
        val o = LlmSettings.AGENT_OPENCLAW
        val ollamaUrl = LlmSettings.ollamaUrl(this)
        return JSONObject()
            .put("busy", busyAgent ?: "")
            .put("codex", JSONObject()
                .put("running", serverManager.isRunning)
                .put("provider", LlmSettings.agentProvider(this, c))
                .put("model", LlmSettings.modelLabel(this, c)))
            .put("openclaw", JSONObject()
                .put("installed", serverManager.isOpenClawInstalled())
                .put("running", serverManager.isOpenClawRunning())
                .put("provider", LlmSettings.agentProvider(this, o))
                .put("model", LlmSettings.modelLabel(this, o)))
            .put("ollama", JSONObject()
                .put("url", ollamaUrl)
                .put("up", OllamaManager.isServerUp(ollamaUrl))
                .put("model", LlmSettings.ollamaModel(this)))
            .put("settings", JSONObject()
                .put("hasOpenaiKey", LlmSettings.openaiKey(this).isNotBlank())
                .put("hasOpenrouterKey", LlmSettings.openrouterKey(this).isNotBlank())
                .put("openrouterModel", LlmSettings.openrouterModel(this))
                .put("openaiModel", LlmSettings.openaiModel(this)))
    }

    private fun pushState() = Thread {
        try { js("onState", stateJson()) } catch (e: Exception) { Log.w(TAG, "state: ${e.message}") }
    }.start()

    private fun bg(agent: String, block: () -> Unit) {
        if (busyAgent != null) {
            js("onError", JSONObject().put("agent", agent).put("message", "Așteaptă: ${busyAgent} pornește încă."))
            return
        }
        busyAgent = agent
        pushState()
        Thread {
            try {
                block()
            } catch (e: Exception) {
                Log.e(TAG, "$agent failed", e)
                val tail = synchronized(logTail) { logTail.toList().takeLast(8).joinToString("\n") }
                js("onError", JSONObject().put("agent", agent).put("message", e.message ?: e.toString()).put("log", tail))
            } finally {
                busyAgent = null
                pushState()
            }
        }.start()
    }

    /** Validates the provider for an agent and makes sure its backend is ready. */
    private fun prepareProvider(agent: String, provider: String) {
        LlmSettings.setAgentProvider(this, agent, provider)
        when (provider) {
            LlmSettings.P_OPENROUTER -> if (LlmSettings.openrouterKey(this).isBlank())
                throw RuntimeException("Pune cheia OpenRouter în Setări provideri.")
            LlmSettings.P_OPENAI_KEY -> if (LlmSettings.openaiKey(this).isBlank())
                throw RuntimeException("Pune cheia OpenAI în Setări provideri.")
            LlmSettings.P_OLLAMA -> {
                progress(agent, "Pornesc Ollama…")
                if (!OllamaManager.ensureRunning(this) { progress(agent, it) }) {
                    throw RuntimeException("Ollama nu rulează la ${LlmSettings.ollamaUrl(this)}. Deschide „Modele locale”.")
                }
                val model = LlmSettings.ollamaModel(this)
                val models = LlmSettings.listOllamaModels(LlmSettings.ollamaUrl(this))
                if (models.none { it == model || it == "$model:latest" || it.removeSuffix(":latest") == model }) {
                    throw RuntimeException("Modelul „$model” nu e descărcat. Deschide „Modele locale” și descarcă-l sau activează altul.")
                }
            }
        }
    }

    private fun startCodex(provider: String) = bg(LlmSettings.AGENT_CODEX) {
        val a = LlmSettings.AGENT_CODEX
        serverManager.stopCodexServer()
        prepareProvider(a, provider)
        serverManager.ensureFullAccessConfig()

        if (provider == LlmSettings.P_OPENAI_LOGIN && !serverManager.isLoggedIn()) {
            progress(a, "Autentificare ChatGPT – se deschide browserul…")
            val ok = serverManager.loginWithUrl(
                onLoginUrl = { url -> runOnUiThread { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } },
                onProgress = { progress(a, it) },
            )
            if (!ok && !serverManager.isLoggedIn()) throw RuntimeException("Autentificarea OpenAI nu a reușit.")
        }

        progress(a, "Pornesc Codex…")
        if (!serverManager.startServer()) throw RuntimeException("Serverul Codex nu a pornit.")
        val deadline = System.currentTimeMillis() + 90_000
        while (!serverManager.waitForServer(timeoutMs = 3_000)) {
            if (!serverManager.isRunning) {
                throw RuntimeException("Serverul Codex s-a oprit:\n" + serverManager.serverLogTail())
            }
            if (System.currentTimeMillis() > deadline) {
                throw RuntimeException("Codex nu a răspuns la timp:\n" + serverManager.serverLogTail())
            }
            serverManager.serverLogTail(1).takeIf { it.isNotBlank() }?.let { progress(a, it) }
        }
        progress(a, "Codex pornit")
        runOnUiThread { webView.loadUrl("http://127.0.0.1:${CodexServerManager.SERVER_PORT}/") }
    }

    private fun startOpenClaw(provider: String) = bg(LlmSettings.AGENT_OPENCLAW) {
        val a = LlmSettings.AGENT_OPENCLAW
        if (!serverManager.isOpenClawInstalled()) {
            progress(a, "Instalez OpenClaw (o singură dată)…")
            serverManager.installOpenClawDeps { progress(a, it) }
            val ok = serverManager.installOpenClaw { progress(a, it) }
            if (!ok) throw RuntimeException("Instalarea OpenClaw a eșuat (npm).")
        }
        serverManager.stopOpenClawServices()
        prepareProvider(a, provider)
        progress(a, "Configurez OpenClaw…")
        serverManager.configureOpenClawAuth()
        progress(a, "Pornesc gateway-ul…")
        serverManager.startOpenClawGateway()
        serverManager.startOpenClawControlUiServer()
        if (!serverManager.isOpenClawRunning()) throw RuntimeException("Gateway-ul OpenClaw s-a oprit imediat.")
        progress(a, "OpenClaw pornit")
    }

    /** JS interface for dashboard, terminal and the injected home button. */
    inner class Bridge {
        @JavascriptInterface fun refresh() = pushState()

        @JavascriptInterface fun startAgent(agent: String, provider: String) {
            if (provider !in LlmSettings.ALL_PROVIDERS) return
            when (agent) {
                LlmSettings.AGENT_CODEX -> startCodex(provider)
                LlmSettings.AGENT_OPENCLAW -> startOpenClaw(provider)
            }
        }

        @JavascriptInterface fun stopAgent(agent: String) {
            Thread {
                when (agent) {
                    LlmSettings.AGENT_CODEX -> serverManager.stopCodexServer()
                    LlmSettings.AGENT_OPENCLAW -> serverManager.stopOpenClawServices()
                }
                pushState()
            }.start()
        }

        @JavascriptInterface fun openAgent(agent: String) = runOnUiThread {
            when (agent) {
                LlmSettings.AGENT_CODEX -> webView.loadUrl("http://127.0.0.1:${CodexServerManager.SERVER_PORT}/")
                LlmSettings.AGENT_OPENCLAW -> webView.loadUrl("http://127.0.0.1:${CodexServerManager.OPENCLAW_CONTROL_UI_PORT}/")
            }
        }

        @JavascriptInterface fun home() = runOnUiThread { showDashboard() }

        @JavascriptInterface fun openModels() = runOnUiThread {
            modelsLauncher.launch(Intent(this@MainActivity, ModelsActivity::class.java))
        }

        @JavascriptInterface fun openTerminal() = runOnUiThread { webView.loadUrl(TERMINAL_URL) }

        @JavascriptInterface fun ollamaSettings() = runOnUiThread { showOllamaUrlDialog() }

        @JavascriptInterface fun saveSettings(json: String) {
            val j = JSONObject(json)
            fun opt(k: String): String? = if (j.has(k)) j.optString(k) else null
            LlmSettings.saveKeys(this@MainActivity, opt("openaiKey"), opt("openrouterKey"), opt("openrouterModel"), opt("openaiModel"))
            pushState()
        }

        @JavascriptInterface fun lastLog(): String = synchronized(logTail) { logTail.joinToString("\n") }

        // Terminal: run one command at a time in the Linux environment.
        @JavascriptInterface fun termExec(cwd: String, command: String) {
            if (terminalProc != null) return
            Thread {
                val paths = BootstrapInstaller.getPaths(this@MainActivity)
                val dir = if (cwd.isBlank()) paths.homeDir else cwd
                val script = "cd \"$dir\" 2>/dev/null || cd ~; $command\necho \"__ANYCLAW_CWD__\$(pwd)\""
                val pb = ProcessBuilder("${paths.prefixDir}/bin/sh", "-c", script)
                pb.environment().clear()
                pb.environment().putAll(serverManager.buildEnvironment(paths))
                pb.directory(java.io.File(paths.homeDir))
                pb.redirectErrorStream(true)
                try {
                    val p = pb.start()
                    terminalProc = p
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (line.startsWith("__ANYCLAW_CWD__")) {
                            js("onTermCwd", JSONObject().put("cwd", line.removePrefix("__ANYCLAW_CWD__")))
                        } else {
                            js("onTermLine", JSONObject().put("line", line))
                        }
                    }
                    js("onTermDone", JSONObject().put("code", p.waitFor()))
                } catch (e: Exception) {
                    js("onTermLine", JSONObject().put("line", "eroare: ${e.message}"))
                    js("onTermDone", JSONObject().put("code", -1))
                } finally {
                    terminalProc = null
                }
            }.start()
        }

        @JavascriptInterface fun termCancel() { terminalProc?.destroy() }
    }

    private fun showOllamaUrlDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val urlInput = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(LlmSettings.ollamaUrl(this@MainActivity))
        }
        val info = TextView(this).apply {
            textSize = 12f
            text = "http://127.0.0.1:11434 = Ollama integrat în aplicație. " +
                "Pune IP-ul unui PC din Wi-Fi (ex. http://192.168.1.20:11434) dacă rulează acolo."
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(urlInput); addView(info)
        }
        AlertDialog.Builder(this)
            .setTitle("Adresă Ollama")
            .setView(box)
            .setPositiveButton("Salvează") { _, _ ->
                LlmSettings.saveOllama(this, urlInput.text.toString(), LlmSettings.ollamaModel(this), LlmSettings.ollamaContext(this))
                pushState()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ── Loading / errors ─────────────────────────────────────────────────────

    private val logTail = java.util.ArrayDeque<String>()
    private fun remember(line: String) = synchronized(logTail) {
        if (line.isBlank()) return@synchronized
        logTail.addLast(line.take(200))
        while (logTail.size > 40) logTail.removeFirst()
    }

    private fun showError(message: String) {
        val tail = synchronized(logTail) { logTail.toList().takeLast(25).joinToString("\n") }
        val text = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 12f
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            setText(if (tail.isBlank()) message else "$message\n\n── Jurnal (ultimele linii) ──\n$tail")
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.error_title)
            .setView(android.widget.ScrollView(this).apply { addView(text) })
            .setPositiveButton(R.string.retry) { _, _ -> startSetupFlow() }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun showLoading(show: Boolean) {
        loadingOverlay.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun setStatus(text: String, detail: String? = null) {
        statusText.text = text
        if (detail != null) {
            statusDetail.text = detail
            statusDetail.visibility = View.VISIBLE
        } else {
            statusDetail.visibility = View.GONE
        }
    }

    private fun updateStatus(text: String, detail: String? = null) {
        remember(if (detail != null) "$text — $detail" else text)
        runOnUiThread { setStatus(text, detail) }
    }

    private fun updateDetail(text: String) {
        remember(text)
        runOnUiThread {
            statusDetail.text = text
            statusDetail.visibility = View.VISIBLE
        }
    }
}

/** Floating button injected into agent web UIs to return to the AnyClaw home screen. */
private const val HOME_BUTTON_JS = """
(function () {
  if (document.getElementById('anyclaw-home-btn')) return;
  var b = document.createElement('button');
  b.id = 'anyclaw-home-btn';
  // Codex: small button in the header, clear of the message box.
  var codex = location.port === '18923';
  b.textContent = codex ? '⌂' : '⌂ AnyClaw';
  b.setAttribute('aria-label', 'AnyClaw');
  b.style.cssText = 'position:fixed;right:12px;' + (codex ? 'top:14px;' : 'bottom:84px;') + 'z-index:2147483647;' +
    'padding:8px 12px;border-radius:18px;border:1px solid #d6c3b5;background:#fff7f2;' +
    'color:#3b2416;font:13px system-ui,sans-serif;box-shadow:0 2px 8px rgba(0,0,0,.15);opacity:.92';
  b.onclick = function () { AnyClawNative.home(); };
  document.body.appendChild(b);
  if (codex) {
    var s = document.createElement('style');
    s.textContent = '.content-header{padding-right:64px !important}';
    document.head.appendChild(s);
  }
})();
"""
