package com.example.nasexplorer

import org.apache.commons.net.ProtocolCommandEvent
import org.apache.commons.net.ProtocolCommandListener
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import java.io.*
import java.time.Duration

/** Последние команды и ответы сервера для отчёта. Пароль не записывается. */
object FtpLog : ProtocolCommandListener {
    private val lines = ArrayDeque<String>()

    @Synchronized
    private fun add(line: String) {
        lines.addLast(line.trim())
        while (lines.size > 150) lines.removeFirst()
    }

    @Synchronized
    fun text() = lines.joinToString("\n")

    override fun protocolCommandSent(e: ProtocolCommandEvent) =
        add(if (e.command.equals("PASS", true)) "> PASS ***" else "> " + e.message)

    override fun protocolReplyReceived(e: ProtocolCommandEvent) = add("< " + e.message)
}

class FtpSession(val host: String, val port: Int, private val user: String, private val pass: String) {
    private var shared: FTPClient? = null

    fun open(): FTPClient {
        val c = FTPClient()
        c.controlEncoding = "UTF-8"
        c.setAutodetectUTF8(true)
        c.connectTimeout = 15000
        c.defaultTimeout = 30000
        c.setDataTimeout(Duration.ofSeconds(30))
        c.setControlKeepAliveTimeout(Duration.ofSeconds(60))
        c.listHiddenFiles = true
        c.addProtocolCommandListener(FtpLog)
        c.connect(host, port)
        if (!FTPReply.isPositiveCompletion(c.replyCode) ||
            !c.login(user.ifEmpty { "anonymous" }, if (user.isEmpty()) "anonymous@" else pass)) {
            val reply = c.replyString
            runCatching { c.disconnect() }
            throw IOException("FTP: вход не выполнен. $reply")
        }
        c.enterLocalPassiveMode()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        return c
    }

    /** Общее соединение для списков и команд; при обрыве подключается заново. */
    @Synchronized
    fun <T> use(block: (FTPClient) -> T): T {
        val alive = shared?.let { runCatching { it.sendNoOp() }.getOrDefault(false) } == true
        if (!alive) {
            runCatching { shared?.disconnect() }
            shared = open()
        }
        return block(shared!!)
    }
}

/** remote: путь на сервере без косой черты в конце, корень это пустая строка. */
class FtpNode(
    private val s: FtpSession,
    private val remote: String,
    override val isDir: Boolean,
    private val listed: Long? = null
) : Node {
    private val server get() = remote.ifEmpty { "/" }
    override val name get() = remote.substringAfterLast('/')
    override val path get() = "ftp://${s.host}:${s.port}$remote" + if (isDir) "/" else ""

    override val size: Long
        get() = listed ?: s.use {
            it.getSize(server)?.trim()?.toLongOrNull() ?: throw IOException("Сервер не сообщил размер файла")
        }

    private fun files(c: FTPClient, dir: String): List<FTPFile> {
        val result = if (c.hasFeature("MLST")) c.mlistDir(dir) else c.listFiles(dir)
        if (!FTPReply.isPositiveCompletion(c.replyCode))
            throw IOException("FTP: не удалось открыть папку. ${c.replyString}")
        return result.filterNotNull().filter {
            val n = it.name.substringAfterLast('/')
            n != "." && n != ".." && n.isNotEmpty()
        }
    }

    override fun list(): List<Node> = s.use { c ->
        files(c, server).map {
            val n = it.name.substringAfterLast('/')
            FtpNode(s, "$remote/$n", it.isDirectory, if (it.isDirectory) 0L else it.size.takeIf { x -> x >= 0 })
        }
    }

    override fun exists(): Boolean = remote.isEmpty() || s.use { c ->
        files(c, remote.substringBeforeLast('/').ifEmpty { "/" })
            .any { it.name.substringAfterLast('/') == name }
    }

    override fun child(name: String, dir: Boolean) = FtpNode(s, "$remote/$name", dir)

    private val parentDir get() = remote.substringBeforeLast('/').ifEmpty { "/" }

    // часть роутеров разрешает запись только изнутри папки, а не по полному пути
    private fun enter(c: FTPClient): String {
        check(c, c.changeWorkingDirectory(parentDir), "Не удалось войти в папку")
        return name
    }

    private fun check(c: FTPClient, ok: Boolean, what: String) {
        if (!ok) throw IOException("$what: ${c.replyString?.trim()}")
    }

    override fun mkdir() = s.use { check(it, it.makeDirectory(enter(it)), "Не удалось создать папку") }

    override fun createFile() {
        if (exists()) throw IOException("Такой файл уже есть")
        s.use { check(it, it.storeFile(enter(it), ByteArrayInputStream(ByteArray(0))), "Не удалось создать файл") }
    }

    override fun delete() = s.use {
        val n = enter(it)
        check(it, if (isDir) it.removeDirectory(n) else it.deleteFile(n), "Не удалось удалить $name")
    }

    override fun rename(newName: String, parent: Node) {
        val target = parent.child(newName, isDir) as FtpNode
        s.use {
            val from = enter(it)
            val to = if (target.parentDir == parentDir) newName else target.server
            check(it, it.rename(from, to), "Не удалось переименовать $name")
        }
    }

    // на каждую передачу отдельное соединение: FTP ведёт только одну за раз
    override fun input(): InputStream {
        val c = s.open()
        val stream = c.retrieveFileStream(enter(c)) ?: fail(c, "Не удалось прочитать файл")
        return object : FilterInputStream(stream) {
            override fun close() {
                try {
                    super.close()
                    if (!c.completePendingCommand()) throw IOException("FTP: файл получен не полностью")
                } finally { runCatching { c.disconnect() } }
            }
        }
    }

    override fun output(): OutputStream {
        val c = s.open()
        val stream = c.storeFileStream(enter(c)) ?: fail(c, "Не удалось записать файл")
        return object : FilterOutputStream(stream) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() {
                try {
                    super.close()
                    if (!c.completePendingCommand()) throw IOException("FTP: сервер не принял файл")
                } finally { runCatching { c.disconnect() } }
            }
        }
    }

    private fun fail(c: FTPClient, what: String): Nothing {
        val reply = c.replyString?.trim()
        runCatching { c.disconnect() }
        throw IOException("$what: $reply")
    }
}
