package com.music.manychord.data.lyrics

internal actual fun syncPaxSenixApiKey(value: String) {
    PaxSenix.setApiKey(value)
}
