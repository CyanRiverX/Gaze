package com.gaze.reader.archive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import com.gaze.reader.archive.mobi.MobiBook
import com.gaze.reader.archive.mobi.MobiPage
import com.gaze.reader.image.PageDecoder
import com.gaze.reader.image.PageSize
import java.io.IOException

/**
 * MOBI 的页面提供者。
 *
 * ## 两条路径
 *
 * MOBI 7 的正文是 HTML，里面可能有两种东西：
 *
 * - **图片型**（漫画）：每页一张 `<img recindex>`，靠 `<mbp:pagebreak>` 分页。
 *   这类**字节原样交给 [PageDecoder]** —— 与 CBZ / EPUB 图片章节走的是同一条
 *   解码、分块、缓存链路，连「放大时按区域解码」都是白送的。
 * - **文字型**（小说）：没有图片或图片很少，正文是真正的段落。
 *   这类交给 [TextFlowRenderer] 现排成位图。
 *
 * 判定在解析层做完（[MobiBook] 已经把页分成 `Image` / `Text` 两类），
 * 这里只负责按索引取页 —— **阅读器一行都不用改**。
 *
 * ## 为什么不整本解压
 *
 * 解析时只读 PDB 记录表与正文的那几条记录（一本漫画通常只有 3-5 条）,
 * 图片记录一个字节都不碰。翻到第 N 页时才去读那一条、交给解码器。
 * 几十 MB 的 MOBI 在书架上打开、算页数、生成封面都是毫秒级。
 */
class MobiPageProvider(context: Context, uri: Uri) : PageProvider {

    private val book = MobiBook.open(context, uri)

    override val formatLabel: String = "MOBI"

    override val pageCount: Int get() = book.pages.size

    /** 图片记录的字节缓存。与 EPUB 同口径 —— 同一页反复解码时不用重读文件。 */
    private val imageBytes = object : android.util.LruCache<Int, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: ByteArray): Int = value.size
    }

    private val text = TextFlowRenderer()

    init {
        if (book.pages.isEmpty()) throw IOException("这本 MOBI 里没有可显示的页面")
    }

    override fun sizeOf(index: Int): PageSize? = when (val page = book.pages.getOrNull(index)) {
        is MobiPage.Image -> imageData(page.record)?.let { PageDecoder.probe(it) }
        is MobiPage.Text -> TextFlowRenderer.PAGE_SIZE
        null -> null
    }

    override fun decode(index: Int, reqWidth: Int, reqHeight: Int, fullResolution: Boolean): Bitmap? {
        return when (val page = book.pages.getOrNull(index) ?: return null) {
            is MobiPage.Image -> {
                val data = imageData(page.record) ?: return null
                PageDecoder.decode(data, reqWidth, reqHeight, fullResolution)
            }
            is MobiPage.Text -> text.render(
                key = page.key.toString(),
                html = page.html,
                part = 0,
                target = TextFlowRenderer.targetFor(reqWidth)
            )
        }
    }

    override fun decodeRegion(index: Int, region: Rect, outWidth: Int, outHeight: Int): Bitmap? {
        if (region.isEmpty || outWidth <= 0 || outHeight <= 0) return null
        return when (val page = book.pages.getOrNull(index) ?: return null) {
            is MobiPage.Image -> {
                val data = imageData(page.record) ?: return null
                PageDecoder.decodeRegion(data, region, outWidth, outHeight)
            }
            is MobiPage.Text -> text.renderRegion(
                key = page.key.toString(),
                html = page.html,
                part = 0,
                region = region,
                target = PageSize(outWidth, outHeight)
            )
        }
    }

    /**
     * 封面：优先用第一页；第一页读不出来（少见）就把整本扫一遍找第一张能解的图。
     *
     * 不专门去读 EXTH 里的 coverOffset —— 漫画型 MOBI 的第 0 页封面就是封面，
     * 而小说型 MOBI 的 EXTH 封面经常指到一张极小的缩略图，反而不如正文第一张。
     */
    override fun coverBitmap(maxWidth: Int): Bitmap? {
        for (index in 0 until minOf(pageCount, 4)) {
            decode(index, maxWidth, maxWidth * 3 / 2, false)?.let { return it }
        }
        return null
    }

    override fun setTextColors(background: Int, foreground: Int) {
        text.setColors(background, foreground)
    }

    override fun close() {
        runCatching { book.close() }
        imageBytes.evictAll()
        text.clear()
    }

    private fun imageData(record: Int): ByteArray? {
        // 缓存本身是线程安全的（LruCache 内部有锁），命中就直接返回，
        // 不占用归档读的那把锁 —— 翻转回看过的页时完全不碰文件。
        imageBytes.get(record)?.let { return it }
        val data = book.recordBytes(record) ?: return null
        imageBytes.put(record, data)
        return data
    }
}
