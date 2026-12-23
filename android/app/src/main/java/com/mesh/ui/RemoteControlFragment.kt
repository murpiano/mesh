package com.mesh.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.Bundle
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.mesh.R
import com.mesh.core.ControlOp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** PC screen and input are available only after the person at the PC approves this session. */
class RemoteControlFragment : Fragment(R.layout.fragment_remote_control) {
    companion object {
        fun newInstance(uuid: String) = RemoteControlFragment().apply {
            arguments = Bundle().apply { putString("uuid", uuid) }
        }
    }
    private val uuid get() = requireArguments().getString("uuid")!!
    private val main get() = requireActivity() as MainActivity
    private var frame: Bitmap? = null
    private var refreshRequested = false

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        val image = view.findViewById<ImageView>(R.id.remoteScreen)
        val status = view.findViewById<TextView>(R.id.remoteStatus)
        view.findViewById<Button>(R.id.remoteRefresh).setOnClickListener { refreshRequested = true }
        view.findViewById<Button>(R.id.remoteScrollUp).setOnClickListener { command(ControlOp.POINTER_SCROLL, number = 120) }
        view.findViewById<Button>(R.id.remoteScrollDown).setOnClickListener { command(ControlOp.POINTER_SCROLL, number = -120) }
        val input = view.findViewById<EditText>(R.id.remoteInput)
        view.findViewById<Button>(R.id.remoteSend).setOnClickListener {
            val text = input.text.toString()
            if (text.isNotEmpty()) command(ControlOp.TYPE_TEXT, text = text) { input.text.clear() }
        }
        var downAt = 0L
        image.setOnClickListener { }
        image.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downAt = event.eventTime; true }
                MotionEvent.ACTION_UP -> {
                    val bitmap = frame ?: return@setOnTouchListener true
                    val rect = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
                    image.imageMatrix.mapRect(rect)
                    if (rect.contains(event.x, event.y)) {
                        val x = ((event.x - rect.left) / rect.width() * 65535).toInt().coerceIn(0, 65535)
                        val y = ((event.y - rect.top) / rect.height() * 65535).toInt().coerceIn(0, 65535)
                        command(ControlOp.POINTER_CLICK, arg = if (event.eventTime - downAt >= 600) "right" else "left",
                            number = (x.toLong() shl 32) or y.toLong())
                    }
                    image.performClick()
                    true
                }
                else -> true
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                try {
                    val reply = main.remoteCommand(uuid, ControlOp.DESKTOP_FRAME)
                    val bytes = Base64.decode(reply.text, Base64.DEFAULT)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw java.io.IOException("PC sent an invalid picture.")
                    frame?.recycle(); frame = bitmap
                    image.setImageBitmap(bitmap)
                    status.text = "Connected (tap screen to click)"
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { status.text = e.message ?: "PC screen unavailable." }
                if (!refreshRequested) delay(1000)
                refreshRequested = false
            }
        }
    }

    private fun command(op: Int, text: String = "", arg: String = "", number: Long = 0,
        onSuccess: () -> Unit = {}) {
        viewLifecycleOwner.lifecycleScope.launch {
            try { main.remoteCommand(uuid, op, text, arg, number); onSuccess() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { view?.findViewById<TextView>(R.id.remoteStatus)?.text = e.message ?: "Control failed." }
        }
    }

    override fun onDestroyView() {
        frame?.recycle(); frame = null
        super.onDestroyView()
    }
}
