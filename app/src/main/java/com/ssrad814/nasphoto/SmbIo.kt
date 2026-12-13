package com.ssrad814.nasphoto

import android.media.MediaDataSource
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.min

/** NAS 上のファイルを丸ごと読む（写真用）。大きすぎるファイルは読まない */
fun readAllBytes(file: SmbFile, knownSize: Long, maxBytes: Long = 80L * 1024 * 1024): ByteArray {
    if (knownSize > maxBytes) throw IOException("ファイルが大きすぎます")
    file.openInputStream().use { ins ->
        if (knownSize > 0) {
            val out = ByteArray(knownSize.toInt())
            var got = 0
            while (got < out.size) {
                val n = ins.read(out, got, out.size - got)
                if (n < 0) break
                got += n
            }
            return if (got == out.size) out else out.copyOf(got)
        }
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            bos.write(buf, 0, n)
            if (bos.size() > maxBytes) throw IOException("ファイルが大きすぎます")
        }
        return bos.toByteArray()
    }
}

/**
 * 動画のサムネイル作成用（Android の MediaMetadataRetriever に渡す）。
 * 必要な部分だけを NAS から読むので、大きな動画でも全部はダウンロードしない。
 */
// Android 6 以降だけで使う（Thumbs で確かめてから作る）
@android.annotation.TargetApi(23)
class SmbMediaDataSource(private val file: SmbFile, knownSize: Long) : MediaDataSource() {
    private val length: Long = if (knownSize > 0) knownSize else file.length()
    private var raf: SmbRandomAccessFile? = null
    private val blockSize = 256 * 1024
    private val blocks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 24
    }
    private var totalRead = 0L
    private val maxRead = 48L * 1024 * 1024
    private var closed = false

    override fun getSize(): Long = length

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position >= length) return -1
        if (size <= 0) return 0
        var pos = position
        var off = offset
        var remaining = min(size.toLong(), length - position).toInt()
        var total = 0
        try {
            while (remaining > 0) {
                val idx = pos / blockSize
                val block = blocks[idx] ?: loadBlock(idx) ?: break
                val inBlock = (pos - idx * blockSize).toInt()
                if (inBlock >= block.size) break
                val n = min(remaining, block.size - inBlock)
                System.arraycopy(block, inBlock, buffer, off, n)
                pos += n
                off += n
                remaining -= n
                total += n
            }
        } catch (e: Exception) {
            if (total == 0) return -1
        }
        return if (total == 0) -1 else total
    }

    private fun loadBlock(idx: Long): ByteArray? {
        if (totalRead > maxRead) return null // 読みすぎ防止（サムネイル1枚のために大量に読まない）
        val start = idx * blockSize
        val len = min(blockSize.toLong(), length - start).toInt()
        if (len <= 0) return null
        val r = raf ?: SmbRandomAccessFile(file, "r").also { raf = it }
        r.seek(start)
        val b = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = r.read(b, got, len - got)
            if (n <= 0) break
            got += n
        }
        if (got <= 0) return null
        val arr = if (got == len) b else b.copyOf(got)
        blocks[idx] = arr
        totalRead += got
        return arr
    }

    @Synchronized
    override fun close() {
        closed = true
        try {
            raf?.close()
        } catch (ignored: Exception) {
        }
        raf = null
        blocks.clear()
    }
}

/** 動画再生用（ExoPlayer に NAS のファイルを渡す）。シーク（早送り・巻き戻し）にも対応 */
class SmbDataSource(
    private val file: SmbFile,
    private val knownSize: Long,
    private val uri: Uri,
) : BaseDataSource(true) {
    private var raf: SmbRandomAccessFile? = null
    private var bytesRemaining = 0L
    private var opened = false
    private val buf = ByteArray(1024 * 1024)
    private var bufPos = 0
    private var bufLen = 0

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val r = SmbRandomAccessFile(file, "r")
        raf = r
        val total = if (knownSize > 0) knownSize else r.length()
        if (dataSpec.position > total) throw IOException("再生位置がファイルの外です")
        r.seek(dataSpec.position)
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            min(dataSpec.length, total - dataSpec.position)
        } else {
            total - dataSpec.position
        }
        bufPos = 0
        bufLen = 0
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT
        if (bufPos >= bufLen) {
            val r = raf ?: throw IOException("閉じられています")
            val toRead = min(buf.size.toLong(), bytesRemaining).toInt()
            val n = r.read(buf, 0, toRead)
            if (n <= 0) return C.RESULT_END_OF_INPUT
            bufPos = 0
            bufLen = n
        }
        val n = min(min(length, bufLen - bufPos).toLong(), bytesRemaining).toInt()
        System.arraycopy(buf, bufPos, buffer, offset, n)
        bufPos += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            raf?.close()
        } catch (ignored: Exception) {
        } finally {
            raf = null
            bufPos = 0
            bufLen = 0
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
