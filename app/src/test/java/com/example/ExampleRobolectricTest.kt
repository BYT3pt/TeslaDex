package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.shizuku.ShizukuTouchpadInjector
import com.example.webrtc.DexWebRtcPublisher
import com.example.webrtc.TurnIceConfigResolver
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
  fun `parse metered turn credentials json array`() {
    val sampleJson = """
      [
        { "urls": "stun:stun.relay.metered.ca:80" },
        { "urls": "turn:global.relay.metered.ca:443?transport=tcp", "username": "u1", "credential": "p1" },
        { "urls": ["turns:global.relay.metered.ca:443?transport=tcp"], "username": "u2", "credential": "p2" }
      ]
    """.trimIndent()

    val parsed = TurnIceConfigResolver.parseIceServerJsonArray(sampleJson)
    assertEquals(3, parsed.size)
    assertEquals(2, parsed.count { it.isTurn })
    assertEquals("u1", parsed[1].username)
    assertEquals("p1", parsed[1].credential)
    assertTrue(parsed[2].urls.first().startsWith("turns:"))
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
    assertEquals(
      "relay",
      DexWebRtcPublisher.extractCandidateType(
        "candidate:3 1 tcp 41885439 198.51.100.8 443 typ relay raddr 203.0.113.5 rport 41234"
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
