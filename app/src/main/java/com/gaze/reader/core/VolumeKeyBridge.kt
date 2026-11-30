package com.gaze.reader.core

import android.view.KeyEvent

/**
 * 音量键翻页的**事件桥**：阅读页挂上处理者，Activity 在分发按键时先问它。
 *
 * 为什么不让阅读页自己在 Compose 里接键：那样必须先有焦点。阅读页的根 Box 一旦
 * 失去焦点（控制栏浮现、菜单展开、滑块被拖动都会让里面的控件抢焦点），
 * `onPreviewKeyEvent` 就再也不被调用，音量键直接落到系统去调音量 —— 用户看到的是
 * 「点了一下屏幕，翻页键就失灵了」，而且不会自己恢复。
 *
 * 放到 Activity 的 `dispatchKeyEvent` 上就与焦点无关：只要阅读页还在组合里，
 * 并且用户开着「音量键翻页」，这个键就归阅读页。
 *
 * 刻意做成「注册 / 注销」而不是在主界面持有一个常驻开关：离开阅读页时
 * [uninstall] 会被调用，音量键立刻还给系统 —— 书架、设置页里按音量键仍应调音量。
 *
 * **要不要这个键由阅读页实时回答**（[install] 的 `accepts`）：用户没开音量键翻页
 * 时返回 false，事件继续往下走，阅读页里按音量键仍能调音量。早先的版本只要挂上
 * 处理者就无条件吞掉，结果开关关着时在阅读页完全调不了音量。
 */
object VolumeKeyBridge {

    /** 下一页。 */
    const val NEXT = 1

    /** 上一页。 */
    const val PREVIOUS = -1

    /** 阅读页给出的两件事：这个键现在归我吗、归我的话往哪边翻。 */
    private class Wiring(
        val accepts: () -> Boolean,
        val onPage: (Int) -> Unit,
    )

    @Volatile
    private var wiring: Wiring? = null

    /**
     * 阅读页进入组合时挂上。同一时刻只允许一个处理者，后来者覆盖。
     *
     * @param accepts 现在是否接管音量键（即「音量键翻页」开着且确实在阅读态）。
     * @param onPage 接管时该翻哪边，参数是 [NEXT] / [PREVIOUS]。
     */
    fun install(accepts: () -> Boolean, onPage: (Int) -> Unit) {
        wiring = Wiring(accepts, onPage)
    }

    /**
     * 阅读页离开组合时摘掉。
     *
     * 用引用相等而不是无条件置空：转场期间新旧两个阅读页会短暂共存，
     * 无条件置空会让先 dispose 的那个把后来者刚装上的处理者一起摘掉。
     */
    fun uninstall(accepts: () -> Boolean) {
        val current = wiring ?: return
        if (current.accepts === accepts) wiring = null
    }

    /**
     * 供 [android.app.Activity.dispatchKeyEvent] 调用。
     *
     * @return true 表示这个键已归阅读页，调用方应当吞掉它（返回 true），
     *         不要让它继续传给系统去调音量。
     */
    fun handle(event: KeyEvent): Boolean {
        val current = wiring ?: return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> NEXT
            KeyEvent.KEYCODE_VOLUME_UP -> PREVIOUS
            else -> return false
        }
        if (!current.accepts()) return false

        // ★ 只在**抬手**时翻页，按下时吞掉但不翻。
        //
        // 这一条是修「音量键会卡」的关键。以前按下就翻，而按住音量键会让系统连发
        // ACTION_DOWN（repeatCount 递增）—— 每一下都投递一次翻页请求。消费端是逐条
        // await 动画的（一次 220ms），按住一秒就能攒十几条，界面于是越翻越滞、
        // 最后像卡住一样不动。
        //
        // 改成抬手才翻之后，一次物理按键在系统侧无论产生多少个 DOWN，都只有
        // **唯一一个 UP**，所以一次按键必然只翻一页：连按 N 下翻 N 页、
        // 按住不放只翻一页。同类阅读器也是这么做的 —— 按住音量键本该是「调音量」
        // 的手势，在阅读页里没有理由把它变成连续翻页。
        return when (event.action) {
            KeyEvent.ACTION_UP -> {
                current.onPage(direction)
                true
            }
            // 按下必须吞掉：否则 DOWN 会被系统拿去启动音量调节，
            // 抬手时再补一次变化，阅读中途音量条就冒出来了。
            KeyEvent.ACTION_DOWN -> true
            else -> false
        }
    }
}
