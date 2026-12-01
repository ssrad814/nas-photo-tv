package com.ssrad814.nasphoto

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * エミュレーター上で、NAS（テスト用 Samba）の写真・動画を実際に処理して確かめる。
 * GitHub Actions の「端末テスト」から実行される。
 */
@RunWith(AndroidJUnit4::class)
class MediaOnDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val host = InstrumentationRegistry.getArguments().getString("smbHost") ?: "10.0.2.2"
    private lateinit var entries: Map<String, Entry>

    @Before
    fun setUp() {
        Thumbs.init(ctx.applicationContext)
        Thumbs.clearMemory()
        File(ctx.cacheDir, "thumbs").listFiles()?.forEach { it.delete() }
        val (_, list) = Nas.openRoot(NasConfig(host, "pub", "media", "", ""), Prefs.SORT_NAME_ASC, useShared = false)
        entries = list.associateBy { it.name }
        Log.i(TAG, "API ${Build.VERSION.SDK_INT} files=${entries.keys}")
    }

    private class Recorder(private val key: String) : Thumbs.Target {
        override val boundKey: String? get() = key
        val results = CopyOnWriteArrayList<Pair<Bitmap?, Boolean>>()
        val done = CountDownLatch(1)
        override fun onThumb(key: String, bmp: Bitmap?, final: Boolean) {
            results.add(bmp to final)
            if (final) done.countDown()
        }
        fun describe() = results.joinToString { "${it.first?.width}x${it.first?.height}${if (it.second) "(final)" else ""}" }
    }

    private fun thumb(name: String): Recorder {
        val e = entries[name] ?: throw AssertionError("$name がない: ${entries.keys}")
        val r = Recorder(e.key)
        inst.runOnMainSync { Thumbs.request(e, r) }
        assertTrue("$name: 時間切れ", r.done.await(90, TimeUnit.SECONDS))
        Log.i(TAG, "thumb $name -> ${r.describe()}")
        return r
    }

    private fun Recorder.finalBitmap(): Bitmap? = results.last().first

    @Test
    fun jpeg_exifThumbFirst_thenHighQuality() {
        val r = thumb("landscape_exif.jpg")
        assertTrue("最初に埋め込みサムネイルが出る: ${r.describe()}", r.results.first().first?.width == 160 && !r.results.first().second)
        val b = r.finalBitmap()
        assertNotNull(b)
        assertTrue("高画質に差し替わる: ${r.describe()}", b!!.width >= Thumbs.W && b.width > b.height)
    }

    @Test
    fun jpeg_portraitOrientationApplied() {
        val r = thumb("portrait_exif.jpg")
        for ((bmp, _) in r.results) {
            assertNotNull(bmp)
            assertTrue("縦向きに回転されている: ${r.describe()}", bmp!!.height > bmp.width)
        }
    }

    @Test
    fun jpeg_bigEmbeddedThumb_usedDirectly() {
        val r = thumb("bigthumb.jpg")
        assertEquals("1 回で完成: ${r.describe()}", 1, r.results.size)
        assertTrue(r.results[0].second)
        assertEquals(400, r.finalBitmap()!!.width)
    }

    @Test
    fun jpeg_withoutExif_andPng() {
        assertNotNull(thumb("nothumb.jpg").finalBitmap())
        assertNotNull(thumb("image.png").finalBitmap())
    }

    @Test
    fun heic() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        val b = thumb("photo.heic").finalBitmap()
        assertNotNull("HEIC のサムネイル", b)
        assertTrue(b!!.width > b.height)
    }

    @Test
    fun videoThumbs() {
        for (name in listOf("clip.mp4", "clip_hevc.mov", "clip.mts", "old.avi")) {
            val b = thumb(name).finalBitmap()
            assertNotNull("$name のサムネイル", b)
            assertTrue(b!!.width > b.height)
        }
        // MJPEG の AVI（.THM なし）は Android では読めないことがある → 結果を記録するだけ
        thumb("nothm.avi")
    }

    @Test
    fun cachedOnDisk_secondTimeIsInstant() {
        thumb("clip.mp4")
        val e = entries["clip.mp4"]!!
        val r = Recorder(e.key)
        inst.runOnMainSync { Thumbs.request(e, r) } // メモリにあるので即時
        assertEquals(1, r.results.size)
        assertTrue(File(ctx.cacheDir, "thumbs/${e.key}.jpg").exists())
    }

    @Test
    fun fullScreenDecode() {
        for ((name, portrait) in listOf("landscape_exif.jpg" to false, "portrait_exif.jpg" to true, "photo.heic" to false)) {
            if (name.endsWith(".heic") && Build.VERSION.SDK_INT < 28) continue
            val e = entries[name]!!
            val bytes = readAllBytes(e.file, e.size)
            val bmp = Images.decode(bytes, e.isHeif, 1920, 1080, crop = false)?.let { Images.scaleToFit(it, 1920, 1080) }
            assertNotNull(name, bmp)
            Log.i(TAG, "full $name -> ${bmp!!.width}x${bmp.height}")
            assertTrue(name, bmp.width <= 1920 && bmp.height <= 1080)
            if (portrait) assertTrue("$name 縦", bmp.height == 1080 && bmp.width < bmp.height)
            else assertTrue("$name 横", bmp.width >= 1400)
        }
    }

    /** ExoPlayer で再生 → 途中へシーク → 映像が実際にデコードされるか */
    private fun play(name: String): String {
        val e = entries[name]!!
        val done = CountDownLatch(1)
        val frames = AtomicInteger(0)
        var result = "時間切れ"
        var player: ExoPlayer? = null
        val ht = HandlerThread("frames").apply { start() }
        val reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 4)
        reader.setOnImageAvailableListener({ r ->
            r.acquireLatestImage()?.close()
            frames.incrementAndGet()
        }, Handler(ht.looper))
        inst.runOnMainSync {
            val uri = Uri.Builder().scheme("nas").authority("media").appendPath(e.name).build()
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
            p.setVideoSurface(reader.surface)
            val factory = DataSource.Factory { SmbDataSource(e.file, e.size, uri) }
            p.setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri)))
            p.prepare()
            p.playWhenReady = true
            player = p
        }
        done.await(90, TimeUnit.SECONDS)
        Thread.sleep(1500)
        inst.runOnMainSync { player?.release() }
        reader.close()
        ht.quitSafely()
        val r = "$result frames=${frames.get()}"
        Log.i(TAG, "play $name -> $r")
        return r
    }

    @Test
    fun playback_mp4_h264() {
        val r = play("clip.mp4")
        assertTrue(r, r.startsWith("ok video=true audio=true") && !r.endsWith("frames=0"))
    }

    @Test
    fun playback_mov_hevc() {
        val r = play("clip_hevc.mov")
        assertTrue(r, r.startsWith("ok video=true") && !r.endsWith("frames=0"))
    }

    @Test
    fun playback_mts() {
        val r = play("clip.mts")
        // AC-3 音声はエミュレーターに解読器が無いので映像だけ確認（Fire TV は AC-3 対応）
        assertTrue(r, r.startsWith("ok video=true") && !r.endsWith("frames=0"))
    }

    @Test
    fun playback_mjpegAvi_recordOnly() {
        play("old.avi")
    }

    // ---- 画面操作（エミュレーターはタッチ端末なのでタブレットと同じ動き） ----

    private fun startViewer(names: List<String>, start: Int): ViewerActivity {
        Session.items = names.map { entries[it]!! }
        val intent = Intent(ctx, ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_INDEX, start)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val act = inst.startActivitySync(intent) as ViewerActivity
        inst.waitForIdleSync()
        return act
    }

    private fun titleOf(act: Activity): String {
        var t = ""
        inst.runOnMainSync { t = act.findViewById<TextView>(R.id.info_title).text.toString() }
        return t
    }

    private fun visibilityOf(act: Activity, id: Int): Int {
        var v = View.GONE
        inst.runOnMainSync { v = act.findViewById<View>(id).visibility }
        return v
    }

    private fun swipe(act: Activity, leftward: Boolean) {
        val dm = act.resources.displayMetrics
        val y = dm.heightPixels / 2f
        val (x1, x2) = if (leftward) dm.widthPixels * 0.8f to dm.widthPixels * 0.2f else dm.widthPixels * 0.2f to dm.widthPixels * 0.8f
        val t0 = SystemClock.uptimeMillis()
        inst.sendPointerSync(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x1, y, 0))
        for (i in 1..5) {
            val x = x1 + (x2 - x1) * i / 5
            inst.sendPointerSync(MotionEvent.obtain(t0, t0 + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0))
        }
        inst.sendPointerSync(MotionEvent.obtain(t0, t0 + 100, MotionEvent.ACTION_UP, x2, y, 0))
        inst.waitForIdleSync()
    }

    private fun tapCenter(act: Activity) {
        val dm = act.resources.displayMetrics
        val x = dm.widthPixels / 2f
        val y = dm.heightPixels / 2f
        val t0 = SystemClock.uptimeMillis()
        inst.sendPointerSync(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0))
        inst.sendPointerSync(MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_UP, x, y, 0))
        Thread.sleep(700) // ダブルタップでないと確定するまで待つ
        inst.waitForIdleSync()
    }

    @Test
    fun touch_swipeTapAndBack() {
        val act = startViewer(listOf("landscape_exif.jpg", "nothumb.jpg", "clip.mp4"), 0)
        try {
            assertEquals("landscape_exif.jpg", titleOf(act))
            swipe(act, leftward = true)
            assertEquals("左スワイプで次へ", "nothumb.jpg", titleOf(act))
            swipe(act, leftward = false)
            assertEquals("右スワイプで前へ", "landscape_exif.jpg", titleOf(act))
            // 写真をタップ → 画面ボタンが出る
            tapCenter(act)
            assertEquals("写真タップで画面ボタン", View.VISIBLE, visibilityOf(act, R.id.touch_bar))
            swipe(act, leftward = true)
            swipe(act, leftward = true)
            assertEquals("clip.mp4", titleOf(act))
            // 動画をタップ → 再生
            tapCenter(act)
            assertEquals("動画タップで再生", View.VISIBLE, visibilityOf(act, R.id.player))
            Thread.sleep(1500)
            // 戻る → 再生をやめてポスター表示に戻る（ビューアは閉じない）
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            inst.waitForIdleSync()
            assertEquals("戻るで再生停止", View.GONE, visibilityOf(act, R.id.player))
            assertTrue("ビューアは開いたまま", !act.isFinishing)
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    @Test
    fun remote_keysStillWork() {
        val act = startViewer(listOf("landscape_exif.jpg", "nothumb.jpg", "clip.mp4"), 0)
        try {
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            inst.waitForIdleSync()
            assertEquals("→キーで次へ", "nothumb.jpg", titleOf(act))
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            inst.waitForIdleSync()
            assertEquals("clip.mp4", titleOf(act))
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            inst.waitForIdleSync()
            assertEquals("決定で動画再生", View.VISIBLE, visibilityOf(act, R.id.player))
            Thread.sleep(1000)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            inst.waitForIdleSync()
            assertEquals(View.GONE, visibilityOf(act, R.id.player))
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            inst.waitForIdleSync()
            assertEquals("←キーで前へ", "nothumb.jpg", titleOf(act))
            // 写真で ▶❚❚ → スライドショー → 次へ自動で進む
            inst.runOnMainSync {
                Prefs.setSlideshowSec(ctx, 3)
                Prefs.setSlideshowVideos(ctx, false)
            }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            Thread.sleep(4500) // 3 秒で 1 回進む（次に進むのは 6 秒以降）
            inst.waitForIdleSync()
            assertEquals("スライドショーで最初の写真に戻る（動画は飛ばす）", "landscape_exif.jpg", titleOf(act))
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) // スライドショー停止
            inst.waitForIdleSync()
            assertTrue(!act.isFinishing)
        } finally {
            inst.runOnMainSync {
                Prefs.setSlideshowSec(ctx, 5)
                act.finish()
            }
        }
    }

    companion object {
        const val TAG = "MediaTest"
    }
}
