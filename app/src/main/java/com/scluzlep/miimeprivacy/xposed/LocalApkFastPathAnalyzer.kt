package com.scluzlep.miimeprivacy.xposed

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.scluzlep.miimeprivacy.config.PrivacyConfig
import com.scluzlep.miimeprivacy.config.SymbolResolveMode
import com.scluzlep.miimeprivacy.model.HookMatchStatus
import com.scluzlep.miimeprivacy.model.HookRuleCatalog
import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.ui.viewmodel.InstalledImeInfo
import com.scluzlep.miimeprivacy.xposed.targets.BaiduHookPack
import com.scluzlep.miimeprivacy.xposed.targets.SogouHookPack
import com.scluzlep.miimeprivacy.xposed.targets.XiaoAiHookPack
import dalvik.system.PathClassLoader
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.Collections

data class LocalAnalysisReport(
    val target: ImeTarget,
    val versionCode: Long,
    val versionName: String,
    val sourceDir: String,
    val bundle: FastPathTargetBundle?,
    val activeRuleCount: Int,
    val totalNonOverlayRuleCount: Int,
    val fallbackRuleIds: List<String>,
    val failedOrDegradedRules: List<String>,
    val missTraces: List<String>,
    val structuralFallbackTraces: List<String>
) {
    val entryCount: Int get() = bundle?.entries?.size ?: 0
    val isCompleteSuccess: Boolean
        get() = bundle != null && missTraces.isEmpty() && failedOrDegradedRules.isEmpty()

    fun formatSummary(): String {
        val base = "${target.displayName} ($versionCode)：命中规则 $activeRuleCount/$totalNonOverlayRuleCount · 生成 $entryCount 项 FastPath"
        val issues = buildList {
            if (missTraces.isNotEmpty()) {
                add("MISS(${missTraces.size}): ${missTraces.take(4).joinToString("、")}" + if (missTraces.size > 4) " 等" else "")
            }
            if (failedOrDegradedRules.isNotEmpty()) {
                add("异常规则(${failedOrDegradedRules.size}): ${failedOrDegradedRules.take(3).joinToString("、")}")
            }
            if (structuralFallbackTraces.isNotEmpty()) {
                add("结构兜底(${structuralFallbackTraces.size})")
            }
        }
        return if (issues.isEmpty()) base else "$base；${issues.joinToString("；")}"
    }
}

/**
 * Runs offline DexKit analysis inside the module App process against an installed target IME's
 * APK (`ApplicationInfo.sourceDir` + splits) using the module's bundled `libdexkit.so`.
 *
 * Produces a [FastPathTargetBundle] (`origin = LOCAL_PREWARM`) that can be pushed to hooked IME
 * processes via libxposed API 102 before first keyboard popup, or exported to submit upstream.
 */
object LocalApkFastPathAnalyzer {

    private const val TAG = "MiImeLocalAnalyzer"
    const val EXPORTS_DIR_NAME = "fastpath-exports"

    private val analyzerLock = Any()

    fun needsLocalFastPathPrewarm(
        info: InstalledImeInfo,
        installedBundles: List<FastPathTargetBundle>
    ): Boolean {
        if (!info.installed || info.versionCode <= 0L) return false
        if (info.versionCode in info.target.testedVersionCodes) return false
        return installedBundles.none {
            it.packageName == info.target.packageName && it.versionCode == info.versionCode
        }
    }

    fun analyzeInstalledTarget(context: Context, target: ImeTarget): Result<LocalAnalysisReport> = runCatching {
        val appCtx = context.applicationContext ?: context
        val pm = appCtx.packageManager
        val targetAppInfo = pm.getApplicationInfo(target.packageName, 0)
        val (versionCode, versionName) = readPackageVersion(pm, target.packageName)
        require(versionCode > 0L) {
            "无法读取 ${target.displayName} 版本号"
        }
        val apkPaths = buildList {
            targetAppInfo.sourceDir?.takeIf { it.isNotBlank() }?.let(::add)
            targetAppInfo.splitSourceDirs?.filter { it.isNotBlank() }?.let(::addAll)
        }.distinct()
        require(apkPaths.isNotEmpty()) {
            "${target.displayName} 未提供有效的 sourceDir"
        }
        val targetClassLoader = PathClassLoader(
            apkPaths.joinToString(File.pathSeparator),
            Context::class.java.classLoader
        )
        analyzeWithComponents(
            target = target,
            targetAppInfo = targetAppInfo,
            moduleAppInfo = appCtx.applicationInfo,
            classLoader = targetClassLoader,
            versionCode = versionCode,
            versionName = versionName
        )
    }

    fun analyzeWithComponents(
        target: ImeTarget,
        targetAppInfo: ApplicationInfo,
        moduleAppInfo: ApplicationInfo,
        classLoader: ClassLoader,
        versionCode: Long,
        versionName: String,
        dexKitExecutorOverride: DexKitExecutor? = null,
        generatedAt: Long = System.currentTimeMillis()
    ): LocalAnalysisReport {
        synchronized(analyzerLock) {
            val allRulesConfig = PrivacyConfig(allowCloudInput = true)
                .withImeManaged(target, true)
                .withRulesForPackage(target.packageName, { true }, true)
                .withResolveMode(target, SymbolResolveMode.DYNAMIC)

            val traces = Collections.synchronizedList(mutableListOf<SymbolResolutionTrace>())
            val ephemeralPrefs = AnalysisInMemoryPrefs()
            val dryRunXposed = DryRunXposedInterface(moduleAppInfo)
            val registry = HookRegistry(
                xposed = dryRunXposed,
                target = target,
                appInfo = targetAppInfo,
                packageVersionCode = versionCode,
                packageVersionName = versionName,
                processName = "${target.packageName}:fastpath-analyzer",
                dexKitExecutorOverride = dexKitExecutorOverride,
                symbolPrefsOverride = ephemeralPrefs,
                onResolveTrace = { trace -> traces.add(trace) },
                skipHookRegistration = true,
                resolveModeOverride = SymbolResolveMode.DYNAMIC
            )

            val result = ConfigBridge.withAnalysisConfig(allRulesConfig) {
                if (target == ImeTarget.SOGOU) {
                    SogouHookPack.resetCaches()
                }
                try {
                    val pack = when (target) {
                        ImeTarget.SOGOU -> SogouHookPack
                        ImeTarget.BAIDU -> BaiduHookPack
                        ImeTarget.XIAOAI -> XiaoAiHookPack
                    }
                    pack.install(
                        context = null,
                        classLoader = classLoader,
                        appInfo = targetAppInfo,
                        registry = registry
                    )
                } finally {
                    if (target == ImeTarget.SOGOU) {
                        SogouHookPack.resetCaches()
                    }
                }
            }

            val overlayRuleId = HookRuleCatalog.overlayRuleIdFor(target)
            val nonOverlayReports = result.reports.filter { it.ruleId != overlayRuleId }
            val expectedCount = HookRuleCatalog.rulesFor(target).count { it.ruleId != overlayRuleId }

            val activeCount = nonOverlayReports.count {
                it.status == HookMatchStatus.ACTIVE || it.status == HookMatchStatus.FALLBACK
            }
            val fallbackRules = nonOverlayReports
                .filter { it.status == HookMatchStatus.FALLBACK }
                .map { it.ruleId }
            val issueRules = nonOverlayReports
                .filter {
                    it.status == HookMatchStatus.FAILED ||
                        it.status == HookMatchStatus.DEGRADED ||
                        it.status == HookMatchStatus.PENDING
                }
                .map { "${it.ruleId}(${it.status.name})" }

            val snapshotTraces = synchronized(traces) { traces.toList() }
            val missList = snapshotTraces
                .filter { it.source == ResolveSource.MISS }
                .map { "${it.kind}:${it.cacheKey}" }
                .distinct()
            val structuralList = snapshotTraces
                .filter { it.source == ResolveSource.STRUCTURAL_FALLBACK }
                .map { "${it.kind}:${it.cacheKey}" }
                .distinct()

            val entryMap = linkedMapOf<Pair<String, String>, String>()
            for (trace in snapshotTraces) {
                if (trace.source == ResolveSource.MISS) continue
                if (trace.cacheKey.isBlank() || trace.descriptor.isBlank()) continue
                entryMap[trace.kind to trace.cacheKey] = trace.descriptor
            }
            val entries = entryMap.entries
                .map { (key, descriptor) ->
                    FastPathEntry(kind = key.first, cacheKey = key.second, descriptor = descriptor)
                }
                .sortedWith(compareBy({ it.kind }, { it.cacheKey }))

            val bundle = if (entries.isNotEmpty()) {
                FastPathTargetBundle(
                    schemaVersion = FastPathBundleCodec.SCHEMA_VERSION,
                    packageName = target.packageName,
                    versionCode = versionCode,
                    versionName = versionName,
                    generatedAt = generatedAt,
                    entries = entries,
                    origin = FastPathBundleCodec.ORIGIN_LOCAL_PREWARM
                )
            } else {
                null
            }

            return LocalAnalysisReport(
                target = target,
                versionCode = versionCode,
                versionName = versionName,
                sourceDir = targetAppInfo.sourceDir.orEmpty(),
                bundle = bundle,
                activeRuleCount = activeCount,
                totalNonOverlayRuleCount = expectedCount,
                fallbackRuleIds = fallbackRules,
                failedOrDegradedRules = issueRules,
                missTraces = missList,
                structuralFallbackTraces = structuralList
            )
        }
    }

    fun exportBundleToAppStorage(context: Context, bundle: FastPathTargetBundle): Result<File> = runCatching {
        val exportDir = File(context.filesDir, EXPORTS_DIR_NAME).apply {
            if (!exists() && !mkdirs()) {
                error("无法创建导出目录：$absolutePath")
            }
        }
        val fileName = FastPathBundleCodec.bundleFileName(bundle.packageName, bundle.versionCode)
        val outFile = File(exportDir, fileName)
        // Export upstream-friendly bundle JSON with canonical REMOTE schema formatting
        val exportBundle = bundle.copy(origin = FastPathBundleCodec.ORIGIN_REMOTE)
        outFile.writeText(exportBundle.toJson() + "\n", Charsets.UTF_8)
        outFile
    }

    @Suppress("DEPRECATION")
    private fun readPackageVersion(pm: PackageManager, packageName: String): Pair<Long, String> {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getPackageInfo(packageName, 0)
        }
        return info.longVersionCode to info.versionName.orEmpty()
    }

    private class DryRunXposedInterface(
        private val moduleAppInfo: ApplicationInfo
    ) : XposedInterface {
        override fun getFrameworkName(): String = "MiImeLocalAnalyzer"
        override fun getFrameworkVersion(): String = "102.0"
        override fun getFrameworkVersionCode(): Long = 10200L
        override fun getFrameworkProperties(): Long = 0L

        override fun hook(executable: Executable): XposedInterface.HookBuilder =
            object : XposedInterface.HookBuilder {
                override fun setPriority(priority: Int): XposedInterface.HookBuilder = this
                override fun setExceptionMode(mode: XposedInterface.ExceptionMode): XposedInterface.HookBuilder = this
                override fun setId(id: String?): XposedInterface.HookBuilder = this
                override fun intercept(hooker: XposedInterface.Hooker): XposedInterface.HookHandle =
                    object : XposedInterface.HookHandle {
                        override fun getExecutable(): Executable = executable
                        override fun unhook() = Unit
                        override fun getId(): String? = null
                        override fun replaceHook(newHooker: XposedInterface.Hooker): XposedInterface.HookHandle = this
                    }
            }

        override fun hookClassInitializer(clazz: Class<*>): XposedInterface.HookBuilder {
            val ctor = clazz.declaredConstructors.firstOrNull() ?: Any::class.java.getDeclaredConstructor()
            return hook(ctor)
        }

        override fun deoptimize(executable: Executable): Boolean = false

        override fun getInvoker(method: Method): XposedInterface.Invoker<*, Method> {
            throw UnsupportedOperationException("Invoker not supported during offline analysis")
        }

        override fun <T : Any?> getInvoker(constructor: Constructor<T>): XposedInterface.CtorInvoker<T> {
            throw UnsupportedOperationException("CtorInvoker not supported during offline analysis")
        }

        override fun log(priority: Int, tag: String?, msg: String) {
            Log.println(priority, tag ?: TAG, msg)
        }

        override fun log(priority: Int, tag: String?, msg: String, t: Throwable?) {
            if (t != null) {
                Log.println(priority, tag ?: TAG, "$msg\n${Log.getStackTraceString(t)}")
            } else {
                Log.println(priority, tag ?: TAG, msg)
            }
        }

        override fun getModuleApplicationInfo(): ApplicationInfo = moduleAppInfo
        override fun getRemotePreferences(name: String): SharedPreferences = AnalysisInMemoryPrefs()
        override fun listRemoteFiles(): Array<String> = emptyArray()
        override fun openRemoteFile(name: String): ParcelFileDescriptor = throw FileNotFoundException(name)
    }

    private class AnalysisInMemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()

        @Synchronized
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()

        @Synchronized
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        @Synchronized
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues

        @Synchronized
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue

        @Synchronized
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue

        @Synchronized
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue

        @Synchronized
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue

        @Synchronized
        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removals = hashSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removals.add(key)
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                synchronized(this@AnalysisInMemoryPrefs) {
                    if (clearAll) map.clear()
                    removals.forEach { map.remove(it) }
                    map.putAll(pending)
                }
            }
        }
    }
}
