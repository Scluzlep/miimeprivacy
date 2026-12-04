package com.scluzlep.miimeprivacy.xposed

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Single resolved symbol entry inside a downloadable or remote FastPath descriptor bundle.
 */
data class FastPathEntry(
    val kind: String,
    val cacheKey: String,
    val descriptor: String
)

/**
 * Version-pinned FastPath symbol descriptor bundle for a single target IME package + versionCode.
 * Produced by CI/local headless exporter using SymbolResolveMode.DYNAMIC against real APKs, and
 * pushed from the module App to hooked IME processes via libxposed API 102 remote preferences/files.
 */
data class FastPathTargetBundle(
    val schemaVersion: Int = FastPathBundleCodec.SCHEMA_VERSION,
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val generatedAt: Long,
    val entries: List<FastPathEntry>,
    val origin: String = FastPathBundleCodec.ORIGIN_REMOTE
) {
    private val lookupMap: Map<Pair<String, String>, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildMap(this@FastPathTargetBundle.entries.size) {
            for (item in this@FastPathTargetBundle.entries) {
                if (item.kind.isNotBlank() && item.cacheKey.isNotBlank() && item.descriptor.isNotBlank()) {
                    put(item.kind to item.cacheKey, item.descriptor)
                }
            }
        }
    }

    fun findDescriptor(kind: String, cacheKey: String): String? {
        return lookupMap[kind to cacheKey]
    }

    fun toJson(): String = FastPathBundleCodec.encodeTargetBundle(this)
}

/**
 * Metadata record for one downloadable FastPath target bundle listed in fastpath-manifest.json.
 */
data class FastPathManifestEntry(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val fileName: String,
    val sha256: String,
    val entryCount: Int,
    val generatedAt: Long
)

/**
 * Index manifest published to the rolling `fastpath-latest` release.
 */
data class FastPathManifest(
    val schemaVersion: Int = FastPathBundleCodec.SCHEMA_VERSION,
    val generatedAt: Long,
    val targets: List<FastPathManifestEntry>
) {
    fun findTarget(packageName: String, versionCode: Long): FastPathManifestEntry? {
        return targets.firstOrNull { it.packageName == packageName && it.versionCode == versionCode }
    }

    fun toJson(): String = FastPathBundleCodec.encodeManifest(this)
}

object FastPathBundleCodec {
    const val SCHEMA_VERSION: Int = 1
    const val MANIFEST_FILE_NAME: String = "fastpath-manifest.json"
    const val SHA256_SUMS_FILE_NAME: String = "SHA256SUMS.txt"
    const val ORIGIN_REMOTE: String = "REMOTE"
    const val ORIGIN_LOCAL_PREWARM: String = "LOCAL_PREWARM"

    private const val REMOTE_KEY_PREFIX: String = "fastpath:"

    fun bundleFileName(packageName: String, versionCode: Long): String {
        return "fastpath-${packageName.trim()}-${versionCode}.json"
    }

    fun remotePrefsKey(packageName: String, versionCode: Long): String {
        return "$REMOTE_KEY_PREFIX${packageName.trim()}:$versionCode"
    }

    fun parseRemotePrefsKey(key: String): Pair<String, Long>? {
        if (!key.startsWith(REMOTE_KEY_PREFIX)) return null
        val rest = key.removePrefix(REMOTE_KEY_PREFIX)
        val sep = rest.lastIndexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val pkg = rest.substring(0, sep)
        val vc = rest.substring(sep + 1).toLongOrNull() ?: return null
        if (pkg.isBlank() || vc <= 0L) return null
        return pkg to vc
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(((b.toInt() ushr 4) and 0x0F).toString(16))
                append((b.toInt() and 0x0F).toString(16))
            }
        }
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun encodeTargetBundle(bundle: FastPathTargetBundle): String {
        val root = JSONObject()
        root.put("schemaVersion", bundle.schemaVersion)
        root.put("packageName", bundle.packageName)
        root.put("versionCode", bundle.versionCode)
        root.put("versionName", bundle.versionName)
        root.put("generatedAt", bundle.generatedAt)
        root.put("origin", bundle.origin)
        val array = JSONArray()
        for (entry in bundle.entries) {
            array.put(
                JSONObject().apply {
                    put("kind", entry.kind)
                    put("cacheKey", entry.cacheKey)
                    put("descriptor", entry.descriptor)
                }
            )
        }
        root.put("entries", array)
        return root.toString(2)
    }

    fun decodeTargetBundle(raw: String): FastPathTargetBundle? {
        if (raw.isBlank()) return null
        return runCatching {
            val root = JSONObject(raw)
            val schemaVersion = root.optInt("schemaVersion", -1)
            if (schemaVersion != SCHEMA_VERSION) return@runCatching null
            val packageName = root.optString("packageName", "").trim()
            val versionCode = root.optLong("versionCode", -1L)
            if (packageName.isBlank() || versionCode <= 0L) return@runCatching null
            val versionName = root.optString("versionName", "")
            val generatedAt = root.optLong("generatedAt", 0L)
            val origin = root.optString("origin", ORIGIN_REMOTE).ifBlank { ORIGIN_REMOTE }
            val entriesArray = root.optJSONArray("entries") ?: return@runCatching null
            val entries = ArrayList<FastPathEntry>(entriesArray.length())
            for (i in 0 until entriesArray.length()) {
                val obj = entriesArray.optJSONObject(i) ?: continue
                val kind = obj.optString("kind", "").trim()
                val cacheKey = obj.optString("cacheKey", "").trim()
                val descriptor = obj.optString("descriptor", "").trim()
                if (kind.isEmpty() || cacheKey.isEmpty() || descriptor.isEmpty()) continue
                entries.add(FastPathEntry(kind = kind, cacheKey = cacheKey, descriptor = descriptor))
            }
            if (entries.isEmpty()) return@runCatching null
            FastPathTargetBundle(
                schemaVersion = schemaVersion,
                packageName = packageName,
                versionCode = versionCode,
                versionName = versionName,
                generatedAt = generatedAt,
                entries = entries,
                origin = origin
            )
        }.getOrNull()
    }

    fun encodeManifest(manifest: FastPathManifest): String {
        val root = JSONObject()
        root.put("schemaVersion", manifest.schemaVersion)
        root.put("generatedAt", manifest.generatedAt)
        val array = JSONArray()
        for (entry in manifest.targets) {
            array.put(
                JSONObject().apply {
                    put("packageName", entry.packageName)
                    put("versionCode", entry.versionCode)
                    put("versionName", entry.versionName)
                    put("fileName", entry.fileName)
                    put("sha256", entry.sha256)
                    put("entryCount", entry.entryCount)
                    put("generatedAt", entry.generatedAt)
                }
            )
        }
        root.put("targets", array)
        return root.toString(2)
    }

    fun decodeManifest(raw: String): FastPathManifest? {
        if (raw.isBlank()) return null
        return runCatching {
            val root = JSONObject(raw)
            val schemaVersion = root.optInt("schemaVersion", -1)
            if (schemaVersion != SCHEMA_VERSION) return@runCatching null
            val generatedAt = root.optLong("generatedAt", 0L)
            val array = root.optJSONArray("targets") ?: return@runCatching null
            val targets = ArrayList<FastPathManifestEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val packageName = obj.optString("packageName", "").trim()
                val versionCode = obj.optLong("versionCode", -1L)
                val fileName = obj.optString("fileName", "").trim()
                val sha256 = obj.optString("sha256", "").trim().lowercase()
                if (packageName.isEmpty() || versionCode <= 0L || fileName.isEmpty() || sha256.length != 64) {
                    continue
                }
                targets.add(
                    FastPathManifestEntry(
                        packageName = packageName,
                        versionCode = versionCode,
                        versionName = obj.optString("versionName", ""),
                        fileName = fileName,
                        sha256 = sha256,
                        entryCount = obj.optInt("entryCount", 0),
                        generatedAt = obj.optLong("generatedAt", 0L)
                    )
                )
            }
            FastPathManifest(
                schemaVersion = schemaVersion,
                generatedAt = generatedAt,
                targets = targets
            )
        }.getOrNull()
    }
}
