package com.example.nasexplorer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.util.LruCache
import android.util.Size
import android.view.*
import android.widget.*
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import java.io.File
import java.util.Properties
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private class Entry(val node: Node, val dir: Boolean, val size: Long)

    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = Executors.newFixedThreadPool(2)
    private val cache = LruCache<String, Bitmap>(150)

    // отдельный стек папок для телефона и для хранилища
    private val local = mutableListOf<Node>()
    private val remote = mutableListOf<Node>()
    private var onRemote = false
    private var shareRoot: Node? = null // то, что указано при подключении
    private val stack get() = if (onRemote) remote else local

    private var entries = listOf<Entry>()
    private val selected = linkedMapOf<String, Node>()
    private var clipboard = listOf<Node>()
    private var moving = false
    private var generation = 0

    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var actions: LinearLayout
    private val adapter = Files()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = column()
        root.fitsSystemWindows = true
        root.addView(row(
            button("Телефон") { switchTo(false) },
            button("Хранилище") { switchTo(true) },
            button("Подключить") { connectDialog() }))
        title = TextView(this).apply { setPadding(24, 8, 24, 8) }
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("Корневая") { rootDialog() })
        })
        root.addView(row(
            button("Назад") { back() },
            button("Выбрать всё") { selectAll() },
            button("Создать") { createDialog() },
            button("Обновить") { refresh() }))
        val list = ListView(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, i, _ ->
            val e = entries[i]
            if (e.dir && selected.isEmpty()) { stack.add(e.node); refresh() } else toggle(e.node)
        }
        list.setOnItemLongClickListener { _, _, i, _ -> toggle(entries[i].node); true }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply { setPadding(24, 8, 24, 8) }
        root.addView(status)
        actions = column()
        root.addView(actions)
        root.addView(row(
            button("Фото и видео из галереи") { openGallery() },
            button("Отчёт FTP") { reportDialog() }))
        setContentView(root)

        val saved = getSharedPreferences("app", MODE_PRIVATE).getString("localRoot", null)
        val start = saved?.let { File(it) }?.takeIf { it.isDirectory }
        local.add(LocalNode(start ?: Environment.getExternalStorageDirectory()))
        askPermissions()
        updateActions()
    }

    override fun onResume() {
        super.onResume()
        TransferService.onChange = {
            status.text = TransferService.status
            if (!TransferService.running) refresh()
        }
        status.text = TransferService.status
        refresh()
        nextPermission()
    }

    override fun onPause() { TransferService.onChange = null; super.onPause() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            selected.isNotEmpty() -> { selected.clear(); adapter.notifyDataSetChanged(); updateActions() }
            stack.size > 1 -> back()
            else -> moveTaskToBack(true)
        }
    }

    // ---------- разрешения: спрашиваем по очереди ----------
    private var step = 0
    private var waiting = false

    private fun askPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT < 30) need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { waiting = true; requestPermissions(missing.toTypedArray(), 1) }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        waiting = false
        refresh()
    }

    @SuppressLint("BatteryLife")
    private fun nextPermission() {
        if (waiting || isFinishing) return
        val pkg = Uri.parse("package:$packageName")
        while (step < 3) {
            when (step++) {
                0 -> if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                    open(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)); return
                }
                1 -> if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
                    open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)); return
                }
                2 -> autostart()
            }
        }
    }

    private fun autostart() {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (prefs.getBoolean("autostartAsked", false)) return
        val screen = when (Build.MANUFACTURER.lowercase()) {
            "xiaomi" -> ComponentName("com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity")
            "huawei", "honor" -> ComponentName("com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
            else -> return
        }
        prefs.edit().putBoolean("autostartAsked", true).apply()
        AlertDialog.Builder(this).setTitle("Автозапуск")
            .setMessage("Разрешите автозапуск для NAS Проводник, чтобы система не закрывала передачу. " +
                "Если экран не откроется, найдите «Автозапуск» в настройках телефона.")
            .setPositiveButton("Открыть") { _, _ -> open(Intent().setComponent(screen)) }
            .setNegativeButton("Позже", null).show()
    }

    private fun open(i: Intent) {
        try { startActivity(i) } catch (e: Exception) { toast("Откройте настройки приложения вручную") }
    }

    // ---------- подключение ----------
    private fun connectDialog() {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val smb = RadioButton(this).apply { id = View.generateViewId(); text = "SMB (NAS, Windows)" }
        val ftp = RadioButton(this).apply { id = View.generateViewId(); text = "FTP" }
        val type = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL; addView(smb); addView(ftp) }
        val host = field("Адрес, например 192.168.1.10", prefs.getString("host", "")!!)
        val port = field("Порт FTP (обычно 21)", prefs.getString("port", "21")!!)
        port.inputType = InputType.TYPE_CLASS_NUMBER
        val share = field("Папка (можно пусто)", prefs.getString("share", "")!!)
        val user = field("Логин (пусто = без пароля)", prefs.getString("user", "")!!)
        val pass = field("Пароль", "")
        pass.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        type.setOnCheckedChangeListener { _, id -> port.visibility = if (id == ftp.id) View.VISIBLE else View.GONE }
        port.visibility = View.GONE
        type.check(if (prefs.getBoolean("ftp", false)) ftp.id else smb.id)
        val box = column()
        listOf(type, host, port, share, user, pass).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle("Сетевое хранилище").setView(box)
            .setPositiveButton("Подключить") { _, _ ->
                val isFtp = ftp.isChecked
                val h = host.text.toString().trim().substringAfter("://").trimEnd('/')
                if (h.isEmpty()) return@setPositiveButton toast("Введите адрес")
                val p = port.text.toString().toIntOrNull() ?: 21
                val sh = share.text.toString().trim().trim('/')
                val u = user.text.toString().trim()
                val pw = pass.text.toString()
                prefs.edit().putBoolean("ftp", isFtp).putString("host", h).putString("port", p.toString())
                    .putString("share", sh).putString("user", u).apply()
                status.text = "Подключение…"
                io.execute {
                    try {
                        val rootNode: Node
                        val make: (String) -> Node
                        if (isFtp) {
                            val session = FtpSession(h, p, u, pw)
                            val prefix = "ftp://$h:$p"
                            make = { FtpNode(session, it.removePrefix(prefix).trimEnd('/'), true) }
                            rootNode = make(prefix + if (sh.isEmpty()) "/" else "/$sh/")
                        } else {
                            val props = Properties()
                            props["jcifs.smb.client.minVersion"] = "SMB202"
                            props["jcifs.smb.client.maxVersion"] = "SMB311"
                            props["jcifs.smb.client.responseTimeout"] = "30000"
                            val base = BaseContext(PropertyConfiguration(props))
                            val ctx = if (u.isEmpty()) base.withGuestCrendentials()
                                else base.withCredentials(NtlmPasswordAuthenticator("", u, pw))
                            make = { SmbNode(it, ctx) }
                            rootNode = make("smb://$h/" + if (sh.isEmpty()) "" else "$sh/")
                        }
                        rootNode.list()
                        // сохранённая корневая папка, если она внутри этого подключения и ещё открывается
                        val chosen = prefs.getString("remoteRoot", null)
                            ?.takeIf { it.startsWith(rootNode.path) }
                            ?.let { make(it) }
                            ?.takeIf { node -> runCatching { node.list() }.isSuccess }
                        runOnUiThread {
                            if (clipboard.any { it !is LocalNode }) clipboard = emptyList()
                            shareRoot = rootNode
                            remote.clear(); remote.add(chosen ?: rootNode); status.text = "Подключено"; switchTo(true)
                        }
                    } catch (e: Throwable) {
                        runOnUiThread { status.text = "Не удалось подключиться: ${e.message}" }
                    }
                }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun reportDialog() {
        val report = FtpLog.text().ifEmpty { "Пока пусто: подключитесь по FTP и повторите действие." }
        AlertDialog.Builder(this).setTitle("Отчёт FTP").setMessage(report)
            .setPositiveButton("Копировать") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("FTP", report))
                toast("Скопировано")
            }
            .setNegativeButton("Закрыть", null).show()
    }

    // ---------- корневая папка ----------
    private fun rootDialog() {
        val dir = stack.lastOrNull() ?: return
        AlertDialog.Builder(this).setTitle("Корневая папка")
            .setMessage("Сейчас открыта:\n${dir.path}")
            .setPositiveButton("Сделать корневой") { _, _ -> setRoot(dir, true) }
            .setNeutralButton("Сбросить") { _, _ ->
                val usual = if (onRemote) shareRoot else LocalNode(Environment.getExternalStorageDirectory())
                if (usual != null) setRoot(usual, false)
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun setRoot(dir: Node, save: Boolean) {
        val key = if (onRemote) "remoteRoot" else "localRoot"
        val edit = getSharedPreferences("app", MODE_PRIVATE).edit()
        if (save) edit.putString(key, dir.path) else edit.remove(key)
        edit.apply()
        stack.clear(); stack.add(dir); selected.clear(); refresh()
        toast(if (save) "Эта папка теперь корневая" else "Корневая папка сброшена")
    }

    // ---------- навигация и список ----------
    private fun switchTo(r: Boolean) {
        if (r && remote.isEmpty()) return connectDialog()
        onRemote = r; selected.clear(); refresh()
    }

    private fun back() {
        if (stack.size > 1) { stack.removeAt(stack.lastIndex); selected.clear(); refresh() }
    }

    private fun refresh() {
        val dir = stack.lastOrNull() ?: return
        val g = ++generation
        title.text = dir.path
        entries = emptyList(); adapter.notifyDataSetChanged(); updateActions()
        io.execute {
            try {
                val result = dir.list().filter { !it.name.endsWith(".part") }.map {
                    val d = it.isDir
                    Entry(it, d, if (d) 0 else runCatching { it.size }.getOrDefault(0))
                }.sortedWith(compareBy<Entry>({ !it.dir }, { it.node.name.lowercase() }))
                runOnUiThread { if (g == generation) { entries = result; adapter.notifyDataSetChanged() } }
            } catch (e: Exception) {
                runOnUiThread { if (g == generation) status.text = "Ошибка: ${e.message}" }
            }
        }
    }

    private fun toggle(n: Node) {
        if (selected.remove(n.path) == null) selected[n.path] = n
        adapter.notifyDataSetChanged(); updateActions()
    }

    private fun selectAll() {
        if (selected.size == entries.size) selected.clear()
        else entries.forEach { selected[it.node.path] = it.node }
        adapter.notifyDataSetChanged(); updateActions()
    }

    // ---------- действия ----------
    private fun updateActions() {
        actions.removeAllViews()
        if (selected.isNotEmpty()) {
            val n = selected.size
            actions.addView(row(
                button("Копировать ($n)") { take(false) },
                button("Переместить ($n)") { take(true) }))
            actions.addView(row(
                button("Переименовать") { renameDialog() },
                button("Удалить") { deleteDialog() }))
        } else if (clipboard.isNotEmpty()) {
            actions.addView(row(
                button(if (moving) "Переместить сюда" else "Скопировать сюда") { paste() },
                button("Отмена") { clipboard = emptyList(); updateActions() }))
        }
    }

    private fun take(move: Boolean) {
        clipboard = selected.values.toList(); moving = move
        selected.clear(); adapter.notifyDataSetChanged(); updateActions()
        toast("Откройте нужную папку (на телефоне или в хранилище) и нажмите «сюда»")
    }

    private fun paste() {
        val target = stack.lastOrNull() ?: return
        if (TransferService.running) return toast("Дождитесь окончания текущей передачи")
        startTransfer(clipboard, target, moving) { clipboard = emptyList(); updateActions() }
    }

    private fun startTransfer(items: List<Node>, target: Node, move: Boolean, started: () -> Unit) {
        val options = arrayOf("Пропустить", "Заменить", "Сохранить оба")
        AlertDialog.Builder(this).setTitle("Если файл уже есть:")
            .setItems(options) { _, i ->
                TransferService.job = Job(items, target, move, Conflict.values()[i])
                startForegroundService(Intent(this, TransferService::class.java))
                started()
            }.show()
    }

    // ---------- галерея ----------
    private var galleryTarget: Node? = null

    private fun openGallery() {
        if (TransferService.running) return toast("Дождитесь окончания текущей передачи")
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            return open(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")))
        }
        // файлы попадут в папку, которая открыта сейчас
        galleryTarget = stack.lastOrNull()
        startActivityForResult(Intent(this, GalleryActivity::class.java), 2)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val target = galleryTarget ?: return
        if (request != 2 || result != RESULT_OK) return
        val items = GalleryActivity.picked.map { LocalNode(File(it)) }
        GalleryActivity.picked = emptyList()
        startTransfer(items, target, GalleryActivity.move) {}
    }

    private fun createDialog() {
        val dir = stack.lastOrNull() ?: return
        val name = field("Имя, например заметка.txt", "")
        AlertDialog.Builder(this).setTitle("Создать").setView(name)
            .setPositiveButton("Файл") { _, _ -> named(name) { dir.child(it).createFile() } }
            .setNeutralButton("Папку") { _, _ -> named(name) { dir.child(it, true).mkdir() } }
            .setNegativeButton("Отмена", null).show()
    }

    private fun renameDialog() {
        if (selected.size != 1) return toast("Выберите что-то одно")
        val node = selected.values.first()
        val dir = stack.last()
        val name = field("Новое имя", node.name)
        AlertDialog.Builder(this).setTitle("Переименовать").setView(name)
            .setPositiveButton("OK") { _, _ ->
                named(name) {
                    if (dir.child(it).exists() && !it.equals(node.name, true)) throw Exception("Имя занято")
                    node.rename(it, dir)
                }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun deleteDialog() {
        val items = selected.values.toList()
        AlertDialog.Builder(this).setTitle("Удалить навсегда: ${items.size}?")
            .setMessage(items.take(10).joinToString("\n") { it.name })
            .setPositiveButton("Удалить") { _, _ -> run { items.forEach { deleteRecursive(it) } } }
            .setNegativeButton("Отмена", null).show()
    }

    private fun named(field: EditText, action: (String) -> Unit) {
        val n = field.text.toString().trim()
        if (n.isEmpty() || n == "." || n == ".." || n.contains('/') || n.contains('\\')) return toast("Недопустимое имя")
        run { action(n) }
    }

    private fun run(action: () -> Unit) {
        selected.clear()
        io.execute {
            val error = runCatching(action).exceptionOrNull()
            runOnUiThread { if (error != null) toast("Ошибка: ${error.message}"); refresh() }
        }
    }

    // ---------- строки списка и миниатюры ----------
    private inner class Files : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(i: Int) = entries[i]
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val e = entries[i]
            val box = CheckBox(this@MainActivity).apply { isClickable = false; isFocusable = false }
            box.isChecked = e.node.path in selected
            box.setOnClickListener { toggle(e.node) }
            box.isClickable = true
            val icon = ImageView(this@MainActivity)
            icon.setImageResource(if (e.dir) android.R.drawable.ic_menu_more
                else android.R.drawable.ic_menu_save)
            val text = TextView(this@MainActivity).apply {
                text = (if (e.dir) "📁 " else "") + e.node.name +
                    if (e.dir) "" else "\n" + android.text.format.Formatter.formatFileSize(context, e.size)
                setPadding(24, 0, 0, 0)
            }
            if (!e.dir) thumbnail(e, icon)
            return LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(16, 12, 16, 12)
                addView(box)
                addView(icon, 120, 120)
                addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
    }

    private fun thumbnail(e: Entry, view: ImageView) {
        val key = e.node.path
        cache.get(key)?.let { view.setImageBitmap(it); return }
        val ext = e.node.name.substringAfterLast('.', "").lowercase()
        val image = ext in listOf("jpg", "jpeg", "png", "webp", "gif", "heic")
        val video = ext in listOf("mp4", "mkv", "mov", "webm", "3gp")
        val isLocal = e.node is LocalNode
        // из сети берём только небольшие фото, чтобы список не тормозил
        if (!(image && (isLocal || (e.node is SmbNode && e.size < 8_000_000))) && !(video && isLocal)) return
        view.tag = key
        thumbs.execute {
            val bmp = runCatching {
                if (video && Build.VERSION.SDK_INT >= 29)
                    ThumbnailUtils.createVideoThumbnail(File(key), Size(160, 160), null)
                else if (image) {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    e.node.input().use { BitmapFactory.decodeStream(it, null, o) }
                    var s = 1
                    while (o.outWidth / s > 240 || o.outHeight / s > 240) s *= 2
                    val o2 = BitmapFactory.Options().apply { inSampleSize = s }
                    e.node.input().use { BitmapFactory.decodeStream(it, null, o2) }
                } else null
            }.getOrNull() ?: return@execute
            cache.put(key, bmp)
            runOnUiThread { if (view.tag == key) view.setImageBitmap(bmp) }
        }
    }

    // ---------- мелочи ----------
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row(vararg v: View) = LinearLayout(this).apply {
        v.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    }
    private fun button(t: String, click: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 13f; setOnClickListener { click() }
    }
    private fun field(h: String, value: String) = EditText(this).apply {
        hint = h; setText(value); isSingleLine = true
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
