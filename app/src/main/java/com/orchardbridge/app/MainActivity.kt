package com.orchardbridge.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

private val Bg = Color(0xFF080E18)
private val Panel = Color(0xFF121E2D)
private val Accent = Color(0xFF65D9E8)
private val Muted = Color(0xFF9AAEC3)
private const val USB_PERMISSION_ACTION = "com.orchardbridge.app.USB_PERMISSION"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent, background = Bg, surface = Panel,
                    onBackground = Color.White, onSurface = Color.White
                )
            ) {
                Surface(Modifier.fillMaxSize(), color = Bg) { OrchardHome() }
            }
        }
    }
}

private data class PickedFile(val uri: Uri, val name: String)
private data class KernelCheck(
    val image: Boolean,
    val dtb: Boolean,
    val modules: Boolean,
    val buildInfo: Boolean,
    val checksums: Boolean,
    val stagedFiles: List<String>,
    val details: String
) {
    val ready: Boolean get() = image && dtb
}

@Composable
private fun OrchardHome() {
    val context = LocalContext.current
    val usbManager = remember { context.getSystemService(Context.USB_SERVICE) as UsbManager }
    val transport = remember { AndroidIRecoveryTransport(usbManager) }
    val stageDir = remember { File(context.filesDir, "stage/d10") }

    var kernel by remember { mutableStateOf<PickedFile?>(null) }
    var iso by remember { mutableStateOf<PickedFile?>(null) }
    var loaderPicked by remember { mutableStateOf<PickedFile?>(null) }
    var kernelCheck by remember { mutableStateOf<KernelCheck?>(null) }
    var isoCheck by remember { mutableStateOf<String?>(null) }
    var loaderStatus by remember { mutableStateOf("Загрузчик (.bin / pongo.bin) не выбран.") }
    var status by remember { mutableStateOf("Выбери архив ядра D10 и Debian ISO.") }
    var busy by remember { mutableStateOf(false) }

    var usbStatus by remember { mutableStateOf("iPhone пока не подключён.") }
    var usbDevice by remember { mutableStateOf<UsbDevice?>(null) }
    var diagLog by remember { mutableStateOf("Нативный модуль: ${OrchardNative.version()}") }
    var txLog by remember { mutableStateOf("Ожидаю команду передачи…") }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == USB_PERMISSION_ACTION) {
                    val device = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    usbDevice = device
                    usbStatus = if (granted && device != null)
                        "USB-доступ выдан: VID 05AC, PID %04X".format(device.productId)
                    else "USB-разрешение отклонено."
                }
            }
        }
        val filter = IntentFilter(USB_PERMISSION_ACTION)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") context.registerReceiver(receiver, filter)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    fun findIPhone(): UsbDevice? = usbManager.deviceList.values.firstOrNull {
        it.vendorId == 0x05AC && (it.productId == 0x1227 || it.productId == 0x1281)
    }

    fun requestIPhoneUsbPermission() {
        val device = findIPhone()
        if (device == null) {
            usbDevice = null
            usbStatus = "iPhone не найден. Подключи USB-C—Lightning (DFU 1227 или Recovery 1281)."
            return
        }
        usbDevice = device
        if (usbManager.hasPermission(device)) {
            usbStatus = "Доступ уже выдан: PID %04X".format(device.productId)
        } else {
            val intent = Intent(USB_PERMISSION_ACTION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, 1001, intent, flags)
            usbManager.requestPermission(device, pending)
            usbStatus = "Ожидаю подтверждение Android…"
        }
    }

    fun runUsbDiag() {
        val device = usbDevice ?: findIPhone()
        if (device == null) { diagLog = "iPhone не подключён."; return }
        if (!usbManager.hasPermission(device)) { diagLog = "Сначала нажми «Запросить USB-доступ»."; return }
        val sb = StringBuilder()
        sb.appendLine("Native: ${OrchardNative.version()}")
        usbManager.openDevice(device)?.use { conn ->
            val fdCheck = OrchardNative.verifyUsbFd(conn.fileDescriptor)
            sb.appendLine("FD bridge check (fd=${conn.fileDescriptor}): $fdCheck (0 = OK)")
            if (device.productId == 0x1227) {
                val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
                if (st != null) sb.appendLine("Native DFU: status=${st.status} state=${st.state} poll=${st.pollTimeoutMs}ms")
                else sb.appendLine("Native DFU: не удалось прочитать статус")
            }
        }
        if (device.productId == 0x1281) {
            when (val res = transport.queryRecoveryBuildVersion(device)) {
                is AndroidIRecoveryTransport.Result.Success -> sb.appendLine("iBoot: ${res.value.value}")
                is AndroidIRecoveryTransport.Result.Failure -> sb.appendLine("iBoot ошибка: ${res.message}")
            }
            when (val id = transport.readRecoveryHardwareIdentity(device)) {
                is AndroidIRecoveryTransport.Result.Success -> sb.appendLine("CPID=${id.value.chipId} BDID=${id.value.boardId}")
                is AndroidIRecoveryTransport.Result.Failure -> sb.appendLine("ID: ${id.message}")
            }
        }
        diagLog = sb.toString().trim()
    }

    fun sendLoaderOverDfu() {
        val device = usbDevice ?: findIPhone()
        if (device == null || device.productId != 0x1227) {
            txLog = "Нужен iPhone в DFU-режиме (PID 1227)."
            return
        }
        if (!usbManager.hasPermission(device)) { txLog = "Нет USB-разрешения."; return }
        val loaderFile = File(stageDir, "pongo.bin")
        if (!loaderFile.exists()) {
            txLog = "Файл pongo.bin не найден в stage/d10/. Выбери загрузчик (.bin)."
            return
        }

        busy = true
        txLog = "Отправляю загрузчик pongo.bin (${loaderFile.length() / 1024} KB) по DFU…"
        Thread {
            val result = runCatching {
                val bytes = loaderFile.readBytes()
                val conn = usbManager.openDevice(device) ?: error("openDevice вернул null")
                try {
                    val claim = OrchardNative.claim(conn.fileDescriptor, 0)
                    if (claim != 0) error("claimInterface вернул $claim")
                    try {
                        val rc = OrchardNative.sendDfuPayload(
                            conn.fileDescriptor,
                            bytes,
                            intf = 0,
                            onProgress = { sent, total ->
                                (context as? ComponentActivity)?.runOnUiThread {
                                    txLog = "Загрузчик DFU: $sent / $total байт"
                                }
                            }
                        )
                        val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
                        "Загрузчик отправлен: rc=$rc, status=${st?.status} state=${st?.state}"
                    } finally {
                        OrchardNative.release(conn.fileDescriptor, 0)
                    }
                } finally {
                    conn.close()
                }
            }
            (context as? ComponentActivity)?.runOnUiThread {
                txLog = result.getOrElse { "Ошибка загрузки PongoOS: ${it.message}" }
                busy = false
            }
        }.start()
    }

    fun sendFileOverDfu(fileName: String) {
        val device = usbDevice ?: findIPhone()
        if (device == null || device.productId != 0x1227) {
            txLog = "Нужен iPhone в DFU-режиме (PID 1227)."
            return
        }
        if (!usbManager.hasPermission(device)) { txLog = "Нет USB-разрешения."; return }
        val file = File(stageDir, fileName)
        if (!file.exists()) { txLog = "Файл не найден: $fileName."; return }

        busy = true
        txLog = "Отправляю $fileName (${file.length() / 1024} KB) по DFU_DNLOAD…"
        Thread {
            val result = runCatching {
                val bytes = file.readBytes()
                val conn = usbManager.openDevice(device) ?: error("openDevice вернул null")
                try {
                    val claim = OrchardNative.claim(conn.fileDescriptor, 0)
                    if (claim != 0) error("claimInterface вернул $claim")
                    try {
                        val rc = OrchardNative.sendDfuPayload(
                            conn.fileDescriptor,
                            bytes,
                            intf = 0,
                            onProgress = { sent, total ->
                                (context as? ComponentActivity)?.runOnUiThread {
                                    txLog = "DFU: $sent / $total байт"
                                }
                            }
                        )
                        val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
                        "Готово! rc=$rc, DFU status=${st?.status} state=${st?.state}"
                    } finally {
                        OrchardNative.release(conn.fileDescriptor, 0)
                    }
                } finally {
                    conn.close()
                }
            }
            (context as? ComponentActivity)?.runOnUiThread {
                txLog = result.getOrElse { "Ошибка DFU: ${it.message}" }
                busy = false
            }
        }.start()
    }

    fun sendFullLinuxKit() {
        val device = usbDevice ?: findIPhone()
        if (device == null) { txLog = "iPhone не подключён."; return }
        if (!usbManager.hasPermission(device)) { txLog = "Нет USB-разрешения."; return }

        busy = true
        txLog = "Запускаю отправку комплекта D10 + initrd + ядро…"
        Thread {
            val res = transport.bootLinuxKit(device, stageDir, bootCommand = "bootx") { step ->
                (context as? ComponentActivity)?.runOnUiThread {
                    txLog = step
                }
            }
            (context as? ComponentActivity)?.runOnUiThread {
                txLog = when (res) {
                    is AndroidIRecoveryTransport.Result.Success -> res.value
                    is AndroidIRecoveryTransport.Result.Failure -> "Ошибка запуска: ${res.message}"
                }
                busy = false
            }
        }.start()
    }

    fun clearOrAbortDfu(isAbort: Boolean) {
        val device = usbDevice ?: findIPhone()
        if (device == null || device.productId != 0x1227) { txLog = "Нужен DFU (PID 1227)."; return }
        if (!usbManager.hasPermission(device)) { txLog = "Нет USB-разрешения."; return }
        usbManager.openDevice(device)?.use { conn ->
            val rc = if (isAbort) OrchardNative.abortDfu(conn.fileDescriptor, 0)
            else OrchardNative.clearDfuStatus(conn.fileDescriptor, 0)
            val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
            txLog = "${if (isAbort) "DFU_ABORT" else "DFU_CLRSTATUS"}: rc=$rc, status=${st?.status} state=${st?.state}"
        }
    }

    fun fileName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "Файл"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        return name
    }

    val kernelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            kernel = PickedFile(uri, fileName(uri))
            kernelCheck = null
            status = "Архив выбран. Нажми «Распаковать и проверить»."
        }
    }
    val isoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            iso = PickedFile(uri, fileName(uri))
            isoCheck = null
            status = "Debian ISO выбран."
        }
    }
    val loaderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            loaderPicked = PickedFile(uri, fileName(uri))
            stageDir.mkdirs()
            val dest = File(stageDir, "pongo.bin")
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
            }.onSuccess {
                loaderStatus = "Сохранён pongo.bin (${dest.length() / 1024} KB) из ${loaderPicked?.name}"
            }.onFailure {
                loaderStatus = "Ошибка сохранения загрузчика: ${it.message}"
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(4.dp))
        Text("ORCHARD BRIDGE", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text("Linux для iPhone 7", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Text("Версия 2.0.0 • D10 + initrd + PongoOS/boot", color = Muted, fontSize = 13.sp)

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("USB и нативный мост", color = Accent, fontWeight = FontWeight.SemiBold)
                Text(usbStatus, color = Color.White, fontSize = 13.sp)
                Text(diagLog, color = Muted, fontSize = 12.sp)
                Button(onClick = { requestIPhoneUsbPermission() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Запросить USB-доступ к iPhone")
                }
                OutlinedButton(onClick = { runUsbDiag() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Проверить USB + C/NDK мост")
                }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("1. Архив ядра D10 (Orchard)", color = Accent, fontWeight = FontWeight.SemiBold)
                Text(kernel?.name ?: "Архив ещё не выбран", color = Muted, fontSize = 12.sp)
                Button(onClick = { kernelPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Выбрать архив ядра")
                }
                kernelCheck?.let { check ->
                    Text("Image.gz: ${if (check.image) "OK" else "нет"} • d10.dtb: ${if (check.dtb) "OK" else "нет"} • Модули: ${if (check.modules) "OK" else "нет"}", fontSize = 12.sp)
                    if (check.stagedFiles.isNotEmpty()) {
                        Text("Сохранено:\n" + check.stagedFiles.joinToString("\n") { "• $it" }, color = Accent, fontSize = 11.sp)
                    }
                    Text(check.details, color = Muted, fontSize = 11.sp)
                }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("2. Debian 13 ARM64 ISO + initrd", color = Accent, fontWeight = FontWeight.SemiBold)
                Text(iso?.name ?: "ISO ещё не выбран", color = Muted, fontSize = 12.sp)
                OutlinedButton(onClick = { isoPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Выбрать Debian ISO")
                }
                isoCheck?.let { Text(it, color = if (it.startsWith("ISO-9660")) Accent else Muted, fontSize = 12.sp) }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("3. Загрузчик (PongoOS / .bin)", color = Accent, fontWeight = FontWeight.SemiBold)
                Text(loaderStatus, color = Muted, fontSize = 12.sp)
                OutlinedButton(onClick = { loaderPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Выбрать бинарник загрузчика (.bin)")
                }
            }
        }

        Button(
            enabled = !busy && (kernel != null || iso != null),
            onClick = {
                busy = true
                status = "Распаковываю ядро D10 и извлекаю initrd из ISO…"
                val k = kernel
                val d = iso
                Thread {
                    val kResult = k?.let {
                        runCatching {
                            stageKernelArchive(
                                context.contentResolver.openInputStream(it.uri) ?: error("Не удалось открыть архив"),
                                context.cacheDir,
                                stageDir
                            )
                        }
                    }
                    val iResult = d?.let {
                        runCatching {
                            val initrdOut = File(stageDir, "initrd.gz")
                            DebianIsoExtractor.extractInitrd(
                                context.contentResolver.openInputStream(it.uri) ?: error("Не удалось открыть ISO"),
                                initrdOut
                            )
                        }
                    }
                    (context as? ComponentActivity)?.runOnUiThread {
                        if (kResult != null) kernelCheck = kResult.getOrNull()
                        if (iResult != null) {
                            val ex = iResult.getOrNull()
                            isoCheck = ex?.message ?: "Ошибка ISO: ${iResult.exceptionOrNull()?.message}"
                        }
                        status = "Готово. Проверь файлы в stage/d10/ и запускай передачу."
                        busy = false
                    }
                }.start()
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (busy) "Подготовка…" else "Распаковать D10 и извлечь initrd") }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("4. Передача и запуск Linux", color = Accent, fontWeight = FontWeight.SemiBold)
                Text(txLog, color = Muted, fontSize = 12.sp)
                Button(
                    enabled = !busy,
                    onClick = { sendLoaderOverDfu() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Загрузить pongo.bin по DFU") }
                Button(
                    enabled = !busy,
                    onClick = { sendFullLinuxKit() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Отправить DTB + initrd + ядро и bootx") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { sendFileOverDfu("d10.dtb") },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Тест: отправить d10.dtb по DFU") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { clearOrAbortDfu(isAbort = false) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("DFU Clear Status") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { clearOrAbortDfu(isAbort = true) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("DFU Abort (сброс в dfuIDLE)") }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1C2A3B))) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("Статус", color = Accent, fontWeight = FontWeight.Bold)
                Text(status, color = Color.White, fontSize = 13.sp)
            }
        }
    }
}

private inline fun android.hardware.usb.UsbDeviceConnection.use(block: (android.hardware.usb.UsbDeviceConnection) -> Unit) {
    try { block(this) } finally { close() }
}

private fun stageKernelArchive(input: InputStream, cacheDir: File, stageDir: File): KernelCheck {
    // Сохраняем initrd.gz если он уже был извлечён из ISO, чтобы не затирать при перераспаковке ядра
    val preservedInitrd = File(stageDir, "initrd.gz").takeIf { it.exists() }?.readBytes()
    val preservedLoader = File(stageDir, "pongo.bin").takeIf { it.exists() }?.readBytes()

    if (stageDir.exists()) stageDir.deleteRecursively()
    stageDir.mkdirs()

    if (preservedInitrd != null) File(stageDir, "initrd.gz").writeBytes(preservedInitrd)
    if (preservedLoader != null) File(stageDir, "pongo.bin").writeBytes(preservedLoader)

    val source = File(cacheDir, "orchard-input-${System.nanoTime()}.bin")
    input.use { src ->
        FileOutputStream(source).use { out ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = src.read(buffer)
                if (n < 0) break
                total += n
                require(total <= 700L * 1024 * 1024) { "Архив больше 700 MiB" }
                out.write(buffer, 0, n)
            }
        }
    }

    val names = linkedSetOf<String>()
    val staged = mutableListOf<String>()
    try {
        FileInputStream(source).use { raw ->
            val magic = ByteArray(4)
            val n = raw.read(magic)
            if (n >= 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte()) {
                FileInputStream(source).use { extractTar(GZIPInputStream(BufferedInputStream(it)), names, stageDir, staged) }
            } else if (n >= 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4b.toByte()) {
                ZipInputStream(BufferedInputStream(FileInputStream(source))).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            names.add(entry.name)
                            if (entry.name.endsWith(".tar.gz", true) || entry.name.endsWith(".tgz", true)) {
                                val nested = File(cacheDir, "orchard-nested-${System.nanoTime()}.tgz")
                                FileOutputStream(nested).use { out ->
                                    val buf = ByteArray(64 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val c = zip.read(buf)
                                        if (c < 0) break
                                        total += c
                                        require(total <= 700L * 1024 * 1024) { "Вложенный архив слишком большой" }
                                        out.write(buf, 0, c)
                                    }
                                }
                                FileInputStream(nested).use { extractTar(GZIPInputStream(BufferedInputStream(it)), names, stageDir, staged) }
                                nested.delete()
                            } else {
                                saveIfNeeded(entry.name, zip, stageDir, staged)
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            } else error("Формат не ZIP и не GZIP/TAR.GZ")
        }
    } finally {
        source.delete()
    }

    val image = names.any { it.substringAfterLast('/').equals("Image.gz", true) || it.substringAfterLast('/').equals("Image", true) }
    val dtb = names.any { it.substringAfterLast('/').equals("d10.dtb", true) }
    val modules = names.any { it.contains("/lib/modules/") || it.startsWith("lib/modules/") || it.contains("/modules/") || it.startsWith("modules/") }
    val buildInfo = names.any { it.substringAfterLast('/').equals("BUILD-INFO.txt", true) }
    val checksums = names.any { it.substringAfterLast('/').equals("SHA256SUMS", true) }
    return KernelCheck(
        image, dtb, modules, buildInfo, checksums, staged.distinct(),
        "Просмотрено записей: ${names.size}."
    )
}

private fun saveIfNeeded(fullName: String, stream: InputStream, stageDir: File, staged: MutableList<String>) {
    val base = fullName.substringAfterLast('/')
    val keep = base.equals("Image.gz", true) || base.equals("Image", true) ||
        base.equals("d10.dtb", true) || base.equals("BUILD-INFO.txt", true) ||
        base.equals("SHA256SUMS", true)
    if (!keep) return
    val outFile = File(stageDir, base)
    FileOutputStream(outFile).use { out ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
    }
    staged.add("$base (${outFile.length() / 1024} KB)")
}

private fun extractTar(
    input: InputStream,
    names: MutableSet<String>,
    stageDir: File,
    staged: MutableList<String>
) {
    input.use { stream ->
        val header = ByteArray(512)
        var countEntries = 0
        while (countEntries < 100000) {
            var offset = 0
            while (offset < 512) {
                val n = stream.read(header, offset, 512 - offset)
                if (n < 0) return
                offset += n
            }
            if (header.all { it == 0.toByte() }) return
            val name = header.copyOfRange(0, 100).toString(Charsets.US_ASCII).trimEnd('\u0000')
            val prefix = header.copyOfRange(345, 500).toString(Charsets.US_ASCII).trimEnd('\u0000')
            val fullName = if (prefix.isNotBlank()) "$prefix/$name" else name
            if (fullName.isNotBlank()) names.add(fullName)
            val sizeText = header.copyOfRange(124, 136).toString(Charsets.US_ASCII).trim('\u0000', ' ')
            val size = sizeText.toLongOrNull(8) ?: 0L
            require(size in 0..(700L * 1024 * 1024)) { "Некорректный размер TAR" }

            val base = fullName.substringAfterLast('/')
            val keep = base.equals("Image.gz", true) || base.equals("Image", true) ||
                base.equals("d10.dtb", true) || base.equals("BUILD-INFO.txt", true) ||
                base.equals("SHA256SUMS", true)

            if (keep && size > 0) {
                val outFile = File(stageDir, base)
                FileOutputStream(outFile).use { out ->
                    var left = size
                    val buf = ByteArray(64 * 1024)
                    while (left > 0) {
                        val toRead = minOf(buf.size.toLong(), left).toInt()
                        val r = stream.read(buf, 0, toRead)
                        if (r < 0) return
                        out.write(buf, 0, r)
                        left -= r
                    }
                }
                staged.add("$base (${outFile.length() / 1024} KB)")
            } else {
                var toSkip = size
                while (toSkip > 0) {
                    val skipped = stream.skip(toSkip)
                    if (skipped > 0) toSkip -= skipped
                    else if (stream.read() == -1) return
                    else toSkip--
                }
            }

            var pad = (512 - (size % 512)) % 512
            while (pad > 0) {
                val skipped = stream.skip(pad)
                if (skipped > 0) pad -= skipped
                else if (stream.read() == -1) return
                else pad--
            }
            countEntries++
        }
    }
}
