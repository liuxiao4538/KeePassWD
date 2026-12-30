package com.kunzisoft.keepass.settings

import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.activities.MainCredentialActivity
import com.kunzisoft.keepass.webdav.WebDavConfig
import com.kunzisoft.keepass.webdav.WebDavConfigStore
import com.kunzisoft.keepass.webdav.WebDavSyncManager
import com.kunzisoft.keepass.webdav.buildWebDavUri
import java.util.concurrent.Executors

class WebDavSettingsActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var pathInput: EditText
    private lateinit var allowHttpCheck: CheckBox
    private lateinit var allowSelfSignedCheck: CheckBox
    private lateinit var statusText: TextView
    private val executor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webdav_settings)

        urlInput = findViewById(R.id.webdav_url_input)
        usernameInput = findViewById(R.id.webdav_username_input)
        passwordInput = findViewById(R.id.webdav_password_input)
        pathInput = findViewById(R.id.webdav_path_input)
        allowHttpCheck = findViewById(R.id.webdav_allow_http)
        allowSelfSignedCheck = findViewById(R.id.webdav_allow_self_signed)
        statusText = findViewById(R.id.webdav_status_text)

        val saved = WebDavConfigStore.load(this)
        urlInput.setText(saved.baseUrl)
        usernameInput.setText(saved.username)
        passwordInput.setText(saved.password)
        pathInput.setText(saved.defaultPath)
        allowHttpCheck.isChecked = saved.allowHttp
        allowSelfSignedCheck.isChecked = saved.allowSelfSignedTls

        findViewById<Button>(R.id.webdav_test_button).setOnClickListener { testConnection() }
        findViewById<Button>(R.id.webdav_save_button).setOnClickListener {
            saveConfig()
            Toast.makeText(this, R.string.webdav_saved, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.webdav_open_button).setOnClickListener { saveAndOpen() }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun buildConfig(): WebDavConfig = WebDavConfig(
        baseUrl = urlInput.text.toString().trim(),
        username = usernameInput.text.toString().trim(),
        password = passwordInput.text.toString(),
        defaultPath = pathInput.text.toString().trim().ifEmpty { "Passwords.kdbx" },
        allowHttp = allowHttpCheck.isChecked,
        allowSelfSignedTls = allowSelfSignedCheck.isChecked
    )

    private fun saveConfig(): WebDavConfig {
        val config = buildConfig()
        if (config.baseUrl.isEmpty()) {
            statusText.text = getString(R.string.webdav_need_config)
            throw IllegalArgumentException("WebDAV URL is empty")
        }
        WebDavConfigStore.save(this, config)
        return config
    }

    private fun testConnection() {
        val config = try {
            saveConfig()
        } catch (_: IllegalArgumentException) {
            return
        }
        statusText.text = getString(R.string.webdav_testing)
        executor.execute {
            val result = runCatching {
                WebDavSyncManager.testConnection(config, config.defaultPath)
            }
            runOnUiThread {
                statusText.text = result.getOrElse { e ->
                    "${e.javaClass.simpleName}: ${e.message}"
                }
            }
        }
    }

    private fun saveAndOpen() {
        val config = try {
            saveConfig()
        } catch (_: IllegalArgumentException) {
            return
        }
        val uri = buildWebDavUri(config.id, config.defaultPath)
        MainCredentialActivity.launch(
            activity = this,
            databaseFile = uri,
            keyFile = null,
            hardwareKey = null
        )
        finish()
    }
}
