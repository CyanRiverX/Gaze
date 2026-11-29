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
 * 放到 Activity 的 `dispatchKeyEvent` 上就与焦点无关：只要阅读页还在组合里、
 * 并且用户开着「音量键翻页」，这个键就归阅读页，控制栏开着也照样翻。
 *
 * 刻意做成「注册 / 注销」而不是在主界面持有一个常驻开关：离开阅读页时
 * [uninstall] 会被调用，音量键立刻还给系统 —— 书架、设置页里按音量键仍应调音量。
 */
object VolumeKeyBridge {

    /** 下一页。 */
    const val NEXT = 1

    /** 上一页。 */
    const val PREVIOUS = -1

    @Volatile
    private var handler: ((Int) -> Unit)? = null

    /** 阅读页进入组合时挂上。同一时刻只允许一个处理者，后来者覆盖。 */
    fun install(block: (Int) -> Unit) {
        handler = block
    }

    /**
     * 阅读页离开组合时摘掉。
     *
     * 用引用相等而不是无条件置空：转场期间新旧两个阅读页会短暂共存，
     * 无条件置空会让先 dispose 的那个把后来者刚装上的处理者一起摘掉。
     */
    fun uninstall(block: (Int) -> Unit) {
        if (handler === block) handler = null
    }

    /**
     * 供 [android.app.Activity.dispatchKeyEvent] 调用。
     *
     * @return true 表示这个键已归阅读页，调用方应当吞掉它（返回 true），
     *         不要让它继续传给系统去调音量。
     */
    fun handle(event: KeyEvent): Boolean {
        val current = handler ?: return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> NEXT
            KeyEvent.KEYCODE_VOLUME_UP -> PREVIOUS
            else -> return false
        }
        // 只在下按时翻页：长按音量键会连发 ACTION_DOWN（repeatCount 递增），
        // 正好是「按住连续翻」的预期；ACTION_UP 不重复触发，但同样要吞掉，
        // 否则抬起时系统会补一次音量调节。
        if (event.action == KeyEvent.ACTION_DOWN) current(direction)
        return true
    }
}
