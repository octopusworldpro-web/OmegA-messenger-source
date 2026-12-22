package com.omega.messenger

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/** SharedPreferences-compatible JSON store rooted in Android/data/<package>/files/preferences. */
class ExternalPreferences private constructor(
    private val context: Context,
    private val name: String
) : SharedPreferences {
    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()
    private val file: File = File(AppStorage.root(context), "preferences/$name.json")
    private var values: MutableMap<String, Any?> = load()
    private var observedModified = file.lastModified()
    private var observedLength = file.length()

    companion object {
        private val instances = HashMap<String, ExternalPreferences>()
        private val REMOVED = Any()
        @Synchronized
        fun get(context: Context, name: String): SharedPreferences {
            val app = context.applicationContext
            val key = app.packageName + ":" + name
            return instances.getOrPut(key) { ExternalPreferences(app, name) }
        }
    }

    private fun load(): MutableMap<String, Any?> = synchronized(lock) {
        if (!file.exists()) {
            val legacy = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val old = legacy.all
            val migrated = old.mapValues { (_, value) -> normalize(value) }.toMutableMap()
            if (migrated.isNotEmpty()) {
                persist(migrated)
                legacy.edit().clear().commit()
            } else {
                file.parentFile?.mkdirs()
                persist(migrated)
            }
            return@synchronized migrated
        }
        try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val result = mutableMapOf<String, Any?>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = json.opt(key)
                result[key] = when (value) {
                    is JSONArray -> (0 until value.length()).map { value.optString(it) }.toSet()
                    JSONObject.NULL -> null
                    else -> value
                }
            }
            result
        } catch (error: Exception) {
            AppDebugLog.record("WARN", "Storage", "Preferences file is unreadable; defaults will be used")
            mutableMapOf()
        }
    }

    private fun refreshIfChanged() = synchronized(lock) {
        val modified = file.lastModified()
        val length = file.length()
        if (modified == observedModified && length == observedLength) return@synchronized
        values = if (!file.isFile) mutableMapOf() else try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val result = mutableMapOf<String, Any?>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = json.opt(key)
                result[key] = when (value) {
                    is JSONArray -> (0 until value.length()).map { value.optString(it) }.toSet()
                    JSONObject.NULL -> null
                    else -> value
                }
            }
            result
        } catch (_: Exception) {
            AppDebugLog.record("WARN", "Storage", "Edited preferences file is corrupt; defaults will be used")
            mutableMapOf()
        }
        observedModified = modified
        observedLength = length
    }

    private fun normalize(value: Any?): Any? = when (value) {
        is Set<*> -> value.filterIsInstance<String>().toSet()
        is Float -> value.toDouble()
        else -> value
    }

    private fun persist(next: Map<String, Any?>) {
        file.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IllegalStateException("Preferences directory unavailable") }
        val json = JSONObject()
        next.forEach { (key, value) ->
            when (value) {
                null -> json.put(key, JSONObject.NULL)
                is Set<*> -> json.put(key, JSONArray(value.filterIsInstance<String>()))
                else -> json.put(key, value)
            }
        }
        AppStorage.write(context, "preferences/$name.json", json.toString().toByteArray(Charsets.UTF_8))
        observedModified = file.lastModified()
        observedLength = file.length()
    }

    override fun getAll(): MutableMap<String, *> { refreshIfChanged(); return synchronized(lock) { HashMap(values) } }
    override fun getString(key: String, defValue: String?): String? { refreshIfChanged(); return synchronized(lock) { values[key] as? String ?: defValue } }
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
        refreshIfChanged()
        return synchronized(lock) { (values[key] as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues?.toMutableSet() }
    }
    override fun getInt(key: String, defValue: Int): Int { refreshIfChanged(); return synchronized(lock) { (values[key] as? Number)?.toInt() ?: defValue } }
    override fun getLong(key: String, defValue: Long): Long { refreshIfChanged(); return synchronized(lock) { (values[key] as? Number)?.toLong() ?: defValue } }
    override fun getFloat(key: String, defValue: Float): Float { refreshIfChanged(); return synchronized(lock) { (values[key] as? Number)?.toFloat() ?: defValue } }
    override fun getBoolean(key: String, defValue: Boolean): Boolean { refreshIfChanged(); return synchronized(lock) { values[key] as? Boolean ?: defValue } }
    override fun contains(key: String): Boolean { refreshIfChanged(); return synchronized(lock) { values.containsKey(key) } }
    override fun edit(): SharedPreferences.Editor = PrefEditor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.add(listener) }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.remove(listener) }

    private inner class PrefEditor : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private var clearRequested = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { changes[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { changes[key] = values?.toSet() }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { changes[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { changes[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { changes[key] = value.toDouble() }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { changes[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { changes[key] = REMOVED }
        override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }
        override fun commit(): Boolean = try { applyChanges(); true } catch (_: Exception) { false }
        override fun apply() { try { applyChanges() } catch (error: Exception) { AppDebugLog.record("ERROR", "Storage", "Preferences write failed") } }

        private fun applyChanges() {
            refreshIfChanged()
            val changed = LinkedHashSet<String>()
            synchronized(lock) {
                val next = if (clearRequested) mutableMapOf() else HashMap(values)
                if (clearRequested) changed.addAll(values.keys)
                changes.forEach { (key, value) ->
                    if (value === REMOVED) {
                        if (next.remove(key) != null) changed.add(key)
                    } else {
                        next[key] = value
                        changed.add(key)
                    }
                }
                persist(next)
                values = next
            }
            changed.forEach { key -> listeners.forEach { it.onSharedPreferenceChanged(this@ExternalPreferences, key) } }
        }
    }

}
