package com.example.soleilracingproject.data.remote.udp

import android.content.Context
import android.net.wifi.WifiManager
import com.example.soleilracingproject.data.remote.udp.UdpSocketListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.InetSocketAddress

class AndroidUdpSocketListener(private val context: Context) : UdpSocketListener {

    private val _packetFlow = MutableSharedFlow<ByteArray>(
        extraBufferCapacity = 64 // Buffer incoming high-frequency telemetry packets
    )

    private var socket: DatagramSocket? = null
    private var listener: Job? = null // Job is for managing the coroutine
    private var multicastLock: WifiManager.MulticastLock? = null
    private val scope = CoroutineScope(Dispatchers.IO)

    override suspend fun beginListening(port: Int) = withContext(Dispatchers.IO) {
        // Stop any ongoing existing socket/job before starting a new session
        stopListening()

        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifiManager.createMulticastLock("SoleilRacingUDP")
            multicastLock?.setReferenceCounted(false)
            multicastLock?.acquire()

            socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
                soTimeout = 1000 // 1 second timeout so the loop can check cancellation
            }

            listener = scope.launch {
                val buffer = ByteArray(2048) // Sized for ESP32 packwets

                while (socket?.isClosed == false) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket?.receive(packet)

                        // Extract exact payload bytes and emit to flow
                        val payload = packet.data.copyOfRange(0, packet.length)
                        _packetFlow.tryEmit(payload) // Using tryEmit to prevent Coroutine suspension backpressure

                        /***************************************************
                        // Echoing the packet (length is first 4 bytes just
                        for the time)to test for latency
                        ****************************************************/

                        val echoPacket = DatagramPacket(packet.data, 4, InetAddress.getByName("192.168.4.1"), 4120)
                        socket?.send(echoPacket)

                    } catch (_: SocketTimeoutException) {
                        // Expected timeout to check if socket was closed or job cancelled
                    } catch (e: SocketException) {
                        // Socket was closed  by stopListening()
                        break
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun stopListening() {
        listener?.cancel()
        listener = null
        socket?.close()
        socket = null
        if (multicastLock?.isHeld == true) {
            multicastLock?.release()
        }
        multicastLock = null
    }

    override fun observePackets(): Flow<ByteArray> = _packetFlow.asSharedFlow()
}

// actual fun createUdpSocketListener(): UdpSocketListener = AndroidUdpSocketListener()