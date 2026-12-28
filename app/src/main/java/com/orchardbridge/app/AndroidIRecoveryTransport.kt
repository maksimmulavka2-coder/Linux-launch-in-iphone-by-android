package com.orchardbridge.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

class AndroidIRecoveryTransport(private val usbManager: UsbManager) {

    data class DfuStatus(
        val status: Int,
        val pollTimeoutMs: Int,
        val state: Int,
        val stringIndex: Int
    )

    sealed class Result<out T> {
        data class Success<T>(val value: T) : Result<T>()
        data class Failure(val message: String) : Result<Nothing>()
    }

    fun getDfuStatus(device: UsbDevice): Result<DfuStatus> {
        if (!usbManager.hasPermission(device)) {
            return Result.Failure("USB permission is not granted")
        }
        if (device.vendorId != 0x05AC || device.productId != 0x1227) {
            return Result.Failure("Device is not an Apple iPhone 7 in DFU mode")
        }
        if (device.interfaceCount < 1) {
            return Result.Failure("DFU interface is missing")
        }

        val intf = device.getInterface(0)
        if (intf.interfaceClass != 0xFE || intf.interfaceSubclass != 0x01) {
            return Result.Failure("USB interface is not DFU class 0xFE/0x01")
        }

        val connection = try {
            usbManager.openDevice(device)
        } catch (e: Exception) {
            return Result.Failure("Could not open USB device: ${e.message ?: e.javaClass.simpleName}")
        } ?: return Result.Failure("Android returned a null USB connection")

        return try {
            val bytes = ByteArray(6)
            val count = connection.controlTransfer(
                UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_CLASS or 0x01,
                0x03,
                0,
                intf.id,
                bytes,
                bytes.size,
                1500
            )
            if (count != 6) {
                Result.Failure("DFU GETSTATUS returned $count bytes; expected 6")
            } else {
                val timeout = (bytes[1].toInt() and 0xFF) or
                    ((bytes[2].toInt() and 0xFF) shl 8) or
                    ((bytes[3].toInt() and 0xFF) shl 16)
                Result.Success(
                    DfuStatus(
                        status = bytes[0].toInt() and 0xFF,
                        pollTimeoutMs = timeout,
                        state = bytes[4].toInt() and 0xFF,
                        stringIndex = bytes[5].toInt() and 0xFF
                    )
                )
            }
        } catch (e: Exception) {
            Result.Failure("DFU GETSTATUS failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection.close()
        }
    }

    data class RecoveryBuildVersion(val value: String, val rawByteCount: Int)

    fun queryRecoveryBuildVersion(device: UsbDevice): Result<RecoveryBuildVersion> {
        if (!usbManager.hasPermission(device)) {
            return Result.Failure("USB permission is not granted")
        }
        if (device.vendorId != 0x05AC || device.productId != 0x1281) {
            return Result.Failure("Device is not Apple Recovery mode (PID 0x1281)")
        }

        val connection = try {
            usbManager.openDevice(device)
        } catch (e: Exception) {
            return Result.Failure("Could not open Recovery USB device: ${e.message ?: e.javaClass.simpleName}")
        } ?: return Result.Failure("Android returned a null Recovery USB connection")

        return try {
            val command = "getenv build-version".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
            val sent = connection.controlTransfer(0x40, 0x00, 0, 0, command, command.size, 5000)
            if (sent != command.size) {
                return Result.Failure("iBoot command transfer returned $sent bytes; expected ${command.size}")
            }

            val response = ByteArray(256)
            val received = connection.controlTransfer(0xC0, 0x00, 0, 0, response, response.size, 5000)
            if (received < 0) {
                Result.Failure("iBoot response transfer failed: $received")
            } else {
                val value = if (received == 0) "" else {
                    String(response, 0, received, Charsets.UTF_8)
                        .trim('\u0000', '\r', '\n', ' ', '\t')
                        .filter { it == '\t' || it.code in 0x20..0x7E }
                }
                Result.Success(RecoveryBuildVersion(value, received))
            }
        } catch (e: Exception) {
            Result.Failure("Read-only iBoot query failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection.close()
        }
    }

    data class RecoveryHardwareIdentity(val chipId: String?, val boardId: String?)

    fun readRecoveryHardwareIdentity(device: UsbDevice): Result<RecoveryHardwareIdentity> {
        if (!usbManager.hasPermission(device)) {
            return Result.Failure("USB permission is not granted")
        }
        if (device.vendorId != 0x05AC || device.productId != 0x1281) {
            return Result.Failure("Device is not Apple Recovery mode (PID 0x1281)")
        }

        val descriptor = try {
            device.serialNumber ?: ""
        } catch (e: SecurityException) {
            return Result.Failure("Android denied access to the USB string descriptor")
        } catch (e: Exception) {
            return Result.Failure("Could not read USB string descriptor: ${e.message ?: e.javaClass.simpleName}")
        }
        if (descriptor.isBlank()) {
            return Result.Failure("Recovery USB string descriptor is empty or unavailable")
        }

        fun field(tag: String): String? {
            val pattern = "(?:^|\\s)" + tag + ":((?:0[xX])?[0-9A-Fa-f]+)(?:\\s|$)"
            val match = Regex(pattern).find(descriptor) ?: return null
            return match.groupValues[1].removePrefix("0x").removePrefix("0X").uppercase()
        }

        val chipId = field("CPID")
        val boardId = field("BDID")
        if (chipId == null && boardId == null) {
            return Result.Failure("Descriptor was readable, but CPID/BDID fields were not present")
        }
        return Result.Success(RecoveryHardwareIdentity(chipId, boardId))
    }

    fun sendFileBulk(
        device: UsbDevice,
        file: File,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<Long> {
        if (!usbManager.hasPermission(device)) {
            return Result.Failure("USB permission is not granted")
        }
        if (!file.exists() || !file.isFile) {
            return Result.Failure("File not found: ${file.name}")
        }
        // DFU (Apple VID 05AC / PID 1227) exposes the DFU class interface,
        // not the vendor-specific bulk interface used by this transport.
        if (device.vendorId == 0x05AC && device.productId == 0x1227) {
            return Result.Failure(
                "iPhone is in DFU mode (PID 0x1227). This transfer requires a " +
                    "separate, verified vendor-bulk interface; DFU does not expose it. " +
                    "No file was sent."
            )
        }

        var selectedIntf: UsbInterface? = null
        var bulkOut: UsbEndpoint? = null
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass != 0xFF) continue
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) {
                    selectedIntf = intf
                    bulkOut = ep
                    break
                }
            }
            if (bulkOut != null) break
        }

        val intf = selectedIntf ?: return Result.Failure("Vendor bulk interface (0xFF) not found")
        val epOut = bulkOut ?: return Result.Failure("Bulk OUT endpoint not found")

        val conn = usbManager.openDevice(device)
            ?: return Result.Failure("Could not open USB device")

        var claimed = false
        return try {
            claimed = conn.claimInterface(intf, true)
            if (!claimed) {
                return Result.Failure("Could not claim interface ${intf.id}")
            }

            val total = file.length()
            val startTransfer = conn.controlTransfer(0x41, 0x00, 0x0000, 0x0000, null, 0, 5000)
            if (startTransfer < 0) {
                return Result.Failure("Control start transfer failed: $startTransfer")
            }

            val chunkSize = 0x4000
            val buffer = ByteArray(chunkSize)
            var sentTotal = 0L

            BufferedInputStream(FileInputStream(file)).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val sent = conn.bulkTransfer(epOut, buffer, read, 5000)
                    if (sent < 0) {
                        return Result.Failure("bulkTransfer failed at $sentTotal bytes: $sent")
                    }
                    sentTotal += sent
                    onProgress(sentTotal, total)
                }
            }
            Result.Success(sentTotal)
        } catch (e: Exception) {
            Result.Failure("sendFileBulk error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (claimed) runCatching { conn.releaseInterface(intf) }
            conn.close()
        }
    }

    fun sendCommand(device: UsbDevice, command: String): Result<Int> {
        if (!usbManager.hasPermission(device)) {
            return Result.Failure("USB permission is not granted")
        }
        val conn = usbManager.openDevice(device)
            ?: return Result.Failure("Could not open USB device")
        return try {
            val payload = command.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
            val sent = conn.controlTransfer(0x40, 0x00, 0, 0, payload, payload.size, 5000)
            if (sent != payload.size) {
                Result.Failure("sendCommand sent $sent of ${payload.size} bytes")
            } else {
                Result.Success(sent)
            }
        } catch (e: Exception) {
            Result.Failure("sendCommand error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.close()
        }
    }

    /**
     * Отправляет комплект D10 (DTB -> initrd -> Image.gz) и команду запуска в загрузчик/PongoOS.
     */
    fun bootLinuxKit(
        device: UsbDevice,
        stageDir: File,
        bootCommand: String = "bootx",
        onStep: (String) -> Unit = {}
    ): Result<String> {
        val dtb = File(stageDir, "d10.dtb")
        val initrd = File(stageDir, "initrd.gz")
        val kernel = listOf(File(stageDir, "Image.gz"), File(stageDir, "Image")).firstOrNull { it.exists() }

        if (!dtb.exists()) return Result.Failure("Отсутствует d10.dtb в ${stageDir.absolutePath}")
        if (kernel == null) return Result.Failure("Отсутствует Image.gz / Image в ${stageDir.absolutePath}")

        onStep("1/4 Отправка d10.dtb (${dtb.length() / 1024} KB)...")
        when (val r1 = sendFileBulk(device, dtb)) {
            is Result.Failure -> return Result.Failure("d10.dtb: ${r1.message}")
            is Result.Success -> Unit
        }

        if (initrd.exists() && initrd.length() > 0) {
            onStep("2/4 Отправка initrd.gz (${initrd.length() / 1024} KB)...")
            when (val r2 = sendFileBulk(device, initrd)) {
                is Result.Failure -> return Result.Failure("initrd.gz: ${r2.message}")
                is Result.Success -> Unit
            }
        } else {
            onStep("2/4 initrd.gz не найден — пропускаю...")
        }

        onStep("3/4 Отправка ${kernel.name} (${kernel.length() / 1024} KB)...")
        when (val r3 = sendFileBulk(device, kernel)) {
            is Result.Failure -> return Result.Failure("${kernel.name}: ${r3.message}")
            is Result.Success -> Unit
        }

        onStep("4/4 Отправка команды '$bootCommand'...")
        when (val r4 = sendCommand(device, bootCommand)) {
            is Result.Failure -> return Result.Failure("Команда '$bootCommand': ${r4.message}")
            is Result.Success -> Unit
        }

        return Result.Success("Комплект передан, команда '$bootCommand' отправлена.")
    }
}
