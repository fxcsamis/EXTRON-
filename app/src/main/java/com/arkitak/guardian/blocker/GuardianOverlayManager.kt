/*
 * Ported from AmniShield OverlayManager & Breathing Block Overlay
 * (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.blocker

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.arkitak.guardian.data.GuardianDataStore
import com.arkitak.guardian.ui.theme.GuardianAppTheme
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Displays an immediate AmniShield-style Mindful Breathing & Block Overlay over any foreground
 * app using WindowManager TYPE_APPLICATION_OVERLAY when "Draw over other apps" is granted.
 *
 * Unlike background startActivity() calls (which MIUI / HyperOS / Android 14+ frequently suppress
 * when invoked from background services), TYPE_APPLICATION_OVERLAY renders reliably in <3ms
 * without ComposeView Recomposer overhead.
 */
object GuardianOverlayManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isShowingFlag = AtomicBoolean(false)

    @Volatile
    private var activeOverlayView: View? = null

    @Volatile
    private var activeWindowManager: WindowManager? = null

    @Volatile
    private var activeAnimator: ValueAnimator? = null

    @Volatile
    private var activeCountdownRunnable: Runnable? = null

    @Volatile
    private var shownAtElapsedMs: Long = 0L

    @Volatile
    var lastShownTargetName: String? = null
        private set

    @Volatile
    var lastShownSource: String? = null
        private set

    fun isShowing(): Boolean = isShowingFlag.get() && activeOverlayView != null

    fun canDrawOverlays(context: Context): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (_: Throwable) {
        false
    }

    /**
     * Shows or updates the blocking overlay on the main thread.
     * Returns true if WindowManager overlay display was initiated/scheduled, false if overlay
     * permission is not granted (caller should fall back to GuardianBlockActivity).
     */
    fun show(
        context: Context,
        targetName: String,
        packageName: String,
        source: String,
        reason: String,
        strictLocked: Boolean = false,
        onGoHomeExtra: (() -> Unit)? = null
    ): Boolean {
        val app = context.applicationContext
        if (!canDrawOverlays(app)) return false

        lastShownTargetName = targetName
        lastShownSource = source

        val showAction = Runnable {
            showOnMainThread(
                app = app,
                targetName = targetName,
                packageName = packageName,
                source = source,
                reason = reason,
                strictLocked = strictLocked,
                onGoHomeExtra = onGoHomeExtra
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showAction.run()
        } else {
            mainHandler.post(showAction)
        }
        return true
    }

    fun dismiss() {
        val action = Runnable { dismissOnMainThread() }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Dismisses the overlay automatically only if it has already been visible long enough
     * so an immediate HOME transition doesn't kill the overlay before the user sees it.
     */
    fun dismissIfReturnedHome(minVisibleMs: Long = 1_200L) {
        if (!isShowing()) return
        if (android.os.SystemClock.elapsedRealtime() - shownAtElapsedMs >= minVisibleMs) {
            dismiss()
        }
    }

    private fun showOnMainThread(
        app: Context,
        targetName: String,
        packageName: String,
        source: String,
        reason: String,
        strictLocked: Boolean,
        onGoHomeExtra: (() -> Unit)?
    ) {
        dismissOnMainThread()
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val palette = resolvePalette(app)
        val density = app.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = object : FrameLayout(app) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    triggerGoHome(app, onGoHomeExtra)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(palette.scrimColor)
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(20), dp(36), dp(20), dp(36))
        }

        val card = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(24), dp(22), dp(22))
            background = GradientDrawable().apply {
                setColor(palette.cardColor)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), palette.outlineColor)
            }
            elevation = dp(18).toFloat()
        }

        val badgeText = TextView(app).apply {
            text = when {
                source == "STRIKE_ADDICTION_LOCK" -> "ARKITAK Strike • Health Lock (Unbypassable)"
                strictLocked -> "Arkitak Guardian • Strict Lock"
                else -> "Arkitak Guardian • Mindful Pause"
            }
            setTextColor(palette.primaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(palette.primaryContainerColor)
                cornerRadius = dp(50).toFloat()
            }
        }
        card.addView(badgeText, wrapParams())

        val breathingView = MindfulBreathingRingView(app, palette.primaryColor, palette.secondaryColor, palette.onPrimaryColor)
        val ringLp = LinearLayout.LayoutParams(dp(168), dp(168)).apply {
            topMargin = dp(18)
            bottomMargin = dp(14)
        }
        card.addView(breathingView, ringLp)

        val titleView = TextView(app).apply {
            text = "$targetName Paused"
            setTextColor(palette.onSurfaceColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        card.addView(titleView, matchWrapParams())

        val subtitleView = TextView(app).apply {
            text = "Take a mindful breath. Protect your attention."
            setTextColor(palette.mutedTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(14))
        }
        card.addView(subtitleView, matchWrapParams())

        val reasonBox = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(palette.innerCardColor)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), palette.outlineColor)
            }
        }
        val ruleLabel = TextView(app).apply {
            text = "RULE: ${source.replace('_', ' ')}"
            setTextColor(if (strictLocked) palette.errorColor else palette.primaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val reasonText = TextView(app).apply {
            text = reason.ifBlank { "Blocked by Arkitak Guardian ($packageName)." }
            setTextColor(palette.onSurfaceColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(4), 0, 0)
        }
        reasonBox.addView(ruleLabel, matchWrapParams())
        reasonBox.addView(reasonText, matchWrapParams())
        card.addView(reasonBox, matchWrapParams().apply { bottomMargin = dp(18) })

        val homeBtn = Button(app).apply {
            text = "Go Home"
            isAllCaps = false
            setTextColor(palette.onPrimaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(palette.primaryColor)
                cornerRadius = dp(14).toFloat()
            }
            contentDescription = "Exit to Home Screen"
            setOnClickListener { triggerGoHome(app, onGoHomeExtra) }
        }
        card.addView(
            homeBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        )

        val openGuardianBtn = Button(app).apply {
            text = "Open Arkitak Guardian"
            isAllCaps = false
            setTextColor(palette.primaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), palette.outlineColor)
            }
            contentDescription = "Open Arkitak Guardian Settings"
            setOnClickListener {
                dismissOnMainThread()
                val intent = Intent().apply {
                    setClassName(app.packageName, "com.arkitak.guardian.ui.GuardianActivity")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { app.startActivity(intent) }
            }
        }
        card.addView(
            openGuardianBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        )

        val cardLp = FrameLayout.LayoutParams(
            minOf(dp(420), app.resources.displayMetrics.widthPixels - dp(32)),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        root.addView(card, cardLp)

        @Suppress("DEPRECATION")
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.FILL
        }

        val added = runCatching {
            wm.addView(root, lp)
            true
        }.getOrElse { false }

        if (!added) {
            // OEM rejected interactive overlay -> immediate Activity fallback
            AppBlocker.launchActivityOnlyFallback(app, targetName, packageName, source, reason, strictLocked)
            return
        }

        activeWindowManager = wm
        activeOverlayView = root
        shownAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        isShowingFlag.set(true)
        root.requestFocus()

        startBreathingAnimation(breathingView)
    }

    private fun triggerGoHome(app: Context, extra: (() -> Unit)?) {
        dismissOnMainThread()
        runCatching { extra?.invoke() }
        val accessibility = JarvisAccessibilityService.instance
        if (accessibility != null) {
            runCatching { accessibility.performSystemGesture("home") }
        }
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { app.startActivity(home) }
    }

    private fun startBreathingAnimation(view: MindfulBreathingRingView) {
        val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        if (isRobolectric) return

        val animator = ValueAnimator.ofFloat(0.82f, 1.12f).apply {
            duration = 3_500L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                view.updatePulse(anim.animatedValue as Float)
            }
        }
        animator.start()
        activeAnimator = animator

        var remaining = 5
        val tick = object : Runnable {
            override fun run() {
                if (!isShowingFlag.get()) return
                val phase = when {
                    remaining <= 0 -> "Center yourself"
                    remaining >= 4 -> "Inhale gently..."
                    remaining == 3 -> "Hold..."
                    else -> "Exhale slowly..."
                }
                view.updateCountdown(remaining, phase)
                if (remaining > 0) {
                    remaining--
                    mainHandler.postDelayed(this, 1_000L)
                }
            }
        }
        activeCountdownRunnable = tick
        mainHandler.post(tick)
    }

    private fun dismissOnMainThread() {
        activeCountdownRunnable?.let { mainHandler.removeCallbacks(it) }
        activeCountdownRunnable = null
        activeAnimator?.cancel()
        activeAnimator = null

        val view = activeOverlayView
        val wm = activeWindowManager
        activeOverlayView = null
        activeWindowManager = null
        isShowingFlag.set(false)
        if (view != null && wm != null) {
            runCatching { wm.removeViewImmediate(view) }
                .onFailure { runCatching { wm.removeView(view) } }
        }
    }

    private data class OverlayPalette(
        val scrimColor: Int,
        val cardColor: Int,
        val innerCardColor: Int,
        val primaryColor: Int,
        val secondaryColor: Int,
        val primaryContainerColor: Int,
        val onPrimaryColor: Int,
        val onSurfaceColor: Int,
        val mutedTextColor: Int,
        val outlineColor: Int,
        val errorColor: Int
    )

    private fun resolvePalette(context: Context): OverlayPalette {
        val themeKey = runCatching { GuardianDataStore(context).getHotSnapshot().guardianTheme }.getOrDefault("emerald")
        val theme = GuardianAppTheme.fromKey(themeKey)
        val nightMode = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val effective = if (theme == GuardianAppTheme.SYSTEM_DEFAULT) {
            if (nightMode) GuardianAppTheme.COSMIC_NIGHT else GuardianAppTheme.EMERALD_CALM
        } else {
            theme
        }
        return when (effective) {
            GuardianAppTheme.COSMIC_NIGHT -> OverlayPalette(
                scrimColor = Color.argb(232, 9, 11, 20),
                cardColor = Color.rgb(22, 26, 44),
                innerCardColor = Color.rgb(30, 35, 58),
                primaryColor = Color.rgb(167, 139, 250),
                secondaryColor = Color.rgb(103, 232, 249),
                primaryContainerColor = Color.argb(46, 167, 139, 250),
                onPrimaryColor = Color.rgb(15, 18, 30),
                onSurfaceColor = Color.rgb(241, 245, 249),
                mutedTextColor = Color.rgb(168, 178, 204),
                outlineColor = Color.argb(90, 148, 163, 184),
                errorColor = Color.rgb(248, 113, 113)
            )
            GuardianAppTheme.FOUNDER_OBSIDIAN -> OverlayPalette(
                scrimColor = Color.argb(235, 10, 10, 12),
                cardColor = Color.rgb(24, 23, 28),
                innerCardColor = Color.rgb(34, 32, 39),
                primaryColor = Color.rgb(226, 183, 98),
                secondaryColor = Color.rgb(180, 140, 72),
                primaryContainerColor = Color.argb(46, 226, 183, 98),
                onPrimaryColor = Color.rgb(20, 18, 14),
                onSurfaceColor = Color.rgb(248, 245, 238),
                mutedTextColor = Color.rgb(184, 178, 166),
                outlineColor = Color.argb(85, 226, 183, 98),
                errorColor = Color.rgb(248, 113, 113)
            )
            GuardianAppTheme.SUNSET_GLOW -> OverlayPalette(
                scrimColor = Color.argb(220, 28, 18, 14),
                cardColor = Color.rgb(255, 249, 245),
                innerCardColor = Color.rgb(250, 238, 230),
                primaryColor = Color.rgb(204, 88, 48),
                secondaryColor = Color.rgb(232, 134, 72),
                primaryContainerColor = Color.argb(38, 204, 88, 48),
                onPrimaryColor = Color.WHITE,
                onSurfaceColor = Color.rgb(36, 24, 18),
                mutedTextColor = Color.rgb(108, 86, 76),
                outlineColor = Color.argb(75, 204, 88, 48),
                errorColor = Color.rgb(211, 47, 47)
            )
            else -> OverlayPalette(
                scrimColor = Color.argb(220, 9, 24, 20),
                cardColor = Color.rgb(248, 252, 250),
                innerCardColor = Color.rgb(236, 245, 241),
                primaryColor = Color.rgb(13, 128, 97),
                secondaryColor = Color.rgb(34, 166, 132),
                primaryContainerColor = Color.argb(36, 13, 128, 97),
                onPrimaryColor = Color.WHITE,
                onSurfaceColor = Color.rgb(18, 36, 31),
                mutedTextColor = Color.rgb(86, 108, 100),
                outlineColor = Color.argb(75, 13, 128, 97),
                errorColor = Color.rgb(211, 47, 47)
            )
        }
    }

    private fun wrapParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun matchWrapParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private class MindfulBreathingRingView(
        context: Context,
        private val primaryColor: Int,
        private val secondaryColor: Int,
        private val onPrimaryColor: Int
    ) : View(context) {

        private var pulseScale: Float = 0.92f
        private var countLabel: String = "5"
        private var phaseLabel: String = "Inhale gently..."

        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryColor
            alpha = 46
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * context.resources.displayMetrics.density
            color = primaryColor
            alpha = 110
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryColor
            alpha = 228
        }
        private val countPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = onPrimaryColor
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = 30f * context.resources.displayMetrics.scaledDensity
        }
        private val phasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = onPrimaryColor
            alpha = 230
            textAlign = Paint.Align.CENTER
            textSize = 11.5f * context.resources.displayMetrics.scaledDensity
        }

        fun updatePulse(scale: Float) {
            pulseScale = scale
            invalidate()
        }

        fun updateCountdown(secondsRemaining: Int, phase: String) {
            countLabel = if (secondsRemaining > 0) "$secondsRemaining" else "✓"
            phaseLabel = phase
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxR = (minOf(width, height) / 2f) * 0.92f
            canvas.drawCircle(cx, cy, maxR * pulseScale.coerceAtMost(1.06f), haloPaint)
            canvas.drawCircle(cx, cy, maxR * 0.84f, ringPaint)
            canvas.drawCircle(cx, cy, maxR * 0.66f * pulseScale, corePaint)

            val countY = cy - ((countPaint.descent() + countPaint.ascent()) / 2f) - 10f
            canvas.drawText(countLabel, cx, countY, countPaint)
            canvas.drawText(phaseLabel, cx, cy + 28f * resources.displayMetrics.density, phasePaint)
        }
    }
}
