package com.ssrad814.nasphoto

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * テレビ側：タブレットから中継された写真・動画を表示する画面。
 * （テレビが NAS に届かないとき。たとえば別の家の古い Fire TV Stick）
 * 操作はタブレットから。テレビのリモコンでも 決定＝一時停止／再生、戻る＝終わる。
 */
class CastRelayActivity : Activity(), CastReceiver.Listener {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"
        const val EXTRA_VIDEO = "video"
        const val EXTRA_PLAY = "play"
        const val EXTRA_SIZE = "size"
        const val EXTRA_ID = "id"

        fun intent(a: Activity, item: CastRelayItem): Intent =
            Intent(a, CastRelayActivity::class.java)
                .putExtra(EXTRA_URL, item.url)
                .putExtra(EXTRA_NAME, item.name)
                .putExtra(EXTRA_VIDEO, item.video)
                .putExtra(EXTRA_PLAY, item.play)
                .putExtra(EXTRA_SIZE, item.size)
                .putExtra(EXTRA_ID, item.id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private lateinit var image: ImageView
    private lateinit var playerView: PlayerView
    private lateinit var progress: ProgressBar
    private lateinit var centerMsg: TextView
    private lateinit var info: View
    private lateinit var infoTitle: TextView
    private lateinit var infoSub: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private var player: ExoPlayer? = null
    private var token = 0
    private var url = ""
    private var name = ""
    private var video = false
    private var item: CastRelayItem? = null

    // 動画の先読み（テレビに丸ごと読み込んでから再生する）
    @Volatile
    private var dlToken = 0
    private var downloading = false
    private var playWhenDownloaded = false
    private var downloadPct = -1

    // タブレットの再生バー用に、再生状態を知らせる
    private val statusTick = object : Runnable {
        override fun run() {
            publishStatus()
            handler.postDelayed(this, 500)
        }
    }

    private fun publishStatus() {
        val p = player
        CastReceiver.publishStatus(
            this,
            CastStatus(
                name = name,
                video = video,
                positionMs = p?.currentPosition ?: 0,
                durationMs = p?.duration?.takeIf { it > 0 } ?: 0,
                playing = p?.isPlaying == true,
                downloadPct = if (downloading) downloadPct.coerceAtLeast(0) else -1,
            ),
        )
    }
    private var screenW = 1920
    private var screenH = 1080

    private val hideInfo = Runnable { info.animate().alpha(0f).setDuration(300).start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        image = findViewById(R.id.image)
        playerView = findViewById(R.id.player)
        progress = findViewById(R.id.progress)
        centerMsg = findViewById(R.id.center_msg)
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
        screenW = max(dm.widthPixels, dm.heightPixels).coerceAtLeast(640)
        screenH = min(dm.widthPixels, dm.heightPixels).coerceAtLeast(360)
        load(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        load(intent)
    }

    override fun onStart() {
        super.onStart()
        CastReceiver.acquire(this)
        if (Device.isTv(this)) CastReceiver.listener = this
        handler.removeCallbacks(statusTick)
        handler.post(statusTick)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(statusTick)
        CastReceiver.clearStatus(this)
        stopVideo()
        if (CastReceiver.listener === this) CastReceiver.listener = null
        CastReceiver.release(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        dlToken++ // 読み込み途中なら止める
        handler.removeCallbacksAndMessages(null)
        loader.shutdownNow()
        stopVideo()
        // 画面を閉じたら、テレビに読み込んだ動画は消す
        val ctx = applicationContext
        val id = item?.id ?: ""
        if (id.isNotEmpty()) Thread { RelayVideoCache.delete(ctx, id) }.start()
    }

    private fun load(i: Intent) {
        val u = i.getStringExtra(EXTRA_URL) ?: return
        show(
            CastRelayItem(
                url = u,
                name = i.getStringExtra(EXTRA_NAME) ?: "",
                video = i.getBooleanExtra(EXTRA_VIDEO, false),
                play = i.getBooleanExtra(EXTRA_PLAY, false),
                size = i.getLongExtra(EXTRA_SIZE, 0),
                id = i.getStringExtra(EXTRA_ID) ?: "",
            ),
        )
    }

    private fun show(it: CastRelayItem) {
        val u = it.url
        val n = it.name
        // 別のものに移ったら、前の動画（読み込んだもの・読み込み途中のもの）は消す
        item?.let { prev -> if (prev.id.isNotEmpty() && prev.id != it.id) RelayVideoCache.delete(this, prev.id) }
        item = it
        url = u
        name = n
        video = it.video
        val t = ++token
        dlToken++
        downloading = false
        stopVideo()
        centerMsg.visibility = View.GONE
        infoTitle.text = n
        infoSub.text = "📱 タブレットから表示しています"
        showInfo()
        if (it.video) {
            progress.visibility = View.GONE
            image.setImageBitmap(null)
            if (canPrepare(it)) {
                prepareThenPlay(it, it.play)
            } else if (it.play) {
                playVideo()
            } else {
                showCenter("▶  決定ボタンで再生")
            }
            return
        }
        progress.visibility = View.VISIBLE
        val w = screenW
        val h = screenH
        val heif = n.substringAfterLast('.', "").lowercase().let { it == "heic" || it == "heif" }
        loader.execute {
            var problem: String? = null
            val bmp: Bitmap? = try {
                val bytes = CastRelay.download(u)
                Images.decode(bytes, heif, w, h, crop = false)?.let { Images.scaleToFit(it, w, h) }
            } catch (e: Throwable) {
                problem = "タブレットから読み込めませんでした。"
                null
            }
            runOnUiThread {
                if (t != token || isFinishing) return@runOnUiThread
                progress.visibility = View.GONE
                if (bmp != null) {
                    image.setImageBitmap(bmp)
                } else {
                    image.setImageBitmap(null)
                    showCenter(
                        problem ?: if (heif && Build.VERSION.SDK_INT < 28) {
                            "iPhone の写真（HEIC 形式）は、このテレビでは表示できません。"
                        } else {
                            "この写真は表示できませんでした。"
                        },
                    )
                }
            }
        }
    }

    // ---- 動画の先読み ----

    /** テレビに丸ごと読み込んでから再生できるか（大きさが分かり、空き容量に余裕があるとき） */
    private fun canPrepare(it: CastRelayItem): Boolean =
        it.size > 0 && it.id.isNotEmpty() && RelayVideoCache.canStore(this, it.size)

    /**
     * 回線が不安定でも止まらないように、動画をテレビに丸ごと読み込んでから再生する。
     * 読み込み中は進み具合と残り時間を出す。決定ボタン（タブレットのタップ）で待たずに再生もできる。
     */
    private fun prepareThenPlay(it: CastRelayItem, play: Boolean) {
        val done = RelayVideoCache.done(this, it.id)
        if (done.exists() && done.length() == it.size) {
            done.setLastModified(System.currentTimeMillis())
            if (play) playFile(done) else showCenter("▶  決定ボタンで再生")
            return
        }
        val part = RelayVideoCache.part(this, it.id)
        val t = ++dlToken
        downloading = true
        downloadPct = 0
        playWhenDownloaded = play
        progress.visibility = View.VISIBLE
        showCenter("📥 テレビに読み込んでいます…")
        val size = it.size
        val u = it.url
        val id = it.id
        loader.execute {
            RelayVideoCache.keepOnly(this, id)
            val startBytes = if (part.exists()) part.length() else 0L
            val startAt = SystemClock.elapsedRealtime()
            var lastUi = 0L
            var problem: Throwable? = null
            val ok = try {
                CastRelay.downloadTo(u, part, size) { got ->
                    if (t != dlToken) return@downloadTo false
                    val now = SystemClock.elapsedRealtime()
                    downloadPct = (got * 100 / size).toInt()
                    if (now - lastUi >= 500) {
                        lastUi = now
                        val text = progressText(got, size, got - startBytes, now - startAt)
                        runOnUiThread { if (t == dlToken) showCenter(text) }
                    }
                    true
                }
            } catch (e: Throwable) {
                problem = e
                false
            }
            if (ok && t == dlToken) {
                if (done.exists()) done.delete()
                if (!part.renameTo(done)) part.copyTo(done, overwrite = true).also { part.delete() }
            }
            runOnUiThread {
                if (t != dlToken || isFinishing) return@runOnUiThread
                downloading = false
                progress.visibility = View.GONE
                when {
                    ok && playWhenDownloaded -> playFile(done)
                    ok -> showCenter("▶  読み込みました。決定ボタンで再生")
                    else -> showCenter(
                        "動画をテレビに読み込めませんでした。\n決定ボタンで、読み込みながら再生します。" +
                            (problem?.message?.let { m -> "\n（$m）" } ?: ""),
                    )
                }
            }
        }
    }

    private fun progressText(got: Long, size: Long, gotNow: Long, elapsedMs: Long): String {
        val pct = (got * 100 / size).coerceIn(0, 100)
        val sb = StringBuilder("📥 テレビに読み込んでいます　$pct%")
        if (elapsedMs >= 1500 && gotNow > 0) {
            val rate = gotNow * 1000.0 / elapsedMs // バイト／秒
            val left = ((size - got) / rate).toLong()
            sb.append("\n読み終わると再生します（あと約 ")
            sb.append(if (left >= 60) "${left / 60} 分 ${left % 60} 秒" else "$left 秒").append("）")
            sb.append(String.format(Locale.JAPAN, "\n%.1f Mbps", rate * 8 / 1_000_000))
        }
        sb.append("\n\n決定ボタンで、待たずに再生（途中で止まることがあります）")
        return sb.toString()
    }

    /** 読み込みを待たずに、読みながら再生する */
    private fun streamNow() {
        dlToken++
        downloading = false
        progress.visibility = View.GONE
        playVideo()
    }

    private fun playFile(f: File) {
        startPlayer(ProgressiveMediaSource.Factory(DefaultDataSource.Factory(this)).createMediaSource(MediaItem.fromUri(Uri.fromFile(f))), streaming = false)
    }

    private fun showInfo() {
        handler.removeCallbacks(hideInfo)
        info.animate().cancel()
        info.alpha = 1f
        handler.postDelayed(hideInfo, 3500)
    }

    private fun showCenter(text: String) {
        centerMsg.text = text
        centerMsg.visibility = View.VISIBLE
    }

    /** 読みながら再生する（大きすぎて先読みできないとき・待たずに見たいとき） */
    private fun playVideo() {
        val factory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(20000)
        startPlayer(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(url)), streaming = true)
    }

    private fun startPlayer(source: MediaSource, streaming: Boolean) {
        stopVideo()
        centerMsg.visibility = View.GONE
        // 読みながら再生するときは、「止まっては動いて」を細かく繰り返さないよう、再生前・再開前に多めにためる
        val p = if (streaming) {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 120_000, 6_000, 15_000)
                .setTargetBufferBytes(64 * 1024 * 1024)
                .build()
            ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        } else {
            ExoPlayer.Builder(this).build()
        }
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    handler.post {
                        if (player === p) {
                            stopVideo()
                            // 見終わったら、テレビに読み込んだ動画は消す（もう一度見るときは読み込み直す）
                            item?.id?.let { id -> RelayVideoCache.delete(this@CastRelayActivity, id) }
                            showCenter("▶  もう一度見るには決定ボタン")
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handler.post {
                    if (player !== p) return@post
                    stopVideo()
                    val reason = when (error.errorCode / 1000) {
                        4 -> "この動画の形式は、このテレビでは再生できません。"
                        3 -> "この動画ファイルの形式を読み取れませんでした。"
                        2 -> "タブレットから読み込めませんでした。"
                        else -> "再生できませんでした。"
                    }
                    showCenter("$reason\n（${error.errorCodeName}）")
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) {
                    handler.post {
                        if (player === p) {
                            stopVideo()
                            showCenter("この動画の形式（4K など）は、このテレビでは再生できません。")
                        }
                    }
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

    private fun togglePlay() {
        val p = player
        val it = item
        if (p != null) {
            if (p.isPlaying) p.pause() else p.play()
            playerView.showController()
        } else if (downloading) {
            streamNow()
        } else if (video && it != null) {
            val done = if (it.id.isNotEmpty()) RelayVideoCache.done(this, it.id) else null
            when {
                done != null && done.exists() && done.length() == it.size -> playFile(done)
                canPrepare(it) && !RelayVideoCache.part(this, it.id).exists() -> prepareThenPlay(it, true)
                else -> playVideo()
            }
        }
    }

    // ---- タブレットからの指示 ----

    override fun onCastRelay(item: CastRelayItem) = show(item)

    override fun onCastShow(items: List<Entry>, index: Int, play: Boolean) {
        // テレビが NAS に届くようになった → いつもの表示画面で
        Session.items = items
        startActivity(
            Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_INDEX, index)
                .putExtra(ViewerActivity.EXTRA_AUTOPLAY, play),
        )
        finish()
    }

    override fun onCastToggle() = togglePlay()

    override fun onCastSeek(positionMs: Long) {
        val p = player ?: return
        p.seekTo(positionMs.coerceAtMost(p.duration.takeIf { it > 0 } ?: positionMs))
        playerView.showController()
    }

    override fun onCastStop() {
        stopVideo()
        finish()
    }

    // ---- リモコン ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isSelect = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
            code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        if (isSelect && (player == null || !playerView.isControllerFullyVisible)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (video) togglePlay() else showInfo()
            }
            return true
        }
        if (player != null && code != KeyEvent.KEYCODE_BACK) {
            return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
        }
        return super.dispatchKeyEvent(event)
    }
}
