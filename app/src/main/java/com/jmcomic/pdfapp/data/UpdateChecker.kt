package com.jmcomic.pdfapp.data

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内检查更新（v1.4.3 引入，v1.5.0 起双源）。
 *
 * 双源策略（解决国内直连 GitHub 困难）：
 * 1. OSS 镜像优先 —— bucket 公共读，发布时上传 latest.json 与 APK，
 *    格式与 GitHub Release 响应兼容（tag_name/body/assets）；
 * 2. GitHub API 兜底 —— OSS 不可达（未上传/网络故障）时回退，
 *    对海外或可访问 GitHub 的用户生效。
 *
 * APK 下载同样双源：ReleaseInfo.apkUrl 为首选，fallbackApkUrl 为备用。
 * 约定：tag 永远等于 versionName 加 v 前缀（如 v1.4.9 ↔ 1.4.9）。
 */

/** 最新版本信息。 */
data class ReleaseInfo(
    val version: String,          // 不带 v 前缀，如 "1.4.9"
    val tag: String,              // 原始 tag，如 "v1.4.9"
    val notes: String,            // Release 正文（中文 release notes）
    val apkUrl: String,           // 首选 APK 下载源
    val fallbackApkUrl: String,   // 备用 APK 下载源（可为空）
    val releasePageUrl: String,   // 浏览器打开的 Release 页面
    val source: String,           // 版本信息来源："oss" / "github"（日志用）
)

/** 检查结果。 */
sealed class CheckResult {
    data class Found(val release: ReleaseInfo) : CheckResult()
    object UpToDate : CheckResult()
    data class Failed(val message: String) : CheckResult()
}

object UpdateChecker {

    private const val TAG = "JMComicPDF"

    // OSS 镜像（华北2 北京，公共读）：huangyucheng-jmcomicapp-realease-apk
    private const val OSS_BASE =
        "https://huangyucheng-jmcomicapp-realease-apk.oss-cn-beijing.aliyuncs.com"
    private const val OSS_LATEST_URL = "$OSS_BASE/latest.json"

    private const val API_URL =
        "https://api.github.com/repos/Duyell/jmcomicA/releases/latest"
    private const val GITHUB_RELEASE_PAGE = "https://github.com/Duyell/jmcomicA/releases"

    fun check(currentVersion: String, timeoutMs: Int = 15_000): CheckResult {
        // 1) OSS 镜像优先（国内可达；404/网络失败都会返回 null → 走回退）
        val ossBody = fetchJson(OSS_LATEST_URL, timeoutMs)
        if (ossBody != null) {
            val result = parseReleaseJson(ossBody, currentVersion, "oss")
            if (result != null) {
                Log.d(TAG, "update check via OSS: $result")
                return result
            }
        }
        // 2) GitHub API 兜底
        val ghBody = fetchJson(API_URL, timeoutMs)
        if (ghBody != null) {
            val result = parseReleaseJson(ghBody, currentVersion, "github")
            if (result != null) {
                Log.d(TAG, "update check via GitHub API: $result")
                return result
            }
        }
        Log.d(TAG, "update check failed: both OSS and GitHub unreachable")
        return CheckResult.Failed("无法连接更新源（OSS 与 GitHub 均不可达）")
    }

    /** 下载 GET 返回字符串；任何异常/非 200 返回 null（由调用方回退）。 */
    private fun fetchJson(urlStr: String, timeoutMs: Int): String? {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "JMComicPdf-Updater")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) {
                Log.d(TAG, "update source HTTP ${conn.responseCode}: $urlStr")
                null
            } else {
                conn.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (e: Exception) {
            Log.d(TAG, "update source fetch failed: $urlStr (${e.message})")
            null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 解析 Release JSON（OSS latest.json 与 GitHub Release 响应同构）：
     * {tag_name, body, prerelease, draft, assets:[{name, browser_download_url}]}
     */
    private fun parseReleaseJson(
        body: String,
        currentVersion: String,
        source: String,
    ): CheckResult? {
        return try {
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "")
            // 双保险过滤 prerelease/draft
            if (json.optBoolean("prerelease", false) || json.optBoolean("draft", false)) {
                return CheckResult.UpToDate
            }
            val version = tag.removePrefix("v").trim()
            if (version.isEmpty() || !isNewer(version, currentVersion)) {
                return CheckResult.UpToDate
            }

            val assets = json.optJSONArray("assets")
            var assetUrl = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name", "").endsWith(".apk")) {
                        assetUrl = asset.optString("browser_download_url", "")
                        break
                    }
                }
            }
            if (assetUrl.isEmpty() && source == "github") {
                return CheckResult.UpToDate  // GitHub 无 APK 资产：不提示更新
            }

            // 阿里云禁止 OSS 默认域名分发 APK（ApkDownloadForbidden，内容嗅探），
            // OSS 上以 zip 容器存储；App 下载后解压出 APK 再安装。
            val ossApkUrl = "$OSS_BASE/JMComicPdf-v$version.zip"
            val githubApkUrl =
                "https://github.com/Duyell/jmcomicA/releases/download/$tag/JMComicPdf-v$version.apk"

            val (primary, fallback) = if (source == "oss") {
                assetUrl.ifBlank { ossApkUrl } to githubApkUrl
            } else {
                assetUrl to ossApkUrl
            }

            CheckResult.Found(
                ReleaseInfo(
                    version = version,
                    tag = tag,
                    notes = json.optString("body", ""),
                    apkUrl = primary,
                    fallbackApkUrl = fallback,
                    releasePageUrl = "$GITHUB_RELEASE_PAGE/tag/$tag",
                    source = source,
                )
            )
        } catch (e: Exception) {
            Log.d(TAG, "parse release json failed (source=$source): ${e.message}")
            null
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
