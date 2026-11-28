package com.ssrad814.nasphoto

import android.content.Context

/** NAS への接続設定 */
data class NasConfig(
    val host: String,
    val share: String,
    val folder: String,
    val user: String,
    val password: String,
) {
    val isValid: Boolean get() = host.isNotBlank() && share.isNotBlank()

    /** 画面に出す表示用のパス（パスワードは含めない） */
    fun displayRoot(): String {
        val f = folderSegments().joinToString("/")
        return if (f.isEmpty()) "${host.trim()}/${share.trim()}" else "${host.trim()}/${share.trim()}/$f"
    }

    fun folderSegments(): List<String> =
        folder.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
}

/** 設定の保存（Fire TV 内のこのアプリ専用領域にだけ保存される） */
object Prefs {
    private const val FILE = "settings"

    const val SORT_NAME_ASC = 0
    const val SORT_NAME_DESC = 1
    const val SORT_DATE_DESC = 2
    const val SORT_DATE_ASC = 3

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(c: Context): NasConfig {
        val p = sp(c)
        return NasConfig(
            host = p.getString("host", "") ?: "",
            share = p.getString("share", "") ?: "",
            folder = p.getString("folder", "") ?: "",
            user = p.getString("user", "") ?: "",
            password = p.getString("password", "") ?: "",
        )
    }

    fun save(c: Context, cfg: NasConfig) {
        val p = sp(c)
        p.edit()
            .putString("host", cfg.host.trim())
            .putString("share", cfg.share.trim().trim('/', '\\'))
            .putString("folder", cfg.folderSegments().joinToString("/"))
            .putString("user", cfg.user.trim())
            .putString("password", cfg.password)
            .putLong("revision", p.getLong("revision", 0) + 1)
            .apply()
    }

    /** 設定が変わるたびに増える番号（画面側で「設定が変わったか」を知るため） */
    fun revision(c: Context): Long = sp(c).getLong("revision", 0)

    fun sortMode(c: Context): Int = sp(c).getInt("sort", SORT_NAME_ASC)
    fun setSortMode(c: Context, v: Int) = sp(c).edit().putInt("sort", v).apply()

    fun slideshowSec(c: Context): Int = sp(c).getInt("slideshow_sec", 5)
    fun setSlideshowSec(c: Context, v: Int) = sp(c).edit().putInt("slideshow_sec", v).apply()

    fun slideshowVideos(c: Context): Boolean = sp(c).getBoolean("slideshow_videos", false)
    fun setSlideshowVideos(c: Context, v: Boolean) = sp(c).edit().putBoolean("slideshow_videos", v).apply()
}
