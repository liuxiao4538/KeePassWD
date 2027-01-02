package com.kunzisoft.keepass.webdav

import java.security.MessageDigest

/**
 * Floccus-style three-way sync decision for an encrypted KDBX file.
 *
 * Floccus compares (local tree, cached snapshot, remote file) to decide what
 * changed on each side. A KDBX file is opaque ciphertext, so we compare the
 * local copy against the last synced baseline copy by hash, and the baseline
 * ETag against the remote ETag. Semantic merging of divergent changes is
 * delegated to KeePassDX's database.mergeData() (decrypted, entry-level).
 */
object WebDavMirror {

    enum class Decision {
        /** Local == baseline and remote == baseline: nothing to do. */
        NO_OP,
        /** Local changed, remote unchanged: upload local copy with If-Match. */
        UPLOAD,
        /** Remote changed, local unchanged baseline: replace local copy. */
        DOWNLOAD,
        /** Both sides changed: CAS + KDBX semantic merge, else conflict copy. */
        MERGE
    }

    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * @param localHash    SHA-256 of the local authoritative copy, null if absent
     * @param baseHash     SHA-256 of the last-synced baseline copy, null if never synced
     * @param baseETag     ETag of the baseline copy, null if never synced
     * @param remoteETag   ETag of the current remote copy
     * @param remoteChanged true when the conditional GET returned 200 (new remote bytes)
     */
    fun decide(
        localHash: String?,
        baseHash: String?,
        baseETag: String?,
        remoteETag: String?,
        remoteChanged: Boolean
    ): Decision {
        if (localHash == null) return Decision.DOWNLOAD
        if (baseETag == null || baseHash == null) {
            // No baseline: never blindly overwrite an existing remote database.
            return if (remoteChanged) Decision.MERGE else Decision.UPLOAD
        }
        val localChanged = localHash != baseHash
        return when {
            !remoteChanged && !localChanged -> Decision.NO_OP
            !remoteChanged && localChanged -> Decision.UPLOAD
            remoteChanged && !localChanged -> Decision.DOWNLOAD
            else -> Decision.MERGE
        }
    }
}
