package com.example.nasexplorer

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.*

enum class Conflict { SKIP, REPLACE, KEEP_BOTH }
class Job(val items: List<Node>, val target: Node, val move: Boolean, val conflict: Conflict)

class TransferService : Service() {
    companion object {
        @Volatile var job: Job? = null
        @Volatile var running = false
        @Volatile var status = ""
        @Volatile private var cancelled = false
        var onChange: (() -> Unit)? = null
        private const val CHANNEL = "transfer"
    }

    private var done = 0
    private var skipped = 0
    private val written = mutableSetOf<String>()
    private var denied = false
    private val errors = mutableListOf<String>()
    private var lastUpdate = 0L
    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") { cancelled = true; return START_NOT_STICKY }
        val j = job
        if (j == null || running) return START_NOT_STICKY
        running = true; cancelled = false; done = 0; skipped = 0; errors.clear(); written.clear(); denied = false

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Передача файлов", NotificationManager.IMPORTANCE_LOW))
        val n = notification("Подготовка…", true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)

        // чтобы передача не засыпала при выключенном экране
        val wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nas:transfer")
        @Suppress("DEPRECATION")
        val wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nas:transfer")
        wake.acquire(12 * 60 * 60 * 1000L); wifi.acquire()

        Thread {
            try {
                for (item in j.items) {
                    if (cancelled || denied) break
                    try { transfer(item, j.target, j) }
                    catch (e: Exception) { fail(item, e) }
                }
            } finally {
                if (wake.isHeld) wake.release()
                if (wifi.isHeld) wifi.release()
                status = (if (cancelled) "Отменено. " else "Готово. ") +
                    "Файлов: $done, пропущено: $skipped, ошибок: ${errors.size}" +
                    (errors.firstOrNull()?.let { "\n$it" } ?: "")
                running = false; job = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java).notify(2, notification(status, false))
                ui.post { onChange?.invoke() }
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }

    private fun transfer(src: Node, dir: Node, j: Job) {
        if (cancelled || denied) return
        var target = dir.child(src.name, src.isDir)
        // сам в себя копировать нельзя: при замене это уничтожило бы оригинал
        val from = src.path.trimEnd('/')
        val to = target.path.trimEnd('/')
        if (to.equals(from, true) || (src.isDir && to.startsWith("$from/", true))) {
            if (to.equals(from, true) && !j.move && j.conflict == Conflict.KEEP_BOTH) {
                target = freeName(dir, src)
            } else { skipped++; return }
        }

        if (src.isDir) {
            if (!target.exists()) target.mkdir()
            else if (!isFolder(dir, src.name)) throw Exception("здесь уже есть файл с таким именем")
            src.list().forEach {
                try { transfer(it, target, j) }
                catch (e: Exception) { fail(it, e) }
            }
            // исходную папку убираем, только если из неё всё переехало
            if (j.move && !cancelled && src.list().isEmpty()) src.delete()
            return
        }

        // одноимённые файлы из разных папок (из галереи) не должны затирать друг друга
        if (target.path in written) target = freeName(dir, src)

        if (target.exists()) {
            if (isFolder(dir, src.name)) throw Exception("здесь уже есть папка с таким именем")
            when (j.conflict) {
                Conflict.SKIP -> { skipped++; return }
                Conflict.KEEP_BOTH -> target = freeName(dir, src)
                Conflict.REPLACE -> {}
            }
        }

        // сначала во временный файл, чтобы обрыв связи не оставил битую копию
        val part = dir.child("nas-${System.nanoTime()}.part")
        try {
            val total = src.size
            var copied = 0L
            src.input().use { input ->
                part.output().use { out ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        if (cancelled) throw Exception("отменено")
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        copied += r
                        progress(src.name, copied, total)
                    }
                }
            }
            if (copied != total || part.size != total) throw Exception("копия не совпала по размеру")
        } catch (e: Exception) {
            runCatching { part.delete() }
            if (cancelled) return
            throw e
        }
        if (target.exists()) target.delete()
        part.rename(target.name, dir)
        written.add(target.path)
        if (j.move) src.delete()
        done++
    }

    private fun fail(item: Node, e: Exception) {
        val text = e.message.orEmpty()
        // запрет записи будет для всех файлов, дальше пробовать незачем
        if (text.contains("550") && text.contains("denied", true) || text.contains("Access is denied", true)) {
            denied = true
            errors += "Сервер запрещает запись или удаление. Проверьте в настройках роутера или NAS, " +
                "что у этого логина есть право на запись. Ответ сервера: $text"
        } else errors += "${item.name}: $text"
    }

    private fun isFolder(dir: Node, name: String) =
        dir.list().any { it.name.equals(name, true) && it.isDir }

    private fun freeName(dir: Node, src: Node): Node {
        val dot = src.name.lastIndexOf('.').takeIf { it > 0 && !src.isDir } ?: src.name.length
        var i = 1
        while (true) {
            val c = dir.child(src.name.substring(0, dot) + " ($i)" + src.name.substring(dot), src.isDir)
            if (!c.exists()) return c
            i++
        }
    }

    private fun progress(name: String, copied: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastUpdate < 700) return
        lastUpdate = now
        val pct = if (total > 0) copied * 100 / total else 0
        status = "Готово файлов: $done. $name — $pct%"
        getSystemService(NotificationManager::class.java).notify(1, notification(status, true))
        ui.post { onChange?.invoke() }
    }

    private fun notification(text: String, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("NAS Проводник").setContentText(text)
            .setContentIntent(open).setOngoing(ongoing).setOnlyAlertOnce(true)
        if (ongoing) {
            val stop = PendingIntent.getService(this, 1,
                Intent(this, TransferService::class.java).setAction("cancel"),
                PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Отмена", stop).build())
        }
        return b.build()
    }
}
