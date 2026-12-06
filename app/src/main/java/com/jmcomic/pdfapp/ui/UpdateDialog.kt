package com.jmcomic.pdfapp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jmcomic.pdfapp.data.ReleaseInfo
import com.jmcomic.pdfapp.viewmodel.formatBytes

/**
 * 更新相关弹窗（v1.4.3，v1.4.4 起正文用轻量 markdown 渲染）：
 * - UpdateAvailableDialog：发现新版本，Release 中文正文格式化展示；
 * - DownloadingDialog：APK 下载进度（可取消）。
 */
@Composable
fun UpdateAvailableDialog(
    release: ReleaseInfo,
    hint: String,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
    onOpenInBrowser: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val blocks = parseReleaseNotes(release.notes)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = scheme.surface,
        titleContentColor = scheme.onSurface,
        textContentColor = scheme.onSurfaceVariant,
        title = { Text("发现新版本 v${release.version}", fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                if (blocks.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        blocks.forEach { block ->
                            when (block) {
                                is NotesBlock.Heading -> {
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        block.text,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                }
                                is NotesBlock.Bullet -> {
                                    Row(modifier = Modifier.padding(start = 4.dp, top = 2.dp)) {
                                        Text(
                                            "• ",
                                            color = scheme.primary,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Text(
                                            block.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                                is NotesBlock.Paragraph -> {
                                    Text(
                                        block.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                if (hint.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        hint,
                        color = scheme.error,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                if (onOpenInBrowser != null) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onOpenInBrowser) {
                        Text(
                            "无法下载？用浏览器打开 Release 页",
                            color = scheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDownload) { Text("下载更新") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("稍后") }
        },
    )
}

@Composable
fun DownloadingDialog(
    downloaded: Long,
    total: Long,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = {},
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text("下载更新中...", fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                if (total > 0) {
                    LinearProgressIndicator(
                        progress = { (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "${formatBytes(downloaded)} / ${formatBytes(total)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) { Text("取消") }
        },
    )
}

@Composable
fun UpdateErrorDialog(
    message: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text("检查更新失败", fontWeight = FontWeight.SemiBold) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("知道了") }
        },
    )
}
