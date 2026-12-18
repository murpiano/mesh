package com.mesh.ui

import android.app.Dialog
import android.graphics.BitmapFactory
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.*
import com.mesh.R

/** Native focus/Back behavior, shared dark resources, and a fit-only video viewport. */
class CastReceiverDialog(context: Context, peerName: String,
    private val ready: (Surface) -> Unit, private val stopped: () -> Unit,
    private val sound: (Boolean) -> Unit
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
    private var width = 0
    private var height = 0
    private var surfaceStarted = false
    private var updating = false
    private var stateText = "Waiting for the sender..."
    private var audioError = ""

    init {
        setContentView(R.layout.dialog_cast_receiver)
        setTitle("Screen from $peerName")
        findViewById<TextView>(R.id.receiverTitle).text = "Screen from $peerName"
        video = findViewById(R.id.receiverVideo)
        jpeg = findViewById(R.id.receiverJpeg)
        viewport = findViewById(R.id.receiverViewport)
        toggle = findViewById(R.id.receiverSound)
        status = findViewById(R.id.receiverState)
        toggle.setOnCheckedChangeListener { _, checked -> if (!updating) setSound(checked) }
        findViewById<Button>(R.id.receiverStop).setOnClickListener { dismiss() }
        video.holder.addCallback(this)
        viewport.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
        setOnDismissListener { manager.abandonAudioFocusRequest(focus); stopped() }
        setCanceledOnTouchOutside(false)
    }

    override fun show() {
        super.show()
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        findViewById<Button>(R.id.receiverStop).requestFocus()
    }

    fun setSound(enabled: Boolean) {
        val allowed = enabled && manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!allowed) manager.abandonAudioFocusRequest(focus)
        updating = true; toggle.isChecked = allowed; updating = false
        sound(allowed)
        if (allowed) { audioError = ""; showState(stateText) }
        if (enabled && !allowed) showState("Sound unavailable while another app has audio focus. Try Sound again.")
    }

    fun showState(text: String) { stateText = text; status.text = listOf(stateText, audioError).filter { it.isNotBlank() }.joinToString("\n") }
    fun showAudioError(text: String) { audioError = text; showState(stateText) }
    fun videoSize(w: Int, h: Int) { if (w > 0 && h > 0) { width = w; height = h; fit() } }
    fun showJpeg(bytes: ByteArray) {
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
    }
    override fun surfaceCreated(holder: SurfaceHolder) { if (!surfaceStarted) { surfaceStarted = true; ready(holder.surface) } }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    // JPEG playback hides SurfaceView, which destroys its surface. The dialog remains active;
    // dismissal and Activity.onStop own the cast stop path.
    override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
}
