package com.photosync.uploader

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

class FileViewerActivity : AppCompatActivity() {
    private val client = OkHttpClient()
    private val prefs by lazy { getSharedPreferences("photosync", MODE_PRIVATE) }
    private var pdfRenderer: PdfRenderer? = null
    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfFile: File? = null
    private var currentPdfBitmap: Bitmap? = null
    private var mediaPlayer: MediaPlayer? = null
    private var pdfPage = 0
    private var isLocal = false
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra("name") ?: "File"
        val url = intent.getStringExtra("url") ?: return finish()
        val mime = intent.getStringExtra("mime") ?: "application/octet-stream"
        isLocal = intent.getBooleanExtra("local", false)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B1220.toInt())
            setPadding(16, 16, 16, 16)
        }
        val title = TextView(this).apply {
            text = name
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, 12)
        }
        content.addView(title)
        setContentView(content)
        when {
            mime == "application/pdf" || name.lowercase().endsWith(".pdf") -> showPdf(url, name)
            mime.startsWith("video/") || name.lowercase().matches(Regex(".*\\.(mp4|mkv|webm|3gp|mov|avi)$")) -> showVideo(url)
            mime.startsWith("audio/") || name.lowercase().matches(Regex(".*\\.(mp3|wav|m4a|aac|ogg|flac)$")) -> showAudio(url)
            else -> finish()
        }
    }

    private fun authHeaders(): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        if (isLocal) {
            val token = (application as? PhotoSyncApplication)?.localServer?.localAppToken().orEmpty()
            if (token.isNotBlank()) headers["X-PhotoSync-Local-Token"] = token
        } else {
            headers["X-PhotoSync-Device-ID"] = DeviceIdentity(this).id
            val pin = prefs.getString("server_pin", "")?.trim().orEmpty()
            if (pin.isNotBlank()) headers["X-PhotoSync-Server-PIN"] = pin
        }
        return headers
    }

    private fun showVideo(url: String) {
        val video = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            setMediaController(MediaController(this@FileViewerActivity))
            setVideoURI(Uri.parse(url), authHeaders())
            setOnPreparedListener { start() }
            setOnErrorListener { _, _, _ ->
                Toast.makeText(this@FileViewerActivity, "Unable to play video", Toast.LENGTH_LONG).show()
                true
            }
        }
        content.addView(video)
    }

    private fun showAudio(url: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val label = TextView(this).apply {
            text = "Audio"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        val button = Button(this).apply { text = "Loading…"; isEnabled = false }
        val player = MediaPlayer()
        mediaPlayer = player
        try {
            player.setDataSource(this, Uri.parse(url), authHeaders())
            player.setOnPreparedListener {
                if (!isFinishing && !isDestroyed) {
                    button.isEnabled = true
                    button.text = "Play"
                }
            }
            player.setOnCompletionListener { button.text = "Play" }
            player.setOnErrorListener { _, _, _ ->
                button.isEnabled = false
                button.text = "Unable to play"
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            button.text = "Unable to play"
        }
        button.setOnClickListener {
            try {
                if (player.isPlaying) {
                    player.pause()
                    button.text = "Play"
                } else {
                    player.start()
                    button.text = "Pause"
                }
            } catch (_: Exception) {
                button.text = "Unable to play"
            }
        }
        box.addView(label)
        box.addView(button)
        content.addView(box)
    }

    private fun showPdf(url: String, name: String) {
        val safeName = File(name).name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "document.pdf" }
        Thread {
            try {
                val builder = Request.Builder().url(url)
                authHeaders().forEach { (k, v) -> builder.header(k, v) }
                client.newCall(builder.build()).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val file = File(cacheDir, "viewer_${System.currentTimeMillis()}_$safeName")
                    FileOutputStream(file).use { out ->
                        response.body?.byteStream()?.copyTo(out) ?: error("Empty PDF")
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) {
                            file.delete()
                            return@runOnUiThread
                        }
                        openPdf(file)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Unable to open PDF: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }

    private fun openPdf(file: File) {
        pdfFile = file
        try {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            pdfPfd = pfd
            pdfRenderer = PdfRenderer(pfd)
        } catch (e: Exception) {
            try { pdfPfd?.close() } catch (_: Exception) {}
            pdfPfd = null
            Toast.makeText(this, "Unable to render PDF: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        controls.addView(Button(this).apply { text = "‹"; setOnClickListener { renderPdfPage(pdfPage - 1) } })
        controls.addView(Button(this).apply { text = "›"; setOnClickListener { renderPdfPage(pdfPage + 1) } })
        content.addView(controls, 1)
        renderPdfPage(0)
    }

    private fun renderPdfPage(index: Int) {
        val renderer = pdfRenderer ?: return
        if (index !in 0 until renderer.pageCount) return
        pdfPage = index
        val page = renderer.openPage(index)
        val maxDim = 2048f
        val scale = minOf(2f, maxDim / maxOf(page.width, page.height).coerceAtLeast(1))
        val targetW = (page.width * scale).toInt().coerceAtLeast(1)
        val targetH = (page.height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFFFFFFFF.toInt())
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        page.close()
        val image = content.findViewWithTag<ImageView>("pdf") ?: ImageView(this).also {
            it.tag = "pdf"
            it.adjustViewBounds = true
            it.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            content.addView(it)
        }
        val previous = currentPdfBitmap
        currentPdfBitmap = bitmap
        image.setImageBitmap(bitmap)
        if (previous != null && previous != bitmap && !previous.isRecycled) previous.recycle()
    }

    override fun onDestroy() {
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        try { pdfRenderer?.close() } catch (_: Exception) {}
        pdfRenderer = null
        try { pdfPfd?.close() } catch (_: Exception) {}
        pdfPfd = null
        try { currentPdfBitmap?.recycle() } catch (_: Exception) {}
        currentPdfBitmap = null
        pdfFile?.delete()
        pdfFile = null
        super.onDestroy()
    }
}