package com.ssrad814.nasphoto

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.util.concurrent.Executors

/** NAS の接続設定画面 */
class SettingsActivity : Activity() {

    private lateinit var host: EditText
    private lateinit var share: EditText
    private lateinit var folder: EditText
    private lateinit var user: EditText
    private lateinit var password: EditText
    private lateinit var status: TextView
    private lateinit var buttons: List<Button>

    private val io = Executors.newSingleThreadExecutor()
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        host = findViewById(R.id.host)
        share = findViewById(R.id.share)
        folder = findViewById(R.id.folder)
        user = findViewById(R.id.user)
        password = findViewById(R.id.password)
        status = findViewById(R.id.status)

        val save: Button = findViewById(R.id.save)
        val test: Button = findViewById(R.id.test)
        val scan: Button = findViewById(R.id.scan)
        val shares: Button = findViewById(R.id.shares)
        buttons = listOf(save, test, scan, shares)

        val c = Prefs.load(this)
        host.setText(c.host)
        share.setText(c.share)
        folder.setText(c.folder)
        user.setText(c.user)
        password.setText(c.password)

        status.text = "NAS のアドレスと共有フォルダ名を入れて「接続テスト」を押してください。\n" +
            "わからないときは右の ① → ② の順に押すと探せます。"

        save.setOnClickListener { saveAndClose() }
        test.setOnClickListener { runTest() }
        scan.setOnClickListener { runScan() }
        shares.setOnClickListener { runShares() }

        if (c.host.isBlank()) host.requestFocus() else save.requestFocus()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun current() = NasConfig(
        host = host.text.toString().trim(),
        share = share.text.toString().trim().trim('/', '\\'),
        folder = folder.text.toString(),
        user = user.text.toString().trim(),
        password = password.text.toString(),
    )

    private fun setBusy(b: Boolean, message: String? = null) {
        busy = b
        for (btn in buttons) btn.isEnabled = !b
        if (message != null) status.text = message
    }

    private fun saveAndClose() {
        val c = current()
        if (!c.isValid) {
            status.text = "NAS のアドレスと共有フォルダ名は必ず入れてください。"
            return
        }
        Prefs.save(this, c)
        finish()
    }

    private fun runTest() {
        if (busy) return
        val c = current()
        if (!c.isValid) {
            status.text = "NAS のアドレスと共有フォルダ名を入れてください。"
            return
        }
        setBusy(true, "接続しています…")
        io.execute {
            val msg = try {
                val (_, list) = Nas.openRoot(c, Prefs.SORT_NAME_ASC, useShared = false)
                val folders = list.count { it.kind == Kind.FOLDER }
                val photos = list.count { it.kind == Kind.IMAGE }
                val videos = list.count { it.kind == Kind.VIDEO }
                "✓ 接続できました！\n\n${c.displayRoot()} の中：\n" +
                    "フォルダ $folders 個 / 写真 $photos 枚 / 動画 $videos 本\n\n" +
                    "「保存して開く」を押してください。"
            } catch (e: Exception) {
                "✗ " + friendlyError(e, c)
            }
            runOnUiThread { setBusy(false, msg) }
        }
    }

    private fun runScan() {
        if (busy) return
        setBusy(true, "家のネットワークを探しています…（10 秒ほど）")
        io.execute {
            val result = try {
                Result.success(Nas.scanLan())
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                setBusy(false)
                result.onFailure { status.text = "探せませんでした：${it.message}" }
                result.onSuccess { found ->
                    if (found.isEmpty()) {
                        status.text = "ファイル共有をしている機器が見つかりませんでした。\n" +
                            "NAS の電源と、Fire TV が同じ Wi-Fi につながっているか確認してください。"
                    } else {
                        status.text = "${found.size} 台見つかりました。NAS を選んでください。\n" +
                            "（パソコンが表示されることもあります。名前が LS…（Buffalo）や LANDISK…（IO-DATA）なら NAS です）"
                        pickHost(found)
                    }
                }
            }
        }
    }

    private fun pickHost(found: List<String>) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("NAS を選ぶ")
            .setItems(found.toTypedArray()) { _, which ->
                val ip = found[which].substringBefore(' ').trim()
                host.setText(ip)
                status.text = "アドレスに $ip を入れました。\n次に「② 共有フォルダの一覧を取得」を押してください。"
            }
            .show()
    }

    private fun runShares() {
        if (busy) return
        val c = current()
        if (c.host.isBlank()) {
            status.text = "先に NAS のアドレスを入れてください（① で探せます）。"
            return
        }
        setBusy(true, "共有フォルダを調べています…")
        io.execute {
            val result = try {
                Result.success(Nas.listShares(c))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                setBusy(false)
                result.onFailure {
                    status.text = "一覧を取得できませんでした。\n" + friendlyError(it, c) +
                        "\n\n共有フォルダ名がわかる場合は直接入力してください。"
                }
                result.onSuccess { names ->
                    if (names.isEmpty()) {
                        status.text = "共有フォルダが見つかりませんでした。名前を直接入力してください。"
                    } else {
                        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle("共有フォルダを選ぶ")
                            .setItems(names.toTypedArray()) { _, which ->
                                share.setText(names[which])
                                status.text = "共有フォルダに「${names[which]}」を入れました。\n「接続テスト」を押してください。"
                            }
                            .show()
                    }
                }
            }
        }
    }
}
