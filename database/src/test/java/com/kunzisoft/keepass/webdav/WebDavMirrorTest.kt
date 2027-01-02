package com.kunzisoft.keepass.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WebDavMirrorTest {

    private val hashA = WebDavMirror.sha256("vault-v1".toByteArray())
    private val hashB = WebDavMirror.sha256("vault-v2".toByteArray())

    @Test
    fun sha256IsStableAndContentSensitive() {
        assertEquals(hashA, WebDavMirror.sha256("vault-v1".toByteArray()))
        assertNotEquals(hashA, hashB)
        assertEquals(64, hashA.length)
    }

    @Test
    fun noOpWhenBothSidesMatchBaseline() {
        assertEquals(
            WebDavMirror.Decision.NO_OP,
            WebDavMirror.decide(hashA, hashA, "etag-1", "etag-1", remoteChanged = false)
        )
    }

    @Test
    fun uploadWhenOnlyLocalChanged() {
        assertEquals(
            WebDavMirror.Decision.UPLOAD,
            WebDavMirror.decide(hashB, hashA, "etag-1", "etag-1", remoteChanged = false)
        )
    }

    @Test
    fun downloadWhenOnlyRemoteChanged() {
        assertEquals(
            WebDavMirror.Decision.DOWNLOAD,
            WebDavMirror.decide(hashA, hashA, "etag-1", "etag-2", remoteChanged = true)
        )
    }

    @Test
    fun mergeWhenBothChanged() {
        assertEquals(
            WebDavMirror.Decision.MERGE,
            WebDavMirror.decide(hashB, hashA, "etag-1", "etag-2", remoteChanged = true)
        )
    }

    @Test
    fun noBaselineDownloadsWhenRemoteUnchanged() {
        assertEquals(
            WebDavMirror.Decision.DOWNLOAD,
            WebDavMirror.decide(null, null, null, "etag-1", remoteChanged = false)
        )
    }

    @Test
    fun noBaselineMergesWhenRemoteChanged() {
        assertEquals(
            WebDavMirror.Decision.MERGE,
            WebDavMirror.decide(hashB, null, null, "etag-2", remoteChanged = true)
        )
    }

    @Test
    fun noBaselineUploadsToCreateRemoteFile() {
        assertEquals(
            WebDavMirror.Decision.UPLOAD,
            WebDavMirror.decide(hashA, null, null, null, remoteChanged = false)
        )
    }
}
