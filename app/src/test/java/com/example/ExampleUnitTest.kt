package com.example

import com.example.shizuku.ShizukuTouchpadInjector
import com.example.webrtc.DexWebRtcPublisher
import org.junit.Assert.*
import org.junit.Test

/**
 * Local JVM unit tests for DeXLink core logic.
 */
class ExampleUnitTest {
  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun freeStunServers_containsOnlyPublicStunWithoutTurn() {
    val servers = DexWebRtcPublisher.FREE_STUN_SERVERS
    assertEquals(3, servers.size)
    assertTrue(servers.all { it.startsWith("stun:") })
    assertTrue(servers.contains("stun:stun.l.google.com:19302"))
    assertTrue(servers.contains("stun:stun1.l.google.com:19302"))
    assertTrue(servers.contains("stun:stun.cloudflare.com:3478"))
  }

  @Test
  fun extractCandidateTypes_detectsHostAndSrflx() {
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
  fun encodeTextForAndroidInput_handlesAccentsSpacesAndQuotes() {
    val encoded = ShizukuTouchpadInjector.encodeTextForAndroidInput("Navegação São João's")
    assertEquals("Navegacao%sSao%sJoao's", encoded)
    assertEquals("Navegacao%sSao%sJoao'\\''s", ShizukuTouchpadInjector.escapeForSingleQuotes(encoded))
  }
}
