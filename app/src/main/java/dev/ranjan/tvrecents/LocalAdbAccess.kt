package dev.ranjan.tvrecents

import android.content.Context
import java.io.File

/** Shares the local ADB identity and user opt-in between setup and the switcher. */
internal object LocalAdbAccess {
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
    }

    fun client(context: Context): LocalAdbClient =
        LocalAdbClient(File(context.noBackupFilesDir, "local-adb-key"))

    private const val PREFS = "local_adb"
    private const val ENABLED = "enabled"
}
