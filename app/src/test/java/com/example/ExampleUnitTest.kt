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
  fun extractCandidateTypes_detectsHostSrflxRelay() {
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
  fun encodeTextForAndroidInput_handlesAccentsSpacesAndQuotes() {
    val encoded = ShizukuTouchpadInjector.encodeTextForAndroidInput("Navegação São João's")
    assertEquals("Navegacao%sSao%sJoao's", encoded)
    assertEquals("Navegacao%sSao%sJoao'\\''s", ShizukuTouchpadInjector.escapeForSingleQuotes(encoded))
  }
}
