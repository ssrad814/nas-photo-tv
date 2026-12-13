package com.ssrad814.nasphoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** 写真のデコード（向きの補正・縮小読み込み） */
object Images {

    /**
     * 画像データを縮小して読み込む。
     * crop=true: (reqW x reqH) を「覆う」大きさ（サムネイル用）
     * crop=false: (reqW x reqH) に「収まる」大きさ（全画面表示用）
     */
    fun decode(bytes: ByteArray, isHeif: Boolean, reqW: Int, reqH: Int, crop: Boolean): Bitmap? {
        if (isHeif) {
            // HEIC（iPhone の写真）は Android 9 以降の ImageDecoder でのみ読める
            if (Build.VERSION.SDK_INT < 28) return null
            return try {
                decodeWithImageDecoder(bytes, reqW, reqH, crop)
            } catch (e: Throwable) {
                null
            }
        }
        return try {
            decodeWithBitmapFactory(bytes, reqW, reqH, crop)
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }

    // 呼ぶ前に Android 9 以降かを確かめている（古い Fire TV では呼ばない）
    @android.annotation.TargetApi(28)
    private fun decodeWithImageDecoder(bytes: ByteArray, reqW: Int, reqH: Int, crop: Boolean): Bitmap {
        val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, reqW, reqH, crop))
        }
    }

    private fun decodeWithBitmapFactory(bytes: ByteArray, reqW: Int, reqH: Int, crop: Boolean): Bitmap? {
        val orientation = orientationOf(bytes)
        val swap = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val w = if (swap) bounds.outHeight else bounds.outWidth
        val h = if (swap) bounds.outWidth else bounds.outHeight

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(w, h, reqW, reqH, crop)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return applyOrientation(bmp, orientation)
    }

    /** 2 のべき乗の縮小率（大きく縮めすぎない範囲で最大） */
    fun sampleSize(w: Int, h: Int, reqW: Int, reqH: Int, crop: Boolean): Int {
        if (w <= 0 || h <= 0 || reqW <= 0 || reqH <= 0) return 1
        val ratio = if (crop) {
            min(w.toFloat() / reqW, h.toFloat() / reqH)
        } else {
            max(w.toFloat() / reqW, h.toFloat() / reqH)
        }
        var s = 1
        while (s * 2 <= ratio) s *= 2
        return s
    }

    fun orientationOf(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    /** EXIF の向き情報に合わせて回転・反転する */
    fun applyOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                m.setRotate(180f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return src
        }
        return try {
            val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            if (out !== src) src.recycle()
            out
        } catch (e: OutOfMemoryError) {
            src
        }
    }

    /** 全画面表示用に (w x h) に収まる大きさまで縮小（拡大はしない）。メモリを節約する */
    fun scaleToFit(src: Bitmap, w: Int, h: Int): Bitmap {
        val scale = min(w.toFloat() / src.width, h.toFloat() / src.height)
        if (scale >= 1f) return src
        val nw = max(1, (src.width * scale).toInt())
        val nh = max(1, (src.height * scale).toInt())
        return try {
            val out = Bitmap.createScaledBitmap(src, nw, nh, true)
            if (out !== src) src.recycle()
            out
        } catch (e: OutOfMemoryError) {
            src
        }
    }

    /** サムネイル用に (w x h) を覆う大きさまで縮小（拡大はしない） */
    fun scaleToCover(src: Bitmap, w: Int, h: Int): Bitmap {
        val scale = max(w.toFloat() / src.width, h.toFloat() / src.height)
        if (scale >= 1f) return src
        val nw = max(1, (src.width * scale).toInt())
        val nh = max(1, (src.height * scale).toInt())
        val out = Bitmap.createScaledBitmap(src, nw, nh, true)
        if (out !== src) src.recycle()
        return out
    }
}
