package com.example.appexp_dart

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import com.example.appexp_dart.vpn.CoreVpnService
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    companion object {
        private const val CHANNEL = "com.example.appexp/vpn"
        private const val REQ_VPN_PREPARE = 9001
    }

    private var pendingPrepareResult: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "prepare" -> {
                        val intent = VpnService.prepare(this)
                        if (intent == null) {
                            result.success(true)
                        } else {
                            if (pendingPrepareResult != null) {
                                result.error("BUSY", "VPN prepare already in progress", null)
                                return@setMethodCallHandler
                            }
                            pendingPrepareResult = result
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_VPN_PREPARE)
                        }
                    }

                    "startVpn" -> {
                        val host = call.argument<String>("host").orEmpty()
                        val port = call.argument<Int>("tunnelPort") ?: 7443
                        val token = call.argument<String>("token").orEmpty()
                        val strategy = call.argument<String>("strategy") ?: "split_hello"
                        val splitPos = call.argument<Int>("splitPos") ?: 2
                        val dropQuic = call.argument<Boolean>("dropQuic") ?: true

                        if (host.isBlank()) {
                            result.error("BAD_ARGS", "host is required", null)
                            return@setMethodCallHandler
                        }

                        val intent = Intent(this, CoreVpnService::class.java).apply {
                            action = CoreVpnService.ACTION_START
                            putExtra(CoreVpnService.EXTRA_SERVER_HOST, host)
                            putExtra(CoreVpnService.EXTRA_TUNNEL_PORT, port)
                            putExtra(CoreVpnService.EXTRA_TOKEN, token)
                            putExtra(CoreVpnService.EXTRA_STRATEGY, strategy)
                            putExtra(CoreVpnService.EXTRA_SPLIT_POS, splitPos)
                            putExtra(CoreVpnService.EXTRA_DROP_QUIC, dropQuic)
                        }

                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
                        result.success(null)
                    }

                    "stopVpn" -> {
                        val intent = Intent(this, CoreVpnService::class.java).apply {
                            action = CoreVpnService.ACTION_STOP
                        }
                        startService(intent)
                        result.success(null)
                    }

                    else -> result.notImplemented()
                }
            }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_PREPARE) {
            pendingPrepareResult?.success(resultCode == Activity.RESULT_OK)
            pendingPrepareResult = null
        }
    }
}