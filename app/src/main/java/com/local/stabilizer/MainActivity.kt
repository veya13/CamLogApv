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

    // 3 pilihan persis seperti CapCut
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
            setSelection(1) // Default: Recommended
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
                val trfFile = File(cacheDir, "transforms.trf")
                val outputFile = File(cacheDir, "stabilized_out.mp4")
                if (trfFile.exists()) trfFile.delete()
                if (outputFile.exists()) outputFile.delete()

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(inputFile).use { output -> input.copyTo(output) }
                }

                // Setelan terkunci ala CapCut:
                // Triple(shakiness, smoothing, zoomPercent, maxShiftPixel)
                data class Preset(val shakiness: Int, val smoothing: Int, val zoom: Int, val maxShift: Int)

                val preset = when (spinnerMode.selectedItemPosition) {
                    0 -> Preset(shakiness = 5, smoothing = 10, zoom = 5, maxShift = 28)   // Minimal cropping (~5%)
                    1 -> Preset(shakiness = 7, smoothing = 24, zoom = 12, maxShift = 65)  // Recommended (~12%)
                    else -> Preset(shakiness = 9, smoothing = 38, zoom = 20, maxShift = 110) // Most stable (~20%)
                }

                runOnUiThread { tvStatus.text = "Tahap 1/2: Menganalisis gerakan video..." }

                val pass1Cmd = "-y -i \"${inputFile.absolutePath}\" -vf \"vidstabdetect=shakiness=${preset.shakiness}:accuracy=15:result='${trfFile.absolutePath}'\" -f null -"
                val session1 = FFmpegKit.execute(pass1Cmd)

                if (!ReturnCode.isSuccess(session1.returnCode)) {
                    runOnUiThread { setLoading(false, "Gagal analisis gerak:\n${session1.failStackTrace}") }
                    return@Thread
                }

                runOnUiThread { tvStatus.text = "Tahap 2/2: Menstabilkan video..." }

                // optzoom=0 + zoom tetap mengunci ukuran frame agar tidak zoom maju-mundur dan tidak jadi jelly
                val pass2Cmd = "-y -i \"${inputFile.absolutePath}\" -vf \"vidstabtransform=input='${trfFile.absolutePath}':smoothing=${preset.smoothing}:optzoom=0:zoom=${preset.zoom}:maxshift=${preset.maxShift}:maxangle=0.05:interpol=bicubic:crop=black,unsharp=5:5:0.5:3:3:0.3\" -c:v libx264 -preset fast -crf 18 -c:a copy \"${outputFile.absolutePath}\""
                val session2 = FFmpegKit.execute(pass2Cmd)

                if (!ReturnCode.isSuccess(session2.returnCode)) {
                    runOnUiThread { setLoading(false, "Gagal memproses video:\n${session2.failStackTrace}") }
                    return@Thread
                }

                val savedPath = saveToGallery(outputFile)
                runOnUiThread {
                    setLoading(false, "Selesai! Tersimpan di Galeri:\n$savedPath")
                }
            } catch (e: Exception) {
                runOnUiThread { setLoading(false, "Error: ${e.message}") }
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
