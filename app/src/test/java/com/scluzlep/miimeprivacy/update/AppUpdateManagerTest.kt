package com.scluzlep.miimeprivacy.update

import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.ui.viewmodel.InstalledImeInfo
import com.scluzlep.miimeprivacy.ui.viewmodel.PrivacyUiController
import com.scluzlep.miimeprivacy.xposed.FastPathBundleCodec
import com.scluzlep.miimeprivacy.xposed.FastPathEntry
import com.scluzlep.miimeprivacy.xposed.FastPathManifest
import com.scluzlep.miimeprivacy.xposed.FastPathManifestEntry
import com.scluzlep.miimeprivacy.xposed.FastPathTargetBundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppUpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun semanticTagsAndVersionCodeComputation_ignoreRollingTags() {
        assertNotNull(AppUpdateManager.parseSemanticVersionTag("v3.1"))
        assertEquals(3000001, AppUpdateManager.computeVersionCodeFromTag("v3.0"))
        assertEquals(3001001, AppUpdateManager.computeVersionCodeFromTag("v3.1"))
        assertEquals(3001003, AppUpdateManager.computeVersionCodeFromTag("v3.1.2"))

        assertNull(AppUpdateManager.parseSemanticVersionTag("fastpath-latest"))
        assertNull(AppUpdateManager.parseSemanticVersionTag("v3.1-rc1"))
        assertNull(AppUpdateManager.parseSemanticVersionTag("3.1"))
    }

    @Test
    fun parseReleasesJson_ignoresFastpathLatestPrereleasesAndDrafts() {
        val raw = """
            [
              {
                "tag_name": "fastpath-latest",
                "prerelease": true,
                "draft": false,
                "body": "rolling fastpath",
                "published_at": "2026-12-04T00:00:00Z",
                "assets": [
                  {
                    "name": "fastpath-manifest.json",
                    "browser_download_url": "https://github.com/Scluzlep/miimeprivacy/releases/download/fastpath-latest/fastpath-manifest.json"
                  }
                ]
              },
              {
                "tag_name": "v3.2",
                "prerelease": false,
                "draft": true,
                "body": "draft",
                "assets": [
                  {
                    "name": "miimeprivacy-v3.2.apk",
                    "browser_download_url": "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.2/miimeprivacy-v3.2.apk"
                  }
                ]
              },
              {
                "tag_name": "v3.1",
                "prerelease": false,
                "draft": false,
                "body": "Baidu 7111 + XiaoAi 21448",
                "published_at": "2026-12-04T01:00:00Z",
                "assets": [
                  {
                    "name": "miimeprivacy-v3.1.apk",
                    "browser_download_url": "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.1/miimeprivacy-v3.1.apk"
                  },
                  {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.1/SHA256SUMS.txt"
                  }
                ]
              },
              {
                "tag_name": "v3.0",
                "prerelease": false,
                "draft": false,
                "body": "v3.0",
                "assets": [
                  {
                    "name": "miimeprivacy-v3.0.apk",
                    "browser_download_url": "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.0/miimeprivacy-v3.0.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        val parsed = AppUpdateManager.parseAppReleasesJson(raw)
        assertEquals(2, parsed.size)
        val latest = AppUpdateManager.pickLatestRelease(parsed)
        assertNotNull(latest)
        assertEquals("v3.1", latest!!.tagName)
        assertEquals(3001001, latest.versionCode)
        assertEquals("miimeprivacy-v3.1.apk", latest.apkName)
        assertTrue(AppUpdateManager.isNewerRelease(latest, currentVersionCode = 3000001, currentVersionName = "3.0"))
        assertFalse(AppUpdateManager.isNewerRelease(latest, currentVersionCode = 3001001, currentVersionName = "3.1"))
    }

    @Test
    fun mirrorPrefixNormalizationAndSha256DownloadVerification() {
        assertEquals("", AppUpdateManager.normalizeMirrorPrefix("   "))
        assertEquals("https://ghfast.top/", AppUpdateManager.normalizeMirrorPrefix("https://ghfast.top"))
        assertEquals(
            "https://ghfast.top/https://github.com/Scluzlep/miimeprivacy/releases/download/v3.1/miimeprivacy-v3.1.apk",
            AppUpdateManager.applyMirrorPrefix(
                "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.1/miimeprivacy-v3.1.apk",
                "https://ghfast.top"
            )
        )

        val fakeApkBytes = "PK\u0003\u0004fake-apk-payload-v3.1".toByteArray(Charsets.UTF_8)
        val expectedSha = FastPathBundleCodec.sha256Hex(fakeApkBytes)
        val shaSumsText = "$expectedSha  miimeprivacy-v3.1.apk\n"
        val requestedUrls = mutableListOf<String>()

        val manager = AppUpdateManager(
            httpGetBytes = { url ->
                requestedUrls.add(url)
                shaSumsText.toByteArray(Charsets.UTF_8)
            },
            httpDownloadToFile = { url, dest, progress ->
                requestedUrls.add(url)
                dest.writeBytes(fakeApkBytes)
                progress(100)
            }
        )

        val release = AppReleaseInfo(
            tagName = "v3.1",
            versionName = "3.1",
            versionCode = 3001001,
            semanticVersion = SemanticVersion(3, 1, 0),
            notes = "notes",
            publishedAt = "",
            apkName = "miimeprivacy-v3.1.apk",
            apkUrl = "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.1/miimeprivacy-v3.1.apk",
            shaSumsUrl = "https://github.com/Scluzlep/miimeprivacy/releases/download/v3.1/SHA256SUMS.txt"
        )

        val cacheDir = tempFolder.newFolder("cache_ok")
        val okRes = manager.downloadAndVerifyApk(cacheDir, release, mirrorPrefix = "https://ghfast.top/")
        assertTrue(okRes.isSuccess)
        val outFile = okRes.getOrThrow()
        assertTrue(outFile.isFile)
        assertEquals(File(cacheDir, "updates/miimeprivacy-v3.1.apk").absolutePath, outFile.absolutePath)
        assertTrue(requestedUrls.all { it.startsWith("https://ghfast.top/") })

        // Tampered APK bytes MUST fail SHA-256 verification and not leave final APK behind
        val badManager = AppUpdateManager(
            httpGetBytes = { shaSumsText.toByteArray(Charsets.UTF_8) },
            httpDownloadToFile = { _, dest, _ -> dest.writeBytes("corrupted-apk".toByteArray(Charsets.UTF_8)) }
        )
        val badCache = tempFolder.newFolder("cache_bad")
        val badRes = badManager.downloadAndVerifyApk(badCache, release, mirrorPrefix = "")
        assertTrue(badRes.isFailure)
        assertFalse(File(badCache, "updates/miimeprivacy-v3.1.apk").exists())
    }

    @Test
    fun syncFastPathBundles_downloadsOnlyInstalledVersionsAndRejectsTamperedChecksum() = runBlocking {
        val baidu7111Bundle = FastPathTargetBundle(
            packageName = ImeTarget.BAIDU.packageName,
            versionCode = 7111L,
            versionName = "10.6.125.171",
            generatedAt = 12345L,
            entries = listOf(FastPathEntry("class", "baidu:k1", "La/b;"))
        )
        val baiduBytes = baidu7111Bundle.toJson().toByteArray(Charsets.UTF_8)
        val baiduSha = FastPathBundleCodec.sha256Hex(baiduBytes)

        val xiaoai21448Bundle = FastPathTargetBundle(
            packageName = ImeTarget.XIAOAI.packageName,
            versionCode = 21448L,
            versionName = "0.2.1448",
            generatedAt = 12345L,
            entries = listOf(FastPathEntry("executable", "xiaoai:k1", "Lc/d;->e()V"))
        )
        val xiaoaiBytes = xiaoai21448Bundle.toJson().toByteArray(Charsets.UTF_8)
        val xiaoaiSha = FastPathBundleCodec.sha256Hex(xiaoaiBytes)

        val manifest = FastPathManifest(
            generatedAt = 12345L,
            targets = listOf(
                FastPathManifestEntry(
                    packageName = ImeTarget.BAIDU.packageName,
                    versionCode = 7111L,
                    versionName = "10.6.125.171",
                    fileName = "fastpath-com.baidu.input_mi-7111.json",
                    sha256 = baiduSha,
                    entryCount = 1,
                    generatedAt = 12345L
                ),
                FastPathManifestEntry(
                    packageName = ImeTarget.XIAOAI.packageName,
                    versionCode = 21448L,
                    versionName = "0.2.1448",
                    fileName = "fastpath-com.xiaomi.type-21448.json",
                    sha256 = xiaoaiSha,
                    entryCount = 1,
                    generatedAt = 12345L
                )
            )
        )
        val manifestBytes = manifest.toJson().toByteArray(Charsets.UTF_8)
        val sumsBytes = "$baiduSha  fastpath-com.baidu.input_mi-7111.json\n$xiaoaiSha  fastpath-com.xiaomi.type-21448.json\n"
            .toByteArray(Charsets.UTF_8)

        val requestedUrls = mutableListOf<String>()
        val manager = AppUpdateManager(
            httpGetBytes = { url ->
                requestedUrls.add(url)
                when {
                    url.endsWith("fastpath-manifest.json") -> manifestBytes
                    url.endsWith("SHA256SUMS.txt") -> sumsBytes
                    url.endsWith("fastpath-com.baidu.input_mi-7111.json") -> baiduBytes
                    url.endsWith("fastpath-com.xiaomi.type-21448.json") -> xiaoaiBytes
                    else -> error("Unexpected download URL: $url")
                }
            }
        )

        val installed = mapOf(
            ImeTarget.BAIDU to InstalledImeInfo(ImeTarget.BAIDU, installed = true, versionName = "10.6.125.171", versionCode = 7111L),
            ImeTarget.XIAOAI to InstalledImeInfo(ImeTarget.XIAOAI, installed = false),
            ImeTarget.SOGOU to InstalledImeInfo(ImeTarget.SOGOU, installed = true, versionName = "other", versionCode = 99999L)
        )

        val persisted = mutableListOf<FastPathTargetBundle>()
        val controller = PrivacyUiController(manager)
        controller.syncRemoteFastPathBundlesInternal(
            installedOverride = installed,
            onPersistBundles = { bundles ->
                persisted.addAll(bundles)
                bundles.size
            }
        )

        assertEquals(1, persisted.size)
        assertEquals(7111L, persisted[0].versionCode)
        assertTrue(requestedUrls.none { it.endsWith("fastpath-com.xiaomi.type-21448.json") })
        assertTrue(controller.updateState.value.fastPathMessage.contains("百度输入法"))

        // Bad checksum must fail
        val corruptedManager = AppUpdateManager(
            httpGetBytes = { url ->
                when {
                    url.endsWith("fastpath-manifest.json") -> manifestBytes
                    url.endsWith("SHA256SUMS.txt") -> sumsBytes
                    url.endsWith("fastpath-com.baidu.input_mi-7111.json") -> "tampered".toByteArray(Charsets.UTF_8)
                    else -> error("Unexpected URL")
                }
            }
        )
        val failRes = corruptedManager.syncFastPathBundles(installed, mirrorPrefix = "")
        assertTrue(failRes.isFailure)
    }
}
