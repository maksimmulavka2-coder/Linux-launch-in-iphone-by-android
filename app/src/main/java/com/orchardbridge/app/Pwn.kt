package com.orchardbridge.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.activity.ComponentActivity
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PwnBridge(private val activity: ComponentActivity, private val usb: UsbManager,
                private val onLog: (String) -> Unit) {
    private var conn: UsbDeviceConnection? = null
    private val action = "com.orchardbridge.app.PWN_USB_PERM"

    fun acquire(vid: Int, pid: Int, pollMs: Int): Int {
        val deadline = System.currentTimeMillis() + pollMs.coerceAtLeast(300)
        while (System.currentTimeMillis() < deadline) {
            val dev = usb.deviceList.values.firstOrNull { it.vendorId == vid && it.productId == pid }
            if (dev != null) {
                if (!usb.hasPermission(dev) && !grant(dev)) { Thread.sleep(150); continue }
                val c = usb.openDevice(dev)
                if (c != null) {
                    release()
                    conn = c
                    onLog("USB fd=${c.fileDescriptor} для %04X:%04X".format(vid, pid))
                    return c.fileDescriptor
                }
            }
            Thread.sleep(120)
        }
        return -1
    }

    fun release() { runCatching { conn?.close() }; conn = null }
    fun log(msg: String) { onLog(msg) }

    private fun grant(dev: UsbDevice): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                ok = i?.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ?: false
                latch.countDown()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(rx, IntentFilter(action), Context.RECEIVER_EXPORTED)
        else @Suppress("DEPRECATION") activity.registerReceiver(rx, IntentFilter(action))
        try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(activity, 2002,
                Intent(action).setPackage(activity.packageName), flags)
            activity.runOnUiThread { usb.requestPermission(dev, pi) }
            latch.await(30, TimeUnit.SECONDS)
        } finally { runCatching { activity.unregisterReceiver(rx) } }
        return ok && usb.hasPermission(dev)
    }
}

object OrchardActions {
    fun pwn(activity: ComponentActivity, usb: UsbManager, log: (String) -> Unit, done: (String) -> Unit) {
        if (!OrchardNative.hasCheckm8()) { done("Модуль checkm8 не собран (нет liborchard_checkm8)."); return }
        Thread {
            val bridge = PwnBridge(activity, usb, log)
            var rc = -99
            try {
                // донор часто остаётся в dfuMANIFEST (state 7/8) — нормализуем перед эксплойтом
                log("Нормализую состояние DFU…")
                OrchardNative.pwnReset(bridge, 5000)
                rc = OrchardNative.pwnDfu(bridge, 90000, 20, 0)
                if (rc == 0) {
                    log("Попытка 1 не удалась. Нормализую DFU и пробую ещё раз…")
                    OrchardNative.pwnReset(bridge, 5000)
                    rc = OrchardNative.pwnDfu(bridge, 90000, 20, 0)
                }
            } catch (t: Throwable) {
                rc = -99
            } finally {
                bridge.release()
            }
            done(when (rc) {
                1 -> "PWNED DFU ✅ — переткни кабель, затем кнопка 2 (pongo.bin)"
                0 -> "checkm8 не удался с двух попыток. Переведи iPhone в DFU заново (см. лог)."
                else -> "Ошибка checkm8: rc=$rc"
            })
        }.start()
    }

    fun bootLinux(usb: UsbManager, stageDir: File, log: (String) -> Unit, done: (String) -> Unit) {
        Thread {
            val r = runCatching {
                val built = BootImageBuilder.build(stageDir)
                log("Блоб: ${built.parts.joinToString(" + ")} = ${built.file.length() / 1024} KB")
                val t = PongoTransport(usb)
                t.open().use { s ->
                    log("PongoOS на связи, отправляю m1n1-linux.bin…")
                    t.upload(s, built.file.readBytes())
                    log("Отправлено. Шлю bootm…")
                    t.command(s, "bootm")
                    t.drain(s, log, 15000)
                }
                "bootm отправлен. Смотри экран iPhone / консоль."
            }
            done(r.getOrElse { "Ошибка: ${it.message}" })
        }.start()
    }

    fun console(usb: UsbManager, log: (String) -> Unit, done: (String) -> Unit) {
        Thread {
            val r = runCatching {
                val t = PongoTransport(usb)
                t.open().use { s -> t.drain(s, log, 6000) }
                "Консоль прочитана."
            }
            done(r.getOrElse { "Ошибка: ${it.message}" })
        }.start()
    }
}
