package com.scluzlep.miimeprivacy.xposed

import android.content.pm.ApplicationInfo
import com.scluzlep.miimeprivacy.config.PrivacyConfig
import com.scluzlep.miimeprivacy.config.SymbolResolveMode
import com.scluzlep.miimeprivacy.model.HookMatchStatus
import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.ui.viewmodel.InstalledImeInfo
import com.scluzlep.miimeprivacy.update.AppUpdateManager
import com.scluzlep.miimeprivacy.xposed.targets.BaiduHookPack
import com.scluzlep.miimeprivacy.xposed.targets.XiaoAiHookPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

class LocalApkFastPathAnalyzerTest {

    @Test
    fun inRepoFastPathBundles_matchManifestAndSha256Sums() {
        val fastPathDir = listOf(File("fastpath"), File("../fastpath"), File("codesource/fastpath"))
            .firstOrNull { it.isDirectory }
            ?: error("Could not locate fastpath/ directory from ${File(".").absolutePath}")

        val manifestFile = File(fastPathDir, FastPathBundleCodec.MANIFEST_FILE_NAME)
        val sumsFile = File(fastPathDir, FastPathBundleCodec.SHA256_SUMS_FILE_NAME)
        assertTrue(manifestFile.isFile)
        assertTrue(sumsFile.isFile)

        val manifest = FastPathBundleCodec.decodeManifest(manifestFile.readText(Charsets.UTF_8))
        assertNotNull(manifest)
        manifest!!
        assertEquals(5, manifest.targets.size)

        val sumsMap = AppUpdateManager.parseSha256Sums(sumsFile.readText(Charsets.UTF_8))
        assertEquals(
            FastPathBundleCodec.sha256Hex(manifestFile.readBytes()),
            AppUpdateManager.findSha256ForAsset(sumsMap, manifestFile.name)
        )

        for (entry in manifest.targets) {
            val bundleFile = File(fastPathDir, entry.fileName)
            assertTrue("Missing bundle file ${entry.fileName}", bundleFile.isFile)
            val bytes = bundleFile.readBytes()
            val digest = FastPathBundleCodec.sha256Hex(bytes)
            assertEquals(entry.sha256, digest)
            assertEquals(digest, AppUpdateManager.findSha256ForAsset(sumsMap, entry.fileName))

            val decoded = FastPathBundleCodec.decodeTargetBundle(String(bytes, Charsets.UTF_8))
            assertNotNull(decoded)
            assertEquals(entry.packageName, decoded!!.packageName)
            assertEquals(entry.versionCode, decoded.versionCode)
            assertEquals(entry.entryCount, decoded.entries.size)
            assertTrue(decoded.entries.isNotEmpty())
        }
    }

    @Test
    fun needsLocalFastPathPrewarm_detectsUntestedOrUpdatedVersionsOnly() {
        val testedBaidu = InstalledImeInfo(ImeTarget.BAIDU, installed = true, versionName = "10.6.125.171", versionCode = 7111L)
        assertFalse(LocalApkFastPathAnalyzer.needsLocalFastPathPrewarm(testedBaidu, emptyList()))

        val untestedBaidu = InstalledImeInfo(ImeTarget.BAIDU, installed = true, versionName = "10.6.999.0", versionCode = 9999L)
        assertTrue(LocalApkFastPathAnalyzer.needsLocalFastPathPrewarm(untestedBaidu, emptyList()))

        val matchingPrewarm = FastPathTargetBundle(
            packageName = ImeTarget.BAIDU.packageName,
            versionCode = 9999L,
            versionName = "10.6.999.0",
            generatedAt = 1L,
            entries = listOf(FastPathEntry("class", "k1", "La/b;")),
            origin = FastPathBundleCodec.ORIGIN_LOCAL_PREWARM
        )
        assertFalse(LocalApkFastPathAnalyzer.needsLocalFastPathPrewarm(untestedBaidu, listOf(matchingPrewarm)))

        val uninstalled = InstalledImeInfo(ImeTarget.XIAOAI, installed = false, versionCode = 99999L)
        assertFalse(LocalApkFastPathAnalyzer.needsLocalFastPathPrewarm(uninstalled, emptyList()))
    }

    @Test
    fun analyzeRealBaidu7111AndXiaoAi21448_prewarmsRemoteBundleWithZeroMiss() {
        val pairs = listOf(
            Triple(ImeTarget.BAIDU, 7111L, 27),
            Triple(ImeTarget.XIAOAI, 21448L, 20)
        )
        for ((target, vc, expectedRuleCount) in pairs) {
            val apkFile = RealApkDexSimulationHarness.apkFileFor(target, vc)
            Assume.assumeTrue("Skipping missing real APK: ${apkFile.absolutePath}", apkFile.isFile)
        }

        for ((target, vc, expectedRuleCount) in pairs) {
            RealApkDexSimulationHarness.clearDatabaseCache()
            val apkFile = RealApkDexSimulationHarness.apkFileFor(target, vc)
            val db = RealApkDexSimulationHarness.loadDatabase(apkFile)
            val classLoader = DexBackedClassLoader(db, LocalApkFastPathAnalyzerTest::class.java.classLoader!!)
            val executor = ApkBytecodeDexKitExecutor(db)
            val targetAppInfo = ApplicationInfo().apply {
                packageName = target.packageName
                sourceDir = apkFile.absolutePath
                publicSourceDir = apkFile.absolutePath
            }

            val report = LocalApkFastPathAnalyzer.analyzeWithComponents(
                target = target,
                targetAppInfo = targetAppInfo,
                moduleAppInfo = targetAppInfo,
                classLoader = classLoader,
                versionCode = vc,
                versionName = "test-$vc",
                dexKitExecutorOverride = executor
            )

            assertTrue(
                "Expected complete local analysis success for ${target.name}@$vc: ${report.formatSummary()}",
                report.isCompleteSuccess
            )
            assertEquals(expectedRuleCount, report.activeRuleCount)
            assertTrue(report.missTraces.isEmpty())
            assertTrue(report.failedOrDegradedRules.isEmpty())
            assertTrue(report.structuralFallbackTraces.isEmpty())

            val prewarmBundle = report.bundle!!
            assertEquals(FastPathBundleCodec.ORIGIN_LOCAL_PREWARM, prewarmBundle.origin)
            assertTrue(prewarmBundle.entries.isNotEmpty())

            // Verify exported schema round-trips cleanly as canonical REMOTE format
            val exportedDecoded = FastPathBundleCodec.decodeTargetBundle(
                prewarmBundle.copy(origin = FastPathBundleCodec.ORIGIN_REMOTE).toJson()
            )
            assertNotNull(exportedDecoded)
            assertEquals(prewarmBundle.entries.size, exportedDecoded!!.entries.size)

            // Verify AUTO session consuming ONLY this local prewarmed bundle hits 100% fromRemoteFastPath
            val allEnabled = PrivacyConfig(allowCloudInput = true)
                .withImeManaged(target, true)
                .withRulesForPackage(target.packageName, { true }, true)
                .withResolveMode(target, SymbolResolveMode.AUTO)

            val autoSession = RealApkDexSimulationHarness.openSimulation(
                target = target,
                resolveMode = SymbolResolveMode.AUTO,
                config = allEnabled,
                prefs = InMemorySharedPreferences(),
                apkFile = apkFile,
                packageVersionCode = vc,
                remoteFastPathBundle = prewarmBundle
            )
            val pack = if (target == ImeTarget.BAIDU) BaiduHookPack else XiaoAiHookPack
            val autoResult = autoSession.installPack(pack)
            assertTrue(autoResult.reports.all { it.status == HookMatchStatus.ACTIVE })
            assertTrue(autoSession.resolutionTraces.isNotEmpty())
            assertTrue(
                "Expected every AUTO trace to hit prewarmed bundle (${autoSession.resolutionTraces.count { !it.fromRemoteFastPath }} missed remote)",
                autoSession.resolutionTraces.all { it.source == ResolveSource.FAST_PATH && it.fromRemoteFastPath }
            )
            RealApkDexSimulationHarness.clearDatabaseCache()
        }
    }
}
