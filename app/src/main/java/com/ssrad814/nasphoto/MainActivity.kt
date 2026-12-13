package com.ssrad814.nasphoto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import jcifs.smb.SmbFile
import java.util.concurrent.Executors

/** フォルダ一覧（サムネイル付き）の画面 */
class MainActivity : Activity(), CastReceiver.Listener {

    companion object {
        /** テレビでの列数（これまでと同じ） */
        const val TV_SPAN = 5
    }

    private class Frame(val dir: SmbFile, val path: List<String>, val focus: Int)

    private lateinit var grid: RecyclerView
    private lateinit var adapter: TileAdapter
    private lateinit var pathView: TextView
    private lateinit var countView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var messageBox: View
    private lateinit var messageView: TextView
    private lateinit var retryBtn: Button
    private lateinit var settingsBtn: Button

    private val io = Executors.newSingleThreadExecutor()
    private var cfg: NasConfig? = null
    private var loadedRevision = -1L
    private var current: SmbFile? = null
    private var currentPath: List<String> = emptyList()
    private val stack = ArrayList<Frame>()
    private var focusedPos = 0
    private var token = 0
    private var retryAction: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thumbs.init(applicationContext)
        setContentView(R.layout.activity_main)

        grid = findViewById(R.id.grid)
        pathView = findViewById(R.id.path)
        countView = findViewById(R.id.count)
        progress = findViewById(R.id.progress)
        messageBox = findViewById(R.id.message_box)
        messageView = findViewById(R.id.message)
        retryBtn = findViewById(R.id.retry)
        settingsBtn = findViewById(R.id.open_settings)

        val span = spanCount()
        adapter = TileAdapter({ pos -> onItemClick(pos) }, { pos -> focusedPos = pos })
        grid.layoutManager = GridLayoutManager(this, span)
        grid.adapter = adapter
        grid.setHasFixedSize(true)
        grid.itemAnimator = null
        grid.setItemViewCacheSize(span * 4)

        retryBtn.setOnClickListener { retryAction?.invoke() }
        settingsBtn.setOnClickListener { openSettings() }

        // タブレットでは画面上の「≡ メニュー」をタップして開く
        val menuButton: TextView = findViewById(R.id.menu_button)
        if (!Device.isTv(this)) {
            menuButton.text = "≡ メニュー"
            menuButton.textSize = 16f
            // 古い Fire TV（Android 5.1）でも動く書き方
            @Suppress("DEPRECATION") menuButton.setTextColor(resources.getColor(R.color.text))
            menuButton.setBackgroundResource(R.drawable.button_bg)
            menuButton.setOnClickListener { showMenu() }
        }
    }

    /** 列数：テレビは 5 列のまま。タブレットは画面の幅に合わせる（横向き 6 列前後・縦向き 4 列前後） */
    private fun spanCount(): Int {
        if (Device.isTv(this)) return TV_SPAN
        val dm = resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density
        return (widthDp / 190f).toInt().coerceIn(2, 8)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // タブレットを回転したら列数を変える
        val lm = grid.layoutManager as GridLayoutManager
        val span = spanCount()
        if (lm.spanCount != span) {
            val first = lm.findFirstVisibleItemPosition()
            lm.spanCount = span
            if (first >= 0) grid.scrollToPosition(first)
        }
    }

    override fun onStart() {
        super.onStart()
        // テレビでは、開いている間だけタブレットからの「テレビに映す」を受け付ける
        CastReceiver.acquire(this)
        if (Device.isTv(this)) CastReceiver.listener = this
        val rev = Prefs.revision(this)
        if (rev != loadedRevision) {
            val first = loadedRevision < 0
            loadedRevision = rev
            val c = Prefs.load(this)
            cfg = c
            if (!c.isValid) {
                if (Device.isTv(this)) {
                    // テレビは、NAS の設定がなくてもタブレットからの「テレビに映す」で使える（別の家の Fire TV など）
                    showMessage(
                        "タブレットの「📺 テレビ」から、写真や動画を映せます。\nこの画面のままお待ちください。\n\n" +
                            "（このテレビで NAS を直接見るときは「設定」から接続設定をしてください）",
                        canRetry = false,
                    )
                } else {
                    showMessage("はじめに、NAS の接続設定をしてください。", canRetry = false)
                    if (first) openSettings()
                }
                return
            }
            Nas.reset()
            Thumbs.cancelPending()
            Thumbs.clearMemory() // 設定変更前の失敗記録を消して作り直せるようにする
            openRoot()
            return
        }
        // ビューアから戻ってきたとき
        if (adapter.itemCount > 0) {
            val key = Session.lastViewedKey
            Session.lastViewedKey = null
            refreshVisible()
            if (key != null) {
                val i = adapter.items.indexOfFirst { it.kind != Kind.FOLDER && it.key == key }
                if (i >= 0) focusAt(i)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        Thumbs.cancelPending()
        if (CastReceiver.listener === this) CastReceiver.listener = null
        CastReceiver.release(this)
    }

    // ---- タブレットから「テレビに映す」（テレビ側） ----

    override fun onCastShow(items: List<Entry>, index: Int, play: Boolean) {
        Session.items = items
        startActivity(
            Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_INDEX, index)
                .putExtra(ViewerActivity.EXTRA_AUTOPLAY, play),
        )
    }

    override fun onCastRelay(url: String, name: String, video: Boolean, play: Boolean) {
        startActivity(CastRelayActivity.intent(this, url, name, video, play))
    }

    override fun onCastToggle() {}

    override fun onCastStop() {}

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    /** 見えているマスのサムネイルを頼み直す（取り消した作成待ちの再開） */
    private fun refreshVisible() {
        val lm = grid.layoutManager as GridLayoutManager
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first >= 0 && last >= first) adapter.notifyItemRangeChanged(first, last - first + 1)
    }

    private fun openSettings() {
        val pin = Prefs.settingsPin(this)
        if (pin.isEmpty()) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        // 暗証番号が決めてあるときだけ確認する（決めていない機器はこれまでどおりすぐ開く）
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "暗証番号"
            textSize = 20f
        }
        val box = FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        dialogBuilder()
            .setTitle("接続設定")
            .setMessage("暗証番号を入れてください")
            .setView(box)
            .setPositiveButton("開く") { _, _ ->
                if (input.text.toString().trim() == pin) {
                    startActivity(Intent(this, SettingsActivity::class.java))
                } else {
                    Toast.makeText(this, "暗証番号が違います", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("やめる", null)
            .show()
        input.requestFocus()
    }

    // ---- 読み込み ----

    private fun openRoot() {
        val c = cfg ?: return
        stack.clear()
        showLoading()
        Thumbs.cancelPending()
        val t = ++token
        val sort = Prefs.sortMode(this)
        io.execute {
            try {
                val o = Nas.open(c, sort, useShared = true, vpnActive = Device.vpnActive(this))
                runOnUiThread {
                    if (t == token) {
                        current = o.dir
                        currentPath = emptyList()
                        show(o.list, 0)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (t == token) {
                        retryAction = { openRoot() }
                        showMessage(friendlyError(e, c), canRetry = true)
                    }
                }
            }
        }
    }

    private fun loadDir(dir: SmbFile, path: List<String>, focus: Int) {
        val c = cfg
        showLoading()
        Thumbs.cancelPending()
        val t = ++token
        val sort = Prefs.sortMode(this)
        io.execute {
            try {
                val list = Nas.list(dir, sort)
                runOnUiThread {
                    if (t == token) {
                        current = dir
                        currentPath = path
                        show(list, focus)
                    }
                }
            } catch (e: Exception) {
                // 外出先用アドレスがあるとき：家⇔外でネットワークが変わった可能性があるので、つながる方でつなぎ直す
                val reconnect = c != null && c.hasRemote && !Nas.isDefinitiveError(e)
                runOnUiThread {
                    if (t == token) {
                        if (reconnect) {
                            reopenAt(path, focus)
                        } else {
                            retryAction = { loadDir(dir, path, focus) }
                            showMessage(friendlyError(e, c), canRetry = true)
                        }
                    }
                }
            }
        }
    }

    /** つながる方のアドレスで、同じフォルダを開き直す（外出先用アドレスを設定したときだけ使う） */
    private fun reopenAt(path: List<String>, focus: Int) {
        val c = cfg ?: return
        showLoading()
        Thumbs.cancelPending()
        val t = ++token
        val sort = Prefs.sortMode(this)
        io.execute {
            try {
                val o = Nas.open(c, sort, useShared = true, path = path, vpnActive = Device.vpnActive(this))
                runOnUiThread {
                    if (t == token) {
                        current = o.dir
                        currentPath = path
                        show(o.list, focus)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (t == token) {
                        retryAction = { reopenAt(path, focus) }
                        showMessage(friendlyError(e, c), canRetry = true)
                    }
                }
            }
        }
    }

    private fun showLoading() {
        messageBox.visibility = View.GONE
        progress.visibility = View.VISIBLE
    }

    private fun show(list: List<Entry>, focus: Int) {
        progress.visibility = View.GONE
        messageBox.visibility = View.GONE
        adapter.submit(list)
        val c = cfg
        val root = c?.displayRoot() ?: ""
        val via = if (c?.hasRemote == true && Nas.usingRemote) "  （外出先から接続中）" else ""
        pathView.text = (if (currentPath.isEmpty()) root else "$root / ${currentPath.joinToString(" / ")}") + via
        val photos = list.count { it.kind == Kind.IMAGE }
        val videos = list.count { it.kind == Kind.VIDEO }
        val folders = list.count { it.kind == Kind.FOLDER }
        countView.text = buildString {
            if (folders > 0) append("フォルダ $folders  ")
            append("写真 $photos  動画 $videos")
        }
        if (list.isEmpty()) {
            retryAction = null
            showMessage("このフォルダには写真・動画がありません。\n（戻るボタンで前のフォルダへ）", canRetry = false, showSettings = false)
            return
        }
        focusAt(focus.coerceIn(0, list.size - 1))
    }

    private fun showMessage(text: String, canRetry: Boolean, showSettings: Boolean = true) {
        progress.visibility = View.GONE
        messageView.text = text
        retryBtn.visibility = if (canRetry) View.VISIBLE else View.GONE
        settingsBtn.visibility = if (showSettings) View.VISIBLE else View.GONE
        messageBox.visibility = View.VISIBLE
        if (canRetry) retryBtn.requestFocus() else if (showSettings) settingsBtn.requestFocus()
    }

    private fun focusAt(index: Int, attempt: Int = 0) {
        if (index < 0 || index >= adapter.itemCount) return
        focusedPos = index
        if (attempt == 0) grid.scrollToPosition(index)
        grid.post {
            val vh = grid.findViewHolderForAdapterPosition(index)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else if (attempt < 6) {
                grid.postDelayed({ focusAt(index, attempt + 1) }, 50)
            } else {
                grid.requestFocus()
            }
        }
    }

    // ---- 操作 ----

    private fun onItemClick(pos: Int) {
        val e = adapter.items.getOrNull(pos) ?: return
        if (e.kind == Kind.FOLDER) {
            val cur = current ?: return
            stack.add(Frame(cur, currentPath, pos))
            loadDir(e.file, currentPath + e.name, 0)
            return
        }
        val media = adapter.items.filter { it.kind != Kind.FOLDER }
        val idx = media.indexOf(e)
        if (idx < 0) return
        Session.items = media
        Session.share = cfg?.share?.trim()?.trim('/', '\\') ?: ""
        Session.folder = (cfg?.folderSegments() ?: emptyList()) + currentPath
        startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_INDEX, idx))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (stack.isNotEmpty()) {
            val f = stack.removeAt(stack.size - 1)
            loadDir(f.dir, f.path, f.focus)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showMenu()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- メニュー（≡ ボタン） ----

    private val sortLabels = arrayOf("名前順（A→Z、1→9）", "名前順（逆）", "新しい順（更新日）", "古い順（更新日）")
    private val intervalOptions = intArrayOf(3, 5, 8, 10, 15, 30)

    private fun dialogBuilder() = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)

    private fun showMenu() {
        val sort = Prefs.sortMode(this)
        val sec = Prefs.slideshowSec(this)
        val videos = Prefs.slideshowVideos(this)
        val items = arrayOf(
            "並び順：${sortLabels.getOrElse(sort) { sortLabels[0] }}",
            "スライドショーの間隔：${sec} 秒",
            "スライドショーで動画も再生：${if (videos) "する" else "しない"}",
            "いちばん上のフォルダに戻る",
            "このフォルダを読み込み直す",
            "接続設定",
            "サムネイルの保存データを消す",
            "このアプリについて",
        )
        dialogBuilder()
            .setTitle("メニュー")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseSort()
                    1 -> chooseInterval()
                    2 -> Prefs.setSlideshowVideos(this, !videos)
                    3 -> if (cfg?.isValid == true) openRoot()
                    4 -> reloadCurrent()
                    5 -> openSettings()
                    6 -> confirmClearThumbs()
                    7 -> showAbout()
                }
            }
            .show()
    }

    private fun chooseSort() {
        dialogBuilder()
            .setTitle("並び順")
            .setSingleChoiceItems(sortLabels, Prefs.sortMode(this)) { d, which ->
                Prefs.setSortMode(this, which)
                d.dismiss()
                if (adapter.itemCount > 0) {
                    adapter.submit(Nas.sort(adapter.items, which))
                    focusAt(0)
                }
            }
            .show()
    }

    private fun chooseInterval() {
        val labels = intervalOptions.map { "$it 秒" }.toTypedArray()
        val cur = intervalOptions.indexOf(Prefs.slideshowSec(this)).coerceAtLeast(0)
        dialogBuilder()
            .setTitle("スライドショーの間隔")
            .setSingleChoiceItems(labels, cur) { d, which ->
                Prefs.setSlideshowSec(this, intervalOptions[which])
                d.dismiss()
            }
            .show()
    }

    private fun reloadCurrent() {
        val dir = current
        if (dir == null) {
            if (cfg?.isValid == true) openRoot()
            return
        }
        loadDir(dir, currentPath, focusedPos)
    }

    private fun confirmClearThumbs() {
        dialogBuilder()
            .setTitle("サムネイルの保存データを消す")
            .setMessage("Fire TV 内に保存したサムネイルを消します（NAS の写真・動画は消えません）。次に表示するときに作り直します。")
            .setPositiveButton("消す") { _, _ ->
                Thumbs.clearAll()
                adapter.notifyDataSetChanged()
            }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun showAbout() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (ignored: Exception) {
            "?"
        }
        dialogBuilder()
            .setTitle("おうちアルバム")
            .setMessage(
                "バージョン $version\n\n" +
                    "NAS の写真・動画を見るだけのアプリです（NAS 内のファイルを変更・削除しません）。\n\n" +
                    if (Device.isTv(this)) {
                        "操作（リモコン）：\n" +
                            "・決定：開く／再生\n" +
                            "・戻る：前のフォルダへ\n" +
                            "・≡：メニュー\n" +
                            "・写真表示中の ▶❚❚：スライドショー開始／停止"
                    } else {
                        "操作（タッチ）：\n" +
                            "・タップ：開く／動画を再生\n" +
                            "・写真を左右にスワイプ：前後の写真へ\n" +
                            "・写真をタップ：ボタン（前・スライドショー・次）を表示\n" +
                            "・戻る：前のフォルダへ"
                    }
            )
            .setPositiveButton("閉じる", null)
            .show()
    }
}
