package com.ssrad814.nasphoto

import android.content.Context

/** NAS への接続設定 */
data class NasConfig(
    val host: String,
    val share: String,
    val folder: String,
    val user: String,
    val password: String,
    /**
     * 家の外から使うときのアドレス（Tailscale の 100.x.x.x など）。
     * 空欄なら、これまでどおり host だけを使う（Fire TV など家の中だけで使う機器はこのまま）。
     */
    val remoteHost: String = "",
) {
    val isValid: Boolean get() = host.isNotBlank() && share.isNotBlank()

    /** 外出先用アドレスが設定されていて、家のアドレスと違うか */
    val hasRemote: Boolean get() = remoteHost.isNotBlank() && !remoteHost.trim().equals(host.trim(), ignoreCase = true)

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
            // 前の版で保存した設定には無い項目。無ければ空欄（＝これまでと同じ動き）
            remoteHost = p.getString("remote_host", "") ?: "",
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
            .putString("remote_host", cfg.remoteHost.trim())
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

    /** 「テレビに映す」で前回使ったテレビのアドレス（次回すぐ見つけるため） */
    fun castLastHost(c: Context): String = sp(c).getString("cast_last_host", "") ?: ""
    fun setCastLastHost(c: Context, v: String) = sp(c).edit().putString("cast_last_host", v).apply()

    /** 接続設定を開くときの暗証番号（空なら暗証番号なし＝これまでと同じ） */
    fun settingsPin(c: Context): String = sp(c).getString("settings_pin", "") ?: ""
    fun setSettingsPin(c: Context, v: String) = sp(c).edit().putString("settings_pin", v.trim()).apply()
}
