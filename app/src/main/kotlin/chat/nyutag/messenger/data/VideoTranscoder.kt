// Нютаг. Пережатие ролика до 720p H.264 своими руками, как у iOS: декодер → поверхность OpenGL → кодер,
// звук перекладывается как есть, поворот остаётся подсказкой контейнера. Сторонних библиотек нет.

package chat.nyutag.messenger.data

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

object VideoTranscoder {
    /** Что внутри ролика: размеры без учёта поворота, поворот, длительность. */
    class Probe(val width: Int, val height: Int, val rotation: Int, val durationUs: Long)

    fun probe(path: String): Probe? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            val index = videoTrack(extractor) ?: return null
            val format = extractor.getTrackFormat(index)
            return Probe(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT),
                         rotationOf(format, path), if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0)
        } catch (e: Exception) {
            return null
        } finally {
            extractor.release()
        }
    }

    /** Пережать так, чтобы короткая сторона была не больше `maxShort`, с битрейтом `bitrate`. Не вышло — false. */
    fun shrink(source: File, out: File, maxShort: Int, bitrate: Int): Boolean {
        val extractor = MediaExtractor()
        val frames = HandlerThread("video-frames").apply { start() }
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var canvas: Canvas? = null
        try {
            extractor.setDataSource(source.path)
            val videoIndex = videoTrack(extractor) ?: return false
            val input = extractor.getTrackFormat(videoIndex)
            val mime = input.getString(MediaFormat.KEY_MIME) ?: return false
            val srcW = input.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = input.getInteger(MediaFormat.KEY_HEIGHT)
            val scale = minOf(1f, maxShort.toFloat() / max(1, minOf(srcW, srcH)))
            val width = ((srcW * scale).roundToInt() / 2) * 2
            val height = ((srcH * scale).roundToInt() / 2) * 2
            val rotation = rotationOf(input, source.path)
            val fps = runCatching { input.getInteger(MediaFormat.KEY_FRAME_RATE) }
                .recoverCatching { input.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrDefault(30).coerceIn(10, 60)
            val audioFormat = audioTrack(extractor)?.let { extractor.getTrackFormat(it) }

            val target = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            canvas = Canvas(encoder.createInputSurface(), width, height, Handler(frames.looper))
            encoder.start()
            decoder = MediaCodec.createDecoderByType(mime).apply {
                configure(input, canvas.surface, null, 0)
                start()
            }
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)
            extractor.selectTrack(videoIndex)

            var videoOut = -1
            var audioOut = -1
            var inputDone = false
            var decodeDone = false
            var encodeDone = false
            val info = MediaCodec.BufferInfo()
            while (!encodeDone) {
                if (!inputDone) {
                    val slot = decoder.dequeueInputBuffer(10_000)
                    if (slot >= 0) {
                        val buffer = decoder.getInputBuffer(slot) ?: return false
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                if (!decodeDone) {
                    val slot = decoder.dequeueOutputBuffer(info, 10_000)
                    if (slot >= 0) {
                        val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val render = info.size > 0
                        decoder.releaseOutputBuffer(slot, render)
                        if (render) {
                            if (!canvas.awaitFrame()) return false
                            canvas.draw(info.presentationTimeUs * 1000)
                        }
                        if (last) {
                            decodeDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }
                while (true) {
                    val slot = encoder.dequeueOutputBuffer(info, if (decodeDone) 10_000 else 0)
                    if (slot == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Дорожки добавляются только до старта: звук кладём сюда же, пишем после видео.
                        videoOut = muxer.addTrack(encoder.outputFormat)
                        audioOut = audioFormat?.let { muxer.addTrack(it) } ?: -1
                        muxer.start()
                        continue
                    }
                    if (slot < 0) continue
                    val buffer = encoder.getOutputBuffer(slot) ?: return false
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && videoOut >= 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        muxer.writeSampleData(videoOut, buffer, info)
                    }
                    encoder.releaseOutputBuffer(slot, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        encodeDone = true
                        break
                    }
                }
            }
            if (videoOut < 0) return false
            if (audioOut >= 0 && !copyAudio(source, muxer, audioOut)) return false
            muxer.stop()
            return true
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { canvas?.release() }
            runCatching { muxer?.release() }
            extractor.release()
            frames.quitSafely()
        }
    }

    private fun videoTrack(extractor: MediaExtractor): Int? = track(extractor, "video/")
    private fun audioTrack(extractor: MediaExtractor): Int? = track(extractor, "audio/")

    private fun track(extractor: MediaExtractor, prefix: String): Int? =
        (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true }

    /** Поворот у части телефонов лежит только в метаданных контейнера. */
    private fun rotationOf(format: MediaFormat, path: String): Int {
        if (format.containsKey(MediaFormat.KEY_ROTATION)) return format.getInteger(MediaFormat.KEY_ROTATION)
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            retriever.release()
        }
    }

    /** Звуковая дорожка — как есть, в уже запущенный muxer. */
    private fun copyAudio(source: File, muxer: MediaMuxer, track: Int): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.path)
            val index = audioTrack(extractor) ?: return false
            val format = extractor.getTrackFormat(index)
            val size = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) max(1 shl 16, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)) else 1 shl 20
            extractor.selectTrack(index)
            val buffer = ByteBuffer.allocate(size)
            val info = MediaCodec.BufferInfo()
            while (true) {
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.offset = 0
                info.presentationTimeUs = extractor.sampleTime
                info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(track, buffer, info)
                extractor.advance()
            }
            return true
        } catch (e: Exception) {
            return false
        } finally {
            extractor.release()
        }
    }

    /** Кадр декодера приходит текстурой на поверхность, отсюда рисуется квадратом на вход кодера. Всё в потоке вызова. */
    private class Canvas(target: Surface, width: Int, height: Int, handler: Handler) {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: EGLContext
        private val window: EGLSurface
        private val texture: Int
        private val surfaceTexture: SurfaceTexture
        val surface: Surface
        private val program: Int
        private val position: Int
        private val coordinate: Int
        private val transform: Int
        private val matrix = FloatArray(16)
        private val arrived = Semaphore(0)
        private val vertices = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val texels = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        init {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "egl" }
            val attributes = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "egl config" }
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(display, configs[0], target, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, window, window, context)) { "egl current" }

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texture = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            surfaceTexture = SurfaceTexture(texture)
            // Слушатель на своём потоке: ждём кадр в потоке пережатия, уведомление приходит с другого.
            surfaceTexture.setOnFrameAvailableListener({ arrived.release() }, handler)
            surface = Surface(surfaceTexture)

            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
            GLES20.glLinkProgram(program)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            check(linked[0] == GLES20.GL_TRUE) { "gl program" }
            position = GLES20.glGetAttribLocation(program, "aPosition")
            coordinate = GLES20.glGetAttribLocation(program, "aCoordinate")
            transform = GLES20.glGetUniformLocation(program, "uTransform")
            GLES20.glViewport(0, 0, width, height)
        }

        /** Кадр декодера дошёл до текстуры; дольше 2,5 с — что-то сломалось. */
        fun awaitFrame(): Boolean = arrived.tryAcquire(2_500, TimeUnit.MILLISECONDS)

        fun draw(presentationNs: Long) {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matrix)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0)
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)
            GLES20.glEnableVertexAttribArray(coordinate)
            GLES20.glVertexAttribPointer(coordinate, 2, GLES20.GL_FLOAT, false, 0, texels)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(position)
            GLES20.glDisableVertexAttribArray(coordinate)
            EGLExt.eglPresentationTimeANDROID(display, window, presentationNs)
            EGL14.eglSwapBuffers(display, window)
        }

        fun release() {
            surface.release()
            surfaceTexture.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, window)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }

        private fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "gl shader" }
            return id
        }

        private fun floats(vararg values: Float) =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(values).apply { position(0) }

        private companion object {
            const val EGL_RECORDABLE_ANDROID = 0x3142
            const val VERTEX = """
                attribute vec4 aPosition;
                attribute vec4 aCoordinate;
                uniform mat4 uTransform;
                varying vec2 vCoordinate;
                void main() {
                    gl_Position = aPosition;
                    vCoordinate = (uTransform * aCoordinate).xy;
                }
            """
            const val FRAGMENT = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vCoordinate;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vCoordinate);
                }
            """
        }
    }
}
