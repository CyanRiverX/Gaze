package com.gaze.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.gaze.reader.core.ThemeMode
import com.gaze.reader.core.VolumeKeyBridge
import com.gaze.reader.data.prefs.GazeSettings
import com.gaze.reader.ui.GazeRoot
import com.gaze.reader.ui.theme.GazeTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    /**
     * 从外部带进来的文件（文件管理器的「打开方式」或分享）。
     *
     * 里面可能是备份包，也可能是漫画 —— 具体是哪一种由 [GazeRoot] 判定：
     * 备份先按内容校验，漫画直接入库并打开。这里不做分流，只负责把
     * 每一次「新进来的 uri」可靠地传到界面层。
     *
     * 用 Compose 的 State 而不是直接读 `intent`：`launchMode="singleTask"` 下
     * 应用已经在后台时再次打开走的是 [onNewIntent]，只在 onCreate 里读一次
     * 会漏掉后面每一次。
     */
    private val incomingFile = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as GazeApp).container

        // 「按子文件夹分类」在 1.7.6 改成默认开。老用户升级上来时，如果他们从没动过
        // 这个开关，DataStore 里就没有这个键，会跟着新默认值一起变成「开」——
        // 界面观感突变。这里在打开数据库之前就拿到「是不是老用户」的答案
        // （容器构造时已经取过），有则显式写 false，把变化降到零。
        lifecycleScope.launch {
            runCatching {
                container.settingsRepository.migrateSubfolderDefault(container.installedBefore)
            }
        }

        // 同一套路用在「默认排版」上：1.7.8 把默认从两列改成三列，老用户升级后
        // 不该被改掉排布，所以只要他们从没动过这个设置就显式写回两列。
        lifecycleScope.launch {
            runCatching {
                container.settingsRepository.migrateLayoutDefault(container.installedBefore)
            }
        }

        // 自动备份的检查点：只在**打开应用**时看一眼是否到点。
        //
        // 刻意不做后台常驻 / WorkManager —— 那需要额外的后台权限与电量预算，
        // 而「备份元数据」这件事对时效性没有任何要求，晚几天也完全无害。
        // 判定逻辑（是否关闭、是否到点、保留几份）全在仓库里，这里只负责触发。
        lifecycleScope.launch {
            runCatching { container.backupRepository.runAutoBackupIfDue() }
        }

        incomingUriFrom(intent)?.let { uri ->
            takeReadPermission(intent, uri)
            incomingFile.value = uri
        }

        setContent {
            val settings by container.settingsRepository.settings
                .collectAsStateWithLifecycle(initialValue = GazeSettings())

            // 状态栏 / 导航栏图标的明暗必须跟着**应用**主题走，而不是系统主题。
            // enableEdgeToEdge() 默认按系统深色模式决定，于是「系统深色 + 应用浅色」
            // 会得到一组白色图标压在米白背景上，几乎看不见。
            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }

            GazeTheme(
                themeMode = settings.themeMode,
                themeVariant = settings.themeVariant,
                themeSeed = Color(settings.themeSeed)
            ) {
                GazeRoot(
                    container = container,
                    settings = settings,
                    incomingFile = incomingFile.value,
                    onIncomingFileConsumed = { incomingFile.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingUriFrom(intent)?.let { uri ->
            takeReadPermission(intent, uri)
            incomingFile.value = uri
        }
    }

    /**
     * 音量键在 Activity 这一层截住，交给阅读页（见 [VolumeKeyBridge]）。
     *
     * 放在这里而不是 Compose 的 `onPreviewKeyEvent` 上，是因为那条路要求视图持有焦点：
     * 阅读页控制栏一浮现，里面的滑块、按钮就会把焦点抢走，音量键翻页当场失灵，
     * 而且因为只在「音量键翻页」开关变化时才补一次焦点，它不会自己恢复。
     *
     * 没有阅读页在用时桥里没有处理者，[VolumeKeyBridge.handle] 返回 false，
     * 事件照常往下传 —— 书架、设置页里按音量键仍然是调音量。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (VolumeKeyBridge.handle(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /**
     * 尽量把这份读权限长期留住。
     *
     * 「打开方式」递进来的是一次性授权：进程重启后同一份授权就没了，
     * 书架里那条记录会变成「文件读不出来」。文件管理器如果给了可持久化的
     * 旗标，这里把它钉住；没给（多数情况如此）就安静跳过 —— 此时那条漫画
     * 仍可当场阅读，只是以后可能需要从文件管理器再点一次，或改走「授权文件夹」。
     */
    private fun takeReadPermission(intent: Intent, uri: Uri) {
        val flags = intent.flags
        if (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return
        if (flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * 取 intent 里指向文件的那个 uri。
     *
     * 不做格式校验 —— 能走到这里说明命中的是 manifest 里声明的
     * mime / 扩展名过滤器；具体是备份还是漫画，交给界面层按内容与扩展名分流。
     */
    private fun incomingUriFrom(intent: Intent?): Uri? = when (intent?.action) {
        Intent.ACTION_VIEW -> intent.data
        Intent.ACTION_SEND ->
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        else -> null
    }
}
