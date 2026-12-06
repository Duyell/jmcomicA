package com.jmcomic.pdfapp.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 更新检查/下载协调器（单例，v1.4.3）。
 *
 * - 启动静默检查：24 小时内最多一次，失败静默忽略；
 * - 设置页手动检查：失败时展示错误；
 * - 下载 APK 到应用私有目录（filesDir/updates，零存储权限），
 *   经 FileProvider 拉起系统安装（原地升级，数据保留）。
 */
object UpdateManager {

    private const val TAG = "JMComicPDF"
    private const val PREFS = "update_prefs"
    private const val KEY_LAST_CHECK = "last_check_time"
    private const val SILENT_INTERVAL_MS = 24 * 60 * 60 * 1000L
    private const val FILE_PROVIDER_AUTHORITY = "com.jmcomic.pdfapp.fileprovider"

    enum class Phase { Idle, Checking, UpToDate, UpdateAvailable, Downloading, Error }

    data class UpdateUiState(
        val phase: Phase = Phase.Idle,
        val release: ReleaseInfo? = null,
        val downloadedBytes: Long = 0,
        val totalBytes: Long = 0,
        val message: String = "",
    )

    private lateinit var appContext: Context
    private var initialized = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    @Volatile
    private var cancelFlag = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 启动静默检查：24h 内最多一次，失败静默。 */
    fun silentCheck() {
        val p = prefs()
        val last = p.getLong(KEY_LAST_CHECK, 0L)
        if (System.currentTimeMillis() - last < SILENT_INTERVAL_MS) return
        p.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        checkNow(silent = true)
    }

    /** 手动检查（设置页）。 */
    fun checkNow(silent: Boolean = false) {
        val cur = _state.value.phase
        if (cur == Phase.Checking || cur == Phase.Downloading) return
        _state.value = UpdateUiState(phase = Phase.Checking)
        scope.launch {
            val result = UpdateChecker.check(currentVersionName())
            Log.d(TAG, "update check result: $result (local=${currentVersionName()})")
            _state.value = when (result) {
                is CheckResult.Found ->
                    UpdateUiState(phase = Phase.UpdateAvailable, release = result.release)
                is CheckResult.UpToDate -> UpdateUiState(phase = Phase.UpToDate)
                is CheckResult.Failed ->
                    if (silent) UpdateUiState(phase = Phase.Idle)
                    else UpdateUiState(
                        phase = Phase.Error,
                        message = "检查失败：${result.message}",
                    )
            }
        }
    }

    /** 用户点"稍后"：回到空闲，保留 release 供设置页重新打开。 */
    fun dismissPrompt() {
        if (_state.value.phase == Phase.UpdateAvailable) {
            _state.value = _state.value.copy(phase = Phase.Idle)
        }
    }

    /** 设置页点击：若已知有新版本，直接重新弹窗（不重新走网络）。 */
    fun reopenPrompt() {
        val s = _state.value
        if (s.release != null && s.phase != Phase.Checking && s.phase != Phase.Downloading) {
            _state.value = s.copy(phase = Phase.UpdateAvailable, message = "")
        } else if (s.phase != Phase.Checking && s.phase != Phase.Downloading) {
            checkNow()
        }
    }

    fun acknowledgeError() {
        if (_state.value.phase == Phase.Error) {
            _state.value = _state.value.copy(phase = Phase.Idle, message = "")
        }
    }

    /** 下载 APK 并拉起系统安装。 */
    fun downloadAndInstall() {
        val release = _state.value.release ?: return
        if (_state.value.phase == Phase.Downloading) return
        _state.value = UpdateUiState(phase = Phase.Downloading, release = release)
        scope.launch {
            try {
                val apkFile = ensureApkDownloaded(release) { done, total ->
                    _state.value = UpdateUiState(
                        phase = Phase.Downloading,
                        release = release,
                        downloadedBytes = done,
                        totalBytes = total,
                    )
                }
                if (!canInstall()) {
                    // 引导用户到系统设置开启"允许安装未知应用"，APK 已就绪
                    openUnknownSourcesSettings()
                    _state.value = UpdateUiState(
                        phase = Phase.UpdateAvailable,
                        release = release,
                        message = "已下载完成，请在系统设置中允许本应用安装应用，然后再次点击下载更新",
                    )
                    return@launch
                }
                installApk(apkFile)
                _state.value = UpdateUiState(phase = Phase.Idle, release = release)
            } catch (e: InterruptedException) {
                // 用户取消：回到"发现新版本"弹窗
                _state.value = UpdateUiState(
                    phase = Phase.UpdateAvailable,
                    release = release,
                    message = "已取消下载",
                )
            } catch (e: Exception) {
                Log.e(TAG, "download update failed", e)
                _state.value = UpdateUiState(
                    phase = Phase.Error,
                    release = release,
                    message = "下载失败：${e.message ?: "网络错误"}",
                )
            }
        }
    }

    /** 取消正在进行的下载。 */
    fun cancelDownload() {
        cancelFlag = true
    }

    /** 用系统浏览器打开 Release 页面（下载失败的降级路径）。 */
    fun openReleasePage() {
        val release = _state.value.release ?: return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(release.releasePageUrl))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        }
    }

    // ── 内部 ──────────────────────────────────────────────

    private fun currentVersionName(): String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrDefault("0")

    private val apkDir: File get() = File(appContext.filesDir, "updates").apply { mkdirs() }

    private fun apkFileFor(version: String) = File(apkDir, "JMComicPdf-v$version.apk")

    /** 已有同版本 APK 则直接复用，否则下载（带进度回调与取消支持）。 */
    private suspend fun ensureApkDownloaded(
        release: ReleaseInfo,
        onProgress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val target = apkFileFor(release.version)
        if (target.exists() && target.length() > 0) {
            onProgress(target.length(), target.length())
            return@withContext target
        }
        // 清理旧版本 APK
        apkDir.listFiles()?.forEach { if (it != target) it.delete() }

        // 双源下载：首选源失败自动回退备用源（OSS ↔ GitHub）
        val urls = listOf(release.apkUrl, release.fallbackApkUrl)
            .filter { it.isNotBlank() }
            .distinct()
        var lastError: Exception? = null
        for (url in urls) {
            if (cancelFlag) throw InterruptedException("用户取消")
            try {
                Log.d(TAG, "downloading update from: $url")
                // OSS 源是 zip 容器（绕开阿里云 APK 分发限制）：先下 zip 再解压出 APK
                if (url.trimEnd('/').endsWith(".zip")) {
                    val zipFile = File(apkDir, target.name + ".zip")
                    downloadToFile(url, zipFile, onProgress)
                    extractApkFromZip(zipFile, target)
                    zipFile.delete()
                    return@withContext target
                }
                return@withContext downloadToFile(url, target, onProgress)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "update download source failed: $url (${e.message})")
                // 删除可能残留的临时文件（.tmp / .zip / .zip.tmp），换下一个源重试
                apkDir.listFiles()?.filter {
                    it.name.startsWith(target.name) &&
                        (it.name.endsWith(".tmp") || it.name.endsWith(".zip"))
                }?.forEach { it.delete() }
            }
        }
        throw lastError ?: Exception("没有可用的下载源")
    }

    /** 从 zip 容器中解出内部 APK 到目标路径。 */
    private fun extractApkFromZip(zipFile: File, target: File) {
        java.util.zip.ZipFile(zipFile).use { zip ->
            val entry = zip.entries().asSequence()
                .firstOrNull { !it.isDirectory && it.name.endsWith(".apk") }
                ?: throw Exception("zip 中未找到 APK")
            zip.getInputStream(entry).use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out) }
            }
        }
    }

    /** 单源下载：流式写入临时文件，成功后改名（支持取消与进度回调）。 */
    private fun downloadToFile(
        urlStr: String,
        target: File,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "JMComicPdf-Updater")
            conn.instanceFollowRedirects = true
            val total = conn.contentLengthLong
            cancelFlag = false
            val tmp = File(apkDir, target.name + ".tmp")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = -512L * 1024
                    while (true) {
                        if (cancelFlag) throw InterruptedException("用户取消")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        // 每 512KB 上报一次进度，避免过多重组
                        if (done - lastReport >= 512L * 1024) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                    onProgress(done, total)
                }
            }
            if (cancelFlag) throw InterruptedException("用户取消")
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return target
        } finally {
            conn.disconnect()
        }
    }

    private fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < 26 || appContext.packageManager.canRequestPackageInstalls()

    private fun openUnknownSourcesSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${appContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }
    }

    private fun installApk(apkFile: File) {
        val uri = FileProvider.getUriForFile(appContext, FILE_PROVIDER_AUTHORITY, apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
    }
}
