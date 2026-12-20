package com.music.manychord.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The app's own copy, in whichever language is in force.
 *
 * The catalogues are Android's own, copied in at build time from its `res` values folders,
 * so a translation written once is read by both targets and desktop never drifts into its own
 * wording for a string Android already has.
 *
 * A key with no translation in the chosen language falls back to English rather than showing the
 * key: a half-translated locale should read as mostly-English, not as a debug build.
 */
object DesktopStrings {

    internal const val KEY_LANGUAGE = "app_language"

    // Must be initialized BEFORE init {} runs catalogue() -> load() -> unescape()!
    private val UNICODE_ESCAPE = Regex("""\\u([0-9a-fA-F]{4})""")
    private val initialSystemLocale: Locale = Locale.getDefault()

    /** The languages there are catalogues for, by IETF tag. */
    val available: List<DesktopLanguage> = listOf(
        DesktopLanguage("", "System default"),
        DesktopLanguage("ko", "한국어"),
        DesktopLanguage("en", "English"),
        DesktopLanguage("de", "Deutsch"),
        DesktopLanguage("es", "Español"),
        DesktopLanguage("fr", "Français"),
        DesktopLanguage("he", "עברית"),
        DesktopLanguage("hi", "हिन्दी"),
        DesktopLanguage("bn", "বাংলা"),
        DesktopLanguage("id", "Bahasa Indonesia"),
        DesktopLanguage("it", "Italiano"),
        DesktopLanguage("ja", "日本語"),
        DesktopLanguage("pl", "Polski"),
        DesktopLanguage("pt", "Português"),
        DesktopLanguage("ru", "Русский"),
        DesktopLanguage("tr", "Türkçe"),
        DesktopLanguage("zh-Hans", "简体中文"),
        DesktopLanguage("zh-Hant", "繁體中文"),
    )

    private val english: Map<String, String> by lazy { catalogue("en") }

    private var current by mutableStateOf<Map<String, String>>(emptyMap())
    private var revision by mutableIntStateOf(0)

    private val _language = MutableStateFlow(
        runCatching { DesktopPersistence().string(KEY_LANGUAGE) }.getOrDefault(""),
    )

    /** The stored choice: a tag, or blank for the system's own language. */
    val language: StateFlow<String> = _language

    init {
        val chosen = _language.value
        val tag = resolvedTag()
        applyJvmLocale(chosen, tag)
        current = catalogue(tag)
    }

    /** Which catalogue is actually in use, after the system default is resolved. */
    fun resolvedTag(): String {
        val chosen = _language.value
        // Migrate legacy single "zh" (Simplified) to explicit script tag.
        if (chosen.isNotBlank()) {
            if (chosen == "zh") return "zh-Hans"
            available.firstOrNull { it.tag.equals(chosen, ignoreCase = true) }?.let { return it.tag }
            return com.music.manychord.data.LocaleTags.normalizeAppTag(chosen)
        }
        val system = com.music.manychord.data.LocaleTags.normalizeAppTag(
            initialSystemLocale.toLanguageTag(),
        )
        return available.firstOrNull { it.tag.equals(system, ignoreCase = true) }?.tag ?: "en"
    }

    /**
     * One language, both layers.
     *
     * `<tag>.xml` is Android's own catalogue, copied in at build time. `desktop-<tag>.xml` holds
     * the copy only this target has — its window chrome, the source editor, output precision — and
     * is laid over the top, so a desktop key never collides with an Android one.
     *
     * zh-Hant/zh-Hans fall back to legacy "zh" files so old installs keep
     * working while the script-tagged catalogues roll out.
     */
    private fun catalogue(tag: String): Map<String, String> = when (tag) {
        "zh-Hant" ->
            load("zh-Hant").ifEmpty { load("zh") } +
                load("desktop-zh-Hant").ifEmpty { load("desktop-zh") }
        "zh-Hans" ->
            load("zh-Hans").ifEmpty { load("zh") } +
                load("desktop-zh-Hans").ifEmpty { load("desktop-zh") }
        else -> load(tag) + load("desktop-$tag")
    }

    fun setLanguage(tag: String) {
        runCatching { DesktopPersistence().saveString(KEY_LANGUAGE, tag) }
        _language.value = tag
        val resolved = resolvedTag()
        applyJvmLocale(tag, resolved)
        current = catalogue(resolved)
        revision++
    }

    private fun applyJvmLocale(chosenTag: String, resolvedTag: String) {
        runCatching {
            if (chosenTag.isBlank()) {
                Locale.setDefault(initialSystemLocale)
            } else {
                val jvmTag = when (resolvedTag) {
                    "ko" -> "ko-KR"
                    "en" -> "en-US"
                    "ja" -> "ja-JP"
                    "zh-Hans" -> "zh-CN"
                    "zh-Hant" -> "zh-TW"
                    else -> resolvedTag
                }
                Locale.setDefault(Locale.forLanguageTag(jvmTag))
            }
        }
    }

    /** The label shown for the stored choice. */
    fun languageLabel(): String {
        revision // Observe Compose language switches
        val chosen = _language.value
        if (chosen.isBlank()) return get("d_system_default", "System default")
        return available.firstOrNull { it.tag == chosen }?.label ?: get("d_system_default", "System default")
    }

    /**
     * The string for [key], or [fallback] when no catalogue has one.
     *
     * The fallback is the English text the call site would otherwise have held literally, so an
     * untranslated key still reads as the sentence it was written as.
     */
    operator fun get(key: String, fallback: String = key): String {
        revision // Observe Compose language switches
        return current[key] ?: english[key] ?: fallback
    }

    /** As [get], with Android's `%1$s`-style positional arguments filled in. */
    fun format(key: String, vararg arguments: Any?, fallback: String = key): String =
        runCatching { String.format(get(key, fallback), *arguments) }.getOrDefault(get(key, fallback))

    private fun load(tag: String): Map<String, String> = runCatching {
        val stream = DesktopStrings::class.java.getResourceAsStream("/strings/$tag.xml")
            ?: return@runCatching emptyMap()
        val document = stream.use {
            DocumentBuilderFactory.newInstance()
                .apply { isNamespaceAware = false }
                .newDocumentBuilder()
                .parse(it)
        }
        val nodes = document.getElementsByTagName("string")
        buildMap {
            for (index in 0 until nodes.length) {
                val node = nodes.item(index)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                put(name, unescape(node.textContent.orEmpty()))
            }
        }
    }.getOrDefault(emptyMap())

    /**
     * A catalogue value as the UI should read it.
     *
     * Android escapes an apostrophe for its own resource parser, and a `\uXXXX` can survive a
     * round trip out of source into a catalogue — either of which would otherwise be drawn
     * literally, which is how "Don't" once reached the screen as "Don\u2019t".
     */
    internal fun unescape(raw: String): String {
        val decoded = UNICODE_ESCAPE.replace(raw) { it.groupValues[1].toInt(16).toChar().toString() }
        return decoded.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n")
    }
}

/** One entry in the language picker. */
data class DesktopLanguage(val tag: String, val label: String) {
    fun displayLabel(): String =
        if (tag.isBlank()) DesktopStrings["d_system_default", label] else label
}
