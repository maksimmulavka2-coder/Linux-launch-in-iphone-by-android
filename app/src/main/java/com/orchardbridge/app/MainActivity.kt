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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

private val Bg = Color(0xFF080E18)
private val Panel = Color(0xFF121E2D)
private val Accent = Color(0xFF65D9E8)
private val Muted = Color(0xFF9AAEC3)
private const val USB_PERM = "com.orchardbridge.app.USB_PERMISSION"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent, background = Bg, surface = Panel,
                    onBackground = Color.White, onSurface = Color.White
                )
            ) { Surface(Modifier.fillMaxSize(), color = Bg) { OrchardHome() } }
        }
    }
}

@Composable
private fun OrchardHome() {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val usb = remember { context.getSystemService(Context.USB_SERVICE) as UsbManager }
    val stageDir = remember { File(context.filesDir, "stage/d10") }

    var usbStatus by remember { mutableStateOf("iPhone не подключён.") }
    var stageList by remember { mutableStateOf("…") }
    var busy by remember { mutableStateOf(false) }
    var log by remember {
        mutableStateOf(
            "Native: ${OrchardNative.version()}\n" +
            "checkm8: ${if (OrchardNative.hasCheckm8()) "модуль загружен" else "модуль не собран"}"
        )
    }

    fun refreshStage() {
        stageDir.mkdirs()
        stageList = stageDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }
            ?.joinToString("\n") { "• ${it.name} — ${it.length() / 1024} KB" } ?: "пусто"
    }
    LaunchedEffect(Unit) { refreshStage() }

    val uiLog: (String) -> Unit = { m -> activity.runOnUiThread { log = (log + "\n" + m).takeLast(4000) } }
    val uiDone: (String) -> Unit = { m ->
        activity.runOnUiThread { log = (log + "\n" + m).takeLast(4000); busy = false; refreshStage() }
    }

    DisposableEffect(Unit) {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                val granted = i?.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ?: false
                usbStatus = if (granted) "USB-доступ выдан" else "USB-доступ отклонён"
            }
        }
        // broadcast приходит из системы -> EXPORTED, иначе на 13+ грант может не дойти
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(rx, IntentFilter(USB_PERM), Context.RECEIVER_EXPORTED)
        else @Suppress("DEPRECATION") context.registerReceiver(rx, IntentFilter(USB_PERM))
        onDispose { runCatching { context.unregisterReceiver(rx) } }
    }

    fun findIPhone(): UsbDevice? = usb.deviceList.values.firstOrNull {
        it.vendorId == 0x05AC &&
            (it.productId == 0x1227 || it.productId == 0x1281 || it.productId == 0x4141)
    }

    fun requestUsb() {
        val dev = findIPhone()
        if (dev == null) {
            usbStatus = "iPhone не найден. Нужен DFU (1227), Recovery (1281) или PongoOS (4141)."
            return
        }
        usbStatus = "Найден PID %04X".format(dev.productId)
        if (usb.hasPermission(dev)) { usbStatus += " — доступ уже есть"; return }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(context, 1001, Intent(USB_PERM).setPackage(context.packageName), flags)
        usb.requestPermission(dev, pi)
        usbStatus = "Ожидаю подтверждения Android…"
    }

    fun diag() {
        val dev = findIPhone() ?: run { uiLog("iPhone не подключён"); return }
        if (!usb.hasPermission(dev)) { uiLog("Сначала нажми «USB-доступ»"); return }
        val conn = usb.openDevice(dev) ?: run { uiLog("openDevice = null"); return }
        try {
            uiLog("PID=%04X fd-check=%d (0=OK)".format(dev.productId, OrchardNative.verifyUsbFd(conn.fileDescriptor)))
            if (dev.productId == 0x1227) {
                val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
                uiLog("DFU status=${st?.status} state=${st?.state} poll=${st?.pollTimeoutMs}ms")
            }
        } finally { conn.close() }
    }

    fun pwn() {
        busy = true
        uiLog("checkm8: ищу iPhone в DFU…")
        OrchardActions.pwn(activity, usb, uiLog, uiDone)
    }

    fun sendPongo() {
        val dev = findIPhone()
        if (dev == null || dev.productId != 0x1227) { uiLog("Нужен iPhone в DFU (PID 1227)"); return }
        if (!usb.hasPermission(dev)) { uiLog("Нет USB-доступа"); return }
        val f = File(stageDir, "pongo.bin")
        if (!f.exists()) { uiLog("Нет pongo.bin в stage — добавь файл кнопкой выше"); return }
        busy = true
        Thread {
            val r = runCatching {
                val bytes = f.readBytes()
                val conn = usb.openDevice(dev) ?: error("openDevice = null")
                try {
                    val c0 = OrchardNative.claim(conn.fileDescriptor, 0)
                    if (c0 != 0) error("claimInterface = $c0")
                    try {
                        val rc = OrchardNative.sendDfuPayload(conn.fileDescriptor, bytes, 0) { s, t -> uiLog("DFU $s/$t") }
                        val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
                        "pongo.bin отправлен: rc=$rc state=${st?.state}. Теперь снова «USB-доступ» (PID 4141)."
                    } finally { OrchardNative.release(conn.fileDescriptor, 0) }
                } finally { conn.close() }
            }
            uiDone(r.getOrElse { "Ошибка DFU: ${it.message}" })
        }.start()
    }

    fun boot() { busy = true; uiLog("Собираю m1n1-linux.bin…"); OrchardActions.bootLinux(usb, stageDir, uiLog, uiDone) }
    fun console() { busy = true; OrchardActions.console(usb, uiLog, uiDone) }

    fun dfuCtl(abort: Boolean) {
        val dev = findIPhone()
        if (dev == null || dev.productId != 0x1227) { uiLog("Нужен DFU (1227)"); return }
        if (!usb.hasPermission(dev)) { uiLog("Нет USB-доступа"); return }
        val conn = usb.openDevice(dev) ?: run { uiLog("openDevice = null"); return }
        try {
            val rc = if (abort) OrchardNative.abortDfu(conn.fileDescriptor, 0)
                     else OrchardNative.clearDfuStatus(conn.fileDescriptor, 0)
            val st = OrchardNative.readDfuStatus(conn.fileDescriptor, 0)
            uiLog("${if (abort) "ABORT" else "CLRSTATUS"}: rc=$rc state=${st?.state}")
        } finally { conn.close() }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            var name = uri.lastPathSegment ?: "file.bin"
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
            stageDir.mkdirs()
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    File(stageDir, name).outputStream().use { out -> inp.copyTo(out) }
                }
            }.onSuccess { uiLog("Добавлен $name"); refreshStage() }
                .onFailure { uiLog("Ошибка копирования: ${it.message}") }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(4.dp))
        Text("ORCHARD BRIDGE", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text("Linux для iPhone 7", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Text("checkm8 → PongoOS → m1n1 → Linux", color = Muted, fontSize = 13.sp)

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("USB", color = Accent, fontWeight = FontWeight.SemiBold)
                Text(usbStatus, color = Color.White, fontSize = 13.sp)
                Button(onClick = { requestUsb() }, modifier = Modifier.fillMaxWidth()) { Text("USB-доступ к iPhone") }
                OutlinedButton(onClick = { diag() }, modifier = Modifier.fillMaxWidth()) { Text("Диагностика USB / NDK") }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Файлы в stage", color = Accent, fontWeight = FontWeight.SemiBold)
                Text("Нужны: pongo.bin, m1n1.bin, t8010*.dtb, Image (или vmlinuz), initramfs",
                    color = Muted, fontSize = 11.sp)
                Text(stageList, color = Color.White, fontSize = 12.sp)
                Button(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Добавить файл в stage")
                }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Загрузка", color = Accent, fontWeight = FontWeight.SemiBold)
                Button(enabled = !busy, onClick = { pwn() }, modifier = Modifier.fillMaxWidth()) {
                    Text("1) Pwned DFU (checkm8)")
                }
                Button(enabled = !busy, onClick = { sendPongo() }, modifier = Modifier.fillMaxWidth()) {
                    Text("2) pongo.bin по DFU")
                }
                Button(enabled = !busy, onClick = { boot() }, modifier = Modifier.fillMaxWidth()) {
                    Text("3) m1n1-linux.bin + bootm")
                }
                OutlinedButton(enabled = !busy, onClick = { console() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Консоль PongoOS")
                }
                OutlinedButton(enabled = !busy, onClick = { dfuCtl(false) }, modifier = Modifier.fillMaxWidth()) {
                    Text("DFU Clear Status")
                }
                OutlinedButton(enabled = !busy, onClick = { dfuCtl(true) }, modifier = Modifier.fillMaxWidth()) {
                    Text("DFU Abort")
                }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1C2A3B))) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(if (busy) "Работаю…" else "Лог", color = Accent, fontWeight = FontWeight.Bold)
                Text(log, color = Color.White, fontSize = 11.sp)
            }
        }
    }
}
