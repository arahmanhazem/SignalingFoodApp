package com.abdelrahmanhazem

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import android.annotation.SuppressLint

class VoipCallActivity : AppCompatActivity() {

    companion object {
        private const val SIP_LOCAL_PORT = 50005
        private const val RTP_LOCAL_PORT = 50006

        private const val SAMPLE_RATE = 8000

        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO
        private const val CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        private const val PCM_BYTES_PER_PACKET = 320
    }

    private lateinit var ipAddressInput: EditText
    private lateinit var portInput: EditText

    private lateinit var callButton: Button
    private lateinit var listenButton: Button
    private lateinit var endCallButton: Button
    private lateinit var callStatus: TextView

    private val executor = Executors.newCachedThreadPool()
    private val rtpAudio = RtpAudio()
    private val audioRunning = AtomicBoolean(false)

    @Volatile
    private var running = true

    @Volatile
    private var incomingCallPending = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var rtpSocket: DatagramSocket? = null

    // Where our RTP packets are sent. It switches to the real source address of the
    // first RTP packet we receive ("symmetric RTP"), so audio still flows when the
    // address written in the SDP is a private/NAT address (e.g. 10.0.2.15 on emulators).
    @Volatile
    private var rtpTarget: InetSocketAddress? = null

    @Volatile
    private var activeCallId: String? = null

    @Volatile
    private var localSipUri: String? = null

    @Volatile
    private var remoteSipUri: String? = null

    @Volatile
    private var localTag: String? = null

    @Volatile
    private var remoteTag: String? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Microphone permission is required for VoIP",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voip_call)

        ipAddressInput = findViewById(R.id.ipAddressInput)
        portInput = findViewById(R.id.portInput)

        callButton = findViewById(R.id.callButton)
        listenButton = findViewById(R.id.listenButton)
        endCallButton = findViewById(R.id.endCallButton)
        callStatus = findViewById(R.id.callStatus)

        endCallButton.isEnabled = false

        askMicPermission()

        listenButton.setOnClickListener {
            startListening()
        }

        callButton.setOnClickListener {
            startCall()
        }

        endCallButton.setOnClickListener {
            endCall()
        }
    }

    private fun askMicPermission() {
        if (!hasMicPermission()) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    // ---------------------------------------------------------
    // START SIP LISTENER
    // ---------------------------------------------------------

    private fun startListening() {

        if (!hasMicPermission()) {
            askMicPermission()

            Toast.makeText(
                this,
                "Allow microphone access before receiving calls",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        if (serverSocket != null && serverSocket?.isClosed == false) {
            Toast.makeText(
                this,
                "Already listening on SIP port $SIP_LOCAL_PORT",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        try {
            val server = ServerSocket(SIP_LOCAL_PORT)
            serverSocket = server

            callStatus.text =
                "Listening for SIP calls on port $SIP_LOCAL_PORT"

            listenButton.isEnabled = false

            executor.execute {

                try {
                    while (running && !server.isClosed) {

                        val client = server.accept()

                        executor.execute {
                            handleIncomingCall(client)
                        }
                    }

                } catch (e: Exception) {

                    if (running) {
                        runOnUiThread {
                            callStatus.text =
                                "SIP listener error: ${e.message}"

                            listenButton.isEnabled = true
                        }
                    }
                }
            }

        } catch (e: Exception) {

            callStatus.text =
                "Could not listen: ${e.message}"

            listenButton.isEnabled = true
        }
    }

    // ---------------------------------------------------------
    // HANDLE INCOMING SIP CALL
    // ---------------------------------------------------------

    private fun handleIncomingCall(client: Socket) {

        try {

            if (activeSocket != null || incomingCallPending) {
                client.close()
                return
            }

            incomingCallPending = true

            val input = client.getInputStream()
            val output = client.getOutputStream()

            val invite = SipProtocol.readMessage(input)

            if (invite == null ||
                SipProtocol.getMethod(invite) != "INVITE"
            ) {
                client.close()
                incomingCallPending = false
                return
            }

            // Get local IP automatically from the accepted SIP connection.
            val localIp = client.localAddress?.hostAddress
                ?: throw IllegalStateException("Could not determine local IP address")

            val advertisedRtpPort = RTP_LOCAL_PORT

            val remoteRtpIp =
                SipProtocol.getRtpIp(invite.body)

            val remoteRtpPort =
                SipProtocol.getRtpPort(invite.body)

            if (remoteRtpIp == null || remoteRtpPort == null) {

                sendSipResponse(
                    output,
                    invite,
                    488,
                    "Not Acceptable Here",
                    SipProtocol.newTag()
                )

                client.close()
                incomingCallPending = false
                return
            }

            val newLocalTag = SipProtocol.newTag()

            // Send provisional SIP responses before showing the dialog.
            sendSipResponse(
                output,
                invite,
                100,
                "Trying",
                newLocalTag
            )

            sendSipResponse(
                output,
                invite,
                180,
                "Ringing",
                newLocalTag
            )

            val accepted = askUserToAcceptCall()

            if (!accepted) {

                sendSipResponse(
                    output,
                    invite,
                    486,
                    "Busy Here",
                    newLocalTag
                )

                client.close()
                incomingCallPending = false

                runOnUiThread {
                    callStatus.text = "Incoming call rejected"
                }

                return
            }

            activeSocket = client

            activeCallId = invite.header("Call-ID")

            localTag = newLocalTag

            remoteTag =
                extractTag(invite.header("From"))

            localSipUri =
                SipProtocol.extractUri(invite.header("To") ?: "")

            remoteSipUri =
                SipProtocol.extractUri(invite.header("From") ?: "")

            // Send 200 OK with the automatically detected local RTP address and port.
            val okResponse = SipProtocol.createResponse(
                invite,
                200,
                "OK",
                newLocalTag,
                localIp,
                advertisedRtpPort
            )

            SipProtocol.sendMessage(output, okResponse)

            runOnUiThread {
                callStatus.text = "Call answered. Waiting for ACK..."
                callButton.isEnabled = false
                endCallButton.isEnabled = true
            }

            // Wait for the caller's ACK.
            val ack = SipProtocol.readMessage(input)

            if (ack == null ||
                SipProtocol.getMethod(ack) != "ACK"
            ) {
                finishCall(
                    client,
                    "Call failed: ACK not received"
                )

                return
            }

            incomingCallPending = false

            runOnUiThread {
                callStatus.text = "Call connected — speaking"
            }

            // Don't send to the SDP address (it may be a private NAT address).
            // Start sending as soon as the caller's first RTP packet shows us its real address.
            startRtpAudio(
                null,
                remoteRtpPort
            )

            listenForSipEnd(
                client,
                input,
                output
            )

        } catch (e: Exception) {

            incomingCallPending = false

            finishCall(
                client,
                "Incoming call error: ${e.message}"
            )
        }
    }

    // ---------------------------------------------------------
    // INCOMING CALL DIALOG
    // ---------------------------------------------------------

    private fun askUserToAcceptCall(): Boolean {

        val latch = CountDownLatch(1)

        var accepted = false

        runOnUiThread {

            if (isFinishing || isDestroyed) {

                latch.countDown()

            } else {

                AlertDialog.Builder(this)
                    .setTitle("Incoming SIP call")
                    .setMessage(
                        "A VoIP call is coming in. Do you want to accept?"
                    )
                    .setPositiveButton("Accept") { _, _ ->

                        accepted = true
                        latch.countDown()
                    }
                    .setNegativeButton("Reject") { _, _ ->

                        accepted = false
                        latch.countDown()
                    }
                    .setOnCancelListener {

                        accepted = false
                        latch.countDown()
                    }
                    .setCancelable(false)
                    .show()
            }
        }

        latch.await(60, TimeUnit.SECONDS)

        return accepted
    }

    // ---------------------------------------------------------
    // START OUTGOING SIP CALL
    // ---------------------------------------------------------

    private fun startCall() {

        if (!hasMicPermission()) {

            askMicPermission()

            Toast.makeText(
                this,
                "Allow microphone access before placing calls",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        val destinationIp =
            ipAddressInput.text.toString().trim()

        val destinationPort =
            portInput.text.toString().trim().toIntOrNull()

        if (
            destinationIp.isEmpty() ||
            destinationPort == null ||
            destinationPort !in 1024..65535
        ) {

            Toast.makeText(
                this,
                "Enter a valid destination IP and SIP port",
                Toast.LENGTH_LONG
            ).show()

            return
        }

        if (activeSocket != null) {

            Toast.makeText(
                this,
                "A call is already active",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        callButton.isEnabled = false
        callStatus.text = "Connecting and sending SIP INVITE..."

        executor.execute {

            var socket: Socket? = null

            try {

                socket = Socket()

                socket.connect(
                    InetSocketAddress(
                        destinationIp,
                        destinationPort
                    ),
                    15000
                )

                activeSocket = socket

                // Get local IP automatically from the connected SIP socket.
                val localIp = socket.localAddress?.hostAddress
                    ?: throw IllegalStateException("Could not determine local IP address")

                val advertisedRtpPort = RTP_LOCAL_PORT

                val input = socket.getInputStream()
                val output = socket.getOutputStream()

                val callId = SipProtocol.newCallId()
                val fromTag = SipProtocol.newTag()

                val inviteText = SipProtocol.createInvite(
                    destinationIp,
                    destinationPort,
                    localIp,
                    advertisedRtpPort,
                    callId,
                    fromTag,
                    SipProtocol.newBranch()
                )

                val invite = SipProtocol.readMessage(
                    inviteText.byteInputStream(Charsets.UTF_8)
                ) ?: throw IllegalStateException(
                    "Could not parse generated INVITE"
                )

                activeCallId = callId
                localTag = fromTag

                localSipUri =
                    SipProtocol.extractUri(
                        invite.header("From") ?: ""
                    )

                SipProtocol.sendMessage(
                    output,
                    inviteText
                )

                // Wait for 100 / 180 and then the final response.
                var finalResponse =
                    SipProtocol.readMessage(input)

                while (
                    finalResponse != null &&
                    finalResponse.startLine.startsWith("SIP/2.0") &&
                    !SipProtocol.isSuccessfulResponse(finalResponse) &&
                    (
                            finalResponse.startLine.contains(" 100 ") ||
                                    finalResponse.startLine.contains(" 180 ") ||
                                    finalResponse.startLine.contains(" 183 ")
                            )
                ) {

                    val isRinging =
                        finalResponse.startLine.contains(" 180 ")

                    runOnUiThread {

                        callStatus.text =
                            if (isRinging) {
                                "Ringing..."
                            } else {
                                "Waiting for response..."
                            }
                    }

                    finalResponse =
                        SipProtocol.readMessage(input)
                }

                if (
                    finalResponse == null ||
                    !SipProtocol.isSuccessfulResponse(finalResponse)
                ) {

                    val status =
                        finalResponse?.startLine ?: "No SIP response"

                    throw IllegalStateException(
                        "Call was not accepted: $status"
                    )
                }

                val remoteRtpIp =
                    SipProtocol.getRtpIp(finalResponse.body)
                        ?: throw IllegalStateException(
                            "200 OK did not contain an RTP IP"
                        )

                val remoteRtpPort =
                    SipProtocol.getRtpPort(finalResponse.body)
                        ?: throw IllegalStateException(
                            "200 OK did not contain an RTP port"
                        )

                remoteTag =
                    extractTag(finalResponse.header("To"))

                remoteSipUri =
                    SipProtocol.extractUri(
                        finalResponse.header("To") ?: ""
                    )

                // Send ACK after receiving 200 OK.
                val ack = SipProtocol.createAck(
                    invite,
                    finalResponse,
                    localIp,
                    SipProtocol.newBranch()
                )

                SipProtocol.sendMessage(
                    output,
                    ack
                )

                runOnUiThread {

                    callStatus.text = "Call connected — speaking"
                    endCallButton.isEnabled = true
                }

                // Send RTP to the address we actually reached over SIP, not the SDP address
                // (the SDP address can be a private NAT address). On an emulator, 127.0.0.1
                // only works for TCP through adb, so RTP goes to the host alias 10.0.2.2.
                val rtpDestinationIp =
                    if (destinationIp.startsWith("127.")) "10.0.2.2" else destinationIp

                startRtpAudio(
                    rtpDestinationIp,
                    remoteRtpPort
                )

                listenForSipEnd(
                    socket,
                    input,
                    output
                )

            } catch (e: Exception) {

                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                if (activeSocket === socket) {
                    activeSocket = null
                }

                stopRtpAudio()
                clearCallDetails()

                runOnUiThread {

                    callStatus.text =
                        "Call failed: ${e.message}"

                    callButton.isEnabled = true
                    endCallButton.isEnabled = false
                }
            }
        }
    }

    // ---------------------------------------------------------
    // HANDLE SIP BYE
    // ---------------------------------------------------------

    private fun listenForSipEnd(
        socket: Socket,
        input: InputStream,
        output: OutputStream
    ) {

        try {

            while (running && !socket.isClosed) {

                val message =
                    SipProtocol.readMessage(input) ?: break

                if (SipProtocol.getMethod(message) == "BYE") {

                    val tag =
                        localTag ?: SipProtocol.newTag()

                    val response = SipProtocol.createResponse(
                        message,
                        200,
                        "OK",
                        tag
                    )

                    SipProtocol.sendMessage(
                        output,
                        response
                    )

                    break
                }
            }

        } catch (_: Exception) {

            // The peer may close the TCP connection while ending the call.

        } finally {

            finishCall(
                socket,
                "Call ended"
            )
        }
    }

    // ---------------------------------------------------------
    // RTP AUDIO
    // ---------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startRtpAudio(
        remoteIp: String?,
        remotePort: Int
    ) {

        if (!audioRunning.compareAndSet(false, true)) {
            return
        }

        try {

            // null = wait for the peer's first RTP packet before sending (see rtpTarget).
            rtpTarget = remoteIp?.let {
                InetSocketAddress(InetAddress.getByName(it), remotePort)
            }

            val minRecord =
                AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    CHANNEL_IN,
                    ENCODING
                )

            val minTrack =
                AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    CHANNEL_OUT,
                    ENCODING
                )

            if (minRecord <= 0 || minTrack <= 0) {

                throw IllegalStateException(
                    "Unsupported audio configuration"
                )
            }

            if (
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("Microphone permission not granted")
            }

            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_IN,
                ENCODING,
                maxOf(
                    minRecord,
                    PCM_BYTES_PER_PACKET * 4
                )
            )

            val track = AudioTrack(
                AudioManager.STREAM_VOICE_CALL,
                SAMPLE_RATE,
                CHANNEL_OUT,
                ENCODING,
                maxOf(
                    minTrack,
                    PCM_BYTES_PER_PACKET * 4
                ),
                AudioTrack.MODE_STREAM
            )

            val udp = DatagramSocket(RTP_LOCAL_PORT)

            rtpSocket = udp
            audioRecord = record
            audioTrack = track

            record.startRecording()
            track.play()

            // Microphone PCM -> PCMU RTP -> UDP.
            executor.execute {

                val pcmBuffer =
                    ByteArray(PCM_BYTES_PER_PACKET)

                try {

                    while (
                        audioRunning.get() &&
                        !udp.isClosed
                    ) {

                        val count = record.read(
                            pcmBuffer,
                            0,
                            pcmBuffer.size
                        )

                        if (count > 0 && count % 2 == 0) {

                            val rtpPacket =
                                rtpAudio.createPacket(
                                    pcmBuffer,
                                    count
                                )

                            // Send only once we know where the peer is.
                            val target = rtpTarget

                            if (target != null) {
                                udp.send(
                                    DatagramPacket(
                                        rtpPacket,
                                        rtpPacket.size,
                                        target
                                    )
                                )
                            }
                        }
                    }

                } catch (_: Exception) {

                    if (audioRunning.get()) {

                        runOnUiThread {
                            callStatus.text =
                                "RTP microphone stream stopped"
                        }
                    }
                }
            }

            // Incoming RTP -> decoded PCM -> speaker.
            executor.execute {

                val packetBuffer = ByteArray(2048)

                try {

                    while (
                        audioRunning.get() &&
                        !udp.isClosed
                    ) {

                        val packet = DatagramPacket(
                            packetBuffer,
                            packetBuffer.size
                        )

                        udp.receive(packet)

                        val pcmData =
                            rtpAudio.decodePacket(
                                packet.data,
                                packet.length
                            )

                        if (
                            pcmData != null &&
                            pcmData.isNotEmpty()
                        ) {

                            // Symmetric RTP: reply to wherever the peer's audio really comes from.
                            val source = packet.socketAddress as? InetSocketAddress
                            if (source != null && source != rtpTarget) {
                                rtpTarget = source
                            }

                            track.write(
                                pcmData,
                                0,
                                pcmData.size
                            )
                        }
                    }

                } catch (_: Exception) {

                    // Closing the UDP socket unblocks receive().
                }
            }

        } catch (e: Exception) {

            stopRtpAudio()

            runOnUiThread {
                callStatus.text =
                    "RTP/audio error: ${e.message}"
            }
        }
    }

    // ---------------------------------------------------------
    // STOP RTP AUDIO
    // ---------------------------------------------------------

    private fun stopRtpAudio() {

        audioRunning.set(false)

        try {
            rtpSocket?.close()
        } catch (_: Exception) {
        }

        rtpSocket = null
        rtpTarget = null

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }

        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }

        audioRecord = null

        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }

        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }

        audioTrack = null
    }

    // ---------------------------------------------------------
    // END CALL
    // ---------------------------------------------------------

    private fun endCall() {

        val socket = activeSocket

        if (socket == null) {

            stopRtpAudio()
            resetCallUi("No active call")

            return
        }

        val callId = activeCallId
        val localUri = localSipUri
        val remoteUri = remoteSipUri
        val from = localTag
        val to = remoteTag

        stopRtpAudio()

        executor.execute {

            try {

                if (
                    callId != null &&
                    localUri != null &&
                    remoteUri != null &&
                    from != null &&
                    to != null
                ) {

                    // Get the local IP from the active SIP connection.
                    val localIp = socket.localAddress?.hostAddress
                        ?: throw IllegalStateException("Could not determine local IP address")

                    val bye = SipProtocol.createBye(
                        remoteUri,
                        localUri,
                        callId,
                        from,
                        to,
                        localIp,
                        2,
                        SipProtocol.newBranch()
                    )

                    SipProtocol.sendMessage(
                        socket.getOutputStream(),
                        bye
                    )
                }

            } catch (_: Exception) {

            } finally {

                try {
                    socket.close()
                } catch (_: Exception) {
                }

                finishCall(
                    socket,
                    "Call ended"
                )
            }
        }
    }

    // ---------------------------------------------------------
    // SIP HELPERS
    // ---------------------------------------------------------

    private fun sendSipResponse(
        output: OutputStream,
        request: SipMessage,
        status: Int,
        reason: String,
        toTag: String
    ) {

        val response = SipProtocol.createResponse(
            request,
            status,
            reason,
            toTag
        )

        SipProtocol.sendMessage(
            output,
            response
        )
    }

    private fun extractTag(header: String?): String? {

        if (header == null) {
            return null
        }

        return Regex(
            """(?:^|;)\s*tag=([^;\s>]+)""",
            RegexOption.IGNORE_CASE
        ).find(header)?.groupValues?.get(1)
    }

    // ---------------------------------------------------------
    // CLEAN UP
    // ---------------------------------------------------------

    private fun finishCall(
        socket: Socket,
        message: String
    ) {

        stopRtpAudio()

        try {
            socket.close()
        } catch (_: Exception) {
        }

        if (activeSocket === socket) {
            activeSocket = null
        }

        clearCallDetails()

        runOnUiThread {
            resetCallUi(message)
        }
    }

    private fun clearCallDetails() {

        activeCallId = null
        localSipUri = null
        remoteSipUri = null
        localTag = null
        remoteTag = null

        incomingCallPending = false
    }

    private fun resetCallUi(message: String) {

        callStatus.text = message

        callButton.isEnabled = true
        endCallButton.isEnabled = false
    }

    override fun onDestroy() {

        running = false

        stopRtpAudio()

        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }

        executor.shutdownNow()

        super.onDestroy()
    }
}