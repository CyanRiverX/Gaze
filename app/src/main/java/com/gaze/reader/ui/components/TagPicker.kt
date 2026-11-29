package com.gaze.reader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.gaze.reader.data.db.TagWithCount
import com.gaze.reader.ui.theme.gazeColors

/** 标签面板的两种动作。 */
enum class TagPickMode(val label: String) {
    ADD("添加"),
    REMOVE("移除")
}

/**
 * 标签选择器（增删合一，两栏内容不同）。
 *
 * ## 为什么「添加」和「移除」必须显示不同的列表
 *
 * 旧版本两栏渲染的是同一份 `allTags`，用户只能靠自己记住「这本漫画现在有哪些标签」，
 * 然后手动避开它们 —— 在一个二十个标签的库里，这等于让人凭记忆做差集。
 * 更要命的是它让人分不清「我勾的是要加的还是要删的」，于是不敢点。
 *
 * 现在的规则：
 * - **添加** 只列这组漫画**还没有**（不是每本都有）的标签 —— 已经全有的再点一次毫无意义；
 * - **移除** 只列这组漫画**共有**的标签 —— 只有「每本都有」才谈得上「一起移除」。
 *
 * 单本漫画时，它的「共有标签」就是它自己的标签，两栏正好是「没有的 / 有的」，
 * 也就是问题里说的那个分法；多选时「移除」收敛到交集，不会碰到某本本来就没有的标签。
 *
 * [attachedIds] 就是那个交集：调用方算好传进来，组件不去猜。
 *
 * ## [onImmediate] 与「应用」按钮
 *
 * 批量场景下用户要一次勾好几个再落库，所以有「应用」；
 * 详情页只有一本、看得见结果，点一下就该立刻生效 —— 传 [onImmediate] 就不要按钮了。
 * 两种模式共用同一套外观，用户不必学两遍。
 */
@Composable
fun GazeTagPicker(
    title: String,
    allTags: List<TagWithCount>,
    attachedIds: Set<Long>,
    onDismiss: () -> Unit,
    onApply: (TagPickMode, Set<Long>) -> Unit,
    onCreate: (String, TagPickMode) -> Unit,
    onImmediate: ((TagPickMode, Long) -> Unit)? = null
) {
    var mode by remember { mutableStateOf(TagPickMode.ADD) }
    var selected by remember { mutableStateOf(emptySet<Long>()) }
    var newName by remember { mutableStateOf("") }

    // 分栏的唯一判据：这条标签是不是「这组漫画共有」。
    val candidates = remember(allTags, attachedIds, mode) {
        when (mode) {
            TagPickMode.ADD -> allTags.filter { it.id !in attachedIds }
            TagPickMode.REMOVE -> allTags.filter { it.id in attachedIds }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                // 添加 / 移除 切换
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TagPickMode.entries.forEach { candidate ->
                        val isSelected = candidate == mode
                        val shape = RoundedCornerShape(2.dp)
                        Box(
                            Modifier
                                .clip(shape)
                                .background(if (isSelected) gazeColors.ink else Color.Transparent)
                                .border(
                                    1.dp,
                                    if (isSelected) gazeColors.ink else gazeColors.hairline,
                                    shape
                                )
                                .clickable {
                                    mode = candidate
                                    selected = emptySet()
                                }
                                .padding(horizontal = 14.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = candidate.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.background
                                } else {
                                    gazeColors.ink
                                }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))

                // 分栏说明只在两种情形下有用：列表空空如也时得告诉用户这是**对的**，
                // 不是加载失败；以及列表非空但还值得补一句的时候。
                // 其余情形一律不写 —— 胶囊本身已经说明在管哪一栏，
                // 再多一句解释只是噪音（用户原话：删掉那些字样）。
                val hint = when {
                    candidates.isNotEmpty() ->
                        if (mode == TagPickMode.REMOVE) "这些标签每本都有" else null

                    allTags.isEmpty() -> "还没有标签，在下面输入一个名字就能新建"
                    mode == TagPickMode.ADD -> "所有标签都已经挂上了"
                    else -> null
                }
                if (hint != null) {
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = gazeColors.inkFaint
                    )
                    Spacer(Modifier.height(8.dp))
                }

                if (candidates.isNotEmpty()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .height(240.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        candidates.forEach { tag ->
                            val checked = tag.id in selected
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (onImmediate != null) {
                                            onImmediate(mode, tag.id)
                                        } else {
                                            selected = if (checked) selected - tag.id else selected + tag.id
                                        }
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(Color(tag.color))
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = tag.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${tag.comicCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = gazeColors.inkFaint
                                )
                                Spacer(Modifier.width(10.dp))
                                if (checked) {
                                    Text("✓", color = gazeColors.accent, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text("新建标签") },
                    shape = RoundedCornerShape(4.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row {
                if (newName.isNotBlank()) {
                    TextButton(onClick = {
                        onCreate(newName.trim(), mode)
                        newName = ""
                    }) { Text("新建") }
                }
                if (onImmediate == null) {
                    TextButton(
                        onClick = { onApply(mode, selected) },
                        enabled = selected.isNotEmpty()
                    ) { Text("应用") }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (onImmediate != null) "关闭" else "取消") }
        }
    )
}
