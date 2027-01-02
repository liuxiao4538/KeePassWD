/*
 * Copyright 2019 Jeremy Jamet / Kunzisoft.
 *     
 * This file is part of KeePassDX.
 *
 *  KeePassDX is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  KeePassDX is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with KeePassDX.  If not, see <http://www.gnu.org/licenses/>.
 *
 */
package com.kunzisoft.keepass.database.action

import android.content.Context
import android.net.Uri
import com.kunzisoft.keepass.database.ContextualDatabase
import com.kunzisoft.keepass.database.MainCredential
import com.kunzisoft.keepass.database.element.MasterCredential
import com.kunzisoft.keepass.hardware.HardwareKey
import com.kunzisoft.keepass.tasks.ActionRunnable
import com.kunzisoft.keepass.tasks.ProgressTaskUpdater
import com.kunzisoft.keepass.utils.AppUtil.getLimits
import com.kunzisoft.keepass.utils.clear
import com.kunzisoft.keepass.utils.getUriOutputStream
import com.kunzisoft.keepass.webdav.WebDavSyncManager
import com.kunzisoft.keepass.webdav.withWebDavScheme
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

open class SaveDatabaseRunnable(
    protected var context: Context,
    protected var database: ContextualDatabase,
    private var save: Boolean,
    private var mainCredential: MainCredential?, // If null, uses composite Key
    protected var challengeResponseRetriever: (HardwareKey, ByteArray?) -> ByteArray,
    private var databaseCopyUri: Uri? = null,
    private var dataModified: Boolean = !save,
    protected var progressTaskUpdater: ProgressTaskUpdater? = null
) : ActionRunnable() {

    private var mMasterCredential: MasterCredential? = null
    var afterSaveDatabase: ((Result) -> Unit)? = null

    private var cachedHardwareResponse: ByteArray? = null
    protected val cachingRetriever: (HardwareKey, ByteArray?) -> ByteArray = { hardwareKey, seed ->
        cachedHardwareResponse ?: challengeResponseRetriever(hardwareKey, seed).also {
            cachedHardwareResponse = it
        }
    }

    override fun onStartRun() {}

    override fun onActionRun() {
        database.checkVersion()
        // Save database in all cases if it's a copy
        if ((databaseCopyUri != null || save) && result.isSuccess) {
            try {
                val contentResolver = context.contentResolver
                mMasterCredential = mainCredential?.toMasterCredential(contentResolver)
                val targetUri = databaseCopyUri ?: database.fileUri
                // Build temp database file to avoid file corruption if error
                val cacheFile = File.createTempFile("db_", ".tmp", context.cacheDir)
                if (targetUri != null && targetUri.withWebDavScheme() && databaseCopyUri == null) {
                    val localOutput = ByteArrayOutputStream()
                    database.saveData(
                        cacheFile = cacheFile,
                        databaseOutputStream = { localOutput },
                        masterCredential = mMasterCredential,
                        challengeResponseRetriever = cachingRetriever,
                        limits = context.getLimits()
                    )
                    // Floccus-style local mirror: commit the encrypted database locally
                    // immediately and return without waiting on the network. The serial
                    // sync loop converges with WebDAV (If-Match CAS + KDBX semantic
                    // merge on conflict) using an independent copy of the master
                    // credential that is wiped once the background task finishes.
                    val syncCredential = mMasterCredential?.let {
                        MasterCredential(it.password, it.keyFileData, it.hardwareKey)
                    }
                    var syncHardwareResponse = cachedHardwareResponse?.copyOf()
                    val syncRetriever: (HardwareKey, ByteArray?) -> ByteArray = { key, seed ->
                        syncHardwareResponse ?: challengeResponseRetriever(key, seed).also {
                            syncHardwareResponse = it
                        }
                    }
                    fun releaseSyncCredential() {
                        syncCredential?.clear()
                        syncHardwareResponse?.clear()
                        syncHardwareResponse = null
                    }
                    try {
                        WebDavSyncManager.commitLocalThenSync(
                            uri = targetUri,
                            bytes = localOutput.toByteArray(),
                            mergeRemote = { remoteBytes ->
                                database.mergeData(
                                    databaseToMergeStream = ByteArrayInputStream(remoteBytes),
                                    databaseToMergeMasterCredential = syncCredential,
                                    databaseToMergeChallengeResponseRetriever = syncRetriever,
                                    limits = context.getLimits(),
                                    progressTaskUpdater = progressTaskUpdater
                                )
                                val mergedOutput = ByteArrayOutputStream()
                                database.saveData(
                                    cacheFile = File.createTempFile("db_merge_", ".tmp", context.cacheDir),
                                    databaseOutputStream = { mergedOutput },
                                    masterCredential = null,
                                    challengeResponseRetriever = syncRetriever,
                                    limits = context.getLimits()
                                )
                                mergedOutput.toByteArray()
                            },
                            onComplete = { releaseSyncCredential() }
                        )
                    } catch (e: Exception) {
                        releaseSyncCredential()
                        throw e
                    }
                } else {
                    database.saveData(
                        cacheFile = cacheFile,
                        databaseOutputStream = {
                            contentResolver.getUriOutputStream(targetUri)
                        },
                        masterCredential = mMasterCredential,
                        challengeResponseRetriever = cachingRetriever,
                        limits = context.getLimits()
                    )
                }
                // Indicate data was saved only if it's not a new location
                if (databaseCopyUri == null) {
                    database.indicateUpToDateData()
                }
            } catch (e: Exception) {
                setError(e)
            }
        } else if (dataModified) {
            database.indicateNotSavedData()
        }
    }

    override fun onFinishRun() {
        // The encrypted database is already committed to the authoritative local
        // mirror; WebDAV convergence is fully asynchronous, so saving never waits
        // on the network. Sync status and errors are surfaced in WebDAV settings.
        mMasterCredential?.clear()
        cachedHardwareResponse?.clear()
        afterSaveDatabase?.invoke(result)
    }
}
