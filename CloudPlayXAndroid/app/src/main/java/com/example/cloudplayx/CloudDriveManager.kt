package com.example.cloudplayx

import android.content.Context
import java.io.File

class CloudDriveManager(private val context: Context) {
    private val _cloudRoot: File by lazy {
        File(context.getExternalFilesDir(null), "cloud_drive").apply { mkdirs() }
    }

    private val _cacheRoot: File by lazy {
        File(context.getExternalFilesDir(null), "cache").apply { mkdirs() }
    }

    fun getCloudRoot(): File = _cloudRoot
    fun getCacheRoot(): File = _cacheRoot

    fun mount(provider: String, account: String) {
        _cloudRoot.mkdirs()
    }

    fun isMounted(): Boolean = _cloudRoot.exists() && _cloudRoot.listFiles() != null

    fun listCloudFiles(): Array<File>? = _cloudRoot.listFiles()

    fun listCacheFiles(): Array<File>? = _cacheRoot.listFiles()

    fun cacheSizeBytes(): Long = _cacheRoot.walk().filter { it.isFile }.sumOf { it.length() }

    fun cloudSizeBytes(): Long = _cloudRoot.walk().filter { it.isFile }.sumOf { it.length() }
}
