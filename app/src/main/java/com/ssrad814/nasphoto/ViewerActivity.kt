package com.ssrad814.nasphoto

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 写真・動画の全画面表示（左右で前後、▶❚❚でスライドショー） */
class ViewerActivity : Activity(), CastReceiver.Listener {

    companion object {
        const val EXTRA_INDEX = "index"

        /** テレビ側：タブレットから動画を送られたときは、すぐ再生する */
        const val EXTRA_AUTOPLAY = "autoplay"
    }

    private lateinit var image: ImageView
    private lateinit var playerView: PlayerView
    private lateinit var progress: ProgressBar
    private lateinit var centerMsg: TextView
    private lateinit var badge: TextView
    private lateinit var info: View
    private lateinit var infoTitle: TextView
    private lateinit var infoSub: TextView

    private var items: List<Entry> = emptyList()

    @Volatile
    private var index = 0
    private var player: ExoPlayer? = null
    private var slideshow = false
    private var token = 0
    private var consumedKeyCode = -1
    private var screenW = 1920
    private var screenH = 1080
    private var isTv = true
    private lateinit var touchBar: View
    private lateinit var btnSlideshow: Button
    private lateinit var btnCast: Button
    private lateinit var gestures: GestureDetector

    // 「テレビに映す」（タブレット側）
    private var castShare = ""
    private var castFolder: List<String> = emptyList()

    @Volatile
    private var castSeq = 0
    private val castWorker = Executors.newSingleThreadExecutor()
    private val castSend = Runnable { sendCurrentToTv() }

    // テレビの再生バー（タブレット側）
    private lateinit var castBar: View
    private lateinit var castSeek: SeekBar
    private lateinit var castTime: TextView
    private lateinit var castDur: TextView
    private lateinit var castPlay: Button
    private var castDurationMs = 0L
    private var userSeeking = false
    private var castStatusSupported = true
    private var pollBusy = false
    private val castPoller = Executors.newSingleThreadExecutor()
    private val pollTick = object : Runnable {
        override fun run() {
            pollTvStatus()
            handler.postDelayed(this, 1000)
        }
    }

    // テレビ側：タブレットの再生バー用に、再生状態を知らせる
    private val statusTick = object : Runnable {
        override fun run() {
            val e = items.getOrNull(index)
            val p = player
            CastReceiver.publishStatus(
                this@ViewerActivity,
                if (e == null) null else CastStatus(
                    name = e.name,
                    video = e.kind == Kind.VIDEO,
                    positionMs = p?.currentPosition ?: 0,
                    durationMs = p?.duration?.takeIf { it > 0 } ?: 0,
                    playing = p?.isPlaying == true,
                ),
            )
            handler.postDelayed(this, 500)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val loader = Executors.newFixedThreadPool(2)
    private val loading = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private val cache = object : LruCache<String, Bitmap>(
        (min(Runtime.getRuntime().maxMemory() / 4, 96L * 1024 * 1024) / 1024).toInt(),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val dateFormat = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN)

    private val hideInfo = Runnable { info.animate().alpha(0f).setDuration(300).start() }
    private val hideTouchBar = Runnable { touchBar.visibility = View.GONE }
    private val hideBadge = Runnable { badge.visibility = View.GONE }
    private val hideCenter = Runnable { centerMsg.visibility = View.GONE }
    private val nextSlide = Runnable { if (slideshow) advanceSlideshow() }

    /** 動画のときに表示するサムネイル（ポスター） */
    private val posterTarget = object : Thumbs.Target {
        override val boundKey: String?
            get() = items.getOrNull(index)?.takeIf { it.kind == Kind.VIDEO }?.key

        override fun onThumb(key: String, bmp: Bitmap?, final: Boolean) {
            if (bmp != null && key == boundKey && player == null) image.setImageBitmap(bmp)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thumbs.init(applicationContext)
        setContentView(R.layout.activity_viewer)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        image = findViewById(R.id.image)
        playerView = findViewById(R.id.player)
        progress = findViewById(R.id.progress)
        centerMsg = findViewById(R.id.center_msg)
        badge = findViewById(R.id.badge)
        info = findViewById(R.id.info)
        infoTitle = findViewById(R.id.info_title)
        infoSub = findViewById(R.id.info_sub)

        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        playerView.setShowShuffleButton(false)
        playerView.setShowSubtitleButton(false)
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        playerView.setControllerShowTimeoutMs(3000)

        val dm = resources.displayMetrics
        isTv = Device.isTv(this)
        screenW = max(dm.widthPixels, dm.heightPixels).coerceAtLeast(640)
        screenH = min(dm.widthPixels, dm.heightPixels).coerceAtLeast(360)
        if (!isTv) {
            // タブレットは縦横どちらにも回せるので、長い辺の正方形に収まる大きさで読む
            screenH = screenW
        }
        setupTouch()

        items = Session.items
        castShare = Session.share
        castFolder = Session.folder
        if (items.isEmpty()) {
            finish()
            return
        }
        show(intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, items.size - 1))
        if (intent.getBooleanExtra(EXTRA_AUTOPLAY, false) && items.getOrNull(index)?.kind == Kind.VIDEO) playVideo()
    }

    override fun onStart() {
        super.onStart()
        // テレビでは、表示中もタブレットからの「テレビに映す」を受け付ける
        CastReceiver.acquire(this)
        if (isTv) {
            CastReceiver.listener = this
            handler.removeCallbacks(statusTick)
            handler.post(statusTick)
        }
        if (::castBar.isInitialized) updateCastBar()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(statusTick)
        handler.removeCallbacks(pollTick)
        CastReceiver.clearStatus(this)
        stopSlideshow()
        stopVideo()
        if (CastReceiver.listener === this) CastReceiver.listener = null
        CastReceiver.release(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        loader.shutdownNow()
        castPoller.shutdownNow()
        castWorker.shutdown() // 送りかけの指示（「終わる」など）は送り切る
        cache.evictAll()
    }

    // ---- 表示 ----

    private fun show(i: Int) {
        if (items.isEmpty()) return
        index = i.coerceIn(0, items.size - 1)
        stopVideo()
        handler.removeCallbacks(nextSlide)
        val t = ++token
        val e = items[index]
        centerMsg.visibility = View.GONE
        updateInfo(e)
        when (e.kind) {
            Kind.IMAGE -> {
                val full = cache.get(e.key)
                if (full != null) {
                    progress.visibility = View.GONE
                    image.setImageBitmap(full)
                    onImageShown()
                } else {
                    // 高画質が読み込めるまでは、サムネイルを仮に表示
                    image.setImageBitmap(Thumbs.cached(e.key))
                    progress.visibility = View.VISIBLE
                    loadFull(e) { bmp ->
                        if (t != token) return@loadFull
                        progress.visibility = View.GONE
                        if (bmp != null) {
                            image.setImageBitmap(bmp)
                        } else {
                            val hint = if (e.isHeif) "\n（HEIC 形式はこの Fire TV では表示できない場合があります）" else ""
                            showCenter("この写真は表示できませんでした。$hint", 0)
                        }
                        onImageShown()
                    }
                }
                prefetch(index + 1)
                prefetch(index - 1)
            }
            Kind.VIDEO -> {
                progress.visibility = View.GONE
                val poster = Thumbs.cached(e.key)
                image.setImageBitmap(poster)
                if (poster == null) Thumbs.request(e, posterTarget)
                if (casting()) {
                    // テレビに映している間は、タブレットでは再生しない（音が二重になるため）
                    if (slideshow) {
                        advanceSlideshow()
                        return
                    }
                    showCenter("📺 テレビで再生します\nタップで一時停止／再生", 0)
                } else if (slideshow) {
                    if (Prefs.slideshowVideos(this)) playVideo() else advanceSlideshow()
                } else {
                    showCenter(playHint(), 0)
                }
                prefetch(index + 1)
            }
            Kind.FOLDER -> {}
        }
        if (casting()) {
            // 続けてめくったときは、最後に止まった写真だけを送る
            handler.removeCallbacks(castSend)
            handler.postDelayed(castSend, 250)
        }
        if (::castBar.isInitialized) updateCastBar()
    }

    private fun updateInfo(e: Entry) {
        infoTitle.text = e.name
        val parts = ArrayList<String>()
        parts.add("${index + 1} / ${items.size}")
        if (e.modified > 0) parts.add(dateFormat.format(Date(e.modified)))
        if (e.size > 0) parts.add(String.format(Locale.JAPAN, "%.1f MB", e.size / 1024.0 / 1024.0))
        CastSender.target?.takeIf { !isTv }?.let { parts.add("📺 ${it.name} に表示中") }
        infoSub.text = parts.joinToString("　　")
        showInfo(if (slideshow) 1500L else 3500L)
    }

    private fun showInfo(durationMs: Long = 3500L) {
        handler.removeCallbacks(hideInfo)
        info.animate().cancel()
        info.alpha = 1f
        handler.postDelayed(hideInfo, durationMs)
    }

    private fun showCenter(text: String, autoHideMs: Long) {
        handler.removeCallbacks(hideCenter)
        centerMsg.text = text
        centerMsg.visibility = View.VISIBLE
        if (autoHideMs > 0) handler.postDelayed(hideCenter, autoHideMs)
    }

    private fun showBadge(text: String) {
        handler.removeCallbacks(hideBadge)
        badge.text = text
        badge.visibility = View.VISIBLE
        handler.postDelayed(hideBadge, 3000)
    }

    private fun onImageShown() {
        if (slideshow) {
            handler.removeCallbacks(nextSlide)
            handler.postDelayed(nextSlide, Prefs.slideshowSec(this) * 1000L)
        }
    }

    // ---- 写真の読み込み（全画面用） ----

    private fun loadFull(e: Entry, cb: ((Bitmap?) -> Unit)?) {
        cache.get(e.key)?.let {
            cb?.invoke(it)
            return
        }
        val waiting = loading[e.key]
        if (waiting != null) {
            if (cb != null) waiting.add(cb)
            return
        }
        val list = ArrayList<(Bitmap?) -> Unit>()
        if (cb != null) list.add(cb)
        loading[e.key] = list
        val myIndex = items.indexOf(e)
        val w = screenW
        val h = screenH
        loader.execute {
            // 先に進んでしまった写真は読み込まない（通信量の節約）
            val bmp: Bitmap? = if (abs(myIndex - index) > 2) {
                null
            } else {
                try {
                    val bytes = readAllBytes(e.file, e.size)
                    Images.decode(bytes, e.isHeif, w, h, crop = false)?.let { Images.scaleToFit(it, w, h) }
                } catch (t: Throwable) {
                    null
                }
            }
            runOnUiThread {
                if (bmp != null) cache.put(e.key, bmp)
                val cbs = loading.remove(e.key)
                cbs?.forEach { it(bmp) }
            }
        }
    }

    private fun prefetch(i: Int) {
        val e = items.getOrNull(i) ?: return
        if (e.kind == Kind.IMAGE) loadFull(e, null)
    }

    // ---- 動画 ----

    private fun playVideo() {
        val e = items.getOrNull(index) ?: return
        if (e.kind != Kind.VIDEO) return
        stopVideo()
        handler.removeCallbacks(hideCenter)
        centerMsg.visibility = View.GONE
        val uri = Uri.Builder().scheme("nas").authority("media").appendPath(e.name).build()
        val factory = DataSource.Factory { SmbDataSource(e.file, e.size, uri) }
        val source = ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri))
        val p = ExoPlayer.Builder(this)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                // プレーヤーのコールバック内で解放しないよう、いったん後回しにする
                if (playbackState == Player.STATE_ENDED) handler.post { if (player === p) onVideoEnded() }
            }

            override fun onPlayerError(error: PlaybackException) {
                handler.post { if (player === p) onVideoError(error) }
            }

            override fun onTracksChanged(tracks: Tracks) {
                // 映像はあるのに、この端末で再生できる形式がない（古いデジカメの MJPEG など）
                if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) {
                    handler.post { if (player === p) onUnsupportedVideo() }
                }
            }
        })
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        player = p
        playerView.player = p
        playerView.visibility = View.VISIBLE
        image.visibility = View.INVISIBLE
        info.alpha = 0f
        playerView.requestFocus()
    }

    private fun stopVideo() {
        val p = player ?: return
        player = null
        playerView.player = null
        try {
            p.release()
        } catch (ignored: Exception) {
        }
        playerView.visibility = View.GONE
        image.visibility = View.VISIBLE
    }

    private fun onVideoEnded() {
        if (slideshow) {
            advanceSlideshow()
        } else {
            stopVideo()
            showCenter(if (isTv) "▶  もう一度見るには決定ボタン" else "▶  タップでもう一度再生", 0)
        }
    }

    private fun onUnsupportedVideo() {
        stopVideo()
        showCenter("この動画の形式（コーデック）は Fire TV で再生できません。", 0)
        if (slideshow) {
            handler.removeCallbacks(nextSlide)
            handler.postDelayed(nextSlide, 3000)
        }
    }

    private fun onVideoError(error: PlaybackException) {
        stopVideo()
        val reason = when (error.errorCode / 1000) {
            4 -> "この動画の形式（コーデック）は Fire TV で再生できません。"
            3 -> "この動画ファイルの形式を読み取れませんでした。"
            2 -> "NAS から読み込めませんでした。"
            else -> "再生できませんでした。"
        }
        showCenter("$reason\n（${error.errorCodeName}）", 0)
        if (slideshow) {
            handler.removeCallbacks(nextSlide)
            handler.postDelayed(nextSlide, 3000)
        }
    }

    // ---- スライドショー ----

    private fun toggleSlideshow() {
        if (slideshow) {
            stopSlideshow()
            showBadge("スライドショーを止めました")
        } else {
            startSlideshow()
        }
    }

    private fun startSlideshow() {
        slideshow = true
        val sec = Prefs.slideshowSec(this)
        showBadge(if (isTv) "スライドショー（${sec}秒ごと）　▶❚❚ / 戻る で停止" else "スライドショー（${sec}秒ごと）　画面タップ → 停止ボタン")
        updateSlideshowButton()
        val e = items.getOrNull(index)
        if (e == null || e.kind == Kind.VIDEO) {
            if (e != null && Prefs.slideshowVideos(this)) playVideo() else advanceSlideshow()
        } else {
            onImageShown()
        }
    }

    private fun stopSlideshow() {
        slideshow = false
        handler.removeCallbacks(nextSlide)
        updateSlideshowButton()
    }

    /** 次の写真へ（最後まで行ったら最初に戻る） */
    private fun advanceSlideshow() {
        val n = items.size
        val withVideos = Prefs.slideshowVideos(this)
        for (step in 1..n) {
            val j = (index + step) % n
            val e = items[j]
            if (e.kind == Kind.IMAGE || (withVideos && e.kind == Kind.VIDEO)) {
                show(j)
                return
            }
        }
        stopSlideshow()
        showBadge("スライドショーで表示できる写真がありません")
    }

    private fun navigate(delta: Int) {
        val j = index + delta
        if (j < 0) {
            showCenter("最初の写真です", 1200)
            return
        }
        if (j >= items.size) {
            showCenter("最後の写真です", 1200)
            return
        }
        show(j)
    }

    // ---- タッチ操作（Fire タブレット） ----

    private fun playHint() = if (isTv) "▶  決定ボタンで再生" else "▶  タップで再生"

    private fun setupTouch() {
        touchBar = findViewById(R.id.touch_bar)
        btnSlideshow = findViewById(R.id.btn_slideshow)
        findViewById<Button>(R.id.btn_prev).setOnClickListener { navigate(-1); showTouchBar() }
        findViewById<Button>(R.id.btn_next).setOnClickListener { navigate(+1); showTouchBar() }
        btnSlideshow.setOnClickListener {
            toggleSlideshow()
            showTouchBar()
        }
        btnCast = findViewById(R.id.btn_cast)
        btnCast.setOnClickListener { onCastButton() }
        setupCastBar()
        // 動画をタブレットで再生しているときも、操作パネルと一緒に「📺 テレビ」などのボタンを出す
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { v ->
                if (player == null) return@ControllerVisibilityListener
                if (v == View.VISIBLE) {
                    showTouchBar()
                } else {
                    handler.removeCallbacks(hideTouchBar)
                    touchBar.visibility = View.GONE
                }
            },
        )
        val density = resources.displayMetrics.density
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > abs(dy) * 1.5f && abs(dx) > 60 * density) {
                    // 左へはらう → 次の写真、右へはらう → 前の写真
                    navigate(if (dx < 0) +1 else -1)
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val current = items.getOrNull(index)
                if (current?.kind == Kind.VIDEO && casting()) {
                    sendToTv { CastProtocol.encode("toggle") }
                    showTouchBar()
                } else if (current?.kind == Kind.VIDEO) {
                    playVideo()
                } else {
                    showInfo()
                    showTouchBar()
                }
                return true
            }
        })
    }

    private fun showTouchBar() {
        if (isTv) return
        updateSlideshowButton()
        handler.removeCallbacks(hideTouchBar)
        touchBar.visibility = View.VISIBLE
        handler.postDelayed(hideTouchBar, 4000)
    }

    private fun updateSlideshowButton() {
        if (!::btnSlideshow.isInitialized) return
        btnSlideshow.text = if (slideshow) "❚❚ 停止" else "▶ スライドショー"
        if (::btnCast.isInitialized) btnCast.text = if (casting()) "📺 終了" else "📺 テレビ"
    }

    // ---- テレビに映す（タブレット側） ----

    private fun casting(): Boolean = !isTv && CastSender.target != null

    private fun onCastButton() {
        val t = CastSender.target
        if (t != null) {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("📺 ${t.name} に表示中")
                .setItems(arrayOf("テレビの表示を終わる", "このまま続ける")) { _, which ->
                    if (which == 0) stopCasting()
                }
                .show()
            return
        }
        showCenter("テレビを探しています…", 0)
        val last = Prefs.castLastHost(this)
        castWorker.execute {
            val found = CastSender.discover(last)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                centerMsg.visibility = View.GONE
                when (found.size) {
                    0 -> showCenter(
                        "テレビが見つかりませんでした。\n" +
                            "テレビで「おうちアルバム」を開いて、タブレットと同じ Wi-Fi につないでから、もう一度押してください。",
                        6000,
                    )
                    1 -> startCasting(found[0])
                    else -> AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("どのテレビに映しますか？")
                        .setItems(found.map { "${it.name}（${it.host}）" }.toTypedArray()) { _, which -> startCasting(found[which]) }
                        .show()
                }
            }
        }
    }

    private fun startCasting(t: CastSender.Target) {
        CastSender.target = t
        castStatusSupported = true
        Prefs.setCastLastHost(this, t.host)
        showBadge("📺 ${t.name} に映します")
        // いま表示している写真から送る（動画はタブレットでの再生を止めてテレビで再生）
        show(index)
        updateSlideshowButton()
    }

    private fun stopCasting() {
        sendToTv { CastProtocol.encode("stop") }
        try {
            castWorker.execute { CastRelayServer.stop() } // 中継もやめる（「終わる」を送ったあと）
        } catch (ignored: Exception) {
        }
        CastSender.target = null
        updateSlideshowButton()
        updateCastBar()
        showBadge("テレビの表示を終わりました")
        items.getOrNull(index)?.let { updateInfo(it) }
        if (items.getOrNull(index)?.kind == Kind.VIDEO) showCenter(playHint(), 0)
    }

    private fun sendCurrentToTv() {
        val e = items.getOrNull(index) ?: return
        if (!casting()) return
        val share = castShare
        val folder = castFolder
        val isVideo = e.kind == Kind.VIDEO
        val mySeq = ++castSeq
        sendToTv({ mySeq == castSeq }) { t ->
            // テレビが NAS に届かないとき用に、タブレットから読めるアドレスも付けて送る
            CastProtocol.show(
                share, folder, e.name, play = isVideo,
                relayUrl = relayUrlFor(t, e), video = isVideo, size = e.size, id = e.key,
            )
        }
    }

    /** このファイルをテレビがタブレットから読むためのアドレス（中継） */
    private fun relayUrlFor(t: CastSender.Target, e: Entry): String? {
        val local = t.localHost ?: return null
        return try {
            "http://$local:${CastRelayServer.ensureStarted()}${CastRelayServer.register(e)}"
        } catch (ex: Exception) {
            null
        }
    }

    /** 指示を送る。stillWanted が false になった（もっと新しい写真に移った）ら送らない */
    private fun sendToTv(stillWanted: () -> Boolean = { true }, makeLine: (CastSender.Target) -> String) {
        val t = CastSender.target ?: return
        try {
            castWorker.execute {
                if (!stillWanted()) return@execute
                val problem: Pair<String, Boolean>? = try {
                    val r = CastSender.request(t.host, t.port, makeLine(t))
                    if (r.ok) null else r.message to false
                } catch (ex: Exception) {
                    CastSender.describe(ex) to CastSender.isGone(ex)
                }
                if (problem != null) {
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        if (problem.second && CastSender.target === t) {
                            CastSender.target = null
                            updateSlideshowButton()
                        }
                        showCenter("テレビに映せませんでした。\n${problem.first}", 6000)
                    }
                }
            }
        } catch (ignored: Exception) {
            // 画面を閉じたあと
        }
    }

    // ---- タブレットから「テレビに映す」を受けたとき（テレビ側） ----

    override fun onCastShow(items: List<Entry>, index: Int, play: Boolean) {
        stopSlideshow()
        this.items = items
        Session.items = items
        show(index)
        if (play && items.getOrNull(index)?.kind == Kind.VIDEO) playVideo()
    }

    override fun onCastRelay(item: CastRelayItem) {
        stopSlideshow()
        stopVideo()
        startActivity(CastRelayActivity.intent(this, item))
    }

    override fun onCastToggle() {
        val p = player
        if (p != null) {
            if (p.isPlaying) p.pause() else p.play()
            playerView.showController()
        } else if (items.getOrNull(index)?.kind == Kind.VIDEO) {
            playVideo()
        }
    }

    override fun onCastSeek(positionMs: Long) {
        val p = player ?: return
        p.seekTo(positionMs.coerceAtMost(p.duration.takeIf { it > 0 } ?: positionMs))
        playerView.showController()
    }

    override fun onCastStop() {
        stopSlideshow()
        stopVideo()
        Session.lastViewedKey = items.getOrNull(index)?.key
        finish()
    }

    // ---- テレビの再生バー（タブレット側） ----

    private fun setupCastBar() {
        castBar = findViewById(R.id.cast_bar)
        castSeek = findViewById(R.id.cast_seek)
        castTime = findViewById(R.id.cast_time)
        castDur = findViewById(R.id.cast_dur)
        castPlay = findViewById(R.id.cast_play)
        castSeek.max = 1000
        castPlay.setOnClickListener {
            sendToTv { CastProtocol.encode("toggle") }
            castPlay.text = if (castPlay.text.toString() == "❚❚") "▶" else "❚❚"
        }
        castSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(sb: SeekBar) {
                userSeeking = true
            }

            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && castDurationMs > 0) castTime.text = formatTime(progress * castDurationMs / 1000)
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                if (castDurationMs <= 0) return
                val ms = sb.progress * castDurationMs / 1000
                sendToTv { CastProtocol.encode("seek", listOf("ms" to ms.toString())) }
            }
        })
    }

    /** テレビに動画を映しているときだけ、画面の下に再生バーを出す */
    private fun updateCastBar() {
        val e = items.getOrNull(index)
        val show = casting() && e?.kind == Kind.VIDEO && castStatusSupported
        handler.removeCallbacks(pollTick)
        if (!show) {
            castBar.visibility = View.GONE
            return
        }
        if (castBar.visibility != View.VISIBLE) {
            castDurationMs = 0
            castSeek.progress = 0
            castSeek.isEnabled = false
            castTime.text = "0:00"
            castDur.text = "--:--"
            castPlay.text = "❚❚"
        }
        castBar.visibility = View.VISIBLE
        handler.postDelayed(pollTick, 600)
    }

    /** テレビに再生状態を聞いて、再生バーに出す */
    private fun pollTvStatus() {
        val t = CastSender.target ?: return
        val name = items.getOrNull(index)?.name ?: return
        if (pollBusy) return
        pollBusy = true
        try {
            castPoller.execute {
                val r = try {
                    CastSender.request(t.host, t.port, CastProtocol.encode("status"), 2000, 3000)
                } catch (ex: Exception) {
                    null
                }
                runOnUiThread {
                    pollBusy = false
                    if (isFinishing || r == null || !casting()) return@runOnUiThread
                    if (!r.ok) {
                        // テレビ側のおうちアルバムが古い（再生バーに対応していない）
                        castStatusSupported = false
                        updateCastBar()
                        return@runOnUiThread
                    }
                    val st = CastProtocol.parseStatus(r) ?: return@runOnUiThread
                    if (st.name == name) applyTvStatus(st)
                }
            }
        } catch (ex: Exception) {
            pollBusy = false
        }
    }

    private fun applyTvStatus(st: CastStatus) {
        if (st.downloadPct >= 0) {
            castSeek.isEnabled = false
            castTime.text = "📥 テレビに読み込み中 ${st.downloadPct}%"
            castDur.text = ""
            return
        }
        castDurationMs = st.durationMs
        castSeek.isEnabled = st.durationMs > 0
        castPlay.text = if (st.playing) "❚❚" else "▶"
        if (!userSeeking && st.durationMs > 0) {
            castSeek.progress = (st.positionMs * 1000 / st.durationMs).toInt().coerceIn(0, 1000)
            castTime.text = formatTime(st.positionMs)
        }
        castDur.text = if (st.durationMs > 0) formatTime(st.durationMs) else "--:--"
    }

    private fun formatTime(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) {
            String.format(Locale.JAPAN, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        } else {
            String.format(Locale.JAPAN, "%d:%02d", s / 60, s % 60)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // 動画再生中は、プレーヤー自身の操作パネルに任せる
        if (player == null && ::gestures.isInitialized) {
            // 画面上のボタンを押したときは、スワイプ・タップの判定をしない
            val onBar = (touchBar.visibility == View.VISIBLE && isInside(touchBar, ev)) ||
                (::castBar.isInitialized && castBar.visibility == View.VISIBLE && isInside(castBar, ev))
            if (!onBar) gestures.onTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isInside(v: View, ev: MotionEvent): Boolean {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val x = ev.rawX
        val y = ev.rawY
        return x >= loc[0] && x <= loc[0] + v.width && y >= loc[1] && y <= loc[1] + v.height
    }

    // ---- リモコン操作 ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)

        // 直前に自分で処理したキーの「離した」イベントは捨てる
        if (event.action == KeyEvent.ACTION_UP && code == consumedKeyCode) {
            consumedKeyCode = -1
            return true
        }

        val p = player
        if (p != null) {
            // 動画再生中：操作パネルが出ていないときは ←→ で10秒移動、決定で一時停止/再生
            if (event.action == KeyEvent.ACTION_DOWN && !playerView.isControllerFullyVisible) {
                val handled = when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { p.seekBack(); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { p.seekForward(); true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (p.isPlaying) p.pause() else p.play()
                        true
                    }
                    else -> false
                }
                if (handled) {
                    consumedKeyCode = code
                    playerView.showController()
                    return true
                }
            }
            return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
        }

        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        val current = items.getOrNull(index)
        val handled = when (code) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                navigate(+1)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                navigate(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (current?.kind == Kind.VIDEO) playVideo() else showInfo()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MENU -> {
                if (current?.kind == Kind.VIDEO && !slideshow && code != KeyEvent.KEYCODE_MENU) playVideo() else toggleSlideshow()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                showInfo()
                true
            }
            else -> false
        }
        if (handled) {
            consumedKeyCode = code
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (slideshow) {
            stopSlideshow()
            stopVideo()
            showBadge("スライドショーを止めました")
            return
        }
        if (player != null) {
            stopVideo()
            showCenter(playHint(), 0)
            return
        }
        Session.lastViewedKey = items.getOrNull(index)?.key
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }
}
