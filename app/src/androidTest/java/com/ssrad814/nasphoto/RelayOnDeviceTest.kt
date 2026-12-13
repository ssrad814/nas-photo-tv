package com.ssrad814.nasphoto

import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「テレビに映す」の中継を、エミュレーター上で確かめる。
 * タブレット役：NAS（テスト用 Samba）から読んで中継サーバーで配る
 * テレビ役：http で受け取って写真を表示・動画を再生する（古い Fire TV = Android 5.1 でも）
 */
@RunWith(AndroidJUnit4::class)
class RelayOnDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val host = InstrumentationRegistry.getArguments().getString("smbHost") ?: "10.0.2.2"
    private lateinit var entries: Map<String, Entry>
    private var port = 0

    @Before
    fun setUp() {
        val (_, list) = Nas.openRoot(NasConfig(host, "pub", "media", "", ""), Prefs.SORT_NAME_ASC, useShared = false)
        entries = list.associateBy { it.name }
        port = CastRelayServer.ensureStarted()
        Log.i(TAG, "API ${Build.VERSION.SDK_INT} relay port=$port files=${entries.keys}")
    }

    @After
    fun tearDown() {
        CastRelayServer.stop()
    }

    private fun relayUrl(name: String): String {
        val e = entries[name] ?: throw AssertionError("$name がない: ${entries.keys}")
        return "http://127.0.0.1:$port" + CastRelayServer.register(e)
    }

    @Test
    fun photo_isTheSameBytesAndDecodes() {
        val e = entries["landscape_exif.jpg"]!!
        val viaRelay = CastRelay.download(relayUrl(e.name))
        assertArrayEquals(readAllBytes(e.file, e.size), viaRelay)
        assertNotNull("中継した写真を表示できる", Images.decode(viaRelay, false, 1920, 1080, crop = false))
    }

    /** ExoPlayer で http から再生 → 途中へシーク → 映像が実際に出るか（古い Android でも動く方法で数える） */
    private fun playViaHttp(name: String): String {
        val url = relayUrl(name)
        val done = CountDownLatch(1)
        val frames = AtomicInteger(0)
        var result = "時間切れ"
        var player: ExoPlayer? = null
        val ht = HandlerThread("frames").apply { start() }
        val texture = SurfaceTexture(0)
        texture.setOnFrameAvailableListener({ frames.incrementAndGet() }, Handler(ht.looper))
        val surface = Surface(texture)
        inst.runOnMainSync {
            val p = ExoPlayer.Builder(ctx).build()
            var stage = 0
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state != Player.STATE_READY) return
                    if (stage == 0) {
                        stage = 1
                        p.seekTo(p.duration / 2)
                    } else if (stage == 1) {
                        stage = 2
                        val v = p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                        val a = p.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
                        result = "ok video=$v audio=$a duration=${p.duration}"
                        done.countDown()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    result = "error ${error.errorCodeName}: ${error.cause}"
                    done.countDown()
                }
            })
            p.setVideoSurface(surface)
            val factory = DefaultHttpDataSource.Factory().setConnectTimeoutMs(8000).setReadTimeoutMs(20000)
            p.setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(url)))
            p.prepare()
            p.playWhenReady = true
            player = p
        }
        done.await(90, TimeUnit.SECONDS)
        Thread.sleep(1500)
        inst.runOnMainSync { player?.release() }
        surface.release()
        texture.release()
        ht.quitSafely()
        val r = "$result frames=${frames.get()}"
        Log.i(TAG, "relay play $name -> $r")
        return r
    }

    /**
     * H.264 の動画。古い Android（5.1）のエミュレーターはソフトウェア解読器が High プロファイルを解読できないので
     * Baseline 版で確かめる（中継の読み込み・シークの確認が目的。実機の Fire TV は専用の部品で解読する）
     */
    private val h264Clip: String get() = if (Build.VERSION.SDK_INT < 23) "clip_base.mp4" else "clip.mp4"

    @Test
    fun video_h264_mp4_playsAndSeeks() {
        // moov が後ろにある MP4 → 途中から読む（Range）ができないと再生できない
        val r = playViaHttp(h264Clip)
        assertTrue(r, r.startsWith("ok video=true audio=true") && !r.endsWith("frames=0"))
    }

    @Test
    fun video_hevc_mov() {
        val r = playViaHttp("clip_hevc.mov")
        assertTrue(r, r.startsWith("ok video=true") && !r.endsWith("frames=0"))
    }

    // ---- テレビ側の画面（CastRelayActivity） ----

    /** prepare=true：大きさと目印も渡す（テレビが先に丸ごと読み込んでから再生する） */
    private fun startRelayScreen(name: String, video: Boolean, prepare: Boolean = true): CastRelayActivity {
        val e = entries[name]!!
        val intent = Intent(ctx, CastRelayActivity::class.java)
            .putExtra(CastRelayActivity.EXTRA_URL, relayUrl(name))
            .putExtra(CastRelayActivity.EXTRA_NAME, name)
            .putExtra(CastRelayActivity.EXTRA_VIDEO, video)
            .putExtra(CastRelayActivity.EXTRA_PLAY, video)
            .putExtra(CastRelayActivity.EXTRA_SIZE, if (prepare) e.size else 0L)
            .putExtra(CastRelayActivity.EXTRA_ID, if (prepare) e.key else "")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val act = inst.startActivitySync(intent) as CastRelayActivity
        inst.waitForIdleSync()
        return act
    }

    private fun waitUntil(timeoutMs: Long, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            var ok = false
            inst.runOnMainSync { ok = check() }
            if (ok) return true
            Thread.sleep(200)
        }
        return false
    }

    @Test
    fun relayScreen_showsPhoto() {
        val act = startRelayScreen("portrait_exif.jpg", video = false)
        try {
            val shown = waitUntil(30_000) { act.findViewById<ImageView>(R.id.image).drawable != null }
            var msg = ""
            inst.runOnMainSync { msg = act.findViewById<TextView>(R.id.center_msg).let { if (it.visibility == View.VISIBLE) it.text.toString() else "" } }
            assertTrue("写真が表示される（メッセージ：$msg）", shown)
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    @Test
    fun relayScreen_playsVideo_andTogglesFromTablet() {
        val act = startRelayScreen(h264Clip, video = true)
        try {
            assertTrue("動画が再生される", waitUntil(30_000) { act.findViewById<View>(R.id.player).visibility == View.VISIBLE })
            Thread.sleep(3000)
            var msg = ""
            inst.runOnMainSync { msg = act.findViewById<TextView>(R.id.center_msg).let { if (it.visibility == View.VISIBLE) it.text.toString() else "" } }
            assertTrue("エラーが出ていない：$msg", msg.isEmpty())
            // タブレットからの「一時停止／再生」
            inst.runOnMainSync { act.onCastToggle() }
            inst.runOnMainSync { act.onCastToggle() }
            // 次の写真に切り替え（タブレットでめくった）
            inst.runOnMainSync { act.onCastRelay(CastRelayItem(relayUrl("landscape_exif.jpg"), "landscape_exif.jpg", video = false, play = false)) }
            assertTrue("写真に切り替わる", waitUntil(30_000) { act.findViewById<ImageView>(R.id.image).drawable != null && act.findViewById<View>(R.id.player).visibility != View.VISIBLE })
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    @Test
    fun relayScreen_downloadsFirst_thenPlaysFromTv() {
        val e = entries[h264Clip]!!
        // 前のテストで残ったものを消して、読み込みから確かめる
        RelayVideoCache.done(ctx, e.key).delete()
        RelayVideoCache.part(ctx, e.key).delete()
        val act = startRelayScreen(h264Clip, video = true, prepare = true)
        try {
            assertTrue("読み込み後に再生される", waitUntil(60_000) { act.findViewById<View>(R.id.player).visibility == View.VISIBLE })
            val saved = RelayVideoCache.done(ctx, e.key)
            assertTrue("テレビに丸ごと読み込まれている", saved.exists() && saved.length() == e.size)
            assertArrayEquals(readAllBytes(e.file, e.size), saved.readBytes())
            Thread.sleep(2000)
            var msg = ""
            inst.runOnMainSync { msg = act.findViewById<TextView>(R.id.center_msg).let { if (it.visibility == View.VISIBLE) it.text.toString() else "" } }
            assertTrue("エラーが出ていない：$msg", msg.isEmpty())
            // タブレットの再生バーで動かした位置へ（clip は 8 秒）
            inst.runOnMainSync { act.onCastSeek(5_000) }
            Thread.sleep(1500)
            val st = CastReceiver.status
            Log.i(TAG, "再生バーで移動したあと: pos=${st?.positionMs} dur=${st?.durationMs} playing=${st?.playing}")
            assertTrue("再生状態が出ている", st != null && st.video && st.name == e.name && st.durationMs > 0)
            assertTrue("位置が動いている（${st!!.positionMs}）", st.positionMs >= 4_000)
            // 見終わったら、テレビに読み込んだ動画は消える
            assertTrue("最後まで再生される", waitUntil(20_000) { act.findViewById<View>(R.id.player).visibility != View.VISIBLE })
            assertTrue("見終わった動画が消えている", waitUntil(3_000) { !RelayVideoCache.done(ctx, e.key).exists() && !RelayVideoCache.part(ctx, e.key).exists() })
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    @Test
    fun relayScreen_deletesWhenMovingOn() {
        val e = entries[h264Clip]!!
        RelayVideoCache.delete(ctx, e.key)
        val act = startRelayScreen(h264Clip, video = true, prepare = true)
        try {
            assertTrue("読み込み後に再生される", waitUntil(60_000) { act.findViewById<View>(R.id.player).visibility == View.VISIBLE })
            assertTrue(RelayVideoCache.done(ctx, e.key).exists())
            // タブレットで次の写真にめくった
            inst.runOnMainSync { act.onCastRelay(CastRelayItem(relayUrl("landscape_exif.jpg"), "landscape_exif.jpg", video = false, play = false)) }
            assertTrue("別のものに移ったら消える", waitUntil(3_000) { !RelayVideoCache.done(ctx, e.key).exists() })
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    @Test
    fun relayScreen_streamsWhenSizeUnknown() {
        // 前の版のタブレット（大きさを送らない）からでも、読みながら再生できる
        val act = startRelayScreen(h264Clip, video = true, prepare = false)
        try {
            assertTrue("読みながら再生される", waitUntil(30_000) { act.findViewById<View>(R.id.player).visibility == View.VISIBLE })
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    companion object {
        private const val TAG = "MediaTest"
    }
}
