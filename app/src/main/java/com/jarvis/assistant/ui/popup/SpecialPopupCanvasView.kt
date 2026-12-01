package com.jarvis.assistant.ui.popup

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import org.json.JSONObject
import kotlin.math.abs

/**
 * Shared futuristic Cyber-Glass HUD container used by both [SpecialPopupOverlay] (floating
 * WindowManager overlay over any app) and [SpecialPopupActivity] (fallback Activity host).
 */
@SuppressLint("ViewConstructor", "SetJavaScriptEnabled")
class SpecialPopupCanvasView(
    context: Context,
    private val onRequestClose: () -> Unit,
    private val onDragBy: ((dx: Int, dy: Int) -> Unit)? = null
) : LinearLayout(context) {

    private val paletteGlassTop = Color.parseColor("#D4061024")
    private val paletteGlassMid = Color.parseColor("#E3091632")
    private val paletteGlassBot = Color.parseColor("#EC030917")
    private val paletteInputGlass = Color.parseColor("#99050F23")
    private val paletteChipGlass = Color.parseColor("#33102A54")
    private val paletteTextPrimary = Color.parseColor("#F1F7FF")
    private val paletteTextMuted = Color.parseColor("#8FB4DB")

    private var currentAccentColor: Int = Color.parseColor("#38BDF8")
    private var loadedHtmlRevision: Int = -1
    private var appliedPatchId: Int = -1
    private var lastFollowUpSignature: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    private val topNeonBar: View
    private val headerBar: LinearLayout
    private val accentDot: View
    private val tvHudMicro: TextView
    private val tvTitle: TextView
    private val tvSubtitle: TextView
    private val dividerGlow: View
    private val progressUpdating: ProgressBar
    private val tvUpdatingBadge: TextView
    private val webView: WebView
    private val followUpScroll: HorizontalScrollView
    private val followUpStrip: LinearLayout
    private val inputShell: LinearLayout
    private val etFollowUp: EditText
    private val btnSendFollowUp: ImageButton

    init {
        tag = "special_popup_card"
        orientation = VERTICAL
        elevation = dp(24).toFloat()
        background = buildCyberGlassBackground(currentAccentColor)
        isClickable = true
        isFocusable = true
        clipToPadding = true
        clipToOutline = true

        // Top luminous cyber laser bar
        topNeonBar = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(4).toFloat()
                setColor(currentAccentColor)
            }
        }
        addView(
            topNeonBar,
            LayoutParams(dp(52), dp(3)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(8)
            }
        )

        // 1. Cyber-Glass Header (draggable when hosted inside WindowManager overlay)
        headerBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(10), dp(10))
        }

        accentDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(currentAccentColor)
                setStroke(dp(2), (currentAccentColor and 0x00FFFFFF) or 0x55000000)
            }
        }
        headerBar.addView(
            accentDot,
            LayoutParams(dp(11), dp(11)).apply {
                rightMargin = dp(10)
            }
        )

        val titleCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        tvHudMicro = TextView(context).apply {
            text = if (onDragBy != null) "ARKITAK // CYBER HUD  ⋮⋮" else "ARKITAK // CYBER HUD"
            textSize = 9.5f
            letterSpacing = 0.14f
            typeface = Typeface.MONOSPACE
            setTextColor(currentAccentColor)
            maxLines = 1
        }
        tvTitle = TextView(context).apply {
            tag = "special_popup_title"
            text = context.getString(R.string.special_popup_default_title)
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(paletteTextPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSubtitle = TextView(context).apply {
            tag = "special_popup_subtitle"
            text = context.getString(R.string.special_popup_live_badge)
            textSize = 11.5f
            setTextColor(paletteTextMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvHudMicro)
        titleCol.addView(tvTitle)
        titleCol.addView(tvSubtitle)
        headerBar.addView(titleCol, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnClose = ImageButton(context).apply {
            tag = "special_popup_close"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = context.getString(R.string.special_popup_close_desc)
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            imageTintList = ColorStateList.valueOf(paletteTextPrimary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paletteChipGlass)
                setStroke(dp(1), (currentAccentColor and 0x00FFFFFF) or 0x77000000)
            }
            applyRipple(this)
            setOnClickListener {
                SpecialPopupEngine.closePopup()
                onRequestClose()
            }
        }
        headerBar.addView(btnClose, LayoutParams(dp(44), dp(44)))
        if (onDragBy != null) {
            attachHeaderDrag(headerBar, onDragBy)
        }
        addView(headerBar)

        // Luminous horizontal hairline divider
        dividerGlow = View(context).apply {
            background = buildDividerGradient(currentAccentColor)
        }
        addView(dividerGlow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        // Live updating bar + badge
        progressUpdating = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "special_popup_progress"
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = ColorStateList.valueOf(currentAccentColor)
        }
        tvUpdatingBadge = TextView(context).apply {
            tag = "special_popup_updating_badge"
            text = context.getString(R.string.special_popup_updating)
            textSize = 11.5f
            setTextColor(currentAccentColor)
            setPadding(dp(16), dp(4), dp(16), dp(4))
            visibility = View.GONE
        }
        addView(progressUpdating, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        addView(tvUpdatingBadge)

        // 2. Dynamic Cyber-Glass WebView Canvas
        webView = WebView(context).apply {
            tag = "special_popup_webview"
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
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
        addView(
            webView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 3. Follow-Up Cyber Pills Strip
        followUpStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(4))
        }
        followUpScroll = HorizontalScrollView(context).apply {
            tag = "special_popup_followups_scroll"
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(followUpStrip)
        }
        addView(
            followUpScroll,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // 4. Frosted Cyber Input Bar
        val inputFooter = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
        }
        inputShell = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(2), dp(5), dp(2))
            background = buildInputShellBackground(currentAccentColor)
        }
        etFollowUp = EditText(context).apply {
            tag = "special_popup_input"
            hint = context.getString(R.string.special_popup_input_hint)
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
                } else {
                    false
                }
            }
        }
        btnSendFollowUp = ImageButton(context).apply {
            tag = "special_popup_send"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = context.getString(R.string.special_popup_send_desc)
            setImageResource(android.R.drawable.ic_menu_send)
            imageTintList = ColorStateList.valueOf(currentAccentColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((currentAccentColor and 0x00FFFFFF) or 0x2B000000)
                setStroke(dp(1), (currentAccentColor and 0x00FFFFFF) or 0x66000000)
            }
            applyRipple(this)
            setOnClickListener { submitInputFollowUp() }
        }
        inputShell.addView(etFollowUp, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputShell.addView(btnSendFollowUp, LayoutParams(dp(44), dp(44)))
        inputFooter.addView(inputShell, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(inputFooter)
    }

    fun renderState(state: SpecialPopupState) {
        val accent = runCatching { Color.parseColor(state.accentColorHex) }.getOrDefault(Color.parseColor("#38BDF8"))
        if (accent != currentAccentColor) {
            currentAccentColor = accent
            background = buildCyberGlassBackground(accent)
            (topNeonBar.background as? GradientDrawable)?.setColor(accent)
            (accentDot.background as? GradientDrawable)?.apply {
                setColor(accent)
                setStroke(dp(2), (accent and 0x00FFFFFF) or 0x55000000)
            }
            tvHudMicro.setTextColor(accent)
            dividerGlow.background = buildDividerGradient(accent)
            progressUpdating.indeterminateTintList = ColorStateList.valueOf(accent)
            tvUpdatingBadge.setTextColor(accent)
            inputShell.background = buildInputShellBackground(accent)
            btnSendFollowUp.imageTintList = ColorStateList.valueOf(accent)
            btnSendFollowUp.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((accent and 0x00FFFFFF) or 0x2B000000)
                setStroke(dp(1), (accent and 0x00FFFFFF) or 0x66000000)
            }
        }

        tvTitle.text = state.title.ifBlank { context.getString(R.string.special_popup_default_title) }
        tvSubtitle.text = state.subtitle.ifBlank { context.getString(R.string.special_popup_live_badge) }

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

    fun destroyView() {
        try {
            webView.removeJavascriptInterface("ArkitakNative")
            webView.destroy()
        } catch (_: Exception) {
        }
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
            val btn = TextView(context).apply {
                tag = "special_popup_followup_$idx"
                text = chip.label
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minimumWidth = dp(48)
                minimumHeight = dp(44)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setTextColor(paletteTextPrimary)
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor((accent and 0x00FFFFFF) or 0x28000000)
                    setStroke(dp(1), (accent and 0x00FFFFFF) or 0x99000000.toInt())
                }
                applyRipple(this)
                setOnClickListener {
                    SpecialPopupEngine.dispatchFollowUp(context.applicationContext, chip.prompt)
                }
            }
            followUpStrip.addView(
                btn,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = dp(8)
                }
            )
        }
    }

    private fun submitInputFollowUp() {
        val text = etFollowUp.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        etFollowUp.setText("")
        hideKeyboard()
        SpecialPopupEngine.dispatchFollowUp(context.applicationContext, text)
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(etFollowUp.windowToken, 0)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHeaderDrag(handle: View, onDrag: (Int, Int) -> Unit) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var dragging = false
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    lastX = ev.rawX
                    lastY = ev.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && (abs(ev.rawX - downX) > slop || abs(ev.rawY - downY) > slop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val dx = (ev.rawX - lastX).toInt()
                        val dy = (ev.rawY - lastY).toInt()
                        lastX = ev.rawX
                        lastY = ev.rawY
                        onDrag(dx, dy)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    dragging = false
                    wasDragging
                }
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun applyRipple(v: View) {
        val out = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            v.foreground = ContextCompat.getDrawable(context, out.resourceId)
        }
    }

    private fun buildCyberGlassBackground(accent: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(paletteGlassTop, paletteGlassMid, paletteGlassBot)
        ).apply {
            cornerRadius = dp(26).toFloat()
            setStroke(dp(1) + 1, (accent and 0x00FFFFFF) or 0x99000000.toInt())
        }

    private fun buildInputShellBackground(accent: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(paletteInputGlass)
            setStroke(dp(1), (accent and 0x00FFFFFF) or 0x55000000)
        }

    private fun buildDividerGradient(accent: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                Color.TRANSPARENT,
                (accent and 0x00FFFFFF) or 0x88000000.toInt(),
                Color.TRANSPARENT
            )
        )

    private inner class ArkitakJsBridge {
        @JavascriptInterface
        fun ask(prompt: String?) {
            val clean = prompt?.trim().orEmpty()
            if (clean.isBlank()) return
            mainHandler.post {
                SpecialPopupEngine.dispatchFollowUp(context.applicationContext, clean)
            }
        }

        @JavascriptInterface
        fun sendData(eventName: String?, payloadJson: String?) {
            val evt = eventName?.trim().orEmpty().ifBlank { "interaction" }
            val payload = payloadJson?.trim().orEmpty()
            mainHandler.post {
                SpecialPopupEngine.dispatchFollowUp(
                    context.applicationContext,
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
            SpecialPopupEngine.updateWidgetStateValue(context.applicationContext, k, parsed)
        }

        @JavascriptInterface
        fun toast(message: String?) {
            val clean = message?.trim().orEmpty()
            if (clean.isBlank()) return
            mainHandler.post {
                Toast.makeText(context.applicationContext, clean, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun close() {
            mainHandler.post {
                SpecialPopupEngine.closePopup()
                onRequestClose()
            }
        }
    }
}
