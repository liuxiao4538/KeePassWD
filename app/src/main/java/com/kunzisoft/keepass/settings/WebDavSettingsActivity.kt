package com.kunzisoft.keepass.settings

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.webdav.WebDavConfig
import com.kunzisoft.keepass.webdav.WebDavConfigStore
import com.kunzisoft.keepass.webdav.WebDavLogger
import com.kunzisoft.keepass.webdav.WebDavSyncManager
import com.kunzisoft.keepass.webdav.webDavRemotePath
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Three independent actions, none of which silently returns to the home screen:
 * - Test connection: verify server/credentials, always stay here
 * - Save settings: persist and show success/failure, always stay here
 * - Save and browse: persist, then open the WebDAV file browser
 */
class WebDavSettingsActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var pathInput: EditText
    private lateinit var allowHttpCheck: CheckBox
    private lateinit var allowSelfSignedCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var syncStatusText: TextView
    private val executor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webdav_settings)
        applyWebDavSystemBarsInsets(this)

        urlInput = findViewById(R.id.webdav_url_input)
        usernameInput = findViewById(R.id.webdav_username_input)
        passwordInput = findViewById(R.id.webdav_password_input)
        pathInput = findViewById(R.id.webdav_path_input)
        allowHttpCheck = findViewById(R.id.webdav_allow_http)
        allowSelfSignedCheck = findViewById(R.id.webdav_allow_self_signed)
        statusText = findViewById(R.id.webdav_status_text)
        syncStatusText = findViewById(R.id.webdav_sync_status_text)

        val saved = runCatching { WebDavConfigStore.load(this) }.getOrElse {
            statusText.text = "${getString(R.string.webdav_save_failed)}: ${it.message}"
            WebDavConfig()
        }
        urlInput.setText(saved.baseUrl)
        usernameInput.setText(saved.username)
        passwordInput.setText(saved.password)
        pathInput.setText(saved.defaultPath)
        allowHttpCheck.isChecked = saved.allowHttp
        allowSelfSignedCheck.isChecked = saved.allowSelfSignedTls

        findViewById<Button>(R.id.webdav_test_button).setOnClickListener { testConnection() }
        findViewById<Button>(R.id.webdav_save_button).setOnClickListener { saveSettings() }
        findViewById<Button>(R.id.webdav_open_button).setOnClickListener { saveAndBrowse() }

        val devCheck = findViewById<CheckBox>(R.id.webdav_dev_mode)
        devCheck.isChecked = WebDavConfigStore.loadDevMode(this)
        WebDavLogger.setEnabled(this, devCheck.isChecked)
        devCheck.setOnCheckedChangeListener { _, on ->
            WebDavConfigStore.saveDevMode(this, on)
            WebDavLogger.setEnabled(this, on)
        }
        findViewById<Button>(R.id.webdav_view_log).setOnClickListener { showLog() }
        findViewById<Button>(R.id.webdav_sync_now_button).setOnClickListener { syncNow() }
        refreshSyncStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshSyncStatus()
    }

    private fun refreshSyncStatus() {
        syncStatusText.text = formatWebDavSyncStatus(this)
    }

    private fun syncNow() {
        syncStatusText.text = getString(R.string.webdav_syncing)
        executor.execute {
            val result = runCatching { WebDavSyncManager.syncAllKnown().get() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshSyncStatus()
                Toast.makeText(
                    this,
                    result.fold(
                        onSuccess = { getString(R.string.webdav_sync_done) },
                        onFailure = { "${getString(R.string.webdav_sync_status_error)}: ${it.message}" }
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showLog() {
        val text = WebDavLogger.read(this).ifEmpty { getString(R.string.webdav_log_empty) }
        val logView = TextView(this).apply {
            setText(text)
            setTextIsSelectable(true)
            textSize = 12f
            setPadding(24, 16, 24, 16)
        }
        val scroll = ScrollView(this).apply { addView(logView) }
        AlertDialog.Builder(this)
            .setTitle(R.string.webdav_view_log)
            .setView(scroll)
            .setPositiveButton(R.string.webdav_log_share) { _, _ ->
                startActivity(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                })
            }
            .setNeutralButton(R.string.webdav_log_clear) { _, _ ->
                WebDavLogger.clear(this)
                Toast.makeText(this, R.string.webdav_log_clear, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun buildConfig(): WebDavConfig = WebDavConfig(
        baseUrl = urlInput.text.toString().trim(),
        username = usernameInput.text.toString().trim(),
        password = passwordInput.text.toString(),
        defaultPath = pathInput.text.toString().trim(),
        allowHttp = allowHttpCheck.isChecked,
        allowSelfSignedTls = allowSelfSignedCheck.isChecked
    )

    /** Never throws: reports errors inline so no button can crash back to home. */
    private fun saveConfig(): WebDavConfig? {
        val config = buildConfig()
        if (config.baseUrl.isEmpty()) {
            statusText.text = getString(R.string.webdav_need_config)
            return null
        }
        val result = runCatching { WebDavConfigStore.save(this, config) }
        result.onFailure { e ->
            statusText.text = "${getString(R.string.webdav_save_failed)}: ${e.message}"
        }
        return if (result.isSuccess) config else null
    }

    private fun startingFolder(defaultPath: String): String {
        val trimmed = defaultPath.trim().trimStart('/')
        return when {
            trimmed.isEmpty() || trimmed.endsWith('/') -> trimmed.trimEnd('/')
            else -> trimmed.substringBeforeLast('/')
        }
    }

    private fun saveSettings() {
        val config = saveConfig() ?: return
        statusText.text = getString(R.string.webdav_saved)
        Toast.makeText(this, R.string.webdav_saved, Toast.LENGTH_SHORT).show()
    }

    private fun testConnection() {
        val config = saveConfig() ?: return
        statusText.text = getString(R.string.webdav_testing)
        val folder = startingFolder(config.defaultPath)
        executor.execute {
            val result = runCatching { WebDavSyncManager.testConnection(config, folder) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                statusText.text = result.fold(
                    onSuccess = { "${getString(R.string.webdav_test_success)}: $it" },
                    onFailure = { "${getString(R.string.webdav_test_failed)}: ${it.message}" }
                )
            }
        }
    }

    private fun saveAndBrowse() {
        val config = saveConfig() ?: return
        try {
            // Keep this activity on the back stack so returning from the browser
            // lands on settings, never unexpectedly on the home screen.
            WebDavFileBrowserActivity.launch(this, startingFolder(config.defaultPath))
        } catch (e: Exception) {
            statusText.text = "${getString(R.string.webdav_browser_error)}: ${e.message}"
        }
    }
}

/**
 * targetSdk 36 enforces edge-to-edge. WebDAV screens have no Toolbar, so reserve
 * status bar / navigation bar / cutout insets explicitly; otherwise the title
 * collides with the system status bar.
 */
internal fun applyWebDavSystemBarsInsets(activity: AppCompatActivity) {
    val content = activity.findViewById<View>(android.R.id.content) ?: return
    WindowCompat.setDecorFitsSystemWindows(activity.window, false)
    val baseLeft = content.paddingLeft
    val baseTop = content.paddingTop
    val baseRight = content.paddingRight
    val baseBottom = content.paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.statusBars()
                or WindowInsetsCompat.Type.navigationBars()
                or WindowInsetsCompat.Type.displayCutout()
        )
        view.setPadding(
            baseLeft + bars.left,
            baseTop + bars.top,
            baseRight + bars.right,
            baseBottom + bars.bottom
        )
        insets
    }
}

/** Human-readable sync status for every local WebDAV mirror. */
internal fun formatWebDavSyncStatus(context: Context): String {
    val uris = WebDavSyncManager.getKnownUris()
    if (uris.isEmpty()) return context.getString(R.string.webdav_sync_no_databases)
    val timeFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    return buildString {
        uris.forEachIndexed { index, uri ->
            if (index > 0) appendLine()
            val name = uri.webDavRemotePath().substringAfterLast('/').ifEmpty { "vault.kdbx" }
            val state = runCatching { WebDavSyncManager.getSyncState(uri) }.getOrNull()
            val statusLabel = when (state?.status) {
                WebDavSyncManager.SyncStatus.SYNCED -> R.string.webdav_sync_status_synced
                WebDavSyncManager.SyncStatus.PENDING_UPLOAD -> R.string.webdav_sync_status_pending
                WebDavSyncManager.SyncStatus.REMOTE_UPDATE -> R.string.webdav_sync_status_remote_update
                WebDavSyncManager.SyncStatus.CONFLICT -> R.string.webdav_sync_status_conflict
                WebDavSyncManager.SyncStatus.ERROR -> R.string.webdav_sync_status_error
                null -> R.string.webdav_sync_never
            }
            append("$name · ${context.getString(statusLabel)}")
            val syncedAt = state?.lastSyncAt ?: 0L
            if (syncedAt > 0L) append(" · ${timeFormat.format(Date(syncedAt))}")
            state?.lastError?.let { append(" · $it") }
        }
    }
}
