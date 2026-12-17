package com.example.sync

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class DriveUploadResult(
    val fileId: String,
    val directImageUrl: String,
    val shareViewUrl: String,
    val publicPermissionGranted: Boolean
)

sealed interface DriveAuthOutcome {
    data class Authorized(val accessToken: String) : DriveAuthOutcome
    data class NeedsResolution(val intentSender: android.content.IntentSender) : DriveAuthOutcome
    data class Failed(val message: String) : DriveAuthOutcome
}

object GoogleDriveMediaManager {
    const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    const val FOLDER_NAME = "CerdasFisika Media"

    private val driveHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    fun findActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    /**
     * Extracts Google Drive file ID from common Drive share/view/direct links.
     */
    fun extractGoogleDriveFileId(rawUrl: String): String? {
        val url = rawUrl.trim()
        if (url.isEmpty()) return null
        val fileDPattern = Regex("""https?://drive\.google\.com/file/d/([A-Za-z0-9_-]+)""")
        fileDPattern.find(url)?.groupValues?.getOrNull(1)?.let { return it }

        val lh3Pattern = Regex("""https?://lh3\.googleusercontent\.com/d/([A-Za-z0-9_-]+)""")
        lh3Pattern.find(url)?.groupValues?.getOrNull(1)?.let { return it }

        if (url.contains("drive.google.com", ignoreCase = true)) {
            val idParamPattern = Regex("""[?&]id=([A-Za-z0-9_-]+)""")
            idParamPattern.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    /**
     * Normalizes Google Drive sharing links into direct embeddable image URLs.
     */
    fun normalizeShareableMediaUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val driveId = extractGoogleDriveFileId(trimmed)
        if (driveId != null) {
            return "https://drive.google.com/uc?export=view&id=$driveId"
        }
        return trimmed
    }

    /**
     * Ordered candidate URLs for Coil when rendering remote/local images.
     * Google Drive links include direct + lh3 + thumbnail fallbacks.
     */
    fun buildImageCandidateUrls(rawUrl: String): List<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return emptyList()
        val driveId = extractGoogleDriveFileId(trimmed) ?: return listOf(trimmed)
        return listOf(
            "https://drive.google.com/uc?export=view&id=$driveId",
            "https://lh3.googleusercontent.com/d/$driveId",
            "https://drive.google.com/thumbnail?id=$driveId&sz=w1600"
        ).distinct()
    }

    /**
     * Normalizes video links (Google Drive view links become embed/preview links).
     */
    fun normalizeVideoShareUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val driveId = extractGoogleDriveFileId(trimmed)
        if (driveId != null && !trimmed.contains("/preview", ignoreCase = true)) {
            return "https://drive.google.com/file/d/$driveId/preview"
        }
        return trimmed
    }

    /**
     * Extracts sanitized file name when URI points into app's local `media_uploads/` folder.
     */
    fun extractLocalMediaFileName(uri: String): String? {
        val trimmed = uri.trim()
        if (!trimmed.startsWith("file://", ignoreCase = true)) return null
        val marker = "/media_uploads/"
        val idx = trimmed.indexOf(marker)
        if (idx < 0) return null
        val candidate = trimmed.substring(idx + marker.length)
            .substringBefore("?")
            .substringBefore("#")
        if (candidate.isBlank() || candidate.contains("..") || candidate.contains('/') || candidate.contains('\\')) {
            return null
        }
        return candidate
    }

    suspend fun requestDriveAuthorization(activity: Activity): DriveAuthOutcome =
        suspendCancellableCoroutine { cont ->
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(SCOPE_DRIVE_FILE)))
                .build()
            Identity.getAuthorizationClient(activity)
                .authorize(request)
                .addOnSuccessListener { result ->
                    if (!cont.isActive) return@addOnSuccessListener
                    val token = result.accessToken
                    if (!result.hasResolution() && !token.isNullOrBlank()) {
                        cont.resume(DriveAuthOutcome.Authorized(token))
                    } else if (result.hasResolution() && result.pendingIntent != null) {
                        cont.resume(DriveAuthOutcome.NeedsResolution(result.pendingIntent!!.intentSender))
                    } else {
                        cont.resume(DriveAuthOutcome.Failed("Token Google Drive tidak tersedia. Silakan masuk dengan akun Google."))
                    }
                }
                .addOnFailureListener { e ->
                    if (!cont.isActive) return@addOnFailureListener
                    cont.resume(
                        DriveAuthOutcome.Failed(
                            e.localizedMessage ?: "Gagal meminta izin akses Google Drive."
                        )
                    )
                }
        }

    fun extractTokenFromConsentResult(activity: Activity, data: Intent?): Result<String> {
        return try {
            val authResult: AuthorizationResult = Identity.getAuthorizationClient(activity)
                .getAuthorizationResultFromIntent(data)
            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                Result.failure(IllegalStateException("Izin Google Drive dibatalkan atau token kosong."))
            } else {
                Result.success(token)
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Gagal memproses izin Google Drive.", e))
        }
    }

    suspend fun uploadLocalOrContentMediaToDrive(
        context: Context,
        mediaUriString: String,
        accessToken: String,
        isVideo: Boolean = false
    ): Result<DriveUploadResult> = withContext(Dispatchers.IO) {
        try {
            val parsedUri = Uri.parse(mediaUriString.trim())
            val mimeType = resolveMimeType(context, parsedUri, isVideo)
            val extension = extensionFromMimeType(mimeType, isVideo)
            val fileName = "CerdasFisika_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$extension"

            val mediaBody: RequestBody = when (parsedUri.scheme?.lowercase()) {
                "file" -> {
                    val filePath = parsedUri.path
                        ?: return@withContext Result.failure(IllegalArgumentException("Path file lokal tidak valid."))
                    val file = File(filePath)
                    if (!file.exists()) {
                        return@withContext Result.failure(IllegalStateException("File media tidak ditemukan di perangkat."))
                    }
                    file.asRequestBody(mimeType.toMediaType())
                }
                "content" -> {
                    object : RequestBody() {
                        override fun contentType() = mimeType.toMediaType()
                        override fun writeTo(sink: BufferedSink) {
                            context.contentResolver.openInputStream(parsedUri)?.use { input ->
                                sink.writeAll(input.source())
                            } ?: throw IllegalStateException("Gagal membaca file media terpilih.")
                        }
                    }
                }
                else -> {
                    return@withContext Result.failure(IllegalArgumentException("URI media harus berupa file lokal atau galeri perangkat."))
                }
            }

            val folderId = findOrCreateAppFolder(accessToken)
            val metadataJson = JSONObject().apply {
                put("name", fileName)
                put("mimeType", mimeType)
                if (!folderId.isNullOrBlank()) {
                    put("parents", JSONArray().put(folderId))
                }
            }.toString()

            val multipartBody = MultipartBody.Builder()
                .setType("multipart/related".toMediaType())
                .addPart(metadataJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .addPart(mediaBody)
                .build()

            val uploadReq = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,webViewLink,webContentLink")
                .header("Authorization", "Bearer $accessToken")
                .post(multipartBody)
                .build()

            val fileId = driveHttpClient.newCall(uploadReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = runCatching {
                        JSONObject(body).optJSONObject("error")?.optString("message")
                    }.getOrNull()
                    return@withContext Result.failure(
                        IllegalStateException(
                            if (!errMsg.isNullOrBlank()) "Upload Drive gagal (${resp.code}): $errMsg"
                            else "Upload Drive gagal (HTTP ${resp.code})."
                        )
                    )
                }
                JSONObject(body).optString("id").takeIf { it.isNotBlank() }
                    ?: return@withContext Result.failure(IllegalStateException("Google Drive tidak mengembalikan ID file."))
            }

            val permissionOk = grantAnyoneReadPermission(fileId, accessToken)
            val directImageUrl = "https://drive.google.com/uc?export=view&id=$fileId"
            val shareViewUrl = "https://drive.google.com/file/d/$fileId/view?usp=sharing"

            Result.success(
                DriveUploadResult(
                    fileId = fileId,
                    directImageUrl = if (isVideo) shareViewUrl else directImageUrl,
                    shareViewUrl = shareViewUrl,
                    publicPermissionGranted = permissionOk
                )
            )
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Gagal mengunggah media ke Google Drive.", e))
        }
    }

    private fun findOrCreateAppFolder(accessToken: String): String? {
        return runCatching {
            val query = Uri.encode("mimeType='application/vnd.google-apps.folder' and name='$FOLDER_NAME' and trashed=false")
            val searchReq = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?q=$query&fields=files(id)&spaces=drive")
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            driveHttpClient.newCall(searchReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val files = JSONObject(resp.body?.string().orEmpty()).optJSONArray("files")
                    if (files != null && files.length() > 0) {
                        val existingId = files.optJSONObject(0)?.optString("id").orEmpty()
                        if (existingId.isNotBlank()) return existingId
                    }
                }
            }

            val createJson = JSONObject().apply {
                put("name", FOLDER_NAME)
                put("mimeType", "application/vnd.google-apps.folder")
            }.toString()
            val createReq = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?fields=id")
                .header("Authorization", "Bearer $accessToken")
                .post(createJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            driveHttpClient.newCall(createReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    JSONObject(resp.body?.string().orEmpty()).optString("id").takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun grantAnyoneReadPermission(fileId: String, accessToken: String): Boolean {
        return runCatching {
            val permJson = JSONObject().apply {
                put("role", "reader")
                put("type", "anyone")
            }.toString()
            val req = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files/$fileId/permissions")
                .header("Authorization", "Bearer $accessToken")
                .post(permJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            driveHttpClient.newCall(req).execute().use { resp -> resp.isSuccessful }
        }.getOrDefault(false)
    }

    private fun resolveMimeType(context: Context, uri: Uri, isVideo: Boolean): String {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            context.contentResolver.getType(uri)?.let { return it }
        }
        val ext = MimeTypeMap.getFileExtensionFromUrl(uri.toString())?.lowercase().orEmpty()
        if (ext.isNotBlank()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return if (isVideo) "video/mp4" else "image/jpeg"
    }

    private fun extensionFromMimeType(mimeType: String, isVideo: Boolean): String {
        val guessed = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType.toMediaTypeOrNull()?.toString() ?: mimeType)
        if (!guessed.isNullOrBlank()) return guessed
        return when {
            mimeType.contains("png", ignoreCase = true) -> "png"
            mimeType.contains("webp", ignoreCase = true) -> "webp"
            isVideo -> "mp4"
            else -> "jpg"
        }
    }
}
