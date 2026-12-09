@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.music.manychord.ios

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.music.manychord.data.stats.BackupPayload
import com.music.manychord.sharedui.resources.Res
import com.music.manychord.sharedui.resources.backup_exported_months
import com.music.manychord.sharedui.resources.backup_imported_months
import com.music.manychord.sharedui.resources.something_went_wrong
import com.music.manychord.ui.screens.BackupActions
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSFileManager
import platform.Foundation.NSISO8601DateFormatter
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.darwin.NSObject

/**
 * iOS's Backup & restore (`SettingsHost.rememberBackup`): exports a cross-platform Manychord JSON backup
 * through the system share sheet / Save to Files, and restores one via `UIDocumentPickerViewController`.
 */
@Composable
internal fun rememberIosBackup(
    onExported: (String) -> Unit,
    onImported: (String) -> Unit,
): BackupActions {
    val scope = rememberCoroutineScope()
    val currentExported = rememberUpdatedState(onExported)
    val currentImported = rememberUpdatedState(onImported)

    // Held strongly so UIKit's weak `delegate` on UIDocumentPickerViewController never vanishes mid-pick.
    val pickerHolder = remember { PickerDelegateHolder() }

    return remember(scope) {
        BackupActions(
            export = {
                scope.launch {
                    val version = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "1.0.14"
                    val now = NSDate()
                    val iso = NSISO8601DateFormatter().stringFromDate(now)
                    val dateStamp = NSDateFormatter().apply { dateFormat = "yyyy-MM-dd" }.stringFromDate(now)
                    val result = withContext(Dispatchers.Default) {
                        runCatching {
                            val (text, months) = BackupPayload.encode(version, iso)
                            val bytes = text.encodeToByteArray()
                            val path = NSTemporaryDirectory() + "manychord-backup-$dateStamp.json"
                            val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
                            check(data.writeToFile(path, true)) { "Couldn't write backup file" }
                            path to months
                        }
                    }
                    result.onSuccess { (path, months) ->
                        val cleanup = { NSFileManager.defaultManager.removeItemAtPath(path, null); Unit }
                        val shown = presentShare(listOf(NSURL.fileURLWithPath(path)), onComplete = cleanup)
                        if (shown) {
                            val msg = withContext(Dispatchers.Default) { getString(Res.string.backup_exported_months, months) }
                            currentExported.value(msg)
                        } else {
                            cleanup()
                            val err = withContext(Dispatchers.Default) { getString(Res.string.something_went_wrong) }
                            currentExported.value(err)
                        }
                    }.onFailure { e ->
                        val fallback = withContext(Dispatchers.Default) { getString(Res.string.something_went_wrong) }
                        currentExported.value(e.message ?: fallback)
                    }
                }
            },
            import = {
                var top = UIApplication.sharedApplication.keyWindow?.rootViewController
                while (top?.presentedViewController != null) top = top?.presentedViewController
                if (top != null) {
                    val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeJSON), asCopy = true)
                    val delegate = BackupDocumentDelegate { url ->
                        pickerHolder.active = null
                        if (url == null) return@BackupDocumentDelegate
                        scope.launch {
                            val outcome = withContext(Dispatchers.Default) {
                                runCatching {
                                    val accessed = url.startAccessingSecurityScopedResource()
                                    try {
                                        val data = NSData.dataWithContentsOfURL(url) ?: error("Couldn't read backup file")
                                        val len = data.length.toInt()
                                        val bytes = if (len == 0) ByteArray(0) else data.bytes?.readBytes(len) ?: error("Couldn't read backup file")
                                        BackupPayload.decodeAndApply(bytes.decodeToString()) {
                                            IosSearchHistory.reload()
                                        }
                                    } finally {
                                        if (accessed) url.stopAccessingSecurityScopedResource()
                                    }
                                }
                            }
                            outcome.onSuccess { summary ->
                                val msg = withContext(Dispatchers.Default) {
                                    getString(Res.string.backup_imported_months, summary.months, summary.settings)
                                }
                                currentImported.value(msg)
                            }.onFailure { e ->
                                val fallback = withContext(Dispatchers.Default) { getString(Res.string.something_went_wrong) }
                                currentImported.value(e.message ?: fallback)
                            }
                        }
                    }
                    pickerHolder.active = delegate
                    picker.delegate = delegate
                    top.presentViewController(picker, animated = true, completion = null)
                }
            },
        )
    }
}

private class PickerDelegateHolder {
    var active: BackupDocumentDelegate? = null
}

private class BackupDocumentDelegate(
    private val onResult: (NSURL?) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        onResult(didPickDocumentsAtURLs.firstOrNull() as? NSURL)
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onResult(null)
    }
}
