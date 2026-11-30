package com.example.webrtc

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Lightweight, dependency-free MQTT 3.1.1 binary packet encoder and streaming frame decoder
 * designed for MQTT over WebSocket (`wss://broker.emqx.io:8084/mqtt`).
 */
internal sealed class MqttIncomingPacket {
    data class ConnAck(val sessionPresent: Boolean, val returnCode: Int) : MqttIncomingPacket()
    data class Publish(
        val topic: String,
        val payload: String,
        val qos: Int,
        val retain: Boolean,
        val packetId: Int?
    ) : MqttIncomingPacket()
    data class SubAck(val packetId: Int) : MqttIncomingPacket()
    data object PingResp : MqttIncomingPacket()
    data class Other(val packetType: Int) : MqttIncomingPacket()
}

internal object MqttPacketCodec {

    const val TYPE_CONNECT = 1
    const val TYPE_CONNACK = 2
    const val TYPE_PUBLISH = 3
    const val TYPE_PUBACK = 4
    const val TYPE_SUBSCRIBE = 8
    const val TYPE_SUBACK = 9
    const val TYPE_PINGREQ = 12
    const val TYPE_PINGRESP = 13
    const val TYPE_DISCONNECT = 14

    fun encodeConnect(
        clientId: String,
        keepAliveSeconds: Int,
        willTopic: String? = null,
        willMessage: String? = null,
        willRetain: Boolean = true
    ): ByteArray {
        val body = ByteArrayOutputStream()
        // Protocol Name "MQTT" + Level 4 (MQTT 3.1.1)
        writeUtf8(body, "MQTT")
        body.write(0x04)

        val hasWill = !willTopic.isNullOrEmpty() && willMessage != null
        var connectFlags = 0x02 // Clean Session = 1
        if (hasWill) {
            connectFlags = connectFlags or 0x04 // Will Flag = 1 (QoS 0)
            if (willRetain) {
                connectFlags = connectFlags or 0x20 // Will Retain = 1
            }
        }
        body.write(connectFlags)

        val ka = keepAliveSeconds.coerceIn(5, 65535)
        body.write((ka ushr 8) and 0xFF)
        body.write(ka and 0xFF)

        writeUtf8(body, clientId)
        if (hasWill) {
            writeUtf8(body, willTopic!!)
            writeUtf8(body, willMessage!!)
        }

        return wrapPacket(fixedHeader = 0x10, body = body.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topics: List<String>, qos: Int = 0): ByteArray {
        val body = ByteArrayOutputStream()
        body.write((packetId ushr 8) and 0xFF)
        body.write(packetId and 0xFF)
        for (topic in topics) {
            writeUtf8(body, topic)
            body.write(qos and 0x03)
        }
        // SUBSCRIBE fixed header MUST have flags = 0010 -> 0x82
        return wrapPacket(fixedHeader = 0x82, body = body.toByteArray())
    }

    fun encodePublish(topic: String, payload: String, retain: Boolean = false): ByteArray {
        val body = ByteArrayOutputStream()
        writeUtf8(body, topic)
        body.write(payload.toByteArray(StandardCharsets.UTF_8))
        val fixedHeader = if (retain) 0x31 else 0x30 // QoS 0
        return wrapPacket(fixedHeader = fixedHeader, body = body.toByteArray())
    }

    fun encodePubAck(packetId: Int): ByteArray = byteArrayOf(
        0x40.toByte(),
        0x02.toByte(),
        ((packetId ushr 8) and 0xFF).toByte(),
        (packetId and 0xFF).toByte()
    )

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00.toByte())

    fun encodeDisconnect(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00.toByte())

    private fun wrapPacket(fixedHeader: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write(fixedHeader)
        writeRemainingLength(out, body.size)
        out.write(body)
        return out.toByteArray()
    }

    private fun writeRemainingLength(out: ByteArrayOutputStream, length: Int) {
        var value = length
        do {
            var encodedByte = value and 0x7F
            value = value ushr 7
            if (value > 0) {
                encodedByte = encodedByte or 0x80
            }
            out.write(encodedByte)
        } while (value > 0)
    }

    private fun writeUtf8(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }
}

/**
 * Stateful streaming parser that safely handles concatenated or fragmented MQTT 3.1.1 packets
 * delivered over WebSocket binary frames.
 */
internal class MqttFrameDecoder {
    private var buffer = ByteArray(0)

    fun reset() {
        buffer = ByteArray(0)
    }

    fun feed(chunk: ByteArray): List<MqttIncomingPacket> {
        if (chunk.isEmpty()) return emptyList()
        val combined = ByteArray(buffer.size + chunk.size)
        System.arraycopy(buffer, 0, combined, 0, buffer.size)
        System.arraycopy(chunk, 0, combined, buffer.size, chunk.size)
        buffer = combined

        val packets = mutableListOf<MqttIncomingPacket>()
        var offset = 0

        while (offset < buffer.size) {
            if (buffer.size - offset < 2) break

            val headerByte = buffer[offset].toInt() and 0xFF
            var multiplier = 1
            var remainingLength = 0
            var lengthBytes = 0
            var decodedLength = false

            var idx = offset + 1
            while (idx < buffer.size && lengthBytes < 4) {
                val encoded = buffer[idx].toInt() and 0xFF
                remainingLength += (encoded and 0x7F) * multiplier
                lengthBytes += 1
                idx += 1
                if ((encoded and 0x80) == 0) {
                    decodedLength = true
                    break
                }
                multiplier *= 128
            }

            if (!decodedLength) {
                if (lengthBytes >= 4) {
                    // Malformed remaining length -> reset stream buffer
                    buffer = ByteArray(0)
                    return packets
                }
                break
            }

            val totalPacketSize = 1 + lengthBytes + remainingLength
            if (buffer.size - offset < totalPacketSize) {
                break // Wait for more WebSocket bytes
            }

            val payloadStart = offset + 1 + lengthBytes
            val payloadEnd = payloadStart + remainingLength
            parsePacket(headerByte, buffer, payloadStart, payloadEnd)?.let { packets.add(it) }
            offset += totalPacketSize
        }

        buffer = if (offset >= buffer.size) {
            ByteArray(0)
        } else {
            buffer.copyOfRange(offset, buffer.size)
        }
        return packets
    }

    private fun parsePacket(
        headerByte: Int,
        data: ByteArray,
        start: Int,
        end: Int
    ): MqttIncomingPacket? {
        val packetType = (headerByte ushr 4) and 0x0F
        val length = end - start

        return when (packetType) {
            MqttPacketCodec.TYPE_CONNACK -> {
                if (length < 2) return null
                val sessionPresent = (data[start].toInt() and 0x01) != 0
                val returnCode = data[start + 1].toInt() and 0xFF
                MqttIncomingPacket.ConnAck(sessionPresent, returnCode)
            }
            MqttPacketCodec.TYPE_PUBLISH -> {
                if (length < 2) return null
                val qos = (headerByte ushr 1) and 0x03
                val retain = (headerByte and 0x01) != 0
                val topicLen = ((data[start].toInt() and 0xFF) shl 8) or (data[start + 1].toInt() and 0xFF)
                var cursor = start + 2
                if (cursor + topicLen > end) return null
                val topic = String(data, cursor, topicLen, StandardCharsets.UTF_8)
                cursor += topicLen

                val packetId = if (qos > 0) {
                    if (cursor + 2 > end) return null
                    val pid = ((data[cursor].toInt() and 0xFF) shl 8) or (data[cursor + 1].toInt() and 0xFF)
                    cursor += 2
                    pid
                } else {
                    null
                }

                val payloadText = if (cursor <= end) {
                    String(data, cursor, end - cursor, StandardCharsets.UTF_8)
                } else {
                    ""
                }
                MqttIncomingPacket.Publish(
                    topic = topic,
                    payload = payloadText,
                    qos = qos,
                    retain = retain,
                    packetId = packetId
                )
            }
            MqttPacketCodec.TYPE_SUBACK -> {
                if (length < 2) return null
                val pid = ((data[start].toInt() and 0xFF) shl 8) or (data[start + 1].toInt() and 0xFF)
                MqttIncomingPacket.SubAck(pid)
            }
            MqttPacketCodec.TYPE_PINGRESP -> MqttIncomingPacket.PingResp
            else -> MqttIncomingPacket.Other(packetType)
        }
    }
}
