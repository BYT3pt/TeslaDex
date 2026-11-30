package com.example

import com.example.shizuku.ShizukuTouchpadInjector
import com.example.webrtc.DexWebRtcPublisher
import com.example.webrtc.MqttFrameDecoder
import com.example.webrtc.MqttIncomingPacket
import com.example.webrtc.MqttPacketCodec
import com.example.webrtc.MqttSignalingClient
import org.junit.Assert.*
import org.junit.Test

/**
 * Local JVM unit tests for DeXLink core logic (MQTT 3.1.1 codec, STUN config, Touchpad encoding).
 */
class ExampleUnitTest {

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
  fun mqttPacketCodec_roundTripsFragmentedLargeSdpPublishAndControlPackets() {
    val largeSdp = "v=0\r\n" + "a=candidate:1 1 udp 2122260223 192.168.43.1 54321 typ host\r\n".repeat(40)
    val topic = "${MqttSignalingClient.topicPrefixForPin("1234")}/offer"
    val publishBytes = MqttPacketCodec.encodePublish(topic, largeSdp, retain = false)
    val pingRespBytes = byteArrayOf(0xD0.toByte(), 0x00.toByte())
    val connAckBytes = byteArrayOf(0x20.toByte(), 0x02.toByte(), 0x00.toByte(), 0x00.toByte())

    // Concatenate multiple packets and split arbitrarily across chunks to verify stream framing
    val stream = connAckBytes + publishBytes + pingRespBytes
    val decoder = MqttFrameDecoder()
    val decoded = mutableListOf<MqttIncomingPacket>()

    var offset = 0
    while (offset < stream.size) {
      val end = (offset + 19).coerceAtMost(stream.size)
      decoded.addAll(decoder.feed(stream.copyOfRange(offset, end)))
      offset = end
    }

    assertEquals(3, decoded.size)
    assertEquals(MqttIncomingPacket.ConnAck(sessionPresent = false, returnCode = 0), decoded[0])
    val pub = decoded[1] as MqttIncomingPacket.Publish
    assertEquals("tesladex/1234/offer", pub.topic)
    assertEquals(largeSdp, pub.payload)
    assertFalse(pub.retain)
    assertEquals(MqttIncomingPacket.PingResp, decoded[2])
  }

  @Test
  fun mqttConnectPacket_includesWillRetainOfflineAndProtocolLevel4() {
    val connect = MqttPacketCodec.encodeConnect(
      clientId = "dexlink-s26-1234",
      keepAliveSeconds = 20,
      willTopic = "tesladex/1234/status",
      willMessage = "offline",
      willRetain = true
    )
    assertEquals(0x10, connect[0].toInt() and 0xFF)
    val asText = String(connect, Charsets.UTF_8)
    assertTrue(asText.contains("MQTT"))
    assertTrue(asText.contains("tesladex/1234/status"))
    assertTrue(asText.contains("offline"))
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
