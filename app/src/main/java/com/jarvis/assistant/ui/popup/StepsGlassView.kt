package com.jarvis.assistant.ui.popup

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.R
import android.text.TextUtils

/**
 * Small "slime glass" window shown beside the avatar: task steps with done / failed / running marks.
 * Jelly pop-in, slow wobble, glossy highlight, sound on failure and on completion.
 */
class StepsGlassView(context: Context) : FrameLayout(context) {

    data class Step(val title: String, val state: Int) // 0 waiting, 1 running, 2 done, 3 failed

    private val goalView: TextView
    private val pctView: TextView
    private val barFill: View
    private val barTrack: FrameLayout
    private val list: LinearLayout
    private val noteView: TextView
    private var lastKey = ""
    private var lastFails = 0
    private var wobble: ObjectAnimator? = null

    private fun dp(v: Int) = HudKit.dpi(context, v)

    init {
        val blob = LinearLayout(context)
        blob.orientation = LinearLayout.VERTICAL
        blob.setPadding(dp(12), dp(10), dp(12), dp(9))
        blob.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0x6678D2FF, 0x55966EFF, 0x6624F0BE)
        ).apply {
            cornerRadii = floatArrayOf(
                dp(30).toFloat(), dp(26).toFloat(), dp(24).toFloat(), dp(32).toFloat(),
                dp(30).toFloat(), dp(24).toFloat(), dp(26).toFloat(), dp(30).toFloat()
            )
            setStroke(dp(1), 0x99FFFFFF.toInt())
        }
        blob.elevation = dp(8).toFloat()

        val head = LinearLayout(context)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        goalView = TextView(context).apply {
            typeface = HudKit.rajdhani(context)
            textSize = 12f
            setTextColor(Color.WHITE)
            setShadowLayer(3f, 0f, 1f, 0xAA002040.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "ARKITAK"
        }
        pctView = TextView(context).apply {
            typeface = HudKit.mono(context)
            textSize = 10f
            setTextColor(0xFFDFFCFF.toInt())
        }
        head.addView(goalView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(pctView)
        blob.addView(head)

        barTrack = FrameLayout(context)
        barTrack.setBackgroundColor(0x40FFFFFF)
        barFill = View(context)
        barFill.setBackgroundColor(0xFF8BF6FF.toInt())
        barTrack.addView(barFill, LayoutParams(0, dp(3)))
        blob.addView(barTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
            topMargin = dp(5); bottomMargin = dp(6)
        })

        list = LinearLayout(context)
        list.orientation = LinearLayout.VERTICAL
        blob.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        noteView = TextView(context).apply {
            typeface = HudKit.mono(context)
            textSize = 9.5f
            setTextColor(0xFFEAF7FF.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        blob.addView(noteView)

        addView(blob, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            setMargins(dp(5), dp(5), dp(5), dp(5))
        })

        // glossy highlight
        val shine = View(context)
        shine.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xC0FFFFFF.toInt(), 0x00FFFFFF)).apply {
            shape = GradientDrawable.OVAL
        }
        addView(shine, LayoutParams(dp(78), dp(13), Gravity.TOP or Gravity.START).apply { setMargins(dp(24), dp(9), 0, 0) })
    }

    fun playIn() {
        alpha = 0f
        scaleX = 0.2f
        scaleY = 0.2f
        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(520L)
            .setInterpolator(OvershootInterpolator(2.2f))
            .withEndAction {
                wobble = ObjectAnimator.ofFloat(this, SCALE_X, 1f, 1.03f).apply {
                    duration = 2600L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    start()
                }
            }.start()
        HudKit.play(context, R.raw.popup_open, 0.4f)
    }

    fun playOut(onEnd: () -> Unit) {
        wobble?.cancel()
        animate().alpha(0f).scaleX(0.3f).scaleY(0.3f).setDuration(240L)
            .setInterpolator(AccelerateInterpolator()).withEndAction { onEnd() }.start()
    }

    fun update(goal: String, percent: Int, steps: List<Step>, note: String, noteFail: Boolean, idle: String) {
        goalView.text = goal
        pctView.text = if (steps.isNotEmpty()) "$percent%" else ""
        val total = barTrack.width
        barFill.layoutParams = (barFill.layoutParams as LayoutParams).apply { width = total * percent.coerceIn(0, 100) / 100 }

        val key = steps.joinToString("|") { "${it.title}:${it.state}" } + "#" + note
        if (key == lastKey) return
        lastKey = key
        list.removeAllViews()
        if (steps.isEmpty()) {
            list.addView(TextView(context).apply {
                text = idle
                typeface = HudKit.rajdhani(context)
                textSize = 11f
                setTextColor(Color.WHITE)
                setPadding(0, dp(6), 0, dp(6))
            })
        } else {
            for (s in steps) {
                val row = LinearLayout(context)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(0, dp(2), 0, dp(2))
                val mark = TextView(context)
                mark.gravity = Gravity.CENTER
                mark.textSize = 9f
                mark.typeface = HudKit.orbitron(context)
                val (symbol, bg, fg) = when (s.state) {
                    2 -> Triple("\u2713", 0xF250FFAA.toInt(), 0xFF02321F.toInt())
                    3 -> Triple("!", 0xF2FF5A6E.toInt(), 0xFF4A0210.toInt())
                    1 -> Triple("\u2022", 0xE6FFDC78.toInt(), 0xFF402800.toInt())
                    else -> Triple("\u00B7", 0x4DFFFFFF, Color.WHITE)
                }
                mark.text = symbol
                mark.setTextColor(fg)
                mark.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) }
                row.addView(mark, LinearLayout.LayoutParams(dp(16), dp(16)))
                row.addView(TextView(context).apply {
                    text = s.title
                    typeface = HudKit.rajdhani(context)
                    textSize = 11f
                    setTextColor(if (s.state == 3) 0xFFFFD2D8.toInt() else Color.WHITE)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(6), 0, 0, 0)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                list.addView(row)
                row.alpha = 0f
                row.translationX = dp(8).toFloat()
                row.animate().alpha(1f).translationX(0f).setDuration(260L).start()
            }
            val fails = steps.count { it.state == 3 }
            if (fails > lastFails) HudKit.beep()
            lastFails = fails
        }
        noteView.text = note
        noteView.setTextColor(if (noteFail) 0xFFFFC4CC.toInt() else 0xFFEAF7FF.toInt())
    }
}
