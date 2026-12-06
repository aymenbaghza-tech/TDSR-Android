package com.tedsr.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale

class LocalDnsVpnService : VpnService() {

    companion object {
        const val ACTION_READY = "com.tedsr.app.DNS_VPN_READY"
        const val ACTION_STOP = "com.tedsr.app.DNS_VPN_STOP"
        const val EXTRA_DOMAIN = "domain"
        const val EXTRA_IP = "server_ip"
        private const val CHANNEL_ID = "tdsr_local_dns"
        private const val NOTIFICATION_ID = 4107
        private const val DNS_IP = "10.77.0.2"
        private const val PHONE_IP = "10.77.0.1"
    }

    @Volatile private var running = false
    @Volatile private var serviceActive = false
    @Volatile private var desiredDomain: String = ""
    @Volatile private var desiredIp: String = ""
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var restartInProgress = false
    private val watchdog = object : Runnable {
        override fun run() {
            if (!serviceActive) return
            val descriptorValid = try { vpnInterface?.fileDescriptor?.valid() == true } catch (_: Exception) { false }
            val workerAlive = worker?.isAlive == true
            if (!restartInProgress && (!running || !workerAlive || !descriptorValid)) {
                restartInProgress = true
                recordDnsCount("watchdog_restarts")
                val retry = Intent(this@LocalDnsVpnService, LocalDnsVpnService::class.java).apply {
                    putExtra(EXTRA_DOMAIN, desiredDomain)
                    putExtra(EXTRA_IP, desiredIp)
                }
                try {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(retry) else startService(retry)
                } catch (_: Exception) {
                    restartInProgress = false
                }
            }
            watchdogHandler.postDelayed(this, 5000)
        }
    }
    private var vpnInterface: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var mappedDomain: String = ""
    @Volatile private var mappedIp: ByteArray = byteArrayOf()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            serviceActive = false
            watchdogHandler.removeCallbacks(watchdog)
            stopTunnel()
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        val domain = intent?.getStringExtra(EXTRA_DOMAIN)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val ip = intent?.getStringExtra(EXTRA_IP)?.trim().orEmpty()
        val ipBytes = parseIpv4(ip)
        if (domain.isBlank() || ipBytes == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        mappedDomain = domain.trimEnd('.')
        mappedIp = ipBytes
        desiredDomain = mappedDomain
        desiredIp = ip
        serviceActive = true
        restartInProgress = false
        // Keep diagnostics across service restarts so intermittent failures remain observable.
        startForeground(NOTIFICATION_ID, createNotification())

        // A non-null VPN descriptor is not enough: its packet worker must still be alive.
        if (vpnInterface != null && running && worker?.isAlive == true) {
            sendReady(true)
            return START_NOT_STICKY
        }

        stopTunnel()
        val established = Builder()
            .setSession("معهدك - مدرس - اتصال محلي")
            .setMtu(1500)
            .addAddress(PHONE_IP, 30)
            .addDnsServer(DNS_IP)
            .addRoute(DNS_IP, 32)
            .addRoute("224.0.0.251", 32)
            .establish()

        if (established == null) {
            sendReady(false)
            watchdogHandler.removeCallbacks(watchdog)
            watchdogHandler.postDelayed(watchdog, 5000)
            return START_NOT_STICKY
        }

        vpnInterface = established
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("TDSR-mDNS").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) { }

        running = true
        val packetWorker = Thread({ processDnsPackets(established) }, "TDSR-DNS-Worker").apply {
            isDaemon = true
        }
        worker = packetWorker
        packetWorker.start()
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.postDelayed(watchdog, 5000)
        return START_NOT_STICKY
    }

    private fun createNotification(): Notification {
        val manager = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "اتصال معهدك - مدرس", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("معهدك - مدرس")
                .setContentText("الاتصال المحلي مفعّل")
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("TDSR")
                .setContentText("الاتصال المحلي مفعّل")
                .setOngoing(true)
                .build()
        }
    }

    private fun processDnsPackets(pfd: ParcelFileDescriptor) {
        try {
            val input = FileInputStream(pfd.fileDescriptor)
            val output = FileOutputStream(pfd.fileDescriptor)
            // Announce readiness only after the packet streams have been opened.
            sendReady(true)
            val buffer = ByteArray(32767)

            while (running) {
                val length = input.read(buffer)
                if (length < 0) throw IllegalStateException("VPN packet stream closed")
                if (length == 0) continue
                val packet = buffer.copyOf(length)
                recordTcpDnsAttempt(packet)
                val response = handleIpv4UdpDns(packet) ?: continue
                output.write(response)
            }
        } catch (e: Exception) {
            if (running) {
                recordDnsCount("worker_errors")
                sendReady(false)
                running = false
                try { vpnInterface?.close() } catch (_: Exception) { }
                vpnInterface = null
                try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) { }
                multicastLock = null
                // Keep the foreground service alive; the watchdog recreates the VPN tunnel.
                watchdogHandler.postDelayed(watchdog, 1500)
            }
        }
    }

    private fun sendReady(success: Boolean) {
        sendBroadcast(
            Intent(ACTION_READY).setPackage(packageName)
                .putExtra("success", success)
                .putExtra("worker_alive", worker?.isAlive == true)
        )
    }

    private fun handleIpv4UdpDns(packet: ByteArray): ByteArray? {
        if (packet.size < 28) return null
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ipHeaderLength = (packet[0].toInt() and 0x0F) * 4
        if (ipHeaderLength < 20 || packet.size < ipHeaderLength + 8) return null
        if ((packet[9].toInt() and 0xFF) != 17) return null

        val totalLength = readU16(packet, 2).coerceAtMost(packet.size)
        val udpOffset = ipHeaderLength
        val sourcePort = readU16(packet, udpOffset)
        val destinationPort = readU16(packet, udpOffset + 2)
        if (destinationPort != 53 && destinationPort != 5353) return null
        val isMdns = destinationPort == 5353
        recordDnsCount(if (isMdns) "mdns_queries" else "udp53")
        val udpLength = readU16(packet, udpOffset + 4)
        val dnsOffset = udpOffset + 8
        val dnsLength = minOf(udpLength - 8, totalLength - dnsOffset)
        if (dnsLength < 17) {
            recordDnsCount("malformed")
            return null
        }

        val query = packet.copyOfRange(dnsOffset, dnsOffset + dnsLength)
        val question = parseQuestion(query) ?: run {
            recordDnsCount("parse_error")
            return null
        }
        getSharedPreferences("dns_diagnostics", MODE_PRIVATE).edit()
            .putString("last_query", question.first).apply()
        val isMappedName = question.first == mappedDomain ||
            question.first.endsWith("." + mappedDomain)

        if (isMdns) getSharedPreferences("dns_diagnostics", MODE_PRIVATE).edit()
            .putString("last_mdns_query", question.first).apply()
        if (isMdns && !isMappedName) return null
        val responseDns = if (isMappedName) {
            recordDnsCount(if (isMdns) "mdns_matched" else "matched")
            if (isMdns) buildMdnsResponse(query, question.second, mappedIp)
            else buildLocalDnsResponse(query, question.second, mappedIp)
        } else {
            recordDnsCount("forwarded")
            forwardDns(query) ?: buildServFail(query)
        }

        recordDnsCount(if (isMdns) "mdns_responses" else "responses")
        val sourceAddress = byteArrayOf(10, 77, 0, 2)
        val destinationAddress = packet.copyOfRange(12, 16)
        return buildIpv4UdpPacket(sourceAddress, destinationAddress, if (isMdns) 5353 else 53, sourcePort, responseDns)
    }

    private fun recordDnsCount(key: String) {
        val prefs = getSharedPreferences("dns_diagnostics", MODE_PRIVATE)
        prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).apply()
    }

    private fun recordTcpDnsAttempt(packet: ByteArray) {
        if (packet.size < 40 || ((packet[0].toInt() ushr 4) and 0x0F) != 4) return
        val headerLength = (packet[0].toInt() and 0x0F) * 4
        if (headerLength < 20 || packet.size < headerLength + 4) return
        if ((packet[9].toInt() and 0xFF) != 6) return
        if (readU16(packet, headerLength + 2) == 53) recordDnsCount("tcp53")
    }

    private fun parseQuestion(dns: ByteArray): Pair<String, Int>? {
        if (dns.size < 17 || readU16(dns, 4) < 1) return null
        var offset = 12
        val labels = ArrayList<String>()
        while (offset < dns.size) {
            val size = dns[offset].toInt() and 0xFF
            offset++
            if (size == 0) break
            if (size > 63 || offset + size > dns.size) return null
            labels.add(String(dns, offset, size, Charsets.US_ASCII).lowercase(Locale.ROOT))
            offset += size
        }
        if (offset + 4 > dns.size) return null
        val type = readU16(dns, offset)
        return Pair(labels.joinToString("."), type)
    }

    private fun buildLocalDnsResponse(query: ByteArray, type: Int, ip: ByteArray): ByteArray {
        val questionEnd = findQuestionEnd(query)
        val answerCount = if (type == 1) 1 else 0
        val answerLength = if (answerCount == 1) 16 else 0
        val result = ByteArray( questionEnd + 4 + answerLength )
        query.copyInto(result, 0, 0, questionEnd + 4)
        result[2] = 0x81.toByte()
        result[3] = 0x80.toByte()
        writeU16(result, 4, 1)
        writeU16(result, 6, answerCount)
        writeU16(result, 8, 0)
        writeU16(result, 10, 0)
        if (answerCount == 1) {
            var p = questionEnd + 4
            result[p++] = 0xC0.toByte()
            result[p++] = 0x0C
            writeU16(result, p, 1); p += 2
            writeU16(result, p, 1); p += 2
            result[p++] = 0; result[p++] = 0; result[p++] = 0; result[p++] = 60
            writeU16(result, p, 4); p += 2
            ip.copyInto(result, p)
        }
        return result
    }

    private fun buildMdnsResponse(query: ByteArray, type: Int, ip: ByteArray): ByteArray {
        val questionEnd = findQuestionEnd(query)
        val answerCount = if (type == 1) 1 else 0
        val result = ByteArray(questionEnd + 4 + if (answerCount == 1) 16 else 0)
        query.copyInto(result, 0, 0, questionEnd + 4)
        result[2] = 0x84.toByte(); result[3] = 0
        writeU16(result, 4, 1); writeU16(result, 6, answerCount)
        writeU16(result, 8, 0); writeU16(result, 10, 0)
        if (answerCount == 1) {
            var p = questionEnd + 4
            result[p++] = 0xC0.toByte(); result[p++] = 0x0C.toByte()
            writeU16(result, p, 1); p += 2
            writeU16(result, p, 0x8001); p += 2
            result[p++] = 0; result[p++] = 0; result[p++] = 0; result[p++] = 120
            writeU16(result, p, 4); p += 2
            ip.copyInto(result, p)
        }
        return result
    }

    private fun findQuestionEnd(dns: ByteArray): Int {
        var p = 12
        while (p < dns.size) {
            val size = dns[p].toInt() and 0xFF
            p++
            if (size == 0) return p
            if (size > 63 || p + size > dns.size) return dns.size - 4
            p += size
        }
        return dns.size - 4
    }

    private fun forwardDns(query: ByteArray): ByteArray? {
        return try {
            DatagramSocket().use { socket ->
                protect(socket)
                socket.soTimeout = 2500
                val server = InetAddress.getByName("1.1.1.1")
                socket.send(DatagramPacket(query, query.size, server, 53))
                val data = ByteArray(4096)
                val response = DatagramPacket(data, data.size)
                socket.receive(response)
                data.copyOf(response.length)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildServFail(query: ByteArray): ByteArray {
        val end = findQuestionEnd(query).let { minOf(query.size, it + 4) }
        val response = query.copyOf(end)
        response[2] = 0x81.toByte()
        response[3] = 0x82.toByte()
        writeU16(response, 6, 0)
        writeU16(response, 8, 0)
        writeU16(response, 10, 0)
        return response
    }

    private fun buildIpv4UdpPacket(
        sourceIp: ByteArray,
        destinationIp: ByteArray,
        sourcePort: Int,
        destinationPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLength = 8 + payload.size
        val totalLength = 20 + udpLength
        val packet = ByteArray(totalLength)
        packet[0] = 0x45
        packet[1] = 0
        writeU16(packet, 2, totalLength)
        writeU16(packet, 4, 0)
        writeU16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 17
        sourceIp.copyInto(packet, 12)
        destinationIp.copyInto(packet, 16)
        writeU16(packet, 10, checksum(packet, 0, 20))

        writeU16(packet, 20, sourcePort)
        writeU16(packet, 22, destinationPort)
        writeU16(packet, 24, udpLength)
        writeU16(packet, 26, 0)
        payload.copyInto(packet, 28)
        return packet
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        while (i < offset + length) {
            val high = (data[i].toInt() and 0xFF) shl 8
            val low = if (i + 1 < offset + length) data[i + 1].toInt() and 0xFF else 0
            sum += (high or low).toLong()
            i += 2
        }
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun writeU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    private fun parseIpv4(value: String): ByteArray? {
        val parts = value.split(".")
        if (parts.size != 4) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it !in 0..255 }) return null
        return ByteArray(4) { numbers[it].toByte() }
    }

    private fun stopTunnel() {
        running = false
        try { vpnInterface?.close() } catch (_: Exception) {}
        vpnInterface = null
        try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        multicastLock = null
        worker?.interrupt()
        worker = null
    }

    override fun onRevoke() {
        serviceActive = false
        watchdogHandler.removeCallbacks(watchdog)
        stopTunnel()
        stopForeground(true)
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        serviceActive = false
        watchdogHandler.removeCallbacks(watchdog)
        stopTunnel()
        stopForeground(true)
        super.onDestroy()
    }
}
