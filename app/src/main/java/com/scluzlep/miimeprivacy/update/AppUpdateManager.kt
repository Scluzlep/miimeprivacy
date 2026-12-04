package com.scluzlep.miimeprivacy.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.scluzlep.miimeprivacy.config.ConfigContract
import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.ui.viewmodel.InstalledImeInfo
import com.scluzlep.miimeprivacy.xposed.FastPathBundleCodec
import com.scluzlep.miimeprivacy.xposed.FastPathManifest
import com.scluzlep.miimeprivacy.xposed.FastPathManifestEntry
import com.scluzlep.miimeprivacy.xposed.FastPathTargetBundle
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class UpdateMirrorPreset(val id: String, val label: String, val prefix: String) {
    DIRECT("direct", "GitHub 直连", ""),
    GHPROXY_NET("ghproxy_net", "ghproxy.net", "https://ghproxy.net/"),
    GHFAST_TOP("ghfast_top", "ghfast.top", "https://ghfast.top/")
}

data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int
) : Comparable<SemanticVersion> {
    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }
}

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val versionCode: Int,
    val semanticVersion: SemanticVersion,
    val notes: String,
    val publishedAt: String,
    val apkName: String,
    val apkUrl: String,
    val shaSumsUrl: String?
)

data class AppUpdateCheckResult(
    val currentVersionName: String,
    val currentVersionCode: Int,
    val latestRelease: AppReleaseInfo?,
    val hasUpdate: Boolean,
    val message: String
)

data class FastPathSyncResult(
    val manifest: FastPathManifest,
    val bundles: List<FastPathTargetBundle>,
    val matchedLabels: List<String>,
    val missingLabels: List<String>,
    val message: String
)

/**
 * Handles in-app GitHub Releases update checking/installation and on-demand FastPath descriptor
 * bundle downloads. Strictly runs only inside the module App process — never inside hooked IME
 * processes.
 */
class AppUpdateManager(
    private val httpGetBytes: (String) -> ByteArray = ::defaultHttpGetBytes,
    private val httpDownloadToFile: (String, File, (Int) -> Unit) -> Unit = ::defaultHttpDownloadToFile
) {

    fun checkAppUpdate(
        currentVersionName: String,
        currentVersionCode: Int
    ): Result<AppUpdateCheckResult> = runCatching {
        val rawJson = String(httpGetBytes(RELEASES_API_URL), Charsets.UTF_8)
        val releases = parseAppReleasesJson(rawJson)
        val latest = pickLatestRelease(releases)
        if (latest == null) {
            return@runCatching AppUpdateCheckResult(
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                latestRelease = null,
                hasUpdate = false,
                message = "未找到可用的正式版本发布"
            )
        }
        val hasUpdate = isNewerRelease(latest, currentVersionCode, currentVersionName)
        val message = if (hasUpdate) {
            "发现新版本 ${latest.tagName}（当前 v${currentVersionName.removePrefix("v")}）"
        } else {
            "已是最新版本 v${currentVersionName.removePrefix("v")} (${currentVersionCode})"
        }
        AppUpdateCheckResult(
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            latestRelease = latest,
            hasUpdate = hasUpdate,
            message = message
        )
    }

    fun downloadAndVerifyApk(
        cacheDir: File,
        release: AppReleaseInfo,
        mirrorPrefix: String,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = runCatching {
        val safeName = sanitizeSingleFileName(release.apkName)
        require(safeName.endsWith(".apk", ignoreCase = true)) {
            "无效的 APK 文件名：${release.apkName}"
        }
        val updatesDir = File(cacheDir, UPDATES_CACHE_SUBDIR)
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw IOException("无法创建更新缓存目录：${updatesDir.absolutePath}")
        }
        val finalApk = File(updatesDir, safeName)
        val partApk = File(updatesDir, "$safeName.part")
        partApk.delete()

        val apkDownloadUrl = applyMirrorPrefix(release.apkUrl, mirrorPrefix)
        try {
            httpDownloadToFile(apkDownloadUrl, partApk, onProgress)
            if (!partApk.exists() || partApk.length() <= 0L) {
                throw IOException("下载的 APK 文件为空")
            }

            val shaUrl = release.shaSumsUrl?.takeIf { it.isNotBlank() }
                ?: throw IOException("发布缺少 ${FastPathBundleCodec.SHA256_SUMS_FILE_NAME}，已中止安装")
            val sumsRaw = String(httpGetBytes(applyMirrorPrefix(shaUrl, mirrorPrefix)), Charsets.UTF_8)
            val expectedSha = findSha256ForAsset(parseSha256Sums(sumsRaw), safeName)
                ?: throw IOException("${FastPathBundleCodec.SHA256_SUMS_FILE_NAME} 中未包含 $safeName 的摘要")

            if (!verifyFileSha256(partApk, expectedSha)) {
                throw SecurityException("APK SHA-256 校验失败，文件可能损坏或被篡改")
            }

            if (finalApk.exists()) {
                finalApk.delete()
            }
            if (!partApk.renameTo(finalApk)) {
                partApk.copyTo(finalApk, overwrite = true)
                partApk.delete()
            }
            finalApk
        } catch (err: Throwable) {
            partApk.delete()
            throw err
        }
    }

    fun syncFastPathBundles(
        installedImes: Map<ImeTarget, InstalledImeInfo>,
        mirrorPrefix: String
    ): Result<FastPathSyncResult> = runCatching {
        val installedList = installedImes.values
            .filter { it.installed && it.versionCode > 0L }
            .sortedBy { it.target.ordinal }

        val manifestBytes = fetchFastPathAssetBytes(
            fileName = FastPathBundleCodec.MANIFEST_FILE_NAME,
            mirrorPrefix = mirrorPrefix
        )
        val manifest = FastPathBundleCodec.decodeManifest(String(manifestBytes, Charsets.UTF_8))
            ?: throw IOException("FastPath 清单格式无效或 schemaVersion 不兼容")

        if (installedList.isEmpty()) {
            return@runCatching FastPathSyncResult(
                manifest = manifest,
                bundles = emptyList(),
                matchedLabels = emptyList(),
                missingLabels = emptyList(),
                message = "清单包含 ${manifest.targets.size} 个规则包；当前未检测到已安装目标输入法"
            )
        }

        val shaMap = runCatching {
            val sumsRaw = String(
                fetchFastPathAssetBytes(FastPathBundleCodec.SHA256_SUMS_FILE_NAME, mirrorPrefix),
                Charsets.UTF_8
            )
            parseSha256Sums(sumsRaw)
        }.getOrDefault(emptyMap())

        val matchedEntries = mutableListOf<Pair<InstalledImeInfo, FastPathManifestEntry>>()
        val missingLabels = mutableListOf<String>()
        for (info in installedList) {
            val entry = manifest.findTarget(info.target.packageName, info.versionCode)
            if (entry != null) {
                matchedEntries.add(info to entry)
            } else {
                missingLabels.add("${info.target.displayName} (${info.versionCode})")
            }
        }

        val downloadedBundles = mutableListOf<FastPathTargetBundle>()
        val matchedLabels = mutableListOf<String>()
        for ((info, entry) in matchedEntries) {
            val safeFile = sanitizeSingleFileName(entry.fileName)
            val bundleBytes = fetchFastPathAssetBytes(safeFile, mirrorPrefix)
            if (!verifyBytesSha256(bundleBytes, entry.sha256)) {
                throw SecurityException("$safeFile SHA-256 与清单摘要不一致")
            }
            val sumExpected = findSha256ForAsset(shaMap, safeFile)
            if (sumExpected != null && !verifyBytesSha256(bundleBytes, sumExpected)) {
                throw SecurityException("$safeFile SHA-256 与 SHA256SUMS.txt 不一致")
            }
            val bundle = FastPathBundleCodec.decodeTargetBundle(String(bundleBytes, Charsets.UTF_8))
                ?: throw IOException("$safeFile 规则包解析失败或 schemaVersion 不兼容")
            if (bundle.packageName != info.target.packageName || bundle.versionCode != info.versionCode) {
                throw IOException("$safeFile 目标版本不匹配：期望 ${info.target.packageName}@${info.versionCode}")
            }
            downloadedBundles.add(bundle)
            matchedLabels.add("${info.target.displayName} ${bundle.versionCode} (${bundle.entries.size} 项)")
        }

        val message = when {
            downloadedBundles.isNotEmpty() && missingLabels.isEmpty() ->
                "已校验并更新 ${downloadedBundles.size} 份 FastPath 规则包：${matchedLabels.joinToString("、")}"
            downloadedBundles.isNotEmpty() ->
                "已更新 ${downloadedBundles.size} 份规则包（${matchedLabels.joinToString("、")}）；未收录：${missingLabels.joinToString("、")}"
            else ->
                "清单中暂无当前已安装版本（${missingLabels.joinToString("、")}）的 FastPath 规则包"
        }

        FastPathSyncResult(
            manifest = manifest,
            bundles = downloadedBundles,
            matchedLabels = matchedLabels,
            missingLabels = missingLabels,
            message = message
        )
    }

    private fun fetchFastPathAssetBytes(fileName: String, mirrorPrefix: String): ByteArray {
        val safeName = sanitizeSingleFileName(fileName)
        val primaryUrl = applyMirrorPrefix("$FASTPATH_DOWNLOAD_BASE_URL$safeName", mirrorPrefix)
        val primaryResult = runCatching { httpGetBytes(primaryUrl) }
        if (primaryResult.isSuccess) return primaryResult.getOrThrow()

        // Fallback: query rolling tag release metadata API (and latest release as secondary fallback)
        val apiUrls = listOf(FASTPATH_RELEASE_API_URL, LATEST_RELEASE_API_URL)
        for (apiUrl in apiUrls) {
            val assetUrl = runCatching {
                val raw = String(httpGetBytes(apiUrl), Charsets.UTF_8)
                findReleaseAssetUrl(JSONObject(raw), safeName)
            }.getOrNull()
            if (!assetUrl.isNullOrBlank()) {
                val fetched = runCatching { httpGetBytes(applyMirrorPrefix(assetUrl, mirrorPrefix)) }
                if (fetched.isSuccess) return fetched.getOrThrow()
            }
        }
        throw primaryResult.exceptionOrNull() ?: IOException("无法获取 $safeName")
    }

    companion object {
        const val GITHUB_OWNER = "Scluzlep"
        const val GITHUB_REPO = "miimeprivacy"
        const val FASTPATH_RELEASE_TAG = "fastpath-latest"
        const val RELEASES_API_URL =
            "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=20"
        const val FASTPATH_RELEASE_API_URL =
            "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/tags/$FASTPATH_RELEASE_TAG"
        const val LATEST_RELEASE_API_URL =
            "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
        const val FASTPATH_DOWNLOAD_BASE_URL =
            "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/download/$FASTPATH_RELEASE_TAG/"
        const val UPDATES_CACHE_SUBDIR = "updates"

        private const val KEY_MIRROR_PREFIX = "update_mirror_prefix"
        private const val HTTP_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 5
        private val SEMANTIC_TAG_REGEX = Regex("""^v(\d+)\.(\d+)(?:\.(\d+))?$""")
        private val VERSION_NAME_REGEX = Regex("""^v?(\d+)\.(\d+)(?:\.(\d+))?(?:[+-].*)?$""")
        private val SHA_LINE_REGEX = Regex("""^\s*([0-9a-fA-F]{64})\s+\*?(.+?)\s*$""")

        fun loadMirrorPrefix(context: Context): String {
            val prefs = context.getSharedPreferences(ConfigContract.APP_UPDATE_PREFS_NAME, Context.MODE_PRIVATE)
            return normalizeMirrorPrefix(prefs.getString(KEY_MIRROR_PREFIX, "").orEmpty())
        }

        fun saveMirrorPrefix(context: Context, rawPrefix: String): String {
            val normalized = normalizeMirrorPrefix(rawPrefix)
            val prefs = context.getSharedPreferences(ConfigContract.APP_UPDATE_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_MIRROR_PREFIX, normalized).apply()
            return normalized
        }

        fun normalizeMirrorPrefix(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            require(trimmed.startsWith("https://", ignoreCase = true)) {
                "镜像地址必须以 https:// 开头"
            }
            return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        }

        fun applyMirrorPrefix(url: String, mirrorPrefix: String): String {
            val cleanPrefix = mirrorPrefix.trim()
            if (cleanPrefix.isEmpty()) return url
            val normalized = if (cleanPrefix.endsWith("/")) cleanPrefix else "$cleanPrefix/"
            return if (url.startsWith(normalized, ignoreCase = true)) {
                url
            } else {
                "$normalized$url"
            }
        }

        fun parseSemanticVersionTag(tagName: String): SemanticVersion? {
            val match = SEMANTIC_TAG_REGEX.matchEntire(tagName.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            return SemanticVersion(major = major, minor = minor, patch = patch)
        }

        fun parseVersionName(versionName: String): SemanticVersion? {
            val match = VERSION_NAME_REGEX.matchEntire(versionName.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            return SemanticVersion(major = major, minor = minor, patch = patch)
        }

        fun computeVersionCode(ver: SemanticVersion): Int {
            return ver.major * 1_000_000 + ver.minor * 1_000 + ver.patch + 1
        }

        fun computeVersionCodeFromTag(tagName: String): Int? {
            return parseSemanticVersionTag(tagName)?.let(::computeVersionCode)
        }

        fun parseAppReleasesJson(rawJson: String): List<AppReleaseInfo> {
            val array = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
            val result = mutableListOf<AppReleaseInfo>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (obj.optBoolean("draft", false)) continue
                if (obj.optBoolean("prerelease", false)) continue
                val tagName = obj.optString("tag_name", "").trim()
                val semVer = parseSemanticVersionTag(tagName) ?: continue
                val assets = obj.optJSONArray("assets") ?: continue
                val apkAsset = pickApkAsset(assets) ?: continue
                val shaSumsUrl = findReleaseAssetUrl(obj, FastPathBundleCodec.SHA256_SUMS_FILE_NAME)
                result.add(
                    AppReleaseInfo(
                        tagName = tagName,
                        versionName = tagName.removePrefix("v"),
                        versionCode = computeVersionCode(semVer),
                        semanticVersion = semVer,
                        notes = obj.optString("body", "").trim(),
                        publishedAt = obj.optString("published_at", "").trim(),
                        apkName = apkAsset.first,
                        apkUrl = apkAsset.second,
                        shaSumsUrl = shaSumsUrl
                    )
                )
            }
            return result
        }

        fun pickLatestRelease(releases: List<AppReleaseInfo>): AppReleaseInfo? {
            return releases.maxWithOrNull(
                compareBy<AppReleaseInfo> { it.semanticVersion }.thenBy { it.versionCode }
            )
        }

        fun isNewerRelease(
            candidate: AppReleaseInfo,
            currentVersionCode: Int,
            currentVersionName: String
        ): Boolean {
            if (candidate.versionCode != currentVersionCode) {
                return candidate.versionCode > currentVersionCode
            }
            val currentSem = parseVersionName(currentVersionName) ?: return false
            return candidate.semanticVersion > currentSem
        }

        fun parseSha256Sums(rawText: String): Map<String, String> {
            val map = linkedMapOf<String, String>()
            for (line in rawText.lineSequence()) {
                val match = SHA_LINE_REGEX.matchEntire(line) ?: continue
                val hash = match.groupValues[1].lowercase()
                val rawPath = match.groupValues[2].trim().removePrefix("./")
                if (rawPath.isEmpty()) continue
                map[rawPath] = hash
                val base = rawPath.substringAfterLast('/')
                if (base.isNotEmpty() && base !in map) {
                    map[base] = hash
                }
            }
            return map
        }

        fun findSha256ForAsset(sumsMap: Map<String, String>, assetFileName: String): String? {
            val base = assetFileName.substringAfterLast('/')
            return sumsMap[assetFileName] ?: sumsMap[base]
        }

        fun verifyBytesSha256(bytes: ByteArray, expectedHex: String): Boolean {
            val cleanExpected = expectedHex.trim().lowercase()
            if (cleanExpected.length != 64) return false
            return FastPathBundleCodec.sha256Hex(bytes) == cleanExpected
        }

        fun verifyFileSha256(file: File, expectedHex: String): Boolean {
            val cleanExpected = expectedHex.trim().lowercase()
            if (cleanExpected.length != 64 || !file.isFile) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val actual = buildString(64) {
                for (b in digest.digest()) {
                    append(((b.toInt() ushr 4) and 0x0F).toString(16))
                    append((b.toInt() and 0x0F).toString(16))
                }
            }
            return actual == cleanExpected
        }

        fun canRequestPackageInstalls(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.packageManager.canRequestPackageInstalls()
            } else {
                true
            }
        }

        fun buildInstallPermissionSettingsIntent(context: Context): Intent {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun buildInstallApkIntent(context: Context, apkFile: File): Intent {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.archiveprovider",
                apkFile
            )
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        private fun sanitizeSingleFileName(name: String): String {
            val clean = File(name.trim()).name
            require(clean.isNotBlank() && clean != "." && clean != ".." && !clean.contains('/') && !clean.contains('\\')) {
                "非法文件名：$name"
            }
            return clean
        }

        private fun pickApkAsset(assets: JSONArray): Pair<String, String>? {
            var fallback: Pair<String, String>? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val url = asset.optString("browser_download_url", "").trim()
                if (!name.endsWith(".apk", ignoreCase = true) || url.isEmpty()) continue
                if ("unsigned" !in name.lowercase()) {
                    return name to url
                }
                if (fallback == null) {
                    fallback = name to url
                }
            }
            return fallback
        }

        private fun findReleaseAssetUrl(releaseObj: JSONObject, targetFileName: String): String? {
            val assets = releaseObj.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                if (name == targetFileName) {
                    return asset.optString("browser_download_url", "").trim().takeIf { it.isNotEmpty() }
                }
            }
            return null
        }

        private fun openHttpsConnectionWithRedirects(initialUrl: String): HttpURLConnection {
            var currentUrl = initialUrl
            repeat(MAX_REDIRECTS) {
                require(currentUrl.startsWith("https://", ignoreCase = true)) {
                    "仅支持 HTTPS 请求：$currentUrl"
                }
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = HTTP_TIMEOUT_MS
                    readTimeout = HTTP_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json, application/json, */*")
                    setRequestProperty("User-Agent", "MiIMEPlus-Updater/3.1")
                }
                val code = conn.responseCode
                if (code in 301..303 || code == 307 || code == 308) {
                    val location = conn.getHeaderField("Location").orEmpty()
                    conn.disconnect()
                    if (location.isBlank()) {
                        throw IOException("HTTP $code 重定向缺少 Location")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    return@repeat
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IOException("HTTP $code 请求失败：$currentUrl")
                }
                return conn
            }
            throw IOException("HTTP 重定向次数过多：$initialUrl")
        }

        private fun defaultHttpGetBytes(url: String): ByteArray {
            val conn = openHttpsConnectionWithRedirects(url)
            return try {
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }

        private fun defaultHttpDownloadToFile(url: String, destFile: File, onProgress: (Int) -> Unit) {
            val conn = openHttpsConnectionWithRedirects(url)
            try {
                val total = conn.contentLengthLong
                var downloaded = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (total > 0L) {
                                val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(100)
            } finally {
                conn.disconnect()
            }
        }
    }
}
