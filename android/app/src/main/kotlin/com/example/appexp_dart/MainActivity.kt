package com.example.appexp_dart

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.example.appexp_dart.vpn.CoreVpnService

class MainActivity : ComponentActivity() {

    private var onPrepareFinished: ((Boolean) -> Unit)? = null

    private val prepareVpnLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val granted = result.resultCode == Activity.RESULT_OK
            onPrepareFinished?.invoke(granted)
            onPrepareFinished = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    fun prepareVpn(onResult: (Boolean) -> Unit) {
        val intent = VpnService.prepare(this)
        if (intent == null) {
            onResult(true)
            return
        }
        if (onPrepareFinished != null) {
            onResult(false)
            return
        }
        onPrepareFinished = onResult
        prepareVpnLauncher.launch(intent)
    }

    fun startVpn(
        host: String,
        tunnelPort: Int = 7443,
        token: String = "",
        strategy: String = "split_hello",
        splitPos: Int = 2,
        dropQuic: Boolean = true
    ) {
        if (host.isBlank()) return

        val intent = Intent(this, CoreVpnService::class.java).apply {
            action = CoreVpnService.ACTION_START
            putExtra(CoreVpnService.EXTRA_SERVER_HOST, host)
            putExtra(CoreVpnService.EXTRA_TUNNEL_PORT, tunnelPort)
            putExtra(CoreVpnService.EXTRA_TOKEN, token)
            putExtra(CoreVpnService.EXTRA_STRATEGY, strategy)
            putExtra(CoreVpnService.EXTRA_SPLIT_POS, splitPos)
            putExtra(CoreVpnService.EXTRA_DROP_QUIC, dropQuic)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    fun stopVpn() {
        val intent = Intent(this, CoreVpnService::class.java).apply {
            action = CoreVpnService.ACTION_STOP
        }
        startService(intent)
    }
}