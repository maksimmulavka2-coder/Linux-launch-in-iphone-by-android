package com.orchardbridge.app

import android.hardware.usb.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Протокол PongoOS сверен с checkra1n/PongoOS scripts/pongoterm.c */
class PongoTransport(private val usb: UsbManager) {
    companion object {
        const val VID = 0x05AC
        const val PID = 0x4141
        const val CMD_MAX = 512
        const val UPLOAD_MAX = 128 * 1024 * 1024
    }

    class Session(val device: UsbDevice, val conn: UsbDeviceConnection,
                  val intf: UsbInterface, val epOut: UsbEndpoint) : AutoCloseable {
        override fun close() {
            runCatching { conn.releaseInterface(intf) }
            runCatching { conn.close() }
        }
    }

    fun find(): UsbDevice? = usb.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }

    fun open(): Session {
        val dev = find() ?: error("PongoOS не найден (05AC:4141). Сначала pwn, потом pongo.bin по DFU.")
        check(usb.hasPermission(dev)) { "Нет USB-разрешения для PongoOS — нажми «Запросить USB-доступ» ещё раз." }
        val conn = usb.openDevice(dev) ?: error("openDevice вернул null")
        var intf: UsbInterface? = null
        var ep: UsbEndpoint? = null
        for (i in 0 until dev.interfaceCount) {
            val f = dev.getInterface(i)
            for (e in 0 until f.endpointCount) {
                val p = f.getEndpoint(e)
                if (p.type == UsbConstants.USB_ENDPOINT_XFER_BULK && p.direction == UsbConstants.USB_DIR_OUT) {
                    intf = f; ep = p; break
                }
            }
            if (ep != null) break
        }
        if (intf == null || ep == null) { conn.close(); error("У PongoOS нет bulk OUT endpoint") }
        if (!conn.claimInterface(intf, true)) { conn.close(); error("claimInterface(${intf.id}) не удался") }
        return Session(dev, conn, intf, ep)
    }

    fun upload(s: Session, data: ByteArray) {
        require(data.size in 1..UPLOAD_MAX) { "Размер ${data.size} вне 1..$UPLOAD_MAX" }
        val size = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array()
        val r = s.conn.controlTransfer(0x21, 1, 0, 0, size, 4, 5000)
        check(r == 4) { "prepare upload вернул $r (ожидал 4)" }
        var off = 0
        while (off < data.size) {
            val n = minOf(0x4000, data.size - off)
            var done = 0
            while (done < n) {
                val sent = s.conn.bulkTransfer(s.epOut, data, off + done, n - done, 10000)
                check(sent > 0) { "bulkTransfer вернул $sent на offset=${off + done}" }
                done += sent
            }
            off += n
        }
    }

    fun command(s: Session, cmd: String) {
        val bytes = (cmd + "\n").toByteArray(Charsets.US_ASCII)
        require(bytes.size <= CMD_MAX) { "Команда длиннее $CMD_MAX байт" }
        s.conn.controlTransfer(0x21, 4, 1, 0, null, 0, 3000)
        val r = s.conn.controlTransfer(0x21, 3, 0, 0, bytes, bytes.size, 5000)
        check(r == bytes.size) { "command вернул $r из ${bytes.size}" }
    }

    fun drain(s: Session, sink: (String) -> Unit, maxMs: Long = 8000) {
        val deadline = System.currentTimeMillis() + maxMs
        val flag = ByteArray(1)
        val buf = ByteArray(0x1000)
        while (System.currentTimeMillis() < deadline) {
            val f = s.conn.controlTransfer(0xA1, 2, 0, 0, flag, 1, 1000)
            if (f < 0) { Thread.sleep(50); continue }
            val n = s.conn.controlTransfer(0xA1, 1, 0, 0, buf, buf.size, 1000)
            if (n > 0) sink(String(buf, 0, n, Charsets.UTF_8))
            if (f == 1 && flag[0] == 0.toByte()) break
        }
        s.conn.controlTransfer(0x21, 4, 0xFFFF, 0, null, 0, 3000)
    }
}

/** m1n1-linux.bin = m1n1.bin + dtb + ядро + initramfs (порядок из гайда Nura apple-idevice) */
object BootImageBuilder {
    data class Built(val file: File, val parts: List<String>)

    fun build(stageDir: File): Built {
        fun pick(vararg names: String) =
            names.map { File(stageDir, it) }.firstOrNull { it.exists() && it.length() > 0 }
        val m1n1 = pick("m1n1.bin", "m1n1-idevice.bin") ?: error("Нет m1n1.bin в ${stageDir.absolutePath}")
        val dtbs = stageDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dtb", true) }
            ?.sortedBy { it.name } ?: emptyList()
        check(dtbs.isNotEmpty()) { "Нет *.dtb (для iPhone 7 нужен t8010 / d10)" }
        val kernel = pick("vmlinuz", "Image", "Image.gz") ?: error("Нет ядра (vmlinuz / Image)")
        val initrd = pick("initramfs", "initramfs.gz", "initrd.gz") ?: error("Нет initramfs")
        val out = File(stageDir, "m1n1-linux.bin")
        val parts = mutableListOf<String>()
        var total = 0L
        out.outputStream().buffered().use { o ->
            for (f in listOf(m1n1) + dtbs + listOf(kernel, initrd)) {
                f.inputStream().use { it.copyTo(o) }
                total += f.length()
                parts += "${f.name} (${f.length() / 1024} KB)"
            }
        }
        check(total <= PongoTransport.UPLOAD_MAX) { "Блоб $total байт > лимита PongoOS 128 MiB" }
        return Built(out, parts)
    }
}
