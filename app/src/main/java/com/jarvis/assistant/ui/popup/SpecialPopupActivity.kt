package com.jarvis.assistant.ui.popup

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.R
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Floating adaptive canvas for ARKITAK's self-designed [SpecialPopupEngine] UIs.
 * Supports arbitrary AI-authored HTML5/CSS3/SVG/JS designs, incremental live feature & slot
 * updates without reloading, interactive follow-up chips, and direct in-popup follow-up/redesign input.
 */
class SpecialPopupActivity : ComponentActivity() {

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context.applicationContext, SpecialPopupActivity::class.java)
    }

    private val paletteBgCard = Color.parseColor("#F2061328")
    private val paletteBgInner = Color.parseColor("#D90A1C3A")
    private val paletteChipBg = Color.parseColor("#660E2752")
    private val paletteTextPrimary = Color.parseColor("#F1F7FF")
    private val paletteTextMuted = Color.parseColor("#94B3D8")

    private var currentAccentColor: Int = Color.parseColor("#38BDF8")
    private var loadedHtmlRevision: Int = -1
    private var appliedPatchId: Int = -1
    private var lastFollowUpSignature: String = ""

    private lateinit var cardContainer: LinearLayout
    private lateinit var accentDot: View
    private lateinit var tvTitle: TextView
    private lateinit var tvSubtitle: TextView
    private lateinit var progressUpdating: ProgressBar
    private lateinit var tvUpdatingBadge: TextView
    private lateinit var webView: WebView
    private lateinit var followUpScroll: HorizontalScrollView
    private lateinit var followUpStrip: LinearLayout
    private lateinit var etFollowUp: EditText
    private lateinit var btnSendFollowUp: ImageButton

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val lp = attributes
            lp.dimAmount = 0.70f
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                lp.blurBehindRadius = 46
            }
            attributes = lp
        }

        setContentView(buildUi())
        observeEngineState()
    }

    override fun onResume() {
        super.onResume()
        SpecialPopupEngine.setVisibleOnScreen(true)
    }

    override fun onPause() {
        super.onPause()
        SpecialPopupEngine.setVisibleOnScreen(false)
    }

    override fun onDestroy() {
        SpecialPopupEngine.setVisibleOnScreen(false)
        if (isFinishing) {
            SpecialPopupEngine.closePopup()
        }
        if (::webView.isInitialized) {
            try {
                webView.removeJavascriptInterface("ArkitakNative")
                webView.destroy()
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun applyRipple(v: View) {
        val out = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            v.foreground = ContextCompat.getDrawable(this, out.resourceId)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi(): View {
        val rootScrim = FrameLayout(this).apply {
            tag = "special_popup_scrim"
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#66020817"))
            setOnClickListener {
                SpecialPopupEngine.closePopup()
                finish()
            }
        }

        val dm = resources.displayMetrics
        val cardWidth = if (dm.widthPixels > 0) {
            minOf((dm.widthPixels * 0.94f).toInt(), dp(640))
        } else {
            dp(540)
        }
        val maxCardHeight = if (dm.heightPixels > 0) {
            (dm.heightPixels * 0.88f).toInt()
        } else {
            dp(680)
        }

        cardContainer = LinearLayout(this).apply {
            tag = "special_popup_card"
            orientation = LinearLayout.VERTICAL
            elevation = dp(20).toFloat()
            background = buildCardBackground(currentAccentColor)
            isClickable = true
            isFocusable = true
        }

        // 1. Sleek Native Header Strip
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(10), dp(10))
        }

        accentDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(currentAccentColor)
            }
        }
        header.addView(
            accentDot,
            LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                rightMargin = dp(10)
            }
        )

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        tvTitle = TextView(this).apply {
            tag = "special_popup_title"
            text = getString(R.string.special_popup_default_title)
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(paletteTextPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSubtitle = TextView(this).apply {
            tag = "special_popup_subtitle"
            text = getString(R.string.special_popup_live_badge)
            textSize = 11.5f
            setTextColor(paletteTextMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSubtitle)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnClose = ImageButton(this).apply {
            tag = "special_popup_close"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = getString(R.string.special_popup_close_desc)
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            imageTintList = ColorStateList.valueOf(paletteTextPrimary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paletteChipBg)
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            applyRipple(this)
            setOnClickListener {
                SpecialPopupEngine.closePopup()
                finish()
            }
        }
        header.addView(btnClose, LinearLayout.LayoutParams(dp(48), dp(48)))
        cardContainer.addView(header)

        // Updating status bar + pill
        val updatingRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        progressUpdating = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "special_popup_progress"
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = ColorStateList.valueOf(currentAccentColor)
        }
        tvUpdatingBadge = TextView(this).apply {
            tag = "special_popup_updating_badge"
            text = getString(R.string.special_popup_updating)
            textSize = 11.5f
            setTextColor(currentAccentColor)
            setPadding(dp(16), dp(2), dp(16), dp(6))
            visibility = View.GONE
        }
        updatingRow.addView(progressUpdating, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        updatingRow.addView(tvUpdatingBadge)
        cardContainer.addView(updatingRow)

        // Thin divider
        cardContainer.addView(
            View(this).apply { setBackgroundColor(Color.parseColor("#2238BDF8")) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        )

        // 2. Unlimited Self-Designed Canvas (WebView)
        webView = WebView(this).apply {
            tag = "special_popup_webview"
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                setSupportMultipleWindows(false)
                cacheMode = WebSettings.LOAD_NO_CACHE
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            addJavascriptInterface(ArkitakJsBridge(), "ArkitakNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val host = request?.url?.host?.lowercase().orEmpty()
                    return host != "arkitak.local"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val cur = SpecialPopupEngine.state.value
                    val patch = cur.incrementalPatch
                    if (patch != null && patch.patchId != appliedPatchId) {
                        applyIncrementalPatch(patch)
                    }
                }
            }
        }
        cardContainer.addView(
            webView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 3. Follow-Up Chips Row (AI-suggested contextual next steps)
        followUpStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(4))
        }
        followUpScroll = HorizontalScrollView(this).apply {
            tag = "special_popup_followups_scroll"
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(followUpStrip)
        }
        cardContainer.addView(
            followUpScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // 4. Direct Follow-Up / Modify Popup Input Bar
        val inputFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
        }
        val inputShell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(4), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(paletteBgInner)
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
        }
        etFollowUp = EditText(this).apply {
            tag = "special_popup_input"
            hint = getString(R.string.special_popup_input_hint)
            setTextColor(paletteTextPrimary)
            setHintTextColor(paletteTextMuted)
            textSize = 13f
            background = null
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            minimumHeight = dp(48)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitInputFollowUp()
                    true
                } else false
            }
        }
        btnSendFollowUp = ImageButton(this).apply {
            tag = "special_popup_send"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = getString(R.string.special_popup_send_desc)
            setImageResource(android.R.drawable.ic_menu_send)
            imageTintList = ColorStateList.valueOf(currentAccentColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paletteChipBg)
            }
            applyRipple(this)
            setOnClickListener { submitInputFollowUp() }
        }
        inputShell.addView(etFollowUp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputShell.addView(btnSendFollowUp, LinearLayout.LayoutParams(dp(48), dp(48)))
        inputFooter.addView(inputShell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cardContainer.addView(inputFooter)

        val cardLp = FrameLayout.LayoutParams(cardWidth, maxCardHeight, Gravity.CENTER)
        rootScrim.addView(cardContainer, cardLp)

        ViewCompat.setOnApplyWindowInsetsListener(rootScrim) { v, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        return rootScrim
    }

    private fun observeEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SpecialPopupEngine.state.collect { state ->
                    if (!state.isOpen && loadedHtmlRevision > 0) {
                        finish()
                        return@collect
                    }
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: SpecialPopupState) {
        val accent = runCatching { Color.parseColor(state.accentColorHex) }.getOrDefault(Color.parseColor("#38BDF8"))
        if (accent != currentAccentColor) {
            currentAccentColor = accent
            cardContainer.background = buildCardBackground(accent)
            (accentDot.background as? GradientDrawable)?.setColor(accent)
            progressUpdating.indeterminateTintList = ColorStateList.valueOf(accent)
            tvUpdatingBadge.setTextColor(accent)
            btnSendFollowUp.imageTintList = ColorStateList.valueOf(accent)
        }

        tvTitle.text = state.title.ifBlank { getString(R.string.special_popup_default_title) }
        tvSubtitle.text = state.subtitle.ifBlank { getString(R.string.special_popup_live_badge) }

        progressUpdating.visibility = if (state.isUpdating) View.VISIBLE else View.GONE
        tvUpdatingBadge.visibility = if (state.isUpdating) View.VISIBLE else View.GONE
        if (state.isUpdating && state.updatingStatus.isNotBlank()) {
            tvUpdatingBadge.text = state.updatingStatus
        }

        if (state.rawHtml.isNotBlank() && state.htmlRevision != loadedHtmlRevision) {
            loadedHtmlRevision = state.htmlRevision
            appliedPatchId = state.incrementalPatch?.patchId ?: -1
            val htmlDoc = SpecialPopupEngine.composeDocument(state)
            webView.loadDataWithBaseURL("https://arkitak.local/", htmlDoc, "text/html", "UTF-8", null)
        } else {
            val patch = state.incrementalPatch
            if (patch != null && patch.patchId != appliedPatchId) {
                applyIncrementalPatch(patch)
            }
        }

        renderFollowUpChips(state.followUps, accent)
    }

    private fun applyIncrementalPatch(patch: PendingDomPatch) {
        appliedPatchId = patch.patchId
        val jsCall = when (patch.type) {
            "slots" -> "window.__arkitakApplySlots && window.__arkitakApplySlots(${patch.payloadJson});"
            "append_feature" -> {
                val obj = runCatching { JSONObject(patch.payloadJson) }.getOrNull() ?: return
                "window.__arkitakInjectFeature && window.__arkitakInjectFeature(${JSONObject.quote(obj.optString("feature_id"))}, ${JSONObject.quote(obj.optString("html"))}, false);"
            }
            "prepend_feature" -> {
                val obj = runCatching { JSONObject(patch.payloadJson) }.getOrNull() ?: return
                "window.__arkitakInjectFeature && window.__arkitakInjectFeature(${JSONObject.quote(obj.optString("feature_id"))}, ${JSONObject.quote(obj.optString("html"))}, true);"
            }
            "remove_feature" -> {
                val obj = runCatching { JSONObject(patch.payloadJson) }.getOrNull() ?: return
                "window.__arkitakRemoveFeature && window.__arkitakRemoveFeature(${JSONObject.quote(obj.optString("feature_id"))});"
            }
            "data" -> "window.__arkitakSetData && window.__arkitakSetData(${patch.payloadJson});"
            else -> return
        }
        webView.evaluateJavascript(jsCall, null)
    }

    private fun renderFollowUpChips(chips: List<SpecialPopupFollowUp>, accent: Int) {
        val signature = chips.joinToString("|") { "${it.label}=>${it.prompt}" }
        if (signature == lastFollowUpSignature) return
        lastFollowUpSignature = signature

        followUpStrip.removeAllViews()
        if (chips.isEmpty()) {
            followUpScroll.visibility = View.GONE
            return
        }
        followUpScroll.visibility = View.VISIBLE
        chips.forEachIndexed { idx, chip ->
            val btn = TextView(this).apply {
                tag = "special_popup_followup_$idx"
                text = chip.label
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setTextColor(paletteTextPrimary)
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor((accent and 0x00FFFFFF) or 0x26000000)
                    setStroke(dp(1), (accent and 0x00FFFFFF) or 0xAA000000.toInt())
                }
                applyRipple(this)
                setOnClickListener {
                    SpecialPopupEngine.dispatchFollowUp(applicationContext, chip.prompt)
                }
            }
            followUpStrip.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = dp(8)
                }
            )
        }
    }

    private fun submitInputFollowUp() {
        val text = etFollowUp.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        etFollowUp.setText("")
        SpecialPopupEngine.dispatchFollowUp(applicationContext, text)
    }

    private fun buildCardBackground(accent: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(paletteBgCard, Color.parseColor("#EC040D1E"))
        ).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), (accent and 0x00FFFFFF) or 0x88000000.toInt())
        }

    private inner class ArkitakJsBridge {
        @JavascriptInterface
        fun ask(prompt: String?) {
            val clean = prompt?.trim().orEmpty()
            if (clean.isBlank()) return
            runOnUiThread {
                SpecialPopupEngine.dispatchFollowUp(applicationContext, clean)
            }
        }

        @JavascriptInterface
        fun sendData(eventName: String?, payloadJson: String?) {
            val evt = eventName?.trim().orEmpty().ifBlank { "interaction" }
            val payload = payloadJson?.trim().orEmpty()
            runOnUiThread {
                SpecialPopupEngine.dispatchFollowUp(
                    applicationContext,
                    "[Popup UI Interaction: event=$evt, payload=$payload] Update the active Special Popup accordingly."
                )
            }
        }

        @JavascriptInterface
        fun setState(key: String?, valueJson: String?) {
            val k = key?.trim().orEmpty()
            if (k.isBlank()) return
            val parsed: Any? = runCatching {
                JSONObject("{\"v\":${valueJson ?: "null"}}").get("v")
            }.getOrNull()
            SpecialPopupEngine.updateWidgetStateValue(applicationContext, k, parsed)
        }

        @JavascriptInterface
        fun toast(message: String?) {
            val clean = message?.trim().orEmpty()
            if (clean.isBlank()) return
            runOnUiThread {
                Toast.makeText(applicationContext, clean, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread {
                SpecialPopupEngine.closePopup()
                finish()
            }
        }
    }
}
