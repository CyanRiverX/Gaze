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
 * 标签选择器。
 *
 * ## 两栏列的是不同的东西
 *
 * - **添加** 只列这组漫画**还没有**的标签 —— 已经全有的再列一遍毫无意义；
 * - **移除** 只列这组漫画**共有**的标签 —— 只有「每本都有」才谈得上「一起移除」。
 *
 * 单本漫画时「共有标签」就是它自己的标签，两栏正好是「没有的 / 有的」；
 * 多选时「移除」收敛到交集，不会碰到某本本来就没有的标签。
 *
 * [attachedIds] 就是那个交集：调用方算好传进来，组件不去猜。
 *
 * ## 勾选 = 挂着的状态，而不是「勾了就删」
 *
 * 早先「移除」栏是点一下当场就删掉的，手指一滑就把标签弄丢了。
 * 现在「移除」栏里所有标签**默认带勾**（勾 = 这本漫画仍然挂着它），
 * 点一下只是取消勾 —— 行还在，标签没动，用户能看清自己干了什么、
 * 也能再点回来。真正的增删发生在按「应用」的时候，一次算清差集。
 *
 * 这样两栏共用同一套心智：**勾着 = 挂着**。用户不需要记「这一栏的勾是加还是删」。
 *
 * @param onApply 提交时回调 (要添加的, 要移除的)。两边都为空时不会触发。
 * @param onCommitLabel 确认按钮文案。批量场景用「应用」，详情页用「完成」。
 */
@Composable
fun GazeTagPicker(
    title: String,
    allTags: List<TagWithCount>,
    attachedIds: Set<Long>,
    onDismiss: () -> Unit,
    onApply: (added: Set<Long>, removed: Set<Long>) -> Unit,
    onCreate: (String, TagPickMode) -> Unit,
    onCommitLabel: String = "应用"
) {
    var mode by remember { mutableStateOf(TagPickMode.ADD) }
    var newName by remember { mutableStateOf("") }

    // 用户心里的「现在挂着哪些标签」。所有勾选都读它，提交时再和 attachedIds 求差集。
    var working by remember(attachedIds) { mutableStateOf(attachedIds) }

    // 两栏的**成员**固定不变，只有勾选状态跟着 working 走。
    //
    // 关于「移除」栏为什么不按 working 过滤：用户取消勾选之后那一条必须还在，
    // 否则它会在手指底下当场消失，用户既没法反悔也不知道刚才点中了什么。
    val addCandidates = remember(allTags, attachedIds) { allTags.filter { it.id !in attachedIds } }
    val removeCandidates = remember(allTags, attachedIds) { allTags.filter { it.id in attachedIds } }
    val candidates = if (mode == TagPickMode.ADD) addCandidates else removeCandidates

    val added = working - attachedIds
    val removed = attachedIds - working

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
                                .clickable { mode = candidate }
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

                if (candidates.isNotEmpty()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .height(240.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        candidates.forEach { tag ->
                            val checked = tag.id in working
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        working = if (checked) working - tag.id else working + tag.id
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
                                    Text(
                                        text = "✓",
                                        color = gazeColors.accent,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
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
                TextButton(
                    onClick = { onApply(added, removed) },
                    enabled = added.isNotEmpty() || removed.isNotEmpty()
                ) { Text(onCommitLabel) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
