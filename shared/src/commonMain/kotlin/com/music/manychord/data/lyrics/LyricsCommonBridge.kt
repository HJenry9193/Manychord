package com.music.manychord.data.lyrics

import io.ktor.http.URLBuilder

fun URLBuilder.param(name: String, value: String) {
    parameters.append(name, value)
}

fun normalizePaxSenixApiKey(value: String): String {
    val trimmed = value.trim()
    return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
        trimmed.substringAfter(' ').trim()
    } else {
        trimmed
    }
}

internal expect fun syncPaxSenixApiKey(value: String)
