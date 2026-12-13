package com.ssrad814.nasphoto

import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** 画面どうしで受け渡す情報 */
object Session {
    /** ビューアで順番に見る写真・動画（今開いているフォルダの中身） */
    var items: List<Entry> = emptyList()

    /** ビューアで最後に見ていたファイル（一覧に戻ったときにそこへカーソルを合わせる） */
    var lastViewedKey: String? = null

    /** items がある共有フォルダの名前と、その中のフォルダ（「テレビに映す」でテレビに場所を伝えるため） */
    var share: String = ""
    var folder: List<String> = emptyList()
}

/** エラーを、わかりやすい日本語にする */
fun friendlyError(e: Throwable, cfg: NasConfig?): String {
    var t: Throwable? = e
    var depth = 0
    while (t != null && depth < 8) {
        when (t) {
            is SmbAuthException ->
                return "NAS にログインできませんでした。\nユーザー名・パスワード、またはこの共有フォルダを見る権限を確認してください。"
            is UnknownHostException ->
                return "NAS（${cfg?.host ?: ""}）が見つかりません。\nアドレス（IP アドレスなど）を確認してください。"
            is SocketTimeoutException, is ConnectException, is NoRouteToHostException ->
                return if (cfg?.hasRemote == true) {
                    "NAS に接続できません。\n家の外では、Tailscale アプリをオンにしてから「再試行」を押してください。\n" +
                        "家の中では、NAS の電源と Wi-Fi を確認してください。"
                } else {
                    "NAS に接続できません。\nNAS の電源が入っているか、Fire TV と同じネットワークにあるか確認してください。"
                }
            is FileNotFoundException ->
                return "フォルダが見つかりません。\n（NAS 側でフォルダの名前が変わったか、消された可能性があります）"
            is SmbException -> {
                when (t.ntStatus) {
                    0xC00000CC.toInt() ->
                        return "共有フォルダ「${cfg?.share ?: ""}」が見つかりません。\n共有フォルダ名を確認してください。"
                    0xC0000034.toInt(), 0xC000003A.toInt() ->
                        return "フォルダが見つかりません。\n「最初に開くフォルダ」の名前を確認してください。"
                    0xC0000022.toInt() ->
                        return "このフォルダを見る権限がありません。"
                }
            }
        }
        t = t.cause
        depth++
    }
    return "読み込めませんでした。\n（${e.javaClass.simpleName}: ${e.message ?: ""}）"
}
