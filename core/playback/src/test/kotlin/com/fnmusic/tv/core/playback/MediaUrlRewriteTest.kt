package com.fnmusic.tv.core.playback

import android.net.Uri
import com.fnmusic.tv.core.model.ConnectionRuntime
import org.junit.Assert.assertEquals
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MediaUrlRewriteTest {
    @After
    fun tearDown() {
        ConnectionRuntime.clear()
    }

    @Test
    fun `rewrite swaps origin to active base and keeps path and query`() {
        ConnectionRuntime.publish("http://192.168.1.10:5666/music/api/v1/", false)
        val old = Uri.parse("http://10.0.0.5:5666/music/api/v1/track/stream?guid=abc123&x=1")
        assertEquals(
            "http://192.168.1.10:5666/music/api/v1/track/stream?guid=abc123&x=1",
            rewriteMediaUri(old).toString(),
        )
    }

    @Test
    fun `rewrite switches http origin to relay https origin`() {
        ConnectionRuntime.publish("https://myid.5ddd.com/music/api/v1/", true)
        val old = Uri.parse("http://192.168.1.10:5666/music/api/v1/track/stream?guid=zzz")
        assertEquals(
            "https://myid.5ddd.com/music/api/v1/track/stream?guid=zzz",
            rewriteMediaUri(old).toString(),
        )
    }

    @Test
    fun `rewrite is a no-op when there is no active endpoint`() {
        val old = Uri.parse("http://192.168.1.10:5666/music/api/v1/track/stream?guid=abc")
        assertEquals(old, rewriteMediaUri(old))
    }
}
