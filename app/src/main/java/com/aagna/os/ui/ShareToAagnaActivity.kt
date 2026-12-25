package com.aagna.os.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aagna.os.brain.AssistantPersona
import com.aagna.os.brain.CommitmentStore
import com.aagna.os.brain.EpisodicMemoryStore
import com.aagna.os.brain.KnowsMeGraphStore
import com.aagna.os.brain.PersonalBrainEngine
import com.aagna.os.config.AagnaConfig
import com.aagna.os.security.DataSource
import com.aagna.os.security.PrivacyEgressInterceptor
import com.aagna.os.security.PromptInjectionFirewall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * v6.0 Beast Mode — Universal Share-to-Aagna & "Ask Aagna" Text-Selection Sheet:
 * - Handles ACTION_SEND (text, image, PDF, audio), ACTION_SEND_MULTIPLE, and
 *   ACTION_PROCESS_TEXT ("Ask Aagna" inside Chrome, WhatsApp, Gmail, PDFs).
 * - Copies shared content:// URIs safely into cacheDir/shared_tmp/ inside onCreate().
 * - Runs all untrusted shared text through PromptInjectionFirewall + PrivacyRedactor.
 * - Supports 1-tap Replace-in-Place when launched via editable ACTION_PROCESS_TEXT.
 */
class ShareToAagnaActivity : AppCompatActivity() {

    private lateinit var config: AagnaConfig
    private lateinit var graphStore: KnowsMeGraphStore
    private lateinit var memoryStore: EpisodicMemoryStore
    private lateinit var commitmentStore: CommitmentStore
    private lateinit var brain: PersonalBrainEngine

    private lateinit var resultView: TextView
    private lateinit var replaceBtn: Button
    private lateinit var copyBtn: Button
    private var sharedText: String = ""
    private var isProcessTextEditable: Boolean = false
    private var latestAnswer: String = ""

    private val httpClient = OkHttpClient.Builder()
        .addInterceptor(PrivacyEgressInterceptor())
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AagnaConfig(this)
        graphStore = KnowsMeGraphStore(this)
        memoryStore = EpisodicMemoryStore(this)
        commitmentStore = CommitmentStore(this)
        brain = PersonalBrainEngine(httpClient, memoryStore, commitmentStore, graphStore)

        extractIncomingContent(intent)

        window.statusBarColor = LiquidGlassTokens.SURFACE_BG
        window.navigationBarColor = LiquidGlassTokens.SURFACE_BG

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(LiquidGlassTokens.SURFACE_BG)
            setPadding(dp(20), dp(36), dp(20), dp(24))
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        val mascot = MascotCanvasView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(10) }
        }
        header.addView(mascot)
        header.addView(TextView(this).apply {
            text = "Ask Aagna"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(this).apply {
            text = "Close"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        })
        root.addView(header)

        // Shared snippet preview
        root.addView(TextView(this).apply {
            text = sharedText.ifBlank { "Shared item ready for Aagna." }.take(260)
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            textSize = 13f
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(LiquidGlassTokens.CARD_ELEVATED)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        // 1-tap Action Chips
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        listOf(
            "Summarize" to "Summarize this concisely in 2-3 clear sentences:",
            "Reply" to "Draft a warm, polite, ready-to-send reply to this:",
            "Explain" to "Explain this simply in plain language:",
            "Save" to "SAVE_MEMORY"
        ).forEach { (label, instruction) ->
            chipRow.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                stateListAnimator = null
                setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
                background = GradientDrawable().apply {
                    setColor(0xFF1F2638.toInt())
                    cornerRadius = dp(99).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
                setOnClickListener {
                    if (instruction == "SAVE_MEMORY") {
                        if (sharedText.isNotBlank() && !config.incognitoMode) {
                            graphStore.addEpisode(sharedText.take(115), domain = "shared", explicitUser = true)
                            resultView.text = "Saved securely to your Knows Me memory."
                        } else {
                            resultView.text = if (config.incognitoMode) "Private Mode is ON — memory saving paused." else "Nothing to save."
                        }
                    } else {
                        runAagnaAction(instruction)
                    }
                }
            })
        }
        root.addView(chipRow)

        // Result Scroll
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        resultView = TextView(this).apply {
            text = "Tap an action above and Aagna will handle it instantly."
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 15f
            lineHeight = dp(22)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(LiquidGlassTokens.CARD_ELEVATED)
                cornerRadius = dp(18).toFloat()
            }
        }
        scroll.addView(resultView)
        root.addView(scroll)

        // Bottom actions (Copy + optional Replace-in-Place)
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        copyBtn = Button(this).apply {
            text = "Copy Answer"
            isAllCaps = false
            textSize = 14f
            stateListAnimator = null
            visibility = View.GONE
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(LiquidGlassTokens.ACCENT_INDIGO)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Aagna", latestAnswer))
                Toast.makeText(this@ShareToAagnaActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        replaceBtn = Button(this).apply {
            text = "Replace Text"
            isAllCaps = false
            textSize = 14f
            stateListAnimator = null
            visibility = View.GONE
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(LiquidGlassTokens.STATUS_OK)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
            setOnClickListener {
                setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, latestAnswer))
                finish()
            }
        }
        bottomRow.addView(copyBtn)
        bottomRow.addView(replaceBtn)
        root.addView(bottomRow)

        setContentView(root)
    }

    private fun extractIncomingContent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_PROCESS_TEXT -> {
                sharedText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty().trim()
                isProcessTextEditable = !intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            }
            Intent.ACTION_SEND -> {
                val txt = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
                val subj = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                val copied = uri?.let { copyUriToCache(it) }
                sharedText = buildString {
                    if (subj.isNotBlank()) append(subj).append("\n")
                    if (txt.isNotBlank()) append(txt)
                    if (copied != null) append("\n[Shared file cached: ${copied.name} (${copied.length() / 1024} KB)]")
                }.trim()
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }.orEmpty()
                val saved = uris.take(5).mapNotNull { copyUriToCache(it) }
                sharedText = "Shared ${saved.size} file(s): ${saved.joinToString(", ") { it.name }}"
            }
        }
    }

    private fun copyUriToCache(uri: Uri): File? {
        return try {
            val dir = File(cacheDir, "shared_tmp").apply { mkdirs() }
            val out = File(dir, "share_${System.currentTimeMillis()}.tmp")
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun runAagnaAction(instruction: String) {
        if (sharedText.isBlank()) {
            resultView.text = "No text was shared."
            return
        }
        resultView.text = "Aagna is thinking..."
        val envelope = PromptInjectionFirewall.wrapUntrusted(DataSource.CLIPBOARD, sharedText)
        val prompt = "$instruction\n${envelope.wrappedText}"
        lifecycleScope.launch {
            val reply = withContext(Dispatchers.IO) {
                brain.converse(
                    apiKey = config.sarvamApiKey,
                    utterance = prompt,
                    langCode = config.defaultLang,
                    persona = AssistantPersona.fromKey(config.personaMode),
                    userName = config.userDisplayName,
                    personalVaultCtx = "",
                    unreadNotifSummary = "",
                    incognitoMode = config.incognitoMode
                )
            }
            latestAnswer = reply.spokenReply
            resultView.text = latestAnswer
            copyBtn.visibility = View.VISIBLE
            if (isProcessTextEditable && latestAnswer.isNotBlank()) {
                replaceBtn.visibility = View.VISIBLE
            }
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()
}
