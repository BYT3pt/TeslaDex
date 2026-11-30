package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.shizuku.ShizukuTouchpadInjector
import com.example.webrtc.DexWebRtcPublisher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("DeXLink", appName)
  }

  @Test
  fun `free stun servers configured without turn`() {
    val servers = DexWebRtcPublisher.FREE_STUN_SERVERS
    assertEquals(3, servers.size)
    assertTrue(servers.all { it.startsWith("stun:") })
    assertTrue(servers.contains("stun:stun.l.google.com:19302"))
    assertTrue(servers.contains("stun:stun1.l.google.com:19302"))
    assertTrue(servers.contains("stun:stun.cloudflare.com:3478"))
  }

  @Test
  fun `extract ice candidate types for diagnostics`() {
    assertEquals(
      "host",
      DexWebRtcPublisher.extractCandidateType(
        "candidate:1 1 udp 2122260223 192.168.43.1 54321 typ host generation 0"
      )
    )
    assertEquals(
      "srflx",
      DexWebRtcPublisher.extractCandidateType(
        "candidate:2 1 udp 1686052607 203.0.113.5 41234 typ srflx raddr 10.0.0.2 rport 54321"
      )
    )
  }

  @Test
  fun `encode text for android input command safely`() {
    val encoded = ShizukuTouchpadInjector.encodeTextForAndroidInput("Navegação São João's")
    assertEquals("Navegacao%sSao%sJoao's", encoded)
    assertEquals("Navegacao%sSao%sJoao'\\''s", ShizukuTouchpadInjector.escapeForSingleQuotes(encoded))
  }
}
