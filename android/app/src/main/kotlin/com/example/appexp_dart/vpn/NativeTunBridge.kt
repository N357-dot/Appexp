package com.example.appexp_dart.vpn

import android.util.Log

object NativeTunBridge {
    private const val TAG = "NativeTunBridge"
    private var loaded = false

    init {
        try {
            System.loadLibrary("core_tun2socks")
            loaded = true
        } catch (e: UnsatisfiedLinkError) {
            loaded = false
            Log.e(TAG, "Failed to load libcore_tun2socks.so: ${e.message}")
        }
    }

    fun isAvailable(): Boolean = loaded

    fun start(
        tunFd: Int,
        mtu: Int,
        socksHost: String,
        socksPort: Int,
        dropQuic: Boolean,
        protectCallback: (Int) -> Boolean,
    ) {
        check(loaded) { "libcore_tun2socks.so is not loaded" }
        nativeStart(tunFd, mtu, socksHost, socksPort, dropQuic, protectCallback)
    }

    fun stop() {
        if (!loaded) return
        nativeStop()
    }

    @JvmStatic
    private external fun nativeStart(
        tunFd: Int,
        mtu: Int,
        socksHost: String,
        socksPort: Int,
        dropQuic: Boolean,
        protectCallback: (Int) -> Boolean,
    )

    @JvmStatic
    private external fun nativeStop()
}