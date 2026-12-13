package com.ssrad814.nasphoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * サムネイルの作成と保存。
 *  - JPEG：写真に埋め込まれた小さなサムネイルをまず表示（ファイル先頭だけ読むので速い）→ 後から高画質に差し替え
 *  - HEIC/PNG など：写真を読んで縮小
 *  - 動画：必要な部分だけ読んで 1 コマ取り出す（古いデジカメの .THM があればそれを使う）
 *  一度作ったサムネイルは Fire TV 内に保存し、次回からはすぐ表示する。
 */
object Thumbs {
    /** 一覧の 1 マスに合う大きさ（16:9） */
    const val W = 400
    const val H = 225

    interface Target {
        /** いま表示しているファイルのキー（別のファイルに使い回されたら変わる） */
        val boundKey: String?
        fun onThumb(key: String, bmp: Bitmap?, final: Boolean)
    }

    private lateinit var dir: File
    private lateinit var mem: LruCache<String, Bitmap>
    private val main = Handler(Looper.getMainLooper())
    // 古い Android（5.1）でも使える書き方（ConcurrentHashMap.newKeySet() と同じもの）
    private val failed: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val inFlight: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val targets = ConcurrentHashMap<String, WeakReference<Target>>()
    private var puts = 0

    private class Task(val key: String, val body: () -> Unit) : Runnable {
        override fun run() = body()
    }

    /** 後から頼んだもの（＝今画面に見えているもの）を先に処理する */
    private class LifoQueue : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = offerFirst(e)
    }

    private fun pool(n: Int, name: String): ThreadPoolExecutor {
        val tf = ThreadFactory { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                r.run()
            }, name)
        }
        return ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, LifoQueue(), tf).apply {
            allowCoreThreadTimeOut(true)
        }
    }

    private val fastPool = pool(3, "thumb")
    private val videoPool = pool(1, "thumb-video")
    private val hqPool = pool(1, "thumb-hq")

    fun init(context: Context) {
        if (::dir.isInitialized) return
        dir = File(context.cacheDir, "thumbs").apply { mkdirs() }
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024 / 6).toInt()
        mem = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
        Thread { trimDisk() }.start()
    }

    /** メモリ上にあるサムネイル（高画質を優先） */
    fun cached(key: String): Bitmap? = mem.get(key) ?: mem.get(key + "_s")

    fun request(entry: Entry, target: Target) {
        val key = entry.key
        mem.get(key)?.let {
            target.onThumb(key, it, true)
            return
        }
        mem.get(key + "_s")?.let { target.onThumb(key, it, false) }
        if (failed.contains(key)) {
            target.onThumb(key, null, true)
            return
        }
        targets[key] = WeakReference(target)
        if (!inFlight.add(key)) return
        val usesVideoDecoder = entry.kind == Kind.VIDEO && entry.sidecarThumb == null
        val p = if (usesVideoDecoder) videoPool else fastPool
        p.execute(Task(key) { work(entry) })
    }

    /** 画面に見えていないものの作成待ちを取り消す（フォルダ移動時など） */
    fun cancelPending() {
        for (p in listOf(fastPool, videoPool, hqPool)) {
            val drained = ArrayList<Runnable>()
            p.queue.drainTo(drained)
            for (r in drained) {
                if (r is Task) {
                    inFlight.remove(r.key)
                    targets.remove(r.key)
                }
            }
        }
    }

    private fun stillWanted(key: String): Boolean = targets[key]?.get()?.boundKey == key

    private fun deliver(key: String, bmp: Bitmap?, final: Boolean) {
        main.post {
            val t = targets[key]?.get()
            if (t != null && t.boundKey == key) t.onThumb(key, bmp, final)
            if (final) targets.remove(key)
        }
    }

    /** permanent=false：通信エラーなど一時的な失敗。次に表示したときにもう一度作る */
    private fun finish(key: String, bmp: Bitmap?, permanent: Boolean = true) {
        if (bmp != null) {
            mem.put(key, bmp)
            mem.remove(key + "_s")
        } else if (permanent) {
            failed.add(key)
        }
        inFlight.remove(key)
        deliver(key, bmp, true)
    }

    private fun work(e: Entry) {
        val key = e.key
        if (!stillWanted(key)) {
            inFlight.remove(key)
            return
        }
        // 1) 保存済み
        diskGet(key)?.let {
            finish(key, it)
            return
        }
        try {
            when (e.kind) {
                Kind.IMAGE -> workImage(e)
                Kind.VIDEO -> finish(key, videoThumb(e)?.also { diskPut(key, it) })
                Kind.FOLDER -> finish(key, null)
            }
        } catch (t: Throwable) {
            finish(key, null, permanent = t !is IOException)
        }
    }

    private fun workImage(e: Entry) {
        val key = e.key
        if (e.isJpeg) {
            // 2) JPEG に埋め込まれた小さなサムネイル
            val small = diskGet(key + "_s") ?: try {
                exifThumb(e)?.also { diskPut(key + "_s", it) }
            } catch (t: Throwable) {
                null
            }
            if (small != null) {
                if (small.width >= W * 3 / 4) {
                    // 十分きれいなのでこれで完成
                    val done = Images.scaleToCover(small, W, H)
                    diskPut(key, done)
                    diskDelete(key + "_s")
                    finish(key, done)
                    return
                }
                mem.put(key + "_s", small)
                deliver(key, small, false)
                // 3) 後から高画質に差し替え（見えている間だけ）
                hqPool.execute(Task(key) { workHq(e) })
                return
            }
        }
        finish(key, fullImageThumb(e)?.also { diskPut(key, it) })
    }

    private fun workHq(e: Entry) {
        val key = e.key
        if (!stillWanted(key)) {
            inFlight.remove(key)
            return
        }
        val hq = try {
            fullImageThumb(e)
        } catch (t: Throwable) {
            null
        }
        if (hq != null) {
            diskPut(key, hq)
            diskDelete(key + "_s")
            finish(key, hq)
        } else {
            // 高画質化に失敗しても小さいサムネイルはそのまま使う
            val small = mem.get(key + "_s")
            inFlight.remove(key)
            if (small != null) {
                mem.put(key, small)
                deliver(key, small, true)
            } else {
                finish(key, null)
            }
        }
    }

    private fun exifThumb(e: Entry): Bitmap? {
        e.file.openInputStream().use { raw ->
            val exif = ExifInterface(BufferedInputStream(raw, 64 * 1024))
            val bmp = exif.thumbnailBitmap ?: return null
            if (bmp.width < 32 || bmp.height < 32) return null
            val o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            return Images.applyOrientation(bmp, o)
        }
    }

    private fun fullImageThumb(e: Entry): Bitmap? {
        val bytes = readAllBytes(e.file, e.size)
        val bmp = Images.decode(bytes, e.isHeif, W, H, crop = true) ?: return null
        return Images.scaleToCover(bmp, W, H)
    }

    private fun videoThumb(e: Entry): Bitmap? {
        e.sidecarThumb?.let { thm ->
            try {
                val bytes = readAllBytes(thm, 0, 4L * 1024 * 1024)
                val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (b != null) return Images.scaleToCover(b, W, H)
            } catch (ignored: Throwable) {
            }
        }
        // 古い Fire TV（Android 5.1）には、NAS の動画を少しずつ読んでサムネイルを作る仕組みがない
        if (Build.VERSION.SDK_INT < 23) return null
        val ds = SmbMediaDataSource(e.file, e.size)
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ds)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val timeUs = if (durMs > 4000) 1_000_000L else 0L
            val first: Bitmap? = if (Build.VERSION.SDK_INT >= 27) {
                mmr.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640)
            } else {
                mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            val frame: Bitmap? = first ?: mmr.getFrameAtTime(0)
            return frame?.let { Images.scaleToCover(it, W, H) }
        } finally {
            try {
                mmr.release()
            } catch (ignored: Throwable) {
            }
            ds.close()
        }
    }

    // ---- Fire TV 内への保存 ----

    private fun fileFor(key: String) = File(dir, "$key.jpg")

    private fun diskGet(key: String): Bitmap? {
        val f = fileFor(key)
        if (!f.exists()) return null
        val b = BitmapFactory.decodeFile(f.path)
        if (b == null) {
            f.delete()
            return null
        }
        f.setLastModified(System.currentTimeMillis())
        return b
    }

    private fun diskPut(key: String, bmp: Bitmap) {
        try {
            val f = fileFor(key)
            val tmp = File(dir, "$key.tmp")
            FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (!tmp.renameTo(f)) tmp.delete()
            synchronized(this) {
                puts++
                if (puts % 300 == 0) Thread { trimDisk() }.start()
            }
        } catch (ignored: Exception) {
        }
    }

    private fun diskDelete(key: String) {
        fileFor(key).delete()
    }

    private const val MAX_DISK = 400L * 1024 * 1024
    private const val TRIM_TO = 300L * 1024 * 1024

    @Synchronized
    private fun trimDisk() {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= TRIM_TO) break
            total -= f.length()
            f.delete()
        }
    }

    /** サムネイルの保存データを全部消す（メニューから） */
    fun clearAll() {
        cancelPending()
        mem.evictAll()
        failed.clear()
        Thread { dir.listFiles()?.forEach { it.delete() } }.start()
    }

    /** メモリ上のサムネイルを捨てる（テスト用） */
    fun clearMemory() {
        mem.evictAll()
        failed.clear()
    }

    fun diskUsageMb(): Long = (dir.listFiles()?.sumOf { it.length() } ?: 0L) / (1024 * 1024)
}
