package com.scluzlep.miimeprivacy.bridge

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import com.scluzlep.miimeprivacy.config.ConfigContract
import com.scluzlep.miimeprivacy.config.PrivacyConfig
import com.scluzlep.miimeprivacy.model.ImeRuntimeDiagnostics
import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.tile.CloudToggleTileService
import com.scluzlep.miimeprivacy.xposed.FastPathBundleCodec
import com.scluzlep.miimeprivacy.xposed.FastPathTargetBundle
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ServiceUiState(
    val isServiceBound: Boolean = false,
    val frameworkName: String = "",
    val frameworkVersion: String = "",
    val frameworkVersionCode: Long = 0L,
    val apiVersion: Int = 0,
    val scopePackages: List<String> = emptyList(),
    val runningTargets: List<HookedTarget> = emptyList(),
    val scopeRequestMessage: String = "",
    val hotReloadStatusMessage: String = ""
)

/**
 * Central coordinator in the module app process bridging `XposedService` (`RemotePreferences`,
 * scope queries, hot reload), local mirror preferences, IME diagnostics, and the QS Tile.
 */
object XposedServiceManager {

    private val initialized = AtomicBoolean(false)
    private val configLock = Any()
    private val diagLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var mirrorPrefs: SharedPreferences? = null

    @Volatile
    private var diagnosticsPrefs: SharedPreferences? = null

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var fastPathMirrorPrefs: SharedPreferences? = null

    @Volatile
    private var remoteFastPathPrefs: SharedPreferences? = null

    @Volatile
    private var xposedService: XposedService? = null

    private val _config = MutableStateFlow(PrivacyConfig())
    val config: StateFlow<PrivacyConfig> = _config.asStateFlow()

    private val _serviceState = MutableStateFlow(ServiceUiState())
    val serviceState: StateFlow<ServiceUiState> = _serviceState.asStateFlow()

    private val _diagnostics = MutableStateFlow<Map<ImeTarget, ImeRuntimeDiagnostics>>(emptyMap())
    val diagnostics: StateFlow<Map<ImeTarget, ImeRuntimeDiagnostics>> = _diagnostics.asStateFlow()

    private val _installedRemoteFastPath = MutableStateFlow<List<FastPathTargetBundle>>(emptyList())
    val installedRemoteFastPath: StateFlow<List<FastPathTargetBundle>> = _installedRemoteFastPath.asStateFlow()

    private val remotePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
        synchronized(configLock) {
            val remote = runCatching { PrivacyConfig.fromSharedPreferences(prefs) }.getOrNull() ?: return@synchronized
            val merged = PrivacyConfig.mergeNewer(_config.value, remote)
            if (merged != _config.value) {
                _config.value = merged
                mirrorPrefs?.let { runCatching { merged.toSharedPreferences(it, commitSync = false) } }
                requestTileUpdate()
            }
        }
    }

    private val serviceListener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            xposedService = service
            val rPrefs = runCatching { service.getRemotePreferences(ConfigContract.REMOTE_PREFS_NAME) }.getOrNull()
            val fpPrefs = runCatching { service.getRemotePreferences(ConfigContract.REMOTE_FASTPATH_PREFS_NAME) }.getOrNull()
            synchronized(configLock) {
                if (remotePrefs !== rPrefs) {
                    runCatching { remotePrefs?.unregisterOnSharedPreferenceChangeListener(remotePrefsListener) }
                    remotePrefs = rPrefs
                    if (rPrefs != null) {
                        runCatching { rPrefs.registerOnSharedPreferenceChangeListener(remotePrefsListener) }
                    }
                }
                remoteFastPathPrefs = fpPrefs
                if (fpPrefs != null) {
                    syncMirrorFastPathToRemoteLocked(fpPrefs, service)
                } else {
                    syncMirrorFastPathToRemoteFiles(service, readFastPathBundles(fastPathMirrorPrefs))
                }
                if (rPrefs != null) {
                    val remote = runCatching { PrivacyConfig.fromSharedPreferences(rPrefs) }.getOrDefault(PrivacyConfig())
                    val local = _config.value
                    val merged = PrivacyConfig.mergeNewer(local, remote)
                    _config.value = merged
                    if (merged.updatedAtMs > remote.updatedAtMs || !rPrefs.contains(ConfigContract.KEY_CONFIG_JSON)) {
                        runCatching { merged.toSharedPreferences(rPrefs, commitSync = false) }
                    }
                    if (merged.updatedAtMs > local.updatedAtMs) {
                        mirrorPrefs?.let { runCatching { merged.toSharedPreferences(it, commitSync = false) } }
                    }
                }
            }
            refreshServiceState(service)
            requestTileUpdate()
        }

        override fun onServiceDied(service: XposedService) {
            if (xposedService === service) {
                synchronized(configLock) {
                    runCatching { remotePrefs?.unregisterOnSharedPreferenceChangeListener(remotePrefsListener) }
                    remotePrefs = null
                    remoteFastPathPrefs = null
                }
                xposedService = null
                _serviceState.value = ServiceUiState(isServiceBound = false)
            }
        }
    }

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        appContext = appCtx

        val mPrefs = appCtx.getSharedPreferences(ConfigContract.MIRROR_PREFS_NAME, Context.MODE_PRIVATE)
        val dPrefs = appCtx.getSharedPreferences(ConfigContract.DIAGNOSTICS_PREFS_NAME, Context.MODE_PRIVATE)
        val fpMirror = appCtx.getSharedPreferences(ConfigContract.MIRROR_FASTPATH_PREFS_NAME, Context.MODE_PRIVATE)
        mirrorPrefs = mPrefs
        diagnosticsPrefs = dPrefs
        fastPathMirrorPrefs = fpMirror

        synchronized(configLock) {
            _config.value = PrivacyConfig.fromSharedPreferences(mPrefs)
            _installedRemoteFastPath.value = readFastPathBundles(fpMirror)
        }
        synchronized(diagLock) {
            val restored = buildMap {
                for (target in ImeTarget.entries) {
                    val raw = dPrefs.getString(ConfigContract.KEY_DIAGNOSTICS_PREFIX + target.name, null)
                    val parsed = ImeRuntimeDiagnostics.fromJson(raw)
                    if (parsed != null) put(target, parsed)
                }
            }
            _diagnostics.value = restored
        }

        runCatching {
            XposedServiceHelper.registerListener(serviceListener)
        }
    }

    fun updateConfig(newConfig: PrivacyConfig): PrivacyConfig {
        val committed: PrivacyConfig
        synchronized(configLock) {
            val stamp = PrivacyConfig.nextTimestamp(maxOf(_config.value.updatedAtMs, newConfig.updatedAtMs))
            committed = newConfig.sanitized().copy(updatedAtMs = stamp)
            _config.value = committed
            mirrorPrefs?.let { runCatching { committed.toSharedPreferences(it, commitSync = false) } }
            remotePrefs?.let { runCatching { committed.toSharedPreferences(it, commitSync = false) } }
        }
        requestTileUpdate()
        return committed
    }

    fun updateConfig(transform: (PrivacyConfig) -> PrivacyConfig): PrivacyConfig {
        val committed: PrivacyConfig
        synchronized(configLock) {
            val current = _config.value
            val candidate = transform(current)
            val stamp = PrivacyConfig.nextTimestamp(maxOf(current.updatedAtMs, candidate.updatedAtMs))
            committed = candidate.sanitized().copy(updatedAtMs = stamp)
            _config.value = committed
            mirrorPrefs?.let { runCatching { committed.toSharedPreferences(it, commitSync = false) } }
            remotePrefs?.let { runCatching { committed.toSharedPreferences(it, commitSync = false) } }
        }
        requestTileUpdate()
        return committed
    }

    fun onConfigPushedFromIme(pushedConfig: PrivacyConfig): PrivacyConfig {
        val merged: PrivacyConfig
        val changed: Boolean
        synchronized(configLock) {
            val current = _config.value
            merged = PrivacyConfig.mergeNewer(current, pushedConfig)
            changed = merged.updatedAtMs > current.updatedAtMs
            if (changed) {
                _config.value = merged
                mirrorPrefs?.let { runCatching { merged.toSharedPreferences(it, commitSync = false) } }
                remotePrefs?.let { runCatching { merged.toSharedPreferences(it, commitSync = false) } }
            }
        }
        if (changed) {
            requestTileUpdate()
        }
        return merged
    }

    fun onDiagnosticsPushedFromIme(diagnostics: ImeRuntimeDiagnostics) {
        synchronized(diagLock) {
            val currentMap = _diagnostics.value
            val existing = currentMap[diagnostics.target]
            if (existing != null && diagnostics.lastUpdatedAtMs < existing.lastUpdatedAtMs) {
                return
            }
            val nextMap = currentMap.toMutableMap().apply {
                put(diagnostics.target, diagnostics)
            }
            _diagnostics.value = nextMap
            diagnosticsPrefs?.edit()
                ?.putString(ConfigContract.KEY_DIAGNOSTICS_PREFIX + diagnostics.target.name, diagnostics.toJson())
                ?.apply()
        }
    }

    fun refreshServiceStatus() {
        val service = xposedService ?: return
        refreshServiceState(service)
    }

    fun clearSymbolCacheForTarget(target: ImeTarget): String {
        updateConfig { current ->
            val stamp = PrivacyConfig.nextTimestamp(current.updatedAtMs)
            current.withCacheResetAtMs(target, stamp).copy(updatedAtMs = stamp)
        }
        val running = _serviceState.value.runningTargets.any { proc ->
            val name = runCatching { proc.processName }.getOrDefault("")
            name == target.packageName || name.startsWith("${target.packageName}:")
        }
        if (!running) {
            synchronized(diagLock) {
                val currentMap = _diagnostics.value
                val existing = currentMap[target]
                if (existing != null) {
                    val cleared = existing.copy(cachedSymbolCount = 0)
                    _diagnostics.value = currentMap.toMutableMap().apply { put(target, cleared) }
                    diagnosticsPrefs?.edit()
                        ?.putString(ConfigContract.KEY_DIAGNOSTICS_PREFIX + target.name, cleared.toJson())
                        ?.apply()
                }
            }
            return "已清除 ${target.displayName} 符号缓存，下次启动时重新分析"
        }
        return "已清除 ${target.displayName} 符号缓存，正在重新分析…"
    }

    fun saveRemoteFastPathBundles(bundles: List<FastPathTargetBundle>): Int {
        if (bundles.isEmpty()) return 0
        synchronized(configLock) {
            writeFastPathBundlesToPrefs(fastPathMirrorPrefs, bundles)
            writeFastPathBundlesToPrefs(remoteFastPathPrefs, bundles)
            xposedService?.let { writeFastPathBundlesToRemoteFiles(it, bundles) }
            _installedRemoteFastPath.value = readFastPathBundles(fastPathMirrorPrefs)
        }
        updateConfig { current ->
            val stamp = PrivacyConfig.nextTimestamp(maxOf(current.updatedAtMs, current.fastPathUpdatedAtMs))
            current.copy(fastPathUpdatedAtMs = stamp, updatedAtMs = stamp)
        }
        return bundles.size
    }

    fun clearRemoteFastPathBundles(packageName: String? = null): Int {
        val removedCount: Int
        synchronized(configLock) {
            removedCount = removeFastPathBundlesFromPrefs(fastPathMirrorPrefs, packageName)
            removeFastPathBundlesFromPrefs(remoteFastPathPrefs, packageName)
            xposedService?.let { removeFastPathRemoteFiles(it, packageName) }
            _installedRemoteFastPath.value = readFastPathBundles(fastPathMirrorPrefs)
        }
        if (removedCount > 0) {
            updateConfig { current ->
                val stamp = PrivacyConfig.nextTimestamp(maxOf(current.updatedAtMs, current.fastPathUpdatedAtMs))
                current.copy(fastPathUpdatedAtMs = stamp, updatedAtMs = stamp)
            }
        }
        return removedCount
    }

    private fun readFastPathBundles(prefs: SharedPreferences?): List<FastPathTargetBundle> {
        if (prefs == null) return emptyList()
        return runCatching {
            prefs.all.entries.mapNotNull { (key, value) ->
                if (FastPathBundleCodec.parseRemotePrefsKey(key) == null) return@mapNotNull null
                val raw = value as? String ?: return@mapNotNull null
                FastPathBundleCodec.decodeTargetBundle(raw)
            }.sortedWith(compareBy({ it.packageName }, { it.versionCode }))
        }.getOrDefault(emptyList())
    }

    private fun writeFastPathBundlesToPrefs(prefs: SharedPreferences?, bundles: List<FastPathTargetBundle>) {
        if (prefs == null) return
        runCatching {
            val editor = prefs.edit()
            for (bundle in bundles) {
                val key = FastPathBundleCodec.remotePrefsKey(bundle.packageName, bundle.versionCode)
                editor.putString(key, bundle.toJson())
            }
            editor.apply()
        }
    }

    private fun removeFastPathBundlesFromPrefs(prefs: SharedPreferences?, packageName: String?): Int {
        if (prefs == null) return 0
        return runCatching {
            val keysToRemove = prefs.all.keys.filter { key ->
                val parsed = FastPathBundleCodec.parseRemotePrefsKey(key) ?: return@filter false
                packageName == null || parsed.first == packageName
            }
            if (keysToRemove.isNotEmpty()) {
                val editor = prefs.edit()
                keysToRemove.forEach { editor.remove(it) }
                editor.apply()
            }
            keysToRemove.size
        }.getOrDefault(0)
    }

    private fun syncMirrorFastPathToRemoteLocked(remoteFpPrefs: SharedPreferences, service: XposedService) {
        val bundles = readFastPathBundles(fastPathMirrorPrefs)
        runCatching {
            val existingKeys = remoteFpPrefs.all.keys.filter { FastPathBundleCodec.parseRemotePrefsKey(it) != null }
            val desiredMap = bundles.associateBy { FastPathBundleCodec.remotePrefsKey(it.packageName, it.versionCode) }
            val editor = remoteFpPrefs.edit()
            for (oldKey in existingKeys) {
                if (oldKey !in desiredMap) {
                    editor.remove(oldKey)
                }
            }
            for ((key, bundle) in desiredMap) {
                editor.putString(key, bundle.toJson())
            }
            editor.apply()
        }
        syncMirrorFastPathToRemoteFiles(service, bundles)
    }

    private fun writeFastPathBundlesToRemoteFiles(service: XposedService, bundles: List<FastPathTargetBundle>) {
        for (bundle in bundles) {
            val fileName = FastPathBundleCodec.bundleFileName(bundle.packageName, bundle.versionCode)
            runCatching {
                runCatching { service.deleteRemoteFile(fileName) }
                val pfd = service.openRemoteFile(fileName)
                ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                    out.write((bundle.toJson() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        }
    }

    private fun removeFastPathRemoteFiles(service: XposedService, packageName: String?) {
        runCatching {
            val files = service.listRemoteFiles().orEmpty()
            val prefix = if (packageName.isNullOrBlank()) "fastpath-" else "fastpath-${packageName.trim()}-"
            for (fileName in files) {
                if (fileName.startsWith(prefix) && fileName.endsWith(".json")) {
                    runCatching { service.deleteRemoteFile(fileName) }
                }
            }
        }
    }

    private fun syncMirrorFastPathToRemoteFiles(service: XposedService, bundles: List<FastPathTargetBundle>) {
        val desiredFileNames = bundles.map { FastPathBundleCodec.bundleFileName(it.packageName, it.versionCode) }.toSet()
        runCatching {
            val existing = service.listRemoteFiles().orEmpty()
            for (fileName in existing) {
                if (fileName.startsWith("fastpath-") && fileName.endsWith(".json") && fileName !in desiredFileNames) {
                    runCatching { service.deleteRemoteFile(fileName) }
                }
            }
        }
        writeFastPathBundlesToRemoteFiles(service, bundles)
    }

    fun requestScopeForAll(onResult: ((approved: Boolean, message: String) -> Unit)? = null) {
        val service = xposedService
        if (service == null) {
            val msg = "XposedService 未连接，请在 LSPosed 管理器中启用模块作用域"
            _serviceState.value = _serviceState.value.copy(scopeRequestMessage = msg)
            onResult?.invoke(false, msg)
            return
        }
        val targetPackages = ImeTarget.entries.map { it.packageName }
        runCatching {
            service.requestScope(targetPackages, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: MutableList<String>) {
                    refreshServiceState(service)
                    val msg = "已获作用域授权：${approved.joinToString()}"
                    _serviceState.value = _serviceState.value.copy(scopeRequestMessage = msg)
                    onResult?.invoke(true, msg)
                }

                override fun onScopeRequestFailed(message: String) {
                    val msg = "作用域申请失败：$message"
                    _serviceState.value = _serviceState.value.copy(scopeRequestMessage = msg)
                    onResult?.invoke(false, msg)
                }
            })
        }.onFailure { err ->
            val msg = "作用域申请异常：${err.message ?: err.javaClass.simpleName}"
            _serviceState.value = _serviceState.value.copy(scopeRequestMessage = msg)
            onResult?.invoke(false, msg)
        }
    }

    fun hotReloadAll(onComplete: ((String) -> Unit)? = null) {
        val service = xposedService
        if (service == null) {
            val msg = "XposedService 未连接，无法热重载"
            _serviceState.value = _serviceState.value.copy(hotReloadStatusMessage = msg)
            onComplete?.invoke(msg)
            return
        }
        val targets = runCatching { service.getRunningTargets() }.getOrDefault(emptyList())
        if (targets.isEmpty()) {
            val msg = "当前没有运行中的已注入输入法进程"
            _serviceState.value = _serviceState.value.copy(hotReloadStatusMessage = msg)
            onComplete?.invoke(msg)
            return
        }
        val remaining = AtomicInteger(targets.size)
        val summary = java.util.Collections.synchronizedList(mutableListOf<String>())
        for (target in targets) {
            runCatching {
                service.hotReloadModule(target, null) { hookedTarget, result ->
                    val status = result.status()
                    val detail = result.message().orEmpty()
                    summary.add(
                        "${hookedTarget.processName}: ${status.name}" +
                            if (detail.isNotBlank()) " ($detail)" else ""
                    )
                    if (remaining.decrementAndGet() == 0) {
                        refreshServiceState(service)
                        val combined = summary.joinToString("; ")
                        _serviceState.value = _serviceState.value.copy(hotReloadStatusMessage = combined)
                        onComplete?.invoke(combined)
                    }
                }
            }.onFailure { err ->
                summary.add("${target.processName}: FAILED (${err.message ?: "error"})")
                if (remaining.decrementAndGet() == 0) {
                    refreshServiceState(service)
                    val combined = summary.joinToString("; ")
                    _serviceState.value = _serviceState.value.copy(hotReloadStatusMessage = combined)
                    onComplete?.invoke(combined)
                }
            }
        }
    }

    fun requestTileUpdate() {
        val ctx = appContext ?: return
        runCatching {
            TileService.requestListeningState(
                ctx,
                ComponentName(ctx, CloudToggleTileService::class.java)
            )
        }
    }

    private fun refreshServiceState(service: XposedService) {
        val scope = runCatching { service.scope }.getOrDefault(emptyList())
        val targets = runCatching { service.getRunningTargets() }.getOrDefault(emptyList())
        _serviceState.value = _serviceState.value.copy(
            isServiceBound = true,
            frameworkName = runCatching { service.frameworkName }.getOrDefault(""),
            frameworkVersion = runCatching { service.frameworkVersion }.getOrDefault(""),
            frameworkVersionCode = runCatching { service.frameworkVersionCode }.getOrDefault(0L),
            apiVersion = runCatching { service.apiVersion }.getOrDefault(0),
            scopePackages = scope,
            runningTargets = targets
        )
    }
}
