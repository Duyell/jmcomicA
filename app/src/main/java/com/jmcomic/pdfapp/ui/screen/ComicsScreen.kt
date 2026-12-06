package com.jmcomic.pdfapp.ui.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Deselect
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jmcomic.pdfapp.model.ComicGroup
import com.jmcomic.pdfapp.model.DownloadRecord
import com.jmcomic.pdfapp.ui.components.CoverImage
import com.jmcomic.pdfapp.ui.theme.AppTheme
import com.jmcomic.pdfapp.ui.theme.LocalComponentAlpha
import com.jmcomic.pdfapp.viewmodel.SettingsViewModel

/**
 * 漫画 tab：已下载漫画管理（分组列表 + 搜索 + 删除）。
 *
 * v1.4.10: 新增批量选择模式 —— 搜索栏右侧「清单」图标进入，可勾选整部
 * 漫画或展开后逐章勾选（勾整部后取消个别章节 = 排除），底部操作条
 * 全选/取消全选 + 批量删除。
 */
@Composable
fun ComicsScreen(
    viewModel: SettingsViewModel,
    onOpenPdf: (String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme

    // 待确认删除的漫画（先弹二次确认框）
    var pendingDelete by remember { mutableStateOf<ComicGroup?>(null) }

    // ── 批量选择模式状态 ──
    var selectMode by remember { mutableStateOf(false) }
    var selectedGroups by remember { mutableStateOf(emptySet<String>()) }     // albumId
    var selectedChapters by remember { mutableStateOf(emptySet<String>()) }   // pdfPath
    var pendingBatchConfirm by remember { mutableStateOf(false) }

    fun clearSelection() {
        selectedGroups = emptySet()
        selectedChapters = emptySet()
    }
    fun exitSelectMode() {
        selectMode = false
        clearSelection()
    }
    fun toggleGroupSelect(group: ComicGroup) {
        val paths = group.chapters.map { it.pdfPath }.toSet()
        if (group.albumId in selectedGroups) {
            selectedGroups = selectedGroups - group.albumId
            selectedChapters = selectedChapters - paths
        } else {
            selectedGroups = selectedGroups + group.albumId
            selectedChapters = selectedChapters + paths
        }
    }
    fun toggleChapterSelect(group: ComicGroup, record: DownloadRecord) {
        // 勾选/取消单章时，该漫画不再是「整部选中」
        selectedGroups = selectedGroups - group.albumId
        selectedChapters = if (record.pdfPath in selectedChapters) {
            selectedChapters - record.pdfPath
        } else {
            selectedChapters + record.pdfPath
        }
    }

    // ── 有效选择集（整部选中 → 展开为其全部章节）与统计 ──
    val allGroups = uiState.groups
    val effectiveChapterPaths = remember(selectedGroups, selectedChapters, allGroups) {
        val s = selectedChapters.toMutableSet()
        for (g in allGroups) if (g.albumId in selectedGroups) for (r in g.chapters) s.add(r.pdfPath)
        s
    }
    val selectedSize = remember(effectiveChapterPaths, allGroups) {
        allGroups.sumOf { g -> g.chapters.sumOf { r -> if (r.pdfPath in effectiveChapterPaths) r.fileSize else 0L } }
    }
    val fullComicCount = remember(effectiveChapterPaths, allGroups) {
        allGroups.count { g -> g.chapters.isNotEmpty() && g.chapters.all { it.pdfPath in effectiveChapterPaths } }
    }
    val allFilteredSelected = uiState.filteredGroups.isNotEmpty() &&
        uiState.filteredGroups.all { g ->
            g.albumId in selectedGroups ||
                (g.chapters.isNotEmpty() && g.chapters.all { it.pdfPath in effectiveChapterPaths })
        }
    // 注意：此函数以 lambda 形式传入子组件，Compose 可能复用旧 lambda 实例，
    // 函数体内绝不能依赖组合期捕获的 val（如 allFilteredSelected 会冻结为
    // 旧值），必须全部实时读取委托状态（selectedGroups/selectedChapters/uiState）。
    fun toggleSelectAll() {
        val groups = uiState.filteredGroups
        val allSel = groups.isNotEmpty() && groups.all { g ->
            g.chapters.isNotEmpty() && g.chapters.all { r ->
                r.pdfPath in selectedChapters || g.albumId in selectedGroups
            }
        }
        if (allSel) {
            clearSelection()
        } else {
            selectedGroups = selectedGroups + groups.map { it.albumId }
            selectedChapters = selectedChapters +
                groups.flatMap { g -> g.chapters.map { it.pdfPath } }
        }
    }

    Box(
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // ── Search bar（顶置，取代原"下载管理"标题）──
            val focusManager = LocalFocusManager.current
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = viewModel::onSearchQueryChanged,
                placeholder = { Text("搜索漫画ID或标题...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 36.dp, bottom = 8.dp),
                leadingIcon = {
                    Icon(Icons.Rounded.Search, contentDescription = null,
                        tint = scheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (uiState.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { viewModel.onSearchQueryChanged("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "清空搜索",
                                    tint = scheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                            }
                        }
                        IconButton(onClick = {
                            if (selectMode) exitSelectMode() else selectMode = true
                        }) {
                            Icon(
                                Icons.Rounded.Checklist,
                                contentDescription = if (selectMode) "退出批量管理" else "批量管理",
                                tint = if (selectMode) scheme.primary else scheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = scheme.onSurface,
                    unfocusedTextColor = scheme.onSurface,
                    cursorColor = scheme.primary,
                    focusedBorderColor = scheme.primary,
                    unfocusedBorderColor = scheme.outlineVariant,
                    focusedContainerColor = scheme.surfaceContainerLow.copy(
                        alpha = LocalComponentAlpha.current
                    ),
                    unfocusedContainerColor = scheme.surfaceContainerLow.copy(
                        alpha = LocalComponentAlpha.current
                    ),
                ),
                shape = RoundedCornerShape(12.dp)
            )

            // ── Count ──
            val totalChapters = uiState.filteredGroups.sumOf { it.chapters.size }
            Text(
                if (uiState.searchQuery.isNotBlank())
                    "${uiState.filteredGroups.size} 部漫画 · $totalChapters 章"
                else "${uiState.filteredGroups.size} 部漫画 · $totalChapters 章",
                color = scheme.onSurfaceVariant.copy(alpha = 0.6f),
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 4.dp)
            )

            // ── List ──
            if (uiState.filteredGroups.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.CollectionsBookmark, contentDescription = null,
                            tint = scheme.onSurfaceVariant.copy(alpha = 0.3f), modifier = Modifier.size(64.dp))
                        Spacer(Modifier.height(16.dp))
                        Text(
                            if (uiState.searchQuery.isNotBlank()) "未找到匹配的下载记录"
                            else "暂无下载记录",
                            color = scheme.onSurfaceVariant.copy(alpha = 0.5f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    itemsIndexed(
                        items = uiState.filteredGroups,
                        key = { _, group -> group.albumId }
                    ) { _, group ->
                        ComicGroupCard(
                            group = group,
                            formatSize = viewModel::formatSize,
                            formatTime = viewModel::formatTime,
                            selectMode = selectMode,
                            selectedPaths = effectiveChapterPaths,
                            onToggle = { viewModel.toggleGroup(group.albumId) },
                            onToggleGroupSelect = { toggleGroupSelect(group) },
                            onToggleChapter = { toggleChapterSelect(group, it) },
                            onOpenPdf = onOpenPdf,
                            onDeleteChapter = viewModel::deleteChapter,
                            onDeleteComic = { pendingDelete = group },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    // 批量操作条悬浮于底部时多留空隙，避免遮挡最后一项
                    item { Spacer(Modifier.height(if (selectMode) 120.dp else 80.dp)) }
                }
            }

            // ── 删除整部漫画二次确认 ──
            pendingDelete?.let { group ->
                AlertDialog(
                    onDismissRequest = { pendingDelete = null },
                    containerColor = scheme.surface,
                    titleContentColor = scheme.onSurface,
                    textContentColor = scheme.onSurfaceVariant,
                    title = { Text("删除整部漫画？") },
                    text = {
                        Text(
                            "将删除《${group.albumTitle.ifBlank { "JM${group.albumId}" }}》" +
                                "的全部 ${group.chapters.size} 章 PDF，且无法恢复。"
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            viewModel.deleteComic(group.albumId)
                            pendingDelete = null
                        }) {
                            Text("删除", color = scheme.error, fontWeight = FontWeight.Bold)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingDelete = null }) {
                            Text("取消", color = scheme.onSurfaceVariant)
                        }
                    },
                )
            }

            // ── 批量删除二次确认 ──
            if (pendingBatchConfirm) {
                AlertDialog(
                    onDismissRequest = { pendingBatchConfirm = false },
                    containerColor = scheme.surface,
                    titleContentColor = scheme.onSurface,
                    textContentColor = scheme.onSurfaceVariant,
                    title = { Text("批量删除？") },
                    text = {
                        Text(
                            "将删除 $fullComicCount 部漫画、共 ${effectiveChapterPaths.size} 章" +
                                "（${viewModel.formatSize(selectedSize)}），且无法恢复。"
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            viewModel.batchDelete(selectedGroups, selectedChapters)
                            pendingBatchConfirm = false
                            exitSelectMode()
                        }) {
                            Text("删除", color = scheme.error, fontWeight = FontWeight.Bold)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingBatchConfirm = false }) {
                            Text("取消", color = scheme.onSurfaceVariant)
                        }
                    },
                )
            }
        }

        // ── 批量操作条（选择模式下悬浮于底部）──
        AnimatedVisibility(
            visible = selectMode,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut()
        ) {
            BatchActionBar(
                allSelected = allFilteredSelected,
                selectedCount = effectiveChapterPaths.size,
                selectedSizeText = viewModel.formatSize(selectedSize),
                onToggleSelectAll = { toggleSelectAll() },
                onDelete = { pendingBatchConfirm = true },
            )
        }
    }
}

/** 底部悬浮批量操作条：全选/取消全选 · 已选统计 · 删除。 */
@Composable
private fun BatchActionBar(
    allSelected: Boolean,
    selectedCount: Int,
    selectedSizeText: String,
    onToggleSelectAll: () -> Unit,
    onDelete: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val barShape = RoundedCornerShape(18.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .shadow(
                elevation = 12.dp,
                shape = barShape,
                spotColor = Color.Black.copy(alpha = 0.25f),
                ambientColor = Color.Black.copy(alpha = 0.25f),
            )
            .clip(barShape)
            .background(scheme.surface.copy(alpha = LocalComponentAlpha.current))
            .border(1.dp, scheme.outlineVariant.copy(alpha = 0.55f), barShape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onToggleSelectAll) {
            Icon(
                if (allSelected) Icons.Rounded.Deselect else Icons.Rounded.SelectAll,
                contentDescription = null,
                tint = scheme.onSurface,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(if (allSelected) "取消全选" else "全选", color = scheme.onSurface)
        }
        Text(
            "已选 $selectedCount 章 · $selectedSizeText",
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium
        )
        Button(
            onClick = onDelete,
            enabled = selectedCount > 0,
            colors = ButtonDefaults.buttonColors(
                containerColor = scheme.error,
                disabledContainerColor = scheme.error.copy(alpha = 0.3f)
            ),
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Icon(Icons.Rounded.DeleteSweep, contentDescription = null,
                tint = Color.White, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("删除", color = Color.White, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ComicGroupCard(
    group: ComicGroup,
    formatSize: (Long) -> String,
    formatTime: (Long) -> String,
    selectMode: Boolean,
    selectedPaths: Set<String>,
    onToggle: () -> Unit,
    onToggleGroupSelect: () -> Unit,
    onToggleChapter: (DownloadRecord) -> Unit,
    onOpenPdf: (String) -> Unit,
    onDeleteChapter: (String) -> Unit,
    onDeleteComic: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(18.dp)
    val groupSelected = group.chapters.isNotEmpty() &&
        group.chapters.all { it.pdfPath in selectedPaths }
    Column(
        modifier = Modifier.fillMaxWidth()
            .shadow(
                elevation = 5.dp,
                shape = cardShape,
                spotColor = Color.Black.copy(alpha = 0.07f),
                ambientColor = Color.Black.copy(alpha = 0.07f),
            )
            .clip(cardShape)
            .background(scheme.surface.copy(alpha = LocalComponentAlpha.current))
            .border(1.dp, scheme.outlineVariant.copy(alpha = 0.55f), cardShape)
    ) {
        // ── Comic header (always visible) ──
        Row(
            modifier = Modifier.fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(start = 8.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectMode) {
                Checkbox(
                    checked = groupSelected,
                    onCheckedChange = { onToggleGroupSelect() },
                    colors = CheckboxDefaults.colors(checkedColor = scheme.primary),
                )
                Spacer(Modifier.width(4.dp))
            }
            // 封面缩略图（缺失时渐变占位）
            CoverImage(
                albumId = group.albumId,
                title = group.albumTitle,
                modifier = Modifier.size(width = 50.dp, height = 68.dp),
                shape = RoundedCornerShape(10.dp),
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.albumTitle.ifBlank { "JM${group.albumId}" },
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "JM${group.albumId}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${group.chapters.size} 章",
                        color = scheme.primary,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(scheme.primary.copy(alpha = 0.10f))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            if (!selectMode) {
                IconButton(onClick = onDeleteComic) {
                    Icon(Icons.Rounded.DeleteForever, contentDescription = "删除全部",
                        tint = scheme.error.copy(alpha = 0.55f), modifier = Modifier.size(20.dp))
                }
            }
            Icon(
                if (group.expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }

        // ── Chapter list (expandable) ──
        AnimatedVisibility(
            visible = group.expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column {
                for (record in group.chapters) {
                    ChapterRow(
                        record = record,
                        formatSize = formatSize,
                        formatTime = formatTime,
                        selectMode = selectMode,
                        checked = record.pdfPath in selectedPaths,
                        onCheckChange = { onToggleChapter(record) },
                        onOpen = { onOpenPdf(record.pdfPath) },
                        onDelete = { onDeleteChapter(record.pdfPath) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChapterRow(
    record: DownloadRecord,
    formatSize: (Long) -> String,
    formatTime: (Long) -> String,
    selectMode: Boolean,
    checked: Boolean,
    onCheckChange: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val success = AppTheme.colors.success
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(scheme.surfaceContainerLow)
            .padding(start = if (selectMode) 4.dp else 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selectMode) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onCheckChange() },
                colors = CheckboxDefaults.colors(checkedColor = scheme.primary),
            )
            Spacer(Modifier.width(4.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = record.chapterTitle,
                color = scheme.onSurface,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(formatTime(record.downloadTime),
                    color = scheme.onSurfaceVariant.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.labelSmall)
                Text(formatSize(record.fileSize),
                    color = scheme.onSurfaceVariant.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
        if (!selectMode) {
            Button(
                onClick = onOpen,
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = success),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null,
                    tint = Color.White, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
                Text("查看", color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除",
                    tint = scheme.error.copy(alpha = 0.55f), modifier = Modifier.size(18.dp))
            }
        }
    }
}
