package com.asjath.atlas

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.asjath.atlas.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.Locale
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var tools: Tools
    private lateinit var brain: Brain
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var busy = false
    private var progressView: TextView? = null

    // ------------------------------------------------------------------ permissions

    private var permWait: CompletableDeferred<Boolean>? = null
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permWait?.complete(it)
    }

    suspend fun ensurePermission(p: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED) return true
        val d = CompletableDeferred<Boolean>()
        permWait = d
        permLauncher.launch(p)
        return d.await()
    }

    fun requestAllFilesAccess() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    suspend fun confirm(title: String, message: String): Boolean = suspendCancellableCoroutine { c ->
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Do it") { _, _ -> if (c.isActive) c.resume(true) }
            .setNegativeButton("Cancel") { _, _ -> if (c.isActive) c.resume(false) }
            .setOnCancelListener { if (c.isActive) c.resume(false) }
            .show()
    }

    /** Safe to call from any thread. */
    fun progress(text: String) = runOnUiThread {
        progressView?.text = "⚙ $text"
        b.subtitle.text = text.uppercase(Locale.US)
    }

    fun countryCode(): String = prefs.getString("cc", "971")!!.filter { it.isDigit() }.ifEmpty { "971" }

    // ------------------------------------------------------------------ voice

    private var lastInputWasVoice = false
    private val speech = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        b.hud.mode = HudView.Mode.IDLE
        val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (r.resultCode == RESULT_OK && !text.isNullOrBlank()) handle(text, voice = true)
    }

    private fun listen() {
        if (busy) return
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Atlas is listening…")
        try {
            tts?.stop()
            b.hud.mode = HudView.Mode.LISTENING
            speech.launch(i)
        } catch (e: Exception) {
            b.hud.mode = HudView.Mode.IDLE
            Toast.makeText(this, "Voice input not available — install the Google app.", Toast.LENGTH_LONG).show()
        }
    }

    private fun speak(text: String) {
        if (!ttsReady) return
        tts?.speak(text.take(600), TextToSpeech.QUEUE_FLUSH, null, "atlas")
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        prefs = getSharedPreferences("atlas", Context.MODE_PRIVATE)
        tools = Tools(this)
        brain = Brain(
            apiKey = { prefs.getString("key", "")!! },
            model = { prefs.getString("model", DEFAULT_MODEL)!!.ifBlank { DEFAULT_MODEL } },
            userName = { prefs.getString("name", "")!! },
        )

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.setSpeechRate(1.05f)
                tts?.setPitch(0.9f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = runOnUiThread { if (!busy) b.hud.mode = HudView.Mode.SPEAKING }
                    override fun onDone(id: String?) = runOnUiThread { if (!busy) b.hud.mode = HudView.Mode.IDLE }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) = runOnUiThread { if (!busy) b.hud.mode = HudView.Mode.IDLE }
                })
            }
        }

        b.btnSend.setOnClickListener { sendTyped() }
        b.btnMic.setOnClickListener { listen() }
        b.hud.setOnClickListener { listen() }
        b.btnSettings.setOnClickListener { showSettings() }
        b.input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }

        buildChips()
        greet()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) { refreshStats(); delay(4000) }
            }
        }

        if (intent?.action == Intent.ACTION_ASSIST) b.root.post { listen() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST) listen()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ HUD stats

    private fun refreshStats() {
        val s = try { DeviceInfo.snap(this) } catch (e: Exception) { return }
        b.hud.battery = s.batteryPct / 100f
        b.hud.storage = if (s.storageTotal > 0) s.storageUsed.toFloat() / s.storageTotal else 0f
        b.hud.ram = if (s.ramTotal > 0) s.ramUsed.toFloat() / s.ramTotal else 0f
        b.statBattery.text = "PWR  ${s.batteryPct}%${if (s.charging) " ⚡" else ""}"
        b.statBattery.setTextColor(0xFF00E5FF.toInt())
        b.statStorage.text = "STO  ${DeviceInfo.size(s.storageTotal - s.storageUsed)} free"
        b.statStorage.setTextColor(0xFFFFB300.toInt())
        b.statRam.text = "MEM  ${DeviceInfo.size(s.ramUsed)} / ${DeviceInfo.size(s.ramTotal)}"
        b.statRam.setTextColor(0xFFB388FF.toInt())
        b.statTemp.text = "TMP  ${s.tempC}°C"
        b.statTemp.setTextColor(if (s.tempC >= 42f) 0xFFFF3D57.toInt() else 0xFFDDF6FF.toInt())
    }

    // ------------------------------------------------------------------ quick actions

    private fun buildChips() {
        val chips = listOf(
            "⚡ Status" to { runTool("device_status") },
            "👥 Backup contacts" to { runTool("backup_contacts") },
            "🖼 Backup photos" to { runTool("backup_photos", JSONObject().put("days", 0)) },
            "☁ Send to Drive" to { runTool("share_file", JSONObject().put("target", "drive")) },
            "🗂 Organize photos" to { runTool("organize_photos", JSONObject().put("source", "camera")) },
            "🔁 Duplicates" to { runTool("find_duplicates") },
            "📸 Old screenshots" to { runTool("clean_screenshots", JSONObject().put("older_than_days", 30)) },
            "💾 Storage scan" to { runTool("storage_report") },
            "🧹 Clean junk" to { runTool("clean_junk") },
            "🗑 Empty trash" to { runTool("empty_trash") },
            "📊 Screen time" to { runTool("app_usage") },
            "🔦 Torch" to { toggleTorch() },
        )
        val pad = dp(14)
        for ((label, action) in chips) {
            val t = TextView(this).apply {
                text = label
                setTextColor(0xFFDDF6FF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.chip)
                setPadding(pad, dp(8), pad, dp(8))
                isClickable = true
                setOnClickListener { if (!busy) action() }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.marginStart = dp(4); lp.marginEnd = dp(4)
            b.chips.addView(t, lp)
        }
    }

    private var torchOn = false
    private fun toggleTorch() {
        torchOn = !torchOn
        runTool("flashlight", JSONObject().put("on", torchOn))
    }

    private fun runTool(name: String, args: JSONObject = JSONObject()) {
        if (busy) return
        setBusy(true)
        lifecycleScope.launch {
            val r = tools.run(name, args)
            setBusy(false)
            addBubble(r.optString("message"), Who.AI)
        }
    }

    // ------------------------------------------------------------------ conversation

    private fun sendTyped() {
        val t = b.input.text.toString().trim()
        if (t.isEmpty()) return
        b.input.setText("")
        handle(t, voice = false)
    }

    private fun handle(text: String, voice: Boolean) {
        if (busy) return
        lastInputWasVoice = voice
        addBubble(text, Who.USER)
        setBusy(true)
        lifecycleScope.launch {
            val reply = try {
                if (prefs.getString("key", "").isNullOrBlank()) offline(text)
                else brain.ask(text, tools) { step -> progress(stepName(step)) }
            } catch (e: Exception) {
                "⚠ ${e.message ?: "Something went wrong"}"
            }
            setBusy(false)
            addBubble(reply, Who.AI)
            if (voice || prefs.getBoolean("speak", false)) speak(reply.removePrefix("⚠ "))
        }
    }

    private fun stepName(tool: String) = when (tool) {
        "backup_contacts" -> "Backing up contacts…"
        "backup_photos" -> "Backing up photos…"
        "organize_photos" -> "Organizing photos…"
        "find_duplicates" -> "Hunting duplicates…"
        "storage_report" -> "Scanning storage…"
        "share_file" -> "Preparing upload…"
        else -> tool.replace('_', ' ').replaceFirstChar { it.uppercase() } + "…"
    }

    /** Works without an AI key: understands a few simple commands. */
    private suspend fun offline(t: String): String {
        val s = t.lowercase()
        fun has(vararg w: String) = w.any { s.contains(it) }
        val (tool, args) = when {
            has("contact") && has("backup", "back up", "save") -> "backup_contacts" to JSONObject()
            has("photo", "picture") && has("backup", "back up") -> "backup_photos" to JSONObject().put("days", 0)
            has("organi", "align", "sort") -> "organize_photos" to JSONObject().put("source", "camera")
            has("duplicate") -> "find_duplicates" to JSONObject()
            has("screenshot") -> "clean_screenshots" to JSONObject().put("older_than_days", 30)
            has("storage", "space") -> "storage_report" to JSONObject()
            has("junk", "clean") -> "clean_junk" to JSONObject()
            has("battery", "status", "temperature", "ram") -> "device_status" to JSONObject()
            has("torch", "flash") -> "flashlight" to JSONObject().put("on", !has("off"))
            has("screen time", "usage") -> "app_usage" to JSONObject()
            s.startsWith("open ") -> "open_app" to JSONObject().put("name", t.substring(5))
            else -> return "I can only do simple commands until you add your free Gemini AI key in Settings (⚙ top right). Then I can understand anything."
        }
        progress(stepName(tool))
        return tools.run(tool, args).optString("message")
    }

    private fun setBusy(on: Boolean) {
        busy = on
        b.hud.mode = if (on) HudView.Mode.WORKING else HudView.Mode.IDLE
        b.btnSend.isEnabled = !on
        b.btnMic.isEnabled = !on
        b.btnSend.alpha = if (on) 0.4f else 1f
        b.btnMic.alpha = if (on) 0.4f else 1f
        if (on) {
            progressView = addBubble("⚙ Working…", Who.SYSTEM)
        } else {
            progressView?.let { b.chat.removeView(it) }
            progressView = null
            b.subtitle.text = "SYSTEMS ONLINE"
        }
    }

    private enum class Who { USER, AI, SYSTEM }

    private fun addBubble(text: String, who: Who): TextView {
        val tv = TextView(this).apply {
            this.text = text
            setTextIsSelectable(who != Who.SYSTEM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (who == Who.SYSTEM) 13f else 15f)
            setLineSpacing(0f, 1.15f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            when (who) {
                Who.USER -> { setTextColor(0xFFDDF6FF.toInt()); setBackgroundResource(R.drawable.bubble_user) }
                Who.AI -> { setTextColor(0xFFDDF6FF.toInt()); setBackgroundResource(R.drawable.bubble_ai) }
                Who.SYSTEM -> { setTextColor(0xFFFFB300.toInt()); setBackgroundResource(R.drawable.bubble_sys); typeface = android.graphics.Typeface.MONOSPACE }
            }
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(8)
        lp.gravity = if (who == Who.USER) Gravity.END else Gravity.START
        if (who == Who.USER) lp.marginStart = dp(48) else lp.marginEnd = dp(36)
        b.chat.addView(tv, lp)
        b.chatScroll.post { b.chatScroll.fullScroll(View.FOCUS_DOWN) }
        return tv
    }

    private fun greet() {
        val name = prefs.getString("name", "")!!
        val hello = if (name.isBlank()) "Atlas online." else "Welcome back, $name. Atlas online."
        addBubble(hello + " Tap the core or the mic and tell me what you need.", Who.AI)
        val todo = mutableListOf<String>()
        if (prefs.getString("key", "").isNullOrBlank()) todo += "• Add your free Gemini AI key in Settings ⚙ so I can understand anything you say."
        if (!Environment.isExternalStorageManager()) todo += "• Allow storage access the first time I ask (needed for photos, backups and cleaning)."
        if (todo.isNotEmpty()) addBubble("Setup:\n" + todo.joinToString("\n"), Who.SYSTEM)
    }

    // ------------------------------------------------------------------ settings

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
        }
        fun field(hint: String, value: String, secret: Boolean = false): EditText = EditText(this).apply {
            this.hint = hint
            setText(value)
            inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            else InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        fun label(t: String) = TextView(this).apply {
            text = t; setTextColor(0xFF7FA3B5.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(12), 0, 0)
        }

        val key = field("Paste key here", prefs.getString("key", "")!!, secret = true)
        val model = field(DEFAULT_MODEL, prefs.getString("model", DEFAULT_MODEL)!!)
        val name = field("e.g. Asjath", prefs.getString("name", "")!!)
        val cc = field("971", prefs.getString("cc", "971")!!).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val speakAll = MaterialSwitch(this).apply {
            text = "Speak every reply (not only voice commands)"
            isChecked = prefs.getBoolean("speak", false)
        }
        val getKey = TextView(this).apply {
            text = "Get a free key at aistudio.google.com → Get API key"
            setTextColor(0xFF00E5FF.toInt())
            setPadding(0, dp(6), 0, 0)
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))) }
        }

        box.addView(label("Gemini AI key")); box.addView(key); box.addView(getKey)
        box.addView(label("AI model")); box.addView(model)
        box.addView(label("Your name")); box.addView(name)
        box.addView(label("Country code for phone numbers")); box.addView(cc)
        box.addView(speakAll)

        val perms = TextView(this).apply {
            text = "Permissions: storage access · usage access · default assistant"
            setTextColor(0xFF00E5FF.toInt())
            setPadding(0, dp(14), 0, dp(8))
            setOnClickListener { showPermissions() }
        }
        box.addView(perms)

        val scroll = android.widget.ScrollView(this).apply { addView(box) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Atlas settings")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString("key", key.text.toString().trim())
                    .putString("model", model.text.toString().trim().ifBlank { DEFAULT_MODEL })
                    .putString("name", name.text.toString().trim())
                    .putString("cc", cc.text.toString().trim())
                    .putBoolean("speak", speakAll.isChecked)
                    .apply()
                brain.reset()
                Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Clear chat") { _, _ ->
                brain.reset(); b.chat.removeAllViews(); greet()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showPermissions() {
        val items = arrayOf(
            "Storage – manage all files (photos, backups, cleaning)",
            "Usage access (screen time)",
            "Make Atlas the default assistant (long-press home)",
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Open permission page")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> requestAllFilesAccess()
                    1 -> tools.openSettings("usage_access")
                    2 -> tools.openSettings("default_apps")
                }
            }
            .show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val DEFAULT_MODEL = "gemini-flash-latest"
    }
}
