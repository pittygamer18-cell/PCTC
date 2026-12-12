package com.matthew.pctc

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * PCTC's settings file ("pctc"). Older builds kept everything in a file called "nova";
 * the first time this runs it copies those settings over and removes the old file.
 */
object Prefs {
    private const val NAME = "pctc"
    private const val OLD = "nova"
    @Volatile private var migrated = false

    fun get(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext ?: ctx
        if (!migrated) migrate(app)
        return app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    }

    @Synchronized private fun migrate(ctx: Context) {
        if (migrated) return
        migrated = true
        try {
            val oldFile = File(ctx.applicationInfo.dataDir, "shared_prefs/$OLD.xml")
            if (!oldFile.exists()) return
            val old = ctx.getSharedPreferences(OLD, Context.MODE_PRIVATE)
            val ed = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            for ((k, v) in old.all) {
                when (v) {
                    is Boolean -> ed.putBoolean(k, v)
                    is Int -> ed.putInt(k, v)
                    is Long -> ed.putLong(k, v)
                    is Float -> ed.putFloat(k, v)
                    is String -> ed.putString(k, v)
                    is Set<*> -> ed.putStringSet(k, v.filterIsInstance<String>().toSet())
                }
            }
            ed.commit()
            old.edit().clear().commit()
            if (android.os.Build.VERSION.SDK_INT >= 24) ctx.deleteSharedPreferences(OLD) else oldFile.delete()
        } catch (ignored: Exception) {
        }
    }
}
