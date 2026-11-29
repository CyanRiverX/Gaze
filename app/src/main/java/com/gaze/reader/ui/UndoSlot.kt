package com.gaze.reader.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 「刚才那步可以反悔」的撤销窗口。
 *
 * 应用里所有可撤销的破坏性操作（从书架移除、删除标签、标签内移除、取消收藏）
 * 共用这一个实现，只有一个理由：**窗口必须长得一样**。用户学会「5 秒内点撤销」
 * 之后，任何一页都该给他同样的 5 秒，而不是这里 5 秒、那里压根没有。
 *
 * 快照**只在窗口期内**保留 —— 过了就释放。不做无限期持有，否则就是把
 * 「移除记录、不动原文件」悄悄做成了软删除：库里的垃圾越攒越多，
 * 而用户以为东西已经没了。
 *
 * 用法固定三步：动作成功后 [arm]、用户点撤销走 [take]、其它提示要把撤销条
 * 顶掉时 [cancel]。
 */
class UndoSlot<T>(
    private val scope: CoroutineScope,
    private val windowMs: Long = UNDO_WINDOW_MS
) {
    private var job: Job? = null

    /** 当前可撤销的快照；null 表示窗口已关。 */
    var pending: T? = null
        private set

    /**
     * 开一个撤销窗口。
     *
     * @param value 撤销所需的全部快照。
     * @param onExpire 窗口到期时回调 —— 调用方据此把提示条与「撤销」按钮一起收掉。
     */
    fun arm(value: T, onExpire: () -> Unit) {
        job?.cancel()
        pending = value
        job = scope.launch {
            delay(windowMs)
            pending = null
            onExpire()
        }
    }

    /** 取走快照并关窗；没有可撤销的东西时返回 null。 */
    fun take(): T? {
        job?.cancel()
        job = null
        val value = pending
        pending = null
        return value
    }

    /** 关窗并丢弃快照（别的提示要占用底部通知条时用）。 */
    fun cancel() {
        job?.cancel()
        job = null
        pending = null
    }

    companion object {
        /** 撤销窗口时长。整个应用只此一处定义。 */
        const val UNDO_WINDOW_MS = 5_000L
    }
}
