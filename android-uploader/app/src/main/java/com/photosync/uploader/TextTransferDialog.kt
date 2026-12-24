package com.photosync.uploader

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class TextTransferButton(context: Context, attrs: android.util.AttributeSet? = null) : androidx.appcompat.widget.AppCompatButton(context, attrs) {
    init { setOnClickListener { TextTransferDialog.show(context) } }
}

object TextTransferDialog {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .writeTimeout(2, TimeUnit.MINUTES)
        .build()

    fun show(context: Context) {
        val input = EditText(context).apply {
            hint = "Type a message to send directly (no .txt file)…"
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8795A8.toInt())
            gravity = Gravity.TOP or Gravity.START
            minLines = 1
            maxLines = 12
            isVerticalScrollBarEnabled = true
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    post {
                        val lp = layoutParams ?: return@post
                        val desired = (lineHeight * lineCount.coerceIn(1, 12)) + paddingTop + paddingBottom
                        lp.height = desired.coerceAtMost(dp(context, 260))
                        layoutParams = lp
                        requestLayout()
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            setPadding(24, 20, 24, 20)
            setBackgroundColor(0xFF172235.toInt())
        }
        val paste = Button(context).apply {
            text = "Paste text from clipboard"
            isAllCaps = false
        }
        val pasteImage = Button(context).apply {
            text = "Paste image from clipboard"
            isAllCaps = false
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 8, 20, 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(paste, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 })
            addView(pasteImage, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6 })
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("Text / Clipboard Chat")
            .setView(box)
            .setPositiveButton("Send", null)
            .setNeutralButton("Messages", null)
            .setNegativeButton("Close", null)
            .create()

        paste.setOnClickListener {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = clipboard?.primaryClip
            val pasted = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(context).toString() else ""
            if (pasted.isBlank()) ToastCompat.show(context, "Clipboard has no text") else input.append(pasted)
        }
        pasteImage.setOnClickListener {
            pasteImageFromClipboard(context, dialog)
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isBlank()) {
                    input.error = "Enter a message"
                    return@setOnClickListener
                }
                send(context, text, dialog)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                showMessages(context)
            }
            input.requestFocus()
        }
        dialog.show()
    }

    private fun resolveTarget(context: Context): Triple<String, Boolean, android.content.SharedPreferences> {
        val prefs = context.getSharedPreferences("photosync", Context.MODE_PRIVATE)
        val app = context.applicationContext as? PhotoSyncApplication
        val local = app?.localServer?.isRunning() == true
        val saved = prefs.getString("server_url", "")?.trim()?.removeSuffix("/") ?: ""
        val backend = prefs.getString("backend_server_url", "")?.trim()?.removeSuffix("/") ?: ""
        val target = if (local) app?.localServer?.url()?.trim()?.removeSuffix("/") ?: "" else backend.ifBlank { saved }
        return Triple(target, local, prefs)
    }

    private fun pasteImageFromClipboard(context: Context, dialog: AlertDialog?) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = clipboard?.primaryClip
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val uri = item?.uri
        if (uri == null) {
            ToastCompat.show(context, "Clipboard has no image")
            return
        }
        Thread {
            var temp: File? = null
            try {
                val mime = context.contentResolver.getType(uri) ?: "image/png"
                if (!mime.startsWith("image/")) error("Clipboard item is not an image")
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "png"
                temp = File(context.cacheDir, "photosync_clipboard_${System.currentTimeMillis()}.$ext")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    temp!!.outputStream().use { output -> input.copyTo(output, 1024 * 1024) }
                } ?: error("Unable to read clipboard image")
                if (!temp!!.isFile || temp!!.length() <= 0L) error("Clipboard image is empty")
                sendImage(context, temp!!, mime, dialog)
            } catch (e: Exception) {
                postIfActivityAlive(context) {
                    ToastCompat.show(context, "Image paste failed: ${e.message ?: "unknown error"}")
                }
                temp?.delete()
            }
        }.start()
    }

    private fun sendImage(context: Context, file: File, mime: String, dialog: AlertDialog?) {
        val (target, local, prefs) = resolveTarget(context)
        if (target.isBlank()) {
            file.delete()
            postIfActivityAlive(context) {
                ToastCompat.show(context, "Connect to a PhotoSync server first")
            }
            return
        }
        Thread {
            try {
                val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "png"
                val name = "clipboard_image_${System.currentTimeMillis()}.$extension"
                val body = file.asRequestBody(mime.toMediaType())
                val uploadUrl = if (local) {
                    "$target/upload?source=app&filename=${android.net.Uri.encode(name)}"
                } else {
                    "$target/upload-stream?source=app&filename=${android.net.Uri.encode(name)}&device_id=${android.net.Uri.encode(DeviceIdentity(context).id)}"
                }
                client.newCall(
                    buildAuthenticatedRequest(context, uploadUrl, local, prefs)
                        .header("Content-Type", mime)
                        .post(body)
                        .build()
                ).execute().use {
                    if (!it.isSuccessful) error("HTTP ${it.code}")
                }
                postIfActivityAlive(context) {
                    ToastCompat.show(context, "Image pasted and sent ✓")
                    if (dialog?.isShowing == true) dialog.dismiss()
                }
            } catch (e: Exception) {
                postIfActivityAlive(context) {
                    ToastCompat.show(context, "Image send failed: ${e.message ?: "unknown error"}")
                }
            } finally {
                file.delete()
            }
        }.start()
    }

    private fun send(context: Context, text: String, dialog: AlertDialog) {
        val (target, local, prefs) = resolveTarget(context)
        if (target.isBlank()) {
            ToastCompat.show(context, "Connect to a PhotoSync server first")
            return
        }

        Thread {
            try {
                val payload = JSONObject().apply {
                    put("text", text)
                    put("sender", "phone")
                    put("device_id", DeviceIdentity(context).id)
                }.toString()
                val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
                client.newCall(
                    buildAuthenticatedRequest(context, "$target/api/messages", local, prefs)
                        .post(body)
                        .build()
                ).execute().use {
                    if (!it.isSuccessful) error("HTTP ${it.code}")
                }
                postIfActivityAlive(context) {
                    ToastCompat.show(context, "Message sent ✓")
                    if (dialog.isShowing) dialog.dismiss()
                }
            } catch (e: Exception) {
                postIfActivityAlive(context) {
                    ToastCompat.show(context, "Message send failed: ${e.message}")
                }
            }
        }.start()
    }

    fun showMessages(context: Context) {
        val (target, local, prefs) = resolveTarget(context)
        if (target.isBlank()) {
            ToastCompat.show(context, "Connect to a server first")
            return
        }
        Thread {
            try {
                val req = buildAuthenticatedRequest(context, "$target/api/messages", local, prefs).get().build()
                client.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val raw = response.body?.string().orEmpty()
                    val array = try {
                        JSONArray(if (raw.isBlank()) "[]" else raw)
                    } catch (_: Exception) {
                        error("Invalid response from server")
                    }
                    postIfActivityAlive(context) { renderMessages(context, array, target, local, prefs) }
                }
            } catch (e: Exception) {
                postIfActivityAlive(context) { ToastCompat.show(context, "Unable to load messages: ${e.message}") }
            }
        }.start()
    }

    private fun renderMessages(
        context: Context,
        messages: JSONArray,
        target: String,
        local: Boolean,
        prefs: android.content.SharedPreferences
    ) {
        val scroll = ScrollView(context)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
        }
        if (messages.length() == 0) {
            box.addView(TextView(context).apply {
                text = "No messages yet."
                setPadding(dp(context, 8), dp(context, 20), dp(context, 8), dp(context, 20))
            })
        } else {
            for (i in 0 until messages.length()) {
                val msg = messages.optJSONObject(i) ?: continue
                val text = msg.optString("text", "")
                val sender = if (msg.optString("sender") == "phone") "Phone" else "PC / Web"
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(if (sender == "Phone") 0xFF142A2E.toInt() else 0xFF18243D.toInt())
                    setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(context, 8) }
                }
                val head = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                head.addView(TextView(context).apply {
                    this.text = sender
                    textSize = 11f
                    setTextColor(0xFF9AC2FF.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                head.addView(Button(context).apply {
                    this.text = "Copy"
                    isAllCaps = false
                    textSize = 11f
                    setOnClickListener {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("PhotoSync message", text))
                        ToastCompat.show(context, "Copied ✓")
                    }
                })
                card.addView(head)
                card.addView(TextView(context).apply {
                    this.text = text
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setTextIsSelectable(true)
                    setPadding(0, dp(context, 4), 0, 0)
                })
                box.addView(card)
            }
        }
        scroll.addView(box)
        AlertDialog.Builder(context)
            .setTitle("Messages (${messages.length()})")
            .setView(scroll)
            .setNeutralButton("Clear") { _, _ ->
                Thread {
                    try {
                        client.newCall(
                            buildAuthenticatedRequest(context, "$target/api/messages", local, prefs)
                                .delete()
                                .build()
                        ).execute().use {}
                        postIfActivityAlive(context) { ToastCompat.show(context, "Messages cleared") }
                    } catch (e: Exception) {
                        postIfActivityAlive(context) { ToastCompat.show(context, "Clear failed: ${e.message}") }
                    }
                }.start()
            }
            .setPositiveButton("Close", null)
            .show()
    }
}

private fun buildAuthenticatedRequest(
    context: Context,
    url: String,
    local: Boolean,
    prefs: android.content.SharedPreferences
): Request.Builder {
    val builder = Request.Builder().url(url)
    if (local) {
        val token = (context.applicationContext as? PhotoSyncApplication)?.localServer?.localAppToken().orEmpty()
        if (token.isNotBlank()) builder.header("X-PhotoSync-Local-Token", token)
    } else {
        builder.header("X-PhotoSync-Device-ID", DeviceIdentity(context).id)
            .header("X-PhotoSync-Server-PIN", prefs.getString("server_pin", "").orEmpty())
    }
    return builder
}

private fun postIfActivityAlive(context: Context, action: () -> Unit) {
    val activity = context as? Activity ?: return
    activity.runOnUiThread {
        if (!activity.isFinishing && !activity.isDestroyed) action()
    }
}

private object ToastCompat {
    fun show(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}

private fun dp(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()
