package com.jarvis.assistant.ui.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.jarvis.assistant.util.Immersive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * The camera. It opens as a floating window over whatever you were doing; say "camera screen full screen koro" and
 * it grows to the whole screen (no status bar), say "popup" and it shrinks back. ARKITAK takes a real photo with the
 * camera_look tool and the card shows what it found. Nothing on the card is pre-written.
 */
class CameraLookActivity : ComponentActivity() {

    private lateinit var root: FrameLayout
    private lateinit var preview: PreviewView
    private lateinit var frameView: View
    private lateinit var statusChip: TextView
    private lateinit var closeBtn: Button
    private lateinit var flipBtn: Button
    private lateinit var card: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var resultScroll: ScrollView
    private var imageCapture: ImageCapture? = null
    private var provider: ProcessCameraProvider? = null
    private var useFront = false
    private var full = false
    private val progress = ArrayList<String>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        useFront = intent.getBooleanExtra(EXTRA_FRONT, false)
        full = intent.getBooleanExtra(EXTRA_FULL, false)
        buildUi()
        applyMode(full)
        startCamera()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && full) Immersive.apply(window)
    }

    private fun pill(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

    private fun buildUi() {
        root = FrameLayout(this)
        preview = PreviewView(this).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))

        frameView = Corners(this)
        root.addView(frameView, FrameLayout.LayoutParams(-1, -1))

        statusChip = TextView(this).apply {
            text = "● READY"; textSize = 12f; setTextColor(0xFFE9DBFF.toInt()); typeface = Typeface.MONOSPACE
            setPadding(dp(14), dp(7), dp(14), dp(7)); background = pill(0xB3120A24.toInt(), dp(18).toFloat())
        }
        root.addView(statusChip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        closeBtn = Button(this).apply {
            text = "✕"; setTextColor(Color.WHITE); textSize = 18f; background = pill(0xB3120A24.toInt(), dp(22).toFloat())
            setOnClickListener { finish() }
        }
        root.addView(closeBtn, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.TOP or Gravity.START))

        flipBtn = Button(this).apply {
            text = "⟲"; setTextColor(Color.WHITE); textSize = 20f; background = pill(0xB3120A24.toInt(), dp(22).toFloat())
            setOnClickListener { useFront = !useFront; bind() }
        }
        root.addView(flipBtn, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.TOP or Gravity.END))

        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xF20C0718.toInt()); setStroke(dp(1), 0xFF6C4BC4.toInt())
                cornerRadii = floatArrayOf(dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }
        card.addView(TextView(this).apply {
            text = "ARKITAK // VISION"; textSize = 11f; setTextColor(0xFFB388FF.toInt()); typeface = Typeface.MONOSPACE; letterSpacing = 0.15f
        })
        resultText = TextView(this).apply {
            text = "Hold something in front of the camera and say what you want to know."
            textSize = 15f; setTextColor(0xFFE9DBFF.toInt()); setLineSpacing(0f, 1.15f); setTextIsSelectable(true)
            setShadowLayer(8f, 0f, 0f, 0x66B388FF)
        }
        resultScroll = ScrollView(this).apply { addView(resultText); setPadding(0, dp(8), 0, 0) }
        card.addView(resultScroll, LinearLayout.LayoutParams(-1, 100))
        root.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    /** Popup = a floating window over the other app. Full = the whole screen, status bar hidden. */
    private fun applyMode(wantFull: Boolean) {
        full = wantFull
        val dm = resources.displayMetrics
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (wantFull) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            window.setLayout(-1, -1)
            Immersive.fullBleed(window, Color.BLACK)
            root.background = ColorDrawable(Color.BLACK)
            root.outlineProvider = ViewOutlineProvider.BOUNDS
            root.clipToOutline = false
            preview.layoutParams = FrameLayout.LayoutParams(-1, -1)
            frameView.visibility = View.VISIBLE
            (closeBtn.layoutParams as FrameLayout.LayoutParams).apply { topMargin = dp(34); marginStart = dp(18) }
            (flipBtn.layoutParams as FrameLayout.LayoutParams).apply { topMargin = dp(34); marginEnd = dp(18) }
            (statusChip.layoutParams as FrameLayout.LayoutParams).topMargin = dp(40)
            resultScroll.layoutParams = LinearLayout.LayoutParams(-1, (dm.heightPixels * 0.30f).toInt())
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0.45f)
            WindowCompat.setDecorFitsSystemWindows(window, true)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
            val winW = (dm.widthPixels * 0.92f).toInt()
            val winH = (dm.heightPixels * 0.66f).toInt()
            window.setLayout(winW, winH)
            window.setGravity(Gravity.CENTER)
            controller.show(WindowInsetsCompat.Type.systemBars())
            root.background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = dp(26).toFloat() }
            root.outlineProvider = ViewOutlineProvider.BACKGROUND
            root.clipToOutline = true
            preview.layoutParams = FrameLayout.LayoutParams(-1, (winH * 0.56f).toInt(), Gravity.TOP)
            frameView.visibility = View.GONE
            (closeBtn.layoutParams as FrameLayout.LayoutParams).apply { topMargin = dp(12); marginStart = dp(12) }
            (flipBtn.layoutParams as FrameLayout.LayoutParams).apply { topMargin = dp(12); marginEnd = dp(12) }
            (statusChip.layoutParams as FrameLayout.LayoutParams).topMargin = dp(18)
            resultScroll.layoutParams = LinearLayout.LayoutParams(-1, (winH * 0.30f).toInt())
        }
        root.requestLayout()
    }

    /** Called through the camera_window tool. */
    fun setFullScreen(on: Boolean) {
        if (on != full) applyMode(on)
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                provider = f.get()
                bind()
            } catch (e: Exception) {
                setStatus("● CAMERA ERROR")
                resultText.text = "The camera could not be opened: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bind() {
        val p = provider ?: return
        try {
            p.unbindAll()
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val cap = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
            val sel = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            p.bindToLifecycle(this, sel, pv, cap)
            imageCapture = cap
            setStatus("● READY")
            CameraLook.onReady(this)
        } catch (e: Exception) {
            setStatus("● CAMERA ERROR")
            resultText.text = "This camera could not be started: ${e.message}"
        }
    }

    private fun setStatus(t: String) { statusChip.text = t }

    fun showResult(t: String) {
        progress.clear()
        resultText.setTextColor(0xFFE9DBFF.toInt())
        resultText.text = t
        resultScroll.post { resultScroll.fullScroll(View.FOCUS_UP) }
    }

    /** A real step of what is happening right now (model, retry, error), shown dim until the answer arrives. */
    fun showProgress(line: String) {
        progress.add(line)
        resultText.setTextColor(0xFF8C70D6.toInt())
        resultText.text = progress.takeLast(5).joinToString("\n") { "▸ $it" }
    }

    fun showWorking(t: String) { setStatus("● $t") }

    fun showReady() { setStatus("● READY") }

    /** Takes one photo now and returns it as JPEG bytes (upright, at most 1280 px), or null if it failed. */
    suspend fun takePhoto(): ByteArray? = suspendCancellableCoroutine { cont ->
        val cap = imageCapture
        if (cap == null) { cont.resume(null); return@suspendCancellableCoroutine }
        cap.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val out = try {
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val rot = image.imageInfo.rotationDegrees
                    val m = Matrix().apply { if (rot != 0) postRotate(rot.toFloat()) }
                    val scale = (1280f / maxOf(bmp.width, bmp.height)).coerceAtMost(1f)
                    m.postScale(scale, scale)
                    val fixed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    ByteArrayOutputStream().also { fixed.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
                } catch (_: Exception) {
                    null
                } finally {
                    image.close()
                }
                if (cont.isActive) cont.resume(out)
            }

            override fun onError(exception: ImageCaptureException) {
                if (cont.isActive) cont.resume(null)
            }
        })
    }

    override fun onDestroy() {
        CameraLook.onGone(this)
        try { provider?.unbindAll() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("CameraLookActivity", e) }
        super.onDestroy()
    }

    /** Viewfinder corners, drawn in code (full-screen mode only). */
    private class Corners(ctx: android.content.Context) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB388FF.toInt(); style = android.graphics.Paint.Style.STROKE; strokeWidth = 5f; strokeCap = android.graphics.Paint.Cap.ROUND
        }

        override fun onDraw(c: android.graphics.Canvas) {
            val w = width.toFloat(); val h = height.toFloat(); val m = w * 0.12f; val l = w * 0.10f
            val top = h * 0.16f; val bottom = h * 0.58f
            fun corner(x: Float, y: Float, dx: Float, dy: Float) { c.drawLine(x, y, x + dx, y, paint); c.drawLine(x, y, x, y + dy, paint) }
            corner(m, top, l, l); corner(w - m, top, -l, l); corner(m, bottom, l, -l); corner(w - m, bottom, -l, -l)
        }
    }

    companion object {
        const val EXTRA_FRONT = "front"
        const val EXTRA_FULL = "full"
    }
}
