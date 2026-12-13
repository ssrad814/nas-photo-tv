package com.ssrad814.nasphoto

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/*
 * 「テレビに映す」機能。
 *
 * タブレットは「この写真（動画）を出して」という短い指示だけをテレビに送る。
 * テレビ側のおうちアルバムが、自分の接続設定で NAS から元のファイルを直接読んで表示する。
 * （画面そのものは送らないので、画質が落ちない）
 *
 * 指示は家の LAN の中だけでやりとりする（1 行の文字、TCP 52987 番）。
 */

/** 指示の書き方・読み方（Android に頼らないので、パソコン上のテストでも確かめられる） */
object CastProtocol {
    const val MAGIC = "OUCHI1"
    const val PORT = 52987
    const val MAX_LINE = 8192

    class Message(val head: String, val params: Map<String, List<String>>) {
        fun first(k: String): String? = params[k]?.firstOrNull()
        fun all(k: String): List<String> = params[k] ?: emptyList()
    }

    class Response(val ok: Boolean, val message: String, val params: Map<String, List<String>>) {
        fun first(k: String): String? = params[k]?.firstOrNull()
    }

    fun encode(cmd: String, params: List<Pair<String, String>> = emptyList()): String =
        "$MAGIC $cmd ${query(params)}".trimEnd()

    /**
     * 写真・動画を出す指示。folder は共有フォルダの中のフォルダ名を順に並べたもの。
     * relayUrl：テレビが NAS に届かないときに、タブレットから読むためのアドレス（中継）
     */
    fun show(
        share: String,
        folder: List<String>,
        name: String,
        play: Boolean,
        relayUrl: String? = null,
        video: Boolean = false,
        size: Long = 0,
        id: String? = null,
    ): String {
        // size・id：テレビが動画を先に読み込んで残しておくため（大きさと、同じファイルかどうかの目印）
        val relay = if (relayUrl != null) {
            listOf("url" to relayUrl, "kind" to if (video) "video" else "image") +
                (if (size > 0) listOf("size" to size.toString()) else emptyList()) +
                (if (id != null) listOf("id" to id) else emptyList())
        } else {
            emptyList()
        }
        return encode(
            "show",
            listOf("share" to share) + folder.map { "f" to it } + listOf("name" to name, "play" to if (play) "1" else "0") + relay,
        )
    }

    /** 中継のアドレスとして受け付けてよいか（家の LAN の IP アドレスの http だけ） */
    fun isAllowedRelayUrl(url: String): Boolean = try {
        val u = java.net.URL(url)
        val host = u.host ?: ""
        u.protocol == "http" &&
            host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) &&
            InetAddress.getByName(host).let { it.isSiteLocalAddress || it.isLinkLocalAddress } &&
            u.path.startsWith("/m/")
    } catch (e: Exception) {
        false
    }

    fun decode(line: String): Message? {
        val parts = line.trim().split(' ', limit = 3)
        if (parts.size < 2 || parts[0] != MAGIC) return null
        val cmd = parts[1]
        if (!cmd.matches(Regex("[a-z]{1,16}"))) return null
        return Message(cmd, parse(parts.getOrElse(2) { "" }))
    }

    fun ok(params: List<Pair<String, String>> = emptyList()): String = "OK ${query(params)}".trimEnd()

    /** テレビの再生状態を返事に入れる */
    fun statusParams(s: CastStatus?): List<Pair<String, String>> {
        if (s == null) return listOf("video" to "0")
        return listOf(
            "name" to s.name,
            "video" to if (s.video) "1" else "0",
            "pos" to s.positionMs.toString(),
            "dur" to s.durationMs.toString(),
            "playing" to if (s.playing) "1" else "0",
            "dl" to s.downloadPct.toString(),
        )
    }

    fun parseStatus(r: Response): CastStatus? {
        if (!r.ok) return null
        return CastStatus(
            name = r.first("name") ?: "",
            video = r.first("video") == "1",
            positionMs = r.first("pos")?.toLongOrNull() ?: 0,
            durationMs = r.first("dur")?.toLongOrNull() ?: 0,
            playing = r.first("playing") == "1",
            downloadPct = r.first("dl")?.toIntOrNull() ?: -1,
        )
    }

    fun err(message: String): String = "ERR ${enc(message)}"

    fun parseResponse(line: String): Response {
        val t = line.trim()
        return when {
            t == "OK" || t.startsWith("OK ") -> Response(true, "", parse(t.removePrefix("OK").trim()))
            t.startsWith("ERR ") -> Response(false, dec(t.removePrefix("ERR ")), emptyMap())
            else -> Response(false, "テレビからの返事が読めませんでした", emptyMap())
        }
    }

    /** フォルダ名・ファイル名として安全か（上の階層へ行く指定や区切り文字は受け付けない） */
    fun isSafeName(s: String): Boolean =
        s.isNotEmpty() && s != "." && s != ".." && s.none { it == '/' || it == '\\' || it.code < 0x20 } && s.length <= 255

    /** 改行までを 1 行読む（長すぎる行は読まない） */
    fun readLine(input: InputStream, max: Int = MAX_LINE): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            if (buf.size() >= max) throw IOException("line too long")
            buf.write(b)
        }
    }

    fun writeLine(out: OutputStream, line: String) {
        out.write((line + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun query(params: List<Pair<String, String>>): String =
        params.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }

    private fun parse(q: String): Map<String, List<String>> {
        val map = LinkedHashMap<String, MutableList<String>>()
        if (q.isEmpty()) return map
        for (kv in q.split('&')) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            map.getOrPut(dec(kv.substring(0, i))) { ArrayList() }.add(dec(kv.substring(i + 1)))
        }
        return map
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (ignored: Exception) {
        s
    }
}

/** テレビの再生状態（タブレットの再生バーに出す）。downloadPct：テレビに読み込み中なら 0〜100、そうでなければ -1 */
class CastStatus(
    val name: String,
    val video: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val downloadPct: Int = -1,
)

/** タブレットから中継されてきた 1 つの写真・動画 */
data class CastRelayItem(
    val url: String,
    val name: String,
    val video: Boolean,
    val play: Boolean,
    /** ファイルの大きさ（分からなければ 0） */
    val size: Long = 0,
    /** 同じファイルかどうかの目印（分からなければ空） */
    val id: String = "",
)

/**
 * テレビ側：おうちアルバムを開いている間だけ、家の LAN からの指示を受け付ける。
 * （アプリを閉じている間は何も受け付けない）
 */
object CastReceiver {

    /** 指示を受けて画面を動かす係（いま前に出ている画面がなる） */
    interface Listener {
        fun onCastShow(items: List<Entry>, index: Int, play: Boolean)

        /** テレビが NAS に届かないとき：タブレットから中継されたものを表示する */
        fun onCastRelay(item: CastRelayItem)
        fun onCastToggle()

        /** 再生バーで動かした位置へ */
        fun onCastSeek(positionMs: Long)
        fun onCastStop()
    }

    /** いま表示している画面が出す再生状態（タブレットからの問い合わせに答える） */
    @Volatile
    var status: CastStatus? = null
        private set

    @Volatile
    private var statusOwner: Any? = null

    /** 前に出ている画面が、自分の再生状態を知らせる（UI スレッドから） */
    fun publishStatus(owner: Any, s: CastStatus?) {
        statusOwner = owner
        status = s
    }

    /** 画面が後ろに下がったら、その画面が出していた状態を消す（次の画面が出したものは消さない） */
    fun clearStatus(owner: Any) {
        if (statusOwner === owner) {
            statusOwner = null
            status = null
        }
    }

    /** UI スレッドでだけ読み書きする */
    var listener: Listener? = null

    private val lock = Any()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val pool = Executors.newFixedThreadPool(3)
    private var refs = 0

    @Volatile
    private var running = false

    @Volatile
    private var generation = 0
    private var server: ServerSocket? = null

    @Volatile
    private var appContext: Context? = null

    // 同じフォルダの写真を続けて送られたときに、毎回 NAS で一覧を取り直さない
    @Volatile
    private var cacheKey: String? = null

    @Volatile
    private var cacheItems: List<Entry> = emptyList()

    /** 画面が前に出たとき（onStart）に呼ぶ。テレビでだけ受け付ける */
    fun acquire(c: Context) {
        if (!Device.isTv(c)) return
        refs++
        if (refs == 1) start(c.applicationContext)
    }

    /** 画面が後ろに下がったとき（onStop）に呼ぶ */
    fun release(c: Context) {
        if (!Device.isTv(c)) return
        if (refs > 0) refs--
        if (refs == 0) stop()
    }

    private fun start(c: Context) {
        appContext = c
        val g: Int
        synchronized(lock) {
            running = true
            g = ++generation
        }
        Thread({ serve(g) }, "cast-receiver").apply { isDaemon = true }.start()
    }

    private fun stop() {
        synchronized(lock) {
            running = false
            generation++
            try {
                server?.close()
            } catch (ignored: Exception) {
            }
            server = null
        }
        cacheKey = null
        cacheItems = emptyList()
    }

    private fun serve(g: Int) {
        var ss: ServerSocket? = null
        for (attempt in 0 until 5) {
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(CastProtocol.PORT), 8)
                }
                break
            } catch (e: IOException) {
                // 直前に閉じたばかりだと、すぐには使えないことがある
                Thread.sleep(400)
            }
        }
        val s = ss ?: return
        synchronized(lock) {
            if (!running || g != generation) {
                try { s.close() } catch (ignored: Exception) {}
                return
            }
            server = s
        }
        while (!s.isClosed) {
            val client = try {
                s.accept()
            } catch (e: Exception) {
                break
            }
            try {
                pool.execute { handle(client) }
            } catch (e: Exception) {
                try { client.close() } catch (ignored: Exception) {}
            }
        }
    }

    /** 家の LAN（とこの端末自身）からの指示だけを受け付ける */
    fun isLocal(a: InetAddress?): Boolean =
        a != null && (a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress)

    private fun handle(s: Socket) {
        handleConnection(s) { msg ->
            try {
                process(msg)
            } catch (e: Exception) {
                val c = appContext
                CastProtocol.err(friendlyError(e, c?.let { Prefs.load(it) }))
            }
        }
    }

    /** 1 つの接続で、指示を 1 行読んで、返事を 1 行返す（テストからも使う） */
    fun handleConnection(s: Socket, processor: (CastProtocol.Message) -> String) {
        s.use { sock ->
            try {
                sock.soTimeout = 5000
                if (!isLocal(sock.inetAddress)) return
                val line = CastProtocol.readLine(sock.getInputStream()) ?: return
                val msg = CastProtocol.decode(line)
                val reply = if (msg == null) CastProtocol.err("指示の形式が違います") else processor(msg)
                CastProtocol.writeLine(sock.getOutputStream(), reply)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun process(m: CastProtocol.Message): String {
        val c = appContext ?: return CastProtocol.err("テレビ側の準備ができていません")
        return when (m.head) {
            "hello" -> CastProtocol.ok(listOf("name" to deviceName(c), "share" to Prefs.load(c).share.trim()))
            "show" -> show(c, m)
            "toggle" -> {
                main.post { listener?.onCastToggle() }
                CastProtocol.ok()
            }
            "stop" -> {
                main.post { listener?.onCastStop() }
                CastProtocol.ok()
            }
            "status" -> CastProtocol.ok(CastProtocol.statusParams(status))
            "seek" -> {
                val ms = m.first("ms")?.toLongOrNull()?.coerceAtLeast(0) ?: return CastProtocol.err("位置の指定が正しくありません")
                main.post { listener?.onCastSeek(ms) }
                CastProtocol.ok()
            }
            else -> CastProtocol.err("この指示には対応していません（テレビ側のアプリが古い可能性があります）")
        }
    }

    // NAS に届かなかったら、しばらくは中継だけを使う（毎回つながるのを待たない）
    @Volatile
    private var directDownUntil = 0L

    private fun show(c: Context, m: CastProtocol.Message): String {
        val folder = m.all("f")
        val name = m.first("name") ?: ""
        if (!CastProtocol.isSafeName(name) || folder.any { !CastProtocol.isSafeName(it) }) {
            return CastProtocol.err("ファイルの指定が正しくありません")
        }
        val play = m.first("play") == "1"
        val url = m.first("url")?.takeIf { CastProtocol.isAllowedRelayUrl(it) }
        val cfg = Prefs.load(c)
        val share = m.first("share") ?: ""
        val tvShare = cfg.share.trim().trim('/', '\\')
        val sameShare = cfg.isValid && share.equals(tvShare, ignoreCase = true)

        // 1) テレビ自身が NAS に届くなら、NAS から直接読む（元の画質・タブレットの負担なし）
        if (sameShare && !(url != null && System.currentTimeMillis() < directDownUntil)) {
            try {
                if (showDirect(c, cfg, folder, name, play)) return CastProtocol.ok()
                if (url == null) return CastProtocol.err("テレビ側で「$name」が見つかりませんでした")
            } catch (e: Exception) {
                if (url == null) throw e
                if (!Nas.isDefinitiveError(e)) directDownUntil = System.currentTimeMillis() + 5 * 60_000L
            }
        }

        // 2) 届かない（別の家の古い Fire TV など）→ タブレットから中継してもらう
        if (url != null) {
            val item = CastRelayItem(
                url = url,
                name = name,
                video = m.first("kind") == "video",
                play = play,
                size = m.first("size")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                id = m.first("id")?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) } ?: "",
            )
            main.post { listener?.onCastRelay(item) }
            return CastProtocol.ok(listOf("via" to "relay"))
        }
        if (!cfg.isValid) return CastProtocol.err("テレビ側のおうちアルバムで、NAS の接続設定がまだされていません")
        return CastProtocol.err("テレビ側の共有フォルダ（$tvShare）と、タブレット側の共有フォルダ（$share）が違います")
    }

    /** テレビの接続設定で NAS から一覧を取り、そのファイルを表示する。見つからなければ false */
    private fun showDirect(c: Context, cfg: NasConfig, folder: List<String>, name: String, play: Boolean): Boolean {
        val sort = Prefs.sortMode(c)
        val key = "${Prefs.revision(c)}|$sort|${folder.joinToString("/")}"
        var items = if (key == cacheKey) cacheItems else emptyList()
        var idx = items.indexOfFirst { it.name == name }
        if (idx < 0) {
            // 初めてのフォルダか、NAS 側でファイルが増えた → テレビ側の設定で NAS から一覧を取り直す
            val o = Nas.open(cfg.copy(folder = ""), sort, useShared = true, path = folder, vpnActive = false)
            items = o.list.filter { it.kind != Kind.FOLDER }
            cacheKey = key
            cacheItems = items
            idx = items.indexOfFirst { it.name == name }
        }
        if (idx < 0) return false
        val list = items
        val i = idx
        main.post { listener?.onCastShow(list, i, play) }
        return true
    }

    private fun deviceName(c: Context): String {
        val n = try {
            Settings.Global.getString(c.contentResolver, "device_name")
        } catch (ignored: Exception) {
            null
        }
        return if (n.isNullOrBlank()) Build.MODEL ?: "Fire TV" else n
    }
}

/** タブレット側：テレビを探して、指示を送る */
object CastSender {

    /** localHost：テレビから見たタブレットのアドレス（中継のときに使う） */
    class Target(val host: String, val port: Int, val name: String, val localHost: String? = null)

    /** いま表示先にしているテレビ（null なら「テレビに映す」はオフ） */
    @Volatile
    var target: Target? = null

    /** 1 つの指示を送って、返事を受け取る（通信するので UI スレッドで呼ばない） */
    fun request(host: String, port: Int, line: String, connectTimeoutMs: Int = 3000, readTimeoutMs: Int = 20000): CastProtocol.Response =
        exchange(host, port, line, connectTimeoutMs, readTimeoutMs).first

    /** 返事と、この接続でのタブレット側のアドレス */
    private fun exchange(host: String, port: Int, line: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<CastProtocol.Response, String?> {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            s.soTimeout = readTimeoutMs
            CastProtocol.writeLine(s.getOutputStream(), line)
            val resp = CastProtocol.readLine(s.getInputStream()) ?: throw IOException("テレビから返事がありませんでした")
            return CastProtocol.parseResponse(resp) to s.localAddress?.hostAddress
        }
    }

    fun hello(host: String, port: Int = CastProtocol.PORT, connectTimeoutMs: Int = 600): Target? = try {
        val (r, local) = exchange(host, port, CastProtocol.encode("hello"), connectTimeoutMs, 3000)
        if (r.ok) Target(host, port, r.first("name")?.takeIf { it.isNotBlank() } ?: host, local) else null
    } catch (ignored: Exception) {
        null
    }

    /**
     * 同じ Wi-Fi の中で、おうちアルバムを開いているテレビを探す。
     * 前回使ったテレビがあれば先に確かめ、なければ家のネットワーク（/24）を順に確かめる。
     */
    fun discover(lastHost: String?): List<Target> {
        if (!lastHost.isNullOrBlank()) hello(lastHost)?.let { return listOf(it) }
        val local = Nas.localIPv4() ?: return emptyList()
        val parts = local.hostAddress?.split('.') ?: return emptyList()
        if (parts.size != 4) return emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
        val self = local.hostAddress
        val pool = Executors.newFixedThreadPool(48)
        try {
            val tasks = (1..254).map { "$prefix$it" }.filter { it != self }.map { ip -> Callable { hello(ip, CastProtocol.PORT, 500) } }
            return pool.invokeAll(tasks, 15, TimeUnit.SECONDS)
                .mapNotNull { f -> try { f.get() } catch (ignored: Exception) { null } }
                .sortedBy { it.name }
        } finally {
            pool.shutdownNow()
        }
    }

    /** 送れなかった理由（テレビのアプリが閉じられたかどうか） */
    fun isGone(e: Throwable): Boolean = e is ConnectException || e is SocketTimeoutException || e.cause is ConnectException

    fun describe(e: Throwable): String = if (isGone(e)) {
        "テレビの「おうちアルバム」が閉じられたか、テレビが同じ Wi-Fi にいないようです。"
    } else {
        e.message ?: e.javaClass.simpleName
    }
}
