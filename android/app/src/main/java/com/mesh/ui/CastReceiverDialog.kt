package com.mesh.ui

import android.app.Dialog
import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import android.widget.*
import com.mesh.R
import com.mesh.core.CastMonitor
import com.mesh.core.CastPlacement
import com.mesh.core.CastPlacementMode
import com.mesh.core.CastWindowSize
import com.mesh.core.CastSettings
import com.mesh.core.CastQualityTier
import com.mesh.core.CastOrientationOverride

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
    private val toggle: ImageButton
    private val status: TextView
    private val quality: Spinner
    private val qualityLabel: TextView
    private val source: Spinner
    private var quarterTurns = 0
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragWindowX = 0
    private var dragWindowY = 0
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
    private val orientationOverride = CastOrientationOverride()
    private val controlsHandler = Handler(Looper.getMainLooper())
    private val hideControls = Runnable { hideControlButtons() }
    private var previousStatusBarColor: Int? = null
    var isViewing = false
        private set

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_cast_receiver)
        findViewById<TextView>(R.id.receiverTitle).text = context.getString(R.string.screen_from_device, peerName)
        findViewById<TextView>(R.id.receiverWindowTitle).text = context.getString(R.string.screen_from_device, peerName)
        video = findViewById(R.id.receiverVideo)
        jpeg = findViewById(R.id.receiverJpeg)
        viewport = findViewById(R.id.receiverViewport)
        toggle = findViewById(R.id.receiverSound)
        status = findViewById(R.id.receiverState)
        quality = findViewById(R.id.receiverQuality)
        qualityLabel = findViewById(R.id.receiverQualityLabel)
        source = findViewById(R.id.receiverSourceSelect)
        toggle.setOnClickListener { if (!updating) setSound(settings?.audio != true) }
        val toggleSettings = View.OnClickListener {
            findViewById<View>(R.id.receiverSettingsPanel).apply {
                visibility = if (visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            if (findViewById<View>(R.id.receiverSettingsPanel).visibility == View.VISIBLE)
                controlsHandler.removeCallbacks(hideControls)
            else showControls()
        }
        findViewById<ImageButton>(R.id.receiverWindowSettings).setOnClickListener(toggleSettings)
        qualityLabel.text = "Picture:"
        quality.adapter = ArrayAdapter(context, R.layout.cast_spinner_item,
            CastQualityTier.labels).also { it.setDropDownViewResource(R.layout.cast_spinner_item) }
        quality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!updating) settings?.takeIf { it.quality != CastQualityTier.values[position] }
                    ?.copy(quality = CastQualityTier.values[position])?.let(settingsChanged)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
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
        findViewById<Button>(R.id.receiverCloseViewing).setOnClickListener { minimize() }
        findViewById<Button>(R.id.receiverWindowMinimize).setOnClickListener { minimize() }
        findViewById<Button>(R.id.receiverWindowClose).setOnClickListener { minimize() }
        findViewById<TextView>(R.id.receiverRotate).setOnClickListener {
            quarterTurns = (quarterTurns + 1) % 4
            val angle = quarterTurns * 90f
            video.rotation = angle
            jpeg.rotation = angle
            fit()
        }
        findViewById<Button>(R.id.receiverFullscreen).setOnClickListener { setDisplayMode(CastPlacementMode.FULLSCREEN) }
        findViewById<ImageButton>(R.id.receiverInApp).setOnClickListener { minimize() }
        findViewById<Button>(R.id.receiverWindow).setOnClickListener { setDisplayMode(CastPlacementMode.WINDOW) }
        findViewById<Button>(R.id.receiverHalf).setOnClickListener { setDisplayMode(CastPlacementMode.WINDOW, CastWindowSize.HALF) }
        findViewById<Button>(R.id.receiverQuarter).setOnClickListener { setDisplayMode(CastPlacementMode.WINDOW, CastWindowSize.QUARTER) }
        val dragTouch = View.OnTouchListener drag@{ _, event ->
            if (settings?.placement?.mode != CastPlacementMode.WINDOW) return@drag false
            val host = window ?: return@drag false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX; dragStartY = event.rawY
                    dragWindowX = host.attributes.x; dragWindowY = host.attributes.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    host.attributes = host.attributes.apply {
                        x = (dragWindowX + event.rawX - dragStartX).toInt().coerceAtLeast(0)
                        y = (dragWindowY + event.rawY - dragStartY).toInt().coerceAtLeast(0)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    settings?.let { current ->
                        settingsChanged(current.copy(placement = current.placement.copy(
                            x = host.attributes.x, y = host.attributes.y)))
                    }
                    true
                }
                else -> false
            }
        }
        findViewById<TextView>(R.id.receiverTitle).setOnTouchListener(dragTouch)
        findViewById<TextView>(R.id.receiverWindowTitle).setOnTouchListener(dragTouch)
        findViewById<Button>(R.id.receiverMoveLeft).setOnClickListener { moveWindow(-1, 0) }
        findViewById<Button>(R.id.receiverMoveRight).setOnClickListener { moveWindow(1, 0) }
        findViewById<Button>(R.id.receiverMoveUp).setOnClickListener { moveWindow(0, -1) }
        findViewById<Button>(R.id.receiverMoveDown).setOnClickListener { moveWindow(0, 1) }
        video.holder.addCallback(this)
        viewport.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
        viewport.isClickable = true
        viewport.contentDescription = context.getString(R.string.show_cast_controls)
        viewport.setOnClickListener {
            val panel = findViewById<View>(R.id.receiverSettingsPanel)
            if (panel.visibility == View.VISIBLE) {
                panel.visibility = View.GONE
                hideControlButtons()
                lastTap = 0
            } else showControls()
        }
        viewport.setOnTouchListener { _, event -> handleTouch(event) }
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
        if (previousStatusBarColor == null) previousStatusBarColor = hostWindow?.statusBarColor
        window?.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window?.statusBarColor = android.graphics.Color.BLACK
        window?.navigationBarColor = android.graphics.Color.BLACK
        window?.setBackgroundDrawableResource(android.R.color.black)
        super.show()
        isViewing = true
        hideControlButtons()
        findViewById<View>(R.id.receiverSettingsPanel).visibility = View.GONE
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyDisplayMode(settings?.placement ?: CastPlacement(CastPlacementMode.WINDOW, "screen", 0, 0, 0, 0))
    }

    private fun orientToPicture() {
        if (!isViewing || settings?.placement?.mode == CastPlacementMode.WINDOW
            || width <= 0 || height <= 0) return
        // Explicitly restore a TV's landscape window, including a task left portrait
        // by an older receiver build. Only phones follow the source orientation.
        val target = if ((hostActivity as? MainActivity)?.isTelevision == true || width > height)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        hostActivity?.let { activity ->
            val requested = orientationOverride.apply(activity.requestedOrientation, target)
            if (activity.requestedOrientation != requested) activity.requestedOrientation = requested
        }
    }

    private fun restoreOrientation() {
        orientationOverride.release()?.let { hostActivity?.requestedOrientation = it }
    }

    override fun hide() {
        isViewing = false
        restoreOrientation()
        restoreStatusBar()
        super.hide()
    }

    override fun dismiss() {
        isViewing = false
        restoreOrientation()
        restoreStatusBar()
        super.dismiss()
    }

    private fun showControls() {
        val floating = settings?.placement?.mode != CastPlacementMode.WINDOW
        findViewById<View>(R.id.receiverSettingsPanel).visibility = if (floating) View.VISIBLE else View.GONE
        findViewById<View>(R.id.receiverCloseViewing).visibility = View.GONE
        controlsHandler.removeCallbacks(hideControls)
        controlsHandler.postDelayed(hideControls, 3000)
    }

    private fun restoreStatusBar() {
        previousStatusBarColor?.let { hostWindow?.statusBarColor = it }
        previousStatusBarColor = null
    }

    private fun hideControlButtons() {
        findViewById<View>(R.id.receiverSettingsPanel).visibility = View.GONE
        findViewById<View>(R.id.receiverCloseViewing).visibility = View.GONE
    }

    private fun setDisplayMode(mode: CastPlacementMode, size: Int = 0) {
        val current = settings ?: return
        val placement = current.placement.copy(mode = mode,
            width = size, height = size)
        if (current.placement != placement)
            settingsChanged(current.copy(placement = placement))
        findViewById<View>(R.id.receiverSettingsPanel).visibility = View.GONE
        showControls()
    }

    private fun moveWindow(horizontal: Int, vertical: Int) {
        val current = settings ?: return
        if (current.placement.mode != CastPlacementMode.WINDOW) return
        val metrics = context.resources.displayMetrics
        val (width, height) = CastWindowSize.resolve(current.placement,
            metrics.widthPixels, metrics.heightPixels, metrics.widthPixels, metrics.heightPixels)
        val stepX = (metrics.widthPixels / 10).coerceAtLeast(1)
        val stepY = (metrics.heightPixels / 10).coerceAtLeast(1)
        val next = current.placement.copy(
            x = (current.placement.x + horizontal * stepX).coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0)),
            y = (current.placement.y + vertical * stepY).coerceIn(0, (metrics.heightPixels - height).coerceAtLeast(0)))
        if (next != current.placement) settingsChanged(current.copy(placement = next))
    }

    private fun applyDisplayMode(placement: CastPlacement) {
        if (!isViewing) return
        if (placement.mode == CastPlacementMode.WINDOW && placement.width == CastWindowSize.IN_APP) {
            minimize()
            return
        }
        val window = window ?: return
        findViewById<FrameLayout>(R.id.receiverRoot).foreground =
            if (placement.mode == CastPlacementMode.WINDOW)
                context.getDrawable(R.drawable.cast_window_frame) else null
        findViewById<View>(R.id.receiverWindowBar).visibility =
            if (placement.mode == CastPlacementMode.WINDOW) View.VISIBLE else View.GONE
        findViewById<View>(R.id.receiverPositionRow).visibility =
            if (placement.mode == CastPlacementMode.WINDOW) View.VISIBLE else View.GONE
        if (placement.mode == CastPlacementMode.WINDOW) hideControlButtons()
        if (placement.mode == CastPlacementMode.WINDOW) {
            if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            restoreOrientation()
            restoreStatusBar()
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = 0
            val metrics = context.resources.displayMetrics
            window.setGravity(Gravity.TOP or Gravity.START)
            window.attributes = window.attributes.apply {
                x = placement.x.coerceAtLeast(0)
                y = placement.y.coerceAtLeast(0)
            }
            val (windowWidth, windowHeight) = CastWindowSize.resolve(placement,
                metrics.widthPixels, metrics.heightPixels,
                (metrics.widthPixels * 0.82f).toInt(), (metrics.heightPixels * 0.82f).toInt())
            window.setLayout(windowWidth.coerceIn(1, metrics.widthPixels),
                windowHeight.coerceIn(1, metrics.heightPixels))
        } else {
            if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            if (previousStatusBarColor == null) previousStatusBarColor = hostWindow?.statusBarColor
            hostWindow?.statusBarColor = android.graphics.Color.BLACK
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            orientToPicture()
        }
    }

    fun minimize() {
        if (!isViewing) return
        isViewing = false
        controlsHandler.removeCallbacks(hideControls)
        restoreOrientation()
        restoreStatusBar()
        findViewById<View>(R.id.receiverSettingsPanel).visibility = View.GONE
        hideControlButtons()
        hide()
        minimized()
    }

    fun setSound(enabled: Boolean, notify: Boolean = true): Boolean {
        val allowed = enabled && manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!allowed) manager.abandonAudioFocusRequest(focus)
        updating = true; updateSoundIcon(allowed); updating = false
        if (notify) sound(allowed)
        if (allowed) { audioError = ""; showState(stateText) }
        if (enabled && !allowed) showState("Sound unavailable while another app has audio focus. Try Sound again.")
        return allowed
    }

    fun renderSettings(next: CastSettings) {
        settings = next
        updating = true
        try {
            quality.setSelection(CastQualityTier.index(next.quality))
            val selected = when {
                next.placement.mode == CastPlacementMode.FULLSCREEN -> R.id.receiverFullscreen
                next.placement.width == CastWindowSize.IN_APP -> R.id.receiverInApp
                next.placement.width == CastWindowSize.HALF -> R.id.receiverHalf
                next.placement.width == CastWindowSize.QUARTER -> R.id.receiverQuarter
                else -> R.id.receiverWindow
            }
            listOf(R.id.receiverFullscreen, R.id.receiverWindow, R.id.receiverHalf, R.id.receiverQuarter)
                .forEach { id ->
                    findViewById<Button>(id).apply {
                        isSelected = id == selected
                        backgroundTintList = android.content.res.ColorStateList.valueOf(
                            context.getColor(if (isSelected) R.color.bg_selected_active else R.color.bg_card))
                    }
                }
            if (sources.map { it.id } != next.monitors.map { it.id }) {
                sources = next.monitors
                source.adapter = object : ArrayAdapter<CastMonitor>(context, R.layout.cast_spinner_item, sources) {
                    override fun getView(position: Int, old: View?, parent: android.view.ViewGroup): View = label(position, old)
                    override fun getDropDownView(position: Int, old: View?, parent: android.view.ViewGroup): View = label(position, old)
                    private fun label(position: Int, old: View?): View = (old as? TextView ?: TextView(context)).apply {
                        text = sources[position].name
                        textSize = 13f
                        gravity = Gravity.CENTER
                        minHeight = (36 * resources.displayMetrics.density).toInt()
                        setTextColor(context.getColor(R.color.text_primary))
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    }
                }
            }
            source.setSelection(sources.indexOfFirst { it.id == next.placement.monitorId }.coerceAtLeast(0))
            updateSoundIcon(next.audio)
            applyDisplayMode(next.placement)
        } finally { updating = false }
    }

    private fun updateSoundIcon(enabled: Boolean) {
        toggle.setImageResource(if (enabled) R.drawable.cast_sound_on_icon else R.drawable.cast_sound_off_icon)
        toggle.contentDescription = if (enabled) "Sound on" else "Sound off"
    }

    fun showState(text: String) {
        stateText = text
        status.text = listOf(stateText.takeUnless { it == "Receiving screen" }.orEmpty(), audioError)
            .filter { it.isNotBlank() }.joinToString("\n")
        status.visibility = if (status.text.isBlank()) View.GONE else View.VISIBLE
    }
    fun showAudioError(text: String) { audioError = text; showState(stateText) }
    fun videoSize(w: Int, h: Int) { if (w > 0 && h > 0) { width = w; height = h; orientToPicture(); fit() } }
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
        val rotated = quarterTurns % 2 != 0
        val scale = if (rotated)
            minOf(viewport.width.toDouble() / height, viewport.height.toDouble() / width)
        else minOf(viewport.width.toDouble() / width, viewport.height.toDouble() / height)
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
