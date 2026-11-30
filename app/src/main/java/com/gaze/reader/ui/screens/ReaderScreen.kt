package com.gaze.reader.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.WindowManager
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.gaze.reader.core.FitMode
import com.gaze.reader.core.ReadMode
import com.gaze.reader.core.ReaderBackground
import com.gaze.reader.core.RenderMode
import com.gaze.reader.core.ScreenOrientation
import com.gaze.reader.core.VolumeKeyBridge
import com.gaze.reader.image.PageDecoder
import com.gaze.reader.image.PageSize
import com.gaze.reader.ui.components.GazeIcons
import com.gaze.reader.ui.components.SectionLabel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 阅读页向 ViewModel 取图的三个入口。
 *
 * 打包成一组而不是散着传，是因为它们**必须来自同一个会话** ——
 * 归档只打开一次，区域解码依赖同一份已打开的流。
 */
class PageLoader(
    /** 整页解码（按显示尺寸）。 */
    val loadFit: suspend (page: Int, reqWidth: Int, reqHeight: Int) -> Bitmap?,
    /** 只读文件头拿原始尺寸。 */
    val loadSize: suspend (page: Int) -> PageSize?,
    /** 区域解码（放大 / 条漫 / 超高分辨率图）。 */
    val loadRegion: suspend (page: Int, region: Rect, outWidth: Int, outHeight: Int) -> Bitmap?
)

/**
 * 阅读页的取色。
 *
 * **控件背景跟随阅读器背景** —— 阅读器背景是用户选的，控件栏没理由写死成黑色。
 * 墨色按背景明暗切换，白底阅读时不会出现「浅灰字压白底」。
 */
data class ReaderColors(
    val background: Color,
    /** 控件栏底色：阅读器背景加一点透明度，底下的画面会隐隐透出来。 */
    val bar: Color,
    val ink: Color,
    val faint: Color,
    val line: Color
)

private fun readerColorsFor(argb: Int): ReaderColors {
    val bg = Color(argb)
    return if (bg.luminance() < 0.5f) {
        ReaderColors(
            background = bg,
            bar = bg.copy(alpha = 0.94f),
            ink = Color(0xFFEDEAE3),
            faint = Color(0xFFA8A49C),
            line = Color(0xFF3E3E3E)
        )
    } else {
        ReaderColors(
            background = bg,
            bar = bg.copy(alpha = 0.94f),
            ink = Color(0xFF1A1A1A),
            faint = Color(0xFF6E6A63),
            line = Color(0xFFD2CEC7)
        )
    }
}

private val LocalReaderColors = staticCompositionLocalOf {
    readerColorsFor(ReaderBackground.BLACK.argb)
}

private val readerColors: ReaderColors
    @Composable get() = LocalReaderColors.current

/**
 * 单页加载的三态。
 *
 * v1.0.0 把「还在加载」和「解码失败」共用同一个 `null`，于是每张图在解出来的
 * 前一瞬都会先显示「第 N 页无法解码」，再变成图片 —— 用户看到的就是
 * 「一边加载一边报错」。三态拆开之后，加载中只说加载中，失败才说失败。
 */
private sealed interface PageState {
    data object Loading : PageState
    data class Ready(val bitmap: Bitmap) : PageState
    data object Failed : PageState
}

/** 一页在当前视口下的几何关系。 */
private data class PageGeometry(
    val image: PageSize,
    /** 缩放系数：原图像素 -> 屏幕像素（用户未缩放时）。 */
    val baseScale: Float
)

/**
 * 单击落在画面的哪一条。
 *
 * 分三份而不是两份：中间那条留给「切换控件栏」——
 * 全屏阅读时想调设置，总不能去点某个角落。
 *
 * 名字用 PREV/NEXT 而不是 LEFT/RIGHT：横向模式下是左右三分之一，
 * 纵向连续模式下是上下三分之一，同一套语义两种方向都说得通。
 */
private enum class TapZone { PREV, CENTER, NEXT }

/**
 * 点击翻页的动画曲线。
 *
 * 时长刻意压短：翻页是高频动作，动画一长就从「顺畅」变成「拖沓」。
 * 但也不能没有 —— 瞬移看着生硬，眼睛接不上前后两页的关系。
 * 220ms + FastOutSlowIn（起手快、收尾稳）是滑动翻页的常用区间。
 */
private val TapPageAnimation: AnimationSpec<Float> = tween(
    durationMillis = 220,
    easing = FastOutSlowInEasing
)

private const val MAX_ZOOM = 6f

/** 区域外扩比例：平移一点点不用重新解码。 */
private const val REGION_MARGIN = 0.18f

/** 区域解码的防抖：捏合过程中不要每一帧都去解一次。 */
private const val REGION_DEBOUNCE_MS = 90L

/** 区域量化网格（原图像素）。落在同一格里的平移复用同一张位图。 */
private const val REGION_QUANTUM = 32

/**
 * 阅读界面。
 *
 * **不再自动沉浸**：进入阅读页时控制栏与系统栏都在，用户点一下画面才进入
 * 沉浸阅读（控制栏与系统栏一起隐去），再点一下回来。没有 3.5 秒自动隐藏 ——
 * 「自动」正是用户要拿掉的东西。
 */
@Composable
fun ReaderScreen(
    state: ReaderUiState,
    onBack: () -> Unit,
    onPageChanged: (Int) -> Unit,
    onSetMode: (ReadMode) -> Unit,
    onSetFitMode: (FitMode) -> Unit,
    onSetRenderMode: (RenderMode) -> Unit,
    onSetScreenOrientation: (ScreenOrientation) -> Unit,
    onSetBrightnessFollowSystem: (Boolean) -> Unit,
    onSetBrightness: (Float) -> Unit,
    onSetKeepScreenOn: (Boolean) -> Unit,
    onSetShowPageNumber: (Boolean) -> Unit,
    onSetVolumeKeyPaging: (Boolean) -> Unit,
    onSetTapToPage: (Boolean) -> Unit,
    onSetReaderBackground: (ReaderBackground) -> Unit,
    onFollowDefault: () -> Unit,
    onOpenDetail: () -> Unit,
    onToggleControls: () -> Unit,
    loader: PageLoader
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val colors = readerColorsFor(state.background.argb)

    // 音量键翻页走**事件**而不是直接改 state。
    //
    // 只改 state 的话，各 pager 只能靠 LaunchedEffect 做「瞬移同步」
    // （scrollToItem / scrollToPage）—— 纵向连续模式里整项被换掉、重新组合，
    // 屏幕上就是一闪。点击翻页走的是 animate* 所以不闪。这里把「往哪边翻一步」
    // 当成一次请求发出去，由各 pager 自己用与点击翻页同一条动画路径执行，
    // 「单一数据源仍是 pager」这条也不变：动画过程中 pager 自己回写 currentPage。
    //
    // 用不限容量的 Channel 而不是 SharedFlow：一条事件就是一次按键，
    // 一次都不能丢（容量为 1 的 SharedFlow 在连按时会 tryEmit 失败）。
    val pageJump = remember { Channel<Int>(Channel.UNLIMITED) }

    // 进入阅读页之前系统栏图标的明暗。阅读页会把它改成「跟阅读器背景走」，
    // 退出时必须原样还回去 —— MainActivity 那个 LaunchedEffect 只在
    // 应用主题变化时才重跑，不管导航，不主动还原就会把设置页的状态带坏。
    val originalBarAppearance = remember(activity) {
        activity?.window?.let {
            val c = WindowInsetsControllerCompat(it, it.decorView)
            c.isAppearanceLightStatusBars to c.isAppearanceLightNavigationBars
        }
    }

    // 系统栏图标跟着**阅读器背景**走，而不是应用主题。
    //
    // 应用主题是浅色时 MainActivity 会把图标设成深色 —— 用户挑黑色阅读器
    // 阅读时，深色图标压在纯黑上等于没有，时间、电量、信号全都看不见。
    LaunchedEffect(colors.background) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        val lightIcons = colors.background.luminance() > 0.5f
        controller.isAppearanceLightStatusBars = lightIcons
        controller.isAppearanceLightNavigationBars = lightIcons
    }

    // 系统栏跟着控制栏走：控制栏在 = 系统栏在（非沉浸），控制栏隐 = 全屏沉浸。
    //
    // 刻意不把 keepScreenOn 放进这个 effect 的 key —— 那样用户一改「屏幕常亮」，
    // effect 会先 dispose（排下一次延迟 show）再重建，220ms 后系统栏就冒出来了。
    DisposableEffect(Unit) {
        val window = activity?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, it.decorView) }
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            // 图标明暗**立刻**还原，系统栏本身延迟显示 —— 这两件事必须分开。
            //
            // 只影响图标颜色的那部分不引起任何布局变化，可以马上做；而延迟做
            // 会让状态栏在新页面的浅色背景上顶着一组浅色图标，泛成一片白 ——
            // 用户看到的「正常 → 泛白 → 正常」就是这 180ms。
            originalBarAppearance?.let { (lightStatus, lightNav) ->
                controller?.let {
                    it.isAppearanceLightStatusBars = lightStatus
                    it.isAppearanceLightNavigationBars = lightNav
                }
            }

            // 系统栏本身要等转场走完再显示。立刻 show() 会与导航返回的动画
            // 撞在一起：用户看到的是「满屏漫画瞬间被状态栏挤下去」的硬跳变。
            window?.decorView?.postDelayed({
                runCatching { controller?.show(WindowInsetsCompat.Type.systemBars()) }
            }, TRANSITION_DELAY_MS)

            // 亮度与方向都是**阅读页专属**的临时状态，退出时必须还原 ——
            // 它们作用在同一个 Activity 上，不还原会污染书架与设置页。
            window?.let { w ->
                val attrs = w.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                w.attributes = attrs
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // 控制栏显隐 -> 系统栏显隐
    LaunchedEffect(state.showControls) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (state.showControls) {
            runCatching { controller.show(WindowInsetsCompat.Type.systemBars()) }
        } else {
            runCatching { controller.hide(WindowInsetsCompat.Type.systemBars()) }
        }
    }

    // 屏幕常亮：跟着设置走，与系统栏的显隐无关。
    DisposableEffect(state.keepScreenOn) {
        val window = activity?.window
        if (state.keepScreenOn) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (state.keepScreenOn) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // 屏幕方向：阅读页可以独立于系统设定
    LaunchedEffect(state.screenOrientation) {
        activity?.requestedOrientation = when (state.screenOrientation) {
            ScreenOrientation.SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ScreenOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ScreenOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    // 亮度：跟随系统时置 -1（系统默认），否则用用户设定的值
    LaunchedEffect(state.brightnessFollowSystem, state.brightness) {
        val window = activity?.window ?: return@LaunchedEffect
        val attrs = window.attributes
        attrs.screenBrightness = if (state.brightnessFollowSystem) {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            state.brightness.coerceIn(0.05f, 1f)
        }
        window.attributes = attrs
    }

    // 音量键翻页：注册到 Activity 级的 [VolumeKeyBridge]，不再靠 Compose 焦点。
    //
    // 以前是让根 Box 拿焦点、在 onPreviewKeyEvent 里接键。那条路有个必踩的坑：
    // 控制栏一浮现，里面的滑块与按钮就会把焦点抢走，根 Box 收不到按键，
    // 音量键转而去调音量 —— 而且只在「音量键翻页」开关变化时补一次焦点，
    // 所以点一下屏幕之后就再也翻不动了（单页/双页/纵向全部复现）。
    // 挪到 Activity 的 dispatchKeyEvent 之后与焦点彻底无关。
    //
    // 用 rememberUpdatedState 读最新的 state 与 pageJump：处理者只在进出阅读页时
    // 装卸一次，若直接把 state 闭包进去，装上的那一份会一直是初始值，翻页永远停在原地。
    //
    // 这里只发**方向**（+1 / -1），不发绝对目标页。曾经发的是目标页，而目标页是用
    // `state.pagerIndex` 算的 —— 那个值要等 pager 动画走完、snapshotFlow 回写之后
    // 才会更新。快速连按音量键时第二下拿到的还是旧值，算出与上一发相同的目标，
    // 消费端的「目标 == 当前就跳过」于是把整次按键吞掉（实测连按 5 下只翻 4 屏）。
    // 改发方向后由 pager 自己累积，连按 N 下就确定推进 N 屏，与 state 的回写快慢无关。
    val liveState by rememberUpdatedState(state)
    val liveJump by rememberUpdatedState(pageJump)
    DisposableEffect(Unit) {
        // accepts 会在每次按键时被**实时**调用，所以它必须读最新的 state ——
        // 不能闭包装上的那一刻的值，否则用户在设置里关掉开关后仍会被吞键。
        val accepts: () -> Boolean = { liveState.volumeKeyPaging }
        val onPage: (Int) -> Unit = { direction -> liveJump.trySend(direction) }
        VolumeKeyBridge.install(accepts, onPage)
        onDispose { VolumeKeyBridge.uninstall(accepts) }
    }

    CompositionLocalProvider(LocalReaderColors provides colors) {
        Box(
            Modifier
                .fillMaxSize()
                .background(colors.background)
        ) {
            when {
                state.loading -> LoadingIndicator()

                state.error != null -> ReaderError(
                    message = state.error,
                    onBack = onBack
                )

                else -> ReaderContent(
                    state = state,
                    loader = loader,
                    onPageChanged = onPageChanged,
                    onToggleControls = onToggleControls,
                    pageJump = pageJump
                )
            }

            if (state.showControls && !state.loading && state.error == null) {
                ReaderControls(
                    state = state,
                    onBack = onBack,
                    onPageChanged = onPageChanged,
                    onSetMode = onSetMode,
                    onSetFitMode = onSetFitMode,
                    onSetRenderMode = onSetRenderMode,
                    onSetScreenOrientation = onSetScreenOrientation,
                    onSetBrightnessFollowSystem = onSetBrightnessFollowSystem,
                    onSetBrightness = onSetBrightness,
                    onSetKeepScreenOn = onSetKeepScreenOn,
                    onSetShowPageNumber = onSetShowPageNumber,
                    onSetVolumeKeyPaging = onSetVolumeKeyPaging,
                    onSetTapToPage = onSetTapToPage,
                    onSetReaderBackground = onSetReaderBackground,
                    onFollowDefault = onFollowDefault,
                    onOpenDetail = onOpenDetail
                )
            }
        }
    }
}

/** 退出转场时长：与导航的淡入淡出对齐（见 GazeRoot 的 NAV_TRANSITION_MS）。 */
private const val TRANSITION_DELAY_MS = 180L

// ==================================================================== 内容

@Composable
private fun ReaderContent(
    state: ReaderUiState,
    loader: PageLoader,
    onPageChanged: (Int) -> Unit,
    onToggleControls: () -> Unit,
    pageJump: Channel<Int>
) {
    when (state.mode) {
        ReadMode.SINGLE -> SinglePagePager(
            state = state,
            loader = loader,
            onPageChanged = onPageChanged,
            onToggleControls = onToggleControls,
            pageJump = pageJump
        )

        ReadMode.DUAL -> DualPagePager(
            state = state,
            loader = loader,
            onPageChanged = onPageChanged,
            onToggleControls = onToggleControls,
            pageJump = pageJump
        )

        ReadMode.CONTINUOUS_V -> VerticalContinuous(
            state = state,
            loader = loader,
            onPageChanged = onPageChanged,
            onToggleControls = onToggleControls,
            pageJump = pageJump
        )
    }
}

@Composable
private fun SinglePagePager(
    state: ReaderUiState,
    loader: PageLoader,
    onPageChanged: (Int) -> Unit,
    onToggleControls: () -> Unit,
    pageJump: Channel<Int>
) {
    val liveCount by rememberUpdatedState(state.pageCount)
    val pagerState = rememberPagerState(initialPage = state.pagerIndex.coerceAtLeast(0)) { liveCount }
    val scope = rememberCoroutineScope()

    // pager -> 状态
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { page ->
            onPageChanged(page)
        }
    }
    // 音量键（翻一页）：走动画，与点击翻页同一条路径。
    //
    // 收到的是方向而不是目标页。用 queued 自己累积，连按 N 下就确定推进 N 页：
    // 若每次都从 pagerState.currentPage 现算，动画还没走完时它还是旧值，
    // 同一个目标会被「目标 == 当前就跳过」吞掉（连按 5 下只翻 4 屏就是这么来的）。
    // 只有在没有滚动进行中时（比如用户刚手滑过）才把 queued 重新对齐到实际位置。
    //
    // ★ 动画**不能在这里 await**。以前是 `animateScrollToPage(...)` 直接写在循环里，
    // 于是每收一个事件都要等 220ms 动画跑完才收下一个 —— 连按 5 下就排队 1.1 秒，
    // 用户松手后页面还在自己爬，手感就是「越按越滞、最后像卡住」。
    // 现在每次另起一个协程去跑：animateScrollToPage 内部走 MutatorMutex，
    // 后发的会自动打断先发的，所以连按 N 下只会平滑滑到第 N 页，一条都不丢也不排队。
    LaunchedEffect(pagerState, state.pageCount) {
        var queued = pagerState.currentPage
        while (true) {
            val direction = pageJump.receive()
            val last = (state.pageCount - 1).coerceAtLeast(0)
            if (!pagerState.isScrollInProgress) queued = pagerState.currentPage
            queued = (queued + direction).coerceIn(0, last)
            if (pagerState.currentPage != queued) {
                launch {
                    pagerState.animateScrollToPage(queued, animationSpec = TapPageAnimation)
                }
            }
        }
    }
    // 状态 -> pager（进度条跳转、恢复进度）
    LaunchedEffect(state.pagerIndex, state.pageCount) {
        if (state.pageCount > 0 && pagerState.currentPage != state.pagerIndex) {
            pagerState.scrollToPage(state.pagerIndex.coerceIn(0, state.pageCount - 1))
        }
    }

    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize(),
        pageSpacing = 0.dp,
        // 预先组合相邻页，翻过去时不用等解码
        beyondViewportPageCount = 1
    ) { page ->
        ZoomablePage(
            page = page,
            loader = loader,
            fitMode = state.fitMode,
            tapPaging = state.tapToPage,
            onTap = { zone ->
                // 边界上不设死区：已经在第一页/最后一页时，点那一侧仍然是
                // 「切换控件栏」—— 否则用户会觉得屏幕边缘坏了。
                //
                // 抬手立刻起动画（不等双击判定），但走的是短促的缓动滑动，
                // 不是瞬移 —— 瞬移看着生硬，眼睛接不上前后两页。
                when (zone) {
                    TapZone.PREV -> if (pagerState.currentPage > 0) {
                        scope.launch {
                            pagerState.animateScrollToPage(
                                pagerState.currentPage - 1,
                                animationSpec = TapPageAnimation
                            )
                        }
                    } else {
                        onToggleControls()
                    }

                    TapZone.NEXT -> if (pagerState.currentPage < state.pageCount - 1) {
                        scope.launch {
                            pagerState.animateScrollToPage(
                                pagerState.currentPage + 1,
                                animationSpec = TapPageAnimation
                            )
                        }
                    } else {
                        onToggleControls()
                    }

                    TapZone.CENTER -> onToggleControls()
                }
            },
            // 这一页坏了不代表整本读不下去，给个直接越过去的出口
            onSkip = {
                if (page < state.pageCount - 1) {
                    scope.launch { pagerState.animateScrollToPage(page + 1) }
                }
            }
        )
    }
}

@Composable
private fun DualPagePager(
    state: ReaderUiState,
    loader: PageLoader,
    onPageChanged: (Int) -> Unit,
    onToggleControls: () -> Unit,
    pageJump: Channel<Int>
) {
    val liveCount by rememberUpdatedState(state.pageCount)
    val pagerState = rememberPagerState(initialPage = state.pagerIndex.coerceAtLeast(0)) { liveCount }
    val scope = rememberCoroutineScope()

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { index ->
            val range = dualPageRange(index, state.pageCount)
            if (!range.isEmpty()) onPageChanged(range.first)
        }
    }
    // 音量键（翻一组）：先按屏累积，再走与点击翻页相同的动画。
    //
    // 与单页同理：收到方向、自己累积，不依赖 state.pagerIndex 的回写速度。
    // 越界用 pagerCount 判，因为翻页单位是屏。
    // 动画同样另起协程（互斥器会打断上一次），否则连按会逐条排队。
    LaunchedEffect(pagerState, state.pageCount) {
        var queued = pagerState.currentPage
        while (true) {
            val direction = pageJump.receive()
            val last = (state.pagerCount - 1).coerceAtLeast(0)
            if (!pagerState.isScrollInProgress) queued = pagerState.currentPage
            queued = (queued + direction).coerceIn(0, last)
            if (pagerState.currentPage != queued) {
                launch {
                    pagerState.animateScrollToPage(queued, animationSpec = TapPageAnimation)
                }
            }
        }
    }
    LaunchedEffect(state.pagerIndex, state.pageCount) {
        if (state.pageCount > 0 && pagerState.currentPage != state.pagerIndex) {
            pagerState.scrollToPage(state.pagerIndex.coerceIn(0, (state.pagerCount - 1).coerceAtLeast(0)))
        }
    }

    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize(),
        pageSpacing = 0.dp,
        beyondViewportPageCount = 1
    ) { index ->
        val range = dualPageRange(index, state.pageCount)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val slotWidth = maxWidth / 2
            // 点击分区的参照系是**整屏**，不是各自半屏：把「这一格在整屏里的
            // 偏移」以及整屏宽一起传下去，左右两页才共享同一套三分区。
            val density = LocalDensity.current
            val slotWidthPx = with(density) { slotWidth.roundToPx() }
            val screenWidthPx = constraints.maxWidth
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 双页一律从左向右：前页在左，后页在右
                range.toList().forEachIndexed { slot, pageIndex ->
                    ZoomablePage(
                        page = pageIndex,
                        loader = loader,
                        fitMode = state.fitMode,
                        tapPaging = state.tapToPage,
                        onTap = { zone ->
                            // 双页模式翻的是「一组」，所以边界看 pagerCount。
                            // 目标页用 currentPage 而不是 lambda 里的 index：
                            // 动画还没走完时再点一次，currentPage 已经动了，
                            // 用 index 会从旧位置重算，看着像「少翻了一页」。
                            val current = pagerState.currentPage
                            when (zone) {
                                TapZone.PREV -> if (current > 0) {
                                    scope.launch {
                                        pagerState.animateScrollToPage(
                                            current - 1,
                                            animationSpec = TapPageAnimation
                                        )
                                    }
                                } else {
                                    onToggleControls()
                                }

                                TapZone.NEXT -> if (current < state.pagerCount - 1) {
                                    scope.launch {
                                        pagerState.animateScrollToPage(
                                            current + 1,
                                            animationSpec = TapPageAnimation
                                        )
                                    }
                                } else {
                                    onToggleControls()
                                }

                                TapZone.CENTER -> onToggleControls()
                            }
                        },
                        modifier = Modifier.width(slotWidth),
                        zoneOffsetPx = if (slot == 0) 0 else slotWidthPx,
                        zoneWidthPx = screenWidthPx,
                        onSkip = {
                            if (index < state.pagerCount - 1) {
                                scope.launch { pagerState.animateScrollToPage(index + 1) }
                            }
                        }
                    )
                }
                if (range.count() == 1) {
                    Spacer(Modifier.width(slotWidth))
                }
            }
        }
    }
}

@Composable
private fun VerticalContinuous(
    state: ReaderUiState,
    loader: PageLoader,
    onPageChanged: (Int) -> Unit,
    onToggleControls: () -> Unit,
    pageJump: Channel<Int>
) {
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.currentPage.coerceAtLeast(0)
    )
    val scope = rememberCoroutineScope()

    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
            onPageChanged(index)
        }
    }
    // 音量键（翻一张）：走 animateScrollToItem，与点击翻页同一条路径。
    // 原来这里只靠下面的 scrollToItem 瞬移同步 —— 长图整项被换掉、重新组合，
    // 屏幕上就是一闪。瞬移留给进度条跳转与恢复进度那些「本来就不该有过渡」的场景。
    //
    // 与单页同理：收到方向、用 queued 自己累积，连按 N 下推进 N 项；
    // 动画另起协程，靠滚动互斥器打断上一次而不是排队。
    LaunchedEffect(listState, state.pageCount) {
        var queued = listState.firstVisibleItemIndex
        while (true) {
            val direction = pageJump.receive()
            val last = (state.pageCount - 1).coerceAtLeast(0)
            if (!listState.isScrollInProgress) queued = listState.firstVisibleItemIndex
            queued = (queued + direction).coerceIn(0, last)
            if (listState.firstVisibleItemIndex != queued ||
                listState.firstVisibleItemScrollOffset != 0
            ) {
                launch { listState.animateScrollToItem(queued) }
            }
        }
    }
    LaunchedEffect(state.currentPage) {
        if (listState.firstVisibleItemIndex != state.currentPage) {
            listState.scrollToItem(state.currentPage)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        // 纵向连续刻意**不留额外空隙**（文档第六章第 4 条）
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        items(state.pageCount) { index ->
            VerticalPage(
                index = index,
                loader = loader,
                listState = listState,
                tapPaging = state.tapToPage,
                // 纵向的「翻页」= 滚到上一张/下一张的页首。判据用 firstVisibleItemIndex
                // 而不是当前 item 的 index —— 一张长图滚到一半时点下方，该去下一张。
                //
                // 点上方多一步：本页已经滚了一截（firstVisibleItemScrollOffset > 0）时
                // 先回到本页页首，再点才去上一张。直接跳到上一张会让人丢失
                // 「刚才看到哪」的位置感 —— 尤其是条漫一页就有好几屏。
                onTap = { zone ->
                    val current = listState.firstVisibleItemIndex
                    when (zone) {
                        TapZone.PREV -> when {
                            listState.firstVisibleItemScrollOffset > 0 ->
                                scope.launch { listState.animateScrollToItem(current) }

                            current > 0 ->
                                scope.launch { listState.animateScrollToItem(current - 1) }

                            else -> onToggleControls()
                        }

                        TapZone.NEXT -> if (current < state.pageCount - 1) {
                            scope.launch { listState.animateScrollToItem(current + 1) }
                        } else {
                            onToggleControls()
                        }

                        TapZone.CENTER -> onToggleControls()
                    }
                },
                onSkip = {
                    if (index < state.pageCount - 1) {
                        scope.launch { listState.animateScrollToItem(index + 1) }
                    }
                }
            )
        }
    }
}

/**
 * 纵向连续里的单页。
 *
 * 关键点：**先探尺寸，再决定怎么解**。
 *
 * - 普通页：按「适应宽度」整页解一次，滚动过程中不重解码；
 * - 超长条漫（整页像素数超过 [PageDecoder.MAX_INLINE_PIXELS]）：
 *   只解**当前可视那一段**，随滚动窗口滑动重新解。这就是「Tile Rendering」——
 *   分块是为了让一条 2 万像素高的条漫只占视口大小的内存，
 *   而不是把它压成低分辨率再放大。
 */
@Composable
private fun VerticalPage(
    index: Int,
    loader: PageLoader,
    listState: LazyListState,
    tapPaging: Boolean,
    onTap: (TapZone) -> Unit,
    onSkip: () -> Unit
) {
    var retry by remember(index) { mutableIntStateOf(0) }
    val currentOnTap by rememberUpdatedState(onTap)
    // pointerInput 的 key 里不放 index（放了滑动时列表项一复用就重启检测器），
    // 所以拿最新值走 updatedState。
    val currentIndex by rememberUpdatedState(index)

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val widthPx = constraints.maxWidth

        // 局部变量刻意不叫 size：pointerInput 的接收者上也有个 size（控件像素尺寸），
        // 同名局部变量会把它遮住，日后在手势里算位置时很容易踩。
        val sizeState by produceState<PageSize?>(null, index, retry) {
            value = loader.loadSize(index)
        }
        val pageSize = sizeState

        if (pageSize == null) {
            PageBlock(onTap = { currentOnTap(TapZone.CENTER) }) {
                SectionLabel("正在加载…", color = readerColors.faint)
            }
            return@BoxWithConstraints
        }

        val scale = if (pageSize.width > 0) widthPx.toFloat() / pageSize.width else 1f
        val fullHeightPx = max(1, (pageSize.height * scale).roundToInt())

        // 超长条漫：整页解出来会吃掉太多内存，改成按可视窗口分块解码
        val tiled = pageSize.pixels > PageDecoder.MAX_INLINE_PIXELS

        Box(
            Modifier
                .fillMaxWidth()
                .height(with(density) { fullHeightPx.toDp() })
                .pointerInput(tapPaging) {
                    // 纵向模式没有缩放，也就不需要双击 —— 三块区域都可以抬手即响应，
                    // 一点延迟都没有（这里不注册 onDoubleTap 是关键）。
                    //
                    // 分区按**视口**的上中下算，不能按这一页的高度算：
                    // 条漫一页可能两万像素高，按页高分区等于永远落在「上半屏」。
                    // pos 是页内坐标，得补上这一页在视口里的偏移才是屏幕位置。
                    detectTapGestures(onTap = { pos ->
                        val info = listState.layoutInfo
                        val viewportH = info.viewportSize.height
                        val itemTop = info.visibleItemsInfo
                            .firstOrNull { it.index == currentIndex }?.offset ?: 0
                        val screenY = pos.y + itemTop
                        currentOnTap(
                            when {
                                !tapPaging -> TapZone.CENTER
                                viewportH <= 0 -> TapZone.CENTER
                                screenY < viewportH / 3f -> TapZone.PREV
                                screenY > viewportH * 2f / 3f -> TapZone.NEXT
                                else -> TapZone.CENTER
                            }
                        )
                    })
                }
        ) {
            if (tiled) {
                TiledPage(
                    index = index,
                    loader = loader,
                    pageSize = pageSize,
                    scale = scale,
                    fullHeightPx = fullHeightPx,
                    listState = listState,
                    retry = retry,
                    onRetry = { retry++ },
                    onSkip = onSkip
                )
            } else {
                val state by produceState<PageState>(
                    PageState.Loading, index, widthPx, retry
                ) {
                    value = loader.loadFit(index, widthPx, 0)
                        ?.let { PageState.Ready(it) }
                        ?: PageState.Failed
                }
                when (val s = state) {
                    is PageState.Ready -> Image(
                        bitmap = s.bitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth()
                    )

                    PageState.Loading -> SectionLabel("正在加载…", color = readerColors.faint)

                    PageState.Failed -> PageFailed(
                        pageNumber = index + 1,
                        onRetry = { retry++ },
                        onSkip = onSkip
                    )
                }
            }
        }
    }
}

/**
 * 超长条漫的分块渲染。
 *
 * 只解「当前可视带 + 上下各外扩一点」那一段，块在屏幕上的像素尺寸就是它的
 * 解码目标尺寸 —— 所以看到的依然是原图分辨率，只是不把整条 2 万像素高的图
 * 一次性塞进内存。
 */
@Composable
private fun TiledPage(
    index: Int,
    loader: PageLoader,
    pageSize: PageSize,
    scale: Float,
    fullHeightPx: Int,
    listState: LazyListState,
    retry: Int,
    onRetry: () -> Unit,
    onSkip: () -> Unit
) {
    val density = LocalDensity.current

    // 本页在列表视口里的可视带（页内坐标，px）
    val band by remember(index, fullHeightPx, scale) {
        derivedStateOf {
            val info = listState.layoutInfo
            val viewport = info.viewportSize.height
            val item = info.visibleItemsInfo.firstOrNull { it.index == index }
                ?: return@derivedStateOf null
            val top = max(0, -item.offset)
            val bottom = min(fullHeightPx, -item.offset + viewport)
            if (bottom <= top) null else top to bottom
        }
    }

    val bandKey = band?.let { (top, bottom) -> "${top / 64}:${bottom / 64}" }

    var loaded by remember(index) { mutableStateOf<LoadedBand?>(null) }

    LaunchedEffect(index, bandKey, retry) {
        val (top, bottom) = band ?: run {
            loaded = null
            return@LaunchedEffect
        }
        val current = loaded
        if (current != null && current.covers(top, bottom)) return@LaunchedEffect
        delay(REGION_DEBOUNCE_MS)

        val margin = ((bottom - top) * 0.35f).roundToInt()
        var y0 = max(0, top - margin)
        var y1 = min(fullHeightPx, bottom + margin)
        // 量化到 64px 网格：小幅滚动命中同一块
        y0 = (y0 / 64) * 64
        y1 = min(fullHeightPx, ((y1 + 63) / 64) * 64)
        if (y1 <= y0) return@LaunchedEffect

        val imageTop = (y0 / scale).roundToInt().coerceIn(0, pageSize.height - 1)
        val imageBottom = (y1 / scale).roundToInt().coerceIn(imageTop + 1, pageSize.height)
        val region = Rect(0, imageTop, pageSize.width, imageBottom)
        val outWidth = max(1, (pageSize.width * scale).roundToInt())
        val outHeight = max(1, (y1 - y0))

        val bitmap = loader.loadRegion(index, region, outWidth, outHeight) ?: return@LaunchedEffect
        loaded = LoadedBand(y0, y1, bitmap)
    }

    val current = loaded
    if (current == null) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            SectionLabel("正在加载…", color = readerColors.faint)
        }
        return
    }

    val bandHeightPx = current.bottom - current.top
    Image(
        bitmap = current.bitmap.asImageBitmap(),
        contentDescription = null,
        contentScale = ContentScale.FillBounds,
        modifier = Modifier
            .offset { IntOffset(0, current.top) }
            .requiredSize(
                width = with(density) { (pageSize.width * scale).toDp() },
                height = with(density) { bandHeightPx.toDp() }
            )
    )
}

/** 已解出的可视带（页内坐标，px）。 */
private data class LoadedBand(val top: Int, val bottom: Int, val bitmap: Bitmap) {
    fun covers(top: Int, bottom: Int): Boolean = this.top <= top && this.bottom >= bottom
}

@Composable
private fun PageBlock(onTap: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(260.dp)
            .clickable(onClick = onTap),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun PageFailed(
    pageNumber: Int,
    onRetry: () -> Unit,
    onSkip: (() -> Unit)? = null
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        SectionLabel("第 $pageNumber 页无法解码", color = readerColors.faint)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FailedAction(label = "重试", onClick = onRetry)
            // 「跳过」是「单页损坏不能导致整本读不下去」这条要求的落点：
            // 光有重试，坏页永远解不开，用户只能一页页手划过去。
            if (onSkip != null) FailedAction(label = "跳过此页", onClick = onSkip)
        }
    }
}

@Composable
private fun FailedAction(label: String, onClick: () -> Unit) {
    val rc = readerColors
    Box(
        Modifier
            .clip(RoundedCornerShape(3.dp))
            .border(1.dp, rc.line, RoundedCornerShape(3.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 7.dp)
    ) {
        Text(label, color = rc.ink, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * 可缩放页面。
 *
 * 手势分三层：
 * - 双击：在 1× 与 2.5× 之间切换；已是放大态时双击复位到 100%；
 * - 双指：连续缩放 + 拖动；
 * - 单击：切换控制栏显隐；
 * - **单指横滑且未放大：一律不消费，交给外层 Pager 翻页**。
 *
 * 清晰度分两档：
 * - 图像在屏幕上占的像素**不超过视口** -> 用整页位图（已按显示尺寸解码）；
 * - 超过视口（用户放大、或图本身比屏幕大）-> 改成**按可见区域解码**，
 *   区域按屏幕实际像素数解，必要时接近原图像素级。
 *   分块只是省内存，分辨率不降。
 */
@Composable
private fun ZoomablePage(
    page: Int,
    loader: PageLoader,
    fitMode: FitMode,
    tapPaging: Boolean,
    onTap: (TapZone) -> Unit,
    modifier: Modifier = Modifier,
    onSkip: (() -> Unit)? = null,
    /**
     * 点击分区所用的参照系：默认是本组件自己的宽度。
     *
     * 双页模式必须由父层改成「整屏」——每页只占半屏，各自按自己的宽度三等分时，
     * 左页的右三分之一会算成「下一页」、右页的左三分之一会算成「上一页」，
     * 屏幕中间那条分界线两侧的点击意图互相打架，等于两套并存的单页逻辑。
     */
    zoneOffsetPx: Int = 0,
    zoneWidthPx: Int = -1
) {
    val density = LocalDensity.current
    var scale by remember(page) { mutableFloatStateOf(1f) }
    var offsetX by remember(page) { mutableFloatStateOf(0f) }
    var offsetY by remember(page) { mutableFloatStateOf(0f) }
    var retry by remember(page) { mutableIntStateOf(0) }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val viewW = constraints.maxWidth
        val viewH = constraints.maxHeight

        val size by produceState<PageSize?>(null, page, retry) {
            value = loader.loadSize(page)
        }
        val pageState by produceState<PageState>(PageState.Loading, page, viewW, viewH, retry) {
            value = loader.loadFit(page, viewW, viewH)
                ?.let { PageState.Ready(it) }
                ?: PageState.Failed
        }

        val geometry = remember(size, viewW, viewH, fitMode) {
            size?.let { PageGeometry(it, baseScaleOf(it, viewW, viewH, fitMode)) }
        }

        // 视口在「原图坐标」里对应的区域（含外扩与量化），以及它该解多大
        val request by remember(page, geometry, viewW, viewH) {
            derivedStateOf {
                val geo = geometry ?: return@derivedStateOf null
                regionRequestFor(geo, scale, offsetX, offsetY, viewW, viewH)
            }
        }
        val requestKey = request?.let { req ->
            "${req.rect.left},${req.rect.top},${req.rect.right},${req.rect.bottom}:${req.outWidth}:${req.outHeight}"
        }

        var loaded by remember(page) { mutableStateOf<LoadedRegion?>(null) }

        LaunchedEffect(page, requestKey, retry) {
            val req = request
            if (req == null) {
                loaded = null
                return@LaunchedEffect
            }
            val current = loaded
            if (current != null && current.covers(req)) return@LaunchedEffect
            delay(REGION_DEBOUNCE_MS)
            val bitmap = loader.loadRegion(page, req.rect, req.outWidth, req.outHeight)
                ?: return@LaunchedEffect
            loaded = LoadedRegion(req, bitmap)
        }

        // 手势可拖动的前提：放大过，或者图本身就比视口大
        val baseOverflows = geometry?.let {
            it.image.width * it.baseScale > viewW + 0.5f ||
                it.image.height * it.baseScale > viewH + 0.5f
        } ?: false

        // 这两个值**必须走 rememberUpdatedState**，不能塞进 pointerInput 的 key：
        // scale 在捏合过程中每帧都变，一放进 key，手势检测器就会被反复重启，
        // 捏到一半直接断掉。用 updatedState 的话，key 保持稳定，读到的又是最新值。
        val canPage by rememberUpdatedState(tapPaging && scale <= 1.01f && !baseOverflows)
        val currentOnTap by rememberUpdatedState(onTap)

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(page, viewW, zoneOffsetPx, zoneWidthPx) {
                    // 这里**刻意不用 detectTapGestures**：只要注册了 onDoubleTap，
                    // onTap 就必须等双击超时（约 300ms）才回调 —— 左右翻页区因此
                    // 永远「顿一下」。翻页区根本不需要双击，让它白等这一下纯属冤枉。
                    // 所以自己写循环：左右三分之一抬手即翻，只有中间那条才等双击。
                    val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
                    val slop = viewConfiguration.touchSlop

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val start = down.position
                        var moved = false
                        var multi = false
                        var consumed = false
                        var upPos = start

                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } > 1) multi = true
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (change.isConsumed) consumed = true
                            if ((change.position - start).getDistance() > slop) moved = true
                            if (!change.pressed) {
                                upPos = change.position
                                break
                            }
                        }

                        // 捏合、横滑翻页、画面被拖动了 —— 都不算点击
                        if (multi || moved || consumed) return@awaitEachGesture

                        // 分区按父层给的参照系算：单页就是自己这一格（zoneWidthPx < 0），
                        // 双页是整屏（偏移 + 整屏宽），这样左右两页共享同一套三分区，
                        // 中间那道分界线两侧不会各算各的。
                        val zoneSpan = if (zoneWidthPx > 0) zoneWidthPx.toFloat() else viewW.toFloat()
                        val zoneX = zoneOffsetPx + upPos.x
                        val zone = when {
                            zoneX < zoneSpan / 3f -> TapZone.PREV
                            zoneX > zoneSpan * 2f / 3f -> TapZone.NEXT
                            else -> TapZone.CENTER
                        }

                        // 左右翻页区：抬手就翻，一下都不等。
                        // 放大过、或图本身就比视口大时 canPage 为假 —— 画面处于可拖动
                        // 状态，点击不该翻页，那会把「想挪一下看细节」变成「翻走了」。
                        if (canPage && zone != TapZone.CENTER) {
                            currentOnTap(zone)
                            return@awaitEachGesture
                        }

                        // 中间那条（以及放大后不能翻页的时候）：单击切控件栏、双击缩放，
                        // 这两个只能靠时间窗区分，只好等 —— 但等的是「看菜单」，不是翻页。
                        val second = withTimeoutOrNull(doubleTapTimeout) {
                            awaitFirstDown(requireUnconsumed = false)
                        }
                        if (second == null) {
                            currentOnTap(TapZone.CENTER)
                            return@awaitEachGesture
                        }

                        // 第二下也可能是「紧接着滑一下」而不是双击 —— 必须走完这一下确认
                        // 它是轻点，否则「点一下菜单再滑走」会被当成双击放大。
                        var secondMoved = false
                        var secondMulti = false
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } > 1) secondMulti = true
                            val change = event.changes.firstOrNull { it.id == second.id } ?: break
                            if ((change.position - second.position).getDistance() > slop) {
                                secondMoved = true
                            }
                            if (!change.pressed) break
                        }
                        if (secondMoved || secondMulti) return@awaitEachGesture

                        if (scale > 1.05f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        } else {
                            scale = 2.5f
                        }
                    }
                }
                .pointerInput(page, viewW, viewH, geometry) {
                    detectPageGestures(
                        isPanEnabled = { scale > 1.01f || baseOverflows },
                        onTransform = { pan, zoom ->
                            val next = (scale * zoom).coerceIn(1f, MAX_ZOOM)
                            scale = next
                            val geo = geometry
                            if (geo != null) {
                                val eff = geo.baseScale * next
                                val maxX = max(0f, (geo.image.width * eff - viewW) / 2f)
                                val maxY = max(0f, (geo.image.height * eff - viewH) / 2f)
                                offsetX = (offsetX + pan.x).coerceIn(-maxX, maxX)
                                offsetY = (offsetY + pan.y).coerceIn(-maxY, maxY)
                            }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            val current = loaded
            if (current != null && geometry != null) {
                // 高分辨率区域：按它在屏幕上的真实位置与大小摆放，像素级对齐
                val eff = geometry.baseScale * scale
                val cx = geometry.image.width / 2f
                val cy = geometry.image.height / 2f
                val region = current.request.rect
                val leftPx = viewW / 2f + (region.left - cx) * eff + offsetX
                val topPx = viewH / 2f + (region.top - cy) * eff + offsetY
                val wPx = region.width() * eff
                val hPx = region.height() * eff
                Image(
                    bitmap = current.bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier
                        .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                        .requiredSize(
                            width = with(density) { wPx.toDp() },
                            height = with(density) { hPx.toDp() }
                        )
                )
            } else {
                when (val s = pageState) {
                    is PageState.Ready -> Image(
                        bitmap = s.bitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = when (fitMode) {
                            FitMode.SCREEN -> ContentScale.Fit
                            FitMode.WIDTH -> ContentScale.FillWidth
                            FitMode.HEIGHT -> ContentScale.FillHeight
                            FitMode.ORIGINAL -> ContentScale.None
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offsetX
                                translationY = offsetY
                            }
                    )

                    PageState.Loading -> SectionLabel("正在加载…", color = readerColors.faint)

                    PageState.Failed -> PageFailed(
                        pageNumber = page + 1,
                        onRetry = { retry++ },
                        onSkip = onSkip
                    )
                }
            }
        }
    }
}

/** 待解码的区域及其目标像素尺寸。 */
private data class RegionRequest(
    val rect: Rect,
    val outWidth: Int,
    val outHeight: Int
)

private data class LoadedRegion(val request: RegionRequest, val bitmap: Bitmap) {
    fun covers(other: RegionRequest): Boolean =
        request.rect.contains(other.rect) && request.outWidth >= other.outWidth
}

/** 当前适配方式下的「原图像素 -> 屏幕像素」系数。 */
private fun baseScaleOf(image: PageSize, viewW: Int, viewH: Int, fitMode: FitMode): Float {
    if (image.width <= 0 || image.height <= 0) return 1f
    return when (fitMode) {
        FitMode.SCREEN -> min(viewW.toFloat() / image.width, viewH.toFloat() / image.height)
        FitMode.WIDTH -> viewW.toFloat() / image.width
        FitMode.HEIGHT -> viewH.toFloat() / image.height
        FitMode.ORIGINAL -> 1f
    }.coerceAtLeast(0.01f)
}

/**
 * 算出「当前视口需要哪一块原图、以及它该按多少像素解」。
 *
 * 返回 null 表示**不需要区域解码** —— 图像在屏幕上占的像素不超过视口，
 * 整页位图已经足够清晰（它的解码尺寸保证不小于视口）。
 */
private fun regionRequestFor(
    geo: PageGeometry,
    zoom: Float,
    offsetX: Float,
    offsetY: Float,
    viewW: Int,
    viewH: Int
): RegionRequest? {
    val eff = geo.baseScale * zoom
    if (eff <= 0f) return null
    val imageW = geo.image.width
    val imageH = geo.image.height
    val displayW = imageW * eff
    val displayH = imageH * eff
    if (displayW <= viewW + 0.5f && displayH <= viewH + 0.5f) return null

    val cx = imageW / 2f
    val cy = imageH / 2f
    val halfW = viewW / 2f
    val halfH = viewH / 2f

    var x0 = cx - (halfW + offsetX) / eff
    var x1 = cx + (halfW - offsetX) / eff
    var y0 = cy - (halfH + offsetY) / eff
    var y1 = cy + (halfH - offsetY) / eff

    // 外扩：平移一点点不该触发重新解码
    val padX = (x1 - x0) * REGION_MARGIN
    val padY = (y1 - y0) * REGION_MARGIN
    x0 -= padX
    x1 += padX
    y0 -= padY
    y1 += padY

    // 量化：落在同一格里的平移复用同一张位图
    val left = (x0 / REGION_QUANTUM).toInt() * REGION_QUANTUM
    val top = (y0 / REGION_QUANTUM).toInt() * REGION_QUANTUM
    val right = ((x1 / REGION_QUANTUM).toInt() + 1) * REGION_QUANTUM
    val bottom = ((y1 / REGION_QUANTUM).toInt() + 1) * REGION_QUANTUM

    val rect = Rect(
        left.coerceIn(0, max(0, imageW - 1)),
        top.coerceIn(0, max(0, imageH - 1)),
        right.coerceIn(1, imageW),
        bottom.coerceIn(1, imageH)
    )
    if (rect.width() <= 0 || rect.height() <= 0) return null

    // 目标像素：就是这块在屏幕上的实际大小；上限是原图像素（不做无意义的放大）
    val outWidth = (rect.width() * eff).roundToInt().coerceIn(1, rect.width())
    val outHeight = (rect.height() * eff).roundToInt().coerceIn(1, rect.height())
    return RegionRequest(rect, outWidth, outHeight)
}

/**
 * 阅读页的手势识别。
 *
 * 和 `detectTransformGestures` 的区别就在**消费策略**上：
 * 后者只要位移超过 touch slop 就 `consume()` 掉整个事件流，外层
 * `HorizontalPager` 再也收不到拖动 —— 于是单页 / 双页模式完全翻不了页。
 *
 * 这里改成按需消费：
 * - 单指 + 未放大 + 图没超出视口 -> 判定为翻页手势，**不消费**，放行给 Pager；
 * - 双指，或已放大 / 图超出视口后的单指拖动 -> 消费，做缩放 / 平移。
 */
private suspend fun PointerInputScope.detectPageGestures(
    isPanEnabled: () -> Boolean,
    onTransform: (pan: Offset, zoom: Float) -> Unit
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var multiTouch = false

        do {
            val event = awaitPointerEvent()
            if (event.changes.count { it.pressed } > 1) multiTouch = true

            if (multiTouch || isPanEnabled()) {
                val zoomChange = event.calculateZoom()
                val panChange = event.calculatePan()
                if (zoomChange != 1f || panChange != Offset.Zero) {
                    onTransform(panChange, zoomChange)
                    // 已经判定是缩放 / 平移手势了，整个事件流都归我们
                    event.changes.forEach { it.consume() }
                }
            }
        } while (event.changes.any { it.pressed })
    }
}

@Composable
private fun LoadingIndicator() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        SectionLabel("正在打开…", color = readerColors.faint)
    }
}

@Composable
private fun ReaderError(message: String, onBack: () -> Unit) {
    val rc = readerColors
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(40.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "无法打开",
                style = MaterialTheme.typography.titleLarge,
                color = rc.ink
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = rc.faint
            )
            Spacer(Modifier.height(24.dp))
            Row(
                Modifier
                    .clip(RoundedCornerShape(3.dp))
                    .border(1.dp, rc.line, RoundedCornerShape(3.dp))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 20.dp, vertical = 10.dp)
            ) {
                Text("返回", color = rc.ink, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

// ==================================================================== 控制栏

@Composable
private fun ReaderControls(
    state: ReaderUiState,
    onBack: () -> Unit,
    onPageChanged: (Int) -> Unit,
    onSetMode: (ReadMode) -> Unit,
    onSetFitMode: (FitMode) -> Unit,
    onSetRenderMode: (RenderMode) -> Unit,
    onSetScreenOrientation: (ScreenOrientation) -> Unit,
    onSetBrightnessFollowSystem: (Boolean) -> Unit,
    onSetBrightness: (Float) -> Unit,
    onSetKeepScreenOn: (Boolean) -> Unit,
    onSetShowPageNumber: (Boolean) -> Unit,
    onSetVolumeKeyPaging: (Boolean) -> Unit,
    onSetTapToPage: (Boolean) -> Unit,
    onSetReaderBackground: (ReaderBackground) -> Unit,
    onFollowDefault: () -> Unit,
    onOpenDetail: () -> Unit
) {
    val rc = readerColors
    val ink = rc.ink
    val faint = rc.faint
    val author = state.comic?.author
    var showBrightness by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        // ---------------------------------------------------- 顶栏
        //
        // 顺序要紧：先铺底色（这样栏底会盖住状态栏区域），再让出状态栏高度。
        // 反过来写会得到「底色从状态栏下沿才开始」的一条断层。
        Row(
            Modifier
                .fillMaxWidth()
                .background(rc.bar)
                .statusBarsPadding()
                .padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = ink)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = state.comic?.title ?: "",
                    style = MaterialTheme.typography.bodyLarge,
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!author.isNullOrBlank()) {
                    Text(
                        text = author,
                        style = MaterialTheme.typography.bodySmall,
                        color = faint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        // 顶栏与画面之间补一条分隔线。
        //
        // 栏底是「背景色 + 6% 透明」，在纯黑背景上几乎和画面连成一片 ——
        // 加了这条线，控件栏才读得出「这是一条栏」而不是「浮在画面上的几个字」。
        HorizontalDivider(color = rc.line)

        Spacer(Modifier.weight(1f))

        // ---------------------------------------------------- 底栏
        //
        // 底栏要同时满足两件事：
        // 1. **让开系统导航栏**，否则按钮压在导航条上根本点不准；
        // 2. 在此之上再留一段自己的余量（12dp），让拇指有地方落。
        //
        // 分隔线画在「让开导航栏之后、加内边距之前」，这样它和顶栏那条一样
        // 是通栏的 —— 两条线对齐，控件栏才像同一套东西。
        Column(
            Modifier
                .fillMaxWidth()
                .background(rc.bar)
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = rc.line)
            Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                if (state.showPageNumber && state.pageCount > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${state.currentPage + 1}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ink
                        )
                        Text(
                            text = " / ${state.pageCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = faint
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = state.mode.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = faint
                        )
                    }
                    Slider(
                        value = state.currentPage.toFloat(),
                        onValueChange = { onPageChanged(it.toInt().coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))) },
                        valueRange = 0f..((state.pageCount - 1).coerceAtLeast(1)).toFloat(),
                        steps = 0,
                        colors = SliderDefaults.colors(
                            thumbColor = ink,
                            activeTrackColor = ink,
                            inactiveTrackColor = rc.line
                        )
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ControlsMenu(label = state.mode.label, onFollowDefault = onFollowDefault) { dismiss ->
                        ReadMode.entries.forEach { mode ->
                            MenuItem(mode.label, mode == state.mode) {
                                onSetMode(mode)
                                dismiss()
                            }
                        }
                    }
                    ControlsMenu(label = state.fitMode.label, onFollowDefault = onFollowDefault) { dismiss ->
                        FitMode.entries.forEach { fit ->
                            MenuItem(fit.label, fit == state.fitMode) {
                                onSetFitMode(fit)
                                dismiss()
                            }
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    // 目录 / 页码跳转。
                    // PDF 拿不到内嵌大纲（系统渲染器不暴露），所以这个面板**同时**
                    // 承担「目录」和「跳到第 N 页」两件事 —— 底栏那根滑条只能粗跳，
                    // 输入页码才是精确的。
                    ControlsIcon(GazeIcons.Toc, "目录", { showToc = true })

                    // 详情：跳到详情页看文件信息
                    ControlsIcon(GazeIcons.Detail, "详情", onOpenDetail)

                    // 溢出菜单：屏幕方向 / 亮度 / 渲染模式 / 阅读器背景 /
                    // 点击翻页 / 音量键翻页 / 屏幕常亮 / 显示页码
                    ControlsOverflowMenu(
                        state = state,
                        onSetRenderMode = onSetRenderMode,
                        onSetScreenOrientation = onSetScreenOrientation,
                        onSetKeepScreenOn = onSetKeepScreenOn,
                        onSetShowPageNumber = onSetShowPageNumber,
                        onSetVolumeKeyPaging = onSetVolumeKeyPaging,
                        onSetTapToPage = onSetTapToPage,
                        onSetReaderBackground = onSetReaderBackground,
                        onOpenBrightness = { showBrightness = true }
                    )
                    }
            }
        }
    }

    if (showBrightness) {
        BrightnessDialog(
            followSystem = state.brightnessFollowSystem,
            value = state.brightness,
            onSetFollowSystem = onSetBrightnessFollowSystem,
            onSetValue = onSetBrightness,
            onDismiss = { showBrightness = false }
        )
    }

    if (showToc) {
        ReaderTocPanel(
            state = state,
            onJump = { page ->
                onPageChanged(page)
                showToc = false
            },
            onDismiss = { showToc = false }
        )
    }
}

/**
 * 目录 / 页码跳转面板。
 *
 * 不用 `ModalBottomSheet`：它的容器色取自 Material 主题，浅色应用下会弹出
 * 「黑色阅读器上的一张白纸」，和 [ReaderDropdownMenu] 遇到的是同一个坑。
 * 这里自己铺一层遮罩 + 一块贴底的板，配色全部取自 [readerColors]。
 */
@Composable
private fun ReaderTocPanel(
    state: ReaderUiState,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val rc = readerColors
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }

    // 「当前读到的这一条」= 最后一个起点不晚于当前页的条目
    val activeIndex = remember(state.toc, state.currentPage) {
        state.toc.indexOfLast { it.pageIndex <= state.currentPage }
    }

    // 打开时定位到当前章节，而不是每次都从第一章开始
    LaunchedEffect(Unit) {
        if (activeIndex > 0) listState.scrollToItem(activeIndex)
    }

    fun submit() {
        val page = input.trim().toIntOrNull() ?: return
        onJump((page - 1).coerceIn(0, (state.pageCount - 1).coerceAtLeast(0)))
    }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(onClick = onDismiss)
        )

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.72f)
                .background(rc.bar)
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = rc.line)

            // ---------------------------------------------------- 标题行
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("目录", style = MaterialTheme.typography.titleSmall, color = rc.ink)
                if (state.formatLabel.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(state.formatLabel, style = MaterialTheme.typography.bodySmall, color = rc.faint)
                }
                Spacer(Modifier.weight(1f))
                Text("关闭", style = MaterialTheme.typography.bodySmall, color = rc.faint,
                    modifier = Modifier.clickable(onClick = onDismiss).padding(8.dp))
            }

            // ---------------------------------------------------- 页码跳转
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("跳到", style = MaterialTheme.typography.bodySmall, color = rc.faint)
                Box(
                    Modifier
                        .width(78.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .border(1.dp, rc.line, RoundedCornerShape(3.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    BasicTextField(
                        value = input,
                        onValueChange = { raw -> input = raw.filter { it.isDigit() }.take(6) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = rc.ink),
                        cursorBrush = SolidColor(rc.ink),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (input.isEmpty()) {
                        Text("${state.currentPage + 1}", color = rc.faint,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Text("/ ${state.pageCount}", style = MaterialTheme.typography.bodySmall, color = rc.faint)
                Spacer(Modifier.weight(1f))
                FailedAction("跳转") { submit() }
            }

            HorizontalDivider(color = rc.line, modifier = Modifier.padding(top = 8.dp))

            // ---------------------------------------------------- 目录条目
            if (state.toc.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "这个文件没有内嵌目录，可以用上面的页码跳转",
                        style = MaterialTheme.typography.bodySmall,
                        color = rc.faint
                    )
                }
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(state.toc.size) { i ->
                        val entry = state.toc[i]
                        val active = i == activeIndex
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onJump(entry.pageIndex) }
                                .padding(
                                    start = 16.dp + (entry.depth.coerceAtMost(4) * 14).dp,
                                    end = 16.dp,
                                    top = 11.dp,
                                    bottom = 11.dp
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = entry.title,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (active) rc.ink else rc.faint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = "${entry.pageIndex + 1}",
                                style = MaterialTheme.typography.bodySmall,
                                color = rc.faint
                            )
                        }
                    }
                    item { Spacer(Modifier.height(16.dp)) }
                }
            }
        }
    }
}

@Composable
private fun ControlsIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit
) {
    val rc = readerColors
    Box(
        Modifier
            .clip(RoundedCornerShape(3.dp))
            .border(1.dp, rc.line, RoundedCornerShape(3.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 7.dp)
    ) {
        Icon(icon, contentDescription = description, tint = rc.ink, modifier = Modifier.width(18.dp).height(18.dp))
    }
}

/**
 * 阅读页专用的弹出菜单容器。
 *
 * 菜单底色必须与控件栏**同源**。阅读器背景是用户选的（很可能是纯黑），
 * 而应用主题可能是浅色的 —— 直接用 Material 默认的 surface，就会得到
 * 「黑色阅读器上弹出一张白纸」，同时菜单里的字用的是 `rc.ink`（浅色），
 * 两者一撞，字几乎看不见。所以这里把容器色显式钉成 `rc.bar`，
 * 并补一圈 `rc.line` 描边，让菜单和底下的控件栏看起来是同一层。
 */
@Composable
private fun ReaderDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val rc = readerColors
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        containerColor = rc.bar,
        border = BorderStroke(1.dp, rc.line),
        content = content
    )
}

@Composable
private fun ControlsOverflowMenu(
    state: ReaderUiState,
    onSetRenderMode: (RenderMode) -> Unit,
    onSetScreenOrientation: (ScreenOrientation) -> Unit,
    onSetKeepScreenOn: (Boolean) -> Unit,
    onSetShowPageNumber: (Boolean) -> Unit,
    onSetVolumeKeyPaging: (Boolean) -> Unit,
    onSetTapToPage: (Boolean) -> Unit,
    onSetReaderBackground: (ReaderBackground) -> Unit,
    onOpenBrightness: () -> Unit
) {
    val rc = readerColors
    var open by remember { mutableStateOf(false) }
    var submenu by remember { mutableStateOf(Submenu.NONE) }

    Box {
        Box(
            Modifier
                .clip(RoundedCornerShape(3.dp))
                .border(1.dp, rc.line, RoundedCornerShape(3.dp))
                .clickable { open = true }
                .padding(horizontal = 9.dp, vertical = 7.dp)
        ) {
            Icon(
                GazeIcons.Overflow,
                contentDescription = "更多",
                tint = rc.ink,
                modifier = Modifier.width(18.dp).height(18.dp)
            )
        }

        ReaderDropdownMenu(expanded = open, onDismissRequest = { open = false; submenu = Submenu.NONE }) {
            when (submenu) {
                Submenu.NONE -> {
                    MenuItem("屏幕旋转 · ${state.screenOrientation.label}", false) { submenu = Submenu.ORIENTATION }
                    MenuItem(
                        "亮度 · ${if (state.brightnessFollowSystem) "跟随系统" else "${(state.brightness * 100).toInt()}%"}",
                        false
                    ) { onOpenBrightness(); open = false }
                    MenuItem("渲染模式 · ${state.renderMode.label}", false) { submenu = Submenu.RENDER }
                    MenuItem("阅读器背景 · ${state.background.label}", false) { submenu = Submenu.BACKGROUND }
                    HorizontalDivider(color = rc.line)
                    MenuItem("点击翻页", state.tapToPage) { onSetTapToPage(!state.tapToPage) }
                    MenuItem("音量键翻页", state.volumeKeyPaging) { onSetVolumeKeyPaging(!state.volumeKeyPaging) }
                    MenuItem("屏幕常亮", state.keepScreenOn) { onSetKeepScreenOn(!state.keepScreenOn) }
                    MenuItem("显示页码", state.showPageNumber) { onSetShowPageNumber(!state.showPageNumber) }
                }

                Submenu.ORIENTATION -> {
                    ScreenOrientation.entries.forEach { o ->
                        MenuItem(o.label, o == state.screenOrientation) {
                            onSetScreenOrientation(o)
                            submenu = Submenu.NONE
                        }
                    }
                }

                Submenu.RENDER -> {
                    RenderMode.entries.forEach { r ->
                        MenuItem(r.label, r == state.renderMode) {
                            onSetRenderMode(r)
                            submenu = Submenu.NONE
                        }
                    }
                }

                Submenu.BACKGROUND -> {
                    ReaderBackground.entries.forEach { b ->
                        MenuItem(b.label, b == state.background) {
                            onSetReaderBackground(b)
                            submenu = Submenu.NONE
                        }
                    }
                }
            }
        }
    }
}

private enum class Submenu { NONE, ORIENTATION, RENDER, BACKGROUND }

@Composable
private fun MenuItem(label: String, checked: Boolean, onClick: () -> Unit) {
    val rc = readerColors
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = if (checked) rc.ink else rc.faint
            )
        },
        trailingIcon = {
            if (checked) Text("✓", color = rc.ink, style = MaterialTheme.typography.bodySmall)
        },
        onClick = onClick
    )
}

@Composable
private fun ControlsMenu(
    label: String,
    onFollowDefault: (() -> Unit)? = null,
    items: @Composable (dismiss: () -> Unit) -> Unit
) {
    val rc = readerColors
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier
                .clip(RoundedCornerShape(3.dp))
                .border(1.dp, rc.line, RoundedCornerShape(3.dp))
                .clickable { open = true }
                .padding(horizontal = 12.dp, vertical = 7.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = rc.ink
            )
        }
        ReaderDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items { open = false }
            // 出口：清掉这本漫画的独立设置，重新跟随全局默认。
            // 没有它的话，在阅读页手滑改过一次，全局默认就永远管不到这本了。
            if (onFollowDefault != null) {
                HorizontalDivider(color = rc.line)
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "跟随默认设置",
                            style = MaterialTheme.typography.bodySmall,
                            color = rc.faint
                        )
                    },
                    onClick = {
                        onFollowDefault()
                        open = false
                    }
                )
            }
        }
    }
}

/**
 * 亮度调节。
 *
 * 默认跟随系统；关掉之后才用滑块 —— 直接把「跟随系统」做成一个开关，
 * 比让用户在 0~100% 里手动复刻系统亮度要诚实得多。
 */
@Composable
private fun BrightnessDialog(
    followSystem: Boolean,
    value: Float,
    onSetFollowSystem: (Boolean) -> Unit,
    onSetValue: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("屏幕亮度") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "跟随系统",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = followSystem, onCheckedChange = onSetFollowSystem)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (followSystem) "当前使用系统亮度" else "自定义亮度 ${(value * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = value,
                    onValueChange = {
                        if (followSystem) onSetFollowSystem(false)
                        onSetValue(it)
                    },
                    valueRange = 0.05f..1f
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

// ==================================================================== 工具

/** Compose 里拿 Activity：Context 可能是 ContextWrapper，要循环 baseContext 往上找。 */
private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
