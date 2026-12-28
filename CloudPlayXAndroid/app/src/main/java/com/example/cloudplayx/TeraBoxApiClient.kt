package com.example.cloudplayx

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class TeraBoxItem(
    val fsId: Long,
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedMs: Long,
    val dlink: String
)

data class ApiResult(
    val ok: Boolean,
    val message: String = ""
)

class TeraBoxApiClient(
    private val cookies: String,
    initialHost: String = "www.terabox.com"
) {
    @Volatile
    private var activeHost: String = initialHost.ifBlank { "www.terabox.com" }

    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val CHUNK_SIZE = 4 * 1024 * 1024
        @Volatile
        private var cachedJsToken: String = ""
        @Volatile
        private var cachedBdsToken: String = ""
    }

    private fun ensureTokens() {
        if (cachedJsToken.isBlank()) {
            try {
                val html = httpGetString("https://$activeHost/main")
                val patterns = listOf(
                    Regex("fn%28%22([A-Fa-f0-9]+)%22%29"),
                    Regex("jsToken\\s*[:=]\\s*\\x22([A-Fa-f0-9]+)\\x22"),
                    Regex("jsToken%22%3A%22([A-Fa-f0-9]+)%22")
                )
                val found = patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1) }.orEmpty()
                if (found.isNotBlank()) cachedJsToken = found

                val bdsRegex = Regex("bdstoken\\x22\\s*:\\s*\\x22([^\\x22]+)\\x22")
                val bdsFromHtml = bdsRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
                if (bdsFromHtml.isNotBlank()) cachedBdsToken = bdsFromHtml
            } catch (_: Exception) {
            }
        }

        if (cachedBdsToken.isBlank()) {
            try {
                val fields = URLEncoder.encode(JSONArray().put("bdstoken").put("token").toString(), "UTF-8")
                val resp = httpGetString(
                    "https://$activeHost/api/gettemplatevariable?app_id=250528&web=1&channel=dubox&clienttype=0&fields=$fields"
                )
                val json = JSONObject(resp)
                val result = json.optJSONObject("result")
                val bds = result?.optString("bdstoken", "").orEmpty()
                if (bds.isNotBlank()) cachedBdsToken = bds
            } catch (_: Exception) {
            }
        }
    }

    private fun commonQuery(): String {
        ensureTokens()
        val sb = StringBuilder("app_id=250528&web=1&channel=dubox&clienttype=0")
        if (cachedJsToken.isNotBlank()) {
            sb.append("&jsToken=").append(URLEncoder.encode(cachedJsToken, "UTF-8"))
        }
        if (cachedBdsToken.isNotBlank()) {
            sb.append("&bdstoken=").append(URLEncoder.encode(cachedBdsToken, "UTF-8"))
        }
        return sb.toString()
    }

    fun verifySession(): Boolean {
        val endpoint =
            "https://$activeHost/api/list?${commonQuery()}&order=name&desc=0&num=1&page=1&dir=%2F"
        val body = httpGetString(endpoint)
        val json = parseJsonSafe(body) ?: return false
        return json.optInt("errno", -1) == 0
    }

    fun getActiveHost(): String = activeHost

    fun listDirectory(dirPath: String): List<TeraBoxItem> {
        val encodedDir = URLEncoder.encode(dirPath, "UTF-8")
        val endpoint =
            "https://$activeHost/api/list?${commonQuery()}&order=name&desc=0&num=200&page=1&dir=$encodedDir"

        val body = httpGetString(endpoint)
        val json = parseJsonSafe(body) ?: return emptyList()
        if (json.optInt("errno", -1) != 0) {
            return emptyList()
        }

        val list = json.optJSONArray("list") ?: return emptyList()
        val items = ArrayList<TeraBoxItem>(list.length())
        for (i in 0 until list.length()) {
            val obj = list.getJSONObject(i)
            val name = obj.optString("server_filename", "file")
            val fallbackPath = if (dirPath == "/") "/$name" else "$dirPath/$name"
            items.add(
                TeraBoxItem(
                    fsId = obj.optLong("fs_id", 0L),
                    name = name,
                    path = obj.optString("path", fallbackPath),
                    isDir = obj.optInt("isdir", 0) == 1,
                    size = obj.optLong("size", 0L),
                    modifiedMs = obj.optLong("server_mtime", 0L) * 1000L,
                    dlink = obj.optString("dlink", "")
                )
            )
        }
        return items
    }

    fun resolveDownloadUrl(item: TeraBoxItem): String? {
        if (item.dlink.isNotBlank()) return item.dlink
        val target = URLEncoder.encode(JSONArray().put(item.path).toString(), "UTF-8")
        val endpoint = "https://$activeHost/api/filemetas?${commonQuery()}&dlink=1&target=$target"
        val body = httpGetString(endpoint)
        val json = parseJsonSafe(body)
        val info = json?.optJSONArray("info")
        if (info != null && info.length() > 0) {
            val link = info.getJSONObject(0).optString("dlink", "")
            if (link.isNotBlank()) return link
        }
        val parent = item.path.substringBeforeLast('/', "").ifBlank { "/" }
        val fresh = listDirectory(parent).firstOrNull { it.path == item.path }
        return fresh?.dlink?.takeIf { it.isNotBlank() }
    }

    fun downloadToFile(urlString: String, destFile: File): File {
        var currentUrl = urlString
        var redirects = 0
        while (redirects < 8) {
            val parsed = URL(currentUrl)
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 30000
                readTimeout = 120000
                setRequestProperty("Cookie", cookies)
                setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
                setRequestProperty("Referer", "https://$activeHost/main")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) break
                currentUrl = URL(parsed, location).toString()
                redirects++
                continue
            }
            val contentType = conn.contentType.orEmpty().lowercase()
            if (code !in 200..299 || contentType.contains("text/html") || contentType.contains("application/json")) {
                val errBody = try {
                    (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.use { it.readText().take(80) }.orEmpty()
                } finally {
                    conn.disconnect()
                }
                throw IllegalStateException("HTTP $code ($contentType): $errBody")
            }
            val tempFile = File(destFile.parentFile, "${destFile.name}.part")
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
            } finally {
                conn.disconnect()
            }
            if (tempFile.length() == 0L) {
                tempFile.delete()
                throw IllegalStateException("Downloaded 0 bytes")
            }
            if (destFile.exists()) destFile.delete()
            tempFile.renameTo(destFile)
            return destFile
        }
        throw IllegalStateException("Too many redirects while downloading")
    }

    fun createFolder(folderPath: String): ApiResult {
        val endpoint = "https://$activeHost/api/create?a=commit&${commonQuery()}"
        val form = "path=${URLEncoder.encode(folderPath, "UTF-8")}&isdir=1&size=0&rtype=0&block_list=%5B%5D"
        val body = httpPostForm(endpoint, form)
        val json = parseJsonSafe(body)
            ?: return ApiResult(false, "Non-JSON response from $activeHost")
        val errno = json.optInt("errno", -1)
        return if (errno == 0 || errno == -8) {
            ApiResult(true)
        } else {
            ApiResult(false, "TeraBox createFolder errno=$errno (${json.optString("errmsg", "")})")
        }
    }

    fun deletePath(path: String): ApiResult {
        val fileList = JSONArray().put(path).toString()
        return fileManagerOperation("delete", fileList)
    }

    fun renamePath(oldPath: String, newName: String): ApiResult {
        val entry = JSONObject()
            .put("path", oldPath)
            .put("newname", newName)
        val fileList = JSONArray().put(entry).toString()
        return fileManagerOperation("rename", fileList)
    }

    fun movePath(sourcePath: String, destDir: String, newName: String): ApiResult {
        val entry = JSONObject()
            .put("path", sourcePath)
            .put("dest", destDir)
            .put("newname", newName)
        val fileList = JSONArray().put(entry).toString()
        return fileManagerOperation("move", fileList)
    }

    fun copyPath(sourcePath: String, destDir: String, newName: String): ApiResult {
        val entry = JSONObject()
            .put("path", sourcePath)
            .put("dest", destDir)
            .put("newname", newName)
        val fileList = JSONArray().put(entry).toString()
        return fileManagerOperation("copy", fileList)
    }

    private fun fileManagerOperation(opera: String, fileListJson: String): ApiResult {
        val endpoint = "https://$activeHost/api/filemanager?opera=$opera&async=2&onnest=fail&${commonQuery()}"
        val form = "filelist=${URLEncoder.encode(fileListJson, "UTF-8")}"
        val body = httpPostForm(endpoint, form)
        val json = parseJsonSafe(body)
            ?: return ApiResult(false, "Non-JSON response for $opera")
        val errno = json.optInt("errno", -1)
        return if (errno == 0) {
            ApiResult(true)
        } else {
            ApiResult(false, "TeraBox $opera errno=$errno")
        }
    }

    fun uploadFile(remotePath: String, localFile: File): ApiResult {
        val fileSize = localFile.length()
        val chunkMd5s = computeChunkMd5s(localFile)
        val blockListJson = JSONArray(chunkMd5s).toString()

        val precreateUrl = "https://$activeHost/api/precreate?${commonQuery()}"
        val precreateForm = "path=${URLEncoder.encode(remotePath, "UTF-8")}" +
            "&autoinit=1&size=$fileSize&block_list=${URLEncoder.encode(blockListJson, "UTF-8")}&rtype=1"
        val precreateBody = httpPostForm(precreateUrl, precreateForm)
        val precreateResp = parseJsonSafe(precreateBody)
            ?: return ApiResult(false, "Precreate non-JSON response from $activeHost")

        val preErrno = precreateResp.optInt("errno", -1)
        if (preErrno != 0) {
            return ApiResult(false, "Precreate failed errno=$preErrno")
        }

        if (precreateResp.optInt("return_type", 1) == 2) {
            return ApiResult(true)
        }

        val uploadId = precreateResp.optString("uploadid", "")
        if (uploadId.isBlank()) {
            return ApiResult(false, "Missing uploadid from precreate")
        }

        val uploadedMd5s = ArrayList<String>(chunkMd5s.size)
        if (fileSize == 0L) {
            val md5 = uploadChunk(remotePath, uploadId, 0, ByteArray(0))
                ?: return ApiResult(false, "Chunk 0 upload failed")
            uploadedMd5s.add(md5)
        } else {
            FileInputStream(localFile).use { fis ->
                val buffer = ByteArray(CHUNK_SIZE)
                var partSeq = 0
                while (true) {
                    val read = readFully(fis, buffer)
                    if (read <= 0) break
                    val chunkBytes = if (read == buffer.size) buffer else buffer.copyOf(read)
                    val md5 = uploadChunk(remotePath, uploadId, partSeq, chunkBytes)
                        ?: return ApiResult(false, "Chunk $partSeq upload failed")
                    uploadedMd5s.add(md5)
                    partSeq++
                }
            }
        }

        val finalBlockList = JSONArray(uploadedMd5s).toString()
        val createUrl = "https://$activeHost/api/create?isdir=0&rtype=1&${commonQuery()}"
        val createForm = "path=${URLEncoder.encode(remotePath, "UTF-8")}" +
            "&size=$fileSize&uploadid=${URLEncoder.encode(uploadId, "UTF-8")}" +
            "&block_list=${URLEncoder.encode(finalBlockList, "UTF-8")}"
        val createBody = httpPostForm(createUrl, createForm)
        val createResp = parseJsonSafe(createBody)
            ?: return ApiResult(false, "Commit non-JSON response")
        val createErrno = createResp.optInt("errno", -1)
        return if (createErrno == 0) {
            ApiResult(true)
        } else {
            ApiResult(false, "Commit failed errno=$createErrno")
        }
    }

    private fun locateUploadHosts(remotePath: String, uploadId: String): List<String> {
        val hosts = ArrayList<String>()
        try {
            val encodedPath = URLEncoder.encode(remotePath, "UTF-8")
            val encodedUploadId = URLEncoder.encode(uploadId, "UTF-8")
            val url =
                "https://$activeHost/rest/2.0/pcs/file?method=locateupload&app_id=250528" +
                    "&uploadid=$encodedUploadId&path=$encodedPath&upload_version=2.0"
            val json = parseJsonSafe(httpGetString(url))
            val servers = json?.optJSONArray("servers")
            if (servers != null) {
                for (i in 0 until servers.length()) {
                    val obj = servers.optJSONObject(i)
                    val raw = obj?.optString("server", "") ?: servers.optString(i, "")
                    val clean = raw.removePrefix("https://").removePrefix("http://").substringBefore("/")
                    if (clean.isNotBlank()) hosts.add(clean)
                }
            }
            val single = json?.optString("host", "").orEmpty()
                .removePrefix("https://").removePrefix("http://").substringBefore("/")
            if (single.isNotBlank()) hosts.add(single)
        } catch (_: Exception) {
        }
        val baseDomain = activeHost.removePrefix("www.")
        hosts.add("c-jp.$baseDomain")
        hosts.add("c-jp.1024tera.com")
        hosts.add("c-jp.1024terabox.com")
        hosts.add("c-jp.teraboxapp.com")
        hosts.add("c-jp.terabox.app")
        hosts.add("c-jp.terabox.com")
        hosts.add(activeHost)
        return hosts.distinct()
    }

    private fun uploadChunk(
        remotePath: String,
        uploadId: String,
        partSeq: Int,
        chunkBytes: ByteArray
    ): String? {
        val uploadHosts = locateUploadHosts(remotePath, uploadId)
        val encodedPath = URLEncoder.encode(remotePath, "UTF-8")
        val encodedUploadId = URLEncoder.encode(uploadId, "UTF-8")
        val boundary = "----CloudPlayXBoundary${System.currentTimeMillis()}"

        val bodyStream = ByteArrayOutputStream()
        DataOutputStream(bodyStream).use { out ->
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"blob\"\r\n")
            out.writeBytes("Content-Type: application/octet-stream\r\n\r\n")
            out.write(chunkBytes)
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }
        val multipartBody = bodyStream.toByteArray()
        var lastErr = "no host responded"

        for (uploadHost in uploadHosts) {
            val urlString =
                "https://$uploadHost/rest/2.0/pcs/superfile2?method=upload&app_id=250528&channel=dubox" +
                    "&clienttype=0&web=1&type=tmpfile&path=$encodedPath&uploadid=$encodedUploadId&partseq=$partSeq"
            try {
                val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    instanceFollowRedirects = false
                    setFixedLengthStreamingMode(multipartBody.size)
                    connectTimeout = 20000
                    readTimeout = 60000
                    setRequestProperty("Cookie", cookies)
                    setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
                    setRequestProperty("Referer", "https://$activeHost/main")
                    setRequestProperty("Origin", "https://$activeHost")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                }
                conn.outputStream.use { out ->
                    out.write(multipartBody)
                    out.flush()
                }
                val code = conn.responseCode
                val respText = try {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    stream?.bufferedReader()?.use { it.readText() } ?: ""
                } finally {
                    conn.disconnect()
                }
                val json = parseJsonSafe(respText)
                val md5 = json?.optString("md5", "").orEmpty()
                if (md5.isNotBlank()) return md5
                lastErr = "$uploadHost HTTP $code: ${respText.take(80)}"
            } catch (e: Exception) {
                lastErr = "$uploadHost: ${e.javaClass.simpleName} ${e.message}"
            }
        }
        throw IllegalStateException("Chunk $partSeq ($lastErr)")
    }

    private fun computeChunkMd5s(file: File): List<String> {
        if (file.length() == 0L) {
            return listOf(md5Hex(ByteArray(0)))
        }
        val md5s = ArrayList<String>()
        FileInputStream(file).use { fis ->
            val buffer = ByteArray(CHUNK_SIZE)
            while (true) {
                val read = readFully(fis, buffer)
                if (read <= 0) break
                val bytes = if (read == buffer.size) buffer else buffer.copyOf(read)
                md5s.add(md5Hex(bytes))
            }
        }
        return md5s
    }

    private fun readFully(fis: FileInputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = fis.read(buffer, total, buffer.size - total)
            if (count == -1) break
            total += count
        }
        return total
    }

    private fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun parseJsonSafe(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGetString(urlString: String): String {
        var currentUrl = urlString
        var redirects = 0
        while (redirects < 6) {
            val parsed = URL(currentUrl)
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = 20000
                setRequestProperty("Cookie", cookies)
                setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
                setRequestProperty("Referer", "https://$activeHost/main")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return "{}"
                val next = URL(parsed, loc)
                if (next.host.contains("tera", ignoreCase = true)) {
                    activeHost = next.host
                }
                currentUrl = next.toString()
                redirects++
                continue
            }
            return try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader()?.use { it.readText() } ?: "{}"
            } finally {
                conn.disconnect()
            }
        }
        return "{}"
    }

    private fun httpPostForm(urlString: String, formBody: String): String {
        var currentUrl = urlString
        var redirects = 0
        val payload = formBody.toByteArray(Charsets.UTF_8)
        while (redirects < 6) {
            val parsed = URL(currentUrl)
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("Cookie", cookies)
                setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
                setRequestProperty("Referer", "https://$activeHost/main")
                setRequestProperty("Origin", "https://$activeHost")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            }
            conn.outputStream.use { out ->
                out.write(payload)
                out.flush()
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return "{}"
                val next = URL(parsed, loc)
                if (next.host.contains("tera", ignoreCase = true)) {
                    activeHost = next.host
                }
                currentUrl = next.toString()
                redirects++
                continue
            }
            return try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader()?.use { it.readText() } ?: "{}"
            } finally {
                conn.disconnect()
            }
        }
        return "{}"
    }
}
