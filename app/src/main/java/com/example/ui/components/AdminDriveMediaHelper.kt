package com.example.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.sync.DriveAuthOutcome
import com.example.sync.GoogleDriveMediaManager
import com.example.sync.LocalSyncClient
import kotlinx.coroutines.launch

@Composable
fun CloudMediaUploadSection(
    mediaUri: String,
    onMediaUriChange: (String) -> Unit,
    isVideo: Boolean,
    fieldLabel: String,
    pickButtonLabel: String,
    onNotify: (String) -> Unit,
    testTagPrefix: String = "cloud_media",
    showImagePreview: Boolean = !isVideo
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isUploading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var pendingLocalUri by remember { mutableStateOf<String?>(null) }

    fun executeDriveUpload(sourceUri: String, accessToken: String) {
        scope.launch {
            isUploading = true
            statusText = "Mengunggah ${if (isVideo) "video" else "gambar"} ke Google Drive & membuka izin akses..."
            val result = GoogleDriveMediaManager.uploadLocalOrContentMediaToDrive(
                context = context,
                mediaUriString = sourceUri,
                accessToken = accessToken,
                isVideo = isVideo
            )
            isUploading = false
            result.onSuccess { uploaded ->
                onMediaUriChange(uploaded.directImageUrl)
                statusText = if (uploaded.publicPermissionGranted) {
                    "Tersimpan di Google Drive & bisa diakses dari HP lain."
                } else {
                    "Terunggah ke Google Drive (periksa izin berbagi Drive jika perlu)."
                }
                onNotify(statusText!!)
            }.onFailure { err ->
                statusText = err.localizedMessage ?: "Upload Google Drive gagal. File lokal tetap siap via Server Lokal Offline."
                onNotify(statusText!!)
            }
        }
    }

    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { activityResult ->
        val activity = GoogleDriveMediaManager.findActivity(context) ?: return@rememberLauncherForActivityResult
        val targetUri = pendingLocalUri
        pendingLocalUri = null
        val tokenRes = GoogleDriveMediaManager.extractTokenFromConsentResult(activity, activityResult.data)
        tokenRes.onSuccess { token ->
            if (!targetUri.isNullOrBlank()) {
                executeDriveUpload(targetUri, token)
            }
        }.onFailure { err ->
            isUploading = false
            val msg = err.localizedMessage ?: "Izin Google Drive dibatalkan. Media tersimpan secara lokal."
            statusText = msg
            onNotify(msg)
        }
    }

    fun startDriveUploadFlow(sourceUri: String) {
        val activity = GoogleDriveMediaManager.findActivity(context)
        if (activity == null) {
            onNotify("Activity tidak tersedia untuk otorisasi Google Drive.")
            return
        }
        if (!LocalSyncClient.isNetworkOnline(context)) {
            val msg = "Offline: gambar disimpan lokal & akan ikut terkirim lewat Sinkron Server Lokal."
            statusText = msg
            onNotify(msg)
            return
        }
        scope.launch {
            isUploading = true
            statusText = "Memeriksa izin Google Drive..."
            when (val outcome = GoogleDriveMediaManager.requestDriveAuthorization(activity)) {
                is DriveAuthOutcome.Authorized -> {
                    executeDriveUpload(sourceUri, outcome.accessToken)
                }
                is DriveAuthOutcome.NeedsResolution -> {
                    pendingLocalUri = sourceUri
                    isUploading = false
                    statusText = "Pilih akun Google & setujui akses Google Drive..."
                    consentLauncher.launch(IntentSenderRequest.Builder(outcome.intentSender).build())
                }
                is DriveAuthOutcome.Failed -> {
                    isUploading = false
                    statusText = "${outcome.message} File tetap tersimpan lokal untuk Sinkron Offline."
                    onNotify(outcome.message)
                }
            }
        }
    }

    val pickMediaLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val savedLocal = copyPickedMediaToInternalStorage(
                context = context,
                sourceUri = uri,
                extension = if (isVideo) "mp4" else "jpg"
            )
            if (savedLocal != null) {
                onMediaUriChange(savedLocal)
                if (LocalSyncClient.isNetworkOnline(context)) {
                    startDriveUploadFlow(savedLocal)
                } else {
                    statusText = "Tersimpan lokal (siap disinkron lewat Server Lokal Offline)."
                    onNotify("Media tersimpan lokal. Aktifkan internet untuk upload ke Google Drive.")
                }
            } else {
                onNotify("Gagal menyalin file dari galeri.")
            }
        }
    }

    val isDriveLink = remember(mediaUri) {
        GoogleDriveMediaManager.extractGoogleDriveFileId(mediaUri) != null
    }
    val isLocalFile = remember(mediaUri) {
        mediaUri.trim().startsWith("file://", ignoreCase = true)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = mediaUri,
            onValueChange = { raw ->
                val trimmed = raw.trim()
                val normalized = if (!isVideo && GoogleDriveMediaManager.extractGoogleDriveFileId(trimmed) != null) {
                    GoogleDriveMediaManager.normalizeShareableMediaUrl(trimmed)
                } else {
                    raw
                }
                onMediaUriChange(normalized)
            },
            label = { Text(fieldLabel) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("${testTagPrefix}_input")
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val mediaType = if (isVideo) {
                        ActivityResultContracts.PickVisualMedia.VideoOnly
                    } else {
                        ActivityResultContracts.PickVisualMedia.ImageOnly
                    }
                    pickMediaLauncher.launch(PickVisualMediaRequest(mediaType))
                },
                enabled = !isUploading,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("${testTagPrefix}_pick_button")
            ) {
                Icon(
                    imageVector = if (isVideo) Icons.Rounded.VideoLibrary else Icons.Rounded.Image,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(pickButtonLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }

            if (isLocalFile) {
                OutlinedButton(
                    onClick = { startDriveUploadFlow(mediaUri) },
                    enabled = !isUploading,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${testTagPrefix}_drive_upload_button")
                ) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Upload Drive", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (isUploading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        val effectiveNote = statusText ?: when {
            isDriveLink -> "Tautan Google Drive aktif — bisa diakses di semua HP siswa."
            isLocalFile -> "File tersimpan di perangkat ini — ikut terkirim via Sinkron Server Lokal Offline, atau ketuk 'Upload Drive' untuk akses Cloud online."
            else -> null
        }

        if (!effectiveNote.isNullOrBlank()) {
            Surface(
                color = if (isDriveLink) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (isDriveLink) Icons.Rounded.CloudDone else Icons.Rounded.CloudUpload,
                        contentDescription = null,
                        tint = if (isDriveLink) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = effectiveNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isDriveLink) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (showImagePreview && mediaUri.isNotBlank()) {
            ZoomableMediaImage(
                imageUri = mediaUri,
                contentDescription = "Pratinjau gambar",
                title = "Pratinjau Gambar",
                showZoomHint = true,
                tagName = "${testTagPrefix}_preview"
            )
        }
    }
}
