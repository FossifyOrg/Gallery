package org.fossify.gallery.activities

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline Real-ESRGAN general x4 enhancement.
 * Model: Real-ESRGAN-General-x4v3, BSD-3-Clause; source weights by Xintao Wang.
 */
class AiEnhanceActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var preview: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var downloadButton: Button
    private lateinit var enhanceButton: Button
    private lateinit var saveButton: Button
    private var sourceBitmap: Bitmap? = null
    private var enhancedBitmap: Bitmap? = null

    private val modelFile: File
        get() = File(noBackupFilesDir, MODEL_NAME)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "AI Photo Enhancer"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(0xFF101722.toInt())
        }
        status = TextView(this).apply {
            text = "On-device AI • Your photo stays on this phone"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
        }
        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundResource(org.fossify.gallery.R.drawable.glass_surface)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        downloadButton = Button(this).apply { text = "Download AI model (4.9 MB)" }
        enhanceButton = Button(this).apply {
            text = "Enhance 4×"
            isEnabled = false
        }
        saveButton = Button(this).apply {
            text = "Save enhanced photo"
            isEnabled = false
        }
        root.addView(status)
        root.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(16)
            bottomMargin = dp(12)
        })
        root.addView(progress)
        root.addView(downloadButton)
        root.addView(enhanceButton)
        root.addView(saveButton)
        setContentView(root)

        val inputUri = intent.data
        if (inputUri == null) {
            status.text = "No photo received. Open AI Enhance from the photo editor."
            downloadButton.isEnabled = false
            enhanceButton.isEnabled = false
            return
        }

        lifecycleScope.launch {
            try {
                sourceBitmap = withContext(Dispatchers.IO) { decodeForAi(inputUri) }
                preview.setImageBitmap(sourceBitmap)
                status.text = "Ready • 4× AI upscaling and noise reduction"
                downloadButton.isEnabled = !modelFile.exists() || modelFile.length() != MODEL_BYTES
                if (!downloadButton.isEnabled) enhanceButton.isEnabled = true
            } catch (e: Exception) {
                status.text = "Could not open photo: ${e.message ?: "unknown error"}"
                downloadButton.isEnabled = false
            }
        }

        downloadButton.setOnClickListener { downloadModel() }
        enhanceButton.setOnClickListener { enhance() }
        saveButton.setOnClickListener { saveResult() }
    }

    private fun downloadModel() {
        downloadButton.isEnabled = false
        progress.visibility = View.VISIBLE
        status.text = "Downloading the AI model…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val temp = File(noBackupFilesDir, "$MODEL_NAME.part")
                    val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 20000
                        readTimeout = 60000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Fossify-Gallery-AI")
                    }
                    try {
                        connection.connect()
                        if (connection.responseCode !in 200..299) {
                            error("Model server returned HTTP ${connection.responseCode}")
                        }
                        connection.inputStream.use { input ->
                            temp.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var read: Int
                                var total = 0L
                                while (input.read(buffer).also { read = it } != -1) {
                                    output.write(buffer, 0, read)
                                    total += read
                                    withContext(Dispatchers.Main) {
                                        val length = connection.contentLengthLong
                                        progress.progress = if (length > 0) (total * 100 / length).toInt() else 0
                                    }
                                }
                            }
                        }
                    } finally {
                        connection.disconnect()
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    val hash = temp.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                        digest.digest().joinToString("") { "%02x".format(it) }
                    }
                    check(hash.equals(MODEL_SHA256, true)) { "Model checksum mismatch. Download removed." }
                    check(temp.length() in (MODEL_BYTES - 1024)..(MODEL_BYTES + 1024)) { "Unexpected model size." }
                    if (modelFile.exists()) modelFile.delete()
                    check(temp.renameTo(modelFile)) { "Could not install model file." }
                }
            }
            progress.visibility = View.GONE
            if (result.isSuccess) {
                status.text = "AI model ready • processing runs offline"
                enhanceButton.isEnabled = true
                downloadButton.visibility = View.GONE
            } else {
                status.text = "Model download failed: ${result.exceptionOrNull()?.message}"
                downloadButton.isEnabled = true
            }
        }
    }

    private fun enhance() {
        val input = sourceBitmap ?: return
        enhanceButton.isEnabled = false
        downloadButton.isEnabled = false
        saveButton.isEnabled = false
        progress.visibility = View.VISIBLE
        status.text = "AI enhancement running on this device…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) { runCatching { runRealEsrgan(input) } }
            progress.visibility = View.GONE
            if (result.isSuccess) {
                enhancedBitmap = result.getOrThrow()
                preview.setImageBitmap(enhancedBitmap)
                status.text = "Enhanced • 4× resolution • ready to save"
                saveButton.isEnabled = true
            } else {
                status.text = "Enhancement failed: ${result.exceptionOrNull()?.message}"
                enhanceButton.isEnabled = true
            }
        }
    }

    private fun runRealEsrgan(input: Bitmap): Bitmap {
        check(modelFile.exists() && modelFile.length() == MODEL_BYTES) { "AI model is missing. Download it first." }
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(4)
        }
        env.createSession(modelFile.absolutePath, options).use { session ->
            val inputName = session.inputNames.first()
            val scale = 4
            val output = Bitmap.createBitmap(input.width * scale, input.height * scale, Bitmap.Config.ARGB_8888)
            val tile = 128
            val pad = 8
            val tilesX = (input.width + tile - 1) / tile
            val tilesY = (input.height + tile - 1) / tile
            var done = 0
            val total = tilesX * tilesY
            for (ty in 0 until tilesY) {
                for (tx in 0 until tilesX) {
                    val x0 = tx * tile
                    val y0 = ty * tile
                    val x1 = min(x0 + tile, input.width)
                    val y1 = min(y0 + tile, input.height)
                    val px0 = max(0, x0 - pad)
                    val py0 = max(0, y0 - pad)
                    val px1 = min(input.width, x1 + pad)
                    val py1 = min(input.height, y1 + pad)
                    val w = px1 - px0
                    val h = py1 - py0
                    val pixels = IntArray(w * h)
                    input.getPixels(pixels, 0, w, px0, py0, w, h)
                    val plane = w * h
                    val tensorData = FloatBuffer.allocate(plane * 3)
                    for (i in 0 until plane) tensorData.put(i, ((pixels[i] shr 16) and 255) / 255f)
                    for (i in 0 until plane) tensorData.put(plane + i, ((pixels[i] shr 8) and 255) / 255f)
                    for (i in 0 until plane) tensorData.put(plane * 2 + i, (pixels[i] and 255) / 255f)
                    tensorData.rewind()
                    OnnxTensor.createTensor(env, tensorData, longArrayOf(1, 3, h.toLong(), w.toLong())).use { tensor ->
                        session.run(mapOf(inputName to tensor)).use { result ->
                            val outTensor = result[0].value as OnnxTensor
                            val out = outTensor.floatBuffer
                            val outW = w * scale
                            val outPlane = outW * h * scale
                            val cropX = (x0 - px0) * scale
                            val cropY = (y0 - py0) * scale
                            val cropW = (x1 - x0) * scale
                            val cropH = (y1 - y0) * scale
                            val cropped = IntArray(cropW * cropH)
                            for (row in 0 until cropH) {
                                val srcRow = (cropY + row) * outW + cropX
                                for (col in 0 until cropW) {
                                    val offset = srcRow + col
                                    val red = (out.get(offset).coerceIn(0f, 1f) * 255f).roundToInt()
                                    val green = (out.get(outPlane + offset).coerceIn(0f, 1f) * 255f).roundToInt()
                                    val blue = (out.get(2 * outPlane + offset).coerceIn(0f, 1f) * 255f).roundToInt()
                                    cropped[row * cropW + col] = android.graphics.Color.rgb(red, green, blue)
                                }
                            }
                            output.setPixels(cropped, 0, cropW, x0 * scale, y0 * scale, cropW, cropH)
                        }
                    }
                    done++
                    val percent = done * 100 / total
                    runOnUiThread { progress.progress = percent }
                }
            }
            return output
        }
    }

    private fun decodeForAi(uri: Uri): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: error("Unable to read selected photo")
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unsupported image" }
        var sample = 1
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_INPUT_EDGE * 2) sample *= 2
        val decoded = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: error("Unable to decode photo")
        val edge = max(decoded.width, decoded.height)
        return if (edge > MAX_INPUT_EDGE) {
            val ratio = MAX_INPUT_EDGE.toFloat() / edge
            Bitmap.createScaledBitmap(decoded, (decoded.width * ratio).roundToInt(), (decoded.height * ratio).roundToInt(), true)
                .also { if (it !== decoded) decoded.recycle() }
        } else decoded
    }

    private fun saveResult() {
        val bitmap = enhancedBitmap ?: return
        saveButton.isEnabled = false
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val name = "Gallery_AI_${System.currentTimeMillis()}.jpg"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Gallery AI")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: error("Could not create output photo")
                        contentResolver.openOutputStream(uri)?.use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)) { "Could not encode photo" }
                        } ?: error("Could not open output photo")
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        uri
                    } else {
                        @Suppress("DEPRECATION")
                        val uriString = MediaStore.Images.Media.insertImage(contentResolver, bitmap, name, "AI enhanced by Fossify Gallery")
                        Uri.parse(uriString ?: error("Could not save photo"))
                    }
                }
            }
            if (saved.isSuccess) {
                status.text = "Saved to Pictures/Gallery AI"
                saveButton.isEnabled = true
            } else {
                status.text = "Save failed: ${saved.exceptionOrNull()?.message}"
                saveButton.isEnabled = true
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val MODEL_NAME = "realesr-general-x4v3.onnx"
        private const val MODEL_BYTES = 4_866_422L
        private const val MODEL_SHA256 = "0e121299bf9b23a764d3f9e2120d0d0727d5ac5032e03a46cb78d28bcc7c6872"
        private const val MODEL_URL = "https://huggingface.co/openpixels-app/browser-models/resolve/main/realesr_general_x4v3.onnx"
        private const val MAX_INPUT_EDGE = 1024
    }
}
