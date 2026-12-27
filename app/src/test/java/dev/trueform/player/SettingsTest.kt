package dev.trueform.player

import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.trueform.player.settings.S
import dev.trueform.player.settings.Settings
import dev.trueform.player.settings.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A changed setting reaches whoever follows it. */
class SettingsTest {
    /**
     * Preferences as Android's, except that a listener is never called: Android holds listeners weakly, and in the released app
     * (R8 had removed the field that kept ours) it was gone soon after the start. No test on a debug build could see it.
     */
    private class Prefs : SharedPreferences {
        val map = HashMap<String, Any?>()
        override fun getAll(): Map<String, *> = HashMap(map)
        @Suppress("UNCHECKED_CAST") private fun <T> get(key: String, def: T): T = if (key in map) map[key] as T else def
        override fun getString(key: String, def: String?) = get(key, def)
        override fun getStringSet(key: String, def: Set<String>?) = get(key, def)
        override fun getInt(key: String, def: Int) = get(key, def)
        override fun getLong(key: String, def: Long) = get(key, def)
        override fun getFloat(key: String, def: Float) = get(key, def)
        override fun getBoolean(key: String, def: Boolean) = get(key, def)
        override fun contains(key: String) = key in map
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit() = object : SharedPreferences.Editor {
            private val change = ArrayList<() -> Unit>()
            private fun then(f: () -> Unit) = also { change += f }
            override fun putString(key: String, v: String?) = then { if (v == null) map.remove(key) else map[key] = v }
            override fun putStringSet(key: String, v: Set<String>?) = then { map[key] = v }
            override fun putInt(key: String, v: Int) = then { map[key] = v }
            override fun putLong(key: String, v: Long) = then { map[key] = v }
            override fun putFloat(key: String, v: Float) = then { map[key] = v }
            override fun putBoolean(key: String, v: Boolean) = then { map[key] = v }
            override fun remove(key: String) = then { map.remove(key) }
            override fun clear() = then { map.clear() }
            override fun commit(): Boolean { change.forEach { it() }; return true }
            override fun apply() { commit() }
        }
    }

    private val prefs = Prefs()
    private val settings = Settings(object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    })

    @Test fun everyWayOfWritingIsHeard() {
        fun heard(what: String, write: () -> Unit) {
            val before = settings.version.value
            write()
            assertTrue("$what is not heard", settings.version.value > before)
        }
        heard("a toggle") { settings[S.showFileNames] = true }
        heard("a choice") { settings.setChoice(S.theme, ThemeMode.LIGHT) }
        heard("an imported value") { settings.putRaw(S.audioBufferMs.key, 400) }
        heard("a reset") { settings.reset(S.showFileNames) }
        heard("a private value") { settings.putPrivateLong("x", 7); }
        heard("a private text") { settings.putPrivateString("y", "z") }
        heard("a reset of all") { settings.resetAll() }
        assertEquals(ThemeMode.DARK, settings[S.theme]); assertEquals(7L, settings.privateLong("x"))   // not the private ones
    }

    @Test fun writingTheSameAgainIsNoChange() {
        settings[S.haptics] = false
        val before = settings.version.value
        settings[S.haptics] = false; settings.putPrivateLong("x", 0); settings.putPrivateLong("x", 0); settings.reset(S.theme)
        assertEquals(before + 1, settings.version.value)   // the first "x"
    }

    @Test fun aFlowFollowsItsSetting() = runBlocking {
        val seen = ArrayList<Boolean>()
        val job = launch(Dispatchers.Unconfined) { settings.flow(S.showFileNames).toList(seen) }
        settings[S.showFileNames] = true; yield()
        settings[S.haptics] = false; yield()        // another one: nothing new here
        settings[S.showFileNames] = false; yield()
        job.cancel()
        assertEquals(listOf(false, true, false), seen)
    }
}
