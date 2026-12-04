package com.scluzlep.miimeprivacy.xposed

import android.content.pm.ApplicationInfo
import com.scluzlep.miimeprivacy.config.ConfigContract
import com.scluzlep.miimeprivacy.config.SymbolResolveMode
import com.scluzlep.miimeprivacy.model.ImeTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class RemoteFastPathResolverTest {

    @Suppress("unused")
    class SampleRemoteTarget {
        fun remoteMethod(arg: String): String = arg
        @JvmField
        var sampleField: Int = 7
    }

    @Suppress("unused")
    class SampleBuiltinTarget {
        fun builtinMethod(arg: String): String = arg
        @JvmField
        var builtinField: Int = 9
    }

    private fun toDexClassDescriptor(clazz: Class<*>): String =
        "L${clazz.name.replace('.', '/')};"

    private fun toDexFieldDescriptor(clazz: Class<*>, fieldName: String, typeDesc: String): String =
        "${toDexClassDescriptor(clazz)}->$fieldName:$typeDesc"

    @Test
    fun fastPathBundleCodec_roundTripsAndRejectsInvalidSchemas() {
        val bundle = FastPathTargetBundle(
            packageName = ImeTarget.BAIDU.packageName,
            versionCode = 7111L,
            versionName = "10.6.125.171",
            generatedAt = 123456L,
            entries = listOf(
                FastPathEntry("class", "k.cls", "La/b;"),
                FastPathEntry("executable", "k.exec", "La/b;->m(Ljava/lang/String;)Ljava/lang/String;"),
                FastPathEntry("field", "k.fld", "La/b;->f:I")
            )
        )
        val decoded = FastPathBundleCodec.decodeTargetBundle(bundle.toJson())
        assertEquals(bundle, decoded)
        assertEquals("La/b;", decoded?.findDescriptor("class", "k.cls"))

        assertNull(FastPathBundleCodec.decodeTargetBundle("""{"schemaVersion":99,"packageName":"x","versionCode":1,"entries":[{"kind":"class","cacheKey":"a","descriptor":"Lb;"}]}"""))
        assertNull(FastPathBundleCodec.decodeTargetBundle("""{"schemaVersion":1,"packageName":"x","versionCode":1,"entries":[]}"""))
        assertNull(FastPathBundleCodec.decodeManifest("""{"schemaVersion":99,"targets":[]}"""))
    }

    @Test
    fun symbolResolver_autoPrioritizesRemoteFastPath_fallsBackOnCorrupt_andSkippedInDynamicMode() {
        val classLoader = RemoteFastPathResolverTest::class.java.classLoader!!
        val remoteExec = SampleRemoteTarget::class.java.getDeclaredMethod("remoteMethod", String::class.java)
        val builtinExec = SampleBuiltinTarget::class.java.getDeclaredMethod("builtinMethod", String::class.java)

        val validBundle = FastPathTargetBundle(
            packageName = ImeTarget.BAIDU.packageName,
            versionCode = 7111L,
            versionName = "10.6.125.171",
            generatedAt = 100L,
            entries = listOf(
                FastPathEntry("class", "cls.hit", toDexClassDescriptor(SampleRemoteTarget::class.java)),
                FastPathEntry("executable", "exec.hit", SymbolResolver.executableToDescriptor(remoteExec)),
                FastPathEntry("field", "fld.hit", toDexFieldDescriptor(SampleRemoteTarget::class.java, "sampleField", "I")),
                // Deliberately corrupted / non-existent class & method descriptors to verify fallback
                FastPathEntry("class", "cls.corrupt", "Lcom/nonexistent/MissingClass;"),
                FastPathEntry("executable", "exec.corrupt", "Lcom/nonexistent/MissingClass;->foo()V")
            )
        )

        // 1. AUTO mode with matching remote FastPath bundle: hits remote BEFORE built-in FastPath
        val autoTraces = mutableListOf<SymbolResolutionTrace>()
        val builtinInvocationCount = AtomicInteger(0)
        val autoResolver = SymbolResolver(
            context = null,
            classLoader = classLoader,
            appInfo = ApplicationInfo().apply { packageName = ImeTarget.BAIDU.packageName },
            versionCode = 7111L,
            moduleNativeLibDir = null,
            resolveMode = SymbolResolveMode.AUTO,
            prefsOverride = InMemorySharedPreferences(),
            onResolveTrace = { autoTraces.add(it) },
            remoteFastPathBundle = validBundle
        )

        val clsHit = autoResolver.resolveClass(
            cacheKey = "cls.hit",
            fastPathCandidates = listOf(SampleBuiltinTarget::class.java.name)
        )
        assertEquals(ResolveSource.FAST_PATH, clsHit.source)
        assertTrue(clsHit.fromRemoteFastPath)
        assertEquals(SampleRemoteTarget::class.java, clsHit.value)

        val execHit = autoResolver.resolveMethod(
            cacheKey = "exec.hit",
            fastPath = {
                builtinInvocationCount.incrementAndGet()
                builtinExec
            }
        )
        assertEquals(ResolveSource.FAST_PATH, execHit.source)
        assertTrue(execHit.fromRemoteFastPath)
        assertEquals(remoteExec, execHit.value)
        assertEquals(0, builtinInvocationCount.get())

        val fldHit = autoResolver.resolveField(
            cacheKey = "fld.hit",
            fastPath = { SampleBuiltinTarget::class.java.getDeclaredField("builtinField") }
        )
        assertEquals(ResolveSource.FAST_PATH, fldHit.source)
        assertTrue(fldHit.fromRemoteFastPath)
        assertEquals(SampleRemoteTarget::class.java.getDeclaredField("sampleField"), fldHit.value)

        // 2. Corrupted remote FastPath descriptor silently falls back to built-in FastPath
        val clsFallback = autoResolver.resolveClass(
            cacheKey = "cls.corrupt",
            fastPathCandidates = listOf(SampleBuiltinTarget::class.java.name)
        )
        assertEquals(ResolveSource.FAST_PATH, clsFallback.source)
        assertFalse(clsFallback.fromRemoteFastPath)
        assertEquals(SampleBuiltinTarget::class.java, clsFallback.value)

        val execFallback = autoResolver.resolveMethod(
            cacheKey = "exec.corrupt",
            fastPath = { builtinExec }
        )
        assertEquals(ResolveSource.FAST_PATH, execFallback.source)
        assertFalse(execFallback.fromRemoteFastPath)
        assertEquals(builtinExec, execFallback.value)

        // 3. DYNAMIC mode MUST NOT consult remote or built-in FastPath (uses Cache / DexKit)
        val dynPrefs = InMemorySharedPreferences()
        dynPrefs.edit().putString(
            SymbolResolver.buildCacheKey(7111L, "exec.hit"),
            SymbolResolver.executableToDescriptor(builtinExec)
        ).commit()
        val dynResolver = SymbolResolver(
            context = null,
            classLoader = classLoader,
            appInfo = ApplicationInfo().apply { packageName = ImeTarget.BAIDU.packageName },
            versionCode = 7111L,
            moduleNativeLibDir = null,
            resolveMode = SymbolResolveMode.DYNAMIC,
            prefsOverride = dynPrefs,
            remoteFastPathBundle = validBundle
        )
        val dynResult = dynResolver.resolveMethod(
            cacheKey = "exec.hit",
            fastPath = { remoteExec }
        )
        assertEquals(ResolveSource.CACHE, dynResult.source)
        assertFalse(dynResult.fromRemoteFastPath)
        assertEquals(builtinExec, dynResult.value)

        // 4. HookRegistry loads matching bundle from remoteFastPathPrefsOverride
        val remotePrefs = InMemorySharedPreferences()
        remotePrefs.edit().putString(
            FastPathBundleCodec.remotePrefsKey(ImeTarget.BAIDU.packageName, 7111L),
            validBundle.toJson()
        ).commit()
        val xposed = RecordingXposedInterface(
            remotePrefsMap = mapOf(ConfigContract.REMOTE_FASTPATH_PREFS_NAME to remotePrefs)
        )
        val registry = HookRegistry(
            xposed = xposed,
            target = ImeTarget.BAIDU,
            appInfo = ApplicationInfo().apply { packageName = ImeTarget.BAIDU.packageName },
            packageVersionCode = 7111L,
            packageVersionName = "10.6.125.171",
            processName = ImeTarget.BAIDU.packageName,
            remoteFastPathPrefsOverride = remotePrefs
        )
        val regResolver = registry.createSymbolResolver(classLoader)
        val regCls = regResolver.resolveClass(
            cacheKey = "cls.hit",
            fastPathCandidates = listOf(SampleBuiltinTarget::class.java.name)
        )
        assertTrue(regCls.fromRemoteFastPath)
        assertEquals(SampleRemoteTarget::class.java, regCls.value)
    }
}
