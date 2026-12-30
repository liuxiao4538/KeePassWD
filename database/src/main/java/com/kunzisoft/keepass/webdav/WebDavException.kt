package com.kunzisoft.keepass.webdav

import java.io.IOException

open class WebDavException(message: String, cause: Throwable? = null) : IOException(message, cause)

class WebDavAuthException(message: String) : WebDavException(message)

class WebDavHttpException(val status: Int, message: String) : WebDavException("HTTP $status: $message")

class WebDavConflictException(message: String) : WebDavException(message)

class WebDavNotFoundException(message: String) : WebDavException(message)
