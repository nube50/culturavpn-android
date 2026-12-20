package io.nekohasekai.sagernet.utils

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.runBlocking

/**
 * ContentProvider for ADB access to subscription JSON export.
 * Always excludes private keys for security.
 *
 * Usage: adb shell content read --uri content://net.simbabox.subscription.export/json
 * With settings: adb shell content read --uri content://net.simbabox.subscription.export/json?settings=1
 * All profiles: adb shell content read --uri content://net.simbabox.subscription.export/json?all=1
 */
class SubscriptionExportProvider : ContentProvider() {

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val includeSettings = uri.getQueryParameter("settings") == "1"
        val allProfiles = uri.getQueryParameter("all") == "1"

        val options = YggdrasilSubscriptionExport.ExportOptions(
            includePrivateKeys = false, // never expose via ADB
            includeGlobalSettings = includeSettings,
            activeProfileOnly = !allProfiles,
        )

        val json = runBlocking { YggdrasilSubscriptionExport.export(options) }
        val bytes = json.toString(2).toByteArray()

        val pipe = ParcelFileDescriptor.createPipe()
        Thread {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
        }.start()
        return pipe[0]
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri) = "application/json"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, sa: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, sa: Array<out String>?) = 0
}
