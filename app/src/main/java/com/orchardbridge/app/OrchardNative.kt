package com.orchardbridge.app

object OrchardNative {
    private val loaded: Boolean = try {
        System.loadLibrary("orchard_usb")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    data class NativeDfuStatus(
        val status: Int,
        val pollTimeoutMs: Int,
        val state: Int,
        val stringIndex: Int
    )

    fun isLoaded(): Boolean = loaded

    fun version(): String = if (loaded) nativeVersion() else "native library not loaded"

    fun verifyUsbFd(fd: Int): Int = if (loaded) checkFd(fd) else -999

    fun claim(fd: Int, intf: Int = 0): Int = if (loaded) claimInterface(fd, intf) else -999

    fun release(fd: Int, intf: Int = 0): Int = if (loaded) releaseInterface(fd, intf) else -999

    fun readDfuStatus(fd: Int, intf: Int = 0, timeoutMs: Int = 1500): NativeDfuStatus? {
        if (!loaded) return null
        val out = ByteArray(6)
        val rc = dfuGetStatus(fd, intf, out, timeoutMs)
        if (rc != 6) return null
        val timeout = (out[1].toInt() and 0xFF) or
            ((out[2].toInt() and 0xFF) shl 8) or
            ((out[3].toInt() and 0xFF) shl 16)
        return NativeDfuStatus(
            status = out[0].toInt() and 0xFF,
            pollTimeoutMs = timeout,
            state = out[4].toInt() and 0xFF,
            stringIndex = out[5].toInt() and 0xFF
        )
    }

    fun sendControl(
        fd: Int,
        reqType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray? = null,
        length: Int = buffer?.size ?: 0,
        timeoutMs: Int = 1500
    ): Int = if (loaded) {
        controlTransfer(fd, reqType, request, value, index, buffer, length, timeoutMs)
    } else -999

    fun clearDfuStatus(fd: Int, intf: Int = 0, timeoutMs: Int = 1500): Int =
        if (loaded) dfuClearStatus(fd, intf, timeoutMs) else -999

    fun abortDfu(fd: Int, intf: Int = 0, timeoutMs: Int = 1500): Int =
        if (loaded) dfuAbort(fd, intf, timeoutMs) else -999

    /**
     * Отправка бинарного блока (например, загрузчика) по DFU_DNLOAD.
     * Возвращает true, если все байты приняты и устройство в dfuDNLOAD-IDLE / dfuIDLE.
     */
    fun sendDfuPayload(
        fd: Int,
        payload: ByteArray,
        intf: Int = 0,
        chunkSize: Int = 0x800,
        onProgress: (sent: Int, total: Int) -> Unit = { _, _ -> }
    ): Int {
        if (!loaded) return -999
        var offset = 0
        var block = 0
        while (offset < payload.size) {
            val len = minOf(chunkSize, payload.size - offset)
            val chunk = payload.copyOfRange(offset, offset + len)
            val rc = dfuDnload(fd, intf, block, chunk, len, 3000)
            if (rc < 0) return rc
            offset += len
            block++
            onProgress(offset, payload.size)

            val st = readDfuStatus(fd, intf) ?: return -1
            if (st.status != 0) return -st.status
            if (st.pollTimeoutMs > 0) Thread.sleep(st.pollTimeoutMs.toLong().coerceAtMost(1000L))
        }
        // Нулевой DNLOAD завершает передачу образа
        val endRc = dfuDnload(fd, intf, block, null, 0, 3000)
        if (endRc < 0) return endRc
        return payload.size
    }

    private external fun nativeVersion(): String
    private external fun checkFd(fd: Int): Int
    private external fun claimInterface(fd: Int, intf: Int): Int
    private external fun releaseInterface(fd: Int, intf: Int): Int
    private external fun controlTransfer(
        fd: Int, reqType: Int, request: Int, value: Int, index: Int,
        buffer: ByteArray?, length: Int, timeoutMs: Int
    ): Int
    private external fun dfuGetStatus(fd: Int, intf: Int, out6: ByteArray, timeoutMs: Int): Int
    private external fun dfuClearStatus(fd: Int, intf: Int, timeoutMs: Int): Int
    private external fun dfuAbort(fd: Int, intf: Int, timeoutMs: Int): Int
    private external fun dfuDnload(
        fd: Int, intf: Int, blockNum: Int, data: ByteArray?, length: Int, timeoutMs: Int
    ): Int
}
