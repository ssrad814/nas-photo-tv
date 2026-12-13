package com.ssrad814.nasphoto

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** 「テレビに映す」の中継（タブレット → テレビ）を確かめるテスト */
class CastRelayTest {

    @After
    fun cleanup() {
        CastRelayServer.stop()
    }

    private class Bytes(override val name: String, val data: ByteArray) : CastRelayServer.Source {
        override val size: Long get() = data.size.toLong()
        override fun open(start: Long): InputStream = ByteArrayInputStream(data, start.toInt(), data.size - start.toInt())
    }

    private fun data(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    @Test
    fun parseRange_cases() {
        assertNull(CastRelay.parseRange(null, 100))
        assertNull(CastRelay.parseRange("items=0-1", 100))
        assertNull(CastRelay.parseRange("bytes=0-1,5-6", 100))
        CastRelay.parseRange("bytes=10-", 100)!!.let { assertEquals(10, it.start); assertEquals(99, it.end) }
        CastRelay.parseRange("bytes=10-19", 100)!!.let { assertEquals(10, it.start); assertEquals(19, it.end); assertEquals(10, it.length) }
        CastRelay.parseRange("bytes=90-500", 100)!!.let { assertEquals(99, it.end) }
        CastRelay.parseRange("bytes=-30", 100)!!.let { assertEquals(70, it.start); assertEquals(99, it.end) }
        CastRelay.parseRange("bytes=-300", 100)!!.let { assertEquals(0, it.start) }
        assertTrue(CastRelay.parseRange("bytes=100-", 100)!!.let { it.start > it.end })
        assertTrue(CastRelay.parseRange("bytes=50-10", 100)!!.let { it.start > it.end })
    }

    @Test
    fun mimeTypes() {
        assertEquals("image/jpeg", CastRelay.mimeOf("IMG_0001.JPG"))
        assertEquals("video/mp4", CastRelay.mimeOf("a.mp4"))
        assertEquals("video/quicktime", CastRelay.mimeOf("IMG_0002.MOV"))
        assertEquals("video/mp2t", CastRelay.mimeOf("00001.MTS"))
        assertEquals("application/octet-stream", CastRelay.mimeOf("readme"))
    }

    @Test
    fun relayUrl_onlyHomeNetwork() {
        assertTrue(CastProtocol.isAllowedRelayUrl("http://192.168.1.23:40123/m/abc"))
        assertTrue(CastProtocol.isAllowedRelayUrl("http://10.0.0.8:40123/m/abc"))
        assertFalse("Tailscale のアドレスは使わない", CastProtocol.isAllowedRelayUrl("http://100.120.39.118:40123/m/abc"))
        assertFalse(CastProtocol.isAllowedRelayUrl("http://8.8.8.8/m/abc"))
        assertFalse(CastProtocol.isAllowedRelayUrl("http://127.0.0.1:40123/m/abc"))
        assertFalse(CastProtocol.isAllowedRelayUrl("https://192.168.1.23/m/abc"))
        assertFalse(CastProtocol.isAllowedRelayUrl("http://example.com/m/abc"))
        assertFalse(CastProtocol.isAllowedRelayUrl("http://192.168.1.23:40123/etc/passwd"))
        assertFalse(CastProtocol.isAllowedRelayUrl("not a url"))
    }

    @Test
    fun show_carriesRelayInfo() {
        val m = CastProtocol.decode(CastProtocol.show("share", listOf("運動会"), "a.mp4", true, "http://192.168.1.5:4000/m/xyz", video = true))!!
        assertEquals("http://192.168.1.5:4000/m/xyz", m.first("url"))
        assertEquals("video", m.first("kind"))
        assertEquals(listOf("運動会"), m.all("f"))
        // 中継なし（前の版と同じ形）
        val old = CastProtocol.decode(CastProtocol.show("share", emptyList(), "a.jpg", false))!!
        assertNull(old.first("url"))
    }

    @Test
    fun server_servesWholeFileAndRanges() {
        val content = data(1_000_000)
        val port = CastRelayServer.ensureStarted()
        val path = CastRelayServer.register("k1", Bytes("clip.mp4", content))
        val base = "http://127.0.0.1:$port"

        // 全体（写真の読み込みと同じ）
        assertArrayEquals(content, CastRelay.download(base + path))

        // 途中から（動画のシーク）
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.setRequestProperty("Range", "bytes=500000-500099")
        assertEquals(206, c.responseCode)
        assertEquals("bytes 500000-500099/1000000", c.getHeaderField("Content-Range"))
        assertEquals("video/mp4", c.contentType)
        val part = c.inputStream.use { it.readBytes() }
        assertArrayEquals(content.copyOfRange(500000, 500100), part)
        c.disconnect()

        // 最後から
        val c2 = URL(base + path).openConnection() as HttpURLConnection
        c2.setRequestProperty("Range", "bytes=999990-")
        assertEquals(206, c2.responseCode)
        assertEquals(10, c2.inputStream.use { it.readBytes() }.size)
        c2.disconnect()

        // 範囲外
        val c3 = URL(base + path).openConnection() as HttpURLConnection
        c3.setRequestProperty("Range", "bytes=2000000-")
        assertEquals(416, c3.responseCode)
        c3.disconnect()

        // 同じファイルは同じアドレス
        assertEquals(path, CastRelayServer.register("k1", Bytes("clip.mp4", content)))
    }

    @Test
    fun show_carriesSizeAndId() {
        val m = CastProtocol.decode(
            CastProtocol.show("share", emptyList(), "a.mp4", true, "http://192.168.1.5:4000/m/xyz", video = true, size = 123456789L, id = "0123456789abcdef0123"),
        )!!
        assertEquals("123456789", m.first("size"))
        assertEquals("0123456789abcdef0123", m.first("id"))
    }

    @Test
    fun downloadTo_wholeResumeAndCancel() {
        val content = data(3_000_000)
        val port = CastRelayServer.ensureStarted()
        val url = "http://127.0.0.1:$port" + CastRelayServer.register("dl", Bytes("clip.mp4", content))
        val f = java.io.File.createTempFile("relay", ".part")
        try {
            // 丸ごと
            f.delete()
            var calls = 0
            assertTrue(CastRelay.downloadTo(url, f, content.size.toLong()) { calls++; true })
            assertArrayEquals(content, f.readBytes())
            assertTrue(calls > 1)

            // 途中で止める → 続きから読み込む
            f.delete()
            assertFalse(CastRelay.downloadTo(url, f, content.size.toLong()) { got -> got < 1_000_000 })
            val partial = f.length()
            assertTrue("途中まで残っている（$partial）", partial in 1..content.size.toLong() - 1)
            var first = -1L
            assertTrue(CastRelay.downloadTo(url, f, content.size.toLong()) { got -> if (first < 0) first = got; true })
            assertEquals("続きから始まる", partial, first)
            assertArrayEquals(content, f.readBytes())

            // もう全部ある
            assertTrue(CastRelay.downloadTo(url, f, content.size.toLong()) { throw AssertionError("読み直さない") })
        } finally {
            f.delete()
        }
    }

    @Test
    fun server_refusesUnknownAndAfterStop() {
        val port = CastRelayServer.ensureStarted()
        val path = CastRelayServer.register("k2", Bytes("a.jpg", data(1000)))
        val c = URL("http://127.0.0.1:$port/m/0123456789abcdef").openConnection() as HttpURLConnection
        assertEquals("登録していないファイルは渡さない", 404, c.responseCode)
        c.disconnect()
        val c2 = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
        assertEquals(404, c2.responseCode)
        c2.disconnect()

        CastRelayServer.stop()
        try {
            CastRelay.download("http://127.0.0.1:$port$path")
            throw AssertionError("止めたあとも読めてしまった")
        } catch (expected: java.io.IOException) {
        }
    }
}
