package com.gaze.reader.archive.mobi

import android.content.Context
import android.net.Uri
import com.gaze.reader.archive.UriChannel
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.Locale

/**
 * MOBI（Mobipocket / PalmDOC）容器解析。
 *
 * ## 一个 MOBI 文件里有什么
 *
 * ```
 * PDB 头（78 字节）｜记录偏移表｜记录 0：PalmDOC 头 + MOBI 头 + 书名 + EXTH
 *                              记录 1..N：正文（PalmDOC 压缩的 HTML 片段）
 *                              记录 M..：图片（原样存放的 JPEG / PNG / GIF）
 * ```
 *
 * 所以「读第 N 页」要做的只有三步：定位记录、解压（图片不用）、交给解码器。
 * **不需要整本解压** —— 这正是本项目「读第 50 页就只解压第 50 页」那条原则
 * 在 MOBI 上的落地方式。
 *
 * ## 刻意不做的
 *
 * - **DRM**（`encryption != 0` 直接拒绝）：解密需要设备密钥，不是能"顺手"做的事
 * - **Huffman 压缩**（方式 17480）：AZW/KF8 时代才普及，MOBI 7 基本用不到
 * - **KF8 / AZW3 双头格式**：那是另一套排版模型，与 MOBI 7 只有文件头相似
 *
 * ## 关于 recindex
 *
 * MOBI 7 的正文是 HTML，图片用 `<img recindex="N">` 引用。`N` 是**从 1 开始**的
 * 图片序号，实际记录号 = [firstImageIndex] + N - 1。这里也做了兜底：万一某个文件的
 * 图片区起点偏了一条（现实中见过），会退一格再试一次。
 */
internal class MobiBook private constructor(
    /**
     * 必须整个 [UriChannel] 一起留住，不能只留 [SeekableByteChannel]。
     *
     * `UriChannel` 里握着 `ParcelFileDescriptor` 与 `FileInputStream`；
     * 只把 `channel` 传出去的话，那个 `UriChannel` 就成了没有引用的垃圾，
     * 被 GC 回收时 `FileInputStream.finalize` 会把底层 fd 关掉 ——
     * 之后 `channel.read()` 一律返回 -1，表现为「前面几页好好的，
     * 翻到某一页开始全部读不出内容」，而且重启一次又能读几页。
     */
    private val source: UriChannel,
    private val offsets: LongArray,
    /** 每条记录的结束位置（= 下一条的起点，最后一条是文件长度）。 */
    private val ends: LongArray,
    /** MOBI 里的书名，拿不到就空串。 */
    val title: String,
    /** 第一条图片记录的序号；0xFFFFFFFF 表示这本没有图片。 */
    val firstImageIndex: Int,
    /** 按阅读顺序排好的页面。 */
    val pages: List<MobiPage>,
    /** 确认是图片的那些记录号（按魔数判过，用来排除 FLIS/FCIS 之类的尾部记录）。 */
    private val imageRecords: Set<Int>
) : Closeable {

    private val channel: SeekableByteChannel get() = source.channel

    override fun close() {
        runCatching { source.close() }
    }

    /**
     * 读记录的互斥锁。
     *
     * [SeekableByteChannel] 只有**一个** position，读之前要先 seek。阅读器翻页时
     * 会并行预取相邻几页，两个线程同时 `position()` + `read()` 就会互相踩 ——
     * 谁先 seek 谁被覆盖，结果是把别人的图片字节当成自己的，解码直接失败
     * （表现为某些页"无法解码"，而且每次失败的位置还不一样）。
     *
     * 所以**归档读串行、解码并行**：锁只包住「读字节」这一小段，
     * 解码在锁外做。这与 ZIP / RAR 那几条链路是同一条规矩。
     */
    private val readLock = Any()

    /**
     * 取一条记录的原始字节。
     *
     * @param record 记录序号（0 是头，正文从 1 开始）
     */
    fun recordBytes(record: Int, limit: Long = MAX_RECORD_BYTES): ByteArray? {
        val start = offsets.getOrNull(record) ?: return null
        val end = ends.getOrNull(record) ?: return null
        val length = end - start
        if (length <= 0L || length > limit) return null
        return synchronized(readLock) { readAt(channel, start, length.toInt()) }
    }

    /** 这一条记录是不是图片（按文件头魔数判，不看扩展名 —— PDB 里本来也没有）。 */
    fun isImageRecord(record: Int): Boolean = record in imageRecords

    companion object {

        /**
         * 按 [uri] 打开并解析。
         *
         * 只读文件头与正文记录，图片一律不碰 —— 解析完的 [MobiBook] 里只有
         * 「第几页对应哪条记录」的索引，几十 MB 的漫画也只在毫秒级完成。
         */
        fun open(context: Context, uri: Uri): MobiBook =
            parse(UriChannel.openOrThrow(context, uri))

        internal fun parse(source: UriChannel): MobiBook {
            val channel = source.channel
            val fileSize = runCatching { channel.size() }.getOrDefault(0L)
            if (fileSize < PDB_HEADER_SIZE) throw IOException("MOBI 文件过短")

            // ---------------------------------------------------- PDB 头
            val head = readAt(channel, 0, PDB_HEADER_SIZE.toInt())
            if (head.size < PDB_HEADER_SIZE) throw IOException("MOBI 文件头不完整")

            val creator = String(head, 60, 8, Charsets.US_ASCII)
            if (creator != "BOOKMOBI" && creator != "TEXtREAd") {
                throw IOException("不是 MOBI 文件：类型标记为「${creator.trim()}」")
            }

            val recordCount = u16(head, 76)
            if (recordCount <= 0) throw IOException("MOBI 没有记录")

            // ---------------------------------------------------- 记录偏移表
            val tableBytes = readAt(channel, PDB_HEADER_SIZE, recordCount * 8)
            if (tableBytes.size < recordCount * 8) throw IOException("MOBI 记录表不完整")
            val offsets = LongArray(recordCount) { i -> u32(tableBytes, i * 8) }
            val ends = LongArray(recordCount) { i ->
                if (i + 1 < recordCount) offsets[i + 1] else fileSize
            }

            fun slice(record: Int): ByteArray {
                val start = offsets.getOrNull(record) ?: throw IOException("记录 $record 越界")
                val end = ends[record]
                val length = end - start
                if (length <= 0L) throw IOException("记录 $record 为空")
                if (length > MAX_RECORD_BYTES) throw IOException("记录 $record 过大")
                return readAt(channel, start, length.toInt())
            }

            // ---------------------------------------------------- 记录 0：头
            val rec0 = slice(0)
            if (rec0.size < PALMDOC_HEADER_SIZE) throw IOException("MOBI 头记录不完整")

            val compression = u16(rec0, 0)
            val textLength = u32(rec0, 4)
            val textRecords = u16(rec0, 8)
            val encryption = u16(rec0, 12)

            if (encryption != 0) throw IOException("这本 MOBI 带 DRM 保护，无法读取")
            if (compression != 1 && compression != 2) {
                throw IOException("不支持的 MOBI 压缩方式（$compression）：仅支持不压缩与 PalmDOC")
            }
            if (textRecords <= 0) throw IOException("MOBI 没有正文记录")

            // ---------------------------------------------------- MOBI 头
            val mobi = rec0.size >= MOBI_HEADER_AT + 4 &&
                String(rec0, MOBI_HEADER_AT, 4, Charsets.US_ASCII) == "MOBI"
            if (!mobi) throw IOException("缺少 MOBI 头（可能是纯 PalmDOC，暂不支持）")

            val encoding = u32(rec0, MOBI_HEADER_AT + 12)
            val charset = if (encoding == 65001L) Charsets.UTF_8 else Charsets.ISO_8859_1

            // fullName 的偏移是**相对记录 0 起点**的，不是文件绝对偏移。
            val nameOffset = u32(rec0, MOBI_HEADER_AT + 68).toInt()
            val nameLength = u32(rec0, MOBI_HEADER_AT + 72).toInt()
            val title = if (nameOffset > 0 && nameLength > 0 &&
                nameOffset + nameLength <= rec0.size
            ) {
                String(rec0, nameOffset, nameLength, charset).trim()
            } else {
                ""
            }

            val firstImageRaw = u32(rec0, MOBI_HEADER_AT + 92)
            val firstImageIndex =
                if (firstImageRaw <= 0L || firstImageRaw >= recordCount.toLong()) {
                    NO_IMAGES
                } else {
                    firstImageRaw.toInt()
                }

            // ---------------------------------------------------- 正文
            if (textLength > MAX_TEXT_BYTES) throw IOException("MOBI 正文过大")

            val html = StringBuilder(minOf(textLength.toInt(), 1 shl 20))
            for (i in 1..textRecords) {
                if (i >= recordCount) break
                val raw = slice(i)
                val part = if (compression == 1) raw else palmDocDecompress(raw)
                html.append(String(part, charset))
                if (html.length > MAX_TEXT_BYTES) break
            }

            // ---------------------------------------------------- 图片记录
            val images = LinkedHashSet<Int>()
            if (firstImageIndex != NO_IMAGES) {
                for (i in firstImageIndex until recordCount) {
                    val start = offsets[i]
                    val length = ends[i] - start
                    if (length < 8L || length > MAX_IMAGE_BYTES) continue
                    val magic = readAt(channel, start, 16)
                    if (isImageMagic(magic)) images += i
                }
            }

            // ---------------------------------------------------- 切页
            val pages = splitPages(html.toString(), firstImageIndex, images)

            // 打开 PDB 容器时要先把所有权收回来：
            // 解析成功则由本对象接管，失败由调用方关。
            return MobiBook(
                source = source,
                offsets = offsets,
                ends = ends,
                title = title,
                firstImageIndex = firstImageIndex,
                pages = pages,
                imageRecords = images
            )
        }

        /**
         * 把正文 HTML 切成页。
         *
         * MOBI 7 的分页符就是 `<mbp:pagebreak>` —— 漫画版 MOBI 每一页是
         * 「一张 `<img recindex>` + 一个分页符」，所以按它切完就正好一页一张图。
         *
         * 小说型 MOBI 没有这么多分页符，切出来是若干大段；这些段落再交给
         * 排版层按页高细分（见 `MobiPageProvider`）。
         */
        private fun splitPages(
            html: String,
            firstImageIndex: Int,
            images: Set<Int>
        ): List<MobiPage> {
            if (html.isBlank()) return emptyList()
            val out = ArrayList<MobiPage>()

            PAGEBREAK.split(html).forEachIndexed { chunkIndex, chunk ->
                val refs = IMG_RECINDEX.findAll(chunk).mapNotNull { m ->
                    m.groupValues[1].toIntOrNull()
                }.toList()

                if (refs.isNotEmpty()) {
                    refs.forEach { recindex ->
                        recordForRecindex(recindex, firstImageIndex, images)?.let { record ->
                            out += MobiPage.Image(record)
                        }
                    }
                    return@forEachIndexed
                }

                val plain = TAG.replace(chunk, " ").trim()
                if (plain.isNotEmpty()) {
                    out += MobiPage.Text(chunk, chunkIndex)
                }
            }
            return out
        }

        /**
         * `recindex` → 记录号。
         *
         * 规范上 `recindex` 从 1 开始，所以减一是标准写法。但现实中见过
         * 图片区起点整体偏一条的文件，所以这里在标准写法落空时退一格再试 ——
         * 判定依据是**那条记录真的是不是图片**，而不是相信某个固定偏移。
         */
        private fun recordForRecindex(recindex: Int, firstImageIndex: Int, images: Set<Int>): Int? {
            if (recindex <= 0 || images.isEmpty()) return null
            if (firstImageIndex == NO_IMAGES) return images.elementAtOrNull(recindex - 1)
            val standard = firstImageIndex + recindex - 1
            if (standard in images) return standard
            val shifted = firstImageIndex + recindex
            if (shifted in images) return shifted
            // 两者都不是：取图片区里第 recindex 张（有些文件 recindex 是图片内序号）
            return images.elementAtOrNull(recindex - 1)
        }

        /**
         * PalmDOC 的 LZ77 解压。
         *
         * 四种字节的语义（这是 PalmDOC 规范原文的全部内容）：
         * - `0x01..0x08`：后面跟着这么多个原样字节
         * - `0x00`, `0x09..0x7F`：就是它自己
         * - `0x80..0xBF`：两字节回溯 —— 11 位距离 + 3 位长度（+3）
         * - `0xC0..0xFF`：空格 + 一个异或 0x80 的字符（英文文本的压缩技巧）
         *
         * **回溯必须从正在增长的输出里读**：距离小于长度时（`distance < length`）
         * 源和目标是重叠的 —— 每写一个字节，它能被后续字节引用。若先把输出拷成
         * 一份快照再读，重叠部分就成了「还不存在的字节」，会被静默丢掉，
         * 解压结果只会变短、看不出一处报错。这里用可增长数组直接原地读写。
         */
        private fun palmDocDecompress(src: ByteArray): ByteArray {
            var out = ByteArray(maxOf(src.size * 4, 1024))
            var len = 0
            var i = 0
            val n = src.size

            fun ensure(extra: Int) {
                if (len + extra <= out.size) return
                var capacity = out.size
                while (capacity < len + extra) capacity = capacity shl 1
                out = out.copyOf(capacity)
            }

            while (i < n) {
                val c = src[i].toInt() and 0xFF
                i++
                when {
                    c in 1..8 -> {
                        val take = minOf(c, n - i)
                        ensure(take)
                        System.arraycopy(src, i, out, len, take)
                        len += take
                        i += c
                    }
                    c <= 0x7F -> {
                        ensure(1)
                        out[len++] = c.toByte()
                    }
                    c <= 0xBF -> {
                        if (i >= n) break
                        val c2 = src[i].toInt() and 0xFF
                        i++
                        val pair = (c shl 8) or c2
                        val distance = (pair shr 3) and 0x7FF
                        val length = (pair and 0x07) + 3
                        if (distance <= 0 || distance > len) continue
                        ensure(length)
                        var from = len - distance
                        repeat(length) {
                            out[len++] = out[from++]
                        }
                    }
                    else -> {
                        ensure(2)
                        out[len++] = 0x20
                        out[len++] = (c xor 0x80).toByte()
                    }
                }
            }
            return out.copyOf(len)
        }

        private fun isImageMagic(b: ByteArray): Boolean {
            if (b.size < 6) return false
            if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return true
            if (b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
                b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
            ) {
                return true
            }
            val gif = String(b, 0, 6, Charsets.US_ASCII).lowercase(Locale.ROOT)
            if (gif == "gif87a" || gif == "gif89a") return true
            if (b.size >= 12 && b[0] == 0x52.toByte() && b[1] == 0x49.toByte() &&
                b[8] == 0x57.toByte() && b[9] == 0x45.toByte()
            ) {
                return true
            }
            return false
        }

        // ------------------------------------------------------ 字节读取

        private fun readAt(channel: SeekableByteChannel, position: Long, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val buf = ByteBuffer.allocate(length)
            runCatching { channel.position(position) }.onFailure { return ByteArray(0) }
            var idle = 0
            while (buf.hasRemaining()) {
                val n = runCatching { channel.read(buf) }.getOrDefault(-1)
                if (n <= 0) {
                    // 读不动就多试几次：某些 provider 在跨块边界时会短暂返回 0
                    if (++idle > 4) break
                } else {
                    idle = 0
                }
            }
            buf.flip()
            val out = ByteArray(buf.remaining())
            buf.get(out)
            return out
        }

        private fun u16(b: ByteArray, at: Int): Int =
            ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

        private fun u32(b: ByteArray, at: Int): Long =
            ((b[at].toLong() and 0xFF) shl 24) or
                ((b[at + 1].toLong() and 0xFF) shl 16) or
                ((b[at + 2].toLong() and 0xFF) shl 8) or
                (b[at + 3].toLong() and 0xFF)

        /** PDB 头固定 78 字节（32 名字 + 属性 + 时间 + 类型 + 创建者 + 记录数）。 */
        private const val PDB_HEADER_SIZE = 78L

        /** PalmDOC 头固定 16 字节，MOBI 头紧接其后。 */
        private const val PALMDOC_HEADER_SIZE = 16

        /** MOBI 头在记录 0 内的起点。 */
        private const val MOBI_HEADER_AT = 16

        /** 单条记录的硬上限（防止损坏的偏移表让我们去读整个文件）。 */
        private const val MAX_RECORD_BYTES = 64L * 1024 * 1024

        /** [firstImageIndex] 的「没有图片」取值。 */
        private const val NO_IMAGES = 0xFFFFFFFF.toInt()

        private const val MAX_IMAGE_BYTES = 32L * 1024 * 1024

        private const val MAX_TEXT_BYTES = 128L * 1024 * 1024

        private val PAGEBREAK = Regex("<mbp:pagebreak[^>]*>", RegexOption.IGNORE_CASE)

        private val IMG_RECINDEX =
            Regex("<img[^>]*\\brecindex\\s*=\\s*[\"']?(\\d+)", RegexOption.IGNORE_CASE)

        private val TAG = Regex("<[^>]+>")
    }
}

/** 一页。要么是一整条图片记录，要么是一段正文。 */
internal sealed interface MobiPage {
    data class Image(val record: Int) : MobiPage

    data class Text(val html: String, val key: Int) : MobiPage
}
