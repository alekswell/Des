package com.example.nasexplorer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.io.File
import java.util.concurrent.Executors

/** Галерея телефона с выбором сразу многих фото и видео. */
class GalleryActivity : Activity() {
    companion object {
        var picked = listOf<String>() // список может быть большим, поэтому не через Intent
        var move = false
    }

    private class Media(val path: String, val video: Boolean)

    private var items = listOf<Media>()
    private val selected = linkedSetOf<String>()
    private val cache = LruCache<String, Bitmap>(120)
    private val io = Executors.newFixedThreadPool(3)
    private lateinit var count: TextView
    private val adapter = Grid()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true }
        count = TextView(this).apply { setPadding(24, 16, 24, 16); text = "Загрузка…" }
        root.addView(count)
        val grid = GridView(this)
        grid.numColumns = 3
        grid.horizontalSpacing = 6
        grid.verticalSpacing = 6
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, i, _ ->
            val p = items[i].path
            if (!selected.remove(p)) selected.add(p)
            update()
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        val buttons = LinearLayout(this)
        listOf("Копировать" to false, "Переместить" to true).forEach { (label, m) ->
            buttons.addView(Button(this).apply {
                text = label; isAllCaps = false
                setOnClickListener { done(m) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(buttons)
        setContentView(root)
        load()
    }

    override fun onDestroy() { io.shutdownNow(); super.onDestroy() }

    private fun load() = io.execute {
        val found = mutableListOf<Media>()
        val error = runCatching {
            @Suppress("DEPRECATION")
            val data = MediaStore.MediaColumns.DATA
            val type = MediaStore.Files.FileColumns.MEDIA_TYPE
            val image = MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
            val video = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
            contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf(data, type),
                "$type IN ($image, $video)", null,
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC")?.use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0) ?: continue
                    if (File(p).exists()) found += Media(p, c.getInt(1) == video)
                }
            }
        }.exceptionOrNull()
        runOnUiThread {
            items = found
            update()
            if (error != null) count.text = "Ошибка: ${error.message}"
            else if (found.isEmpty()) count.text = "Фото и видео не найдены. Проверьте доступ к файлам."
        }
    }

    private fun update() {
        count.text = "Выбрано: ${selected.size} из ${items.size}"
        adapter.notifyDataSetChanged()
    }

    private fun done(m: Boolean) {
        if (selected.isEmpty()) {
            Toast.makeText(this, "Сначала выберите фото или видео", Toast.LENGTH_SHORT).show()
            return
        }
        picked = selected.toList()
        move = m
        setResult(RESULT_OK)
        finish()
    }

    private fun thumb(m: Media): Bitmap? {
        val f = File(m.path)
        return if (Build.VERSION.SDK_INT >= 29) {
            if (m.video) ThumbnailUtils.createVideoThumbnail(f, Size(300, 300), null)
            else ThumbnailUtils.createImageThumbnail(f, Size(300, 300), null)
        } else {
            @Suppress("DEPRECATION")
            if (m.video) ThumbnailUtils.createVideoThumbnail(m.path, MediaStore.Images.Thumbnails.MINI_KIND)
            else {
                val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }
                android.graphics.BitmapFactory.decodeFile(m.path, o)
            }
        }
    }

    private inner class Grid : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(i: Int) = items[i]
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val m = items[i]
            val side = resources.displayMetrics.widthPixels / 3
            val image = ImageView(this@GalleryActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                tag = m.path
            }
            val cell = FrameLayout(this@GalleryActivity)
            cell.addView(image, FrameLayout.LayoutParams(-1, side))
            val mark = TextView(this@GalleryActivity).apply {
                text = (if (m.path in selected) "✔ " else "") + (if (m.video) "▶" else "")
                textSize = 20f
                setTextColor(Color.WHITE)
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
                setPadding(12, 6, 12, 6)
            }
            cell.addView(mark, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
            image.alpha = if (m.path in selected) 0.5f else 1f

            val ready = cache.get(m.path)
            if (ready != null) image.setImageBitmap(ready)
            else io.execute {
                val b = runCatching { thumb(m) }.getOrNull() ?: return@execute
                cache.put(m.path, b)
                runOnUiThread { if (image.tag == m.path) image.setImageBitmap(b) }
            }
            return cell
        }
    }
}
