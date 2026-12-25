package com.aagna.os.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.aagna.os.brain.EpisodicMemoryStore
import com.aagna.os.brain.KnowsMeGraphStore
import com.aagna.os.brain.MemoryLayer
import com.aagna.os.brain.PrefPolarity
import com.aagna.os.config.AagnaConfig

/**
 * v7.0 Dedicated 5-Tab "What Aagna Knows About Me" Memory Center:
 * Full transparency & instant control over all 5 encrypted on-device layers:
 *   Identity | People | Goals | Prefs & Allergies | Moments
 * Includes 1-tap Add, 1-tap Forget (with 90-day tombstone), Export Summary, and Nuclear Wipe.
 */
class MemoryCenterActivity : AppCompatActivity() {

    private lateinit var config: AagnaConfig
    private lateinit var graphStore: KnowsMeGraphStore
    private lateinit var legacyStore: EpisodicMemoryStore

    private var activeTab = MemoryLayer.IDENTITY
    private val tabBtns = mutableMapOf<MemoryLayer, Button>()
    private lateinit var contentContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = AagnaConfig(this)
        graphStore = KnowsMeGraphStore(this)
        legacyStore = EpisodicMemoryStore(this)

        window.statusBarColor = LiquidGlassTokens.SURFACE_BG
        window.navigationBarColor = LiquidGlassTokens.SURFACE_BG

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(LiquidGlassTokens.SURFACE_BG)
            setPadding(dp(18), dp(38), dp(18), dp(22))
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        topBar.addView(TextView(this).apply {
            text = "What Aagna Knows"
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            textSize = 23f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(Button(this).apply {
            text = "Close"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_SECONDARY)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        })
        root.addView(topBar)

        // 5-Tab Bar
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        listOf(
            MemoryLayer.IDENTITY to "Identity",
            MemoryLayer.PEOPLE to "People",
            MemoryLayer.GOAL to "Goals",
            MemoryLayer.PREFERENCE to "Prefs",
            MemoryLayer.EPISODIC to "Moments"
        ).forEach { (layer, label) ->
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                stateListAnimator = null
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(4) }
                setOnClickListener {
                    activeTab = layer
                    renderActiveTab()
                }
            }
            tabBtns[layer] = btn
            tabRow.addView(btn)
        }
        root.addView(tabRow)

        // Scrollable Tab Body
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        contentContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(contentContainer)
        root.addView(scroll)

        // Footer: Copy Export + Nuclear Wipe
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        footer.addView(Button(this).apply {
            text = "Copy Summary"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
            background = pillBg(0xFF232030.toInt(), 14)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Aagna Memory", graphStore.buildTransparencySummary()))
                Toast.makeText(this@MemoryCenterActivity, "Memory summary copied", Toast.LENGTH_SHORT).show()
            }
        })
        footer.addView(Button(this).apply {
            text = "Wipe All Memory"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_DANGER)
            background = pillBg(0x2AF28B72, 14)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            setOnClickListener { confirmNuclearWipe() }
        })
        root.addView(footer)

        setContentView(root)
        renderActiveTab()
    }

    private fun renderActiveTab() {
        tabBtns.forEach { (layer, btn) ->
            val sel = layer == activeTab
            btn.setTextColor(if (sel) Color.parseColor("#2B1810") else LiquidGlassTokens.TEXT_SECONDARY)
            btn.background = pillBg(if (sel) LiquidGlassTokens.WARM_PEACH else 0xFF1F1D29.toInt(), 99)
        }
        contentContainer.removeAllViews()
        when (activeTab) {
            MemoryLayer.IDENTITY -> renderIdentityTab()
            MemoryLayer.PEOPLE -> renderPeopleTab()
            MemoryLayer.GOAL -> renderGoalsTab()
            MemoryLayer.PREFERENCE -> renderPrefsTab()
            MemoryLayer.EPISODIC -> renderMomentsTab()
        }
    }

    private fun renderIdentityTab() {
        val id = graphStore.load().identity
        val nameIn = inputField("Your Name", id.displayName.ifBlank { config.userDisplayName })
        val roleIn = inputField("Role (e.g. B.Tech Student, AI Founder)", id.roleSummary)
        val cityIn = inputField("City (e.g. Visakhapatnam, Hyderabad)", id.city)
        val wakeIn = inputField("Wake Time (e.g. 07:00)", id.wakeWindow)
        val sleepIn = inputField("Wind-Down Time (e.g. 23:00)", id.sleepWindow)

        contentContainer.addView(nameIn)
        contentContainer.addView(roleIn)
        contentContainer.addView(cityIn)
        contentContainer.addView(wakeIn)
        contentContainer.addView(sleepIn)

        contentContainer.addView(primaryBtn("Save Identity") {
            val name = nameIn.text.toString().trim()
            config.userDisplayName = name
            config.wakeWindow = wakeIn.text.toString().trim().ifBlank { "07:00" }
            config.sleepWindow = sleepIn.text.toString().trim().ifBlank { "23:00" }
            graphStore.updateIdentity {
                it.copy(
                    displayName = name,
                    roleSummary = roleIn.text.toString().trim(),
                    city = cityIn.text.toString().trim(),
                    wakeWindow = config.wakeWindow,
                    sleepWindow = config.sleepWindow
                )
            }
            Toast.makeText(this, "Identity updated", Toast.LENGTH_SHORT).show()
        })
    }

    private fun renderPeopleTab() {
        val nameIn = inputField("Name (e.g. Amma, Rohan)", "")
        val relIn = inputField("Relationship (e.g. mother, roommate, manager)", "")
        val noteIn = inputField("Notes / Nickname (e.g. calls Sunday evening)", "")
        contentContainer.addView(nameIn)
        contentContainer.addView(relIn)
        contentContainer.addView(noteIn)
        contentContainer.addView(primaryBtn("Add to Inner Circle") {
            val n = nameIn.text.toString().trim()
            if (n.isNotEmpty()) {
                graphStore.upsertPerson(n, relIn.text.toString().trim(), notes = noteIn.text.toString().trim(), explicitUser = true)
                renderActiveTab()
            }
        })

        val people = graphStore.load().people
        if (people.isEmpty()) {
            contentContainer.addView(emptyHint("No people saved yet. Add family or close friends so Aagna understands 'Call Amma' or 'Text Rohan'."))
        } else {
            people.forEach { p ->
                val sub = listOf(p.relationship, p.notes).filter { it.isNotBlank() }.joinToString(" · ")
                contentContainer.addView(itemCard(p.canonicalName, sub) {
                    graphStore.forgetPerson(p.id)
                    renderActiveTab()
                })
            }
        }
    }

    private fun renderGoalsTab() {
        val titleIn = inputField("Active Goal (e.g. Ship Aagna v7, GATE DA Prep)", "")
        val dueIn = inputField("Target / Deadline (e.g. Dec 30, Feb 2027)", "")
        contentContainer.addView(titleIn)
        contentContainer.addView(dueIn)
        contentContainer.addView(primaryBtn("Add Goal") {
            val t = titleIn.text.toString().trim()
            if (t.isNotEmpty()) {
                graphStore.upsertGoal(t, dueHint = dueIn.text.toString().trim(), explicitUser = true)
                renderActiveTab()
            }
        })

        val goals = graphStore.load().goals.filterNot { it.completed }
        if (goals.isEmpty()) {
            contentContainer.addView(emptyHint("No active goals yet."))
        } else {
            goals.forEach { g ->
                contentContainer.addView(itemCard(g.title, g.dueHint.ifBlank { g.category }) {
                    graphStore.forgetGoal(g.id)
                    renderActiveTab()
                })
            }
        }
    }

    private fun renderPrefsTab() {
        val valIn = inputField("Preference or Allergy (e.g. Veg Masala Dosa, Allergic to peanuts)", "")
        contentContainer.addView(valIn)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        row.addView(Button(this).apply {
            text = "Save Preference"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(Color.parseColor("#2B1810"))
            background = pillBg(LiquidGlassTokens.WARM_PEACH, 14)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                val v = valIn.text.toString().trim()
                if (v.isNotEmpty()) {
                    graphStore.upsertPreference("pref:${v.take(18)}", "general", v, PrefPolarity.LIKE, explicitUser = true)
                    renderActiveTab()
                }
            }
        })
        row.addView(Button(this).apply {
            text = "Save Strict Avoid"
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            setTextColor(LiquidGlassTokens.STATUS_DANGER)
            background = pillBg(0x2AF28B72, 14)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            setOnClickListener {
                val v = valIn.text.toString().trim()
                if (v.isNotEmpty()) {
                    graphStore.upsertPreference("avoid:${v.take(18)}", "food", v, PrefPolarity.STRICT_AVOID, explicitUser = true)
                    renderActiveTab()
                }
            }
        })
        contentContainer.addView(row)

        val prefs = graphStore.load().preferences
        if (prefs.isEmpty()) {
            contentContainer.addView(emptyHint("No preferences or allergies saved yet."))
        } else {
            prefs.forEach { pr ->
                val badge = if (pr.polarity == PrefPolarity.STRICT_AVOID) "STRICT AVOID · ${pr.domain}" else pr.domain
                contentContainer.addView(itemCard(pr.value, badge) {
                    graphStore.forgetPreference(pr.id)
                    renderActiveTab()
                })
            }
        }
    }

    private fun renderMomentsTab() {
        val epIn = inputField("Add a life note or moment", "")
        contentContainer.addView(epIn)
        contentContainer.addView(primaryBtn("Save Moment") {
            val t = epIn.text.toString().trim()
            if (t.isNotEmpty()) {
                graphStore.addEpisode(t, explicitUser = true)
                renderActiveTab()
            }
        })

        val eps = graphStore.load().episodes
        if (eps.isEmpty()) {
            contentContainer.addView(emptyHint("Aagna automatically distills key moments from your conversations here (unless Private Mode is ON)."))
        } else {
            eps.forEach { ep ->
                contentContainer.addView(itemCard(ep.summary, ep.domain) {
                    graphStore.forgetEpisode(ep.id)
                    renderActiveTab()
                })
            }
        }
    }

    private fun confirmNuclearWipe() {
        AlertDialog.Builder(this)
            .setTitle("Wipe All Memory?")
            .setMessage("This permanently erases your Identity, People, Goals, Preferences, and Moments from this phone.")
            .setPositiveButton("Wipe Everything") { _, _ ->
                graphStore.wipeAll()
                legacyStore.clearAll()
                Toast.makeText(this, "All personal memory wiped", Toast.LENGTH_SHORT).show()
                renderActiveTab()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun itemCard(title: String, subtitle: String, onForget: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(10), dp(12))
            background = pillBg(LiquidGlassTokens.CARD_ELEVATED, 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }

            val col = LinearLayout(this@MemoryCenterActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this@MemoryCenterActivity).apply {
                text = title
                setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
            if (subtitle.isNotBlank()) {
                col.addView(TextView(this@MemoryCenterActivity).apply {
                    text = subtitle
                    setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
                    textSize = 12f
                })
            }
            addView(col)
            addView(Button(this@MemoryCenterActivity).apply {
                text = "Forget"
                isAllCaps = false
                textSize = 12f
                stateListAnimator = null
                setTextColor(LiquidGlassTokens.STATUS_DANGER)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { onForget() }
            })
        }
    }

    private fun inputField(hintText: String, initial: String): EditText = EditText(this).apply {
        hint = hintText
        setHintTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
        setTextColor(LiquidGlassTokens.TEXT_PRIMARY)
        textSize = 14f
        setText(initial)
        background = pillBg(0xFF1F1D29.toInt(), 14)
        setPadding(dp(14), dp(11), dp(14), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
    }

    private fun primaryBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        stateListAnimator = null
        setTextColor(Color.parseColor("#2B1810"))
        background = pillBg(LiquidGlassTokens.WARM_PEACH, 14)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        ).apply { bottomMargin = dp(14) }
        setOnClickListener { onClick() }
    }

    private fun emptyHint(msg: String): TextView = TextView(this).apply {
        text = msg
        setTextColor(LiquidGlassTokens.TEXT_TELEMETRY)
        textSize = 13f
        setPadding(dp(4), dp(8), dp(4), dp(8))
    }

    private fun pillBg(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()
}
