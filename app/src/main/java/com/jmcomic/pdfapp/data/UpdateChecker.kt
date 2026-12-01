package com.jmcomic.pdfapp.data

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内检查更新（v1.4.3）。
 *
 * 通过 GitHub 公开 API 查询最新 Release（免 token，60 次/小时/IP，
 * 对几十人规模绰绰有余）。约定：tag 永远等于 versionName 加 v 前缀
 * （如 v1.4.3 ↔ 1.4.3），比较按点拆数字。
 */

/** 最新版本信息。 */
data class ReleaseInfo(
    val version: String,   // 不带 v 前缀，如 "1.4.3"
    val tag: String,       // 原始 tag，如 "v1.4.3"
    val notes: String,     // Release 正文（中文 release notes）
    val apkUrl: String,    // APK 直链（browser_download_url）
)

/** 检查结果。 */
sealed class CheckResult {
    data class Found(val release: ReleaseInfo) : CheckResult()
    object UpToDate : CheckResult()
    data class Failed(val message: String) : CheckResult()
}

object UpdateChecker {

    private const val API_URL =
        "https://api.github.com/repos/Duyell/jmcomicA/releases/latest"

    fun check(currentVersion: String, timeoutMs: Int = 15_000): CheckResult {
        val conn = URL(API_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "JMComicPdf-Updater")
            conn.setRequestProperty("Accept", "application/vnd.github+json")

            if (conn.responseCode != 200) {
                return CheckResult.Failed("HTTP ${conn.responseCode}")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)

            val tag = json.optString("tag_name", "")
            // releases/latest 不会返回 prerelease/draft，双保险过滤
            if (json.optBoolean("prerelease", false) || json.optBoolean("draft", false)) {
                return CheckResult.UpToDate
            }
            val version = tag.removePrefix("v").trim()
            if (version.isEmpty() || !isNewer(version, currentVersion)) {
                return CheckResult.UpToDate
            }

            val assets = json.optJSONArray("assets") ?: return CheckResult.UpToDate
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name", "").endsWith(".apk")) {
                    apkUrl = asset.optString("browser_download_url", "")
                    break
                }
            }
            if (apkUrl.isEmpty()) return CheckResult.UpToDate

            return CheckResult.Found(
                ReleaseInfo(
                    version = version,
                    tag = tag,
                    notes = json.optString("body", ""),
                    apkUrl = apkUrl,
                )
            )
        } catch (e: Exception) {
            return CheckResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    /** 按点拆数字比较版本（缺失段按 0 处理），如 1.4.10 > 1.4.2。 */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split(".").map { it.trim().toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.trim().toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }
}
