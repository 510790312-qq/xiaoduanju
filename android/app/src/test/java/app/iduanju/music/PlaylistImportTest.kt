package app.iduanju.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistImportTest {
    @Test fun neteaseLink() {
        assertEquals("netease" to "123456",
            parseExternalPlaylistLink("https://music.163.com/playlist?id=123456&userid=1"))
        assertEquals("netease" to "789",
            parseExternalPlaylistLink("分享歌单 https://music.163.com/playlist/789/?userid=2"))
    }
    @Test fun qqAndKugouAndKuwo() {
        assertEquals("qq" to "98765", parseExternalPlaylistLink("https://y.qq.com/n/ryqq/playlist/98765"))
        assertEquals("kugou" to "abc_123",
            parseExternalPlaylistLink("https://www.kugou.com/songlist/gcid_abc/?global_collection_id=abc_123"))
        assertEquals("kuwo" to "555", parseExternalPlaylistLink("https://www.kuwo.cn/playlist_detail/555"))
    }
    @Test fun qishuiShareTextAndShortLink() {
        assertEquals("qishui" to "https://qishui.douyin.com/s/abc123/",
            parseExternalPlaylistLink("我在汽水音乐发现一个歌单，快来听 https://qishui.douyin.com/s/abc123/ 复制打开"))
        assertEquals("qishui" to "123456789",
            parseExternalPlaylistLink("https://music.douyin.com/qishui/share/playlist?playlist_id=123456789"))
    }
    @Test fun bareIdAndGarbage() {
        assertEquals("netease" to "12345678", parseExternalPlaylistLink("12345678"))
        assertNull(parseExternalPlaylistLink("hello"))
        assertNull(parseExternalPlaylistLink(""))
    }
}
