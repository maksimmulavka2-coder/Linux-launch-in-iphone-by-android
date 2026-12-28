package com.orchardbridge.app

object OrchardNative {
    private val loaded: Boolean = try {
        System.loadLibrary("orchard_usb")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    fun isLoaded(): Boolean = loaded

    fun version(): String = if (loaded) nativeVersion() else "native library not loaded"

    fun verifyUsbFd(fd: Int): Int = if (loaded) checkFd(fd) else -999

    private external fun nativeVersion(): String
    private external fun checkFd(fd: Int): Int
}
