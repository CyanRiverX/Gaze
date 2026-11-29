package com.gaze.reader.data.repository

import com.gaze.reader.core.LibraryFilter
import com.gaze.reader.core.LibraryView
import com.gaze.reader.core.NaturalOrder
import com.gaze.reader.core.SortOrder
import com.gaze.reader.data.db.ComicDao
import com.gaze.reader.data.db.ComicEntity
import com.gaze.reader.data.db.ComicTagEntity
import com.gaze.reader.data.db.LibraryStats
import com.gaze.reader.data.db.ShelfCoverDao
import com.gaze.reader.data.db.ShelfCoverEntity
import com.gaze.reader.data.db.ShelfGroup
import com.gaze.reader.data.db.StatsDao
import com.gaze.reader.data.db.TagDao
import com.gaze.reader.domain.UriDisplay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * 漫画仓库。
 *
 * 书架的数据流（筛选 + 搜索 + 排序 + 分组）刻意**放在这里一次算完**，
 * 而不是散在 ViewModel 与各个屏幕里 —— 文档第十三章要求多种排序、
 * 第十二章要求搜索标题 / 作者 / 标签 / 文件名，这两件事都依赖同一份
 * 「漫画 + 标签关系」的快照，拆开做只会出现「列表和搜索结果顺序不一致」。
 */
class ComicRepository(
    private val comicDao: ComicDao,
    private val tagDao: TagDao,
    private val statsDao: StatsDao,
    private val shelfCoverDao: ShelfCoverDao
) {

    fun observeAll(): Flow<List<ComicEntity>> = comicDao.observeAll()
    fun observeById(id: Long): Flow<ComicEntity?> = comicDao.observeById(id)
    fun observeStats(): Flow<LibraryStats> = comicDao.observeStats()
    fun observeMissing(): Flow<List<ComicEntity>> = comicDao.observeMissing()
    fun observeTagsOfComic(comicId: Long) = tagDao.observeTagsOfComic(comicId)

    suspend fun getById(id: Long): ComicEntity? = comicDao.getById(id)
    suspend fun getByIds(ids: Collection<Long>): List<ComicEntity> =
        if (ids.isEmpty()) emptyList() else comicDao.getByIds(ids.toList())
    suspend fun getAll(): List<ComicEntity> = comicDao.getAll()
    suspend fun getAllPresent(): List<ComicEntity> = comicDao.getAllPresent()
    suspend fun getMissing(): List<ComicEntity> = comicDao.getMissing()
    suspend fun countPresent(): Int = comicDao.countPresent()

    /**
     * 书架主数据流（全部 / 收藏两种平铺视图）。
     *
     * 排序全部在内存里做，因为「名称 A-Z」按文档要求是**自然数字排序**
     * （`1.jpg / 2.jpg / 10.jpg`），SQLite 的 `ORDER BY` 做不到这件事。
     * 几千本的排序开销在毫秒级，换来的是三处顺序永远一致。
     */
    fun observeLibrary(
        filter: LibraryFilter,
        sort: SortOrder,
        query: String
    ): Flow<List<ComicEntity>> = combine(
        comicDao.observeAll(),
        tagDao.observeAll(),
        tagDao.observeAllRelations()
    ) { comics, tags, relations ->
        val nameById = tags.associate { it.id to it.name }
        val tagsByComic = relations.groupBy(
            keySelector = { it.comicId },
            valueTransform = { nameById[it.tagId].orEmpty() }
        )
        val terms = splitTerms(query)

        comics.asSequence()
            .filter { matchesFilter(it, filter) }
            .filter { matchesQuery(it, tagsByComic[it.id].orEmpty(), terms) }
            .sortedWith(comparatorFor(sort))
            .toList()
    }

    /**
     * 书架文件夹流（文件夹视图 / 标签视图）。
     *
     * 与 [observeLibrary] 的区别是**先分组再排序**：同一个目录 / 同一个标签
     * 下的漫画收进一个格子，格子里再按当前排序规则排。
     *
     * 一本漫画可以同时挂多个标签，所以在标签视图里会出现在多个格子中 ——
     * 这是对的，用户从「日常」和「短篇」两个入口都应该找得到它。
     */
    fun observeShelfGroups(
        view: LibraryView,
        sort: SortOrder,
        query: String,
        groupBySubfolder: Boolean = false
    ): Flow<List<ShelfGroup>> = combine(
        comicDao.observeAll(),
        tagDao.observeAll(),
        tagDao.observeAllRelations(),
        shelfCoverDao.observeAll()
    ) { comics, tags, relations, covers ->
        val coverOverride = covers.associate { it.key to it.comicId }
        val nameById = tags.associate { it.id to it.name }
        val tagsByComic = relations.groupBy(
            keySelector = { it.comicId },
            valueTransform = { nameById[it.tagId].orEmpty() }
        )
        val terms = splitTerms(query)

        val visible = comics.asSequence()
            .filter { matchesQuery(it, tagsByComic[it.id].orEmpty(), terms) }
            .toList()

        // key -> (组标题, 组内漫画)
        val buckets = LinkedHashMap<String, Pair<String, MutableList<ComicEntity>>>()

        when (view) {
            LibraryView.FOLDER -> visible.forEach { comic ->
                val uri = comic.folderUri
                val rel = comic.relDir?.takeIf { it.isNotBlank() }
                // 开关关 / 记录没有子目录 → 键与标题都和 1.7.3 完全一致，
                // 所以升级后不打开开关的话，书架不会有任何变化。
                if (groupBySubfolder && !uri.isNullOrBlank() && rel != null) {
                    val key = FOLDER_PREFIX + uri + REL_SEPARATOR + rel
                    // 组标题用相对路径，层级用「 / 」隔开 —— 深层目录才分得清哪一组
                    val title = rel.split('/').joinToString(" / ")
                    buckets.getOrPut(key) { title to mutableListOf() }.second.add(comic)
                } else {
                    val key = if (uri.isNullOrBlank()) UNCLASSIFIED_KEY else FOLDER_PREFIX + uri
                    val title = if (uri.isNullOrBlank()) "未归类" else folderDisplayName(uri)
                    buckets.getOrPut(key) { title to mutableListOf() }.second.add(comic)
                }
            }

            LibraryView.TAG -> {
                val tagIdsByComic = relations.groupBy({ it.comicId }, { it.tagId })
                visible.forEach { comic ->
                    tagIdsByComic[comic.id].orEmpty().forEach { tagId ->
                        val name = nameById[tagId] ?: return@forEach
                        val key = TAG_PREFIX + tagId
                        buckets.getOrPut(key) { name to mutableListOf() }.second.add(comic)
                    }
                }
            }

            // 作者：一个作者一个书架文件夹。作者为空（没解析出来）的归到「未知作者」，
            // 不然它们会散落成一个个无主的小格子，反而更难找。
            LibraryView.AUTHOR -> visible.forEach { comic ->
                val author = comic.author?.trim()?.takeIf { it.isNotEmpty() }
                val key = if (author == null) AUTHOR_UNKNOWN_KEY else AUTHOR_PREFIX + author
                val title = author ?: "未知作者"
                buckets.getOrPut(key) { title to mutableListOf() }.second.add(comic)
            }

            else -> return@combine emptyList()
        }

        buckets.map { (key, bucket) ->
            val sorted = bucket.second.sortedWith(comparatorFor(sort))
            val override = coverOverride[key]
            // 封面：优先用户指定的那一本；否则取组内最近添加的一本
            val cover = override?.let { id -> sorted.firstOrNull { it.id == id } }
                ?: sorted.maxByOrNull { it.addedTime }
                ?: sorted.first()
            ShelfGroup(
                key = key,
                title = bucket.first,
                subtitle = "${sorted.size} 本",
                coverPath = cover.coverPath,
                coverTitle = cover.title,
                comics = sorted
            )
        }.sortedWith(compareBy({ it.title }, { it.key }))
    }

    /** 按标签筛选（标签页点进去看该标签下的漫画）。 */
    fun observeByTag(tagId: Long, sort: SortOrder): Flow<List<ComicEntity>> =
        combine(comicDao.observeAll(), tagDao.comicIdsOfTagFlow(tagId)) { comics, ids ->
            val set = ids.toHashSet()
            comics.filter { it.id in set }.sortedWith(comparatorFor(sort))
        }

    /** 阅读历史：按最近阅读时间倒序。 */
    fun observeHistory(): Flow<List<ComicEntity>> =
        comicDao.observeAll().map { comics ->
            comics.filter { it.lastReadTime > 0L }.sortedByDescending { it.lastReadTime }
        }

    // ------------------------------------------------------------ 书架文件夹封面

    fun observeShelfCovers(): Flow<Map<String, Long>> =
        shelfCoverDao.observeAll().map { list -> list.associate { it.key to it.comicId } }

    /** 全量自定义封面记录 —— 导出备份时用。 */
    suspend fun getShelfCovers(): List<ShelfCoverEntity> = shelfCoverDao.getAll()

    suspend fun setShelfCover(key: String, comicId: Long) =
        shelfCoverDao.put(ShelfCoverEntity(key, comicId))

    suspend fun clearShelfCover(key: String) = shelfCoverDao.remove(key)

    // ------------------------------------------------------------ 写操作

    suspend fun updateProgress(
        id: Long,
        page: Int,
        progress: Float,
        readMode: String?,
        readDirection: String?,
        fitMode: String?,
        zoom: Float?
    ) = comicDao.updateProgress(
        id = id,
        page = page,
        progress = progress.coerceIn(0f, 1f),
        time = System.currentTimeMillis(),
        readMode = readMode,
        readDirection = readDirection,
        fitMode = fitMode,
        zoom = zoom
    )

    suspend fun updateReadingPosition(id: Long, page: Int, progress: Float) =
        comicDao.updateReadingPosition(id, page, progress.coerceIn(0f, 1f), System.currentTimeMillis())

    suspend fun setFavorite(ids: Collection<Long>, favorite: Boolean) {
        if (ids.isEmpty()) return
        comicDao.setFavorite(ids.toList(), favorite)
    }

    suspend fun toggleFavorite(id: Long) {
        val comic = comicDao.getById(id) ?: return
        comicDao.setFavorite(listOf(id), !comic.favorite)
    }

    suspend fun setTitle(id: Long, title: String) = comicDao.setTitleManually(id, title)
    suspend fun setAuthor(id: Long, author: String?) = comicDao.setAuthorManually(id, author)
    suspend fun setCoverPath(id: Long, path: String?) = comicDao.setCoverPath(id, path)

    /** 扩展元数据：系列 / 卷号 / 备注。 */
    suspend fun setMetadata(id: Long, series: String?, volume: Int?, note: String?) =
        comicDao.setMetadata(
            id = id,
            series = series?.trim()?.takeIf { it.isNotEmpty() },
            volume = volume,
            note = note?.trim()?.takeIf { it.isNotEmpty() }
        )

    suspend fun setReadMode(id: Long, mode: String) = comicDao.setReadMode(id, mode)
    suspend fun setFitMode(id: Long, fit: String) = comicDao.setFitMode(id, fit)

    /** 恢复为「跟随全局默认」。 */
    suspend fun clearReadingPrefs(id: Long) = comicDao.clearReadingPrefs(id)
    suspend fun setMissing(id: Long, missing: Boolean) = comicDao.setMissing(id, missing)

    /** 删除漫画，同时清掉它的标签关系与阅读会话（标签本身不受影响）。 */
    suspend fun delete(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val list = ids.toList()
        tagDao.detachAllFromComics(list)
        // 会话记录挂在 comicId 上，不跟着删就成了永远查不到主的孤儿行
        statsDao.deleteByComics(list)
        comicDao.deleteByIds(list)
    }

    suspend fun relocate(
        id: Long,
        uri: String,
        folderUri: String?,
        relDir: String?,
        size: Long,
        modifiedTime: Long,
        fileName: String,
        format: String,
        pageCount: Int
    ) = comicDao.relocate(id, uri, folderUri, relDir, size, modifiedTime, fileName, format, pageCount)

    /**
     * 把一条「文件找不到」的占位记录并进在库记录，然后删掉占位记录。
     *
     * 修复的是「先恢复备份、后授权扫描」留下的重复：历史数据（标签、进度、
     * 收藏、阅读会话、自定义封面）全在占位那条上，而在库那条是扫描新建的，
     * 除了文件位置什么都没有。所以除了位置信息，其余一律以占位记录为准。
     *
     * 幂等：占位记录已经被合并过时，[comicDao.getById] 会直接返回 null。
     */
    suspend fun absorbMissing(presentId: Long, shellId: Long) {
        val shell = comicDao.getById(shellId) ?: return
        if (!shell.missing) return
        absorbTwin(presentId, shellId)
    }

    /**
     * 把 [dropId] 并进 [keepId]，然后删掉 [dropId]。
     *
     * 字段与 [dropId] 取并集：收藏取或、进度取读得更晚的一次、阅读偏好与扩展
     * 元数据以 keep 的非空值优先、「手动改过」的事实取或、`addedTime` 取更早的。
     *
     * 有两处不能盲从 keep：
     * - `folderUri` / `relDir` 取**有值的那条**。它们只是分组信息，与「文件在哪」
     *   无关；「打开方式」导入的记录这两列是 null，盲从 keep 会把一条本来归在
     *   文件夹里的漫画挤到「未归类」去。
     * - `uri` 取**扫描产出的那条**（判据：drop 在库且有授权根）。keep 可能是
     *   「打开方式」给的裸 document uri，而扫描认的是 tree 化的写法；留着裸 uri
     *   的话，下一次扫描既 `findByUri` 命不中、又不在 `presentUris` 里，
     *   会被当成「文件没了」标成失效。代价是这一条要等 [comicDao.deleteById]
     *   之后才能写 —— uri 有唯一索引，先写会撞上还没删掉的 drop。
     *
     * 两个调用方：占位记录合并（[absorbMissing]）、同文件两条在库记录的合并
     * （[com.gaze.reader.scan.LibraryScanner] 的 `mergePresentTwins`）。
     */
    suspend fun absorbTwin(keepId: Long, dropId: Long) {
        val keep = comicDao.getById(keepId) ?: return
        val drop = comicDao.getById(dropId) ?: return
        if (keep.id == drop.id) return

        // 扫描产出的记录才带着授权根，也只有它的 uri 写法能被下次扫描认出来
        val dropIsScanned = !drop.missing && drop.folderUri != null
        val adoptUri = if (!keep.missing && keep.folderUri == null && dropIsScanned) drop.uri else null

        // 进度取「读得更晚的那一次」—— 两条记录都可能被用户翻过几页
        val dropIsNewer = drop.lastReadTime >= keep.lastReadTime
        val merged = keep.copy(
            // 并进来之后这条一定是「文件在」的
            missing = false,
            favorite = keep.favorite || drop.favorite,
            progress = if (dropIsNewer) drop.progress else keep.progress,
            currentPage = if (dropIsNewer) drop.currentPage else keep.currentPage,
            lastReadTime = maxOf(keep.lastReadTime, drop.lastReadTime),
            // 分组信息与阅读位置无关，谁有值用谁的
            folderUri = keep.folderUri ?: drop.folderUri,
            relDir = keep.relDir ?: drop.relDir,
            // 阅读偏好 / 扩展元数据：keep 为空就用 drop 的
            readMode = keep.readMode ?: drop.readMode,
            readDirection = keep.readDirection ?: drop.readDirection,
            fitMode = keep.fitMode ?: drop.fitMode,
            zoom = keep.zoom ?: drop.zoom,
            series = keep.series ?: drop.series,
            volume = keep.volume ?: drop.volume,
            note = keep.note ?: drop.note,
            rating = keep.rating ?: drop.rating,
            // 「用户手动改过」这个事实要合并，不能因为换了条记录就丢掉
            manualTitle = keep.manualTitle || drop.manualTitle,
            manualAuthor = keep.manualAuthor || drop.manualAuthor,
            addedTime = minOf(keep.addedTime, drop.addedTime)
        )

        // 标签关系搬过去。attachAll 是 INSERT OR IGNORE，重复的自动跳过 ——
        // keep 本来就挂着同一个标签时也不会冲突。
        val relations = tagDao.relationsOf(listOf(drop.id))
        if (relations.isNotEmpty()) {
            tagDao.attachAll(relations.map { ComicTagEntity(keepId, it.tagId, it.createdAt) })
        }
        tagDao.detachAllFromComics(listOf(drop.id))

        // 阅读会话与「拿这本当文件夹封面」的指定都得跟着走，
        // 否则「合并重复」会顺手把用户的阅读统计和封面设置删掉
        statsDao.reassignComic(drop.id, keepId)
        shelfCoverDao.reassignComic(drop.id, keepId)

        comicDao.deleteById(drop.id)

        // 留着裸 document uri 的写法，下次扫描就认不出这条了 —— 借扫描那条的写法
        comicDao.upsert(if (adoptUri != null) merged.copy(uri = adoptUri) else merged)
    }

    suspend fun setFingerprint(id: Long, fingerprint: String, sampleHash: String) =
        comicDao.setFingerprint(id, fingerprint, sampleHash)

    suspend fun setSampleHash(id: Long, hash: String) = comicDao.setSampleHash(id, hash)

    suspend fun refreshParsedNames(id: Long, title: String, author: String?) =
        comicDao.refreshParsedNames(id, title, author)

    /** 只回写标题（用户关闭作者解析时用）。 */
    suspend fun refreshParsedTitle(id: Long, title: String) = comicDao.refreshParsedTitle(id, title)

    suspend fun findByUri(uri: String): ComicEntity? = comicDao.findByUri(uri)

    /**
     * 这本漫画挂着几个标签。
     *
     * 只服务「合并同一文件的重复记录」：两条记录里**标签多的那条**才是历史数据
     * 真正待着的地方，合并时要留它。
     */
    suspend fun relationCountOf(comicId: Long): Int = tagDao.relationsOf(listOf(comicId)).size
    suspend fun findByFingerprint(fingerprint: String): ComicEntity? =
        comicDao.findByFingerprint(fingerprint).singleOrNull()

    /** 按内容特征挑一条最该被接回来的记录（失效记录优先）。 */
    suspend fun findSampleHashCandidate(hash: String): ComicEntity? =
        comicDao.findSampleHashCandidate(hash)

    /** 老数据没有 sampleHash 时的退化匹配（大小 + 页数，失效记录优先）。 */
    suspend fun findLegacyCandidate(size: Long, pageCount: Int): ComicEntity? =
        comicDao.findLegacyCandidate(size, pageCount)

    suspend fun upsert(comic: ComicEntity): Long = comicDao.upsert(comic)
    suspend fun upsertAll(comics: List<ComicEntity>): List<Long> = comicDao.upsertAll(comics)

    /** 补写子目录相对路径（老库升级用，只补 NULL 不覆盖）。 */
    suspend fun backfillRelDir(id: Long, relDir: String) = comicDao.backfillRelDir(id, relDir)

    /**
     * 清空整个库（覆盖恢复用）。
     *
     * **`comic_tags` 必须一起清** —— 它没有外键，删 comics / tags 都不会带走它。
     * 旧实现漏了这一步，覆盖恢复后库里会留一批指向已删 id 的孤儿关系。
     */
    suspend fun clearAll() {
        tagDao.clearRelations()
        tagDao.clearAll()
        statsDao.clearAll()
        shelfCoverDao.clearAll()
        comicDao.clearAll()
    }

    suspend fun setMissingByUriPrefix(prefix: String, missing: Boolean) =
        comicDao.setMissingByUriPrefix(prefix, missing)

    // ------------------------------------------------------------ 内部

    /** 从 tree uri 里取一个像样的文件夹名（`primary:Comics` -> `Comics`）。 */
    private fun folderDisplayName(uri: String): String =
        UriDisplay.displayName(uri).substringAfterLast(':').ifBlank { "文件夹" }

    private fun splitTerms(query: String): List<String> =
        query.trim().lowercase().split(' ', '\t', '\n').filter { it.isNotEmpty() }

    private fun matchesFilter(comic: ComicEntity, filter: LibraryFilter): Boolean = when (filter) {
        LibraryFilter.ALL -> true
        LibraryFilter.RECENT -> comic.lastReadTime > 0L
        LibraryFilter.ADDED -> true
        LibraryFilter.UNREAD -> comic.progress <= 0f
        LibraryFilter.READING -> comic.progress > 0f && comic.progress < 0.999f
        LibraryFilter.FINISHED -> comic.progress >= 0.999f
        LibraryFilter.FAVORITE -> comic.favorite
    }

    /**
     * 模糊搜索：标题 / 作者 / 标签 / 文件名。
     *
     * 空格分词后要求**每个词都命中**（AND 语义）—— 用户输入「作者 短篇」
     * 时期待的是同时满足，而不是命中任意一个就全糊上来。
     */
    private fun matchesQuery(
        comic: ComicEntity,
        tagNames: List<String>,
        terms: List<String>
    ): Boolean {
        if (terms.isEmpty()) return true
        val haystack = buildString {
            append(comic.title.lowercase()).append('\n')
            append(comic.fileName.lowercase()).append('\n')
            comic.author?.lowercase()?.let { append(it).append('\n') }
            tagNames.forEach { append(it.lowercase()).append('\n') }
        }
        return terms.all { haystack.contains(it) }
    }

    private fun comparatorFor(sort: SortOrder): Comparator<ComicEntity> = when (sort) {
        SortOrder.NAME_ASC -> Comparator { a, b -> NaturalOrder.compare(a.title, b.title) }
        SortOrder.NAME_DESC -> Comparator { a, b -> NaturalOrder.compare(b.title, a.title) }
        SortOrder.LAST_READ -> Comparator { a, b -> b.lastReadTime.compareTo(a.lastReadTime) }
        SortOrder.ADDED_DESC -> Comparator { a, b -> b.addedTime.compareTo(a.addedTime) }
        SortOrder.MODIFIED_DESC -> Comparator { a, b -> b.modifiedTime.compareTo(a.modifiedTime) }
        SortOrder.SIZE_DESC -> Comparator { a, b -> b.size.compareTo(a.size) }
        SortOrder.PAGES_DESC -> Comparator { a, b -> b.pageCount.compareTo(a.pageCount) }
        SortOrder.PROGRESS_DESC -> Comparator { a, b -> b.progress.compareTo(a.progress) }
    }

    companion object {
        const val FOLDER_PREFIX = "FOLDER:"
        const val TAG_PREFIX = "TAG:"
        const val AUTHOR_PREFIX = "AUTHOR:"
        const val UNCLASSIFIED_KEY = "FOLDER:__unclassified__"

        /**
         * 没有作者的那些漫画。
         *
         * 单独立一个键而不是按作者名分格：文件名解析经常读不出作者，
         * 不拦一下的话「作者」视图里会冒出几十个一模一样的小格子。
         */
        const val AUTHOR_UNKNOWN_KEY = "AUTHOR:__unknown__"

        /**
         * 分组键里「根 uri」与「相对子目录」的分隔符。
         *
         * 用 `#` 而不是 `/`：uri 里本来就满是 `/`，用它当分隔符会让
         * 「从键里拆回 uri」变成一件需要猜的事。`#` 在 SAF uri 里不出现。
         */
        const val REL_SEPARATOR = "#"

        fun groupKeyOf(comic: ComicEntity, groupBySubfolder: Boolean = false): String {
            val uri = comic.folderUri
            if (uri.isNullOrBlank()) return UNCLASSIFIED_KEY
            val rel = comic.relDir?.takeIf { it.isNotBlank() }
            return if (groupBySubfolder && rel != null) {
                FOLDER_PREFIX + uri + REL_SEPARATOR + rel
            } else {
                FOLDER_PREFIX + uri
            }
        }
    }
}
