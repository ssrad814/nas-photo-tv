package com.ssrad814.nasphoto

import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import java.io.FileNotFoundException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class Kind { FOLDER, IMAGE, VIDEO }

/** NAS 上の 1 つのフォルダ / 写真 / 動画 */
class Entry(
    val file: SmbFile,
    val name: String,
    val kind: Kind,
    val size: Long,
    val modified: Long,
) {
    /** 古いデジカメ動画に付いている .THM（サムネイル画像） */
    var sidecarThumb: SmbFile? = null

    val ext: String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    /**
     * サムネイル保存用のキーに使うパス。外出先用アドレスで開いたときも家のアドレスに読み替えるので、
     * 家と外で同じ写真のサムネイルを二重に作らない。外出先用アドレスが無い機器では file.path そのもの（これまでと同じキー）。
     */
    private val keyPath: String = HostAlias.canonical(file.path)

    /** サムネイル保存用のキー。ファイルが更新されたら別キーになる */
    val key: String by lazy { sha1("$keyPath|$size|$modified") }

    val isJpeg: Boolean get() = ext in MediaTypes.JPEG
    val isHeif: Boolean get() = ext == "heic" || ext == "heif"
}

object MediaTypes {
    val JPEG = setOf("jpg", "jpeg", "jpe")
    val IMAGE = setOf("jpg", "jpeg", "jpe", "png", "webp", "gif", "bmp", "heic", "heif")
    val VIDEO = setOf(
        "mp4", "m4v", "mov", "3gp", "3g2", "mts", "m2ts", "ts", "avi",
        "mkv", "webm", "mpg", "mpeg", "wmv", "flv",
    )

    // NAS のごみ箱・システムフォルダなどは表示しない
    private val SKIP = setOf(
        "#recycle", "\$recycle.bin", "trashbox", "system volume information",
        "thumbs.db", "desktop.ini", "lost+found", "#snapshot",
    )

    fun shouldSkip(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        // "._IMG_0001.JPG" は Mac が作る付属ファイル（写真ではない）
        return n.startsWith(".") || n.startsWith("@") || n.startsWith("~$") || n in SKIP
    }
}

/**
 * 外出先用アドレス（例：smb://100.x.x.x/）で開いたファイルのパスを、家のアドレス（例：smb://192.168.11.20/）に読み替える。
 * サムネイルのキーを家と外でそろえるためだけに使う（接続先そのものは変えない）。
 */
object HostAlias {
    /** first = 実際につないだ先の "smb://ホスト/"、second = 読み替え先の "smb://家のホスト/" */
    @Volatile
    private var alias: Pair<String, String>? = null

    fun set(actualHost: String, homeHost: String) {
        val a = actualHost.trim()
        val h = homeHost.trim()
        alias = if (a.isEmpty() || h.isEmpty() || a.equals(h, ignoreCase = true)) null else "smb://$a/" to "smb://$h/"
    }

    fun clear() {
        alias = null
    }

    fun canonical(path: String): String {
        val a = alias ?: return path
        return if (path.regionMatches(0, a.first, 0, a.first.length, ignoreCase = true)) {
            a.second + path.substring(a.first.length)
        } else {
            path
        }
    }
}

/** 開いたフォルダと、その中身と、実際につないだアドレス */
class Opened(val dir: SmbFile, val list: List<Entry>, val host: String, val viaRemote: Boolean)

fun sha1(s: String): String {
    val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(d.size * 2)
    for (b in d) {
        val v = b.toInt() and 0xff
        if (v < 16) sb.append('0')
        sb.append(Integer.toHexString(v))
    }
    return sb.toString()
}

/** 数字を数として比べる並び順（IMG_2 → IMG_10 の順になる） */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca in '0'..'9' && cb in '0'..'9') {
                var ei = i
                while (ei < a.length && a[ei] in '0'..'9') ei++
                var ej = j
                while (ej < b.length && b[ej] in '0'..'9') ej++
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ei
                j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}

/** NAS（SMB / Windows 共有）へのアクセス。読み取り専用で使う */
object Nas {
    private var cached: CIFSContext? = null
    private var cachedKey: String? = null

    /** 接続用の設定を作る。毎回新しく作るので、設定画面の「テスト」が閲覧中の接続を壊さない */
    fun buildContext(cfg: NasConfig, anonymous: Boolean = false): CIFSContext {
        val p = Properties()
        // 古い Buffalo / IO-DATA の NAS は SMB1 しか話せないことがあるので SMB1〜SMB2.1 を許可
        p.setProperty("jcifs.smb.client.minVersion", "SMB1")
        p.setProperty("jcifs.smb.client.maxVersion", "SMB210")
        p.setProperty("jcifs.smb.client.dfs.disabled", "true")
        p.setProperty("jcifs.smb.client.connTimeout", "8000")
        p.setProperty("jcifs.smb.client.responseTimeout", "30000")
        p.setProperty("jcifs.smb.client.soTimeout", "120000")
        p.setProperty("jcifs.smb.client.sessionTimeout", "120000")
        p.setProperty("jcifs.resolveOrder", "DNS,BCAST")
        p.setProperty("jcifs.netbios.retryTimeout", "1500")
        val base = BaseContext(PropertyConfiguration(p))
        val u = cfg.user.trim()
        return when {
            u.isNotEmpty() && u.contains('\\') ->
                // "WORKGROUP\\user" 形式にも対応
                base.withCredentials(NtlmPasswordAuthenticator(u.substringBefore('\\'), u.substringAfter('\\'), cfg.password))
            u.isNotEmpty() -> base.withCredentials(NtlmPasswordAuthenticator(u, cfg.password))
            anonymous -> base.withAnonymousCredentials()
            else -> base.withGuestCrendentials()
        }
    }

    /** 閲覧用に使い回す接続 */
    @Synchronized
    fun shared(cfg: NasConfig, anonymous: Boolean = false): CIFSContext {
        val key = "${cfg.host}|${cfg.user}|${cfg.password}|$anonymous"
        cached?.let { if (key == cachedKey) return it }
        val old = cached
        val c = buildContext(cfg, anonymous)
        cached = c
        cachedKey = key
        closeLater(old)
        return c
    }

    @Synchronized
    fun reset() {
        val old = cached
        cached = null
        cachedKey = null
        closeLater(old)
    }

    private fun closeLater(c: CIFSContext?) {
        if (c == null) return
        Thread { try { c.close() } catch (ignored: Exception) {} }.start()
    }

    /** 設定された「最初に開くフォルダ」。ネットワークに触れることがあるので UI スレッドで呼ばない */
    fun root(cfg: NasConfig, ctx: CIFSContext): SmbFile {
        var f = SmbFile("smb://${cfg.host.trim()}/", ctx)
        f = SmbFile(f, cfg.share.trim().trim('/', '\\') + "/")
        for (seg in cfg.folderSegments()) f = SmbFile(f, "$seg/")
        return f
    }

    /** 最後に一覧用（useShared=true）でつないだ先が外出先用アドレスか（画面に「外出先から接続中」と出すため） */
    @Volatile
    var usingRemote: Boolean = false
        private set

    /**
     * 最初のフォルダを開く。ユーザー名なしでゲスト接続が断られたら、匿名接続で 1 回だけ再挑戦する。
     * useShared=false のときは使い捨ての接続（設定画面のテスト用）。
     */
    fun openRoot(cfg: NasConfig, sortMode: Int, useShared: Boolean): Pair<SmbFile, List<Entry>> {
        val o = open(cfg, sortMode, useShared)
        return o.dir to o.list
    }

    /**
     * 最初のフォルダ（path を渡したときは、そこから path をたどったフォルダ）を開く。
     * 外出先用アドレスが無いときは、これまでどおり家のアドレスだけを使う。
     * あるときは、つながる方を選んでつなぎ、だめならもう一方も試す。
     * vpnActive：Tailscale などの VPN がオンか（オフなら外出先用アドレスの下調べを省いて待ち時間をなくす）
     */
    fun open(
        cfg: NasConfig,
        sortMode: Int,
        useShared: Boolean,
        path: List<String> = emptyList(),
        vpnActive: Boolean = true,
    ): Opened {
        if (useShared) HostAlias.set(if (cfg.hasRemote) cfg.remoteHost else "", cfg.host)
        val hosts = candidateHosts(cfg, vpnActive)
        var last: Exception? = null
        for ((i, h) in hosts.withIndex()) {
            val viaRemote = cfg.hasRemote && h == cfg.remoteHost.trim()
            try {
                val (dir, list) = openAt(cfg.copy(host = h), sortMode, useShared, path)
                if (useShared) usingRemote = viaRemote
                return Opened(dir, list, h, viaRemote)
            } catch (e: Exception) {
                last = e
                // パスワード違い・共有フォルダ名違いなどは、別のアドレスで試しても同じなのでここでやめる
                if (i == hosts.lastIndex || isDefinitiveError(e)) throw e
            }
        }
        throw last ?: IOException("NAS のアドレスが設定されていません")
    }

    private fun openAt(cfg: NasConfig, sortMode: Int, useShared: Boolean, path: List<String>): Pair<SmbFile, List<Entry>> {
        val ctx1 = if (useShared) shared(cfg) else buildContext(cfg)
        try {
            val r1 = descend(root(cfg, ctx1), path)
            return r1 to list(r1, sortMode)
        } catch (e: SmbAuthException) {
            if (cfg.user.isNotBlank()) throw e
            val ctx2 = if (useShared) shared(cfg, anonymous = true) else buildContext(cfg, anonymous = true)
            val r2 = descend(root(cfg, ctx2), path)
            return r2 to list(r2, sortMode)
        }
    }

    /** つなぎ直したとき、同じフォルダまで名前でたどる（NAS が返した名前のまま使うので、記号入りのフォルダ名でも崩れない） */
    private fun descend(start: SmbFile, path: List<String>): SmbFile {
        var dir = start
        for (seg in path) {
            val child = dir.listFiles().firstOrNull { f ->
                val n = f.name ?: ""
                n.endsWith("/") && n.trimEnd('/') == seg
            } ?: throw FileNotFoundException("フォルダ「$seg」が見つかりません")
            dir = child
        }
        return dir
    }

    /**
     * つなぐ順番を決める。
     * 外出先用アドレス（Tailscale）に届くなら、そちらを先に使う。外の Wi-Fi が家と同じ番号（192.168.11.x など）を
     * 使っていると、家のアドレスで別の機器につながってしまうことがあるため。
     */
    fun candidateHosts(cfg: NasConfig, vpnActive: Boolean): List<String> {
        val home = cfg.host.trim()
        if (!cfg.hasRemote) return listOf(home)
        val remote = cfg.remoteHost.trim()
        val remoteReachable = vpnActive && canReach(remote, 3000)
        return orderHosts(home, remote, remoteReachable)
    }

    fun orderHosts(home: String, remote: String, remoteReachable: Boolean): List<String> =
        if (remoteReachable) listOf(remote, home) else listOf(home, remote)

    /** ファイル共有（445 番）に届くか */
    fun canReach(host: String, timeoutMs: Int): Boolean = try {
        Socket().use { s -> s.connect(InetSocketAddress(host, 445), timeoutMs) }
        true
    } catch (ignored: Exception) {
        false
    }

    private val DEFINITIVE_STATUS = setOf(
        0xC00000CC.toInt(), // 共有フォルダが無い
        0xC0000034.toInt(), // フォルダが無い
        0xC000003A.toInt(), // フォルダが無い
        0xC0000022.toInt(), // 権限が無い
        0xC000006D.toInt(), // ログイン失敗
    )

    /** アドレスを変えても結果が変わらないエラー（パスワード違い・名前違い・権限なし）か */
    fun isDefinitiveError(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            if (t is SmbAuthException) return true
            if (t is FileNotFoundException) return true
            if (t is SmbException && t.ntStatus in DEFINITIVE_STATUS) return true
            t = t.cause
            depth++
        }
        return false
    }

    /** フォルダの中身を取得（写真・動画・フォルダだけ） */
    fun list(dir: SmbFile, sortMode: Int): List<Entry> {
        val files: Array<SmbFile> = dir.listFiles()
        val thm = HashMap<String, SmbFile>()
        val out = ArrayList<Entry>(files.size)
        for (f in files) {
            val raw = f.name ?: continue
            val isDir = raw.endsWith("/")
            val name = raw.trimEnd('/')
            if (name.isEmpty() || MediaTypes.shouldSkip(name)) continue
            if (isDir) {
                out.add(Entry(f, name, Kind.FOLDER, 0, safe { f.lastModified() }))
                continue
            }
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            when (ext) {
                "thm" -> thm[name.substringBeforeLast('.').lowercase(Locale.ROOT)] = f
                in MediaTypes.IMAGE -> out.add(Entry(f, name, Kind.IMAGE, safe { f.length() }, safe { f.lastModified() }))
                in MediaTypes.VIDEO -> out.add(Entry(f, name, Kind.VIDEO, safe { f.length() }, safe { f.lastModified() }))
            }
        }
        if (thm.isNotEmpty()) {
            for (e in out) {
                if (e.kind == Kind.VIDEO) e.sidecarThumb = thm[e.name.substringBeforeLast('.').lowercase(Locale.ROOT)]
            }
        }
        return sort(out, sortMode)
    }

    fun sort(list: List<Entry>, sortMode: Int): List<Entry> {
        val byName = Comparator<Entry> { a, b -> NaturalOrder.compare(a.name, b.name) }
        val byDate = Comparator<Entry> { a, b -> a.modified.compareTo(b.modified) }.then(byName)
        val cmp = when (sortMode) {
            // Collections.reverseOrder：古い Android（5.1）でも使える、逆順の作り方（結果は reversed() と同じ）
            Prefs.SORT_NAME_DESC -> java.util.Collections.reverseOrder(byName)
            Prefs.SORT_DATE_DESC -> java.util.Collections.reverseOrder(byDate)
            Prefs.SORT_DATE_ASC -> byDate
            else -> byName
        }
        val folders = list.filter { it.kind == Kind.FOLDER }.sortedWith(cmp)
        val media = list.filter { it.kind != Kind.FOLDER }.sortedWith(cmp)
        return folders + media
    }

    /** NAS の共有フォルダ一覧 */
    fun listShares(cfg: NasConfig): List<String> {
        val server = SmbFile("smb://${cfg.host.trim()}/", buildContext(cfg))
        return server.listFiles()
            .mapNotNull { it.name?.trimEnd('/') }
            .filter { it.isNotEmpty() && !it.endsWith("$") }
            .sortedWith(NaturalOrder)
    }

    /** 家のネットワーク（/24）で、ファイル共有（445番）が開いている機器を探す */
    fun scanLan(): List<String> {
        val local = localIPv4() ?: throw IOException("Fire TV の IP アドレスがわかりませんでした")
        val parts = local.hostAddress?.split('.') ?: throw IOException("IP アドレスの形式が不明です")
        if (parts.size != 4) throw IOException("IP アドレスの形式が不明です")
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
        val pool = Executors.newFixedThreadPool(48)
        try {
            val tasks = (1..254).map { i ->
                Callable {
                    val ip = prefix + i
                    try {
                        Socket().use { s -> s.connect(InetSocketAddress(ip, 445), 600) }
                        ip
                    } catch (ignored: Exception) {
                        null
                    }
                }
            }
            val found = pool.invokeAll(tasks, 20, TimeUnit.SECONDS).mapNotNull {
                try { it.get() } catch (ignored: Exception) { null }
            }
            // NetBIOS 名（例：LS220D123）も調べて、どれが NAS かわかりやすくする
            val ctx = buildContext(NasConfig("", "", "", "", ""))
            val named = found.map { ip ->
                Callable {
                    val name = try {
                        ctx.nameServiceClient.getNbtAllByAddress(ip)
                            .firstOrNull { it.nameType == 0x20 }?.name?.name?.trim()
                    } catch (ignored: Exception) {
                        null
                    }
                    if (name.isNullOrEmpty()) ip else "$ip  ($name)"
                }
            }
            return pool.invokeAll(named, 15, TimeUnit.SECONDS).mapIndexed { idx, f ->
                try { f.get() } catch (ignored: Exception) { found[idx] }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** この端末の家のネットワークでのアドレス（Tailscale の 100.x は含まない） */
    fun localIPv4(): Inet4Address? {
        val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
        for (ni in ifs.toList()) {
            try {
                if (!ni.isUp || ni.isLoopback) continue
            } catch (ignored: Exception) {
                continue
            }
            for (a in ni.inetAddresses.toList()) {
                if (a is Inet4Address && a.isSiteLocalAddress) return a
            }
        }
        return null
    }

    private inline fun safe(block: () -> Long): Long = try { block() } catch (ignored: Exception) { 0L }
}
