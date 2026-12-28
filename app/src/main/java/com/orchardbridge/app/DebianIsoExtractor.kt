package com.orchardbridge.app

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object DebianIsoExtractor {

    data class ExtractResult(
        val signatureOk: Boolean,
        val initrdFile: File?,
        val foundPath: String?,
        val message: String
    )

    /**
     * Ищет в ISO-9660 файл initrd (например, /install.a64/initrd.gz) и сохраняет его в outFile.
     */
    fun extractInitrd(input: InputStream, outFile: File): ExtractResult {
        val allBytes = try {
            input.use { src ->
                val baos = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    total += n
                    // Netinst ISO ~700 MiB — читаем только если влезает в безопасный лимит
                    require(total <= 850L * 1024 * 1024) { "ISO превышает лимит 850 MiB" }
                    baos.write(buf, 0, n)
                }
                baos.toByteArray()
            }
        } catch (e: OutOfMemoryError) {
            return ExtractResult(
                signatureOk = false,
                initrdFile = null,
                foundPath = null,
                message = "Не хватило памяти RAM для чтения ISO целиком (${e.message})"
            )
        } catch (e: Exception) {
            return ExtractResult(
                signatureOk = false,
                initrdFile = null,
                foundPath = null,
                message = "Ошибка чтения ISO: ${e.message}"
            )
        }

        val sectorSize = 2048
        val pvdOffset = 16 * sectorSize
        if (allBytes.size < pvdOffset + sectorSize) {
            return ExtractResult(false, null, null, "Файл слишком короткий для ISO-9660.")
        }

        val sig = String(allBytes, pvdOffset + 1, 5, Charsets.US_ASCII)
        if (sig != "CD001") {
            return ExtractResult(false, null, null, "Сигнатура ISO-9660 не найдена.")
        }

        val buf = ByteBuffer.wrap(allBytes).order(ByteOrder.LITTLE_ENDIAN)
        // Root Directory Record находится по смещению 156 в PVD, LBAExtent = +2, DataLength = +10
        val rootRecordOffset = pvdOffset + 156
        val rootLba = buf.getInt(rootRecordOffset + 2)
        val rootLen = buf.getInt(rootRecordOffset + 10)

        var foundLba = -1
        var foundLen = 0
        var foundName: String? = null

        fun scanDir(dirLba: Int, dirLen: Int, prefix: String, depth: Int) {
            if (foundLba >= 0 || depth > 5 || dirLba <= 0 || dirLen <= 0) return
            val start = dirLba.toLong() * sectorSize
            val end = minOf(start + dirLen.toLong(), allBytes.size.toLong())
            var pos = start
            while (pos < end) {
                val recLen = allBytes[pos.toInt()].toInt() and 0xFF
                if (recLen == 0) {
                    val nextSector = ((pos / sectorSize) + 1) * sectorSize
                    if (nextSector <= pos) break
                    pos = nextSector
                    continue
                }
                if (pos + recLen > end) break

                val extentLba = buf.getInt((pos + 2).toInt())
                val extentLen = buf.getInt((pos + 10).toInt())
                val flags = allBytes[(pos + 25).toInt()].toInt() and 0xFF
                val nameLen = allBytes[(pos + 32).toInt()].toInt() and 0xFF

                if (nameLen > 0 && pos + 33 + nameLen <= end) {
                    val rawName = String(allBytes, (pos + 33).toInt(), nameLen, Charsets.US_ASCII)
                    if (rawName != "\u0000" && rawName != "\u0001") {
                        val cleanName = rawName.substringBefore(';').lowercase()
                        val fullPath = "$prefix/$cleanName"
                        val isDir = (flags and 0x02) != 0

                        if (!isDir && (cleanName.startsWith("initrd") || fullPath.contains("initrd"))) {
                            foundLba = extentLba
                            foundLen = extentLen
                            foundName = fullPath
                            return
                        }
                        if (isDir && (cleanName.contains("install") || cleanName.contains("a64") || cleanName.contains("arm64") || cleanName.contains("boot"))) {
                            scanDir(extentLba, extentLen, fullPath, depth + 1)
                            if (foundLba >= 0) return
                        }
                    }
                }
                pos += recLen
            }
        }

        scanDir(rootLba, rootLen, "", 0)

        if (foundLba < 0 || foundLen <= 0) {
            return ExtractResult(
                signatureOk = true,
                initrdFile = null,
                foundPath = null,
                message = "ISO-9660: сигнатура найдена, но initrd в образе не обнаружен."
            )
        }

        val dataOffset = foundLba.toLong() * sectorSize
        val safeLen = minOf(foundLen.toLong(), allBytes.size.toLong() - dataOffset).toInt()
        if (dataOffset < 0 || safeLen <= 0) {
            return ExtractResult(
                signatureOk = true,
                initrdFile = null,
                foundPath = foundName,
                message = "ISO-9660: найден $foundName, но смещение данных некорректно."
            )
        }

        outFile.parentFile?.mkdirs()
        FileOutputStream(outFile).use { fos ->
            fos.write(allBytes, dataOffset.toInt(), safeLen)
        }

        return ExtractResult(
            signatureOk = true,
            initrdFile = outFile,
            foundPath = foundName,
            message = "ISO-9660 OK • извлечён $foundName (${outFile.length() / 1024} KB)"
        )
    }
}
