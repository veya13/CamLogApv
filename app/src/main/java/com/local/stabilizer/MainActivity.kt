package com.local.stabilizer

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.*
import android.net.Uri
import android.opengl.*
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.*

class MainActivity : AppCompatActivity() {

    private var selectedVideoUri: Uri? = null
    private lateinit var tvStatus: TextView
    private lateinit var tvPercent: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnPick: Button
    private lateinit var btnStabilize: Button
    private lateinit var spinnerMode: Spinner

    private val modes = listOf(
        "Minimal cropping (Crop ~5%, tajam & lebar)",
        "Recommended (Seimbang ~12%, ala CapCut)",
        "Most stable (Super mulus ~20%, redam berat)"
    )

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                selectedVideoUri = uri
                tvStatus.text = "Video siap. Pilih mode lalu tekan Stabilkan."
                tvPercent.text = "0%"
                progressBar.progress = 0
                btnStabilize.isEnabled = true
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 80, 48, 48)
        }

        val title = TextView(this).apply {
            text = "GPU Video Stabilizer"
            textSize = 22f
            setPadding(0, 0, 0, 32)
        }

        btnPick = Button(this).apply {
            text = "1. Pilih Video dari Galeri"
            setOnClickListener { pickVideoLauncher.launch("video/*") }
        }

        spinnerMode = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modes)
            setSelection(1)
        }

        btnStabilize = Button(this).apply {
            text = "2. Stabilkan Video (Cepat GPU)"
            isEnabled = false
            setOnClickListener { startStabilization() }
        }

        tvPercent = TextView(this).apply {
            text = "0%"
            textSize = 28f
            gravity = Gravity.CENTER
            setPadding(0, 36, 0, 8)
            visibility = View.GONE
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 16) }
        }

        tvStatus = TextView(this).apply {
            text = "Belum ada video dipilih."
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 0)
        }

        layout.addView(title)
        layout.addView(btnPick)
        layout.addView(spinnerMode)
        layout.addView(btnStabilize)
        layout.addView(tvPercent)
        layout.addView(progressBar)
        layout.addView(tvStatus)

        setContentView(layout)
    }

    private fun updateProgress(percent: Int, message: String) {
        val clamped = percent.coerceIn(1, 100)
        runOnUiThread {
            tvPercent.visibility = View.VISIBLE
            progressBar.visibility = View.VISIBLE
            progressBar.progress = clamped
            tvPercent.text = "$clamped%"
            tvStatus.text = message
        }
    }

    private fun startStabilization() {
        val uri = selectedVideoUri ?: return
        btnPick.isEnabled = false
        btnStabilize.isEnabled = false
        updateProgress(1, "Menyiapkan video...")

        Thread {
            try {
                val inputFile = File(cacheDir, "input_gpu.mp4")
                val outputFile = File(cacheDir, "output_gpu.mp4")
                if (outputFile.exists()) outputFile.delete()

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(inputFile).use { output -> input.copyTo(output) }
                }

                data class Preset(val radius: Int, val zoom: Float, val maxShiftRatio: Float)
                val preset = when (spinnerMode.selectedItemPosition) {
                    0 -> Preset(radius = 12, zoom = 1.05f, maxShiftRatio = 0.022f)
                    1 -> Preset(radius = 24, zoom = 1.12f, maxShiftRatio = 0.052f)
                    else -> Preset(radius = 38, zoom = 1.20f, maxShiftRatio = 0.085f)
                }

                // Tahap 1 (2% - 35%): Analisis lintasan gerakan kamera secara cepat
                val transforms = analyzeMotionFast(inputFile, preset.radius, preset.maxShiftRatio)

                // Tahap 2 (36% - 98%): Render GPU OpenGL + Hardware MediaCodec
                renderWithGpuHardware(inputFile, outputFile, transforms, preset.zoom)

                updateProgress(99, "Menyimpan ke Galeri...")
                val savedPath = saveToGallery(outputFile)

                runOnUiThread {
                    progressBar.progress = 100
                    tvPercent.text = "100%"
                    tvStatus.text = "Selesai! Tersimpan di Galeri:\n$savedPath"
                    btnPick.isEnabled = true
                    btnStabilize.isEnabled = true
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    tvStatus.text = "Gagal: ${t.javaClass.simpleName} - ${t.message}"
                    btnPick.isEnabled = true
                    btnStabilize.isEnabled = true
                }
            }
        }.start()
    }

    data class FrameTransform(val tx: Float, val ty: Float)

    /**
     * Tahap 1: Analisis gerak menggunakan proyeksi profil intensitas 1D (Integral Projection)
     * Sangat cepat (milidetik per frame) dan tahan terhadap rolling shutter / jelly effect.
     */
    private fun analyzeMotionFast(
        inputFile: File,
        smoothRadius: Int,
        maxShiftRatio: Float
    ): List<FrameTransform> {
        updateProgress(3, "Membaca informasi video...")
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(inputFile.absolutePath)

        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1000L
        val fps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 30f
        } else 30f

        val estimatedFrames = ((durationMs / 1000.0) * fps).toInt().coerceAtLeast(2)
        // Sampling 15 titik per detik cukup untuk merekonstruksi kurva gerakan kamera yang mulus
        val sampleStepUs = 66_666L
        val numSamples = ((durationMs * 1000L) / sampleStepUs).toInt().coerceAtLeast(2)

        val smallW = 160
        val smallH = 90
        var prevRowProj: FloatArray? = null
        var prevColProj: FloatArray? = null

        val rawDx = FloatArray(numSamples)
        val rawDy = FloatArray(numSamples)

        for (i in 0 until numSamples) {
            val timeUs = i * sampleStepUs
            val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, smallW, smallH)
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let {
                    Bitmap.createScaledBitmap(it, smallW, smallH, false)
                }
            }

            if (bmp != null) {
                val w = bmp.width
                val h = bmp.height
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                bmp.recycle()

                val rowProj = FloatArray(h)
                val colProj = FloatArray(w)
                for (y in 0 until h) {
                    var sum = 0f
                    val offset = y * w
                    for (x in 0 until w) {
                        val c = pixels[offset + x]
                        val luma = ((c shr 16 and 0xFF) * 0.3f + (c shr 8 and 0xFF) * 0.59f + (c and 0xFF) * 0.11f)
                        sum += luma
                        colProj[x] += luma
                    }
                    rowProj[y] = sum / w
                }
                for (x in 0 until w) colProj[x] /= h

                if (prevRowProj != null && prevColProj != null && prevRowProj!!.size == h && prevColProj!!.size == w) {
                    rawDx[i] = findBestShift1D(prevColProj!!, colProj, maxLag = 18) / w.toFloat()
                    rawDy[i] = findBestShift1D(prevRowProj!!, rowProj, maxLag = 14) / h.toFloat()
                }
                prevRowProj = rowProj
                prevColProj = colProj
            }

            val pct = 4 + ((i.toFloat() / numSamples) * 30f).toInt()
            if (i % 5 == 0) updateProgress(pct, "Menganalisis gerakan kamera...")
        }
        retriever.release()

        // Hitung trajectory kumulatif & haluskan dengan Gaussian filter
        val trajX = FloatArray(numSamples)
        val trajY = FloatArray(numSamples)
        for (i in 1 until numSamples) {
            trajX[i] = trajX[i - 1] + rawDx[i]
            trajY[i] = trajY[i - 1] + rawDy[i]
        }

        val smoothX = gaussianSmooth(trajX, smoothRadius)
        val smoothY = gaussianSmooth(trajY, smoothRadius)

        // Interpolasi ke jumlah frame penuh video
        val result = ArrayList<FrameTransform>(estimatedFrames + 60)
        for (f in 0 until estimatedFrames + 60) {
            val pos = (f.toFloat() / estimatedFrames.coerceAtLeast(1)) * (numSamples - 1)
            val idx0 = pos.toInt().coerceIn(0, numSamples - 1)
            val idx1 = (idx0 + 1).coerceIn(0, numSamples - 1)
            val frac = pos - idx0

            val corrX0 = (smoothX[idx0] - trajX[idx0]).coerceIn(-maxShiftRatio, maxShiftRatio)
            val corrX1 = (smoothX[idx1] - trajX[idx1]).coerceIn(-maxShiftRatio, maxShiftRatio)
            val corrY0 = (smoothY[idx0] - trajY[idx0]).coerceIn(-maxShiftRatio, maxShiftRatio)
            val corrY1 = (smoothY[idx1] - trajY[idx1]).coerceIn(-maxShiftRatio, maxShiftRatio)

            result.add(
                FrameTransform(
                    tx = corrX0 + (corrX1 - corrX0) * frac,
                    ty = corrY0 + (corrY1 - corrY0) * frac
                )
            )
        }
        return result
    }

    private fun findBestShift1D(prev: FloatArray, curr: FloatArray, maxLag: Int): Float {
        var bestLag = 0
        var minErr = Float.MAX_VALUE
        val margin = maxLag + 2
        if (prev.size <= margin * 2) return 0f

        for (lag in -maxLag..maxLag) {
            var err = 0f
            var count = 0
            for (i in margin until (prev.size - margin)) {
                err += abs(prev[i] - curr[i + lag])
                count++
            }
            if (count > 0) {
                err /= count
                if (err < minErr) {
                    minErr = err
                    bestLag = lag
                }
            }
        }
        return bestLag.toFloat()
    }

    private fun gaussianSmooth(data: FloatArray, radius: Int): FloatArray {
        val out = FloatArray(data.size)
        val r = radius.coerceAtLeast(1)
        val sigma = r / 2.2f
        val weights = FloatArray(2 * r + 1)
        var wSum = 0f
        for (k in -r..r) {
            val w = exp(-(k * k) / (2f * sigma * sigma))
            weights[k + r] = w
            wSum += w
        }
        for (i in weights.indices) weights[i] /= wSum

        for (i in data.indices) {
            var acc = 0f
            for (k in -r..r) {
                val idx = (i + k).coerceIn(0, data.lastIndex)
                acc += data[idx] * weights[k + r]
            }
            out[i] = acc
        }
        return out
    }

    /**
     * Tahap 2: Hardware Decode -> OpenGL GPU Shader Transform -> Hardware H.264 Encode + Audio Copy
     */
    private fun renderWithGpuHardware(
        inputFile: File,
        outputFile: File,
        transforms: List<FrameTransform>,
        zoom: Float
    ) {
        updateProgress(36, "Menyiapkan akselerasi GPU...")

        val extractor = MediaExtractor()
        extractor.setDataSource(inputFile.absolutePath)

        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null

        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/") && videoTrackIndex < 0) {
                videoTrackIndex = i
                videoFormat = fmt
            } else if (mime.startsWith("audio/") && audioTrackIndex < 0) {
                audioTrackIndex = i
                audioFormat = fmt
            }
        }

        if (videoTrackIndex < 0 || videoFormat == null) {
            extractor.release()
            throw IllegalStateException("Track video tidak ditemukan.")
        }

        val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
        val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
        val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            videoFormat.getInteger(MediaFormat.KEY_ROTATION)
        } else 0
        val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
            videoFormat.getLong(MediaFormat.KEY_DURATION)
        } else 1_000_000L

        val outBitrate = (width * height * 4.5f).toInt().coerceIn(6_000_000, 28_000_000)
        val outFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, outBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderInputSurface = encoder.createInputSurface()
        encoder.start()

        val eglHelper = EglSurfaceRenderer(encoderInputSurface, width, height)
        val decoderSurface = Surface(eglHelper.surfaceTexture)

        val inMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
        val decoder = MediaCodec.createDecoderByType(inMime)
        decoder.configure(videoFormat, decoderSurface, null, 0)
        decoder.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (rotation != 0) muxer.setOrientationHint(rotation)

        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        val pendingSamples = ArrayList<Triple<Int, ByteBuffer, MediaCodec.BufferInfo>>()

        extractor.selectTrack(videoTrackIndex)

        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var decoderDone = false
        var encoderDone = false
        var frameIdx = 0

        while (!encoderDone) {
            if (!inputDone) {
                val inBufIdx = decoder.dequeueInputBuffer(5_000)
                if (inBufIdx >= 0) {
                    val inBuf = decoder.getInputBuffer(inBufIdx)!!
                    val sampleSize = extractor.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inBufIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = extractor.sampleTime
                        decoder.queueInputBuffer(inBufIdx, 0, sampleSize, pts, 0)
                        extractor.advance()
                    }
                }
            }

            if (!decoderDone) {
                val outBufIdx = decoder.dequeueOutputBuffer(bufferInfo, 5_000)
                if (outBufIdx >= 0) {
                    val doRender = bufferInfo.size > 0
                    decoder.releaseOutputBuffer(outBufIdx, doRender)

                    if (doRender) {
                        eglHelper.awaitNewImage()
                        val tf = transforms[frameIdx.coerceIn(0, transforms.lastIndex)]
                        // Batasi geseran agar pinggir hitam tidak pernah bocor
                        val maxPad = (1f - 1f / zoom) * 0.48f
                        val clampedTx = tf.tx.coerceIn(-maxPad, maxPad)
                        val clampedTy = tf.ty.coerceIn(-maxPad, maxPad)

                        eglHelper.drawFrame(zoom, clampedTx, clampedTy)
                        eglHelper.setPresentationTime(bufferInfo.presentationTimeUs * 1000L)
                        eglHelper.swapBuffers()

                        frameIdx++
                        if (frameIdx % 8 == 0 && durationUs > 0) {
                            val ratio = (bufferInfo.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f)
                            val pct = 37 + (ratio * 56f).toInt()
                            updateProgress(pct, "Merender video di GPU...")
                        }
                    }

                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderDone = true
                        encoder.signalEndOfInputStream()
                    }
                }
            }

            val encStatus = encoder.dequeueOutputBuffer(bufferInfo, 5_000)
            if (encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val newFormat = encoder.outputFormat
                muxerVideoTrack = muxer.addTrack(newFormat)
                if (audioTrackIndex >= 0 && audioFormat != null) {
                    muxerAudioTrack = muxer.addTrack(audioFormat)
                }
                muxer.start()
                muxerStarted = true
                for (item in pendingSamples) {
                    muxer.writeSampleData(item.first, item.second, item.third)
                }
                pendingSamples.clear()
            } else if (encStatus >= 0) {
                val encodedData = encoder.getOutputBuffer(encStatus)!!
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0
                }
                if (bufferInfo.size > 0) {
                    encodedData.position(bufferInfo.offset)
                    encodedData.limit(bufferInfo.offset + bufferInfo.size)
                    if (muxerStarted) {
                        muxer.writeSampleData(muxerVideoTrack, encodedData, bufferInfo)
                    } else {
                        val copy = ByteBuffer.allocateDirect(bufferInfo.size)
                        copy.put(encodedData)
                        copy.flip()
                        val infoCopy = MediaCodec.BufferInfo().apply {
                            set(0, bufferInfo.size, bufferInfo.presentationTimeUs, bufferInfo.flags)
                        }
                        pendingSamples.add(Triple(muxerVideoTrack, copy, infoCopy))
                    }
                }
                encoder.releaseOutputBuffer(encStatus, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    encoderDone = true
                }
            }
        }

        // Salin audio asli secara langsung (tanpa re-encode -> 0.2 detik)
        if (audioTrackIndex >= 0 && muxerAudioTrack >= 0 && muxerStarted) {
            updateProgress(95, "Menggabungkan audio asli...")
            extractor.unselectTrack(videoTrackIndex)
            extractor.selectTrack(audioTrackIndex)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val audioBuf = ByteBuffer.allocateDirect(512 * 1024)
            val audioInfo = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(audioBuf, 0)
                if (size < 0) break
                audioInfo.offset = 0
                audioInfo.size = size
                audioInfo.presentationTimeUs = extractor.sampleTime
                audioInfo.flags = extractor.sampleFlags
                muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                extractor.advance()
            }
        }

        decoder.stop()
        decoder.release()
        encoder.stop()
        encoder.release()
        decoderSurface.release()
        eglHelper.release()
        if (muxerStarted) {
            muxer.stop()
        }
        muxer.release()
        extractor.release()
    }

    private fun saveToGallery(file: File): String {
        val filename = "Stabilized_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Stabilized")
            }
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return file.absolutePath
        contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        }
        return "Movies/Stabilized/$filename"
    }

    /**
     * Renderer OpenGL ES 2.0 untuk memproses zoom & pergeseran frame langsung di GPU
     */
    private class EglSurfaceRenderer(surface: Surface, private val width: Int, private val height: Int) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var programId = 0
        private var textureId = 0
        val surfaceTexture: SurfaceTexture
        private val stMatrix = FloatArray(16)
        private val frameSyncObject = Object()
        private var frameAvailable = false

        private val vertexData: FloatBuffer = ByteBuffer.allocateDirect(20 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 0f, 0f,
                         1f, -1f, 0f, 1f, 0f,
                        -1f,  1f, 0f, 0f, 1f,
                         1f,  1f, 0f, 1f, 1f
                    )
                )
                position(0)
            }

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)

            val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)

            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfaceAttribs, 0)
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

            setupGl()
            surfaceTexture = SurfaceTexture(textureId)
            surfaceTexture.setOnFrameAvailableListener {
                synchronized(frameSyncObject) {
                    frameAvailable = true
                    frameSyncObject.notifyAll()
                }
            }
        }

        private fun setupGl() {
            val vs = """
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                uniform mat4 uSTMatrix;
                uniform float uZoom;
                uniform vec2 uShift;
                varying vec2 vTextureCoord;
                void main() {
                    gl_Position = aPosition;
                    vec2 centered = (aTextureCoord.xy - 0.5) / uZoom + 0.5 + uShift;
                    vTextureCoord = (uSTMatrix * vec4(centered, 0.0, 1.0)).xy;
                }
            """.trimIndent()

            val fs = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, clamp(vTextureCoord, 0.0, 1.0));
                }
            """.trimIndent()

            val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs)
            val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
            programId = GLES20.glCreateProgram()
            GLES20.glAttachShader(programId, vShader)
            GLES20.glAttachShader(programId, fShader)
            GLES20.glLinkProgram(programId)

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            return shader
        }

        fun awaitNewImage() {
            synchronized(frameSyncObject) {
                while (!frameAvailable) {
                    frameSyncObject.wait(2_000)
                    if (!frameAvailable) break
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(stMatrix)
        }

        fun drawFrame(zoom: Float, tx: Float, ty: Float) {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(programId)

            val posLoc = GLES20.glGetAttribLocation(programId, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(programId, "aTextureCoord")
            val matLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")
            val zoomLoc = GLES20.glGetUniformLocation(programId, "uZoom")
            val shiftLoc = GLES20.glGetUniformLocation(programId, "uShift")

            vertexData.position(0)
            GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 20, vertexData)
            GLES20.glEnableVertexAttribArray(posLoc)

            vertexData.position(3)
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 20, vertexData)
            GLES20.glEnableVertexAttribArray(texLoc)

            GLES20.glUniformMatrix4fv(matLoc, 1, false, stMatrix, 0)
            GLES20.glUniform1f(zoomLoc, zoom)
            GLES20.glUniform2f(shiftLoc, tx, ty)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun setPresentationTime(nsecs: Long) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
        }

        fun swapBuffers() {
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
    }
}
