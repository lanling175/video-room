package com.videoroom.core

import java.util.Locale

const val MP4_MIME_TYPE = "video/mp4"
const val MATROSKA_MIME_TYPE = "video/x-matroska"

fun isLocalVideoMimeType(mimeType: String): Boolean = mimeType == MP4_MIME_TYPE || mimeType == MATROSKA_MIME_TYPE

/** Documents providers sometimes use a Matroska alias or only return a generic MIME type. */
fun localVideoMimeType(name: String?, mimeType: String?): String? = when (mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
    MP4_MIME_TYPE -> MP4_MIME_TYPE
    MATROSKA_MIME_TYPE, "video/mkv", "video/matroska", "application/x-matroska", "application/mkv" -> MATROSKA_MIME_TYPE
    null, "", "application/octet-stream", "video/*", "video/unknown" -> when (name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
        "mp4" -> MP4_MIME_TYPE
        "mkv" -> MATROSKA_MIME_TYPE
        else -> null
    }
    else -> null
}
