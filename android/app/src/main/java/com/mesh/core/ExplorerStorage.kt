package com.mesh.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.io.File

object ExplorerStorage {
    fun permitted(context: Context): Boolean = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    fun store(context: Context): ExplorerStore {
        val app = context.applicationContext
        val roots = mutableListOf(Environment.getExternalStorageDirectory().canonicalFile)
        app.getExternalFilesDirs(null).filterNotNull().forEach {
            val marker = it.path.indexOf("/Android/")
            if (marker > 0) roots += File(it.path.substring(0, marker)).canonicalFile
        }
        return ExplorerStore(roots.distinct()) { permitted(app) }
    }
}
