package com.orchardbridge.app

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile

/** ISO-9660 reader with bounded RAM usage: the ISO is spooled to disk. */
object DebianIsoExtractor {
    data class ExtractResult(
        val signatureOk: Boolean,
        val initrdFile: File?,
        val foundPath: String?,
        val message: String
    )

    private const val SECTOR_SIZE = 2048
    private const val MAX_ISO_BYTES = 2L * 1024 * 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    fun extractInitrd(input: InputStream, outFile: File): ExtractResult {
        val tempIso = File.createTempFile("debian-iso-", ".img", outFile.parentFile)
        val partial = File(outFile.parentFile ?: tempIso.parentFile, outFile.name + ".part")
        var signatureOk = false
        try {
            input.use { src ->
                FileOutputStream(tempIso).use { dst ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        total += n
                        require(total <= MAX_ISO_BYTES) { "ISO exceeds 2 GiB safety limit" }
                        dst.write(buffer, 0, n)
                    }
                }
            }

            RandomAccessFile(tempIso, "r").use { iso ->
                val pvdOffset = 16L * SECTOR_SIZE
                if (iso.length() < pvdOffset + SECTOR_SIZE)
                    return ExtractResult(false, null, null, "Файл слишком короткий для ISO-9660.")

                val pvd = ByteArray(SECTOR_SIZE)
                iso.seek(pvdOffset)
                iso.readFully(pvd)
                if ((pvd[0].toInt() and 0xFF) != 1 ||
                    String(pvd, 1, 5, Charsets.US_ASCII) != "CD001") {
                    return ExtractResult(false, null, null, "Primary Volume Descriptor ISO-9660 не найден.")
                }
                signatureOk = true

                if ((pvd[156].toInt() and 0xFF) < 34)
                    return ExtractResult(true, null, null, "Некорректная запись корневого каталога ISO.")

                val rootLba = u32le(pvd, 158)
                val rootLength = u32le(pvd, 166)
                val found = findInitrd(iso, rootLba, rootLength, "", 0)
                    ?: return ExtractResult(true, null, null, "ISO-9660 найден, но initrd не обнаружен.")

                val dataOffset = found.lba * SECTOR_SIZE
                if (found.length <= 0 || dataOffset < 0 ||
                    dataOffset + found.length > iso.length()) {
                    return ExtractResult(true, null, found.path, "Диапазон файла ${found.path} выходит за границы ISO.")
                }

                partial.parentFile?.mkdirs()
                FileOutputStream(partial).use { output ->
                    iso.seek(dataOffset)
                    val buffer = ByteArray(BUFFER_SIZE)
                    var remaining = found.length
                    while (remaining > 0) {
                        val n = iso.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) error("ISO неожиданно закончился при извлечении initrd")
                        output.write(buffer, 0, n)
                        remaining -= n
                    }
                    output.fd.sync()
                }

                if (outFile.exists() && !outFile.delete())
                    error("Не удалось заменить старый файл ${outFile.name}")
                if (!partial.renameTo(outFile)) {
                    FileInputStream(partial).use { src ->
                        FileOutputStream(outFile).use { dst -> src.copyTo(dst, BUFFER_SIZE) }
                    }
                    partial.delete()
                }
                return ExtractResult(
                    true, outFile, found.path,
                    "ISO-9660 OK • извлечён ${found.path} (${outFile.length() / 1024} KB)"
                )
            }
        } catch (e: Exception) {
            partial.delete()
            return ExtractResult(
                signatureOk, null, null,
                "Ошибка обработки ISO: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            tempIso.delete()
        }
    }

    private data class IsoFile(val lba: Long, val length: Long, val path: String)

    private fun findInitrd(
        iso: RandomAccessFile, dirLba: Long, dirLength: Long,
        prefix: String, depth: Int
    ): IsoFile? {
        if (depth > 8 || dirLba <= 0 || dirLength <= 0) return null
        val start = dirLba * SECTOR_SIZE
        val end = start + dirLength
        if (start < 0 || end < start || end > iso.length()) return null

        var pos = start
        while (pos < end) {
            iso.seek(pos)
            val recordLength = iso.read()
            if (recordLength < 0) return null
            if (recordLength == 0) {
                pos = ((pos / SECTOR_SIZE) + 1) * SECTOR_SIZE
                continue
            }
            if (recordLength < 34 || pos + recordLength > end) {
                pos += recordLength
                continue
            }

            val record = ByteArray(recordLength)
            iso.seek(pos)
            iso.readFully(record)
            val extentLba = u32le(record, 2)
            val extentLength = u32le(record, 10)
            val flags = record[25].toInt() and 0xFF
            val nameLength = record[32].toInt() and 0xFF
            if (nameLength > 0 && 33 + nameLength <= record.size) {
                val rawName = String(record, 33, nameLength, Charsets.US_ASCII)
                if (rawName != "\u0000" && rawName != "\u0001") {
                    val name = rawName.substringBefore(';').lowercase()
                    val path = if (prefix.isEmpty()) "/$name" else "$prefix/$name"
                    val isDir = (flags and 0x02) != 0
                    if (!isDir && name.startsWith("initrd") &&
                        extentLba > 0 && extentLength > 0) {
                        return IsoFile(extentLba, extentLength, path)
                    }
                    if (isDir && (name.contains("install") || name.contains("a64") ||
                        name.contains("arm64") || name.contains("boot"))) {
                        val nested = findInitrd(iso, extentLba, extentLength, path, depth + 1)
                        if (nested != null) return nested
                    }
                }
            }
            pos += recordLength
        }
        return null
    }

    private fun u32le(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 4 > bytes.size) return -1
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }
}
