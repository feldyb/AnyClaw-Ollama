package com.codex.mobile

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.text.InputType
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CodexMainActivity"
    }

    private lateinit var webView: WebView
    private lateinit var loadingOverlay: View
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var serverManager: CodexServerManager

    // Models screen; the setup thread may wait on it (first run / missing model).
    private val modelsLock = Object()
    @Volatile private var modelsWaiting = false
    @Volatile private var modelsResult: String? = null
    private val modelsLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val r = res.data?.getStringExtra(ModelsActivity.EXTRA_RESULT)
        if (modelsWaiting) {
            if (r == ModelsActivity.RESULT_ADVANCED) {
                showModelSettingsDialog(cancelable = false) { releaseModelsWait(ModelsActivity.RESULT_ACTIVATED) }
            } else {
                releaseModelsWait(r)
            }
            return@registerForActivityResult
        }
        when (r) {
            ModelsActivity.RESULT_ACTIVATED -> restartWithNewSettings()
            ModelsActivity.RESULT_ADVANCED ->
                showModelSettingsDialog(cancelable = true) { restartWithNewSettings() }
        }
    }

    private fun releaseModelsWait(result: String?) {
        synchronized(modelsLock) {
            modelsResult = result
            modelsWaiting = false
            modelsLock.notifyAll()
        }
    }

    // Last lines of setup output, shown in the error dialog for diagnosis.
    private val logTail = java.util.ArrayDeque<String>()
    private fun remember(line: String) = synchronized(logTail) {
        if (line.isBlank()) return@synchronized
        logTail.addLast(line.take(200))
        while (logTail.size > 25) logTail.removeFirst()
    }

    private fun openModels() = modelsLauncher.launch(Intent(this, ModelsActivity::class.java))

    /** Called from the setup thread: open the models screen and wait for it. */
    private fun awaitModelsScreen(): String? {
        synchronized(modelsLock) { modelsWaiting = true; modelsResult = null }
        runOnUiThread { openModels() }
        synchronized(modelsLock) { while (modelsWaiting) modelsLock.wait() }
        return modelsResult
    }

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
        serverManager.stopServer()
        OllamaManager.stop()
        stopService(Intent(this, CodexForegroundService::class.java))
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return

        try {
            @Suppress("BatteryLife")
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not request battery optimization exemption: ${e.message}")
        }
    }

    private fun startForegroundService() {
        val intent = Intent(this, CodexForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    @Deprecated("Use onBackPressedDispatcher")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            setSupportZoom(false)
        }

        webView.addJavascriptInterface(NativeBridge(), "AnyClawNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                url: String,
            ): Boolean = false

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (url.startsWith("http://127.0.0.1")) view.evaluateJavascript(MODEL_BUTTON_JS, null)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                Log.d(TAG, "[WebView] ${msg.sourceId()}:${msg.lineNumber()} ${msg.message()}")
                return true
            }
        }
    }

    private fun startSetupFlow() {
        showLoading(true)
        setStatus("Initializing…")

        Thread {
            try {
                runSetup()
            } catch (e: Exception) {
                Log.e(TAG, "Setup failed", e)
                runOnUiThread {
                    showError(e.message ?: "Unknown error")
                }
            }
        }.start()
    }

    private fun runSetup() {
        // Step 1: Extract bootstrap
        if (!BootstrapInstaller.isBootstrapInstalled(this)) {
            updateStatus("Extracting environment…")
            BootstrapInstaller.install(this) { msg -> updateStatus(msg) }
        }
        updateStatus("Environment ready")

        // Step 1b: Install proot (needed for dpkg/apt-get path remapping)
        if (!serverManager.isProotInstalled()) {
            updateStatus("Installing proot…", "Needed for package management")
            val prootOk = serverManager.installProot { msg -> updateDetail(msg) }
            if (!prootOk) {
                throw RuntimeException("Failed to install proot")
            }
        }
        updateStatus("proot ready")

        // Step 2: Install Node.js
        if (!serverManager.isNodeInstalled()) {
            updateStatus("Installing Node.js (first run)…", "This may take a few minutes")
            val nodeOk = serverManager.installNode { msg -> updateDetail(msg) }
            if (!nodeOk) {
                throw RuntimeException("Failed to install Node.js")
            }
        }
        updateStatus("Node.js ready", serverManager.nodeDiagnostics().replace('\n', ' '))

        // Step 2b: Install Python
        if (!serverManager.isPythonInstalled()) {
            updateStatus("Installing Python…")
            val pyOk = serverManager.installPython { msg -> updateDetail(msg) }
            if (!pyOk) {
                Log.w(TAG, "Python install failed — continuing without it")
            }
        }

        // Step 2c: Install bionic-compat.js (Android platform shim for Node.js)
        serverManager.ensureBionicCompat()

        // Step 2d: Install OpenClaw
        if (!serverManager.isOpenClawInstalled()) {
            updateStatus("Installing build dependencies…")
            serverManager.installOpenClawDeps { msg -> updateDetail(msg) }

            updateStatus("Installing OpenClaw…", "This may take several minutes")
            val openclawOk = serverManager.installOpenClaw { msg -> updateDetail(msg) }
            if (!openclawOk) {
                Log.w(TAG, "OpenClaw install failed — continuing without it")
            } else {
                updateStatus("OpenClaw installed")
            }
        }

        // Step 3: Install Codex CLI
        if (!serverManager.isCodexInstalled()) {
            updateStatus("Installing Codex CLI…", "This may take a few minutes")
            val codexOk = serverManager.installCodex { msg -> updateDetail(msg) }
            if (!codexOk) {
                throw RuntimeException("Failed to install Codex")
            }
        }

        // Ensure codex wrapper script exists
        serverManager.ensureCodexWrapperScript()

        // Step 3a: Extract web UI from APK assets (every launch)
        updateStatus("Updating web UI…")
        serverManager.installServerBundle { msg -> updateDetail(msg) }

        // Step 3b: Install native platform binary
        if (!serverManager.isPlatformBinaryInstalled()) {
            updateStatus("Installing Codex platform binary…")
            val binOk = serverManager.installPlatformBinary { msg -> updateDetail(msg) }
            if (!binOk) {
                throw RuntimeException("Failed to install Codex platform binary")
            }
        }
        updateStatus("Codex ready")

        // Step 3b': Choose the model backend on first run (OpenAI or Ollama)
        if (LlmSettings.provider(this) == null) {
            updateStatus("Alege modelul AI…")
            awaitModelSettingsDialog()
        }

        // Step 3c: Write full-access config and create default workspace
        serverManager.ensureFullAccessConfig()
        serverManager.ensureDefaultWorkspace()

        // Step 4: Start CONNECT proxy (needed for native binary DNS/TLS)
        updateStatus("Starting network proxy…")
        if (!serverManager.startProxy()) {
            throw RuntimeException("Failed to start network proxy")
        }

        // Step 5/6 (Ollama): no OpenAI login — just check the Ollama server
        if (LlmSettings.isOllama(this)) {
            updateStatus("Pornesc Ollama…", LlmSettings.ollamaUrl(this))
            if (!OllamaManager.ensureRunning(this) { msg -> updateDetail(msg) }) {
                // External host down or engine failed: let the user fix it on the models screen.
                if (awaitModelsScreen() == null) {
                    throw RuntimeException("Ollama nu rulează la ${LlmSettings.ollamaUrl(this)}")
                }
            }
            while (true) {
                val url = LlmSettings.ollamaUrl(this)
                val model = LlmSettings.ollamaModel(this)
                val models = runCatching { LlmSettings.listOllamaModels(url) }.getOrDefault(emptyList())
                if (models.any { it == model || it == "$model:latest" || it.removeSuffix(":latest") == model }) {
                    updateStatus("Ollama OK", "$model @ $url")
                    break
                }
                updateStatus("Alege și descarcă un model…")
                if (awaitModelsScreen() == null) {
                    throw RuntimeException("Niciun model activ. Apasă „Setări model” și descarcă unul.")
                }
            }
        } else {
            runOpenAiAuthAndHealthCheck()
        }

        startServicesAndShowUi()
    }

    private fun runOpenAiAuthAndHealthCheck() {
        // Step 5: Authenticate via `codex login`
        updateStatus("Checking authentication…")
        if (!serverManager.isLoggedIn()) {
            updateStatus("Login required — opening browser…")
            val authOk = serverManager.loginWithUrl(
                onLoginUrl = { url ->
                    runOnUiThread {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    }
                },
                onProgress = { msg -> updateDetail(msg) },
            )
            if (!authOk && !serverManager.isLoggedIn()) {
                updateStatus("Browser login failed — enter API key manually")
                val apiKey = requestApiKey()
                if (apiKey.isBlank()) {
                    throw RuntimeException("No API key provided")
                }
                val loginOk = serverManager.loginWithApiKey(apiKey)
                if (!loginOk) {
                    throw RuntimeException("Login failed — check your API key")
                }
            }
        }
        updateStatus("Authenticated")

        // Step 6: Health check
        updateStatus("Verifying API access…", "Sending test message")
        val healthOk = serverManager.healthCheck { msg -> updateDetail(msg) }
        if (!healthOk) {
            throw RuntimeException("API health check failed — Codex could not reach OpenAI")
        }
        updateStatus("API verified")
    }

    private fun startServicesAndShowUi() {
        // Step 7: Configure and start OpenClaw
        if (serverManager.isOpenClawInstalled()) {
            updateStatus("Configuring OpenClaw…")
            serverManager.configureOpenClawAuth()

            updateStatus("Starting OpenClaw gateway…")
            serverManager.startOpenClawGateway()

            updateStatus("Starting OpenClaw Control UI…")
            serverManager.startOpenClawControlUiServer()
        }

        // Step 8: Start web server
        updateStatus("Starting server…")
        val started = serverManager.startServer()
        if (!started) {
            throw RuntimeException("Failed to start server")
        }

        // Step 9: Wait for ready
        updateStatus("Waiting for server…")
        val ready = serverManager.waitForServer(timeoutMs = 90_000)
        if (!ready) {
            throw RuntimeException("Server did not start in time")
        }

        // Step 10: Show web UI
        runOnUiThread {
            showLoading(false)
            webView.visibility = View.VISIBLE
            webView.loadUrl("http://127.0.0.1:${CodexServerManager.SERVER_PORT}/")
        }
    }

    /**
     * Fallback: prompt for API key if browser login fails.
     */
    private fun requestApiKey(): String {
        var result = ""
        val lock = Object()

        runOnUiThread {
            val input = EditText(this).apply {
                hint = getString(R.string.api_key_hint)
                setSingleLine(true)
            }
            val padding = (24 * resources.displayMetrics.density).toInt()
            val container = android.widget.FrameLayout(this).apply {
                setPadding(padding, padding / 2, padding, 0)
                addView(input)
            }

            AlertDialog.Builder(this)
                .setTitle(R.string.api_key_title)
                .setMessage(R.string.api_key_message)
                .setView(container)
                .setCancelable(false)
                .setPositiveButton(R.string.ok) { _, _ ->
                    result = input.text.toString().trim()
                    synchronized(lock) { lock.notifyAll() }
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    synchronized(lock) { lock.notifyAll() }
                }
                .show()
        }

        synchronized(lock) {
            lock.wait(300_000)
        }
        return result
    }

    // ── UI helpers ──────────────────────────────────────────────────────────

    private fun showError(message: String) {
        val tail = synchronized(logTail) { logTail.joinToString("\n") }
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
            .setPositiveButton(R.string.retry) { _, _ ->
                startSetupFlow()
            }
            .setNeutralButton("Setări model") { _, _ ->
                showModelSettingsDialog(cancelable = false) { startSetupFlow() }
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                finish()
            }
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

    // ── Model settings (OpenAI / Ollama) ─────────────────────────────────────

    /** Called from the floating "⚙ Model" button inside the web UI. */
    inner class NativeBridge {
        @JavascriptInterface
        fun openModelSettings() {
            runOnUiThread { openModels() }
        }

        @JavascriptInterface
        fun currentModelLabel(): String =
            if (LlmSettings.isOllama(this@MainActivity)) "Ollama: " + LlmSettings.ollamaModel(this@MainActivity)
            else "OpenAI"
    }

    private fun restartWithNewSettings() {
        webView.visibility = View.GONE
        showLoading(true)
        setStatus("Repornesc cu noul model…")
        Thread {
            serverManager.stopServer()
            runOnUiThread { startSetupFlow() }
        }.start()
    }

    /** Blocks the setup thread until the user saves the dialog. */
    private fun awaitModelSettingsDialog() {
        val lock = Object()
        var done = false
        runOnUiThread {
            showModelSettingsDialog(cancelable = false) {
                synchronized(lock) { done = true; lock.notifyAll() }
            }
        }
        synchronized(lock) { while (!done) lock.wait() }
    }

    private fun showModelSettingsDialog(cancelable: Boolean, onSaved: () -> Unit) {
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()

        val radioGroup = RadioGroup(this)
        val rbOpenAi = RadioButton(this).apply { id = View.generateViewId(); text = "OpenAI (cont / cheie API)" }
        val rbOllama = RadioButton(this).apply { id = View.generateViewId(); text = "Ollama – modele locale (recomandat)" }
        radioGroup.addView(rbOpenAi)
        radioGroup.addView(rbOllama)

        val urlInput = EditText(this).apply {
            hint = "Adresă Ollama (ex. http://127.0.0.1:11434)"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(LlmSettings.ollamaUrl(this@MainActivity))
        }
        val modelInput = EditText(this).apply {
            hint = "Model (ex. qwen2.5-coder:3b)"
            setSingleLine(true)
            setText(LlmSettings.ollamaModel(this@MainActivity))
        }
        val ctxInput = EditText(this).apply {
            hint = "Context (tokeni)"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(LlmSettings.ollamaContext(this@MainActivity).toString())
        }
        val info = TextView(this).apply {
            text = "Lasă adresa http://127.0.0.1:11434 ca să folosești Ollama integrat în aplicație " +
                "(se instalează singur; modelele le descarci din ecranul Modele). " +
                "Pune IP-ul unui PC din Wi-Fi dacă Ollama rulează acolo."
            textSize = 12f
        }
        val pickBtn = Button(this).apply { text = "Caută modelele instalate" }
        pickBtn.setOnClickListener {
            val url = urlInput.text.toString()
            pickBtn.isEnabled = false
            pickBtn.text = "Caut…"
            Thread {
                val result = runCatching { LlmSettings.listOllamaModels(url) }
                runOnUiThread {
                    pickBtn.isEnabled = true
                    pickBtn.text = "Caută modelele instalate"
                    result.onSuccess { models ->
                        if (models.isEmpty()) {
                            AlertDialog.Builder(this).setTitle("Niciun model")
                                .setMessage("Ollama merge, dar nu are modele.\nÎn Termux: ollama pull qwen2.5-coder:3b")
                                .setPositiveButton(R.string.ok, null).show()
                        } else {
                            AlertDialog.Builder(this).setTitle("Alege modelul")
                                .setItems(models.toTypedArray()) { _, i -> modelInput.setText(models[i]) }
                                .show()
                        }
                    }.onFailure { e ->
                        AlertDialog.Builder(this).setTitle("Ollama indisponibil")
                            .setMessage(e.message).setPositiveButton(R.string.ok, null).show()
                    }
                }
            }.start()
        }

        val ollamaSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(urlInput); addView(modelInput); addView(pickBtn); addView(ctxInput); addView(info)
        }
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            ollamaSection.visibility = if (checkedId == rbOllama.id) View.VISIBLE else View.GONE
        }
        if (LlmSettings.provider(this) == LlmSettings.PROVIDER_OPENAI) rbOpenAi.isChecked = true
        else rbOllama.isChecked = true

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(radioGroup); addView(ollamaSection)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Model AI")
            .setView(scroll)
            .setCancelable(cancelable)
            .setPositiveButton("Salvează", null)
            .apply { if (cancelable) setNegativeButton(R.string.cancel, null) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (rbOpenAi.isChecked) {
                    LlmSettings.saveOpenAi(this)
                } else {
                    val model = modelInput.text.toString().trim()
                    if (model.isEmpty()) { modelInput.error = "Scrie numele modelului"; return@setOnClickListener }
                    val ctx = ctxInput.text.toString().toIntOrNull() ?: LlmSettings.DEFAULT_CONTEXT
                    LlmSettings.saveOllama(this, urlInput.text.toString(), model, ctx)
                }
                dialog.dismiss()
                onSaved()
            }
        }
        dialog.show()
    }
}

/** Floating button injected into the web UI to open the model settings. */
private const val MODEL_BUTTON_JS = """
(function () {
  if (document.getElementById('anyclaw-model-btn')) return;
  var b = document.createElement('button');
  b.id = 'anyclaw-model-btn';
  b.textContent = '\u2699 ' + (window.AnyClawNative ? AnyClawNative.currentModelLabel() : 'Model');
  b.style.cssText = 'position:fixed;right:12px;bottom:84px;z-index:2147483647;' +
    'padding:8px 12px;border-radius:18px;border:1px solid #cbd5e1;background:#fff;' +
    'color:#0f172a;font:13px system-ui,sans-serif;box-shadow:0 2px 8px rgba(0,0,0,.15);opacity:.9';
  b.onclick = function () { AnyClawNative.openModelSettings(); };
  document.body.appendChild(b);
})();
"""
