package com.dexadvanced.dexwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware-accelerated multi-image slideshow renderer (EGL dual-texture crossfade -> AVC MP4).
 * Produces a seamless, battery-friendly looping MP4 played natively on Samsung DeX (which=9).
 */
object SlideshowRenderer {
    private const val TIMEOUT_US = 10_000L
    private const val FADE_FRAMES = 30 // 1.0s smooth crossfade at 30 fps
    private const val FADE_STEP_US = 33_333L
    private const val HOLD_FRAMES_PER_SEC = 2 // 500ms hold steps keep encoding fast and files tiny
    private const val HOLD_STEP_US = 500_000L
    private const val MAX_DECODE_EDGE = 2048

    fun renderSlideshowMp4(
        context: Context,
        imageUris: List<Uri>,
        outputFile: File,
        targetWidth: Int,
        targetHeight: Int,
        scaleMode: WallpaperScaleMode,
        intervalSec: Int,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Float) -> Unit = {},
    ): Long {
        require(imageUris.isNotEmpty()) { "No images selected" }
        val (outW, outH) = WallpaperLogic.computeEncodedDimensions(targetWidth, targetHeight)
        val safeInterval = WallpaperLogic.normalizeSlideInterval(intervalSec)
        val holdSteps = (safeInterval * HOLD_FRAMES_PER_SEC).coerceAtLeast(2)
        val fadeSteps = if (imageUris.size >= 2) FADE_FRAMES else 0
        val totalFrames = imageUris.size * (holdSteps + fadeSteps)

        val pixelRatio = (outW.toFloat() * outH.toFloat()) / (1920f * 1080f)
        val bitrate = (6_000_000f * pixelRatio).toInt().coerceIn(2_000_000, 8_000_000)

        var step = "INIT"
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var egl: EglCrossfadeSurface? = null

        try {
            step = "ENCODER_SETUP"
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            step = "EGL_SETUP"
            egl = EglCrossfadeSurface(inputSurface)

            step = "MUXER_SETUP"
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val encInfo = MediaCodec.BufferInfo()
            var encoderDone = false

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) encoder.signalEndOfInputStream()
                var eosRetries = 0
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) TIMEOUT_US else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                            eosRetries++
                            if (eosRetries > 250) {
                                encoderDone = true
                                return
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "Encoder format changed twice" }
                            trackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val buf = encoder.getOutputBuffer(outIdx)
                            if (buf != null && encInfo.size > 0 &&
                                (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted
                            ) {
                                buf.position(encInfo.offset)
                                buf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(trackIndex, buf, encInfo)
                            }
                            val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(outIdx, false)
                            if (eos) {
                                encoderDone = true
                                return
                            }
                        }
                    }
                }
            }

            fun loadIntoTexture(index: Int, uri: Uri, texSlot: Int): Pair<Float, Float> {
                step = "DECODE_IMG_$index"
                val bmp = decodeOrientedBitmap(context, uri, MAX_DECODE_EDGE)
                    ?: error("Cannot decode image #$index ($uri)")
                val uploadBmp = if (bmp.config != Bitmap.Config.ARGB_8888 || bmp.isRecycled) {
                    bmp.copy(Bitmap.Config.ARGB_8888, false).also { if (it !== bmp) bmp.recycle() }
                } else {
                    bmp
                }
                try {
                    step = "GL_UPLOAD_$index"
                    egl.uploadBitmap(texSlot, uploadBmp)
                    return WallpaperLogic.computeQuadScale(
                        videoWidth = uploadBmp.width,
                        videoHeight = uploadBmp.height,
                        rotationDegrees = 0,
                        targetWidth = outW,
                        targetHeight = outH,
                        mode = scaleMode,
                    )
                } finally {
                    uploadBmp.recycle()
                }
            }

            var slotA = 0
            var slotB = 1
            var scaleA = loadIntoTexture(0, imageUris[0], slotA)
            var scaleB = scaleA
            var ptsUs = 0L
            var rendered = 0
            var lastPct = -1

            fun reportProgress() {
                rendered++
                val frac = (rendered.toFloat() / totalFrames.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                val pct = (frac * 100f).toInt()
                if (pct != lastPct && (pct == 100 || pct - lastPct >= 2)) {
                    lastPct = pct
                    onProgress(frac)
                }
            }

            for (i in imageUris.indices) {
                if (cancelled.get()) throw IllegalStateException("Cancelled")

                step = "DRAW_HOLD_$i"
                repeat(holdSteps) {
                    if (cancelled.get()) throw IllegalStateException("Cancelled")
                    egl.drawFrame(slotA, slotB, scaleA, scaleB, 0f, ptsUs * 1000L)
                    ptsUs += HOLD_STEP_US
                    drainEncoder(false)
                    reportProgress()
                }

                if (imageUris.size >= 2) {
                    val nextIdx = (i + 1) % imageUris.size
                    scaleB = loadIntoTexture(nextIdx, imageUris[nextIdx], slotB)
                    step = "DRAW_FADE_${i}_$nextIdx"
                    for (f in 1..fadeSteps) {
                        if (cancelled.get()) throw IllegalStateException("Cancelled")
                        val mix = WallpaperLogic.smoothstep(f.toFloat() / fadeSteps.toFloat())
                        egl.drawFrame(slotA, slotB, scaleA, scaleB, mix, ptsUs * 1000L)
                        ptsUs += FADE_STEP_US
                        drainEncoder(false)
                        reportProgress()
                    }
                    val tmpSlot = slotA
                    slotA = slotB
                    slotB = tmpSlot
                    scaleA = scaleB
                }
            }

            step = "DRAIN_EOS"
            drainEncoder(endOfStream = true)
            step = "FINALIZE"
            check(encoderDone && muxerStarted && outputFile.isFile && outputFile.length() > 0L) {
                "Slideshow output invalid (encoderDone=$encoderDone muxerStarted=$muxerStarted len=${outputFile.length()})"
            }
            onProgress(1f)
            return outputFile.length()
        } catch (t: Throwable) {
            runCatching { outputFile.delete() }
            throw RuntimeException("[$step] ${t.javaClass.simpleName}: ${t.message}", t)
        } finally {
            runCatching { egl?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }

    internal fun decodeOrientedBitmap(context: Context, uri: Uri, maxEdge: Int): Bitmap? {
        val resolver = context.applicationContext.contentResolver
        // Try ImageDecoder first (handles HEIC/AVIF/WebP/EXIF orientation natively on API 31+).
        val decodedViaImageDecoder = runCatching {
            val source = ImageDecoder.createSource(resolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
                val w = info.size.width
                val h = info.size.height
                val longEdge = maxOf(w, h)
                if (longEdge > maxEdge && w > 0 && h > 0) {
                    val scale = maxEdge.toFloat() / longEdge.toFloat()
                    val tw = (w * scale).toInt().coerceAtLeast(1)
                    val th = (h * scale).toInt().coerceAtLeast(1)
                    decoder.setTargetSize(tw, th)
                }
            }
        }.getOrNull()
        if (decodedViaImageDecoder != null) {
            return if (decodedViaImageDecoder.config == Bitmap.Config.ARGB_8888) {
                decodedViaImageDecoder
            } else {
                decodedViaImageDecoder.copy(Bitmap.Config.ARGB_8888, false)
                    .also { if (it !== decodedViaImageDecoder) decodedViaImageDecoder.recycle() }
            }
        }

        // Fallback: BitmapFactory + ExifInterface.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        val sample = WallpaperLogic.computeSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val orientation = runCatching {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return decoded
        }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }
}

private class EglCrossfadeSurface(outputSurface: Surface) {
    private val eglDisplay: EGLDisplay
    private val eglContext: EGLContext
    private val eglSurface: EGLSurface
    private val texIds = IntArray(2)
    private val program: Int
    private val posHandle: Int
    private val texAHandle: Int
    private val texBHandle: Int
    private val scaleAHandle: Int
    private val scaleBHandle: Int
    private val mixHandle: Int
    private val vertexBuffer: FloatBuffer

    init {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "EGL_NO_DISPLAY" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        eglDisplay = display

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val config = configs[0]!!
        eglContext = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, outputSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }

        GLES20.glGenTextures(2, texIds, 0)
        for (id in texIds) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        checkGl("glGenTextures")

        val verts = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
        )
        vertexBuffer = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(verts).apply { position(0) }

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val status = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "GL link failed: ${GLES20.glGetProgramInfoLog(prog)}" }
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
        posHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texAHandle = GLES20.glGetUniformLocation(program, "uTexA")
        texBHandle = GLES20.glGetUniformLocation(program, "uTexB")
        scaleAHandle = GLES20.glGetUniformLocation(program, "uScaleA")
        scaleBHandle = GLES20.glGetUniformLocation(program, "uScaleB")
        mixHandle = GLES20.glGetUniformLocation(program, "uMix")
    }

    fun uploadBitmap(slot: Int, bitmap: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[slot])
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        checkGl("texImage2D(${bitmap.width}x${bitmap.height},${bitmap.config})")
    }

    fun drawFrame(
        slotA: Int,
        slotB: Int,
        scaleA: Pair<Float, Float>,
        scaleB: Pair<Float, Float>,
        mix: Float,
        presentationTimeNs: Long,
    ) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[slotA])
        GLES20.glUniform1i(texAHandle, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[slotB])
        GLES20.glUniform1i(texBHandle, 1)

        GLES20.glUniform2f(scaleAHandle, scaleA.first, scaleA.second)
        GLES20.glUniform2f(scaleBHandle, scaleB.first, scaleB.second)
        GLES20.glUniform1f(mixHandle, mix.coerceIn(0f, 1f))

        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posHandle)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
        check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}" }
    }

    fun release() {
        runCatching { GLES20.glDeleteTextures(2, texIds, 0) }
        runCatching { GLES20.glDeleteProgram(program) }
        runCatching {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
    }

    private fun checkGl(op: String) {
        val err = GLES20.glGetError()
        check(err == GLES20.GL_NO_ERROR) { "GL error at $op: 0x${Integer.toHexString(err)}" }
    }

    private fun compileShader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] == GLES20.GL_TRUE) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            varying vec2 vPos;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vPos = aPosition;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vPos;
            uniform sampler2D uTexA;
            uniform sampler2D uTexB;
            uniform vec2 uScaleA;
            uniform vec2 uScaleB;
            uniform float uMix;

            vec4 sampleScaled(sampler2D tex, vec2 pos, vec2 scale) {
                vec2 uv = (pos / scale) * 0.5 + 0.5;
                uv.y = 1.0 - uv.y;
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    return vec4(0.0, 0.0, 0.0, 1.0);
                }
                return texture2D(tex, uv);
            }

            void main() {
                vec4 ca = sampleScaled(uTexA, vPos, uScaleA);
                vec4 cb = sampleScaled(uTexB, vPos, uScaleB);
                gl_FragColor = mix(ca, cb, uMix);
            }
        """
    }
}
