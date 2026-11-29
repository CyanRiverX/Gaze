package com.gaze.reader.archive

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.text.Html
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.gaze.reader.image.PageSize
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 「把一段 HTML 排成固定页幅的文字页，再按需画出来」。
 *
 * EPUB 的文字章节与 MOBI 的小说型正文是同一件事：**手里只有 HTML，没有版式**。
 * 两边原本各写一遍排版 + 绘制，逻辑完全一样，于是抽到这里 ——
 * 换色要重排、放大要重画、按页高切分这三条规则从此只有一处实现，
 * 不会出现「EPUB 改对了 MOBI 还是旧行为」。
 *
 * 用法是三步：先 [partsOf] 问这一章能切几页，再记下页码区间，
 * 翻到某页时调 [render] / [renderRegion]。
 *
 * 线程安全：内部无共享可变状态。排版缓存只留最近几章 —— 一个 `StaticLayout`
 * 在长章节上能到几 MB，缓存开大了反而挤占位图的空间。
 */
internal class TextFlowRenderer(private val cacheSize: Int = 4) {

    private var foreground: Int = Color.BLACK
    private var background: Int = Color.WHITE

    /**
     * 排版缓存（按章）。用 `LinkedHashMap` 的 accessOrder 手搓一个小 LRU，
     * 不引 `LruCache` 是为了让这个类不依赖 Android 的 `sizeOf` 语义 ——
     * `StaticLayout` 没法便宜地量体积，按条数限制才实际。
     */
    private val layouts = object : LinkedHashMap<String, StaticLayout>(cacheSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StaticLayout>): Boolean =
            size > cacheSize
    }

    /** 换色。已排好的 layout 里 span 颜色是建的时候烘进去的，所以必须清缓存重排。 */
    fun setColors(background: Int, foreground: Int) {
        if (background == this.background && foreground == this.foreground) return
        this.background = background
        this.foreground = foreground
        layouts.clear()
    }

    /**
     * 这一章按固定页高能切成几页。
     *
     * 必须真排一次版才知道 —— 用字数估算在中文（等宽近似）上勉强能用，
     * 遇到中英混排、标点、插图就完全不准，而**估少了会把章节尾巴弄丢**，
     * 那比多等一会儿严重得多。排出来的 `StaticLayout` 会进 [cache]，
     * 真正翻到这章时不用再排一次。
     */
    fun partsOf(key: String, html: String): Int {
        val layout = layout(key, html) ?: return 0
        if (layout.height <= 0) return 0
        return max(1, ceil(layout.height.toDouble() / CONTENT_HEIGHT).toInt())
    }

    /** 整页绘制。[part] 是这一章里的第几页（从 0 开始）。 */
    fun render(key: String, html: String, part: Int, target: PageSize): Bitmap? =
        renderRegion(key, html, part, Rect(0, 0, PAGE_WIDTH, PAGE_HEIGHT), target)

    /**
     * 画某一页里的某一块。
     *
     * 关键在**不是把排好的位图缩放**，而是把矢量排版按目标比例重新绘制 ——
     * 所以放大看文字是清晰的，和图片链路的「区域解码」是同一个精神。
     */
    fun renderRegion(key: String, html: String, part: Int, region: Rect, target: PageSize): Bitmap? {
        val layout = layout(key, html) ?: return null
        return try {
            val bitmap = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(background)
            val canvas = Canvas(bitmap)
            val scale = target.width.toFloat() / region.width().toFloat()
            canvas.scale(scale, scale)
            // 页面坐标 -> 位图坐标：先抵消 region 原点，再摆到这一页的位置
            canvas.translate(
                (PADDING - region.left).toFloat(),
                (PADDING - part * CONTENT_HEIGHT - region.top).toFloat()
            )
            layout.draw(canvas)
            bitmap
        } catch (t: OutOfMemoryError) {
            null
        } catch (t: Throwable) {
            null
        }
    }

    private fun layout(key: String, html: String): StaticLayout? {
        layouts[key]?.let { return it }
        val spanned = runCatching {
            Html.fromHtml(stripNonContent(html), Html.FROM_HTML_MODE_COMPACT)
        }.getOrNull() ?: return null

        val paint = TextPaint().apply {
            isAntiAlias = true
            textSize = TEXT_SIZE
            color = foreground
        }
        val built = runCatching {
            StaticLayout.Builder
                .obtain(spanned, 0, spanned.length, paint, PAGE_WIDTH - 2 * PADDING)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, LINE_SPACING)
                .setIncludePad(false)
                .build()
        }.getOrNull() ?: return null

        layouts[key] = built
        return built
    }

    /** 清排版缓存（换色时内部会调，关闭 provider 时由调用方调）。 */
    fun clear() {
        layouts.clear()
    }

    /**
     * 去掉不该让 `Html.fromHtml` 看见的东西。
     *
     * `Html.fromHtml` 对未知标签只会忽略，但 `<script>` / `<style>` 里的内容
     * 会被当成正文吐出来 —— MOBI 的正文里这两样都不少见，必须先摘掉。
     */
    private fun stripNonContent(html: String): String {
        var out = html
        SCRIPT.replace(out, " ")?.let { out = it }
        STYLE.replace(out, " ")?.let { out = it }
        HEAD.replace(out, " ")?.let { out = it }
        return out
    }

    companion object {
        /** 文字页的排版宽度（px）。所有文字页的「原始尺寸」都按它算，比例才稳定。 */
        const val PAGE_WIDTH = 1000

        /** 页高 / 页宽。取 1:1.414（近似 A 系列的 √2），竖屏阅读时比例自然。 */
        const val PAGE_RATIO = 1.414f

        val PAGE_SIZE = PageSize(PAGE_WIDTH, (PAGE_WIDTH * PAGE_RATIO).toInt())
        const val PAGE_HEIGHT = (PAGE_WIDTH * PAGE_RATIO).toInt()

        /** 文字四周的留白（排版坐标下）。 */
        const val PADDING = 56

        /** 每页正文高度（去掉上下留白）。 */
        const val CONTENT_HEIGHT = PAGE_HEIGHT - 2 * PADDING

        const val TEXT_SIZE = 30f
        const val LINE_SPACING = 1.25f

        /** 给调用方算「按屏幕宽度渲染时该用多高」。 */
        fun targetFor(width: Int): PageSize =
            if (width > 0) PageSize(width, max(1, (width * PAGE_RATIO).roundToInt())) else PAGE_SIZE

        private val SCRIPT = Regex("<script[^>]*>.*?</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val STYLE = Regex("<style[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val HEAD = Regex("<head[^>]*>.*?</head>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    }
}
