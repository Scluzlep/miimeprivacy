package com.scluzlep.miimeprivacy.xposed

import com.scluzlep.miimeprivacy.config.PrivacyConfig
import com.scluzlep.miimeprivacy.config.SymbolResolveMode
import com.scluzlep.miimeprivacy.model.HookMatchStatus
import com.scluzlep.miimeprivacy.model.HookRuleCatalog
import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.xposed.targets.BaiduHookPack
import com.scluzlep.miimeprivacy.xposed.targets.SogouHookPack
import com.scluzlep.miimeprivacy.xposed.targets.XiaoAiHookPack
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Headless FastPath descriptor bundle exporter powered by [RealApkDexSimulationHarness] and
 * [SymbolResolveMode.DYNAMIC].
 *
 * Run via:
 * `gradle :app:testDebugUnitTest --tests com.scluzlep.miimeprivacy.xposed.FastPathBundleExporterTest.exportFastPathBundlesIfRequested -Dmiime.exportFastPath=true -Dmiime.outDir=...`
 */
class FastPathBundleExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    data class ApkExportSpec(
        val target: ImeTarget,
        val versionCode: Long,
        val versionName: String,
        val apkFile: File
    )

    @Test
    fun exportFastPathBundlesIfRequested() {
        if (System.getProperty("miime.exportFastPath") != "true") {
            return
        }
        val outDirPath = System.getProperty("miime.outDir")
            ?: throw IllegalStateException("Missing -Dmiime.outDir when miime.exportFastPath=true")
        val outDir = File(outDirPath).apply { mkdirs() }
        val apkDir = File(System.getProperty("miime.apkDir") ?: RealApkDexSimulationHarness.DEFAULT_APK_DIR.absolutePath)
        val targetsJsonPath = System.getProperty("miime.targetsJson")?.takeIf { it.isNotBlank() }
        val existingManifestPath = System.getProperty("miime.existingManifest")?.takeIf { it.isNotBlank() }

        val specs = loadExportSpecs(apkDir, targetsJsonPath)
        check(specs.isNotEmpty()) {
            "No target APKs found to export (apkDir=${apkDir.absolutePath}, targetsJson=$targetsJsonPath)"
        }

        val now = System.currentTimeMillis()
        val exportedEntries = mutableListOf<FastPathManifestEntry>()
        for (spec in specs) {
            val bundle = exportSingleApk(spec, now)
            val fileName = FastPathBundleCodec.bundleFileName(spec.target.packageName, spec.versionCode)
            val outFile = File(outDir, fileName)
            val jsonText = bundle.toJson() + "\n"
            outFile.writeText(jsonText, Charsets.UTF_8)
            val sha = FastPathBundleCodec.sha256Hex(jsonText.toByteArray(Charsets.UTF_8))
            exportedEntries.add(
                FastPathManifestEntry(
                    packageName = spec.target.packageName,
                    versionCode = spec.versionCode,
                    versionName = spec.versionName,
                    fileName = fileName,
                    sha256 = sha,
                    entryCount = bundle.entries.size,
                    generatedAt = now
                )
            )
            println("EXPORTED $fileName entries=${bundle.entries.size} sha256=$sha")
        }

        val existingManifest = existingManifestPath?.let { File(it) }
            ?.takeIf { it.isFile }
            ?.let { FastPathBundleCodec.decodeManifest(it.readText(Charsets.UTF_8)) }

        val mergedManifest = mergeManifests(existingManifest, exportedEntries, now)
        val manifestFile = File(outDir, FastPathBundleCodec.MANIFEST_FILE_NAME)
        manifestFile.writeText(mergedManifest.toJson() + "\n", Charsets.UTF_8)

        writeSha256Sums(outDir)
    }

    @Test
    fun exporterValidationRejectsMissOrStructuralFallbackAndMergesManifests() {
        val goodTraces = listOf(
            SymbolResolutionTrace("class", "k1", ResolveSource.DEXKIT, "La/b;"),
            SymbolResolutionTrace("executable", "k2", ResolveSource.CACHE, "La/b;->c()V"),
            // Duplicate key with later entry keeps consistent map without crashing
            SymbolResolutionTrace("class", "k1", ResolveSource.DEXKIT, "La/b;")
        )
        val entries = validateTracesAndCollectEntries(
            target = ImeTarget.BAIDU,
            versionCode = 7111L,
            traces = goodTraces,
            overlayRuleId = HookRuleCatalog.RULE_BAIDU_OVERLAY_PILL,
            reports = HookRuleCatalog.rulesFor(ImeTarget.BAIDU)
                .filter { it.ruleId != HookRuleCatalog.RULE_BAIDU_OVERLAY_PILL }
                .associate { it.ruleId to HookMatchStatus.ACTIVE }
        )
        assertEquals(2, entries.size)
        assertEquals("class", entries[0].kind)
        assertEquals("executable", entries[1].kind)

        try {
            validateTracesAndCollectEntries(
                target = ImeTarget.BAIDU,
                versionCode = 7111L,
                traces = listOf(
                    SymbolResolutionTrace("class", "k1", ResolveSource.STRUCTURAL_FALLBACK, "Lx/y;")
                ),
                overlayRuleId = HookRuleCatalog.RULE_BAIDU_OVERLAY_PILL,
                reports = HookRuleCatalog.rulesFor(ImeTarget.BAIDU)
                    .filter { it.ruleId != HookRuleCatalog.RULE_BAIDU_OVERLAY_PILL }
                    .associate { it.ruleId to HookMatchStatus.ACTIVE }
            )
            fail("Expected STRUCTURAL_FALLBACK trace to fail FastPath export")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("STRUCTURAL_FALLBACK"))
        }

        val existing = FastPathManifest(
            generatedAt = 100L,
            targets = listOf(
                FastPathManifestEntry(
                    packageName = ImeTarget.BAIDU.packageName,
                    versionCode = 7108L,
                    versionName = "10.6.125.158",
                    fileName = "fastpath-com.baidu.input_mi-7108.json",
                    sha256 = "a".repeat(64),
                    entryCount = 20,
                    generatedAt = 100L
                ),
                FastPathManifestEntry(
                    packageName = ImeTarget.BAIDU.packageName,
                    versionCode = 7111L,
                    versionName = "old",
                    fileName = "fastpath-com.baidu.input_mi-7111.json",
                    sha256 = "b".repeat(64),
                    entryCount = 19,
                    generatedAt = 100L
                )
            )
        )
        val updated = FastPathManifestEntry(
            packageName = ImeTarget.BAIDU.packageName,
            versionCode = 7111L,
            versionName = "10.6.125.171",
            fileName = "fastpath-com.baidu.input_mi-7111.json",
            sha256 = "c".repeat(64),
            entryCount = 22,
            generatedAt = 200L
        )
        val merged = mergeManifests(existing, listOf(updated), generatedAt = 200L)
        assertEquals(2, merged.targets.size)
        assertEquals(7108L, merged.targets[0].versionCode)
        assertEquals(7111L, merged.targets[1].versionCode)
        assertEquals(22, merged.targets[1].entryCount)
        assertEquals("c".repeat(64), merged.targets[1].sha256)

        val outDir = tempFolder.newFolder("fp_export")
        val f1 = File(outDir, "fastpath-com.baidu.input_mi-7111.json").apply { writeText("{}\n") }
        File(outDir, FastPathBundleCodec.MANIFEST_FILE_NAME).writeText(merged.toJson() + "\n")
        writeSha256Sums(outDir)
        val sumsText = File(outDir, FastPathBundleCodec.SHA256_SUMS_FILE_NAME).readText()
        assertTrue(sumsText.contains(f1.name))
        assertTrue(sumsText.contains(FastPathBundleCodec.MANIFEST_FILE_NAME))
    }

    private fun exportSingleApk(spec: ApkExportSpec, generatedAt: Long): FastPathTargetBundle {
        RealApkDexSimulationHarness.clearDatabaseCache()
        val allRulesConfig = PrivacyConfig(allowCloudInput = true)
            .withImeManaged(spec.target, true)
            .withRulesForPackage(spec.target.packageName, { true }, true)
            .withResolveMode(spec.target, SymbolResolveMode.DYNAMIC)

        val session = RealApkDexSimulationHarness.openSimulation(
            target = spec.target,
            apkDir = spec.apkFile.parentFile ?: RealApkDexSimulationHarness.DEFAULT_APK_DIR,
            resolveMode = SymbolResolveMode.DYNAMIC,
            config = allRulesConfig,
            apkFile = spec.apkFile,
            packageVersionCode = spec.versionCode
        )
        try {
            val pack = when (spec.target) {
                ImeTarget.SOGOU -> {
                    SogouHookPack.resetCaches()
                    SogouHookPack
                }
                ImeTarget.BAIDU -> BaiduHookPack
                ImeTarget.XIAOAI -> XiaoAiHookPack
            }
            val result = session.installPack(pack)
            val overlayRuleId = HookRuleCatalog.overlayRuleIdFor(spec.target)
            val reportStatusByRule = result.reports.associate { it.ruleId to it.status }
            val entries = validateTracesAndCollectEntries(
                target = spec.target,
                versionCode = spec.versionCode,
                traces = session.resolutionTraces.toList(),
                overlayRuleId = overlayRuleId,
                reports = reportStatusByRule
            )
            check(entries.isNotEmpty()) {
                "No symbol resolution traces collected for ${spec.target.packageName}@${spec.versionCode}"
            }
            return FastPathTargetBundle(
                schemaVersion = FastPathBundleCodec.SCHEMA_VERSION,
                packageName = spec.target.packageName,
                versionCode = spec.versionCode,
                versionName = spec.versionName,
                generatedAt = generatedAt,
                entries = entries
            )
        } finally {
            RealApkDexSimulationHarness.clearDatabaseCache()
        }
    }

    private fun validateTracesAndCollectEntries(
        target: ImeTarget,
        versionCode: Long,
        traces: List<SymbolResolutionTrace>,
        overlayRuleId: String,
        reports: Map<String, HookMatchStatus>
    ): List<FastPathEntry> {
        val expectedRuleIds = HookRuleCatalog.rulesFor(target)
            .map { it.ruleId }
            .filter { it != overlayRuleId }
        val nonActive = expectedRuleIds.filter { reports[it] != HookMatchStatus.ACTIVE }
        check(nonActive.isEmpty()) {
            val detail = nonActive.joinToString { id -> "$id=${reports[id]}" }
            "FastPath export aborted for ${target.packageName}@$versionCode; non-ACTIVE rules: $detail"
        }

        val badTraces = traces.filter {
            it.source == ResolveSource.MISS || it.source == ResolveSource.STRUCTURAL_FALLBACK
        }
        check(badTraces.isEmpty()) {
            val detail = badTraces.joinToString { "${it.kind}:${it.cacheKey}=${it.source}" }
            "FastPath export aborted for ${target.packageName}@$versionCode; disallowed resolve sources: $detail"
        }

        val unique = linkedMapOf<Pair<String, String>, String>()
        for (trace in traces) {
            if (trace.cacheKey.isBlank() || trace.descriptor.isBlank()) continue
            unique[trace.kind to trace.cacheKey] = trace.descriptor
        }
        return unique.entries
            .map { (key, descriptor) ->
                FastPathEntry(kind = key.first, cacheKey = key.second, descriptor = descriptor)
            }
            .sortedWith(compareBy({ it.kind }, { it.cacheKey }))
    }

    private fun mergeManifests(
        existing: FastPathManifest?,
        exportedEntries: List<FastPathManifestEntry>,
        generatedAt: Long
    ): FastPathManifest {
        val mergedMap = linkedMapOf<Pair<String, Long>, FastPathManifestEntry>()
        existing?.targets?.forEach { entry ->
            mergedMap[entry.packageName to entry.versionCode] = entry
        }
        exportedEntries.forEach { entry ->
            mergedMap[entry.packageName to entry.versionCode] = entry
        }
        val sortedTargets = mergedMap.values.sortedWith(
            compareBy({ it.packageName }, { it.versionCode })
        )
        return FastPathManifest(
            schemaVersion = FastPathBundleCodec.SCHEMA_VERSION,
            generatedAt = generatedAt,
            targets = sortedTargets
        )
    }

    private fun writeSha256Sums(outDir: File) {
        val files = outDir.listFiles()
            ?.filter {
                it.isFile && (it.name == FastPathBundleCodec.MANIFEST_FILE_NAME ||
                    (it.name.startsWith("fastpath-") && it.name.endsWith(".json")))
            }
            ?.sortedBy { it.name }
            .orEmpty()
        val content = buildString {
            for (file in files) {
                val sha = FastPathBundleCodec.sha256Hex(file.readBytes())
                append(sha).append("  ").append(file.name).append('\n')
            }
        }
        File(outDir, FastPathBundleCodec.SHA256_SUMS_FILE_NAME).writeText(content, Charsets.UTF_8)
    }

    private fun loadExportSpecs(apkDir: File, targetsJsonPath: String?): List<ApkExportSpec> {
        if (!targetsJsonPath.isNullOrBlank()) {
            val file = File(targetsJsonPath)
            require(file.isFile) { "Missing targetsJson file: ${file.absolutePath}" }
            val array = JSONArray(file.readText(Charsets.UTF_8))
            return buildList {
                for (i in 0 until array.length()) {
                    val obj: JSONObject = array.getJSONObject(i)
                    val pkg = obj.getString("packageName")
                    val target = ImeTarget.fromPackage(pkg)
                        ?: throw IllegalArgumentException("Unknown IME package in targetsJson: $pkg")
                    val apkFile = File(obj.getString("apkPath"))
                    add(
                        ApkExportSpec(
                            target = target,
                            versionCode = obj.getLong("versionCode"),
                            versionName = obj.optString("versionName", ""),
                            apkFile = apkFile
                        )
                    )
                }
            }
        }

        val knownVersionNames = mapOf(
            (ImeTarget.SOGOU to 20160L) to "10.32.21.202609081832",
            (ImeTarget.BAIDU to 7108L) to "10.6.125.158",
            (ImeTarget.BAIDU to 7111L) to "10.6.125.171",
            (ImeTarget.XIAOAI to 21363L) to "0.2.1363.60772063",
            (ImeTarget.XIAOAI to 21448L) to "0.2.1448.5cf769fe"
        )
        return RealApkDexSimulationHarness.APK_FILENAMES_BY_VERSION.entries.mapNotNull { (key, fileName) ->
            val file = File(apkDir, fileName)
            if (!file.isFile) return@mapNotNull null
            ApkExportSpec(
                target = key.first,
                versionCode = key.second,
                versionName = knownVersionNames[key].orEmpty(),
                apkFile = file
            )
        }
    }
}
