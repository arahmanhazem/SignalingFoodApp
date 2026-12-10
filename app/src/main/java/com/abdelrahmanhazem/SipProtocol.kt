
package com.abdelrahmanhazem

import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

data class SipMessage(
    val startLine: String,
    val headers: Map<String, String>,
    val body: String
) {
    fun header(name: String): String? {
        return headers.entries.firstOrNull {
            it.key.equals(name, ignoreCase = true)
        }?.value
    }
}

object SipProtocol {

    fun newCallId(): String {
        return "${UUID.randomUUID()}@android.local"
    }

    fun newTag(): String {
        return UUID.randomUUID().toString().replace("-", "")
    }

    fun newBranch(): String {
        return "z9hG4bK${UUID.randomUUID().toString().replace("-", "")}"
    }

    fun createSdp(ipAddress: String, rtpPort: Int): String {
        return buildString {
            append("v=0\r\n")
            append("o=- 1 1 IN IP4 $ipAddress\r\n")
            append("s=Android VoIP Call\r\n")
            append("c=IN IP4 $ipAddress\r\n")
            append("t=0 0\r\n")
            append("m=audio $rtpPort RTP/AVP 0\r\n")
            append("a=rtpmap:0 PCMU/8000\r\n")
            append("a=sendrecv\r\n")
        }
    }

    fun createInvite(
        destinationIp: String,
        destinationPort: Int,
        localIp: String,
        localRtpPort: Int,
        callId: String,
        fromTag: String,
        branch: String,
        cseq: Int = 1
    ): String {

        val localUri = "sip:buyer@$localIp"
        val remoteUri = "sip:seller@$destinationIp"
        val body = createSdp(localIp, localRtpPort)

        return buildString {
            append("INVITE $remoteUri SIP/2.0\r\n")
            append("Via: SIP/2.0/TCP $localIp;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: <$localUri>;tag=$fromTag\r\n")
            append("To: <$remoteUri>\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $cseq INVITE\r\n")
            append("Contact: <$localUri>\r\n")
            append("Content-Type: application/sdp\r\n")
            append("Content-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n")
            append("\r\n")
            append(body)
        }
    }

    fun createResponse(
        request: SipMessage,
        statusCode: Int,
        reason: String,
        toTag: String,
        localIp: String? = null,
        localRtpPort: Int? = null
    ): String {

        val body = if (localIp != null && localRtpPort != null) {
            createSdp(localIp, localRtpPort)
        } else {
            ""
        }

        val originalTo = request.header("To") ?: ""

        val responseTo = when {
            statusCode == 100 -> originalTo.substringBefore(";tag=")
            originalTo.contains("tag=", ignoreCase = true) -> originalTo
            else -> "$originalTo;tag=$toTag"
        }

        return buildString {
            append("SIP/2.0 $statusCode $reason\r\n")

            request.headers.forEach { (name, value) ->
                if (name.equals("Via", ignoreCase = true)) {
                    append("Via: $value\r\n")
                }
            }

            append("From: ${request.header("From") ?: ""}\r\n")
            append("To: $responseTo\r\n")
            append("Call-ID: ${request.header("Call-ID") ?: ""}\r\n")
            append("CSeq: ${request.header("CSeq") ?: ""}\r\n")

            if (localIp != null) {
                append("Contact: <sip:android@$localIp>\r\n")
            }

            if (body.isNotEmpty()) {
                append("Content-Type: application/sdp\r\n")
            }

            append("Content-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n")
            append("\r\n")
            append(body)
        }
    }

    fun createAck(
        invite: SipMessage,
        response: SipMessage,
        localIp: String,
        branch: String
    ): String {

        val remoteUri = extractUri(response.header("To") ?: "")
        val callId = invite.header("Call-ID") ?: ""
        val cseqNumber = invite.header("CSeq")
            ?.substringBefore(" ") ?: "1"

        return buildString {
            append("ACK $remoteUri SIP/2.0\r\n")
            append("Via: SIP/2.0/TCP $localIp;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: ${invite.header("From") ?: ""}\r\n")
            append("To: ${response.header("To") ?: ""}\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $cseqNumber ACK\r\n")
            append("Content-Length: 0\r\n")
            append("\r\n")
        }
    }

    fun createBye(
        remoteUri: String,
        localUri: String,
        callId: String,
        fromTag: String,
        toTag: String,
        localIp: String,
        cseq: Int,
        branch: String
    ): String {

        return buildString {
            append("BYE $remoteUri SIP/2.0\r\n")
            append("Via: SIP/2.0/TCP $localIp;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: <$localUri>;tag=$fromTag\r\n")
            append("To: <$remoteUri>;tag=$toTag\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $cseq BYE\r\n")
            append("Content-Length: 0\r\n")
            append("\r\n")
        }
    }

    fun sendMessage(output: OutputStream, message: String) {
        output.write(message.toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    fun readMessage(input: InputStream): SipMessage? {

        val headerBytes = ArrayList<Byte>()
        val delimiter = byteArrayOf(13, 10, 13, 10)
        var matched = 0

        while (headerBytes.size < 16384) {
            val next = input.read()

            if (next == -1) {
                return if (headerBytes.isEmpty()) null
                else throw IllegalStateException("Incomplete SIP header")
            }

            headerBytes.add(next.toByte())

            if (next.toByte() == delimiter[matched]) {
                matched++

                if (matched == delimiter.size) break
            } else {
                matched = if (next.toByte() == delimiter[0]) 1 else 0
            }
        }

        if (matched != delimiter.size) {
            throw IllegalStateException("SIP header is too large or incomplete")
        }

        val headerText = String(
            headerBytes.toByteArray(),
            StandardCharsets.UTF_8
        )

        val lines = headerText.split("\r\n")
        val startLine = lines.firstOrNull() ?: ""
        val headers = mutableMapOf<String, String>()

        for (line in lines.drop(1)) {
            val separator = line.indexOf(':')

            if (separator > 0) {
                val name = line.substring(0, separator).trim()
                val value = line.substring(separator + 1).trim()
                headers[name] = value
            }
        }

        val contentLength = headers.entries.firstOrNull {
            it.key.equals("Content-Length", ignoreCase = true)
        }?.value?.toIntOrNull() ?: 0

        if (contentLength < 0 || contentLength > 65536) {
            throw IllegalStateException("Invalid SIP Content-Length")
        }

        val bodyBytes = ByteArray(contentLength)
        var totalRead = 0

        while (totalRead < contentLength) {
            val count = input.read(
                bodyBytes,
                totalRead,
                contentLength - totalRead
            )

            if (count == -1) {
                throw IllegalStateException("Incomplete SIP message body")
            }

            totalRead += count
        }

        val body = String(bodyBytes, StandardCharsets.UTF_8)

        return SipMessage(startLine, headers, body)
    }

    fun getMethod(message: SipMessage): String {
        return message.startLine.substringBefore(" ")
    }

    fun extractUri(value: String): String {
        val start = value.indexOf('<')
        val end = value.indexOf('>')

        return if (start >= 0 && end > start) {
            value.substring(start + 1, end)
        } else {
            value.substringBefore(";").trim()
        }
    }

    fun getRtpIp(sdp: String): String? {
        return sdp.lineSequence()
            .firstOrNull { it.startsWith("c=IN IP4 ") }
            ?.removePrefix("c=IN IP4 ")
            ?.trim()
    }

    fun getRtpPort(sdp: String): Int? {
        return sdp.lineSequence()
            .firstOrNull { it.startsWith("m=audio ") }
            ?.split(" ")
            ?.getOrNull(1)
            ?.toIntOrNull()
    }

    fun isSuccessfulResponse(message: SipMessage): Boolean {
        return message.startLine.startsWith("SIP/2.0 200")
    }
}
