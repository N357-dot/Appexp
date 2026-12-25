package com.example.appexp_dart.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class CoreVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.appexp_dart.vpn.START"
        const val ACTION_STOP = "com.example.appexp_dart.vpn.STOP"

        const val EXTRA_SERVER_HOST = "server_host"
        const val EXTRA_TUNNEL_PORT = "tunnel_port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_STRATEGY = "strategy"
        const val EXTRA_SPLIT_POS = "split_pos"
        const val EXTRA_DROP_QUIC = "drop_quic"
        const val EXTRA_SOCKS_PORT = "socks_port"

        private const val TAG = "CoreVpnService"
        private const val CHANNEL_ID = "coregateway_vpn"
        private const val NOTIF_ID = 1042
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_META_BYTES = 8192
    }

    private val running = AtomicBoolean(false)
    private val stateLock = Any()

    private var tunPfd: ParcelFileDescriptor? = null
    private var tunnelThread: Thread? = null
    private var activeTunnelSocket: Socket? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val host = intent?.getStringExtra(EXTRA_SERVER_HOST)?.trim().orEmpty()
                val port = intent?.getIntExtra(EXTRA_TUNNEL_PORT, 7443) ?: 7443
                val token = intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
                val strategy = intent?.getStringExtra(EXTRA_STRATEGY) ?: "split_hello"
                val splitPos = intent?.getIntExtra(EXTRA_SPLIT_POS, 2) ?: 2
                val dropQuic = intent?.getBooleanExtra(EXTRA_DROP_QUIC, true) ?: true
                val socksPort = intent?.getIntExtra(EXTRA_SOCKS_PORT, 10808) ?: 10808

                if (host.isBlank() || port !in 1..65535) {
                    Log.e(TAG, "Invalid endpoint: host='$host' port=$port")
                    stopSelf()
                    return START_NOT_STICKY
                }

                ensureNotificationChannel()
                startForeground(NOTIF_ID, buildNotification(host, port))
                startTunnel(
                    config = TunnelConfig(
                        host = host,
                        port = port,
                        token = token,
                        strategy = strategy,
                        splitPos = splitPos,
                        dropQuic = dropQuic,
                        socksPort = socksPort,
                    )
                )
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(config: TunnelConfig) {
        synchronized(stateLock) {
            stopTunnelLocked()
            running.set(true)

            val builder = Builder()
                .setSession("CoreGateway")
                .setMtu(1380)
                .addAddress("10.66.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            // Исключаем само приложение, чтобы исходящий TCP-туннель и UDP-53 не шли в петлю
            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Log.e(TAG, "addDisallowedApplication failed", e)
                running.set(false)
                stopSelf()
                return
            }

            val pfd = builder.establish()
            if (pfd == null) {
                Log.e(TAG, "Builder.establish() returned null (VPN permission revoked or conflict)")
                running.set(false)
                stopSelf()
                return
            }
            tunPfd = pfd

            tunnelThread = Thread({
                runSupervisorLoop(pfd, config)
            }, "coregateway-supervisor").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun runSupervisorLoop(pfd: ParcelFileDescriptor, config: TunnelConfig) {
        Log.i(TAG, "Supervisor started -> ${config.host}:${config.port} strategy=${config.strategy}")

        // 1. Проверяем/поднимаем нативный tun2socks-движок (обязательно для реального IP->SOCKS/TCP моста).
        // Если нативный слой не слинкован, не делаем вид, что туннель работает.
        val nativeReady = NativeTunBridge.isAvailable()
        if (!nativeReady) {
            Log.e(TAG, "Native tun2socks library is not loaded; aborting tunnel")
            running.set(false)
            stopSelf()
            return
        }

        // 2. Открываем защищённый контрольный/туннельный сокет до CoreGateway и проверяем handshake
        while (running.get() && !Thread.currentThread().isInterrupted) {
            var socket: Socket? = null
            try {
                socket = openProtectedTunnelSocket(config)
                synchronized(stateLock) {
                    if (!running.get()) {
                        socket.close()
                        return
                    }
                    activeTunnelSocket = socket
                }

                // Запускаем нативный TUN-движок, привязанный к fd интерфейса и protect-коллбэку сервиса
                NativeTunBridge.start(
                    tunFd = pfd.detachFd(), // внимание: после detachFd() закрывать нужно через native/fd
                    mtu = 1380,
                    socksHost = "127.0.0.1",
                    socksPort = config.socksPort,
                    dropQuic = config.dropQuic,
                    protectCallback = { fd -> protect(fd) }
                )
                break
            } catch (e: Exception) {
                try {
                    socket?.close()
                } catch (_: IOException) {
                }
                if (!running.get()) break
                Log.w(TAG, "Tunnel handshake failed, retrying in 2s: ${e.message}")
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun openProtectedTunnelSocket(config: TunnelConfig): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.soTimeout = CONNECT_TIMEOUT_MS

        if (!protect(socket)) {
            socket.close()
            throw IOException("VpnService.protect(socket) returned false")
        }

        socket.connect(InetSocketAddress(config.host, config.port), CONNECT_TIMEOUT_MS)

        // Протокол CoreGateway handle_tunnel_client: [uint16 big-endian len][JSON meta]
        val meta = JSONObject().apply {
            put("type", "tunnel_init")
            put("token", config.token)
            put("strategy", config.strategy)
            put("split_pos", config.splitPos)
            put("drop_quic", config.dropQuic)
        }
        val metaBytes = meta.toString().toByteArray(StandardCharsets.UTF_8)
        if (metaBytes.isEmpty() || metaBytes.size > MAX_META_BYTES) {
            socket.close()
            throw IOException("Invalid metadata length: ${metaBytes.size}")
        }

        val out = DataOutputStream(socket.getOutputStream())
        out.writeShort(metaBytes.size)
        out.write(metaBytes)
        out.flush()
        return socket
    }

    private fun stopTunnel() {
        synchronized(stateLock) {
            stopTunnelLocked()
        }
    }

    private fun stopTunnelLocked() {
        running.set(false)

        try {
            NativeTunBridge.stop()
        } catch (e: Throwable) {
            Log.w(TAG, "NativeTunBridge.stop error: ${e.message}")
        }

        try {
            activeTunnelSocket?.close()
        } catch (_: IOException) {
        }
        activeTunnelSocket = null

        tunnelThread?.interrupt()
        tunnelThread = null

        try {
            tunPfd?.close()
        } catch (_: IOException) {
        }
        tunPfd = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "CoreGateway Tunnel",
                NotificationManager.IMPORTANCE_LOW,
            )
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(host: String, port: Int): Notification {
        val stopIntent = Intent(this, CoreVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("CoreGateway активен")
            .setContentText("Туннель $host:$port")
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stopPendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onRevoke() {
        stopTunnel()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private data class TunnelConfig(
        val host: String,
        val port: Int,
        val token: String,
        val strategy: String,
        val splitPos: Int,
        val dropQuic: Boolean,
        val socksPort: Int,
    )
}