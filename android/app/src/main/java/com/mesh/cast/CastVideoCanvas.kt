package com.mesh.cast

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** GPU-only copy from the projection surface to the encoder. It keeps the captured image's
 * proportions inside a 16:9 video frame and rotates it without changing Android's UI. */
internal class CastVideoCanvas(
    output: Surface,
    private val width: Int,
    private val height: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    initialTurns: Int,
    private val onError: (String) -> Unit
) : AutoCloseable {
    private val thread = HandlerThread("mesh-cast-canvas").apply { start() }
    private val handler = Handler(thread.looper)
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var texture = 0
    private var program = 0
    private var positionHandle = 0
    private var coordinateHandle = 0
    private var matrixHandle = 0
    private var imageHandle = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var sourceSurface: Surface? = null
    private var sourceW = sourceWidth
    private var sourceH = sourceHeight
    private var turns = initialTurns and 3
    private var lastTimestamp = 0L
    private val matrix = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val uv = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var closed = false

    val inputSurface: Surface

    init {
        val ready = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try { setup(output) } catch (error: Throwable) { failure = error }
            finally { ready.countDown() }
        }
        if (!ready.await(5, TimeUnit.SECONDS) || failure != null) {
            close()
            throw IllegalStateException("Cast video canvas could not start", failure)
        }
        inputSurface = requireNotNull(sourceSurface)
    }

    fun resizeSource(width: Int, height: Int) {
        val resize = {
            sourceW = width
            sourceH = height
            lastTimestamp = 0L
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
        if (Looper.myLooper() == thread.looper) {
            resize()
            return
        }
        val done = CountDownLatch(1)
        check(handler.post { try { resize() } finally { done.countDown() } })
        check(done.await(2, TimeUnit.SECONDS)) { "Cast video canvas resize timed out" }
    }

    fun rotate(turns: Int) { handler.post { this.turns = turns and 3 } }

    private fun setup(output: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, IntArray(2), 0,
            IntArray(2), 0))
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0)
        val config = requireNotNull(configs[0])
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT)
        window = EGL14.eglCreateWindowSurface(display, config, output,
            intArrayOf(EGL14.EGL_NONE), 0)
        check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context))
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        texture = names[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val vertex = compile(GLES20.GL_VERTEX_SHADER, """
            attribute vec2 position;
            attribute vec2 coordinate;
            uniform mat4 textureMatrix;
            varying vec2 uv;
            void main() { gl_Position = vec4(position, 0.0, 1.0); uv = (textureMatrix * vec4(coordinate, 0.0, 1.0)).xy; }
        """.trimIndent())
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 uv;
            uniform samplerExternalOES image;
            void main() { gl_FragColor = texture2D(image, uv); }
        """.trimIndent())
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "Cast canvas shader link failed" }
        positionHandle = GLES20.glGetAttribLocation(program, "position")
        coordinateHandle = GLES20.glGetAttribLocation(program, "coordinate")
        matrixHandle = GLES20.glGetUniformLocation(program, "textureMatrix")
        imageHandle = GLES20.glGetUniformLocation(program, "image")
        surfaceTexture = SurfaceTexture(texture).apply {
            setDefaultBufferSize(sourceW, sourceH)
            setOnFrameAvailableListener({
                runCatching { render() }.onFailure { error ->
                    if (!closed) onError("Cast video renderer failed: ${error.message ?: error.javaClass.simpleName}")
                }
            }, handler)
        }
        sourceSurface = Surface(surfaceTexture)
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    private fun render() {
        if (closed) return
        val capture = surfaceTexture ?: return
        capture.updateTexImage() // newest frame wins; do not queue stale video frames
        val timestamp = capture.timestamp
        // Keep the receiver's 30 fps offer and the canvas rate in sync.
        val minimumFrameNs = 30_000_000L
        if (timestamp <= lastTimestamp || timestamp - lastTimestamp < minimumFrameNs) return
        lastTimestamp = timestamp
        capture.getTransformMatrix(matrix)
        val rotated = turns and 1 != 0
        val contentW = if (rotated) sourceH else sourceW
        val contentH = if (rotated) sourceW else sourceH
        val (x, y) = CastCanvasFit.insideSafeArea(width, height, contentW, contentH)
        vertices.clear()
        vertices.put(floatArrayOf(-x, -y, x, -y, -x, y, x, y)).position(0)
        uv.clear()
        uv.put(when (turns) {
            1 -> floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f)
            2 -> floatArrayOf(1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f)
            3 -> floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f)
            else -> floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        }).position(0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glEnableVertexAttribArray(coordinateHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glVertexAttribPointer(coordinateHandle, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glUniformMatrix4fv(matrixHandle, 1, false, matrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(imageHandle, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, window, timestamp)
        check(EGL14.eglSwapBuffers(display, window)) { "EGL swap failed" }
    }

    override fun close() {
        if (closed) return
        closed = true
        val done = CountDownLatch(1)
        handler.post {
            try {
                surfaceTexture?.setOnFrameAvailableListener(null)
                sourceSurface?.release()
                surfaceTexture?.release()
                if (program != 0) GLES20.glDeleteProgram(program)
                if (texture != 0) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } finally { done.countDown(); thread.quitSafely() }
        }
        if (Thread.currentThread() !== thread) done.await(2, TimeUnit.SECONDS)
    }
}
