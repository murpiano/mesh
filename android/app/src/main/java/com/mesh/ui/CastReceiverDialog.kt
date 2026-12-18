package com.mesh.ui

import android.app.Dialog
import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.widget.*
import com.mesh.R
import com.mesh.core.CastMonitor
import com.mesh.core.CastSettings
import java.util.Locale

/** Native focus/Back behavior, shared settings, and a touch-zoomable video viewport. */
class CastReceiverDialog(context: Context, peerName: String,
    private val surfaceAvailable: (Surface?) -> Unit, private val stopped: () -> Unit,
    private val minimized: () -> Unit,
    private val sound: (Boolean) -> Unit,
    private val settingsChanged: (CastSettings) -> Unit
) : Dialog(context, R.style.AppTheme), SurfaceHolder.Callback {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setOnAudioFocusChangeListener({ change -> if (change != AudioManager.AUDIOFOCUS_GAIN) setSound(false) }, Handler(Looper.getMainLooper())).build()
    private val video: SurfaceView
    private val jpeg: ImageView
    private val viewport: FrameLayout
    private val toggle: Switch
    private val status: TextView
    private val quality: SeekBar
    private val qualityLabel: TextView
    private val source: Spinner
    private val zoomLabel: TextView
    private var settings: CastSettings? = null
    private var sources: List<CastMonitor> = emptyList()
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastTap = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var scaledGesture = false
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean { scaledGesture = true; return true }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo((zoom * detector.scaleFactor).coerceIn(1f, 5f), detector.focusX, detector.focusY)
            return true
        }
    })
    private var width = 0
    private var height = 0
    private var updating = false
    private var stateText = "Waiting for the sender..."
    private var audioError = ""
    private val hostWindow = (context as? Activity)?.window
    private val hostActivity = context as? Activity
    private var previousOrientation: Int? = null
    private val controlsHandler = Handler(Looper.getMainLooper())
    private val hideControls = Runnable { if (findViewById<View>(R.id.receiverSettingsPanel).visibility != View.VISIBLE)
        findViewById<View>(R.id.receiverSettingsButton).visibility = View.GONE }
    private var previousStatusBarColor: Int? = null
    var isViewing = false
        private set

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_cast_receiver)
        findViewById<TextView>(R.id.receiverTitle).text = context.getString(R.string.screen_from_device, peerName)
        video = findViewById(R.id.receiverVideo)
        jpeg = findViewById(R.id.receiverJpeg)
        viewport = findViewById(R.id.receiverViewport)
        toggle = findViewById(R.id.receiverSound)
        status = findViewById(R.id.receiverState)
        quality = findViewById(R.id.receiverQuality)
        qualityLabel = findViewById(R.id.receiverQualityLabel)
        source = findViewById(R.id.receiverSourceSelect)
        zoomLabel = findViewById(R.id.receiverZoom)
        toggle.setOnCheckedChangeListener { _, checked -> if (!updating) setSound(checked) }
        findViewById<ImageButton>(R.id.receiverSettingsButton).setOnClickListener {
            findViewById<View>(R.id.receiverSettingsPanel).apply {
                visibility = if (visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            if (findViewById<View>(R.id.receiverSettingsPanel).visibility == View.VISIBLE)
                controlsHandler.removeCallbacks(hideControls)
            else showControls()
        }
        quality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                qualityLabel.text = "Quality $value — smooth to sharp"
                if (fromUser && !updating) settings?.copy(quality = value)?.let(settingsChanged)
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        source.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!updating) sources.getOrNull(position)?.let { monitor ->
                    settings?.takeIf { it.placement.monitorId != monitor.id }?.let { current ->
                        settingsChanged(current.copy(placement = current.placement.copy(monitorId = monitor.id)))
                    }
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        findViewById<Button>(R.id.receiverMinimize).setOnClickListener { minimize() }
        findViewById<Button>(R.id.receiverOverlayPermission).apply {
            visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context))
                View.VISIBLE else View.GONE
            setOnClickListener {
                context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")))
            }
        }
        video.holder.addCallback(this)
        viewport.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit(); sizeSettingsPanel() }
        viewport.isClickable = true
        viewport.contentDescription = context.getString(R.string.show_cast_controls)
        viewport.setOnClickListener {
            val panel = findViewById<View>(R.id.receiverSettingsPanel)
            if (panel.visibility == View.VISIBLE) {
                panel.visibility = View.GONE
                findViewById<View>(R.id.receiverSettingsButton).visibility = View.GONE
                lastTap = 0
            } else showControls()
        }
        viewport.setOnTouchListener { _, event -> handleTouch(event) }
        zoomLabel.setOnClickListener { zoomTo(1f, viewport.width / 2f, viewport.height / 2f) }
        setOnDismissListener {
            isViewing = false
            controlsHandler.removeCallbacks(hideControls)
            restoreOrientation()
            restoreStatusBar()
            manager.abandonAudioFocusRequest(focus)
            stopped()
        }
        setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                minimize(); true
            } else key == KeyEvent.KEYCODE_BACK
        }
        setCanceledOnTouchOutside(false)
    }

    override fun show() {
        if (previousOrientation == null) previousOrientation = hostActivity?.requestedOrientation
        if (previousStatusBarColor == null) previousStatusBarColor = hostWindow?.statusBarColor
        hostWindow?.statusBarColor = android.graphics.Color.BLACK
        window?.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window?.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window?.statusBarColor = android.graphics.Color.BLACK
        window?.navigationBarColor = android.graphics.Color.BLACK
        window?.setBackgroundDrawableResource(android.R.color.black)
        super.show()
        window?.statusBarColor = android.graphics.Color.BLACK
        isViewing = true
        orientToPicture()
        findViewById<View>(R.id.receiverSettingsButton).visibility = View.GONE
        findViewById<View>(R.id.receiverSettingsPanel).visibility = View.GONE
        findViewById<Button>(R.id.receiverOverlayPermission).visibility =
            if (Settings.canDrawOverlays(context)) View.GONE else View.VISIBLE
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.decorView?.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun orientToPicture() {
        if (!isViewing || width <= 0 || height <= 0) return
        val target = if (width > height) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (hostActivity?.requestedOrientation != target) hostActivity?.requestedOrientation = target
    }

    private fun restoreOrientation() {
        previousOrientation?.let { hostActivity?.requestedOrientation = it }
        previousOrientation = null
    }

    private fun showControls() {
        findViewById<View>(R.id.receiverSettingsButton).visibility = View.VISIBLE
        controlsHandler.removeCallbacks(hideControls)
        controlsHandler.postDelayed(hideControls, 3000)
    }

    private fun restoreStatusBar() {
        previousStatusBarColor?.let { hostWindow?.statusBarColor = it }
        previousStatusBarColor = null
    }

    fun minimize() {
        if (!isViewing) return
        isViewing = false
        controlsHandler.removeCallbacks(hideControls)
        restoreOrientation()
        restoreStatusBar()
        findViewById<View>(R.id.receiverSettingsPanel).visibility = View.GONE
        findViewById<View>(R.id.receiverSettingsButton).visibility = View.GONE
        hide()
        minimized()
    }

    fun setSound(enabled: Boolean, notify: Boolean = true): Boolean {
        val allowed = enabled && manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!allowed) manager.abandonAudioFocusRequest(focus)
        updating = true; toggle.isChecked = allowed; updating = false
        if (notify) sound(allowed)
        if (allowed) { audioError = ""; showState(stateText) }
        if (enabled && !allowed) showState("Sound unavailable while another app has audio focus. Try Sound again.")
        return allowed
    }

    fun renderSettings(next: CastSettings) {
        settings = next
        updating = true
        try {
            quality.progress = next.quality
            qualityLabel.text = "Quality ${next.quality} — smooth to sharp"
            if (sources.map { it.id } != next.monitors.map { it.id }) {
                sources = next.monitors
                source.adapter = object : ArrayAdapter<CastMonitor>(context, android.R.layout.simple_spinner_item, sources) {
                    override fun getView(position: Int, old: View?, parent: android.view.ViewGroup): View = label(position, old)
                    override fun getDropDownView(position: Int, old: View?, parent: android.view.ViewGroup): View = label(position, old)
                    private fun label(position: Int, old: View?): View = (old as? TextView ?: TextView(context)).apply {
                        text = sources[position].name
                        textSize = 15f
                        gravity = Gravity.CENTER
                        minHeight = (48 * resources.displayMetrics.density).toInt()
                        setTextColor(context.getColor(R.color.text_primary))
                    }
                }
            }
            source.setSelection(sources.indexOfFirst { it.id == next.placement.monitorId }.coerceAtLeast(0))
            toggle.isChecked = next.audio
        } finally { updating = false }
    }

    fun showState(text: String) {
        stateText = text
        status.text = listOf(stateText.takeUnless { it == "Receiving screen" }.orEmpty(), audioError)
            .filter { it.isNotBlank() }.joinToString("\n")
        status.visibility = if (status.text.isBlank()) View.GONE else View.VISIBLE
    }
    fun showAudioError(text: String) { audioError = text; showState(stateText) }
    fun videoSize(w: Int, h: Int) { if (w > 0 && h > 0) { width = w; height = h; orientToPicture(); fit() } }
    private fun sizeSettingsPanel() {
        if (viewport.width <= 0) return
        val panel = findViewById<View>(R.id.receiverSettingsPanel)
        val params = panel.layoutParams as FrameLayout.LayoutParams
        val width = minOf(viewport.width, (420 * context.resources.displayMetrics.density).toInt())
        if (params.width != width) { params.width = width; panel.layoutParams = params }
    }
    fun showJpeg(bytes: ByteArray) {
        if (!isViewing) return
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        video.visibility = View.GONE
        jpeg.visibility = View.VISIBLE
        jpeg.setImageBitmap(bitmap)
        videoSize(bitmap.width, bitmap.height)
    }
    private fun fit() {
        if (width <= 0 || height <= 0 || viewport.width <= 0 || viewport.height <= 0) return
        val scale = minOf(viewport.width.toDouble() / width, viewport.height.toDouble() / height)
        val w = maxOf(1, (width * scale).toInt()); val h = maxOf(1, (height * scale).toInt())
        if (video.layoutParams.width != w || video.layoutParams.height != h)
            video.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        if (jpeg.layoutParams.width != w || jpeg.layoutParams.height != h)
            jpeg.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        applyZoom()
    }

    private fun zoomTo(next: Float, focusX: Float, focusY: Float) {
        val ratio = next / zoom
        panX = focusX - viewport.width / 2f - (focusX - viewport.width / 2f - panX) * ratio
        panY = focusY - viewport.height / 2f - (focusY - viewport.height / 2f - panY) * ratio
        zoom = next
        applyZoom()
    }

    private fun applyZoom() {
        val maxX = maxOf(0f, (jpeg.layoutParams.width * zoom - viewport.width) / 2f)
        val maxY = maxOf(0f, (jpeg.layoutParams.height * zoom - viewport.height) / 2f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
        for (view in arrayOf<View>(video, jpeg)) {
            view.pivotX = view.layoutParams.width / 2f; view.pivotY = view.layoutParams.height / 2f
            view.scaleX = zoom; view.scaleY = zoom
            view.translationX = panX; view.translationY = panY
        }
        zoomLabel.visibility = if (zoom > 1.02f) View.VISIBLE else View.GONE
        zoomLabel.text = String.format(Locale.US, "%.1f× · Fit", zoom)
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; lastX = event.x; lastY = event.y
                scaledGesture = false
                return true
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1 && !scaleDetector.isInProgress && zoom > 1f) {
                panX += event.x - lastX; panY += event.y - lastY; applyZoom()
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remaining); lastY = event.getY(remaining)
            }
            MotionEvent.ACTION_UP -> {
                val now = SystemClock.uptimeMillis()
                val slop = 32 * context.resources.displayMetrics.density
                if (!scaledGesture && kotlin.math.abs(event.x - downX) < slop &&
                    kotlin.math.abs(event.y - downY) < slop) {
                    val panel = findViewById<View>(R.id.receiverSettingsPanel)
                    if (panel.visibility == View.VISIBLE) {
                        viewport.performClick()
                        return true
                    }
                    if (now - lastTap < 320 && kotlin.math.abs(event.x - lastTapX) < slop &&
                        kotlin.math.abs(event.y - lastTapY) < slop) {
                        zoomTo(if (zoom > 1.02f) 1f else 2.5f, event.x, event.y)
                        lastTap = 0
                    } else { lastTap = now; lastTapX = event.x; lastTapY = event.y; viewport.performClick() }
                }
            }
        }
        return true
    }
    override fun surfaceCreated(holder: SurfaceHolder) { surfaceAvailable(holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    // JPEG playback hides SurfaceView, which destroys its surface. The media listener stays up;
    // a later surface rebinds H.264 playback without ending the paired cast.
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceAvailable(null) }
}
