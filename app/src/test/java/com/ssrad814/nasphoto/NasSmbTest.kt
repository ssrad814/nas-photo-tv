package com.ssrad814.nasphoto

import jcifs.smb.SmbException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 本物の Samba サーバーに接続して確かめるテスト（GitHub Actions で実行）。
 * 環境変数 SMB_TEST_HOST が無いとき（ふつうのビルド）はスキップ。
 */
class NasSmbTest {
    private val host: String? = System.getenv("SMB_TEST_HOST")
    private val localDir: String = System.getenv("SMB_TEST_DIR") ?: "/srv/pub"

    @Before
    fun requireServer() {
        assumeTrue("SMB_TEST_HOST が無いのでスキップ", !host.isNullOrBlank())
    }

    private fun cfg(share: String = "pub", folder: String = "", user: String = "", password: String = "") =
        NasConfig(host!!, share, folder, user, password)

    @Test
    fun guestListing_filtersAndNaturalOrder() {
        val (_, list) = Nas.openRoot(cfg(), Prefs.SORT_NAME_ASC, useShared = false)
        val names = list.map { it.name }
        println("一覧: $names")
        assertEquals(
            listOf(
                "写真 2024",
                "a#b c.jpg", "big.mp4", "IMG_1.jpg", "IMG_2.JPG", "IMG_10.JPG",
                "movie.MOV", "MVI_0001.AVI", "日本語の写真.HEIC",
            ),
            names,
        )
        assertEquals(Kind.FOLDER, list[0].kind)
        assertEquals(Kind.VIDEO, list.first { it.name == "big.mp4" }.kind)
        assertEquals(Kind.IMAGE, list.first { it.name == "日本語の写真.HEIC" }.kind)
        assertTrue(list.first { it.name == "日本語の写真.HEIC" }.isHeif)
        // .THM がある動画は、それをサムネイルに使う
        assertNotNull(list.first { it.name == "MVI_0001.AVI" }.sidecarThumb)
        assertEquals(6 * 1024 * 1024 + 123L, list.first { it.name == "big.mp4" }.size)
        assertTrue(list.all { it.kind == Kind.FOLDER || it.modified > 0 })
    }

    @Test
    fun descendingOrder() {
        val (_, list) = Nas.openRoot(cfg(), Prefs.SORT_NAME_DESC, useShared = false)
        assertEquals("写真 2024", list[0].name) // フォルダは常に先頭
        assertEquals("日本語の写真.HEIC", list[1].name)
        assertEquals("a#b c.jpg", list.last().name)
    }

    @Test
    fun subfolder_andStartFolder() {
        val (_, list) = Nas.openRoot(cfg(), Prefs.SORT_NAME_ASC, useShared = false)
        val folder = list.first { it.kind == Kind.FOLDER }
        val inner = Nas.list(folder.file, Prefs.SORT_NAME_ASC)
        assertEquals(listOf("inner.jpg"), inner.map { it.name })

        val (_, list2) = Nas.openRoot(cfg(folder = "写真 2024"), Prefs.SORT_NAME_ASC, useShared = false)
        assertEquals(listOf("inner.jpg"), list2.map { it.name })
        val bytes = readAllBytes(list2[0].file, list2[0].size)
        assertArrayEquals(File(localDir, "写真 2024/inner.jpg").readBytes(), bytes)
    }

    @Test
    fun readAll_specialCharsAndBigFile() {
        val (_, list) = Nas.openRoot(cfg(), Prefs.SORT_NAME_ASC, useShared = false)
        for (name in listOf("a#b c.jpg", "日本語の写真.HEIC", "big.mp4")) {
            val e = list.first { it.name == name }
            val bytes = readAllBytes(e.file, e.size)
            assertArrayEquals("$name の中身が一致しない", File(localDir, name).readBytes(), bytes)
        }
        // サイズ不明（0）として読んでも同じ
        val e = list.first { it.name == "IMG_10.JPG" }
        assertArrayEquals(File(localDir, "IMG_10.JPG").readBytes(), readAllBytes(e.file, 0))
    }

    @Test
    fun randomAccess_forVideoThumbnails() {
        val (_, list) = Nas.openRoot(cfg(), Prefs.SORT_NAME_ASC, useShared = false)
        val e = list.first { it.name == "big.mp4" }
        val local = File(localDir, "big.mp4").readBytes()
        val ds = SmbMediaDataSource(e.file, e.size)
        try {
            assertEquals(local.size.toLong(), ds.size)
            // ファイルの末尾・先頭・ブロック境界をまたぐ読み込み
            val checks = listOf(
                local.size - 1000L to 1000, 0L to 4096, 262_100L to 500, 3_000_000L to 700_000,
                local.size - 10L to 100,
            )
            for ((pos, len) in checks) {
                val buf = ByteArray(len)
                val n = ds.readAt(pos, buf, 0, len)
                val expectedLen = minOf(len.toLong(), local.size - pos).toInt()
                assertEquals("pos=$pos", expectedLen, n)
                assertArrayEquals("pos=$pos", local.copyOfRange(pos.toInt(), pos.toInt() + n), buf.copyOf(n))
            }
            assertEquals(-1, ds.readAt(local.size.toLong(), ByteArray(10), 0, 10))
        } finally {
            ds.close()
        }
    }

    @Test
    fun userLogin() {
        val (_, list) = Nas.openRoot(cfg(share = "priv", user = "testuser", password = "pass123"), Prefs.SORT_NAME_ASC, useShared = false)
        assertTrue(list.any { it.name == "big.mp4" })
        val shares = Nas.listShares(cfg(share = "priv", user = "testuser", password = "pass123"))
        println("共有フォルダ: $shares")
        assertTrue(shares.containsAll(listOf("priv", "pub")))
    }

    @Test
    fun wrongPassword_givesFriendlyMessage() {
        try {
            Nas.openRoot(cfg(share = "priv", user = "testuser", password = "wrong"), Prefs.SORT_NAME_ASC, useShared = false)
            throw AssertionError("ログインできてしまった")
        } catch (e: SmbException) {
            val msg = friendlyError(e, cfg())
            println("パスワード違い: $msg / $e")
            assertTrue(msg, msg.contains("ログイン") || msg.contains("権限"))
        }
    }

    @Test
    fun guestOnPrivateShare_isRefused() {
        try {
            Nas.openRoot(cfg(share = "priv"), Prefs.SORT_NAME_ASC, useShared = false)
            throw AssertionError("ゲストで見えてしまった")
        } catch (e: SmbException) {
            val msg = friendlyError(e, cfg(share = "priv"))
            println("ゲストで非公開フォルダ: $msg / $e")
            assertTrue(msg, msg.contains("ログイン") || msg.contains("権限"))
        }
    }

    @Test
    fun wrongShareName_givesFriendlyMessage() {
        try {
            Nas.openRoot(cfg(share = "nothere"), Prefs.SORT_NAME_ASC, useShared = false)
            throw AssertionError("存在しない共有に接続できてしまった")
        } catch (e: SmbException) {
            val msg = friendlyError(e, cfg(share = "nothere"))
            println("共有名違い: $msg / $e")
            assertTrue(msg, msg.contains("共有フォルダ"))
        }
    }

    @Test
    fun wrongHost_givesFriendlyMessage() {
        try {
            Nas.openRoot(NasConfig("192.0.2.1", "pub", "", "", ""), Prefs.SORT_NAME_ASC, useShared = false)
            throw AssertionError("存在しないNASに接続できてしまった")
        } catch (e: Exception) {
            val msg = friendlyError(e, cfg())
            println("アドレス違い: $msg / $e")
            assertTrue(msg, msg.contains("接続できません") || msg.contains("見つかりません"))
        }
    }

    // ---- 外出先用アドレス（Tailscale）----

    @Test
    fun remote_usedWhenReachable_evenIfHomeIsDown() {
        // 家のアドレスは届かない番号（外出先を想定）、外出先用アドレスは本物のサーバー
        val c = NasConfig("192.0.2.1", "pub", "", "", "", remoteHost = host!!)
        val o = Nas.open(c, Prefs.SORT_NAME_ASC, useShared = false, vpnActive = true)
        assertTrue(o.viaRemote)
        assertEquals(host, o.host)
        assertTrue(o.list.any { it.name == "big.mp4" })
    }

    @Test
    fun remote_triedAfterHome_whenVpnLooksOff() {
        // VPN の判定が外れても、家のアドレスがだめなら外出先用アドレスで続けられる
        val c = NasConfig("192.0.2.1", "pub", "", "", "", remoteHost = host!!)
        val o = Nas.open(c, Prefs.SORT_NAME_ASC, useShared = false, vpnActive = false)
        assertTrue(o.viaRemote)
        assertTrue(o.list.any { it.name == "big.mp4" })
    }

    @Test
    fun home_usedWhenRemoteUnreachable() {
        // 中継用パソコンの電源が切れている時間帯など
        val c = NasConfig(host!!, "pub", "", "", "", remoteHost = "192.0.2.1")
        val o = Nas.open(c, Prefs.SORT_NAME_ASC, useShared = false, vpnActive = true)
        assertFalse(o.viaRemote)
        assertEquals(host, o.host)
    }

    @Test
    fun wrongPassword_isNotRetriedOnOtherAddress() {
        val c = NasConfig(host!!, "priv", "", "testuser", "wrong", remoteHost = "192.0.2.1")
        val start = System.nanoTime()
        try {
            Nas.open(c, Prefs.SORT_NAME_ASC, useShared = false, vpnActive = false)
            throw AssertionError("ログインできてしまった")
        } catch (e: SmbException) {
            assertTrue(Nas.isDefinitiveError(e))
        }
        // 届かない外出先用アドレスで 8 秒待たずに、すぐ「パスワード違い」と出る
        assertTrue("時間がかかりすぎ", (System.nanoTime() - start) / 1_000_000 < 6000)
    }

    @Test
    fun reopenByPath_findsSameFolder() {
        val o = Nas.open(cfg(), Prefs.SORT_NAME_ASC, useShared = false, path = listOf("写真 2024"))
        assertEquals(listOf("inner.jpg"), o.list.map { it.name })
        try {
            Nas.open(cfg(), Prefs.SORT_NAME_ASC, useShared = false, path = listOf("ないフォルダ"))
            throw AssertionError("無いフォルダが開けてしまった")
        } catch (e: java.io.FileNotFoundException) {
            assertTrue(friendlyError(e, cfg()).contains("フォルダが見つかりません"))
        }
    }

    @Test
    fun thumbnailKeys_sameAtHomeAndOutside() {
        try {
            // 同じサーバーを「家のアドレス＝localhost」「外出先用＝127.0.0.1」として扱う
            val c = NasConfig("localhost", "pub", "", "", "", remoteHost = "127.0.0.1")
            val outside = Nas.open(c, Prefs.SORT_NAME_ASC, useShared = true, vpnActive = true)
            assertTrue(outside.viaRemote)
            assertTrue(Nas.usingRemote)
            val home = Nas.open(c, Prefs.SORT_NAME_ASC, useShared = true, vpnActive = false)
            assertFalse(home.viaRemote)
            assertEquals(outside.list.map { it.name }, home.list.map { it.name })
            assertEquals(outside.list.map { it.key }, home.list.map { it.key })
        } finally {
            Nas.reset()
            HostAlias.clear()
        }
    }

    @Test
    fun sharedContext_reusedAcrossCalls() {
        val c = cfg()
        val (root, list) = Nas.openRoot(c, Prefs.SORT_NAME_ASC, useShared = true)
        val again = Nas.list(root, Prefs.SORT_DATE_DESC)
        assertEquals(list.size, again.size)
        assertEquals(Kind.FOLDER, again[0].kind)
        Nas.reset()
    }
}
