package com.example.cloudplayx

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class TeraBoxBrowserActivity : AppCompatActivity() {
    private lateinit var authManager: AuthManager
    private lateinit var driveManager: CloudDriveManager
    private lateinit var pathText: TextView
    private lateinit var clearBtn: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var listView: ListView

    private var currentDir = "/"
    private var currentItems: List<TeraBoxItem> = emptyList()

    private val tempPrefs by lazy {
        getSharedPreferences("cloudplayx_temp_exports", Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authManager = AuthManager(applicationContext)
        driveManager = CloudDriveManager(applicationContext)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        clearBtn = Button(this).apply {
            setBackgroundColor(Color.parseColor("#DC2626"))
            setTextColor(Color.WHITE)
            setOnClickListener { clearAllTemporaryImports() }
        }

        pathText = TextView(this).apply {
            text = "TeraBox: /"
            textSize = 16f
            setPadding(0, 16, 0, 12)
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }

        listView = ListView(this)

        root.addView(clearBtn)
        root.addView(pathText)
        root.addView(progressBar)
        root.addView(
            listView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)

        updateClearButtonText()

        listView.setOnItemClickListener { _, _, position, _ ->
            if (currentDir != "/" && position == 0) {
                val parent = currentDir.substringBeforeLast('/', "").ifBlank { "/" }
                loadDirectory(parent)
                return@setOnItemClickListener
            }
            val index = if (currentDir != "/") position - 1 else position
            val item = currentItems.getOrNull(index) ?: return@setOnItemClickListener
            if (item.isDir) {
                loadDirectory(item.path)
            } else {
                downloadAndExportForEditor(item)
            }
        }

        loadDirectory("/")
    }

    private fun getSavedTempUris(): MutableSet<String> {
        return tempPrefs.getStringSet("uris", emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun trackTempUri(uriString: String) {
        val set = getSavedTempUris()
        set.add(uriString)
        tempPrefs.edit().putStringSet("uris", set).apply()
        updateClearButtonText()
    }

    private fun updateClearButtonText() {
        val count = getSavedTempUris().size
        clearBtn.text = "Delete Temporary Files from Phone ($count)"
        clearBtn.isEnabled = count > 0 || (driveManager.cacheSizeBytes() > 0L)
    }

    private fun clearAllTemporaryImports() {
        val saved = getSavedTempUris()
        var deletedCount = 0

        for (uriStr in saved) {
            try {
                if (uriStr.startsWith("content://")) {
                    val rows = contentResolver.delete(Uri.parse(uriStr), null, null)
                    if (rows > 0) deletedCount++
                } else {
                    val f = File(uriStr)
                    if (f.exists() && f.delete()) {
                        deletedCount++
                        MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), null, null)
                    }
                }
            } catch (_: Exception) {
            }
        }

        driveManager.getCacheRoot().listFiles()?.forEach { file ->
            file.deleteRecursively()
        }

        tempPrefs.edit().remove("uris").apply()
        updateClearButtonText()
        Toast.makeText(
            this,
            "Phone se $deletedCount temporary files + cache delete ho gaye!",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun loadDirectory(dir: String) {
        val cookies = authManager.getToken(AuthManager.Provider.TERA_BOX)
        if (cookies.isNullOrBlank()) {
            Toast.makeText(this, "Pehle TeraBox connect karo", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        currentDir = dir
        pathText.text = "TeraBox: $dir"
        progressBar.visibility = View.VISIBLE

        Thread {
            val client = TeraBoxApiClient(cookies, authManager.getTeraBoxHost())
            val items = try {
                client.listDirectory(dir)
            } catch (_: Exception) {
                emptyList()
            }
            runOnUiThread {
                progressBar.visibility = View.GONE
                currentItems = items
                val labels = ArrayList<String>()
                if (dir != "/") labels.add(".. (Back)")
                for (it in items) {
                    val icon = if (it.isDir) "📁" else "🎬"
                    val sizeMb = if (it.isDir) "" else " (${String.format("%.1f", it.size / (1024.0 * 1024.0))} MB)"
                    labels.add("$icon ${it.name}$sizeMb")
                }
                listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
            }
        }.start()
    }

    private fun downloadAndExportForEditor(item: TeraBoxItem) {
        val cookies = authManager.getToken(AuthManager.Provider.TERA_BOX) ?: return
        progressBar.visibility = View.VISIBLE
        Toast.makeText(this, "Importing ${item.name}...", Toast.LENGTH_SHORT).show()

        Thread {
            val client = TeraBoxApiClient(cookies, authManager.getTeraBoxHost())
            val tempFile = File(
                driveManager.getCacheRoot(),
                "export_${System.currentTimeMillis()}_${item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
            )
            try {
                var lastErr: Exception? = null
                for (attempt in 1..2) {
                    try {
                        val target = if (attempt == 1) item else item.copy(dlink = "")
                        val url = client.resolveDownloadUrl(target)
                            ?: throw IllegalStateException("Download link not found")
                        client.downloadToFile(url, tempFile)
                        lastErr = null
                        break
                    } catch (e: Exception) {
                        tempFile.delete()
                        lastErr = e
                    }
                }
                if (lastErr != null) throw lastErr

                val mime = guessMime(item.name)
                val saved = saveToPublicMediaStore(tempFile, item.name, mime)
                tempFile.delete()

                runOnUiThread {
                    progressBar.visibility = View.GONE
                    if (saved == null) {
                        Toast.makeText(this, "Storage me save nahi ho paya", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val (shareUri, trackKey) = saved
                    trackTempUri(trackKey)

                    AlertDialog.Builder(this)
                        .setTitle("Imported for Editing!")
                        .setMessage("${item.name} temporary storage (CloudPlayX folder) me aa gaya hai. Edit khatam hone ke baad red button se delete kar dena.")
                        .setPositiveButton("Share to Editor") { _, _ ->
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = mime
                                putExtra(Intent.EXTRA_STREAM, shareUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(share, "Open in Video Editor"))
                        }
                        .setNegativeButton("OK", null)
                        .show()
                }
            } catch (e: Exception) {
                tempFile.delete()
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    Toast.makeText(this, "Import error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun saveToPublicMediaStore(
        sourceFile: File,
        fileName: String,
        mimeType: String
    ): Pair<Uri, String>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val (collection, relativeDir) = when {
                mimeType.startsWith("video/") ->
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/CloudPlayX"
                mimeType.startsWith("audio/") ->
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MUSIC}/CloudPlayX"
                mimeType.startsWith("image/") ->
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/CloudPlayX"
                else ->
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/CloudPlayX"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(collection, values) ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out, 32 * 1024) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri to uri.toString()
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "CloudPlayX"
            )
            dir.mkdirs()
            val dest = File(dir, fileName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, 32 * 1024) }
            }
            MediaScannerConnection.scanFile(this, arrayOf(dest.absolutePath), arrayOf(mimeType), null)
            return Uri.fromFile(dest) to dest.absolutePath
        }
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "video/mp4"
    }
}
