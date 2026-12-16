package com.videoroom.app.source

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import com.videoroom.core.HostedMedia
import com.videoroom.core.MediaDescriptor
import com.videoroom.core.localVideoMimeType
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** The room borrows one seekable SAF descriptor; each HTTP request reads with its own pread offset. */
class LocalMedia private constructor(
    val uri: Uri,
    override val descriptor: MediaDescriptor,
    private val fd: ParcelFileDescriptor,
    private val startOffset: Long,
) : HostedMedia, Closeable {
    private var closed = false

    @Synchronized
    private fun duplicate(): ParcelFileDescriptor {
        if (closed) throw IOException("片源已关闭")
        return fd.dup()
    }

    override fun readSlice(offset: Long, length: Long, out: OutputStream) {
        require(offset >= 0 && length >= 0 && offset <= descriptor.sizeBytes && length <= descriptor.sizeBytes - offset)
        duplicate().use { handle ->
            val buffer = ByteArray(64 * 1024)
            var read = 0L
            while (read < length) {
                val count = Os.pread(handle.fileDescriptor, buffer, 0, minOf(buffer.size.toLong(), length - read).toInt(), startOffset + offset + read)
                if (count <= 0) throw EOFException("视频文件读取中断")
                out.write(buffer, 0, count)
                read += count
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            fd.close()
        }
    }

    companion object {
        fun open(context: Context, uri: Uri): LocalMedia {
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("请从系统文件选择器选择本地 MP4 或 MKV")
            val resolver = context.contentResolver
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst() && it.columnCount > 0) it.getString(0) else null
                }
            }.getOrNull()?.filterNot(Char::isISOControl)?.trim()?.take(96)
            val mime = localVideoMimeType(name, resolver.getType(uri))
                ?: throw IOException("请选择本地 MP4 或 MKV 视频")
            val asset = resolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("无法打开视频，请重新选择文件")
            return asset.use {
                val offset = it.startOffset
                val size = it.length
                if (offset < 0 || size <= 0 || offset > Long.MAX_VALUE - size) {
                    throw IOException("无法读取视频大小，请先下载到手机并选择本地副本")
                }
                val probe = ByteArray(1)
                val seekable = runCatching { Os.pread(it.fileDescriptor, probe, 0, 1, offset) == 1 }.getOrDefault(false)
                if (!seekable) throw IOException("此文件无法随机读取，请先下载到手机并选择本地副本")
                val descriptor = MediaDescriptor(UUID.randomUUID().toString(), name?.takeIf(String::isNotBlank) ?: "本地视频", size, mime)
                LocalMedia(uri, descriptor, it.parcelFileDescriptor.dup(), offset)
            }
        }
    }
}
