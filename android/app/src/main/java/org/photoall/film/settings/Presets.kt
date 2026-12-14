package org.photoall.film.settings

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shooting presets: chosen parts of the look and the exposure, kept under a name, put back in
 * one tap (or by sliding onto it from a long press on the tools capsule). A preset holds only
 * the parts ticked when it was saved, and putting it back changes only those. Never in a
 * preset: the device, screen and storage settings (theme, haptics, RAW and its keeping, size
 * and quality, the viewfinder's own display, guides, focus, flash mode, the reel, the retired
 * HDR+). Kept as JSON in their own preferences.
 */
object Presets {
    private const val PREFS = "presets"
    private const val KEY = "list"
    private const val LAST_PARTS = "last_parts"

    /** What a preset never touches. */
    private val EXCLUDED = setOf(
        Settings.THEME, Settings.HAPTICS, Settings.FRAME_AUTO,
        Settings.RAW, Settings.KEEP_RAW, Settings.PRIVATE_PHOTOS, Settings.LONG_EDGE, Settings.JPEG_QUALITY,
        Settings.FINDER_EV, Settings.FINDER_LUT, Settings.FINDER_SOFT, Settings.FINDER_SAT, Settings.FINDER_GRAIN,
        Settings.REEL_ON, Settings.REEL_BEFORE, Settings.REEL_AFTER,
        Settings.HDR, Settings.HDR_FRAMES, Settings.HDR_UNDER, Settings.HDR_LONG, Settings.HDR_TONE,
        Settings.FLASH, Settings.FLICKER, Settings.GUIDES, Settings.HISTOGRAM, Settings.PEAKING,
        Settings.FOCUS, Settings.FOCUS_DISTANCE,
        // X17U: what the ring, the grip and the screen do is the phone's, not a look's
        Settings.RING_MODE, Settings.RING_STEP, Settings.AUTO_ROTATE, Settings.SWIPE_PRESETS,
        Settings.GRIP_DIAL, Settings.GRIP_DIAL_REVERSED, Settings.GRIP_SHOW, Settings.GRIP_LEVER, Settings.GRIP_VIDEO, Settings.GRIP_DIRECT,
    )

    /** The parts a preset may hold, in the order they are offered. */
    enum class Part(val label: String) { FILM("胶片"), PAPER("相纸"), LUT("LUT 与强度"), DEVELOP("冲洗参数"), EXPOSURE("曝光与测光"), DENOISE("降噪"), FRAME("边框") }

    private val PART_KEYS: Map<Part, Set<String>> = mapOf(
        Part.FILM to setOf(Settings.FILM_ON, "film"),
        Part.PAPER to setOf(Settings.PRINT_ON, "paper"),
        Part.LUT to setOf(Settings.LUT, Settings.LUT_ON, Settings.LUT_STRENGTH),
        Part.EXPOSURE to setOf(Settings.MANUAL, Settings.ISO, Settings.SHUTTER, Settings.WHITE_BALANCE, Settings.METERING,
            Settings.RAW_EV, Settings.FILM_ISO, Settings.SOFT_3A, Settings.HIGHLIGHT,
            Settings.FLASH_UNDER, Settings.FLASH_FILL, Settings.FLASH_WHITE),
        Part.DENOISE to setOf(Settings.CHROMA_NR, Settings.RAW_DENOISE),
        Part.FRAME to setOf(Settings.FRAME, Settings.FRAME_TEXT, Settings.FRAME_DATE, Settings.FRAME_INFO, Settings.FRAME_DEVICE, Settings.FRAME_RECIPE),
    )

    /** Every key a preset may keep. */
    val keys: List<String> by lazy { Settings.all.map { it.key }.filter { it !in EXCLUDED } }

    /** The part a key belongs to: the development parameters are everything not named. */
    fun partOf(key: String): Part = PART_KEYS.entries.firstOrNull { key in it.value }?.key ?: Part.DEVELOP

    class Preset(val name: String, val created: Long, val values: Map<String, Float>, val hidden: Boolean = false) {
        /** The parts this preset holds. */
        val parts: Set<Part> get() = values.keys.map { partOf(it) }.toSet()
        /** A look (film, paper or LUT) rather than the 调参台's parameters alone: what a swipe steps through. */
        val isLook: Boolean get() = parts.any { it == Part.FILM || it == Part.PAPER || it == Part.LUT }
    }

    fun list(context: Context): List<Preset> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val v = o.optJSONObject("values") ?: return@mapNotNull null
                val values = HashMap<String, Float>()
                for (k in v.keys()) values[k] = v.optDouble(k).toFloat()
                Preset(o.optString("name", "预设"), o.optLong("created"), values, o.optBoolean("hidden", false))
            }
        }.getOrDefault(emptyList())
    }

    private fun write(context: Context, presets: List<Preset>) {
        val array = JSONArray()
        for (p in presets) array.put(JSONObject().apply {
            put("name", p.name); put("created", p.created); if (p.hidden) put("hidden", true)
            put("values", JSONObject().apply { for ((k, v) in p.values) put(k, v.toDouble()) })
        })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
    }

    /** The parts ticked the last time a preset was saved (all of them the first time). */
    fun lastParts(context: Context): Set<Part> {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(LAST_PARTS, null)
            ?: return Part.values().toSet()
        return Part.values().filter { it.name in saved }.toSet().ifEmpty { Part.values().toSet() }
    }

    /** The settings as they are now, in [parts]. */
    fun capture(store: SettingValues, parts: Set<Part> = Part.values().toSet()): Map<String, Float> =
        keys.filter { partOf(it) in parts }.associateWith { store[it] }

    fun add(context: Context, name: String, store: SettingValues, parts: Set<Part>, remember: Boolean = true) {
        if (remember) context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(LAST_PARTS, parts.map { it.name }.toSet()).apply()
        write(context, list(context) + Preset(name, System.currentTimeMillis(), capture(store, parts)))
    }

    /** The preset's own parts, taken again from the settings now. */
    fun update(context: Context, index: Int, store: SettingValues) = write(context, list(context).mapIndexed { i, p ->
        if (i == index) Preset(p.name, p.created, capture(store, p.parts), p.hidden) else p
    })

    fun rename(context: Context, index: Int, name: String) = write(context, list(context).mapIndexed { i, p ->
        if (i == index) Preset(name, p.created, p.values, p.hidden) else p
    })

    /**
     * Shown or left out of the swipe. The hidden sink to the end of the list; one shown again
     * goes last of the shown, so the list reads: the presets in use, then the ones put away.
     */
    fun setHidden(context: Context, index: Int, hidden: Boolean) {
        val l = list(context).toMutableList()
        val p = l.getOrNull(index) ?: return
        l.removeAt(index)
        val moved = Preset(p.name, p.created, p.values, hidden)
        if (hidden) l.add(moved) else l.add(l.count { !it.hidden }, moved)
        write(context, l)
    }

    /** The shown first, the hidden after, each in their own order (written only when it changes). */
    fun normalize(context: Context) {
        val l = list(context)
        val sorted = l.filter { !it.hidden } + l.filter { it.hidden }
        if (sorted.map { it.created } != l.map { it.created }) write(context, sorted)
    }

    /** The preset at [from] moved to [to] (the order the list and the swipe follow). */
    fun move(context: Context, from: Int, to: Int) {
        val l = list(context).toMutableList()
        if (from !in l.indices) return
        val p = l.removeAt(from)
        l.add(to.coerceIn(0, l.size), p)
        write(context, l.filter { !it.hidden } + l.filter { it.hidden })
    }

    /**
     * The paper a film is printed on by default: the one its notes (filmnotes.js, 在 Photo All
     * 里) recommend; null for slides and Tri-X, scanned straight. An index into [papers].
     */
    fun defaultPaper(film: String, papers: List<String>): Int? {
        fun paper(name: String) = papers.indexOfFirst { it == name }.takeIf { it >= 0 }
        return when {
            film.contains("positive") -> null
            film.contains("double-x") -> paper("kodak 2302 (b/w)")
            film.contains("vision3") || film.contains("verita") -> paper("kodak 2383")
            film.contains("ektar") -> paper("kodak endura premier")
            film.startsWith("fujifilm") -> paper("fujifilm crystal archive type ii")
            else -> paper("kodak portra endura")
        }
    }

    /** The film's default print: its paper (or a straight scan). Changes only what differs. */
    fun applyDefaultPaper(store: SettingValues, film: String, papers: List<String>) {
        val p = defaultPaper(film, papers)
        if (p != null) { if (store[Settings.PRINT_ON] != 1f) store[Settings.PRINT_ON] = 1f; if (store["paper"] != p.toFloat()) store["paper"] = p.toFloat() }
        else if (store[Settings.PRINT_ON] != 0f) store[Settings.PRINT_ON] = 0f
    }

    /** The development parameters (film and paper exposure, contrast, grain, halation…) back to default. */
    fun resetDevelop(store: SettingValues): Int {
        var changed = 0
        for (k in keys.filter { partOf(it) == Part.DEVELOP }) {
            val d = Settings.byKey[k]?.default ?: continue
            if (store[k] != d) { store[k] = d; changed++ }
        }
        return changed
    }

    /** The presets a swipe steps through: looks, not hidden, in the list's order. */
    fun swipeable(context: Context) = list(context).filter { !it.hidden && it.isLook }

    private const val BUILTINS = "builtins_v1"

    /**
     * Once: a preset for every film stock with the paper the film notes (filmnotes.js, 在 Photo
     * All 里) recommend for it; slides and Tri-X scanned straight (no print). Added after the
     * user's own, film and paper only (the LUT and the development as they are).
     */
    /** "Pro 400H", "Vision3 50D": a film's name without its maker, its speed letters capital. */
    fun filmTitle(name: String) = name.substringBefore(" (").split(' ')
        .filter { it.isNotEmpty() && it !in setOf("kodak", "fujifilm") }
        .joinToString(" ") { w -> w.split('-').joinToString("-") { it.replaceFirstChar { c -> c.uppercase() } } }
        .replace(Regex("""(\d)([a-z]+)""")) { m -> m.groupValues[1] + m.groupValues[2].uppercase() }

    fun seedBuiltins(context: Context, films: List<String>, papers: List<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // the first built-ins were named "Pro 400h", "Vision3 50d": put right where still so
        if (prefs.getBoolean(BUILTINS, false) && !prefs.getBoolean("builtin_names_v3", false) && films.isNotEmpty()) {
            write(context, list(context).map { p ->
                val i = p.values["film"]?.toInt()
                val fixed = i?.let { films.getOrNull(it) }?.let { filmTitle(it) }
                if (fixed != null && p.name.equals(fixed, ignoreCase = true) && p.name != fixed) Preset(fixed, p.created, p.values, p.hidden) else p
            })
            prefs.edit().putBoolean("builtin_names_v3", true).apply()
        }
        if (prefs.getBoolean(BUILTINS, false) || films.isEmpty() || papers.isEmpty()) return
        fun paperFor(film: String): Int? = defaultPaper(film, papers)
        fun pretty(name: String) = name.substringBefore(" (").split(' ')
            .filter { it.isNotEmpty() && it !in setOf("kodak", "fujifilm") }
            .joinToString(" ") { w -> w.split('-').joinToString("-") { it.replaceFirstChar { c -> c.uppercase() } } }
            .replace("Xtra", "Xtra").replace("Push", "Push")
        val start = System.currentTimeMillis()
        val made = films.mapIndexed { i, film ->
            val p = paperFor(film)
            val values = HashMap<String, Float>()
            values[Settings.FILM_ON] = 1f; values["film"] = i.toFloat()
            if (p != null && p >= 0) { values[Settings.PRINT_ON] = 1f; values["paper"] = p.toFloat() }
            else values[Settings.PRINT_ON] = 0f
            Preset(filmTitle(film), start + i, values)
        }
        write(context, list(context) + made)
        prefs.edit().putBoolean(BUILTINS, true).putBoolean("builtin_names_v3", true).apply()
    }

    fun delete(context: Context, index: Int) = write(context, list(context).filterIndexed { i, _ -> i != index })

    /**
     * Puts the preset's values back: only those that differ, and only keys still known (a
     * preset from an older version may hold one that is gone). Values out of a setting's range
     * (a LUT since removed) are clamped. Returns how many changed.
     */
    fun apply(preset: Preset, store: SettingValues): Int {
        var changed = 0
        for ((k, v) in preset.values) {
            if (k !in keys) continue
            val setting = Settings.byKey[k] ?: continue
            val value = when (setting) {
                is Setting.Slider -> v.coerceIn(setting.min, setting.max)
                is Setting.Choice -> v.coerceIn(0f, (setting.options.size - 1).toFloat())
                else -> v
            }
            if (store[k] != value) { store[k] = value; changed++ }
        }
        return changed
    }

    /** What an engine preset holds: the development parameters and the denoise (the 调参台's). */
    val ENGINE_PARTS = setOf(Part.DEVELOP, Part.DENOISE)

    /** The engine presets (those holding only engine parameters), with their places in the list. */
    fun engine(context: Context) = list(context).withIndex().filter { (_, p) -> p.parts.isNotEmpty() && ENGINE_PARTS.containsAll(p.parts) }

    private fun engineKeys() = keys.filter { partOf(it) in ENGINE_PARTS }

    /** The engine parameters all at their defaults. */
    fun engineDefault(store: SettingValues) = engineKeys().all { k -> Settings.byKey[k]?.let { store[k] == it.default } ?: true }

    /** Every engine parameter back to its default; how many changed. */
    fun resetEngine(store: SettingValues): Int {
        var changed = 0
        for (k in engineKeys()) {
            val d = Settings.byKey[k]?.default ?: continue
            if (store[k] != d) { store[k] = d; changed++ }
        }
        return changed
    }

    private const val ENGINE_ACTIVE = "engine_active"

    /** Marks the engine chip last tapped: 0 for 默认, else the preset's `created`. */
    fun setEngineActive(context: Context, id: Long) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(ENGINE_ACTIVE, id).apply()

    /**
     * The one engine chip that is lit (single choice): the one last tapped while the settings
     * are still its, else the first whose values match (默认 first); -1 when none matches. Two
     * presets with the same values (one saved without changes equals 默认) no longer light
     * together.
     */
    fun engineSelected(context: Context, store: SettingValues): Long {
        val engine = engine(context).map { it.value }
        fun holds(id: Long) = if (id == 0L) engineDefault(store) else engine.any { it.created == id && matches(it, store) }
        val active = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(ENGINE_ACTIVE, -1L)
        if (active >= 0 && holds(active)) return active
        if (engineDefault(store)) return 0L
        return engine.firstOrNull { matches(it, store) }?.created ?: -1L
    }

    /** Whether the settings now are this preset's (in the parts it holds). */
    fun matches(preset: Preset, store: SettingValues) =
        preset.values.all { (k, v) -> k !in keys || Settings.byKey[k] == null || store[k] == v }
}
