package com.ssrad814.nasphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** 「テレビに映す」の指示のやりとりを確かめるテスト（テレビやタブレットが無くても動く） */
class CastTest {

    @Test
    fun show_roundTrip_keepsJapaneseAndSymbols() {
        val folder = listOf("写真 2024", "運動会 & 発表会", "100%")
        val line = CastProtocol.show("share", folder, "IMG_0001 (1)=a+b.JPG", play = false)
        assertFalse("1 行に収まる", line.contains('\n'))
        val m = CastProtocol.decode(line)!!
        assertEquals("show", m.head)
        assertEquals("share", m.first("share"))
        assertEquals(folder, m.all("f"))
        assertEquals("IMG_0001 (1)=a+b.JPG", m.first("name"))
        assertEquals("0", m.first("play"))
        assertEquals("1", CastProtocol.decode(CastProtocol.show("share", emptyList(), "a.mp4", play = true))!!.first("play"))
        assertEquals(emptyList<String>(), CastProtocol.decode(CastProtocol.show("share", emptyList(), "a.mp4", true))!!.all("f"))
    }

    @Test
    fun decode_rejectsOtherData() {
        assertNull(CastProtocol.decode("GET / HTTP/1.1"))
        assertNull(CastProtocol.decode("OUCHI1"))
        assertNull(CastProtocol.decode("OUCHI1 Show x=1"))
        assertNull(CastProtocol.decode("OUCHI1 RM -rf"))
        // 知らない指示名は読めても、テレビ側で「対応していません」と断る
        assertNotNull(CastProtocol.decode(CastProtocol.encode("hello")))
        assertEquals("toggle", CastProtocol.decode(CastProtocol.encode("toggle"))!!.head)
    }

    @Test
    fun responses_roundTrip() {
        val ok = CastProtocol.parseResponse(CastProtocol.ok(listOf("name" to "リビングの Fire TV")))
        assertTrue(ok.ok)
        assertEquals("リビングの Fire TV", ok.first("name"))
        assertTrue(CastProtocol.parseResponse(CastProtocol.ok()).ok)

        val msg = "NAS に接続できません。\n電源を確認してください。"
        val errLine = CastProtocol.err(msg)
        assertFalse("改行は 1 行の中にエンコードされる", errLine.contains('\n'))
        val err = CastProtocol.parseResponse(errLine)
        assertFalse(err.ok)
        assertEquals(msg, err.message)

        assertFalse(CastProtocol.parseResponse("something else").ok)
    }

    @Test
    fun status_roundTrip() {
        val st = CastStatus("運動会 & 発表会.mp4", video = true, positionMs = 61_500, durationMs = 300_000, playing = true, downloadPct = -1)
        val r = CastProtocol.parseResponse(CastProtocol.ok(CastProtocol.statusParams(st)))
        val back = CastProtocol.parseStatus(r)!!
        assertEquals(st.name, back.name)
        assertTrue(back.video)
        assertEquals(61_500, back.positionMs)
        assertEquals(300_000, back.durationMs)
        assertTrue(back.playing)
        assertEquals(-1, back.downloadPct)
        // 読み込み中
        val dl = CastProtocol.parseStatus(CastProtocol.parseResponse(CastProtocol.ok(CastProtocol.statusParams(CastStatus("a.mp4", true, 0, 0, false, 42)))))!!
        assertEquals(42, dl.downloadPct)
        // 何も表示していない
        assertFalse(CastProtocol.parseStatus(CastProtocol.parseResponse(CastProtocol.ok(CastProtocol.statusParams(null))))!!.video)
        // 古いテレビ（対応していない）
        assertNull(CastProtocol.parseStatus(CastProtocol.parseResponse(CastProtocol.err("この指示には対応していません"))))
        // 位置を動かす指示
        assertEquals("12345", CastProtocol.decode(CastProtocol.encode("seek", listOf("ms" to "12345")))!!.first("ms"))
    }

    @Test
    fun safeNames() {
        assertTrue(CastProtocol.isSafeName("写真 2024"))
        assertTrue(CastProtocol.isSafeName("IMG_0001.HEIC"))
        assertFalse(CastProtocol.isSafeName(""))
        assertFalse(CastProtocol.isSafeName(".."))
        assertFalse(CastProtocol.isSafeName("."))
        assertFalse(CastProtocol.isSafeName("a/b"))
        assertFalse(CastProtocol.isSafeName("a\\b"))
        assertFalse(CastProtocol.isSafeName("a\nb"))
    }

    @Test
    fun readLine_limitsLength() {
        assertEquals("abc", CastProtocol.readLine(ByteArrayInputStream("abc\nrest".toByteArray())))
        assertEquals("日本語", CastProtocol.readLine(ByteArrayInputStream("日本語".toByteArray())))
        assertNull(CastProtocol.readLine(ByteArrayInputStream(ByteArray(0))))
        try {
            CastProtocol.readLine(ByteArrayInputStream(ByteArray(10_000) { 'a'.code.toByte() }), 8192)
            throw AssertionError("長すぎる行を読んでしまった")
        } catch (expected: IOException) {
        }
    }

    @Test
    fun onlyHomeNetworkIsAccepted() {
        assertTrue(CastReceiver.isLocal(InetAddress.getByName("192.168.11.25")))
        assertTrue(CastReceiver.isLocal(InetAddress.getByName("10.0.0.5")))
        assertTrue(CastReceiver.isLocal(InetAddress.getByName("127.0.0.1")))
        assertFalse("Tailscale のアドレスからは受け付けない", CastReceiver.isLocal(InetAddress.getByName("100.120.39.118")))
        assertFalse(CastReceiver.isLocal(InetAddress.getByName("8.8.8.8")))
        assertFalse(CastReceiver.isLocal(null))
    }

    @Test
    fun senderAndReceiver_talkOverTheNetwork() {
        ServerSocket().use { ss ->
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val port = ss.localPort
            val received = ArrayList<CastProtocol.Message>()
            val server = thread {
                repeat(3) {
                    val s = ss.accept()
                    CastReceiver.handleConnection(s) { m ->
                        synchronized(received) { received.add(m) }
                        when (m.head) {
                            "hello" -> CastProtocol.ok(listOf("name" to "リビングのテレビ"))
                            "show" -> if (m.first("share") == "share") CastProtocol.ok() else CastProtocol.err("共有フォルダが違います")
                            else -> CastProtocol.err("?")
                        }
                    }
                }
            }

            val t = CastSender.hello("127.0.0.1", port)
            assertNotNull(t)
            assertEquals("リビングのテレビ", t!!.name)
            assertEquals(port, t.port)

            val ok = CastSender.request("127.0.0.1", port, CastProtocol.show("share", listOf("写真 2024"), "inner.jpg", false))
            assertTrue(ok.ok)

            val ng = CastSender.request("127.0.0.1", port, CastProtocol.show("other", emptyList(), "a.jpg", false))
            assertFalse(ng.ok)
            assertEquals("共有フォルダが違います", ng.message)

            server.join(5000)
            synchronized(received) {
                assertEquals(listOf("hello", "show", "show"), received.map { it.head })
                assertEquals(listOf("写真 2024"), received[1].all("f"))
            }
        }
    }

    @Test
    fun noTv_isReportedQuickly() {
        // 誰も待っていないポート → すぐ「見つからない」
        val free = ServerSocket(0).use { it.localPort }
        val start = System.nanoTime()
        assertNull(CastSender.hello("127.0.0.1", free))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3000)
        try {
            CastSender.request("127.0.0.1", free, CastProtocol.encode("hello"))
            throw AssertionError("つながってしまった")
        } catch (e: Exception) {
            assertTrue(CastSender.isGone(e))
            assertTrue(CastSender.describe(e).contains("おうちアルバム"))
        }
    }
}
