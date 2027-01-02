package com.kunzisoft.keepass.settings

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.activities.MainCredentialActivity
import com.kunzisoft.keepass.webdav.WebDavClient
import com.kunzisoft.keepass.webdav.WebDavConfig
import com.kunzisoft.keepass.webdav.WebDavConfigStore
import com.kunzisoft.keepass.webdav.WebDavSyncManager
import com.kunzisoft.keepass.webdav.buildWebDavUri
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Browses a WebDAV directory with PROPFIND and lets the user pick an actual .kdbx
 * file instead of assuming a hard-coded filename.
 */
class WebDavFileBrowserActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_PATH = "webdav_browser_path"
        private const val STATE_PATH = "webdav_browser_state_path"

        fun launch(activity: AppCompatActivity, startingFolder: String = "") {
            val intent = Intent(activity, WebDavFileBrowserActivity::class.java)
            intent.putExtra(EXTRA_PATH, startingFolder)
            activity.startActivity(intent)
        }
    }

    private lateinit var config: WebDavConfig
    private lateinit var pathView: TextView
    private lateinit var statusView: TextView
    private lateinit var syncStatusView: TextView
    private lateinit var parentButton: Button
    private lateinit var adapter: EntryAdapter
    private val executor = Executors.newSingleThreadExecutor()
    private var currentPath = ""
    private var loadGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webdav_browser)
        applyWebDavSystemBarsInsets(this)

        config = WebDavConfigStore.load(this)
        if (config.baseUrl.isEmpty()) {
            startActivity(Intent(this, WebDavSettingsActivity::class.java))
            finish()
            return
        }

        pathView = findViewById(R.id.webdav_browser_path)
        statusView = findViewById(R.id.webdav_browser_status)
        syncStatusView = findViewById(R.id.webdav_browser_sync_status)
        parentButton = findViewById(R.id.webdav_browser_parent)
        val list = findViewById<RecyclerView>(R.id.webdav_browser_list)
        list.layoutManager = LinearLayoutManager(this)
        adapter = EntryAdapter { entry -> onEntryClicked(entry) }
        list.adapter = adapter

        val initial = savedInstanceState?.getString(STATE_PATH)
            ?: intent.getStringExtra(EXTRA_PATH)
            ?: defaultStartingFolder(config.defaultPath)
        currentPath = initial.trim('/')

        parentButton.setOnClickListener {
            currentPath = currentPath.substringBeforeLast('/', "")
            load()
        }
        findViewById<Button>(R.id.webdav_browser_refresh).setOnClickListener { load() }
        findViewById<Button>(R.id.webdav_browser_sync).setOnClickListener { syncNow() }
        findViewById<Button>(R.id.webdav_browser_settings).setOnClickListener {
            startActivity(Intent(this, WebDavSettingsActivity::class.java))
        }

        refreshSyncStatus()
        load()
    }

    override fun onResume() {
        super.onResume()
        refreshSyncStatus()
    }

    private fun refreshSyncStatus() {
        syncStatusView.text = formatWebDavSyncStatus(this)
    }

    private fun syncNow() {
        syncStatusView.text = getString(R.string.webdav_syncing)
        executor.execute {
            val result = runCatching { WebDavSyncManager.syncAllKnown().get() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshSyncStatus()
                load()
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PATH, currentPath)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun defaultStartingFolder(defaultPath: String): String {
        val trimmed = defaultPath.trim().trimStart('/')
        return when {
            trimmed.isEmpty() || trimmed.endsWith('/') -> trimmed.trimEnd('/')
            else -> trimmed.substringBeforeLast('/')
        }
    }

    private fun load() {
        val generation = ++loadGeneration
        val path = currentPath
        pathView.text = if (path.isEmpty()) "/" else "/$path"
        parentButton.visibility = if (path.isEmpty()) View.GONE else View.VISIBLE
        statusView.text = getString(R.string.webdav_browser_loading)
        adapter.submit(emptyList())

        executor.execute {
            val result = runCatching { WebDavSyncManager.listDirectory(config, path) }
            runOnUiThread {
                if (generation != loadGeneration || isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { entries ->
                    adapter.submit(entries)
                    val databaseCount = entries.count { isDatabase(it) }
                    statusView.text = when {
                        entries.isEmpty() -> getString(R.string.webdav_browser_empty)
                        databaseCount == 0 -> getString(R.string.webdav_browser_no_database)
                        else -> getString(R.string.webdav_browser_select_hint)
                    }
                }.onFailure { error ->
                    statusView.text = "${getString(R.string.webdav_browser_error)}: ${error.message}"
                }
            }
        }
    }

    private fun isDatabase(entry: WebDavClient.Entry): Boolean =
        !entry.isDirectory && (entry.name.endsWith(".kdbx", true) || entry.name.endsWith(".kdb", true))

    private fun onEntryClicked(entry: WebDavClient.Entry) {
        if (entry.isDirectory) {
            currentPath = (currentPath + "/" + entry.name).trim('/')
            load()
            return
        }
        if (!isDatabase(entry)) {
            Toast.makeText(this, R.string.webdav_browser_select_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val remotePath = if (currentPath.isEmpty()) entry.name else "$currentPath/${entry.name}"
        try {
            val uri = buildWebDavUri(config.id, remotePath)
            // Warm the cache while the user enters the master password; PROPFIND
            // already gave us the current ETag so no request is needed when cached.
            Thread { WebDavSyncManager.prefetch(uri, entry.etag) }.start()
            MainCredentialActivity.launch(this, uri, null, null)
            finish()
        } catch (e: Exception) {
            statusView.text = "${getString(R.string.webdav_browser_error)}: ${e.message}"
        }
    }

    private class EntryAdapter(
        private val onClick: (WebDavClient.Entry) -> Unit
    ) : RecyclerView.Adapter<EntryAdapter.ViewHolder>() {

        private var entries: List<WebDavClient.Entry> = emptyList()

        fun submit(items: List<WebDavClient.Entry>) {
            entries = items
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_webdav_file, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val entry = entries[position]
            holder.name.text = entry.name + if (entry.isDirectory) "/" else ""
            holder.icon.setImageResource(
                when {
                    entry.isDirectory -> R.drawable.ic_folder_white_24dp
                    entry.name.endsWith(".kdbx", true) || entry.name.endsWith(".kdb", true) ->
                        R.drawable.ic_lock_database_white_32dp
                    else -> R.drawable.ic_file_download_white_24dp
                }
            )
            val meta = mutableListOf<String>()
            entry.size?.let { meta.add(formatSize(it)) }
            entry.lastModified?.let {
                meta.add(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
            }
            holder.meta.text = meta.joinToString(" · ")
            holder.itemView.setOnClickListener { onClick(entry) }
        }

        override fun getItemCount(): Int = entries.size

        private fun formatSize(size: Long): String = when {
            size < 1024 -> "$size B"
            size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
            else -> "%.1f MB".format(size / (1024.0 * 1024.0))
        }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.webdav_item_icon)
            val name: TextView = view.findViewById(R.id.webdav_item_name)
            val meta: TextView = view.findViewById(R.id.webdav_item_meta)
        }
    }
}
