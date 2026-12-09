package com.music.manychord.data.stats

import com.music.manychord.data.settings.AppSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Shared JSON backup schema and codecs used by both Android (`Backup`) and iOS (`IosBackup`).
 *
 * Keeps settings typed (`bool`, `int`, `long`, `float`, `string`, `stringSet`) so numbers round-trip
 * cleanly across Android `SharedPreferences` and iOS `NSUserDefaults`.
 */
object BackupPayload {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    const val APP_TAG = "manychord"
    private const val LEGACY_APP_TAG = "laya"
    const val SCHEMA_VERSION = 1

    data class Summary(
        val months: Int,
        val settings: Int,
        val from: String,
        val at: String,
    )

    @Serializable
    data class BackupFile(
        val app: String = APP_TAG,
        val version: Int = SCHEMA_VERSION,
        val versionName: String = "",
        val exportedAt: String = "",
        val settings: Map<String, PrefValue> = emptyMap(),
        val listening: List<StoredBucket> = emptyList(),
    )

    @Serializable
    data class PrefValue(
        val type: String,
        val value: String? = null,
        val values: List<String> = emptyList(),
    ) {
        fun decoded(): Any? = when (type) {
            BOOLEAN -> value?.toBooleanStrictOrNull()
            INT -> value?.toIntOrNull()
            LONG -> value?.toLongOrNull()
            FLOAT -> value?.toFloatOrNull()
            STRING -> value
            STRING_SET -> values.toSet()
            else -> null
        }

        companion object {
            fun of(value: Any?): PrefValue? = when (value) {
                is Boolean -> PrefValue(BOOLEAN, value.toString())
                is Int -> PrefValue(INT, value.toString())
                is Long -> PrefValue(LONG, value.toString())
                is Float -> PrefValue(FLOAT, value.toString())
                is String -> PrefValue(STRING, value)
                is Set<*> -> PrefValue(STRING_SET, values = value.filterIsInstance<String>())
                else -> null
            }

            private const val BOOLEAN = "bool"
            private const val INT = "int"
            private const val LONG = "long"
            private const val FLOAT = "float"
            private const val STRING = "string"
            private const val STRING_SET = "stringSet"
        }
    }

    suspend fun encode(versionName: String, exportedAt: String): Pair<String, Int> {
        val buckets = ListeningStats.exportAll()
        val file = BackupFile(
            app = APP_TAG,
            version = SCHEMA_VERSION,
            versionName = versionName,
            exportedAt = exportedAt,
            settings = AppSettings.exportPrefs().mapNotNull { (key, value) ->
                PrefValue.of(value)?.let { key to it }
            }.toMap(),
            listening = buckets,
        )
        return json.encodeToString(BackupFile.serializer(), file) to buckets.size
    }

    suspend fun decodeAndApply(text: String, onAfterPrefsImported: () -> Unit = {}): Summary {
        val file = runCatching { json.decodeFromString(BackupFile.serializer(), text) }
            .getOrElse { error("That doesn't look like a Manychord backup") }
        require(file.app == APP_TAG || file.app == LEGACY_APP_TAG) {
            "That backup is from another app"
        }
        require(file.version <= SCHEMA_VERSION) {
            "That backup was written by a newer version of Manychord"
        }
        ListeningStats.importAll(file.listening)
        AppSettings.importPrefs(file.settings.mapValues { it.value.decoded() })
        onAfterPrefsImported()
        return Summary(
            months = file.listening.size,
            settings = file.settings.size,
            from = file.versionName,
            at = file.exportedAt,
        )
    }
}
