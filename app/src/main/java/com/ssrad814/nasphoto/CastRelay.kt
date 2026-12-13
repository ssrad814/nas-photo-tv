package com.ssrad814.nasphoto

import jcifs.smb.SmbRandomAccessFile
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min

/*
 * 「テレビに映す」の中継。
 *
 * テレビが NAS に届かないとき（別の家の古い Fire TV など、Tailscale を入れられない機器）は、
 * タブレットが NAS から読んだファイルを、そのまま同じ Wi-Fi のテレビに渡す。
 * テレビは「http://タブレット:番号/m/合言葉」を読むだけ。
 *
 * 安全のため：
 *  - 家の LAN（プライベートアドレス）からしか受け付けない
 *  - タブレットが「テレビに映した」ファイルだけを、推測できない合言葉つきで渡す
 *  - 「テレビに映す」を終えたら止める
 */
object CastRelay {

    /** 「Range: bytes=…」の範囲（end を含む） */
    class Range(val start: Long, val end: Long) {
        val length: Long get() = end - start + 1
    }

    /**
     * Range ヘッダーを読む。
     * null = 範囲指定なし（全体を返す）。範囲がファイルの外なら [Range.start] > [Range.end] のものを返す。
     */
    fun parseRange(header: String?, total: Long): Range? {
        if (header == null) return null
        val h = header.trim()
        if (!h.startsWith("bytes=", ignoreCase = true)) return null
        val spec = h.substring(6).trim()
        if (spec.contains(',')) return null // 複数範囲は使われないので、全体を返す
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        return try {
            if (a.isEmpty()) {
                // bytes=-500 → 最後の 500 バイト
                val n = b.toLong()
                if (n <= 0) return Range(1, 0)
                Range((total - n).coerceAtLeast(0), total - 1)
            } else {
                val start = a.toLong()
                val end = if (b.isEmpty()) total - 1 else min(b.toLong(), total - 1)
                if (start >= total || start > end) Range(1, 0) else Range(start, end)
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg", "jpe" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heif"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "3g2" -> "video/3gpp2"
        "mts", "m2ts", "ts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mpg", "mpeg" -> "video/mpeg"
        "wmv" -> "video/x-ms-wmv"
        "flv" -> "video/x-flv"
        else -> "application/octet-stream"
    }

    /** テレビ側：中継された写真を丸ごと読む（大きすぎるものは読まない） */
    fun download(url: String, maxBytes: Long = 80L * 1024 * 1024): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 30000
            c.useCaches = false
            val code = c.responseCode
            if (code != 200) throw IOException("タブレットから読めませんでした（$code）")
            val len = c.contentLength.toLong()
            if (len > maxBytes) throw IOException("ファイルが大きすぎます")
            c.inputStream.use { ins ->
                val bos = ByteArrayOutputStream(if (len > 0) len.toInt() else 1024 * 1024)
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    bos.write(buf, 0, n)
                    if (bos.size() > maxBytes) throw IOException("ファイルが大きすぎます")
                }
                return bos.toByteArray()
            }
        } finally {
            c.disconnect()
        }
    }
}

/** タブレット側：テレビに渡すファイルを配る小さなサーバー */
object CastRelayServer {

    /** 配るファイル（テストでは NAS の代わりのものを渡せる） */
    interface Source {
        val name: String
        val size: Long
        fun open(start: Long): InputStream
    }

    private val lock = Any()
    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val random = SecureRandom()
    private val tokens = HashMap<String, String>()
    private val files = object : LinkedHashMap<String, Source>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Source>?): Boolean = size > 60
    }

    /** 待ち受けを始めて（始めていればそのまま）、番号を返す。通信まわりなので UI スレッドで呼ばない */
    fun ensureStarted(): Int {
        synchronized(lock) {
            server?.let { if (!it.isClosed) return it.localPort }
            val ss = ServerSocket(0, 16)
            server = ss
            Thread({ acceptLoop(ss) }, "cast-relay").apply { isDaemon = true }.start()
            return ss.localPort
        }
    }

    fun stop() {
        synchronized(lock) {
            try {
                server?.close()
            } catch (ignored: Exception) {
            }
            server = null
        }
        synchronized(files) {
            files.clear()
            tokens.clear()
        }
    }

    /** NAS のファイルをテレビから読めるようにして、パス（/m/合言葉）を返す */
    fun register(e: Entry): String = register(e.key, SmbSource(e))

    fun register(key: String, src: Source): String {
        synchronized(files) {
            val t = tokens.getOrPut(key) { newToken() }
            files[t] = src
            return "/m/$t"
        }
    }

    private fun newToken(): String {
        val b = ByteArray(16)
        random.nextBytes(b)
        return b.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }

    private fun lookup(path: String?): Source? {
        if (path == null || !path.startsWith("/m/")) return null
        val t = path.removePrefix("/m/").substringBefore('?')
        synchronized(files) { return files[t] }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try {
                ss.accept()
            } catch (e: Exception) {
                break
            }
            try {
                pool.execute { handle(s) }
            } catch (e: Exception) {
                try { s.close() } catch (ignored: Exception) {}
            }
        }
    }

    private fun handle(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 20000
                if (!CastReceiver.isLocal(sock.inetAddress)) return
                val input = BufferedInputStream(sock.getInputStream())
                val requestLine = CastProtocol.readLine(input)?.trimEnd('\r') ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val h = CastProtocol.readLine(input)?.trimEnd('\r') ?: break
                    if (h.isEmpty()) break
                    val i = h.indexOf(':')
                    if (i > 0) headers[h.substring(0, i).trim().lowercase(Locale.ROOT)] = h.substring(i + 1).trim()
                    if (headers.size > 64) return
                }
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0) ?: return
                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                if (method != "GET" && method != "HEAD") {
                    writeHead(out, "405 Method Not Allowed", "text/plain", 0, null, 0)
                    return
                }
                val src = lookup(parts.getOrNull(1))
                if (src == null) {
                    writeHead(out, "404 Not Found", "text/plain", 0, null, 0)
                    return
                }
                val total = src.size
                val range = CastRelay.parseRange(headers["range"], total)
                if (range != null && range.start > range.end) {
                    writeHead(out, "416 Range Not Satisfiable", "text/plain", 0, "bytes */$total", 0)
                    return
                }
                val start = range?.start ?: 0L
                val length = range?.length ?: total
                writeHead(
                    out,
                    if (range != null) "206 Partial Content" else "200 OK",
                    CastRelay.mimeOf(src.name),
                    length,
                    range?.let { "bytes ${it.start}-${it.end}/$total" },
                    total,
                )
                if (method == "HEAD" || length <= 0) return
                src.open(start).use { ins -> copy(ins, out, length) }
                out.flush()
            } catch (ignored: Exception) {
                // テレビ側で再生を止めた・次の写真に移った など
            }
        }
    }

    private fun writeHead(out: OutputStream, status: String, type: String, length: Long, contentRange: String?, total: Long) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(type).append("\r\n")
        sb.append("Content-Length: ").append(length).append("\r\n")
        if (contentRange != null) sb.append("Content-Range: ").append(contentRange).append("\r\n")
        if (total > 0) sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun copy(ins: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(256 * 1024)
        var left = length
        while (left > 0) {
            val n = ins.read(buf, 0, min(buf.size.toLong(), left).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            left -= n
        }
    }

    /** NAS のファイル（タブレットの接続設定で読む） */
    private class SmbSource(private val e: Entry) : Source {
        override val name: String get() = e.name
        override val size: Long by lazy { if (e.size > 0) e.size else e.file.length() }

        override fun open(start: Long): InputStream {
            val raf = SmbRandomAccessFile(e.file, "r")
            try {
                raf.seek(start)
            } catch (ex: Exception) {
                try { raf.close() } catch (ignored: Exception) {}
                throw ex
            }
            return object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    val n = read(one, 0, 1)
                    return if (n <= 0) -1 else one[0].toInt() and 0xff
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    val n = raf.read(b, off, len)
                    return if (n <= 0) -1 else n
                }

                override fun close() {
                    try { raf.close() } catch (ignored: Exception) {}
                }
            }
        }
    }
}
