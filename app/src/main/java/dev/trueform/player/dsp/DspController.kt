package dev.trueform.player.dsp

import android.content.Context
import android.util.Log
import dev.trueform.player.settings.S
import dev.trueform.player.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

enum class EqMode { GRAPHIC, TONE }

/** What the Equalizer screen edits. Slider values, not corrected gains. */
data class EqState(
    val on: Boolean = false,
    val mode: EqMode = EqMode.GRAPHIC,
    val layout: BandLayout = BandLayout.B10,
    val gains: FloatArray = FloatArray(10),
    val tone: FloatArray = FloatArray(4),
    val autoPreamp: Boolean = true,
    val preampDb: Float = 0f,
    val balance: Float = 0f,
    val mono: Boolean = false,
    val preset: String? = null,
    val presetModified: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("on", on).put("mode", mode.name).put("bands", layout.count)
        .put("gains", JSONArray(gains.map { it.toDouble() })).put("tone", JSONArray(tone.map { it.toDouble() }))
        .put("auto", autoPreamp).put("preamp", preampDb.toDouble()).put("balance", balance.toDouble()).put("mono", mono)
        .put("preset", preset ?: JSONObject.NULL).put("modified", presetModified)

    // by hand for the arrays, which a data class compares by identity
    override fun equals(other: Any?) = other is EqState && on == other.on && mode == other.mode && layout == other.layout &&
        gains.contentEquals(other.gains) && tone.contentEquals(other.tone) && autoPreamp == other.autoPreamp &&
        preampDb == other.preampDb && balance == other.balance && mono == other.mono && preset == other.preset &&
        presetModified == other.presetModified
    override fun hashCode() = listOf(on, mode, layout, gains.contentHashCode(), tone.contentHashCode(), autoPreamp, preampDb, balance,
        mono, preset, presetModified).hashCode()

    companion object {
        fun fromJson(o: JSONObject): EqState {
            val layout = BandLayout.of(o.optInt("bands", 10))
            fun floats(key: String, n: Int): FloatArray {
                val a = o.optJSONArray(key) ?: return FloatArray(n)
                return FloatArray(n) { if (it < a.length()) a.optDouble(it, 0.0).toFloat() else 0f }
            }
            return EqState(
                on = o.optBoolean("on", false),
                mode = runCatching { EqMode.valueOf(o.optString("mode")) }.getOrDefault(EqMode.GRAPHIC),
                layout = layout,
                gains = floats("gains", layout.count),
                tone = floats("tone", 4),
                autoPreamp = o.optBoolean("auto", true),
                preampDb = o.optDouble("preamp", 0.0).toFloat(),
                balance = o.optDouble("balance", 0.0).toFloat(),
                mono = o.optBoolean("mono", false),
                preset = if (o.isNull("preset")) null else o.optString("preset"),
                presetModified = o.optBoolean("modified", false),
            )
        }
    }
}

/** A named curve. Built-ins are 10-band curves interpolated to the layout in use. */
data class EqPreset(val name: String, val builtIn: Boolean, val mode: EqMode, val layout: BandLayout,
                    val gains: FloatArray, val tone: FloatArray) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("mode", mode.name).put("bands", layout.count)
        .put("gains", JSONArray(gains.map { it.toDouble() })).put("tone", JSONArray(tone.map { it.toDouble() }))

    companion object {
        fun fromJson(o: JSONObject): EqPreset {
            val layout = BandLayout.of(o.optInt("bands", 10))
            val g = o.optJSONArray("gains"); val t = o.optJSONArray("tone")
            return EqPreset(o.getString("name"), false,
                runCatching { EqMode.valueOf(o.optString("mode")) }.getOrDefault(EqMode.GRAPHIC), layout,
                FloatArray(layout.count) { if (g != null && it < g.length()) g.optDouble(it).toFloat() else 0f },
                FloatArray(4) { if (t != null && it < t.length()) t.optDouble(it).toFloat() else 0f })
        }

        private fun b(name: String, vararg g: Float) =
            EqPreset(name, true, EqMode.GRAPHIC, BandLayout.B10, g, FloatArray(4))

        /** Starting points to retune with the owner (docs/plan/06-dsp-equalizer.md T8). */
        val BUILT_IN = listOf(
            b("Flat", 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            b("Bass boost", 6f, 5f, 4f, 2.5f, 1f, 0f, 0f, 0f, 0f, 0f),
            b("Bass cut", -6f, -5f, -4f, -2f, -1f, 0f, 0f, 0f, 0f, 0f),
            b("Treble boost", 0f, 0f, 0f, 0f, 0f, 1f, 2.5f, 4f, 5f, 6f),
            b("Vocal", -2f, -1.5f, -1f, 1f, 3f, 4f, 3f, 1.5f, 0f, -1f),
            b("Rock", 4.5f, 3.5f, 2f, 0f, -1.5f, -1f, 1f, 2.5f, 3.5f, 4f),
            b("Pop", -1f, 0f, 1.5f, 3f, 3.5f, 2.5f, 1f, 0f, -0.5f, -1f),
            b("Jazz", 3f, 2f, 1f, 1.5f, -1f, -1f, 0f, 1f, 2f, 3f),
            b("Classical", 3.5f, 2.5f, 1.5f, 1f, 0f, 0f, 0f, 1.5f, 2.5f, 3.5f),
            b("Electronic", 5f, 4f, 1.5f, 0f, -1.5f, 1f, 0.5f, 1.5f, 4f, 5f),
            b("Loudness", 6f, 4f, 1.5f, 0f, -1f, -1f, 0f, 1.5f, 4f, 5.5f),
            b("Speech", -4f, -3f, -1f, 1f, 3f, 4f, 3.5f, 2f, 0f, -2f),
        )
    }
}

/**
 * Works something out of the state of now: [soon], changes within 10 ms in one go, or [now]; on any thread. The run that began
 * last counts, however long an earlier one takes, and a change made during a run starts another (a slider's last move was lost
 * when it came while the curve before it was being worked out).
 */
internal class LastWins<T>(scope: CoroutineScope, private val make: () -> T, private val take: (T) -> Unit) {
    private val asked = Channel<Unit>(Channel.CONFLATED)
    private val began = AtomicLong()
    private var taken = 0L

    init {
        scope.launch(Dispatchers.Default) { for (a in asked) { delay(10); now() } }
    }

    fun soon() { asked.trySend(Unit) }

    fun now() {
        val n = began.incrementAndGet()   // before the state is read: who begins later has seen at least as much
        val made = make()
        synchronized(this) { if (n > taken) { taken = n; take(made) } }
    }
}

/**
 * Owns the editable EQ state, persists it (per output when M8's profiles are on), and publishes immutable
 * [DspParams] for the audio threads (docs/plan/06-dsp-equalizer.md T6). Main thread for edits.
 */
class DspController(context: Context, private val settings: Settings, private val scope: CoroutineScope) {
    private val file = File(context.filesDir, "eq.json")
    private val presetsFile = File(context.filesDir, "presets.json")

    /** eq.json as it is or will be in a moment: each output's curve by its key, and "default". Guarded by itself. */
    private val profiles = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    /** One write at a time, in order: an output's change is saved twice in a row. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val writer = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow(runCatching { EqState.fromJson(profiles.getJSONObject("default")) }.getOrDefault(EqState()))
    val state: StateFlow<EqState> = _state

    @Volatile var params: DspParams = DspParams.NEUTRAL
        private set
    private val _paramsFlow = MutableStateFlow(params)
    val paramsFlow: StateFlow<DspParams> = _paramsFlow

    private val _userPresets = MutableStateFlow(loadPresets())
    val userPresets: StateFlow<List<EqPreset>> = _userPresets

    /** Current output route key and label (M8); the EQ state is saved under it. */
    @Volatile var routeKey: String = "default"
        private set
    private val _routeLabel = MutableStateFlow<String?>(null)
    val routeLabel: StateFlow<String?> = _routeLabel

    private val publisher = LastWins(scope, ::paramsNow) { params = it; _paramsFlow.value = it }
    private var saveJob: Job? = null

    init {
        publisher.now()
        scope.launch { settings.version.collect { republishIfSettingsChanged() } }
    }

    private var lastSettings: List<Any>? = null
    private fun republishIfSettingsChanged() {
        val l = listOf(settings[S.limiter], settings[S.limiterCeiling], settings[S.accurateBands], settings[S.gainRange])
        if (l != lastSettings) { lastSettings = l; publisher.now() }
    }

    fun update(change: (EqState) -> EqState) {
        val next = change(_state.value)
        if (next == _state.value) return
        forgotten = null
        _state.value = next
        publisher.soon()
        saveSoon()
    }

    fun setOn(on: Boolean) = update { it.copy(on = on) }
    fun setMode(mode: EqMode) = update { it.copy(mode = mode) }
    fun setBand(i: Int, db: Float) = update {
        val g = it.gains.copyOf(); g[i] = db
        it.copy(gains = g, presetModified = it.preset != null)
    }
    fun setBands(gains: FloatArray) = update { it.copy(gains = gains, presetModified = it.preset != null) }
    fun setTone(i: Int, db: Float) = update {
        val t = it.tone.copyOf(); t[i] = db
        it.copy(tone = t, presetModified = it.preset != null)
    }
    fun setLayout(layout: BandLayout) = update {
        it.copy(layout = layout, gains = EqDesign.convert(it.layout, it.gains, layout))
    }
    fun setAutoPreamp(on: Boolean) = update { it.copy(autoPreamp = on) }
    fun setPreamp(db: Float) = update { it.copy(preampDb = db) }
    fun setBalance(b: Float) = update { it.copy(balance = b) }
    fun setMono(m: Boolean) = update { it.copy(mono = m) }
    fun reset() = update {
        if (it.mode == EqMode.TONE) it.copy(tone = FloatArray(4), preset = null, presetModified = false)
        else it.copy(gains = FloatArray(it.layout.count), preset = null, presetModified = false)
    }

    fun applyPreset(p: EqPreset) = update {
        if (p.mode == EqMode.TONE) it.copy(mode = EqMode.TONE, tone = p.tone.copyOf(), preset = p.name, presetModified = false, on = true)
        else it.copy(mode = EqMode.GRAPHIC, gains = EqDesign.convert(p.layout, p.gains, it.layout), preset = p.name, presetModified = false, on = true)
    }

    fun saveAsPreset(name: String) {
        val s = _state.value
        val p = EqPreset(name, false, s.mode, s.layout, s.gains.copyOf(), s.tone.copyOf())
        _userPresets.value = _userPresets.value.filter { it.name != name } + p
        savePresets()
        update { it.copy(preset = name, presetModified = false) }
    }

    /** The curve as it was in [s], everything else as it is (Undo). */
    fun putCurve(s: EqState) = update {
        it.copy(mode = s.mode, layout = s.layout, gains = s.gains, tone = s.tone, preset = s.preset, presetModified = s.presetModified)
    }

    /** Answers what puts it back in its place (Undo). */
    fun deletePreset(name: String): () -> Unit {
        val at = _userPresets.value.indexOfFirst { it.name == name }
        if (at < 0) return {}
        val preset = _userPresets.value[at]
        _userPresets.value = _userPresets.value.filter { it.name != name }
        savePresets()
        return {
            val now = _userPresets.value
            if (now.none { it.name == name }) { _userPresets.value = now.take(at) + preset + now.drop(at); savePresets() }
        }
    }

    fun renamePreset(old: String, new: String) {
        _userPresets.value = _userPresets.value.map { if (it.name == old) it.copy(name = new) else it }
        savePresets()
        if (_state.value.preset == old) update { it.copy(preset = new) }
    }

    fun exportPresets(): String = JSONArray(_userPresets.value.map { it.toJson() }).toString(1)

    /** Adds the presets in [json] (replacing same names); returns how many. */
    fun importPresets(json: String): Int {
        val a = JSONArray(json)
        val imported = (0 until a.length()).map { EqPreset.fromJson(a.getJSONObject(it)) }
        val names = imported.map { it.name }.toSet()
        _userPresets.value = _userPresets.value.filter { it.name !in names } + imported
        savePresets()
        return imported.size
    }

    /**
     * The sound goes to output [key] now (M8): the EQ saved for it applies, the one in use is saved under the output before.
     * Without [perOutput] every output has the one in use. Also when that setting changes: it applies at once.
     */
    fun switchRoute(key: String, label: String, perOutput: Boolean) {
        val to = if (perOutput) key else "default"
        val name = label.takeIf { perOutput }
        if (to == routeKey && _routeLabel.value == name) return
        saveNow()
        forgotten = null
        routeKey = to
        _routeLabel.value = name
        val stored = if (perOutput) synchronized(profiles) { profiles.optJSONObject(to) } else null
        if (stored != null) _state.value = EqState.fromJson(stored)
        publisher.now()
        saveNow()
    }

    /** What output [key] keeps; [label] is its name. */
    class Profile(val key: String, val label: String, val eq: EqState)

    fun profiles(): List<Profile> = synchronized(profiles) {
        profiles.keys().asSequence().filter { it != "default" }.mapNotNull { k ->
            profiles.optJSONObject(k)?.let { Profile(k, it.optString("label").ifBlank { k }, EqState.fromJson(it)) }
        }.sortedBy { it.label.lowercase() }.toList()
    }

    /** The output in use, when its profile was deleted: it is kept again once something about the sound is changed. */
    private var forgotten: String? = null

    /** Output [key] starts from the last curve used, like a new one. The sound stays as it is. Answers what puts it back (Undo). */
    fun deleteProfile(key: String): () -> Unit {
        val profile = synchronized(profiles) { profiles.remove(key) } ?: return {}
        if (key == routeKey) forgotten = key
        writeProfiles()
        return {
            if (forgotten == key) forgotten = null
            synchronized(profiles) { if (!profiles.has(key)) profiles.put(key, profile) }
            writeProfiles()
        }
    }

    // --- publishing -----------------------------------------------------------------------------------------------

    private fun paramsNow(): DspParams {
        val s = _state.value
        val filters = when (s.mode) {
            EqMode.GRAPHIC -> {
                val gains = if (settings[S.accurateBands]) EqDesign.correctedGains(s.layout, s.gains, settings[S.gainRange].db)
                else DoubleArray(s.layout.count) { s.gains[it].toDouble() }
                if (s.gains.all { it == 0f }) emptyList() else EqDesign.graphicSpecs(s.layout, gains)
            }
            EqMode.TONE -> if (s.tone.all { it == 0f }) emptyList() else ToneTuning.specs(s.tone)
        }
        return DspParams(s.on, filters, s.autoPreamp, s.preampDb, s.balance, s.mono, settings[S.limiter],
            settings[S.limiterCeiling].db)
    }

    // --- persistence ------------------------------------------------------------------------------------------------

    private fun writeProfiles() {
        scope.launch(writer) {   // what is there when its turn comes; a full disk keeps the old file
            runCatching { writeWhole(file, synchronized(profiles) { profiles.toString() }) }.onFailure { Log.w("TFDSP", "eq.json was not written", it) }
        }
    }

    /** A new file in place of [f] in one step: the app killed halfway left a cut file, and its curves or presets lost. */
    private fun writeWhole(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(f)
    }

    private fun saveSoon() {
        saveJob?.cancel()
        saveJob = scope.launch { delay(500); saveNow() }
    }

    private fun saveNow() {
        val state = _state.value.toJson().put("label", _routeLabel.value ?: "")
        synchronized(profiles) {
            if (routeKey != forgotten) profiles.put(routeKey, state)
            if (routeKey != "default") profiles.put("default", state)   // the last used curve also starts the next unknown output
        }
        writeProfiles()
    }

    private fun loadPresets(): List<EqPreset> = runCatching {
        val a = JSONArray(presetsFile.readText())
        (0 until a.length()).map { EqPreset.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    // one write at a time, each of the list as it is then: two quick changes wrote the file together, or the older last
    private fun savePresets() {
        scope.launch(Dispatchers.IO) { synchronized(presetsFile) { writeWhole(presetsFile, exportPresets()) } }
    }
}
