package com.ssrad814.nasphoto

import jcifs.smb.SmbFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外出先用アドレス（Tailscale）まわりの決まりごとを確かめるテスト。NAS が無くても動く。
 */
class HostChoiceTest {

    @After
    fun cleanup() {
        HostAlias.clear()
    }

    @Test
    fun noRemote_isExactlyTheOldBehavior() {
        val c = NasConfig("192.168.11.20", "share", "", "", "")
        assertFalse(c.hasRemote)
        // 下調べもせず、家のアドレスだけ
        assertEquals(listOf("192.168.11.20"), Nas.candidateHosts(c, vpnActive = true))
    }

    @Test
    fun sameAddressTwice_isNotRemote() {
        assertFalse(NasConfig("192.168.11.20", "share", "", "", "", remoteHost = " 192.168.11.20 ").hasRemote)
        assertTrue(NasConfig("192.168.11.20", "share", "", "", "", remoteHost = "100.120.39.118").hasRemote)
    }

    @Test
    fun vpnOff_triesHomeFirstWithoutWaiting() {
        val c = NasConfig("192.168.11.20", "share", "", "", "", remoteHost = "100.120.39.118")
        val start = System.nanoTime()
        assertEquals(listOf("192.168.11.20", "100.120.39.118"), Nas.candidateHosts(c, vpnActive = false))
        assertTrue("VPN オフなら下調べで待たない", (System.nanoTime() - start) / 1_000_000 < 500)
    }

    @Test
    fun order_prefersTailscaleWhenReachable() {
        assertEquals(listOf("100.1.1.1", "192.168.11.20"), Nas.orderHosts("192.168.11.20", "100.1.1.1", remoteReachable = true))
        assertEquals(listOf("192.168.11.20", "100.1.1.1"), Nas.orderHosts("192.168.11.20", "100.1.1.1", remoteReachable = false))
    }

    @Test
    fun hostAlias_rewritesOnlyTheRemotePrefix() {
        HostAlias.set("100.120.39.118", "192.168.11.20")
        assertEquals("smb://192.168.11.20/share/写真/a.jpg", HostAlias.canonical("smb://100.120.39.118/share/写真/a.jpg"))
        assertEquals("smb://192.168.11.20/share/a.jpg", HostAlias.canonical("smb://192.168.11.20/share/a.jpg"))
        // 100.120.39.1 は 100.120.39.118 の先頭と同じ文字列だが、別のアドレスなので読み替えない
        assertEquals("smb://100.120.39.1/share/a.jpg", HostAlias.canonical("smb://100.120.39.1/share/a.jpg"))
        HostAlias.set("", "192.168.11.20")
        assertEquals("smb://100.120.39.118/share/a.jpg", HostAlias.canonical("smb://100.120.39.118/share/a.jpg"))
    }

    @Test
    fun thumbnailKey_unchangedForOldDevices_andSharedAcrossHosts() {
        val ctx = Nas.buildContext(NasConfig("x", "s", "", "", ""))
        val homeFile = SmbFile("smb://192.168.11.20/share/a.jpg", ctx)

        // 外出先用アドレスが無い機器（Fire TV）：キーの作り方はこれまでとまったく同じ → 保存済みサムネイルがそのまま使える
        HostAlias.clear()
        val old = Entry(homeFile, "a.jpg", Kind.IMAGE, 10, 20)
        assertEquals(sha1("${homeFile.path}|10|20"), old.key)

        // 外出先用アドレスで開いた同じ写真は、家で開いたときと同じキーになる
        HostAlias.set("100.120.39.118", "192.168.11.20")
        val viaRemote = Entry(SmbFile("smb://100.120.39.118/share/a.jpg", ctx), "a.jpg", Kind.IMAGE, 10, 20)
        val viaHome = Entry(SmbFile("smb://192.168.11.20/share/a.jpg", ctx), "a.jpg", Kind.IMAGE, 10, 20)
        assertEquals(old.key, viaHome.key)
        assertEquals(viaHome.key, viaRemote.key)

        // ファイルが更新されたら別のキー
        val changed = Entry(SmbFile("smb://100.120.39.118/share/a.jpg", ctx), "a.jpg", Kind.IMAGE, 11, 20)
        assertNotEquals(viaRemote.key, changed.key)
    }
}
