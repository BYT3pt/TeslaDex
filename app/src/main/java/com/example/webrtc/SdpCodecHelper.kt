package com.example.webrtc

/**
 * Reorders the SDP `m=video` payload type list so Tesla Chromium hardware-supported codecs
 * (H264 first, VP8 second) are always preferred over AV1/VP9 without stripping any payload types.
 */
object SdpCodecHelper {

    fun preferH264AndVp8(sdp: String): String {
        val lineSeparator = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(lineSeparator).toMutableList()

        val videoMLineIndex = lines.indexOfFirst { it.startsWith("m=video ") }
        if (videoMLineIndex == -1) return sdp

        val h264Pts = mutableListOf<String>()
        val vp8Pts = mutableListOf<String>()
        val rtxByApt = mutableMapOf<String, MutableList<String>>()

        val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+([A-Za-z0-9_-]+)/.*$", RegexOption.IGNORE_CASE)
        val rtxAptRegex = Regex("^a=fmtp:(\\d+)\\s+.*apt=(\\d+).*$", RegexOption.IGNORE_CASE)

        for (i in (videoMLineIndex + 1) until lines.size) {
            val line = lines[i]
            if (line.startsWith("m=")) break

            rtpmapRegex.matchEntire(line)?.let { match ->
                val pt = match.groupValues[1]
                val codec = match.groupValues[2].uppercase()
                when (codec) {
                    "H264" -> h264Pts.add(pt)
                    "VP8" -> vp8Pts.add(pt)
                }
            }
            rtxAptRegex.matchEntire(line)?.let { match ->
                val rtxPt = match.groupValues[1]
                val aptPt = match.groupValues[2]
                rtxByApt.getOrPut(aptPt) { mutableListOf() }.add(rtxPt)
            }
        }

        if (h264Pts.isEmpty() && vp8Pts.isEmpty()) return sdp

        val parts = lines[videoMLineIndex].split(" ")
        if (parts.size <= 4) return sdp

        val header = parts.take(3)
        val existingPts = parts.drop(3)
        val prioritized = LinkedHashSet<String>()

        fun addWithRtx(pts: List<String>) {
            for (pt in pts) {
                if (pt in existingPts) {
                    prioritized.add(pt)
                    rtxByApt[pt]?.forEach { rtx ->
                        if (rtx in existingPts) prioritized.add(rtx)
                    }
                }
            }
        }

        addWithRtx(h264Pts)
        addWithRtx(vp8Pts)
        prioritized.addAll(existingPts)

        lines[videoMLineIndex] = (header + prioritized).joinToString(" ")
        return lines.joinToString(lineSeparator)
    }
}
