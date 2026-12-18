package lh.netcfg

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/**
 * Reads the system's proxy settings through the system's own shared libraries (Java FFM), never by starting a program.
 * Every entry returns [SystemPacInfo.NONE] when the library or the setting is missing or anything fails; nothing here throws.
 */
internal object NativePac {
    private val linker: Linker get() = Linker.nativeLinker()

    fun gnome(): SystemPacInfo = try { Gnome.read() ?: SystemPacInfo.NONE } catch (_: Throwable) { SystemPacInfo.NONE }
    fun windows(): SystemPacInfo = try { Windows.read() } catch (_: Throwable) { SystemPacInfo.NONE }
    fun mac(): SystemPacInfo = try { MacProxies.read() } catch (_: Throwable) { SystemPacInfo.NONE }

    private fun lib(name: String): SymbolLookup = SymbolLookup.libraryLookup(name, Arena.global())
    private fun handle(l: SymbolLookup, name: String, fd: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(l.find(name).orElseThrow { IllegalStateException("symbol missing: $name") }, fd)

    /**
     * GNOME: `org.gnome.system.proxy` keys `mode` and `autoconfig-url` through GSettings. GIO aborts the whole process when a schema
     * is not installed or a key is missing, so both are checked first through the schema API, which only returns null.
     */
    object Gnome {
        const val ORIGIN = "GNOME settings"
        private const val SCHEMA = "org.gnome.system.proxy"

        /** Null when GIO, the schema or one of the keys is not available (nothing was read). */
        fun read(): SystemPacInfo? {
            val gio = lib("libgio-2.0.so.0")
            val gobject = lib("libgobject-2.0.so.0")
            val glib = lib("libglib-2.0.so.0")
            val sourceDefault = handle(gio, "g_settings_schema_source_get_default", FunctionDescriptor.of(ADDRESS))
            val lookup = handle(gio, "g_settings_schema_source_lookup", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT))
            val hasKey = handle(gio, "g_settings_schema_has_key", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
            val schemaUnref = handle(gio, "g_settings_schema_unref", FunctionDescriptor.ofVoid(ADDRESS))
            val settingsNew = handle(gio, "g_settings_new", FunctionDescriptor.of(ADDRESS, ADDRESS))
            val getString = handle(gio, "g_settings_get_string", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))
            val objectUnref = handle(gobject, "g_object_unref", FunctionDescriptor.ofVoid(ADDRESS))
            val free = handle(glib, "g_free", FunctionDescriptor.ofVoid(ADDRESS))

            Arena.ofConfined().use { arena ->
                val source = sourceDefault.invoke() as MemorySegment
                if (source == MemorySegment.NULL) return null
                val id = arena.allocateFrom(SCHEMA)
                val schema = lookup.invoke(source, id, 1) as MemorySegment // the default source is borrowed, not owned
                if (schema == MemorySegment.NULL) return null
                var settings = MemorySegment.NULL
                try {
                    val keyMode = arena.allocateFrom("mode"); val keyUrl = arena.allocateFrom("autoconfig-url")
                    if ((hasKey.invoke(schema, keyMode) as Int) == 0 || (hasKey.invoke(schema, keyUrl) as Int) == 0) return null
                    settings = settingsNew.invoke(id) as MemorySegment
                    if (settings == MemorySegment.NULL) return null
                    fun string(key: MemorySegment): String? {
                        val p = getString.invoke(settings, key) as MemorySegment
                        if (p == MemorySegment.NULL) return null
                        try { return p.reinterpret(MAX_STRING).getString(0) } finally { free.invoke(p) }
                    }
                    val mode = string(keyMode); val url = string(keyUrl)?.trim().orEmpty()
                    if (mode != "auto") return SystemPacInfo.NONE
                    return if (url.isNotEmpty()) SystemPacInfo(url, ORIGIN) else SystemPacInfo(null, ORIGIN, autoDiscover = true)
                } finally {
                    if (settings != MemorySegment.NULL) objectUnref.invoke(settings)
                    schemaUnref.invoke(schema)
                }
            }
        }
    }

    /** Windows: `WinHttpGetIEProxyConfigForCurrentUser` (the "Internet options" of the current user). */
    object Windows {
        const val ORIGIN = "Windows Internet options"
        // WINHTTP_CURRENT_USER_IE_PROXY_CONFIG on 64-bit: BOOL fAutoDetect; (4 bytes padding) LPWSTR lpszAutoConfigUrl, lpszProxy, lpszProxyBypass
        private val CONFIG = MemoryLayout.structLayout(JAVA_INT.withName("fAutoDetect"), MemoryLayout.paddingLayout(4),
            ADDRESS.withName("lpszAutoConfigUrl"), ADDRESS.withName("lpszProxy"), ADDRESS.withName("lpszProxyBypass"))

        fun read(): SystemPacInfo {
            val winhttp = lib("winhttp.dll"); val kernel = lib("kernel32.dll")
            val get = handle(winhttp, "WinHttpGetIEProxyConfigForCurrentUser", FunctionDescriptor.of(JAVA_INT, ADDRESS))
            val globalFree = handle(kernel, "GlobalFree", FunctionDescriptor.of(ADDRESS, ADDRESS))
            Arena.ofConfined().use { arena ->
                val cfg = arena.allocate(CONFIG)
                if ((get.invoke(cfg) as Int) == 0) return SystemPacInfo.NONE
                val auto = cfg.get(JAVA_INT, 0) != 0
                val urlPtr = cfg.get(ADDRESS, 8); val proxyPtr = cfg.get(ADDRESS, 16); val bypassPtr = cfg.get(ADDRESS, 24)
                try {
                    val url = if (urlPtr == MemorySegment.NULL) "" else urlPtr.reinterpret(MAX_STRING).getString(0, Charsets.UTF_16LE).trim()
                    return when {
                        url.isNotEmpty() -> SystemPacInfo(url, ORIGIN, auto)
                        auto -> SystemPacInfo(null, ORIGIN, autoDiscover = true)
                        else -> SystemPacInfo.NONE
                    }
                } finally {
                    for (p in listOf(urlPtr, proxyPtr, bypassPtr)) if (p != MemorySegment.NULL) globalFree.invoke(p)
                }
            }
        }
    }

    const val MAX_STRING = 1L shl 16
}

/** macOS: `SCDynamicStoreCopyProxies` (SystemConfiguration) decoded through CoreFoundation. */
internal object MacProxies {
    const val ORIGIN = "macOS network settings"

    fun read(): SystemPacInfo {
        val sc = SymbolLookup.libraryLookup("/System/Library/Frameworks/SystemConfiguration.framework/SystemConfiguration", Arena.global())
        val copy = Linker.nativeLinker().downcallHandle(sc.find("SCDynamicStoreCopyProxies").orElseThrow(), FunctionDescriptor.of(ADDRESS, ADDRESS))
        val dict = copy.invoke(MemorySegment.NULL) as MemorySegment
        if (dict == MemorySegment.NULL) return SystemPacInfo.NONE
        try { return decode(dict) } finally { CoreFoundation.release(dict) }
    }

    /** Decodes a proxies dictionary (`ProxyAutoConfigEnable`, `ProxyAutoConfigURLString`, `ProxyAutoDiscoveryEnable`). Borrows [dict]. */
    fun decode(dict: MemorySegment): SystemPacInfo {
        val pacOn = CoreFoundation.intValue(dict, "ProxyAutoConfigEnable") == 1
        val url = if (pacOn) CoreFoundation.stringValue(dict, "ProxyAutoConfigURLString")?.trim().orEmpty() else ""
        val discover = CoreFoundation.intValue(dict, "ProxyAutoDiscoveryEnable") == 1
        return when {
            url.isNotEmpty() -> SystemPacInfo(url, ORIGIN, discover)
            discover -> SystemPacInfo(null, ORIGIN, autoDiscover = true)
            else -> SystemPacInfo.NONE
        }
    }
}

/** The few CoreFoundation calls needed (also used by the tests to build a dictionary). */
internal object CoreFoundation {
    private const val UTF8 = 0x08000100
    private const val SINT32 = 3L // kCFNumberSInt32Type; CFNumberType is a CFIndex (64-bit)
    private val linker = Linker.nativeLinker()
    private val lookup: SymbolLookup by lazy {
        SymbolLookup.libraryLookup("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", Arena.global())
    }
    private fun h(name: String, fd: FunctionDescriptor): MethodHandle = linker.downcallHandle(lookup.find(name).orElseThrow(), fd)

    private val release by lazy { h("CFRelease", FunctionDescriptor.ofVoid(ADDRESS)) }
    private val createString by lazy { h("CFStringCreateWithCString", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT)) }
    private val getValue by lazy { h("CFDictionaryGetValue", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS)) }
    private val getTypeId by lazy { h("CFGetTypeID", FunctionDescriptor.of(JAVA_LONG, ADDRESS)) }
    private val stringTypeId by lazy { h("CFStringGetTypeID", FunctionDescriptor.of(JAVA_LONG)) }
    private val numberTypeId by lazy { h("CFNumberGetTypeID", FunctionDescriptor.of(JAVA_LONG)) }
    private val numberValue by lazy { h("CFNumberGetValue", FunctionDescriptor.of(JAVA_BYTE, ADDRESS, JAVA_LONG, ADDRESS)) }
    private val stringLength by lazy { h("CFStringGetLength", FunctionDescriptor.of(JAVA_LONG, ADDRESS)) }
    private val maxSize by lazy { h("CFStringGetMaximumSizeForEncoding", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_INT)) }
    private val getCString by lazy { h("CFStringGetCString", FunctionDescriptor.of(JAVA_BYTE, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT)) }
    private val createNumber by lazy { h("CFNumberCreate", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, ADDRESS)) }
    private val createDict by lazy { h("CFDictionaryCreateMutable", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS)) }
    private val setValue by lazy { h("CFDictionarySetValue", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS)) }

    fun release(o: MemorySegment) { release.invoke(o) }

    /** A new CFString (owned: [release] it). */
    fun string(s: String): MemorySegment = Arena.ofConfined().use { createString.invoke(MemorySegment.NULL, it.allocateFrom(s), UTF8) as MemorySegment }

    /** A new CFNumber (SInt32; owned). */
    fun int(v: Int): MemorySegment = Arena.ofConfined().use { a -> createNumber.invoke(MemorySegment.NULL, SINT32, a.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, v) }) as MemorySegment }

    /** A new mutable CFDictionary with string keys and CFString / CFNumber values (owned). */
    fun dictionaryOf(entries: Map<String, Any>): MemorySegment {
        val keyCb = lookup.find("kCFTypeDictionaryKeyCallBacks").orElseThrow()
        val valCb = lookup.find("kCFTypeDictionaryValueCallBacks").orElseThrow()
        val d = createDict.invoke(MemorySegment.NULL, 0L, keyCb, valCb) as MemorySegment
        for ((k, v) in entries) {
            val key = string(k)
            val value = if (v is Int) int(v) else string(v.toString())
            setValue.invoke(d, key, value) // the dictionary retains both
            release(key); release(value)
        }
        return d
    }

    private fun value(dict: MemorySegment, key: String): MemorySegment {
        val k = string(key)
        try { return getValue.invoke(dict, k) as MemorySegment } finally { release(k) }
    }

    fun intValue(dict: MemorySegment, key: String): Int? {
        val v = value(dict, key)
        if (v == MemorySegment.NULL || (getTypeId.invoke(v) as Long) != (numberTypeId.invoke() as Long)) return null
        return Arena.ofConfined().use { a ->
            val out = a.allocate(JAVA_INT)
            if ((numberValue.invoke(v, SINT32, out) as Byte).toInt() == 0) null else out.get(JAVA_INT, 0)
        }
    }

    fun stringValue(dict: MemorySegment, key: String): String? {
        val v = value(dict, key)
        if (v == MemorySegment.NULL || (getTypeId.invoke(v) as Long) != (stringTypeId.invoke() as Long)) return null
        val size = (maxSize.invoke(stringLength.invoke(v) as Long, UTF8) as Long) + 1
        return Arena.ofConfined().use { a ->
            val buf = a.allocate(size)
            if ((getCString.invoke(v, buf, size, UTF8) as Byte).toInt() == 0) null else buf.getString(0)
        }
    }
}
