package com.gaze.reader.scan

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.gaze.reader.archive.PageProviderFactory
import com.gaze.reader.core.ArchiveFormat
import com.gaze.reader.core.FileNameParser
import com.gaze.reader.core.fileExtension
import com.gaze.reader.data.db.ComicEntity
import com.gaze.reader.data.repository.ComicRepository
import com.gaze.reader.data.repository.FolderRepository
import com.gaze.reader.data.prefs.SettingsRepository
import com.gaze.reader.domain.MediaFingerprint
import com.gaze.reader.domain.UriDisplay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

enum class ScanPhase { DISCOVERING, IMPORTING, MARKING, DONE }

data class ScanProgress(
    val phase: ScanPhase,
    val processed: Int = 0,
    val total: Int = 0,
    val added: Int = 0,
    val updated: Int = 0,
    val removed: Int = 0,
    /** 本次扫描顺手合并掉的「重复记录」条数（失效记录并回在库记录）。 */
    val merged: Int = 0,
    val currentName: String = ""
)

/** 扫描过程中发现的候选文件。 */
private data class DiscoveredFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val modified: Long,
    /** 所属授权根的 tree uri —— 取消授权 / 回写根目录计数都靠它。
     *  来自外部「打开方式」的单个文件没有授权根，这里为 null。 */
    val folderUri: String?,
    /** 相对授权根的子目录路径（`/` 分隔，根目录直属为 null）—— 只服务书架分组。 */
    val relDir: String?
)

/**
 * 一次扫描内固定的文件名解析规则。
 *
 * 读一次 DataStore 然后全程复用 —— 逐条文件去读设置会让扫描多出几千次磁盘访问。
 */
private typealias ParseRules = FileNameParser.Rules

/**
 * 增量扫描器（文档第三章）。
 *
 * 核心是「不要每次启动都重新解析整个漫画库」：
 *
 * ```
 * 首次扫描：建立完整索引
 * 后续扫描：只检查发生变化的文件
 *   新增 -> 加入数据库
 *   修改 -> 更新索引
 *   删除 -> 标记失效
 *   未变化 -> 跳过
 * ```
 *
 * 判定依据是「路径 + 大小 + 修改时间」三元组 —— 三者都没变就直接跳过，
 * 连归档目录都不去读。这是大型漫画库能秒开的关键。
 *
 * 整个流程跑在 IO 线程上、支持取消、并且持续汇报进度，不阻塞 UI。
 */
class LibraryScanner(
    private val context: Context,
    private val comics: ComicRepository,
    private val folders: FolderRepository,
    private val settings: SettingsRepository
) {

    private val resolver get() = context.contentResolver

    /**
     * 只补 [ComicEntity.relDir]，不读归档、不算指纹、不动失效标记。
     *
     * 「按子文件夹分类」开关打开时需要它：1.7.3 及更早的库这一列全是 NULL，
     * 而正式扫描对未变化的文件是直接跳过的 —— 用户打开开关后如果又懒得手动
     * 重扫一遍，就永远看不到分类效果。这里只走目录树（毫秒级），把缺的补上。
     *
     * 返回补写的条数，供调用方决定要不要提示。
     */
    suspend fun backfillRelDirs(): Int = withContext(Dispatchers.IO) {
        val folderList = folders.getAuthorized()
        if (folderList.isEmpty()) return@withContext 0
        val discovered = ArrayList<DiscoveredFile>()
        for (folder in folderList) {
            currentCoroutineContext().ensureActive()
            discoverFolder(folder.uri, discovered)
        }
        var written = 0
        for (file in discovered) {
            currentCoroutineContext().ensureActive()
            val rel = file.relDir ?: continue
            val existing = comics.findByUri(file.uri.toString()) ?: continue
            if (existing.relDir == null) {
                backfillRelDir(existing.id, rel)
                written++
            }
        }
        written
    }

    /**
     * 「打开方式」递进来的单个文件：能当漫画读就入库并返回 id，否则返回 null。
     *
     * 与正式扫描的区别是**没有目录授权**：系统只为这一次调用给一份临时读权限，
     * 拿不到可持久化的授权。所以入库时把 `folderUri` 留空 —— 它在书架里归到
     * 「未归类」，而扫描的失效标记只处理已授权根目录下的记录，碰不到它。
     * 同一个文件再点一次会按 uri 命中已有记录并刷新，不会长出重复条目。
     *
     * **判据只有一条：能不能读出页数**。不看扩展名，也不要求先查到文件名 ——
     * `PageProviderFactory` 在扩展名认不出时会按魔数探测，所以 `.cbz`、`.zip`、
     * 改了名的、甚至没有扩展名的包都能进。这样一来「不是漫画」就只剩一个原因
     * （内容真的不是可读归档），不会再因为查不到文件名就误判。
     *
     * @return 可以直接交给阅读页的 comic id；读不出来时返回 null
     */
    suspend fun importExternal(uri: Uri): Long? = withContext(Dispatchers.IO) {
        // 名字优先用 provider 给的；它给 NULL 时退回 uri 末段
        // （实测 ExternalStorageProvider 对单个 document uri 就是返回 NULL）。
        val meta = queryDocument(uri)
        val name = meta?.first?.takeIf { it.isNotBlank() } ?: queryName(uri)

        // 判据只有一条：能不能读出页数。这一步同时验证了「有读权限 + 内容是可读归档」，
        // 名字不可信也没关系 —— ArchiveFormat.of 认不出时会退到魔数探测。
        if (readPageCount(uri, name) < 0) return@withContext null

        val current = settings.current()
        val rules = FileNameParser.Rules(
            bySeparator = current.parseAuthorBySeparator,
            separator = current.authorSeparator,
            byBracket = current.parseAuthorByBracket,
            bracket = current.authorBracket
        )
        val file = DiscoveredFile(
            uri = uri,
            name = name,
            size = meta?.second ?: 0L,
            modified = meta?.third ?: 0L,
            folderUri = null,
            relDir = null
        )

        // 同一个文档可能已经以另一种 uri 写法在库里了（扫描给的是 tree 化的 uri）。
        // 只按字符串查会把它们当成两个文件，于是「打开方式」再导入一次就多一条 ——
        // 标签留在旧的那条上，用户看到的就是详情页标签是空的。
        val existing = comics.findByUri(uri.toString()) ?: findBySameDocument(uri.toString())
        if (existing != null) {
            refresh(existing, file, rules)
        } else if (!insertNew(file, rules)) {
            return@withContext null
        }
        (comics.findByUri(uri.toString()) ?: findBySameDocument(uri.toString()))?.id
    }

    /** 按 documentId 在库里找同一条文件（忽略 tree/ 前缀这类写法差异）。 */
    private suspend fun findBySameDocument(uriString: String): ComicEntity? =
        comics.getAllPresent().firstOrNull { sameDocument(it.uri, uriString) }

    /**
     * 取文件名，尽量拿到真的，拿不到再用 uri 末段解出来的名字。
     *
     * 「打开方式」递进来的是**任意 provider** 的 uri，不是我们自己扫过的目录树。
     * 实测 `ExternalStorageProvider` 对单个 document uri 查 `display_name`
     * **返回 NULL**（不是空串、也不抛异常），所以不能把「名字为空」当成失败 ——
     * 拿 uri 末段 `primary:Documents/xxx.pdf` 解出来的名字一样能用。
     */
    private fun queryName(uri: Uri): String {
        val fromProvider = queryDocumentColumns(uri, arrayOf(OpenableColumns.DISPLAY_NAME))
            ?.first
            ?.takeIf { it.isNotBlank() }
        val name = fromProvider ?: UriDisplay.displayName(uri.toString())
        return name.ifBlank { "未命名" }
    }

    /**
     * 读「大小 / 修改时间」。
     *
     * 名字单独走 [queryName]（它有自己的兜底），这里只补元数据；
     * 查不到就返回 null，由调用方按 0 处理 —— **不能因为元数据缺失就否决整个导入**。
     */
    private fun queryDocument(uri: Uri): Triple<String, Long, Long>? {
        val rows = arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        queryDocumentColumns(uri, rows)?.let { return it }
        return queryDocumentColumns(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
    }

    /**
     * 按给定列查一行。
     *
     * **名字为空不算失败**：有的 provider 就是不给 `display_name`（实测见 [queryName]），
     * 在这里把空名字判成 null，会让整条导入链路误判成「这不是漫画」。
     */
    private fun queryDocumentColumns(uri: Uri, columns: Array<String>): Triple<String, Long, Long>? =
        try {
            resolver.query(uri, columns, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val name = c.getString(0).orEmpty()
                val size = if (c.columnCount > 1 && !c.isNull(1)) c.getLong(1) else 0L
                val modified = if (c.columnCount > 2 && !c.isNull(2)) c.getLong(2) else 0L
                Triple(name, size, modified)
            }
        } catch (t: Throwable) {
            null
        }

    fun scanAll(): Flow<ScanProgress> = flow {
        // 只扫真正拿到过权限的文件夹。待重新授权的那些在本机读不出任何东西，
        // 喂进来只会得到「扫到 0 本」，然后把它们名下的记录全标成失效。
        val folderList = folders.getAuthorized()
        if (folderList.isEmpty()) {
            emit(ScanProgress(phase = ScanPhase.DONE))
            return@flow
        }

        val current = settings.current()
        val rules = FileNameParser.Rules(
            bySeparator = current.parseAuthorBySeparator,
            separator = current.authorSeparator,
            byBracket = current.parseAuthorByBracket,
            bracket = current.authorBracket
        )

        // ---------------------------------------------------- 阶段一：发现
        emit(ScanProgress(phase = ScanPhase.DISCOVERING))
        val discovered = ArrayList<DiscoveredFile>()
        for (folder in folderList) {
            currentCoroutineContext().ensureActive()
            discoverFolder(folder.uri, discovered)
        }
        val total = discovered.size

        // ---------------------------------------------------- 阶段二：比对入库
        var added = 0
        var updated = 0
        val presentUris = HashSet<String>(total * 2)
        val countByFolder = HashMap<String, Int>()

        for ((index, file) in discovered.withIndex()) {
            currentCoroutineContext().ensureActive()
            presentUris += file.uri.toString()
            // 没有根目录的（外部「打开方式」导入）不进这份计数
            file.folderUri?.let { countByFolder[it] = (countByFolder[it] ?: 0) + 1 }

            val result = processFile(file, rules)
            when (result) {
                FileResult.ADDED -> added++
                FileResult.UPDATED -> updated++
                FileResult.SKIPPED -> Unit
            }

            emit(
                ScanProgress(
                    phase = ScanPhase.IMPORTING,
                    processed = index + 1,
                    total = total,
                    added = added,
                    updated = updated,
                    currentName = file.name
                )
            )
        }

        // ---------------------------------------------------- 阶段二点五：合并重复
        //
        // 有两种重复，都得并：
        // ①「先恢复备份、后授权扫描」在旧版本下会给同一个文件留下一条失效记录
        //   （备份恢复出来的）和一条扫描新建的在库记录；
        // ②「打开方式」导入过一次、之后又授权扫描，同一份文件留下两条都在库的记录
        //   （两种 uri 写法撞不上 findByUri，1.7.6 及以前的 tryRelink 也不认）。
        // 第 ② 种正是「同一个文件在书架里显示成好几本、有的详情页有标签有的没有」
        // 的成因，用户真机上撞到过。
        val merged = mergeMissingTwins() + mergePresentTwins()

        // ---------------------------------------------------- 阶段三：标记失效
        emit(
            ScanProgress(
                phase = ScanPhase.MARKING,
                processed = total,
                total = total,
                added = added,
                updated = updated,
                merged = merged
            )
        )
        val authorized = folderList.mapTo(HashSet()) { it.uri }
        var removed = 0
        for (comic in comics.getAllPresent()) {
            currentCoroutineContext().ensureActive()
            // 只处理「属于某个仍然授权的文件夹、但这次没扫到」的条目。
            // 用户主动取消授权的目录由 removeFolder 单独负责，不走这里。
            val folder = comic.folderUri ?: continue
            if (folder !in authorized) continue
            if (comic.uri in presentUris) continue
            comics.setMissing(comic.id, true)
            removed++
        }

        for (folder in folderList) {
            folders.updateScanResult(folder.uri, countByFolder[folder.uri] ?: 0)
        }

        emit(
            ScanProgress(
                phase = ScanPhase.DONE,
                processed = total,
                total = total,
                added = added,
                updated = updated,
                removed = removed,
                merged = merged
            )
        )
    }.flowOn(Dispatchers.IO)

    // ------------------------------------------------------------ 单个文件

    private enum class FileResult { ADDED, UPDATED, SKIPPED }

    private suspend fun processFile(file: DiscoveredFile, rules: ParseRules): FileResult {
        val uriString = file.uri.toString()
        val existing = comics.findByUri(uriString)

        if (existing != null) {
            val changed = existing.size != file.size || existing.modifiedTime != file.modified
            return when {
                changed -> {
                    refresh(existing, file, rules)
                    FileResult.UPDATED
                }
                existing.missing -> {
                    // 文件回来了：撤销失效标记，顺手补算内容特征
                    comics.setMissing(existing.id, false)
                    ensureContentFeatures(existing, file)
                    if (existing.relDir == null && file.relDir != null) backfillRelDir(existing.id, file.relDir)
                    FileResult.UPDATED
                }
                else -> {
                    // 未变化 —— 但如果还缺内容特征，补一次（老数据升级路径）
                    if (existing.sampleHash == null) ensureContentFeatures(existing, file)
                    // 同理补 relDir：1.7.3 及更早的记录这一列是 NULL，
                    // 而「未变化就跳过」会让它永远是 NULL —— 那样
                    // 「按子文件夹分类」开关怎么开都不会生效。
                    if (existing.relDir == null && file.relDir != null) backfillRelDir(existing.id, file.relDir)
                    FileResult.SKIPPED
                }
            }
        }

        // 库里没有这个 uri：可能是「改了名 / 换了目录」的同一份文件
        val relinked = tryRelink(file, rules)
        if (relinked) return FileResult.UPDATED

        return if (insertNew(file, rules)) FileResult.ADDED else FileResult.SKIPPED
    }

    /**
     * 改名 / 换目录 / 接回占位记录。
     *
     * 顺序：内容特征（sampleHash）-> 老数据的「大小 + 页数」退化匹配。
     * 命中后必须确认候选记录**确实缺一个文件**，否则会误伤
     * 「同一个文件用户确实存了两份」的正常情况 —— 两种「缺文件」：
     *
     * - 记录已经标成 `missing = true`（恢复备份留下的占位记录就是这种），
     *   它本来就是等着被接回来的，直接认；
     * - 记录还没标记失效，那要确认它原来指向的 uri 已经打不开（见 [isStale]）。
     */
    private suspend fun tryRelink(file: DiscoveredFile, rules: ParseRules): Boolean {
        val hash = MediaFingerprint.sampleHash(resolver, file.uri, file.size) ?: return false
        val realPages = readPageCount(file.uri, file.name)
        val candidate = comics.findSampleHashCandidate(hash)
            ?: comics.findLegacyCandidate(file.size, realPages.coerceAtLeast(0))
            ?: return false

        if (!candidate.missing && !isStale(candidate.uri)) {
            // 候选记录还能打开，一般是「同一个文件用户确实存了两份」，不能动它。
            //
            // 但有一个例外必须放行：**同一个文档、两种 uri 写法**。
            // 「打开方式」导入时拿到的是 OpenDocument 给的裸露 document uri
            // （`…/document/primary%3ADocuments%2Fx.cbz`），正式扫描拿到的是
            // tree 化的 uri（`…/tree/primary%3ADocuments/document/primary%3ADocuments%2Fx.cbz`）。
            // 两者字符串不等，`findByUri` 认不出是同一条，于是扫描会再建一条记录 ——
            // 标签留在旧的、书架显示两条、从新的那条进详情标签是空的。
            // 判断依据只能是 documentId（同一个 provider 下它是文件的唯一标识）。
            if (!sameDocument(candidate.uri, file.uri.toString())) return false
        }

        val parsed = FileNameParser.parse(file.name, rules)
        val format = ArchiveFormat.of(file.name)
        // 页数按真实文件重算：老备份里页数可能是 0，不补的话进度条会一直算错
        val pages = if (realPages > 0) realPages else candidate.pageCount

        // 一次写全 uri / 格式 / 页数。
        //
        // **绝不能在这之后拿 relocate 之前的快照去 upsert** —— 那个快照里的 uri
        // 还是 `gaze://missing/…`、missing 还是 true，写回去等于把刚接好的记录
        // 又打回「找不到文件」，而且每次扫描都重演一遍，永远接不回来。
        comics.relocate(
            id = candidate.id,
            uri = file.uri.toString(),
            folderUri = file.folderUri,
            relDir = file.relDir,
            size = file.size,
            modifiedTime = file.modified,
            fileName = file.name,
            format = format.label,
            pageCount = pages
        )
        // 用户改名往往就是为了改作者名，所以标题 / 作者要一起刷新
        applyParsedNames(candidate.id, parsed, rules)
        comics.setFingerprint(
            candidate.id,
            MediaFingerprint.fingerprint(file.name, file.size, pages, hash),
            hash
        )
        return true
    }

    /**
     * 候选记录原来指向的 uri 是否已经打不开。
     *
     * 三个分支都算「打不开」：
     *
     * - **非 content 协议**（恢复备份留下的 `gaze://missing/…` 占位符）——
     *   这里必须显式判掉。`ContentResolver.query` 对认不出的 scheme 是**返回 null
     *   而不是抛异常**，旧实现只把异常当失效，于是占位记录永远被当成「文件还在」，
     *   扫描时既不接它、又新建一条重复记录，标签就留在了那条永远不显示的空壳上；
     * - 查询返回 null 或空游标（文件已删 / 授权已失效）；
     * - 查询抛异常（失效 uri 走的正是这个分支，不能 getOrDefault(false)）。
     */
    private fun isStale(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return true
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return true
        return try {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() } != true
        } catch (t: Throwable) {
            true
        }
    }

    /**
     * 合并「同一个文件的失效记录与在库记录」。
     *
     * 「先恢复备份、后授权扫描」这个顺序下，旧版扫描器认不出占位记录
     * （原因见 [isStale]），会给同一个文件再建一条新记录 —— 阅读进度、收藏和
     * 标签全留在那条 `missing = 1` 的空壳上，用户看到的就是「标签没恢复」。
     * 这里把空壳上的历史数据并进在库记录，再删掉空壳。
     *
     * 代价是「失效记录条数」次查询：库正常时 `getMissing()` 返回空列表，直接返回。
     */
    private suspend fun mergeMissingTwins(): Int {
        val missing = comics.getMissing()
        if (missing.isEmpty()) return 0
        val present = comics.getAllPresent()
        if (present.isEmpty()) return 0

        val byHash = HashMap<String, MutableList<ComicEntity>>()
        val byNameSize = HashMap<String, MutableList<ComicEntity>>()
        present.forEach { comic ->
            comic.sampleHash?.let { byHash.getOrPut(it) { mutableListOf() }.add(comic) }
            byNameSize.getOrPut("${comic.fileName}|${comic.size}") { mutableListOf() }.add(comic)
        }

        var merged = 0
        for (shell in missing) {
            currentCoroutineContext().ensureActive()
            // 唯一命中才合并：两条在库记录都指向同一份内容时，并到哪条都不对，
            // 那种情况该让用户自己去「媒体匹配」里指。
            val target = shell.sampleHash?.let { byHash[it] }?.singleOrNull()
                ?: byNameSize["${shell.fileName}|${shell.size}"]?.singleOrNull()
                ?: continue
            comics.absorbMissing(target.id, shell.id)
            merged++
        }
        return merged
    }

    /**
     * 两个 uri 是否指向同一个文档。
     *
     * 同一个 provider 下 `documentId` 才是文件的唯一标识；`tree/…` 前缀、
     * 编码差异都只是「怎么问到它」的区别。实测同一条记录会有两种写法：
     * 「打开方式」给的是裸露 document uri，扫描给的是 tree 化的 document uri。
     * 不同 provider（本地 vs 网盘）的 documentId 可能撞车，所以 authority 也要比。
     */
    private fun sameDocument(a: String, b: String): Boolean {
        val ua = runCatching { Uri.parse(a) }.getOrNull() ?: return false
        val ub = runCatching { Uri.parse(b) }.getOrNull() ?: return false
        if (ua.scheme != ContentResolver.SCHEME_CONTENT) return false
        if (ub.scheme != ContentResolver.SCHEME_CONTENT) return false
        if (ua.authority != ub.authority) return false
        val idA = runCatching { DocumentsContract.getDocumentId(ua) }.getOrNull() ?: return false
        val idB = runCatching { DocumentsContract.getDocumentId(ub) }.getOrNull() ?: return false
        return idA == idB
    }

    /**
     * 合并「同一个文件的多条在库记录」。
     *
     * 这是一条**修数据**的阶段，不是新功能：1.7.6 及以前，同一个文件被
     * 「打开方式」导入过一次之后，再授权扫描会再建一条 —— 两条都 `missing = 0`，
     * 书架里显示成两本，标签只挂在其中一条上。用户看到的就是「有的详情页有标签、
     * 有的没有」。前面 [tryRelink] 的 `sameDocument` 修的是**以后不再产生**，
     * 这里把**已经产生的**并回去。
     *
     * 保留哪一条：挂着标签最多的一条（历史数据都在它身上），其次更早入库的
     * （`addedTime` 更小），再次 id 更小的。其余并进去再删掉。
     */
    private suspend fun mergePresentTwins(): Int {
        val present = comics.getAllPresent()
        if (present.size < 2) return 0

        // 按 sampleHash 分组；没有 sampleHash 的老记录（1.7.3 之前）退到「名字 + 大小」，
        // 这个组合在同一份文件被导入两次时也是稳定的。
        val groups = LinkedHashMap<String, MutableList<ComicEntity>>()
        for (comic in present) {
            val key = comic.sampleHash?.let { "h:$it" }
                ?: "n:${comic.fileName}|${comic.size}"
            groups.getOrPut(key) { mutableListOf() }.add(comic)
        }

        var merged = 0
        for ((_, twins) in groups) {
            if (twins.size < 2) continue

            val relationCounts = twins.associate { it.id to comics.relationCountOf(it.id) }
            val keep = twins.sortedWith(
                compareByDescending<ComicEntity> { relationCounts[it.id] ?: 0 }
                    .thenBy { it.addedTime }
                    .thenBy { it.id }
            ).first()

            for (drop in twins) {
                if (drop.id == keep.id) continue
                currentCoroutineContext().ensureActive()
                comics.absorbTwin(keep.id, drop.id)
                merged++
            }
        }
        return merged
    }

    private suspend fun insertNew(file: DiscoveredFile, rules: ParseRules): Boolean {
        val pageCount = readPageCount(file.uri, file.name)
        if (pageCount < 0) return false

        val parsed = FileNameParser.parse(file.name, rules)
        val format = ArchiveFormat.of(file.name)
        val hash = MediaFingerprint.sampleHash(resolver, file.uri, file.size)

        comics.upsert(
            ComicEntity(
                uri = file.uri.toString(),
                fileName = file.name,
                title = parsed.title,
                author = parsed.author,
                format = format.label,
                size = file.size,
                modifiedTime = file.modified,
                pageCount = pageCount,
                addedTime = System.currentTimeMillis(),
                fingerprint = MediaFingerprint.fingerprint(file.name, file.size, pageCount, hash),
                sampleHash = hash,
                missing = false,
                folderUri = file.folderUri,
                relDir = file.relDir
            )
        )
        return true
    }

    private suspend fun refresh(existing: ComicEntity, file: DiscoveredFile, rules: ParseRules) {
        val pageCount = readPageCount(file.uri, file.name)
        val parsed = FileNameParser.parse(file.name, rules)
        val hash = MediaFingerprint.sampleHash(resolver, file.uri, file.size)

        comics.upsert(
            existing.copy(
                fileName = file.name,
                format = ArchiveFormat.of(file.name).label,
                size = file.size,
                modifiedTime = file.modified,
                pageCount = if (pageCount >= 0) pageCount else existing.pageCount,
                missing = false,
                folderUri = file.folderUri,
                relDir = file.relDir,
                fingerprint = MediaFingerprint.fingerprint(file.name, file.size, existing.pageCount, hash),
                sampleHash = hash
            )
        )
        // 用户手动改过的标题 / 作者不许被覆盖
        applyParsedNames(existing.id, parsed, rules)
    }

    /**
     * 回写解析结果。
     *
     * 关掉作者解析时**只写标题**：不推断作者 ≠ 把已有作者删掉。
     * 两条 SQL 里都已经带了 `manual* = 0` 的保护。
     */
    private suspend fun applyParsedNames(id: Long, parsed: FileNameParser.Parsed, rules: ParseRules) {
        if (rules.parseAuthor) {
            comics.refreshParsedNames(id, parsed.title, parsed.author)
        } else {
            comics.refreshParsedTitle(id, parsed.title)
        }
    }

    /** 给老数据补算内容特征（不改其它字段）。 */
    private suspend fun ensureContentFeatures(existing: ComicEntity, file: DiscoveredFile) {
        val hash = MediaFingerprint.sampleHash(resolver, file.uri, file.size) ?: return
        comics.setFingerprint(
            existing.id,
            MediaFingerprint.fingerprint(file.name, file.size, existing.pageCount, hash),
            hash
        )
    }

    /** 给老数据补写子目录相对路径（只补 NULL，不动已算好的）。 */
    private suspend fun backfillRelDir(id: Long, relDir: String) {
        comics.backfillRelDir(id, relDir)
    }

    /**
     * 读目录拿页数 —— **不解压任何一页**。
     * 这是「大型库扫描要快」的关键：读中央目录是毫秒级的，解压图片才是重活。
     *
     * 走 [PageProviderFactory] 而不是 `ArchiveFactory`：PDF 的页数来自
     * `PdfRenderer.pageCount`、EPUB 的要按 spine 数一遍，都不是「读中央目录」。
     *
     * 扩展名认不出时 [ArchiveFormat.of] 返回 `UNKNOWN`，而工厂对 `UNKNOWN`
     * 本来就会按文件头魔数探测 —— 所以外部「打开方式」递进来的、名字不可信的
     * 文件也能被认出来，不必在这里做特殊处理。
     */
    private fun readPageCount(uri: Uri, name: String): Int = try {
        PageProviderFactory.open(context, uri, ArchiveFormat.of(name)).use { it.pageCount }
    } catch (t: Throwable) {
        -1
    }

    // ------------------------------------------------------------ 目录遍历

    private fun discoverFolder(folderUriString: String, out: MutableList<DiscoveredFile>) {
        val treeUri = runCatching { Uri.parse(folderUriString) }.getOrNull() ?: return
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return
        walk(treeUri, rootId, folderUriString, out, 0, null)
    }

    /**
     * 递归遍历。
     *
     * [folderUri] 全程保持**授权根**不变（取消授权、根目录计数都靠它），
     * [relDir] 则逐层累积当前所在的子目录 —— 这两个不能合成一个，
     * 合成之后「取消授权根目录」就标不到深层记录了。
     */
    private fun walk(
        treeUri: Uri,
        documentId: String,
        folderUri: String,
        out: MutableList<DiscoveredFile>,
        depth: Int,
        relDir: String?
    ) {
        if (depth > MAX_DEPTH) return
        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        } catch (t: Throwable) {
            return
        }
        val cursor = try {
            resolver.query(childrenUri, PROJECTION, null, null, null)
        } catch (t: Throwable) {
            // 目录读不了（权限失效 / provider 异常）就跳过，不影响其它目录
            null
        } ?: return

        cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (idIdx < 0 || nameIdx < 0) return

            while (c.moveToNext()) {
                val id = c.getString(idIdx) ?: continue
                val name = c.getString(nameIdx) ?: continue
                if (name.startsWith(".")) continue
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    // 子目录：把这一层的目录名接到相对路径上
                    val childRel = if (relDir.isNullOrEmpty()) name else "$relDir/$name"
                    walk(treeUri, id, folderUri, out, depth + 1, childRel)
                    continue
                }
                if (!isArchiveName(name)) continue

                out += DiscoveredFile(
                    uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                    name = name,
                    size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L,
                    modified = if (modifiedIdx >= 0) c.getLong(modifiedIdx) else 0L,
                    folderUri = folderUri,
                    relDir = relDir
                )
            }
        }
    }

    private fun isArchiveName(name: String): Boolean =
        fileExtension(name) in ArchiveFormat.ALL_EXT

    private companion object {
        const val MAX_DEPTH = 24

        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }
}
