package com.local.stabilizer

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private var selectedVideoUri: Uri? = null
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnPick: Button
    private lateinit var btnStabilize: Button
    private lateinit var spinnerMode: Spinner

    private val modes = listOf(
        "Minimal cropping (Crop tipis ~5%, gambar tetap lebar)",
        "Recommended (Seimbang ~12%, paling pas untuk umum)",
        "Most stable (Paling mulus ~20%, redam goyang berat)"
    )

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                selectedVideoUri = uri
                tvStatus.text = "Video dipilih. Pilih mode lalu tekan Stabilkan."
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
            text = "Video Stabilizer"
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
            text = "2. Stabilkan Video"
            isEnabled = false
            setOnClickListener { startStabilization() }
        }

        progressBar = ProgressBar(this).apply {
            visibility = View.GONE
            setPadding(0, 32, 0, 16)
        }

        tvStatus = TextView(this).apply {
            text = "Belum ada video dipilih."
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
        }

        layout.addView(title)
        layout.addView(btnPick)
        layout.addView(spinnerMode)
        layout.addView(btnStabilize)
        layout.addView(progressBar)
        layout.addView(tvStatus)

        setContentView(layout)
    }

    private fun startStabilization() {
        val uri = selectedVideoUri ?: return
        setLoading(true, "Menyiapkan video...")

        Thread {
            try {
                val inputFile = File(cacheDir, "input_raw.mp4")
                val outputFile = File(cacheDir, "stabilized_out.mp4")
                if (outputFile.exists()) outputFile.delete()

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(inputFile).use { output -> input.copyTo(output) }
                }

                // Setelan deshake + crop terkunci ala CapCut (anti-jelly, hanya kompensasi translasi X/Y)
                data class Preset(val rx: Int, val ry: Int, val blockSize: Int, val zoomFactor: String)

                val preset = when (spinnerMode.selectedItemPosition) {
                    0 -> Preset(rx = 16, ry = 16, blockSize = 16, zoomFactor = "1.05")  // Minimal cropping (~5%)
                    1 -> Preset(rx = 32, ry = 32, blockSize = 16, zoomFactor = "1.12")  // Recommended (~12%)
                    else -> Preset(rx = 56, ry = 56, blockSize = 24, zoomFactor = "1.20") // Most stable (~20%)
                }

                runOnUiThread { tvStatus.text = "Menstabilkan video (mohon tunggu)..." }

                val filterChain =
                    "deshake=x=-1:y=-1:w=-1:h=-1:rx=${preset.rx}:ry=${preset.ry}:edge=mirror:blocksize=${preset.blockSize}:contrast=125:search=exhaustive," +
                    "crop=iw/${preset.zoomFactor}:ih/${preset.zoomFactor}," +
                    "scale=iw*${preset.zoomFactor}:ih*${preset.zoomFactor}:flags=lanczos," +
                    "unsharp=5:5:0.4:3:3:0.2"

                // Coba encode hardware Android dulu (h264_mediacodec) agar cepat, fallback ke mpeg4 jika perangkat menolak
                val hwCmd = "-y -i \"${inputFile.absolutePath}\" -vf \"$filterChain\" -c:v h264_mediacodec -b:v 14M -c:a copy \"${outputFile.absolutePath}\""
                var session = FFmpegKit.execute(hwCmd)

                if (!ReturnCode.isSuccess(session.returnCode)) {
                    val swCmd = "-y -i \"${inputFile.absolutePath}\" -vf \"$filterChain\" -c:v mpeg4 -q:v 3 -c:a copy \"${outputFile.absolutePath}\""
                    session = FFmpegKit.execute(swCmd)
                }

                if (!ReturnCode.isSuccess(session.returnCode)) {
                    runOnUiThread {
                        setLoading(false, "Gagal memproses video:\n${session.output?.takeLast(400)}")
                    }
                    return@Thread
                }

                val savedPath = saveToGallery(outputFile)
                runOnUiThread {
                    setLoading(false, "Selesai! Tersimpan di Galeri:\n$savedPath")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setLoading(false, "Error sistem: ${t.javaClass.simpleName} - ${t.message}")
                }
            }
        }.start()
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

    private fun setLoading(loading: Boolean, message: String) {
        progressBar.visibility = if (loading) View.VISIBLE else View.GONE
        btnPick.isEnabled = !loading
        btnStabilize.isEnabled = !loading
        tvStatus.text = message
    }
}
