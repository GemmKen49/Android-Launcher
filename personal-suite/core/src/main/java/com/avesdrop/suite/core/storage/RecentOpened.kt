package com.avesdrop.suite.core.storage

import android.content.Context
import java.io.File

/** What was opened through the suite (files and folders), newest first. Android doesn't tell us about other apps. */
object RecentOpened {
    private const val LIMIT = 200
    private const val KEY = "paths"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("recent_opened", Context.MODE_PRIVATE)

    private fun saved(context: Context): List<String> =
        prefs(context).getString(KEY, null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    @Synchronized
    fun record(context: Context, path: String) {
        if (path.isEmpty() || '\n' in path) return
        if (path.startsWith(context.cacheDir.path)) return // temporary copies, e.g. from inside an archive
        val paths = listOf(path) + saved(context).filter { it != path }
        prefs(context).edit().putString(KEY, paths.take(LIMIT).joinToString("\n")).apply()
    }

    /** Only what still exists. Blocking: call off the main thread. */
    fun list(context: Context): List<File> = saved(context).map(::File).filter { it.exists() }
}
