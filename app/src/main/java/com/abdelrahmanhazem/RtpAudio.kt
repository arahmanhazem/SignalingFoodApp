
package com.abdelrahmanhazem

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

class RtpAudio {

    companion object {
        const val SAMPLE_RATE = 8000
        const val PAYLOAD_TYPE = 0
        const val HEADER_SIZE = 12

        // 20 ms of audio at 8000 samples per second.
        const val SAMPLES_PER_PACKET = 160
    }

    // Each RTP session has its own sequence number, timestamp and SSRC.
    private var sequenceNumber = Random().nextInt(65536)
    private var timestamp = Random().nextInt()
    private val ssrc = Random().nextInt()

    // Converts recorded PCM audio into an RTP packet.
    fun createPacket(pcm: ByteArray, length: Int): ByteArray {

        require(length in 1..pcm.size && length % 2 == 0) {
            "PCM length must be positive and contain complete 16-bit samples"
        }

        val sampleCount = length / 2
        val packet = ByteArray(HEADER_SIZE + sampleCount)

        // RTP version 2, no padding, no extension, no CSRC.
        packet[0] = 0x80.toByte()

        // Payload type 0 = PCMU.
        packet[1] = PAYLOAD_TYPE.toByte()

        // Sequence number: increases with every RTP packet.
        packet[2] = (sequenceNumber shr 8).toByte()
        packet[3] = sequenceNumber.toByte()

        // Timestamp: increases by the number of audio samples.
        packet[4] = (timestamp shr 24).toByte()
        packet[5] = (timestamp shr 16).toByte()
        packet[6] = (timestamp shr 8).toByte()
        packet[7] = timestamp.toByte()

        // SSRC identifies this RTP stream.
        packet[8] = (ssrc shr 24).toByte()
        packet[9] = (ssrc shr 16).toByte()
        packet[10] = (ssrc shr 8).toByte()
        packet[11] = ssrc.toByte()

        // Convert each signed 16-bit PCM sample to one PCMU byte.
        for (i in 0 until sampleCount) {

            val low = pcm[i * 2].toInt() and 0xFF
            val high = pcm[i * 2 + 1].toInt()

            val sample = (high shl 8) or low

            packet[HEADER_SIZE + i] = linearToUlaw(sample).toByte()
        }

        sequenceNumber = (sequenceNumber + 1) and 0xFFFF
        timestamp += sampleCount

        return packet
    }

    // Extracts and decodes the PCMU audio payload from an RTP packet.
    fun decodePacket(packet: ByteArray, length: Int): ByteArray? {

        if (length < HEADER_SIZE) return null

        val firstByte = packet[0].toInt() and 0xFF
        val secondByte = packet[1].toInt() and 0xFF

        val version = firstByte shr 6
        if (version != 2) return null

        val padding = (firstByte and 0x20) != 0
        val extension = (firstByte and 0x10) != 0
        val csrcCount = firstByte and 0x0F

        val payloadType = secondByte and 0x7F
        if (payloadType != PAYLOAD_TYPE) return null

        // Skip the fixed header and any CSRC identifiers.
        var payloadStart = HEADER_SIZE + (csrcCount * 4)

        if (payloadStart > length) return null

        // Skip the RTP extension if one is present.
        if (extension) {

            if (payloadStart + 4 > length) return null

            val extensionLength =
                ((packet[payloadStart + 2].toInt() and 0xFF) shl 8) or
                        (packet[payloadStart + 3].toInt() and 0xFF)

            payloadStart += 4 + (extensionLength * 4)

            if (payloadStart > length) return null
        }

        var payloadEnd = length

        // Remove padding bytes if the padding bit is set.
        if (padding) {

            val paddingLength = packet[length - 1].toInt() and 0xFF

            if (paddingLength == 0 ||
                paddingLength > length - payloadStart
            ) {
                return null
            }

            payloadEnd -= paddingLength
        }

        val payloadLength = payloadEnd - payloadStart
        if (payloadLength <= 0) return null

        // Each PCMU byte becomes one 16-bit PCM sample.
        val pcm = ByteArray(payloadLength * 2)

        for (i in 0 until payloadLength) {

            val sample = ulawToLinear(
                packet[payloadStart + i].toInt() and 0xFF
            )

            pcm[i * 2] = sample.toByte()
            pcm[i * 2 + 1] = (sample shr 8).toByte()
        }

        return pcm
    }

    // Converts a 16-bit signed linear PCM sample to G.711 PCMU.
    private fun linearToUlaw(sample: Int): Int {

        val BIAS = 0x84
        val CLIP = 32635

        var pcm = sample
        var mask: Int

        if (pcm < 0) {
            pcm = BIAS - pcm
            mask = 0x7F
        } else {
            pcm += BIAS
            mask = 0xFF
        }

        if (pcm > CLIP) pcm = CLIP

        var exponent = 7
        var expMask = 0x4000

        while (exponent > 0 && (pcm and expMask) == 0) {
            exponent--
            expMask = expMask shr 1
        }

        val mantissa = (pcm shr (exponent + 3)) and 0x0F

        return (mask xor ((exponent shl 4) or mantissa)) and 0xFF
    }

    // Converts one G.711 PCMU byte back to signed 16-bit PCM.
    private fun ulawToLinear(value: Int): Int {

        val ulaw = value.inv() and 0xFF

        val sign = ulaw and 0x80
        val exponent = (ulaw shr 4) and 0x07
        val mantissa = ulaw and 0x0F

        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84

        return if (sign != 0) -sample else sample
    }
}
