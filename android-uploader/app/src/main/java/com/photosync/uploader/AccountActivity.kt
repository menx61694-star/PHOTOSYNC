package com.photosync.uploader

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class AccountActivity : AppCompatActivity() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val prefs by lazy { getSharedPreferences("photosync", MODE_PRIVATE) }
    private lateinit var root: LinearLayout
    private lateinit var title: TextView
    private lateinit var loggedInCard: LinearLayout
    private lateinit var loggedInInfo: TextView
    private lateinit var logoutButton: Button
    private lateinit var name: EditText
    private lateinit var mobile: EditText
    private lateinit var username: EditText
    private lateinit var email: EditText
    private lateinit var password: EditText
    private lateinit var action: Button
    private lateinit var modeToggle: Button
    private var signup = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(8, 18, 34))
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
            setBackgroundColor(Color.rgb(8, 18, 34))
        }
        scroll.addView(root)
        setContentView(scroll)

        title = TextView(this).apply {
            text = "Create PhotoSync account"
            textSize = 26f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(20))
        }
        root.addView(title)

        loggedInCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = getDrawable(R.drawable.bg_card)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) }
        }
        loggedInInfo = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        }
        logoutButton = secondaryButton("Log out")
        logoutButton.setOnClickListener { logout() }
        loggedInCard.addView(loggedInInfo)
        loggedInCard.addView(logoutButton)
        root.addView(loggedInCard)

        name = field("Full name")
        mobile = field("Mobile number")
        username = field("Username (mandatory)")
        email = field("Email")
        password = field("Password (minimum 8 characters)")
        password.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD

        root.addView(name)
        root.addView(mobile)
        root.addView(username)
        root.addView(email)
        root.addView(password)

        action = primaryButton("Create Account")
        action.setOnClickListener { submit() }
        root.addView(action)

        modeToggle = secondaryButton("Already have an account? Log in")
        modeToggle.setOnClickListener { signup = !signup; refreshMode() }
        root.addView(modeToggle)

        refreshMode()
    }

    private fun refreshMode() {
        val loggedIn = prefs.getBoolean("account_logged_in", false) &&
            !prefs.getString("account_session_token", "").isNullOrBlank()
        loggedInCard.visibility = if (loggedIn) View.VISIBLE else View.GONE
        if (loggedIn) {
            val accName = prefs.getString("account_name", "").orEmpty()
            val accUser = prefs.getString("account_username", "").orEmpty()
            val accEmail = prefs.getString("account_email", "").orEmpty()
            loggedInInfo.text = "Signed in as ${accName.ifBlank { accUser }}\n$accEmail"
        }

        title.text = if (signup) "Create PhotoSync account" else "Log in to PhotoSync"
        action.text = if (signup) "Create Account" else "Log In"
        name.visibility = if (signup) View.VISIBLE else View.GONE
        mobile.visibility = if (signup) View.VISIBLE else View.GONE
        username.visibility = if (signup) View.VISIBLE else View.GONE
        modeToggle.text = if (signup) "Already have an account? Log in" else "Need an account? Sign up"
    }

    private fun serverBase(): String =
        prefs.getString("backend_server_url", "")?.trim()?.removeSuffix("/")
            ?.ifBlank { prefs.getString("server_url", "")?.trim()?.removeSuffix("/") ?: "" }
            .orEmpty()

    private fun logout() {
        val server = serverBase()
        val token = prefs.getString("account_session_token", "").orEmpty()
        prefs.edit()
            .remove("account_name")
            .remove("account_username")
            .remove("account_email")
            .remove("account_session_token")
            .putBoolean("account_logged_in", false)
            .apply()
        if (server.isNotBlank() && token.isNotBlank()) {
            Thread {
                try {
                    val req = Request.Builder()
                        .url("$server/account/logout")
                        .header("X-PhotoSync-Account-Session", token)
                        .post(FormBody.Builder().build())
                        .build()
                    client.newCall(req).execute().use {}
                } catch (_: Exception) {}
            }.start()
        }
        Toast.makeText(this, "Logged out", Toast.LENGTH_SHORT).show()
        refreshMode()
    }

    private fun submit() {
        val server = serverBase()
        if (server.isBlank()) {
            Toast.makeText(this, "Connect to a PhotoSync PC server first (Embedded Server has no accounts)", Toast.LENGTH_LONG).show()
            return
        }
        val emailText = email.text.toString().trim()
        val pass = password.text.toString()
        if (emailText.isBlank() || pass.length < 8) {
            Toast.makeText(this, "Enter email and an 8+ character password", Toast.LENGTH_SHORT).show()
            return
        }
        if (signup && (name.text.toString().trim().isBlank() || mobile.text.toString().trim().isBlank() || username.text.toString().trim().isBlank())) {
            Toast.makeText(this, "Name, mobile and username are mandatory", Toast.LENGTH_SHORT).show()
            return
        }

        action.isEnabled = false
        Thread {
            try {
                val form = FormBody.Builder().add("email", emailText).add("password", pass)
                if (signup) {
                    form.add("name", name.text.toString().trim())
                        .add("mobile", mobile.text.toString().trim())
                        .add("username", username.text.toString().trim())
                }
                val endpoint = if (signup) "/account/signup" else "/account/login"
                client.newCall(Request.Builder().url(server + endpoint).post(form.build()).build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val json = try {
                        JSONObject(body)
                    } catch (_: Exception) {
                        null
                    }
                    if (!response.isSuccessful) {
                        val detail = json?.optString("detail")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"
                        throw IllegalStateException(detail)
                    }
                    val account = json?.optJSONObject("account")
                    val token = json?.optString("account_session_token", "").orEmpty()
                    if (signup && token.isBlank()) {
                        runOnUiThread {
                            action.isEnabled = true
                            Toast.makeText(this, "Account created ✓ Please log in", Toast.LENGTH_SHORT).show()
                            signup = false
                            refreshMode()
                        }
                    } else {
                        prefs.edit()
                            .putString("account_name", account?.optString("name", "") ?: "")
                            .putString("account_username", account?.optString("username", "") ?: "")
                            .putString("account_email", account?.optString("email", emailText) ?: emailText)
                            .putString("account_session_token", token)
                            .putBoolean("account_logged_in", token.isNotBlank())
                            .apply()
                        runOnUiThread {
                            action.isEnabled = true
                            Toast.makeText(this, "Login successful ✓", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    action.isEnabled = true
                    Toast.makeText(this, "Account failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun field(hint: String): EditText = EditText(this).apply {
        this.hint = hint
        setTextColor(Color.WHITE)
        setHintTextColor(Color.rgb(145, 158, 177))
        setSingleLine(true)
        background = getDrawable(R.drawable.bg_input)
        setPadding(dp(14), 0, dp(14), 0)
        layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(12) }
    }

    private fun primaryButton(label: String): Button = Button(this).apply {
        text = label
        textSize = 16f
        isAllCaps = false
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = getDrawable(R.drawable.bg_send_button)
        setPadding(dp(12), 0, dp(12), 0)
        layoutParams = LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(4); bottomMargin = dp(10) }
    }

    private fun secondaryButton(label: String): Button = Button(this).apply {
        text = label
        textSize = 15f
        isAllCaps = false
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = getDrawable(R.drawable.bg_outline_button)
        setPadding(dp(12), 0, dp(12), 0)
        layoutParams = LinearLayout.LayoutParams(-1, dp(52))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
