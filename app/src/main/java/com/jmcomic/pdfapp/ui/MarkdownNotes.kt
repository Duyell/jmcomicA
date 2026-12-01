package com.jmcomic.pdfapp.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

/**
 * Release 正文的轻量 markdown 解析（v1.4.4）。
 *
 * 更新弹窗此前直接把 GitHub Release 正文当纯文本展示，
 * `##`/`**`/`-` 等标记原样裸露很难看。这里解析我们自己
 * 写 release notes 用到的标记子集，渲染成带格式的文本块：
 *
 *   ## 标题        → 标题块（加大加粗）
 *   - 列表项       → 圆点列表块
 *   **加粗**       → 行内加粗
 *   [文字](链接)   → 只保留文字
 *   `代码`         → 去反引号
 */

sealed class NotesBlock {
    data class Heading(val text: AnnotatedString) : NotesBlock()
    data class Bullet(val text: AnnotatedString) : NotesBlock()
    data class Paragraph(val text: AnnotatedString) : NotesBlock()
}

/** 去掉行内 markdown 标记（反引号、链接语法），保留加粗分隔符供后续处理。 */
private fun stripInlineMd(s: String): String {
    var t = s.replace("`", "")
    t = Regex("""\[([^\]]+)\]\([^)]*\)""").replace(t) { m -> m.groupValues[1] }
    return t
}

/** 把 `**加粗**` 片段渲染为粗体 AnnotatedString。 */
private fun buildInline(text: String): AnnotatedString = buildAnnotatedString {
    val parts = text.split("**")
    parts.forEachIndexed { i, part ->
        if (part.isEmpty()) return@forEachIndexed
        if (i % 2 == 1) {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(part) }
        } else {
            append(part)
        }
    }
}

/** 解析 Release 正文为文本块列表。 */
fun parseReleaseNotes(markdown: String): List<NotesBlock> {
    if (markdown.isBlank()) return emptyList()
    val blocks = mutableListOf<NotesBlock>()
    for (rawLine in markdown.split('\n')) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        when {
            line.startsWith("## ") -> {
                val title = stripInlineMd(line.removePrefix("## ").trim())
                blocks.add(NotesBlock.Heading(buildInline(title)))
            }
            line.startsWith("# ") -> {
                val title = stripInlineMd(line.removePrefix("# ").trim())
                blocks.add(NotesBlock.Heading(buildInline(title)))
            }
            line.startsWith("- ") -> {
                val item = stripInlineMd(line.removePrefix("- ").trim())
                blocks.add(NotesBlock.Bullet(buildInline(item)))
            }
            line.startsWith("* ") -> {
                val item = stripInlineMd(line.removePrefix("* ").trim())
                blocks.add(NotesBlock.Bullet(buildInline(item)))
            }
            line == "---" -> continue
            else -> {
                val text = stripInlineMd(line)
                blocks.add(NotesBlock.Paragraph(buildInline(text)))
            }
        }
    }
    return blocks
}
