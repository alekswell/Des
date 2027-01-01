package com.example.nasexplorer

import jcifs.CIFSContext
import jcifs.smb.SmbFile
import java.io.*

/** Файл или папка: на телефоне или в сетевом хранилище. */
interface Node {
    val name: String
    val path: String
    val isDir: Boolean
    val size: Long
    fun exists(): Boolean
    fun list(): List<Node>
    fun child(name: String, dir: Boolean = false): Node
    fun mkdir()
    fun createFile()
    fun delete()
    fun rename(newName: String, parent: Node)
    fun input(): InputStream
    fun output(): OutputStream
}

class LocalNode(private val f: File) : Node {
    override val name: String get() = f.name
    override val path: String get() = f.absolutePath
    override val isDir get() = f.isDirectory
    override val size get() = f.length()
    override fun exists() = f.exists()
    override fun list(): List<Node> =
        (f.listFiles() ?: throw IOException("Нет доступа к папке")).map { LocalNode(it) }
    override fun child(name: String, dir: Boolean) = LocalNode(File(f, name))
    override fun mkdir() { if (!f.mkdir()) throw IOException("Не удалось создать папку") }
    override fun createFile() { if (!f.createNewFile()) throw IOException("Такой файл уже есть") }
    override fun delete() { if (!f.delete()) throw IOException("Не удалось удалить ${f.name}") }
    override fun rename(newName: String, parent: Node) {
        if (!f.renameTo(File(parent.path, newName))) throw IOException("Не удалось переименовать ${f.name}")
    }
    override fun input() = FileInputStream(f)
    override fun output() = FileOutputStream(f)
}

class SmbNode(private val url: String, private val ctx: CIFSContext) : Node {
    private fun file() = SmbFile(url, ctx)
    override val path get() = url
    override val name get() = url.trimEnd('/').substringAfterLast('/')
    override val isDir get() = url.endsWith("/")
    override val size: Long get() = file().use { it.length() }
    override fun exists() = file().use { it.exists() } ||
        SmbFile(if (isDir) url.dropLast(1) else "$url/", ctx).use { it.exists() }
    override fun list(): List<Node> = file().use { dir ->
        dir.listFiles().map { c ->
            c.use {
                val n = it.name.trimEnd('/')
                SmbNode(url + n + if (it.isDirectory) "/" else "", ctx)
            }
        }.filter { !it.name.endsWith("$") }
    }
    override fun child(name: String, dir: Boolean) = SmbNode(url + name + if (dir) "/" else "", ctx)
    override fun mkdir() = file().use { it.mkdir() }
    override fun createFile() = file().use { it.createNewFile() }
    // jcifs удаляет папку вместе с содержимым, поэтому вызывающий код сам следит, что можно
    override fun delete() = file().use { it.delete() }
    override fun rename(newName: String, parent: Node) {
        file().use { src ->
            (parent.child(newName, isDir) as SmbNode).file().use { dst -> src.renameTo(dst) }
        }
    }
    override fun input(): InputStream = SmbFile(url, ctx).openInputStream()
    override fun output(): OutputStream = SmbFile(url, ctx).openOutputStream()
}

fun deleteRecursive(n: Node) {
    if (n.isDir) n.list().forEach { deleteRecursive(it) }
    n.delete()
}
