package com.example.sync

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import com.example.data.ClassLevel
import com.example.data.ClassUlanganPolicy
import com.example.data.ClientSyncSettings
import com.example.data.CurriculumCatalog
import com.example.data.DifficultyLevel
import com.example.data.ExamSecurityPolicy
import com.example.data.OfflineAssessmentEntity
import com.example.data.OfflineNoteEntity
import com.example.data.OfflineStudentSessionEntity
import com.example.data.OfflineUserProgressEntity
import com.example.data.ParsedMaterialInput
import com.example.data.ParsedQuestionInput
import com.example.data.ParsedStudentInput
import com.example.data.PhysicsMaterialDoc
import com.example.data.PhysicsQuestionDoc
import com.example.data.QuestionBank
import com.example.data.QuestionType
import com.example.data.QuizExamConfig
import com.example.data.StudentAccessMode
import com.example.data.StudentRecord
import com.example.data.StudentSession
import com.example.data.SyncBundle
import com.example.data.SyncDao
import com.example.data.SyncMetadataState
import com.example.data.SyncPreferencesRepository
import com.example.data.SyncRecordStatus
import com.example.data.SyncSourceType
import com.example.data.SyncedConfigEntity
import com.example.data.SyncedMaterialEntity
import com.example.data.SyncedQuestionEntity
import com.example.data.SyncedStudentEntity
import com.example.data.decodeStringMap
import com.example.data.encodeLongList
import com.example.data.encodeStringList
import com.example.data.encodeStringMap
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.UUID

const val OFFLINE_LOCAL_USER_ID = "offline_local_student"

data class CloudSyncSummary(
    val pushedCount: Int,
    val materialCount: Int,
    val questionCount: Int,
    val studentCount: Int,
    val revision: Long
)

data class AutoSyncOutcome(
    val source: SyncSourceType,
    val revision: Long,
    val materialCount: Int,
    val questionCount: Int,
    val studentCount: Int,
    val serverLabel: String,
    val message: String
)

class SyncCoordinator(
    private val context: Context,
    private val db: FirebaseFirestore,
    val syncDao: SyncDao,
    val syncPrefs: SyncPreferencesRepository,
    private val auth: FirebaseAuth
) {
    val syncedConfig: Flow<QuizExamConfig> = syncDao.observeConfig().map {
        it?.toQuizExamConfig() ?: QuizExamConfig()
    }

    val syncedMaterials: Flow<List<PhysicsMaterialDoc>> = syncDao.observeActiveMaterials().map { list ->
        list.map { it.toPhysicsMaterialDoc() }
    }

    val syncedQuestions: Flow<List<PhysicsQuestionDoc>> = syncDao.observeActiveQuestions().map { list ->
        list.map { it.toPhysicsQuestionDoc() }
    }

    val syncedStudents: Flow<List<StudentRecord>> = syncDao.observeActiveStudents().map { list ->
        list.map { it.toStudentRecord() }
    }

    val pendingAdminUploadCount: Flow<Int> = syncDao.observePendingAdminUploadCount()
    val syncMetadata: Flow<SyncMetadataState> = syncPrefs.syncMetadata

    fun isOnline(): Boolean = LocalSyncClient.isNetworkOnline(context)

    fun hasFirebaseUser(): Boolean = auth.currentUser != null

    fun nisHashOf(rawNis: String): String {
        val input = "nis:${rawNis.trim().uppercase()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Mirrors live server-acknowledged Firestore snapshots into Room.
     * Ignores cached offline Firestore snapshots so a fresh Local Server offline sync is never clobbered.
     */
    fun observeLiveCloudConfig(): Flow<Unit> = db.collection("app_config").document("quiz_exam")
        .snapshots(MetadataChanges.INCLUDE)
        .map { snap ->
            if (!snap.metadata.isFromCache && snap.exists()) {
                val cfg = snap.toObject(QuizExamConfig::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    ?: QuizExamConfig()
                val current = syncDao.getConfigOnce()
                if (current == null || current.syncStatus == SyncRecordStatus.SYNCED) {
                    syncDao.upsertConfig(
                        SyncedConfigEntity(
                            id = "quiz_exam",
                            ulanganQuestionCount = cfg.ulanganQuestionCount,
                            quizCardCount = cfg.quizCardCount,
                            examDurationMinutes = cfg.examDurationMinutes,
                            passingScore = cfg.passingScore,
                            shuffleQuestions = cfg.shuffleQuestions,
                            shuffleOptions = cfg.shuffleOptions,
                            chapterOverridesJson = encodeStringMap(cfg.chapterTitleOverrides),
                            updatedBy = cfg.updatedBy,
                            revision = (current?.revision ?: 0L).coerceAtLeast(1L),
                            updatedAtMillis = System.currentTimeMillis(),
                            syncStatus = SyncRecordStatus.SYNCED
                        )
                    )
                }
            }
        }
        .catch { e ->
            if (e is CancellationException) throw e
            Log.w("SyncCoordinator", "Cloud config mirror skipped: ${e.message}")
        }

    fun observeLiveCloudMaterials(): Flow<Unit> = db.collection("materials")
        .orderBy("createdAt", Query.Direction.DESCENDING)
        .snapshots(MetadataChanges.INCLUDE)
        .map { snap ->
            if (!snap.metadata.isFromCache) {
                val docs = snap.toObjects(PhysicsMaterialDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                val pendingIds = syncDao.getPendingMaterials().map { it.id }.toSet()
                syncDao.clearSyncedMaterials()
                syncDao.upsertMaterials(
                    docs.filter { it.id !in pendingIds }.map { doc ->
                        SyncedMaterialEntity(
                            id = doc.id,
                            classLevel = doc.classLevel,
                            chapterTitle = doc.chapterTitle,
                            subChapterTitle = doc.subChapterTitle,
                            summary = doc.summary,
                            contentBody = doc.contentBody,
                            formula = doc.formula,
                            imageUri = doc.imageUri,
                            videoUri = doc.videoUri,
                            simulationUrl = doc.simulationUrl,
                            estimatedMinutes = doc.estimatedMinutes,
                            createdBy = doc.createdBy,
                            createdAtMillis = doc.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            syncStatus = SyncRecordStatus.SYNCED
                        )
                    }
                )
            }
        }
        .catch { e ->
            if (e is CancellationException) throw e
            Log.w("SyncCoordinator", "Cloud materials mirror skipped: ${e.message}")
        }

    fun observeLiveCloudQuestions(): Flow<Unit> = db.collection("questions")
        .orderBy("createdAt", Query.Direction.DESCENDING)
        .snapshots(MetadataChanges.INCLUDE)
        .map { snap ->
            if (!snap.metadata.isFromCache) {
                val docs = snap.toObjects(PhysicsQuestionDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                val pendingIds = syncDao.getPendingQuestions().map { it.id }.toSet()
                syncDao.clearSyncedQuestions()
                syncDao.upsertQuestions(
                    docs.filter { it.id !in pendingIds }.map { doc ->
                        SyncedQuestionEntity(
                            id = doc.id,
                            classLevel = doc.classLevel,
                            chapterId = doc.chapterId,
                            subChapterId = doc.subChapterId,
                            questionType = doc.questionType,
                            difficultyLevel = doc.difficultyLevel,
                            points = doc.points,
                            prompt = doc.prompt,
                            imageUri = doc.imageUri,
                            optionsJson = encodeStringList(doc.options),
                            correctIndicesJson = encodeLongList(doc.correctIndices),
                            hint = doc.hint,
                            explanation = doc.explanation,
                            createdBy = doc.createdBy,
                            createdAtMillis = doc.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            syncStatus = SyncRecordStatus.SYNCED
                        )
                    }
                )
            }
        }
        .catch { e ->
            if (e is CancellationException) throw e
            Log.w("SyncCoordinator", "Cloud questions mirror skipped: ${e.message}")
        }

    fun observeLiveCloudStudents(): Flow<Unit> = db.collection("students")
        .orderBy("createdAt", Query.Direction.DESCENDING)
        .snapshots(MetadataChanges.INCLUDE)
        .map { snap ->
            if (!snap.metadata.isFromCache) {
                val docs = snap.toObjects(StudentRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                val pendingHashes = syncDao.getPendingStudents().map { it.nisHash }.toSet()
                syncDao.clearSyncedStudents()
                syncDao.upsertStudents(
                    docs.mapNotNull { doc ->
                        val nis = doc.nis.trim()
                        if (nis.isBlank()) return@mapNotNull null
                        val hash = nisHashOf(nis)
                        if (hash in pendingHashes) return@mapNotNull null
                        SyncedStudentEntity(
                            nisHash = hash,
                            docId = doc.id.ifBlank { hash },
                            nis = nis,
                            fullName = doc.fullName,
                            gender = doc.gender,
                            classLevel = doc.classLevel,
                            classRoom = doc.classRoom,
                            email = doc.email,
                            createdBy = doc.createdBy,
                            createdAtMillis = doc.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            syncStatus = SyncRecordStatus.SYNCED
                        )
                    }
                )
            }
        }
        .catch { e ->
            if (e is CancellationException) throw e
            Log.w("SyncCoordinator", "Cloud students mirror skipped: ${e.message}")
        }

    suspend fun buildCurrentBundle(): SyncBundle {
        val cfg = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val mats = syncDao.getActiveMaterialsOnce()
        val qs = syncDao.getActiveQuestionsOnce()
        val studs = syncDao.getActiveStudentsOnce()
        return SyncBundle(
            revision = cfg.revision,
            generatedAtMillis = System.currentTimeMillis(),
            serverName = "Server Lokal ${Build.MODEL}",
            config = cfg,
            materials = mats,
            questions = qs,
            students = studs
        )
    }

    suspend fun bumpLocalRevision(source: SyncSourceType = SyncSourceType.ADMIN_LOCAL): Long {
        val existing = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val nextRev = existing.revision + 1L
        syncDao.upsertConfig(existing.copy(revision = nextRev, updatedAtMillis = System.currentTimeMillis()))
        syncPrefs.recordSync(source, nextRev, "Perubahan Admin Lokal")
        return nextRev
    }

    /**
     * Online Cloud Sync:
     * 1. If Admin, uploads any pending offline edits (config, materials, questions, students) to Firestore.
     * 2. Pulls latest live data from Firestore (`Source.SERVER`) and saves to Room cache.
     */
    suspend fun syncWithOnlineCloud(isAdmin: Boolean): Result<CloudSyncSummary> {
        val user = auth.currentUser
            ?: return Result.failure(IllegalStateException("Masuk dengan Google terlebih dahulu untuk sinkronisasi Cloud Online."))
        if (!isOnline()) {
            return Result.failure(IllegalStateException("Perangkat sedang offline. Hubungkan ke internet atau gunakan Server Lokal Offline."))
        }
        return try {
            var pushedCount = 0
            if (isAdmin) {
                pushedCount = pushPendingAdminChangesToCloud(user.uid)
            }

            val cfgSnap = db.collection("app_config").document("quiz_exam").get(Source.SERVER).await()
            val cloudCfg = if (cfgSnap.exists()) {
                cfgSnap.toObject(QuizExamConfig::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) ?: QuizExamConfig()
            } else {
                QuizExamConfig()
            }
            val currentRevision = (syncDao.getConfigOnce()?.revision ?: 0L).coerceAtLeast(1L)
            val syncedConfig = SyncedConfigEntity(
                id = "quiz_exam",
                ulanganQuestionCount = cloudCfg.ulanganQuestionCount,
                quizCardCount = cloudCfg.quizCardCount,
                examDurationMinutes = cloudCfg.examDurationMinutes,
                passingScore = cloudCfg.passingScore,
                shuffleQuestions = cloudCfg.shuffleQuestions,
                shuffleOptions = cloudCfg.shuffleOptions,
                chapterOverridesJson = encodeStringMap(cloudCfg.chapterTitleOverrides),
                updatedBy = cloudCfg.updatedBy,
                revision = currentRevision + 1L,
                updatedAtMillis = System.currentTimeMillis(),
                syncStatus = SyncRecordStatus.SYNCED
            )

            val matSnap = db.collection("materials")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .get(Source.SERVER)
                .await()
            val matEntities = matSnap.toObjects(PhysicsMaterialDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                .map { doc ->
                    SyncedMaterialEntity(
                        id = doc.id,
                        classLevel = doc.classLevel,
                        chapterTitle = doc.chapterTitle,
                        subChapterTitle = doc.subChapterTitle,
                        summary = doc.summary,
                        contentBody = doc.contentBody,
                        formula = doc.formula,
                        imageUri = doc.imageUri,
                        videoUri = doc.videoUri,
                        simulationUrl = doc.simulationUrl,
                        estimatedMinutes = doc.estimatedMinutes,
                        createdBy = doc.createdBy,
                        createdAtMillis = doc.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                        syncStatus = SyncRecordStatus.SYNCED
                    )
                }

            val qSnap = db.collection("questions")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .get(Source.SERVER)
                .await()
            val qEntities = qSnap.toObjects(PhysicsQuestionDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                .map { doc ->
                    SyncedQuestionEntity(
                        id = doc.id,
                        classLevel = doc.classLevel,
                        chapterId = doc.chapterId,
                        subChapterId = doc.subChapterId,
                        questionType = doc.questionType,
                        difficultyLevel = doc.difficultyLevel,
                        points = doc.points,
                        prompt = doc.prompt,
                        imageUri = doc.imageUri,
                        optionsJson = encodeStringList(doc.options),
                        correctIndicesJson = encodeLongList(doc.correctIndices),
                        hint = doc.hint,
                        explanation = doc.explanation,
                        createdBy = doc.createdBy,
                        createdAtMillis = doc.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                        syncStatus = SyncRecordStatus.SYNCED
                    )
                }

            val studentEntities: List<SyncedStudentEntity>? = if (isAdmin) {
                val sSnap = db.collection("students")
                    .orderBy("createdAt", Query.Direction.DESCENDING)
                    .get(Source.SERVER)
                    .await()
                sSnap.toObjects(StudentRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .mapNotNull { doc ->
                        val nis = doc.nis.trim()
                        if (nis.isBlank()) return@mapNotNull null
                        SyncedStudentEntity(
                            nisHash = nisHashOf(nis),
                            docId = doc.id.ifBlank { nisHashOf(nis) },
                            nis = nis,
                            fullName = doc.fullName,
                            gender = doc.gender,
                            classLevel = doc.classLevel,
                            classRoom = doc.classRoom,
                            email = doc.email,
                            createdBy = doc.createdBy,
                            createdAtMillis = doc.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            syncStatus = SyncRecordStatus.SYNCED
                        )
                    }
            } else {
                null
            }

            syncDao.applyRemoteSnapshot(
                config = syncedConfig,
                materials = matEntities,
                questions = qEntities,
                students = studentEntities,
                keepPendingAdminChanges = false
            )
            syncPrefs.recordSync(
                source = SyncSourceType.ONLINE_CLOUD,
                revision = syncedConfig.revision,
                serverLabel = "Cloud Firebase"
            )

            Result.success(
                CloudSyncSummary(
                    pushedCount = pushedCount,
                    materialCount = matEntities.size,
                    questionCount = qEntities.size,
                    studentCount = studentEntities?.size ?: syncDao.getActiveStudentsOnce().size,
                    revision = syncedConfig.revision
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun pushPendingAdminChangesToCloud(uid: String): Int {
        var pushed = 0
        val cfg = syncDao.getConfigOnce()
        if (cfg != null && cfg.syncStatus != SyncRecordStatus.SYNCED) {
            db.collection("app_config").document("quiz_exam").set(
                mapOf(
                    "ulanganQuestionCount" to cfg.ulanganQuestionCount,
                    "quizCardCount" to cfg.quizCardCount,
                    "examDurationMinutes" to cfg.examDurationMinutes,
                    "passingScore" to cfg.passingScore,
                    "shuffleQuestions" to cfg.shuffleQuestions,
                    "shuffleOptions" to cfg.shuffleOptions,
                    "chapterTitleOverrides" to decodeStringMap(cfg.chapterOverridesJson),
                    "updatedBy" to uid,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            syncDao.upsertConfig(cfg.copy(syncStatus = SyncRecordStatus.SYNCED))
            pushed++
        }

        val pendingMats = syncDao.getPendingMaterials()
        for (m in pendingMats) {
            val docRef = db.collection("materials").document(m.id)
            if (m.syncStatus == SyncRecordStatus.PENDING_DELETE) {
                runCatching { docRef.delete().await() }
                syncDao.deleteMaterialById(m.id)
            } else {
                val updateFields = mapOf(
                    "classLevel" to m.classLevel,
                    "chapterTitle" to m.chapterTitle,
                    "subChapterTitle" to m.subChapterTitle,
                    "summary" to m.summary,
                    "contentBody" to m.contentBody,
                    "formula" to m.formula,
                    "imageUri" to m.imageUri,
                    "videoUri" to m.videoUri,
                    "simulationUrl" to m.simulationUrl,
                    "estimatedMinutes" to m.estimatedMinutes,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                runCatching { docRef.update(updateFields).await() }.getOrElse {
                    docRef.set(
                        updateFields + mapOf(
                            "createdBy" to uid,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
                syncDao.upsertMaterial(m.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            pushed++
        }

        val pendingQs = syncDao.getPendingQuestions()
        for (q in pendingQs) {
            val docRef = db.collection("questions").document(q.id)
            if (q.syncStatus == SyncRecordStatus.PENDING_DELETE) {
                runCatching { docRef.delete().await() }
                syncDao.deleteQuestionById(q.id)
            } else {
                val options = com.example.data.decodeStringList(q.optionsJson)
                val correct = com.example.data.decodeLongList(q.correctIndicesJson)
                val updateFields = mapOf(
                    "classLevel" to q.classLevel,
                    "chapterId" to q.chapterId,
                    "subChapterId" to q.subChapterId,
                    "questionType" to q.questionType,
                    "difficultyLevel" to q.difficultyLevel,
                    "points" to q.points,
                    "prompt" to q.prompt,
                    "imageUri" to q.imageUri,
                    "options" to options,
                    "correctIndices" to correct,
                    "hint" to q.hint,
                    "explanation" to q.explanation,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                runCatching { docRef.update(updateFields).await() }.getOrElse {
                    docRef.set(
                        updateFields + mapOf(
                            "createdBy" to uid,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
                syncDao.upsertQuestion(q.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            pushed++
        }

        val pendingStuds = syncDao.getPendingStudents()
        for (s in pendingStuds) {
            val studentRef = db.collection("students").document(s.docId)
            val dirRef = db.collection("student_directory").document(s.nisHash)
            if (s.syncStatus == SyncRecordStatus.PENDING_DELETE) {
                val batch = db.batch()
                batch.delete(studentRef)
                batch.delete(dirRef)
                batch.commit().await()
                syncDao.deleteStudentByNisHash(s.nisHash)
            } else {
                val updateFields = mapOf(
                    "nis" to s.nis,
                    "fullName" to s.fullName,
                    "gender" to s.gender,
                    "classLevel" to s.classLevel,
                    "classRoom" to s.classRoom,
                    "email" to s.email,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                val dirFields = mapOf(
                    "nis" to s.nis,
                    "fullName" to s.fullName,
                    "gender" to s.gender,
                    "classLevel" to s.classLevel,
                    "classRoom" to s.classRoom,
                    "email" to s.email,
                    "updatedBy" to uid,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                runCatching {
                    val batch = db.batch()
                    batch.update(studentRef, updateFields)
                    batch.set(dirRef, dirFields)
                    batch.commit().await()
                }.getOrElse {
                    val batch = db.batch()
                    batch.set(
                        studentRef,
                        updateFields + mapOf(
                            "createdBy" to uid,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    )
                    batch.set(dirRef, dirFields)
                    batch.commit().await()
                }
                syncDao.upsertStudent(s.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            pushed++
        }
        return pushed
    }

    /**
     * Pulls latest bundle over LAN HTTP from an offline Local Sync Server (Admin device or School Server).
     */
    suspend fun syncFromLocalServer(rawUrl: String): Result<SyncBundle> {
        val normalized = LocalSyncClient.normalizeServerUrl(rawUrl)
        if (normalized.isBlank()) {
            return Result.failure(IllegalArgumentException("Masukkan alamat IP / URL Server Lokal terlebih dahulu."))
        }
        syncPrefs.saveLocalServerUrl(normalized)
        val res = LocalSyncClient.fetchBundle(normalized)
        if (res.isFailure) return res
        val rawBundle = res.getOrThrow()
        val bundle = downloadAndRewriteLocalMedia(normalized, rawBundle)
        syncDao.applyRemoteSnapshot(
            config = bundle.config.copy(syncStatus = SyncRecordStatus.SYNCED),
            materials = bundle.materials.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) },
            questions = bundle.questions.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) },
            students = bundle.students.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) },
            keepPendingAdminChanges = false
        )
        syncPrefs.recordSync(
            source = SyncSourceType.LOCAL_SERVER,
            revision = bundle.revision,
            serverLabel = bundle.serverName
        )
        return Result.success(bundle)
    }

    private suspend fun downloadAndRewriteLocalMedia(baseUrl: String, bundle: SyncBundle): SyncBundle {
        val mediaDir = File(context.filesDir, "media_uploads").apply { mkdirs() }
        val fileNames = linkedSetOf<String>()
        bundle.materials.forEach { m ->
            GoogleDriveMediaManager.extractLocalMediaFileName(m.imageUri)?.let { fileNames.add(it) }
            GoogleDriveMediaManager.extractLocalMediaFileName(m.videoUri)?.let { fileNames.add(it) }
        }
        bundle.questions.forEach { q ->
            GoogleDriveMediaManager.extractLocalMediaFileName(q.imageUri)?.let { fileNames.add(it) }
            com.example.data.decodeStringList(q.optionsJson).forEach { opt ->
                com.example.data.QuestionOptionCodec.extractImageUri(opt)?.let { optImg ->
                    GoogleDriveMediaManager.extractLocalMediaFileName(optImg)?.let { fileNames.add(it) }
                }
            }
        }
        if (fileNames.isEmpty()) return bundle

        val rewrittenMap = mutableMapOf<String, String>()
        fileNames.forEach { name ->
            val destFile = File(mediaDir, name)
            if (!destFile.exists() || destFile.length() == 0L) {
                LocalSyncClient.downloadMediaFile(baseUrl, name, destFile)
            }
            if (destFile.exists() && destFile.length() > 0L) {
                rewrittenMap[name] = Uri.fromFile(destFile).toString()
            }
        }

        fun rewrite(uri: String): String {
            val name = GoogleDriveMediaManager.extractLocalMediaFileName(uri) ?: return uri
            return rewrittenMap[name] ?: uri
        }

        return bundle.copy(
            materials = bundle.materials.map { m ->
                m.copy(
                    imageUri = rewrite(m.imageUri),
                    videoUri = rewrite(m.videoUri)
                )
            },
            questions = bundle.questions.map { q ->
                val rawOpts = com.example.data.decodeStringList(q.optionsJson)
                val updatedOpts = rawOpts.map { opt ->
                    com.example.data.QuestionOptionCodec.rewriteImageUri(opt, ::rewrite)
                }
                q.copy(
                    imageUri = rewrite(q.imageUri),
                    optionsJson = encodeStringList(updatedOpts)
                )
            }
        )
    }

    /**
     * Pushes current Room bundle from Admin to an external LAN Local Sync Server.
     */
    suspend fun pushToLocalServer(rawUrl: String): Result<SyncBundle> {
        val normalized = LocalSyncClient.normalizeServerUrl(rawUrl)
        if (normalized.isBlank()) {
            return Result.failure(IllegalArgumentException("Masukkan alamat Server Lokal tujuan terlebih dahulu."))
        }
        syncPrefs.saveLocalServerUrl(normalized)
        val bundle = buildCurrentBundle()
        val pushRes = LocalSyncClient.pushBundle(normalized, bundle)
        if (pushRes.isFailure) {
            return Result.failure(pushRes.exceptionOrNull() ?: IllegalStateException("Gagal mengirim ke server lokal."))
        }
        syncPrefs.recordSync(
            source = SyncSourceType.LOCAL_SERVER,
            revision = bundle.revision,
            serverLabel = normalized
        )
        return Result.success(bundle)
    }

    /**
     * Automatic client sync governed by Admin settings:
     * Starts with Online Cloud (if enabled), then automatically falls back to Offline Local Server (if enabled).
     */
    suspend fun syncClientAutomatically(settings: ClientSyncSettings): Result<AutoSyncOutcome> {
        val clean = settings.normalized()
        if (!clean.enableOnlineSync && !clean.enableOfflineLocalSync) {
            return Result.failure(
                IllegalStateException("Sinkronisasi otomatis sedang dinonaktifkan oleh Admin.")
            )
        }

        var onlineFailure: String? = null

        // 1. Online Cloud First
        if (clean.enableOnlineSync) {
            if (hasFirebaseUser() && isOnline()) {
                val cloudRes = syncWithOnlineCloud(isAdmin = false)
                if (cloudRes.isSuccess) {
                    val summary = cloudRes.getOrThrow()
                    val msg = "Sinkronisasi Cloud Online berhasil (Revisi ${summary.revision}): ${summary.materialCount} materi, ${summary.questionCount} soal."
                    return Result.success(
                        AutoSyncOutcome(
                            source = SyncSourceType.ONLINE_CLOUD,
                            revision = summary.revision,
                            materialCount = summary.materialCount,
                            questionCount = summary.questionCount,
                            studentCount = summary.studentCount,
                            serverLabel = "Cloud Firebase",
                            message = msg
                        )
                    )
                } else {
                    onlineFailure = cloudRes.exceptionOrNull()?.localizedMessage ?: "Cloud Online belum dapat dijangkau."
                }
            } else {
                onlineFailure = if (!hasFirebaseUser()) {
                    "Belum masuk akun Google"
                } else {
                    "Tidak ada koneksi internet"
                }
            }
        }

        // 2. Fallback to Offline Local Server
        if (clean.enableOfflineLocalSync) {
            val fastCandidates = linkedSetOf<String>()
            LocalSyncClient.normalizeServerUrl(clean.defaultLocalServerUrl)
                .takeIf { it.isNotBlank() }
                ?.let { fastCandidates.add(it) }
            LocalSyncClient.normalizeServerUrl(syncPrefs.syncMetadata.first().localServerUrl)
                .takeIf { it.isNotBlank() }
                ?.let { fastCandidates.add(it) }
            LocalSyncClient.guessWifiGatewayUrls(context)
                .map { LocalSyncClient.normalizeServerUrl(it) }
                .filter { it.isNotBlank() }
                .forEach { fastCandidates.add(it) }

            for (candidateUrl in fastCandidates) {
                val health = LocalSyncClient.checkHealthQuick(candidateUrl)
                if (health.isSuccess) {
                    val pullRes = syncFromLocalServer(candidateUrl)
                    if (pullRes.isSuccess) {
                        val b = pullRes.getOrThrow()
                        val msg = "Sinkronisasi Offline (${b.serverName}) berhasil (Revisi ${b.revision}): ${b.materials.size} materi, ${b.questions.size} soal."
                        return Result.success(
                            AutoSyncOutcome(
                                source = SyncSourceType.LOCAL_SERVER,
                                revision = b.revision,
                                materialCount = b.materials.size,
                                questionCount = b.questions.size,
                                studentCount = b.students.size,
                                serverLabel = b.serverName,
                                message = msg
                            )
                        )
                    }
                }
            }

            // Discover local NSD servers on the Wi-Fi / Hotspot network if quick candidates did not respond
            val nsdUrls = withTimeoutOrNull(1800L) {
                LocalSyncServer.discoverLocalServers(context).first { it.isNotEmpty() }
            }.orEmpty()
                .map { LocalSyncClient.normalizeServerUrl(it.url) }
                .filter { it.isNotBlank() && it !in fastCandidates }

            for (nsdUrl in nsdUrls) {
                val health = LocalSyncClient.checkHealthQuick(nsdUrl)
                if (health.isSuccess) {
                    val pullRes = syncFromLocalServer(nsdUrl)
                    if (pullRes.isSuccess) {
                        val b = pullRes.getOrThrow()
                        val msg = "Sinkronisasi Offline (${b.serverName}) berhasil (Revisi ${b.revision}): ${b.materials.size} materi, ${b.questions.size} soal."
                        return Result.success(
                            AutoSyncOutcome(
                                source = SyncSourceType.LOCAL_SERVER,
                                revision = b.revision,
                                materialCount = b.materials.size,
                                questionCount = b.questions.size,
                                studentCount = b.students.size,
                                serverLabel = b.serverName,
                                message = msg
                            )
                        )
                    }
                }
            }
        }

        val errMsg = buildString {
            append("Sinkronisasi otomatis gagal.")
            if (!onlineFailure.isNullOrBlank()) {
                append(" Online: $onlineFailure.")
            }
            if (clean.enableOfflineLocalSync) {
                append(" Offline: Server Lokal Admin tidak ditemukan di Wi-Fi/Hotspot ini.")
            }
        }
        return Result.failure(IllegalStateException(errMsg))
    }

    // ======================== OFFLINE-FIRST ADMIN WRITE HELPERS ========================

    suspend fun saveAdminConfigDual(
        ulanganQuestionCount: Int,
        latihanQuestionCount: Int = 10,
        quizCardCount: Int,
        examDurationMinutes: Int,
        passingScore: Int,
        shuffleQuestions: Boolean,
        shuffleOptions: Boolean,
        showUlanganReview: Boolean = false
    ): Result<Boolean> {
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val prev = syncDao.getConfigOnce()
        val nextRev = (prev?.revision ?: 0L) + 1L
        val updatedOverrides = decodeStringMap(prev?.chapterOverridesJson ?: "{}").toMutableMap()
        updatedOverrides[QuizExamConfig.OVERRIDE_LATIHAN_COUNT_KEY] = latihanQuestionCount.coerceIn(1, 50).toString()
        updatedOverrides[QuizExamConfig.OVERRIDE_SHOW_ULANGAN_REVIEW_KEY] = showUlanganReview.toString()
        val entity = SyncedConfigEntity(
            id = "quiz_exam",
            ulanganQuestionCount = ulanganQuestionCount.coerceIn(1, 50).toLong(),
            quizCardCount = quizCardCount.coerceIn(10, 30).toLong(),
            examDurationMinutes = examDurationMinutes.coerceIn(5, 120).toLong(),
            passingScore = passingScore.coerceIn(50, 100).toLong(),
            shuffleQuestions = shuffleQuestions,
            shuffleOptions = shuffleOptions,
            chapterOverridesJson = encodeStringMap(updatedOverrides),
            updatedBy = uid,
            revision = nextRev,
            updatedAtMillis = System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertConfig(entity)

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    db.collection("app_config").document("quiz_exam").set(
                        mapOf(
                            "ulanganQuestionCount" to entity.ulanganQuestionCount,
                            "quizCardCount" to entity.quizCardCount,
                            "examDurationMinutes" to entity.examDurationMinutes,
                            "passingScore" to entity.passingScore,
                            "shuffleQuestions" to entity.shuffleQuestions,
                            "shuffleOptions" to entity.shuffleOptions,
                            "chapterTitleOverrides" to updatedOverrides,
                            "updatedBy" to uid,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertConfig(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        syncPrefs.recordSync(
            source = if (syncedOnline) SyncSourceType.ONLINE_CLOUD else SyncSourceType.ADMIN_LOCAL,
            revision = nextRev,
            serverLabel = if (syncedOnline) "Cloud Firebase" else "Menunggu Sinkron"
        )
        return Result.success(syncedOnline)
    }

    suspend fun updateBuiltInChapterTitleDual(
        chapterId: String,
        newTitle: String
    ): Result<Boolean> {
        val safeId = chapterId.trim().take(80)
        val safeTitle = newTitle.trim().take(100)
        if (safeId.isEmpty() || safeTitle.isEmpty()) {
            return Result.failure(IllegalArgumentException("Judul Bab wajib diisi."))
        }
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val nextRev = prev.revision + 1L
        val updatedMap = decodeStringMap(prev.chapterOverridesJson).toMutableMap()
        updatedMap[safeId] = safeTitle
        val entity = prev.copy(
            chapterOverridesJson = encodeStringMap(updatedMap),
            updatedBy = uid,
            revision = nextRev,
            updatedAtMillis = System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertConfig(entity)

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    db.collection("app_config").document("quiz_exam").set(
                        mapOf(
                            "ulanganQuestionCount" to entity.ulanganQuestionCount,
                            "quizCardCount" to entity.quizCardCount,
                            "examDurationMinutes" to entity.examDurationMinutes,
                            "passingScore" to entity.passingScore,
                            "shuffleQuestions" to entity.shuffleQuestions,
                            "shuffleOptions" to entity.shuffleOptions,
                            "chapterTitleOverrides" to updatedMap,
                            "updatedBy" to uid,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertConfig(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        syncPrefs.recordSync(
            source = if (syncedOnline) SyncSourceType.ONLINE_CLOUD else SyncSourceType.ADMIN_LOCAL,
            revision = nextRev,
            serverLabel = if (syncedOnline) "Cloud Firebase" else "Menunggu Sinkron"
        )
        return Result.success(syncedOnline)
    }

    suspend fun updateSubChapterOrderDual(
        classLevel: ClassLevel,
        chapterOrderKey: String,
        orderedSubChapterIds: List<String>
    ): Result<Boolean> {
        val cleanKey = chapterOrderKey.trim()
        val cleanIds = orderedSubChapterIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanKey.isEmpty() || cleanIds.isEmpty()) {
            return Result.failure(IllegalArgumentException("Urutan sub bab tidak valid."))
        }
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val nextRev = prev.revision + 1L
        val currentMap = decodeStringMap(prev.chapterOverridesJson)
        val updatedMap = CurriculumCatalog.applySubChapterOrderUpdate(
            overrides = currentMap,
            level = classLevel,
            chapterOrderKey = cleanKey,
            orderedIds = cleanIds
        )
        return persistChapterOverridesMapDual(prev, updatedMap, uid, nextRev)
    }

    suspend fun migrateCustomChapterOrderKeyDual(
        classLevel: ClassLevel,
        oldTitle: String,
        newTitle: String
    ): Result<Boolean> {
        val prev = syncDao.getConfigOnce() ?: return Result.success(false)
        val currentMap = decodeStringMap(prev.chapterOverridesJson)
        val updatedMap = CurriculumCatalog.migrateCustomChapterOrderKey(
            overrides = currentMap,
            level = classLevel,
            oldTitle = oldTitle,
            newTitle = newTitle
        )
        if (updatedMap == currentMap) return Result.success(false)
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val nextRev = prev.revision + 1L
        return persistChapterOverridesMapDual(prev, updatedMap, uid, nextRev)
    }

    suspend fun saveUlanganPoliciesDual(
        policies: Map<ClassLevel, ClassUlanganPolicy>
    ): Result<Boolean> {
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val nextRev = prev.revision + 1L
        val currentMap = decodeStringMap(prev.chapterOverridesJson)
        val updatedMap = QuizExamConfig.withUpdatedUlanganPolicies(currentMap, policies)
        return persistChapterOverridesMapDual(prev, updatedMap, uid, nextRev)
    }

    suspend fun saveClientSyncSettingsDual(
        settings: ClientSyncSettings
    ): Result<Boolean> {
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val nextRev = prev.revision + 1L
        val currentMap = decodeStringMap(prev.chapterOverridesJson)
        val updatedMap = QuizExamConfig.withUpdatedClientSyncSettings(currentMap, settings)
        return persistChapterOverridesMapDual(prev, updatedMap, uid, nextRev)
    }

    suspend fun saveExamExitPasswordDual(
        newPassword: String?
    ): Result<Boolean> {
        val trimmed = newPassword?.trim()
        if (trimmed != null && trimmed.isNotEmpty() && trimmed.length !in ExamSecurityPolicy.MIN_EXIT_PASSWORD_LENGTH..ExamSecurityPolicy.MAX_EXIT_PASSWORD_LENGTH) {
            return Result.failure(
                IllegalArgumentException(
                    "Password keluar ulangan harus ${ExamSecurityPolicy.MIN_EXIT_PASSWORD_LENGTH}–${ExamSecurityPolicy.MAX_EXIT_PASSWORD_LENGTH} karakter."
                )
            )
        }
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
        val nextRev = prev.revision + 1L
        val currentMap = decodeStringMap(prev.chapterOverridesJson)
        val updatedMap = QuizExamConfig.withUpdatedExamExitPassword(currentMap, trimmed)
        return persistChapterOverridesMapDual(prev, updatedMap, uid, nextRev)
    }

    private suspend fun persistChapterOverridesMapDual(
        prev: SyncedConfigEntity,
        updatedMap: Map<String, String>,
        uid: String,
        nextRev: Long
    ): Result<Boolean> {
        val entity = prev.copy(
            chapterOverridesJson = encodeStringMap(updatedMap),
            updatedBy = uid,
            revision = nextRev,
            updatedAtMillis = System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertConfig(entity)

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    db.collection("app_config").document("quiz_exam").set(
                        mapOf(
                            "ulanganQuestionCount" to entity.ulanganQuestionCount,
                            "quizCardCount" to entity.quizCardCount,
                            "examDurationMinutes" to entity.examDurationMinutes,
                            "passingScore" to entity.passingScore,
                            "shuffleQuestions" to entity.shuffleQuestions,
                            "shuffleOptions" to entity.shuffleOptions,
                            "chapterTitleOverrides" to updatedMap,
                            "updatedBy" to uid,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertConfig(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        syncPrefs.recordSync(
            source = if (syncedOnline) SyncSourceType.ONLINE_CLOUD else SyncSourceType.ADMIN_LOCAL,
            revision = nextRev,
            serverLabel = if (syncedOnline) "Cloud Firebase" else "Menunggu Sinkron"
        )
        return Result.success(syncedOnline)
    }

    suspend fun addAdminMaterialDual(
        classLevel: ClassLevel,
        chapterTitle: String,
        subChapterTitle: String,
        summary: String,
        contentBody: String,
        formula: String,
        imageUri: String,
        videoUri: String,
        simulationUrl: String,
        estimatedMinutes: Int
    ): Result<Boolean> {
        val safeChap = chapterTitle.trim().take(100)
        val safeSub = subChapterTitle.trim().take(120)
        if (safeChap.isEmpty() || safeSub.isEmpty()) {
            return Result.failure(IllegalArgumentException("Judul Bab dan Sub Bab wajib diisi."))
        }
        val docRef = db.collection("materials").document()
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val entity = SyncedMaterialEntity(
            id = docRef.id,
            classLevel = classLevel.code,
            chapterTitle = safeChap,
            subChapterTitle = safeSub,
            summary = summary.trim().take(1000),
            contentBody = contentBody.trim().take(4000),
            formula = formula.trim().take(300),
            imageUri = GoogleDriveMediaManager.normalizeShareableMediaUrl(imageUri).take(500),
            videoUri = videoUri.trim().take(500),
            simulationUrl = simulationUrl.trim().take(500),
            estimatedMinutes = estimatedMinutes.coerceIn(1, 120).toLong(),
            createdBy = uid,
            createdAtMillis = System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertMaterial(entity)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    docRef.set(
                        mapOf(
                            "classLevel" to entity.classLevel,
                            "chapterTitle" to entity.chapterTitle,
                            "subChapterTitle" to entity.subChapterTitle,
                            "summary" to entity.summary,
                            "contentBody" to entity.contentBody,
                            "formula" to entity.formula,
                            "imageUri" to entity.imageUri,
                            "videoUri" to entity.videoUri,
                            "simulationUrl" to entity.simulationUrl,
                            "estimatedMinutes" to entity.estimatedMinutes,
                            "createdBy" to uid,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertMaterial(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun addAdminMaterialsBatchDual(items: List<ParsedMaterialInput>): Result<Pair<Int, Boolean>> {
        val valid = items.filter { it.chapterTitle.isNotBlank() && it.subChapterTitle.isNotBlank() }
        if (valid.isEmpty()) {
            return Result.failure(IllegalArgumentException("Tidak ada materi valid untuk diimpor (Judul Bab & Sub Bab wajib)."))
        }
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val now = System.currentTimeMillis()
        val entities = valid.mapIndexed { idx, m ->
            val docRef = db.collection("materials").document()
            SyncedMaterialEntity(
                id = docRef.id,
                classLevel = m.classLevel.code,
                chapterTitle = m.chapterTitle.trim().take(100),
                subChapterTitle = m.subChapterTitle.trim().take(120),
                summary = m.summary.trim().take(1000),
                contentBody = m.contentBody.trim().take(4000),
                formula = m.formula.trim().take(300),
                imageUri = GoogleDriveMediaManager.normalizeShareableMediaUrl(m.imageUri).take(500),
                videoUri = m.videoUri.trim().take(500),
                simulationUrl = m.simulationUrl.trim().take(500),
                estimatedMinutes = m.estimatedMinutes.coerceIn(1, 120).toLong(),
                createdBy = uid,
                createdAtMillis = now + idx,
                syncStatus = SyncRecordStatus.PENDING_CREATE
            )
        }
        syncDao.upsertMaterials(entities)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(6000L) {
                runCatching {
                    entities.chunked(400).forEach { chunk ->
                        val batch = db.batch()
                        chunk.forEach { entity ->
                            batch.set(
                                db.collection("materials").document(entity.id),
                                mapOf(
                                    "classLevel" to entity.classLevel,
                                    "chapterTitle" to entity.chapterTitle,
                                    "subChapterTitle" to entity.subChapterTitle,
                                    "summary" to entity.summary,
                                    "contentBody" to entity.contentBody,
                                    "formula" to entity.formula,
                                    "imageUri" to entity.imageUri,
                                    "videoUri" to entity.videoUri,
                                    "simulationUrl" to entity.simulationUrl,
                                    "estimatedMinutes" to entity.estimatedMinutes,
                                    "createdBy" to uid,
                                    "createdAt" to FieldValue.serverTimestamp(),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            )
                        }
                        batch.commit().await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertMaterials(entities.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) })
            }
            remoteOk
        } else {
            false
        }
        return Result.success(entities.size to syncedOnline)
    }

    suspend fun updateAdminMaterialDual(
        materialId: String,
        classLevel: ClassLevel,
        chapterTitle: String,
        subChapterTitle: String,
        summary: String,
        contentBody: String,
        formula: String,
        imageUri: String,
        videoUri: String,
        simulationUrl: String,
        estimatedMinutes: Int
    ): Result<Boolean> {
        val safeId = materialId.trim()
        val safeChap = chapterTitle.trim().take(100)
        val safeSub = subChapterTitle.trim().take(120)
        if (safeId.isEmpty() || safeChap.isEmpty() || safeSub.isEmpty()) {
            return Result.failure(IllegalArgumentException("Judul Bab dan Sub Bab wajib diisi."))
        }
        val existing = syncDao.getActiveMaterialsOnce().firstOrNull { it.id == safeId }
        val uid = auth.currentUser?.uid ?: existing?.createdBy ?: "offline_admin"
        val entity = SyncedMaterialEntity(
            id = safeId,
            classLevel = classLevel.code,
            chapterTitle = safeChap,
            subChapterTitle = safeSub,
            summary = summary.trim().take(1000),
            contentBody = contentBody.trim().take(4000),
            formula = formula.trim().take(300),
            imageUri = GoogleDriveMediaManager.normalizeShareableMediaUrl(imageUri).take(500),
            videoUri = videoUri.trim().take(500),
            simulationUrl = simulationUrl.trim().take(500),
            estimatedMinutes = estimatedMinutes.coerceIn(1, 120).toLong(),
            createdBy = existing?.createdBy?.ifBlank { uid } ?: uid,
            createdAtMillis = existing?.createdAtMillis ?: System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertMaterial(entity)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    val docRef = db.collection("materials").document(safeId)
                    val updateFields = mapOf(
                        "classLevel" to entity.classLevel,
                        "chapterTitle" to entity.chapterTitle,
                        "subChapterTitle" to entity.subChapterTitle,
                        "summary" to entity.summary,
                        "contentBody" to entity.contentBody,
                        "formula" to entity.formula,
                        "imageUri" to entity.imageUri,
                        "videoUri" to entity.videoUri,
                        "simulationUrl" to entity.simulationUrl,
                        "estimatedMinutes" to entity.estimatedMinutes,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    runCatching { docRef.update(updateFields).await() }.getOrElse {
                        docRef.set(
                            updateFields + mapOf(
                                "createdBy" to uid,
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertMaterial(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun renameAdminChapterDual(
        classLevel: ClassLevel,
        oldChapterTitle: String,
        newChapterTitle: String
    ): Result<Pair<Int, Boolean>> {
        val safeOld = oldChapterTitle.trim()
        val safeNew = newChapterTitle.trim().take(100)
        if (safeOld.isEmpty() || safeNew.isEmpty()) {
            return Result.failure(IllegalArgumentException("Judul Bab wajib diisi."))
        }
        val targets = syncDao.getActiveMaterialsOnce().filter {
            it.classLevel == classLevel.code && it.chapterTitle.trim().equals(safeOld, ignoreCase = true)
        }
        if (targets.isEmpty()) {
            return Result.success(0 to true)
        }
        val updatedEntities = targets.map {
            it.copy(chapterTitle = safeNew, syncStatus = SyncRecordStatus.PENDING_CREATE)
        }
        syncDao.upsertMaterials(updatedEntities)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(4500L) {
                runCatching {
                    updatedEntities.chunked(400).forEach { chunk ->
                        val batch = db.batch()
                        chunk.forEach { entity ->
                            batch.update(
                                db.collection("materials").document(entity.id),
                                mapOf(
                                    "chapterTitle" to entity.chapterTitle,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            )
                        }
                        batch.commit().await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertMaterials(updatedEntities.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) })
            }
            remoteOk
        } else {
            false
        }
        return Result.success(updatedEntities.size to syncedOnline)
    }

    suspend fun deleteAdminMaterialDual(materialId: String): Result<Boolean> {
        if (materialId.isBlank()) return Result.failure(IllegalArgumentException("ID materi tidak valid."))
        val existing = syncDao.getActiveMaterialsOnce().firstOrNull { it.id == materialId }
        if (existing != null) {
            syncDao.upsertMaterial(existing.copy(syncStatus = SyncRecordStatus.PENDING_DELETE))
            bumpLocalRevision()
        }
        var hiddenConfigSynced = true
        if (CurriculumCatalog.isSystemSubChapterId(materialId)) {
            val uid = auth.currentUser?.uid ?: "offline_admin"
            val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
            val updatedMap = decodeStringMap(prev.chapterOverridesJson).toMutableMap()
            val hidden = CurriculumCatalog.hiddenSystemMaterialIdsFromOverrides(updatedMap).toMutableSet()
            hidden.add(materialId)
            updatedMap[QuizExamConfig.OVERRIDE_HIDDEN_SYS_M_KEY] = hidden.sorted().joinToString(",")
            hiddenConfigSynced = persistChapterOverridesMapDual(prev, updatedMap, uid, prev.revision + 1L)
                .getOrDefault(false)
        }
        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching { db.collection("materials").document(materialId).delete().await() }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.deleteMaterialById(materialId)
            }
            remoteOk && hiddenConfigSynced
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun addAdminQuestionDual(
        classLevel: ClassLevel,
        chapterId: String,
        subChapterId: String,
        questionType: QuestionType,
        difficultyLevel: DifficultyLevel,
        points: Int,
        prompt: String,
        options: List<String>,
        correctIndices: List<Int>,
        imageUri: String,
        hint: String,
        explanation: String
    ): Result<Boolean> {
        val safePrompt = prompt.trim().take(600)
        val safeOptions = options.map { it.trim() }.filter { it.isNotEmpty() }.take(5)
        val safeCorrect = correctIndices.distinct().filter { it in safeOptions.indices }.take(3)
        if (safePrompt.isEmpty()) return Result.failure(IllegalArgumentException("Teks pertanyaan wajib diisi."))
        if (safeOptions.size !in 2..5) return Result.failure(IllegalArgumentException("Pilihan jawaban harus 2 sampai 5 opsi."))
        if (safeCorrect.isEmpty()) return Result.failure(IllegalArgumentException("Pilih minimal 1 jawaban benar."))
        if (questionType == QuestionType.KOMPLEKS && safeCorrect.size !in 2..3) {
            return Result.failure(IllegalArgumentException("PG Kompleks harus memiliki 2 atau 3 jawaban benar."))
        }

        val docRef = db.collection("questions").document()
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val entity = SyncedQuestionEntity(
            id = docRef.id,
            classLevel = classLevel.code,
            chapterId = chapterId.trim().take(80).ifBlank { "umum" },
            subChapterId = subChapterId.trim().take(80).ifBlank { "umum" },
            questionType = questionType.firestoreValue,
            difficultyLevel = difficultyLevel.firestoreValue,
            points = points.coerceIn(5, 100).toLong(),
            prompt = safePrompt,
            imageUri = GoogleDriveMediaManager.normalizeShareableMediaUrl(imageUri).take(500),
            optionsJson = encodeStringList(safeOptions),
            correctIndicesJson = encodeLongList(safeCorrect.map { it.toLong() }),
            hint = hint.trim().take(400),
            explanation = explanation.trim().take(800),
            createdBy = uid,
            createdAtMillis = System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertQuestion(entity)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    docRef.set(
                        mapOf(
                            "classLevel" to entity.classLevel,
                            "chapterId" to entity.chapterId,
                            "subChapterId" to entity.subChapterId,
                            "questionType" to entity.questionType,
                            "difficultyLevel" to entity.difficultyLevel,
                            "points" to entity.points,
                            "prompt" to entity.prompt,
                            "imageUri" to entity.imageUri,
                            "options" to safeOptions,
                            "correctIndices" to safeCorrect.map { it.toLong() },
                            "hint" to entity.hint,
                            "explanation" to entity.explanation,
                            "createdBy" to uid,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertQuestion(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun updateAdminQuestionDual(
        questionId: String,
        classLevel: ClassLevel,
        chapterId: String,
        subChapterId: String,
        questionType: QuestionType,
        difficultyLevel: DifficultyLevel,
        points: Int,
        prompt: String,
        options: List<String>,
        correctIndices: List<Int>,
        imageUri: String,
        hint: String,
        explanation: String
    ): Result<Boolean> {
        if (questionId.isBlank()) return Result.failure(IllegalArgumentException("ID soal tidak valid."))
        val safePrompt = prompt.trim().take(600)
        val safeOptions = options.map { it.trim() }.filter { it.isNotEmpty() }.take(5)
        val safeCorrect = correctIndices.distinct().filter { it in safeOptions.indices }.take(3)
        if (safePrompt.isEmpty()) return Result.failure(IllegalArgumentException("Teks pertanyaan wajib diisi."))
        if (safeOptions.size !in 2..5) return Result.failure(IllegalArgumentException("Pilihan jawaban harus 2 sampai 5 opsi."))
        if (safeCorrect.isEmpty()) return Result.failure(IllegalArgumentException("Pilih minimal 1 jawaban benar."))
        if (questionType == QuestionType.KOMPLEKS && safeCorrect.size !in 2..3) {
            return Result.failure(IllegalArgumentException("PG Kompleks harus memiliki 2 atau 3 jawaban benar."))
        }

        val existing = syncDao.getActiveQuestionsOnce().firstOrNull { it.id == questionId }
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val entity = SyncedQuestionEntity(
            id = questionId,
            classLevel = classLevel.code,
            chapterId = chapterId.trim().take(80).ifBlank { "umum" },
            subChapterId = subChapterId.trim().take(80).ifBlank { "umum" },
            questionType = questionType.firestoreValue,
            difficultyLevel = difficultyLevel.firestoreValue,
            points = points.coerceIn(5, 100).toLong(),
            prompt = safePrompt,
            imageUri = GoogleDriveMediaManager.normalizeShareableMediaUrl(imageUri).take(500),
            optionsJson = encodeStringList(safeOptions),
            correctIndicesJson = encodeLongList(safeCorrect.map { it.toLong() }),
            hint = hint.trim().take(400),
            explanation = explanation.trim().take(800),
            createdBy = existing?.createdBy?.ifBlank { uid } ?: uid,
            createdAtMillis = existing?.createdAtMillis ?: System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertQuestion(entity)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    val docRef = db.collection("questions").document(questionId)
                    val updateFields = mapOf(
                        "classLevel" to entity.classLevel,
                        "chapterId" to entity.chapterId,
                        "subChapterId" to entity.subChapterId,
                        "questionType" to entity.questionType,
                        "difficultyLevel" to entity.difficultyLevel,
                        "points" to entity.points,
                        "prompt" to entity.prompt,
                        "imageUri" to entity.imageUri,
                        "options" to safeOptions,
                        "correctIndices" to safeCorrect.map { it.toLong() },
                        "hint" to entity.hint,
                        "explanation" to entity.explanation,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    runCatching { docRef.update(updateFields).await() }.getOrElse {
                        docRef.set(
                            updateFields + mapOf(
                                "createdBy" to uid,
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertQuestion(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun addAdminQuestionsBatchDual(items: List<ParsedQuestionInput>): Result<Pair<Int, Boolean>> {
        if (items.isEmpty()) return Result.failure(IllegalArgumentException("Tidak ada soal valid untuk diimpor."))
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val now = System.currentTimeMillis()
        val entities = items.mapIndexed { idx, q ->
            val safeOptions = q.options.map { it.trim() }.filter { it.isNotEmpty() }.take(5)
            val safeCorrect = q.correctIndices.distinct().filter { it in safeOptions.indices }.take(3)
            if (q.prompt.isBlank() || safeOptions.size !in 2..5 || safeCorrect.isEmpty()) {
                return Result.failure(IllegalArgumentException("Terdapat baris soal yang tidak valid."))
            }
            if (q.questionType == QuestionType.KOMPLEKS && safeCorrect.size !in 2..3) {
                return Result.failure(IllegalArgumentException("PG Kompleks harus memiliki 2–3 jawaban benar."))
            }
            val docRef = db.collection("questions").document()
            SyncedQuestionEntity(
                id = docRef.id,
                classLevel = q.classLevel.code,
                chapterId = q.chapterId.trim().take(80).ifBlank { "umum" },
                subChapterId = q.subChapterId.trim().take(80).ifBlank { "umum" },
                questionType = q.questionType.firestoreValue,
                difficultyLevel = q.difficultyLevel.firestoreValue,
                points = q.points.coerceIn(5, 100).toLong(),
                prompt = q.prompt.trim().take(600),
                imageUri = GoogleDriveMediaManager.normalizeShareableMediaUrl(q.imageUri).take(500),
                optionsJson = encodeStringList(safeOptions),
                correctIndicesJson = encodeLongList(safeCorrect.map { it.toLong() }),
                hint = q.hint.trim().take(400),
                explanation = q.explanation.trim().take(800),
                createdBy = uid,
                createdAtMillis = now + idx,
                syncStatus = SyncRecordStatus.PENDING_CREATE
            )
        }
        syncDao.upsertQuestions(entities)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(6000L) {
                runCatching {
                    entities.chunked(400).forEach { chunk ->
                        val batch = db.batch()
                        chunk.forEach { entity ->
                            val opts = com.example.data.decodeStringList(entity.optionsJson)
                            val corrs = com.example.data.decodeLongList(entity.correctIndicesJson)
                            batch.set(
                                db.collection("questions").document(entity.id),
                                mapOf(
                                    "classLevel" to entity.classLevel,
                                    "chapterId" to entity.chapterId,
                                    "subChapterId" to entity.subChapterId,
                                    "questionType" to entity.questionType,
                                    "difficultyLevel" to entity.difficultyLevel,
                                    "points" to entity.points,
                                    "prompt" to entity.prompt,
                                    "imageUri" to entity.imageUri,
                                    "options" to opts,
                                    "correctIndices" to corrs,
                                    "hint" to entity.hint,
                                    "explanation" to entity.explanation,
                                    "createdBy" to uid,
                                    "createdAt" to FieldValue.serverTimestamp(),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            )
                        }
                        batch.commit().await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertQuestions(entities.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) })
            }
            remoteOk
        } else {
            false
        }
        return Result.success(entities.size to syncedOnline)
    }

    suspend fun deleteAdminQuestionDual(questionId: String): Result<Boolean> {
        if (questionId.isBlank()) return Result.failure(IllegalArgumentException("ID soal tidak valid."))
        val existing = syncDao.getActiveQuestionsOnce().firstOrNull { it.id == questionId }
        if (existing != null) {
            syncDao.upsertQuestion(existing.copy(syncStatus = SyncRecordStatus.PENDING_DELETE))
            bumpLocalRevision()
        }
        var hiddenConfigSynced = true
        if (QuestionBank.isSystemQuestionId(questionId)) {
            val uid = auth.currentUser?.uid ?: "offline_admin"
            val prev = syncDao.getConfigOnce() ?: SyncedConfigEntity()
            val updatedMap = decodeStringMap(prev.chapterOverridesJson).toMutableMap()
            val hidden = QuestionBank.hiddenSystemIdsFromOverrides(updatedMap).toMutableSet()
            hidden.add(questionId)
            updatedMap[QuizExamConfig.OVERRIDE_HIDDEN_SYS_Q_KEY] = hidden.sorted().joinToString(",")
            hiddenConfigSynced = persistChapterOverridesMapDual(prev, updatedMap, uid, prev.revision + 1L)
                .getOrDefault(false)
        }
        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching { db.collection("questions").document(questionId).delete().await() }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.deleteQuestionById(questionId)
            }
            remoteOk && hiddenConfigSynced
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun addAdminStudentDual(
        nis: String,
        fullName: String,
        gender: String,
        classLevel: ClassLevel,
        classRoom: String,
        email: String
    ): Result<Boolean> {
        val safeNis = nis.trim().take(30)
        val safeName = fullName.trim().take(80)
        val safeGender = if (gender.trim().uppercase().startsWith("P")) "P" else "L"
        val safeRoom = classRoom.trim().take(30)
        if (safeNis.isEmpty() || safeName.isEmpty() || safeRoom.isEmpty()) {
            return Result.failure(IllegalArgumentException("NIS, Nama Lengkap, dan Kelas wajib diisi."))
        }
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val nisHash = nisHashOf(safeNis)
        syncDao.findStudentByNisHash(nisHash)?.let { existing ->
            return updateAdminStudentDual(
                studentIdOrHash = existing.docId.ifBlank { existing.nisHash },
                nis = safeNis,
                fullName = safeName,
                gender = safeGender,
                classLevel = classLevel,
                classRoom = safeRoom,
                email = email
            )
        }
        val docRef = db.collection("students").document()
        val entity = SyncedStudentEntity(
            nisHash = nisHash,
            docId = docRef.id,
            nis = safeNis,
            fullName = safeName,
            gender = safeGender,
            classLevel = classLevel.code,
            classRoom = safeRoom,
            email = email.trim().take(120),
            createdBy = uid,
            createdAtMillis = System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertStudent(entity)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    val batch = db.batch()
                    batch.set(
                        docRef,
                        mapOf(
                            "nis" to safeNis,
                            "fullName" to safeName,
                            "gender" to safeGender,
                            "classLevel" to classLevel.code,
                            "classRoom" to safeRoom,
                            "email" to entity.email,
                            "createdBy" to uid,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    batch.set(
                        db.collection("student_directory").document(nisHash),
                        mapOf(
                            "nis" to safeNis,
                            "fullName" to safeName,
                            "gender" to safeGender,
                            "classLevel" to classLevel.code,
                            "classRoom" to safeRoom,
                            "email" to entity.email,
                            "updatedBy" to uid,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    batch.commit().await()
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertStudent(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun addAdminStudentsBatchDual(items: List<ParsedStudentInput>): Result<Pair<Int, Boolean>> {
        val valid = items.filter { it.nis.isNotBlank() && it.fullName.isNotBlank() && it.classRoom.isNotBlank() }
        if (valid.isEmpty()) return Result.failure(IllegalArgumentException("Tidak ada data murid valid untuk diimpor."))
        val uid = auth.currentUser?.uid ?: "offline_admin"
        val now = System.currentTimeMillis()
        val entities = valid.mapIndexed { idx, s ->
            val safeNis = s.nis.trim().take(30)
            val docRef = db.collection("students").document()
            SyncedStudentEntity(
                nisHash = nisHashOf(safeNis),
                docId = docRef.id,
                nis = safeNis,
                fullName = s.fullName.trim().take(80),
                gender = if (s.gender.trim().uppercase().startsWith("P")) "P" else "L",
                classLevel = s.classLevel.code,
                classRoom = s.classRoom.trim().take(30),
                email = s.email.trim().take(120),
                createdBy = uid,
                createdAtMillis = now + idx,
                syncStatus = SyncRecordStatus.PENDING_CREATE
            )
        }
        syncDao.upsertStudents(entities)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(6000L) {
                runCatching {
                    entities.chunked(200).forEach { chunk ->
                        val batch = db.batch()
                        chunk.forEach { entity ->
                            batch.set(
                                db.collection("students").document(entity.docId),
                                mapOf(
                                    "nis" to entity.nis,
                                    "fullName" to entity.fullName,
                                    "gender" to entity.gender,
                                    "classLevel" to entity.classLevel,
                                    "classRoom" to entity.classRoom,
                                    "email" to entity.email,
                                    "createdBy" to uid,
                                    "createdAt" to FieldValue.serverTimestamp(),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            )
                            batch.set(
                                db.collection("student_directory").document(entity.nisHash),
                                mapOf(
                                    "nis" to entity.nis,
                                    "fullName" to entity.fullName,
                                    "gender" to entity.gender,
                                    "classLevel" to entity.classLevel,
                                    "classRoom" to entity.classRoom,
                                    "email" to entity.email,
                                    "updatedBy" to uid,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            )
                        }
                        batch.commit().await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertStudents(entities.map { it.copy(syncStatus = SyncRecordStatus.SYNCED) })
            }
            remoteOk
        } else {
            false
        }
        return Result.success(entities.size to syncedOnline)
    }

    suspend fun updateAdminStudentDual(
        studentIdOrHash: String,
        nis: String,
        fullName: String,
        gender: String,
        classLevel: ClassLevel,
        classRoom: String,
        email: String
    ): Result<Boolean> {
        val safeId = studentIdOrHash.trim()
        val safeNis = nis.trim().take(30)
        val safeName = fullName.trim().take(80)
        val safeGender = if (gender.trim().uppercase().startsWith("P")) "P" else "L"
        val safeRoom = classRoom.trim().take(30)
        val safeEmail = email.trim().take(120)
        if (safeId.isEmpty() || safeNis.isEmpty() || safeName.isEmpty() || safeRoom.isEmpty()) {
            return Result.failure(IllegalArgumentException("NIS, Nama Lengkap, dan Kelas wajib diisi."))
        }
        val existing = syncDao.findStudentByDocId(safeId) ?: syncDao.findStudentByNisHash(safeId)
        val oldNisHash = existing?.nisHash
        val newNisHash = nisHashOf(safeNis)
        val docId = existing?.docId?.ifBlank { safeId } ?: safeId
        val uid = auth.currentUser?.uid ?: existing?.createdBy?.ifBlank { "offline_admin" } ?: "offline_admin"

        if (oldNisHash != null && oldNisHash != newNisHash) {
            syncDao.deleteStudentByNisHash(oldNisHash)
        }
        val entity = SyncedStudentEntity(
            nisHash = newNisHash,
            docId = docId,
            nis = safeNis,
            fullName = safeName,
            gender = safeGender,
            classLevel = classLevel.code,
            classRoom = safeRoom,
            email = safeEmail,
            createdBy = existing?.createdBy?.ifBlank { uid } ?: uid,
            createdAtMillis = existing?.createdAtMillis ?: System.currentTimeMillis(),
            syncStatus = SyncRecordStatus.PENDING_CREATE
        )
        syncDao.upsertStudent(entity)
        bumpLocalRevision()

        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(4000L) {
                runCatching {
                    val studentRef = db.collection("students").document(docId)
                    val newDirRef = db.collection("student_directory").document(newNisHash)
                    val updateFields = mapOf(
                        "nis" to safeNis,
                        "fullName" to safeName,
                        "gender" to safeGender,
                        "classLevel" to classLevel.code,
                        "classRoom" to safeRoom,
                        "email" to safeEmail,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    val dirFields = mapOf(
                        "nis" to safeNis,
                        "fullName" to safeName,
                        "gender" to safeGender,
                        "classLevel" to classLevel.code,
                        "classRoom" to safeRoom,
                        "email" to safeEmail,
                        "updatedBy" to uid,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    runCatching {
                        val batch = db.batch()
                        batch.update(studentRef, updateFields)
                        if (oldNisHash != null && oldNisHash != newNisHash) {
                            batch.delete(db.collection("student_directory").document(oldNisHash))
                        }
                        batch.set(newDirRef, dirFields)
                        batch.commit().await()
                    }.getOrElse {
                        val batch = db.batch()
                        batch.set(
                            studentRef,
                            updateFields + mapOf(
                                "createdBy" to uid,
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                        )
                        if (oldNisHash != null && oldNisHash != newNisHash) {
                            batch.delete(db.collection("student_directory").document(oldNisHash))
                        }
                        batch.set(newDirRef, dirFields)
                        batch.commit().await()
                    }
                }.isSuccess
            } == true
            if (remoteOk) {
                syncDao.upsertStudent(entity.copy(syncStatus = SyncRecordStatus.SYNCED))
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    suspend fun deleteAdminStudentDual(studentIdOrHash: String): Result<Boolean> {
        if (studentIdOrHash.isBlank()) return Result.failure(IllegalArgumentException("ID murid tidak valid."))
        val target = syncDao.findStudentByDocId(studentIdOrHash) ?: syncDao.findStudentByNisHash(studentIdOrHash)
        if (target != null) {
            syncDao.upsertStudent(target.copy(syncStatus = SyncRecordStatus.PENDING_DELETE))
            bumpLocalRevision()
        }
        val syncedOnline = if (auth.currentUser != null && isOnline()) {
            val remoteOk = withTimeoutOrNull(3500L) {
                runCatching {
                    val batch = db.batch()
                    val docId = target?.docId ?: studentIdOrHash
                    batch.delete(db.collection("students").document(docId))
                    if (target != null) {
                        batch.delete(db.collection("student_directory").document(target.nisHash))
                    }
                    batch.commit().await()
                }.isSuccess
            } == true
            if (remoteOk && target != null) {
                syncDao.deleteStudentByNisHash(target.nisHash)
            }
            remoteOk
        } else {
            false
        }
        return Result.success(syncedOnline)
    }

    // ======================== OFFLINE STUDENT SESSION & LEARNING STORAGE ========================

    suspend fun verifyNisOfflineFromRoom(userId: String, rawNis: String): Result<StudentSession> {
        val cleanNis = rawNis.trim().take(30)
        if (cleanNis.isEmpty()) return Result.failure(IllegalArgumentException("NIS wajib diisi."))
        val nisHash = nisHashOf(cleanNis)
        val found = syncDao.findStudentByNisHash(nisHash)
            ?: return Result.failure(
                IllegalArgumentException("NIS '$cleanNis' belum ada di data lokal. Sinkronkan ke Server Lokal Admin atau Cloud Online terlebih dahulu.")
            )
        val level = ClassLevel.fromCode(found.classLevel)
        val gender = found.gender.trim().ifBlank { "L" }
        val resolvedNis = found.nis.ifBlank { cleanNis }
        val prevSession = syncDao.getStudentSessionOnce(userId)
        val prevProg = syncDao.getUserProgressOnce(userId)
        val resolvedEmail = found.email.trim().ifBlank {
            prevSession?.takeIf { it.nis.equals(resolvedNis, ignoreCase = true) }?.email.orEmpty()
                .ifBlank { prevProg?.email.orEmpty() }
                .ifBlank {
                    auth.currentUser?.takeIf { it.uid == userId }?.email.orEmpty()
                }
        }.take(120)
        val resolvedPhoto = prevSession?.takeIf { it.nis.equals(resolvedNis, ignoreCase = true) }?.photoUri.orEmpty()
            .ifBlank { prevProg?.photoUri.orEmpty() }
            .take(500)

        syncDao.upsertStudentSession(
            OfflineStudentSessionEntity(
                userId = userId,
                role = StudentAccessMode.SISWA_AKTIF.firestoreValue,
                nis = resolvedNis,
                nisHash = nisHash,
                fullName = found.fullName,
                gender = gender,
                classLevel = level.code,
                classRoom = found.classRoom,
                email = resolvedEmail,
                photoUri = resolvedPhoto
            )
        )
        syncDao.upsertUserProgress(
            (prevProg ?: OfflineUserProgressEntity(userId = userId, displayName = found.fullName))
                .copy(
                    displayName = found.fullName,
                    email = resolvedEmail.ifBlank { prevProg?.email.orEmpty() },
                    photoUri = resolvedPhoto.ifBlank { prevProg?.photoUri.orEmpty() },
                    updatedAtMillis = System.currentTimeMillis()
                )
        )
        return Result.success(
            StudentSession(
                role = StudentAccessMode.SISWA_AKTIF,
                nis = resolvedNis,
                nisHash = nisHash,
                fullName = found.fullName,
                gender = gender,
                classLevel = level,
                classRoom = found.classRoom,
                email = resolvedEmail,
                photoUri = resolvedPhoto
            )
        )
    }

    suspend fun cacheVerifiedStudent(session: StudentSession, userId: String) {
        if (!session.isActiveStudent) return
        val gender = session.gender.trim().ifBlank { "L" }
        val existingStudent = syncDao.findStudentByNisHash(session.nisHash)
        val existingSession = syncDao.getStudentSessionOnce(userId)
        val existingProgress = syncDao.getUserProgressOnce(userId)

        val resolvedEmail = session.email.trim().ifBlank {
            existingStudent?.email.orEmpty().ifBlank {
                existingSession?.takeIf { it.nisHash == session.nisHash }?.email.orEmpty()
                    .ifBlank { existingProgress?.email.orEmpty() }
            }
        }.take(120)
        val resolvedPhoto = session.photoUri.trim().ifBlank {
            existingSession?.takeIf { it.nisHash == session.nisHash }?.photoUri.orEmpty()
                .ifBlank { existingProgress?.photoUri.orEmpty() }
        }.take(500)

        syncDao.upsertStudent(
            SyncedStudentEntity(
                nisHash = session.nisHash,
                docId = existingStudent?.docId?.ifBlank { session.nisHash } ?: session.nisHash,
                nis = session.nis,
                fullName = session.fullName,
                gender = gender,
                classLevel = session.classLevel.code,
                classRoom = session.classRoom,
                email = resolvedEmail,
                createdBy = existingStudent?.createdBy.orEmpty(),
                createdAtMillis = existingStudent?.createdAtMillis ?: System.currentTimeMillis(),
                syncStatus = existingStudent?.syncStatus ?: SyncRecordStatus.SYNCED
            )
        )
        syncDao.upsertStudentSession(
            OfflineStudentSessionEntity(
                userId = userId,
                role = StudentAccessMode.SISWA_AKTIF.firestoreValue,
                nis = session.nis,
                nisHash = session.nisHash,
                fullName = session.fullName,
                gender = gender,
                classLevel = session.classLevel.code,
                classRoom = session.classRoom,
                email = resolvedEmail,
                photoUri = resolvedPhoto
            )
        )
        syncDao.upsertUserProgress(
            (existingProgress ?: OfflineUserProgressEntity(userId = userId, displayName = session.fullName))
                .copy(
                    displayName = session.fullName,
                    email = resolvedEmail.ifBlank { existingProgress?.email.orEmpty() },
                    photoUri = resolvedPhoto.ifBlank { existingProgress?.photoUri.orEmpty() },
                    updatedAtMillis = System.currentTimeMillis()
                )
        )
    }

    suspend fun backfillAuthenticatedEmail(
        userId: String,
        displayName: String,
        rawEmail: String
    ) {
        val cleanEmail = rawEmail.trim().take(120)
        if (cleanEmail.isBlank()) return
        val now = System.currentTimeMillis()

        val prevProg = syncDao.getUserProgressOnce(userId)
        if (prevProg == null) {
            syncDao.upsertUserProgress(
                OfflineUserProgressEntity(
                    userId = userId,
                    displayName = displayName.trim().ifBlank { "Siswa Fisika" }.take(80),
                    email = cleanEmail,
                    updatedAtMillis = now
                )
            )
        } else if (prevProg.email.isBlank()) {
            syncDao.upsertUserProgress(
                prevProg.copy(email = cleanEmail, updatedAtMillis = now)
            )
        }

        val prevSess = syncDao.getStudentSessionOnce(userId)
        if (prevSess != null && prevSess.email.isBlank()) {
            syncDao.upsertStudentSession(
                prevSess.copy(email = cleanEmail, updatedAtMillis = now)
            )
        }
    }

    suspend fun saveStudentProfileOffline(
        userId: String,
        displayName: String,
        nisHash: String,
        email: String,
        photoUri: String
    ) {
        val cleanEmail = email.trim().take(120)
        val cleanPhoto = photoUri.trim().take(500)
        val now = System.currentTimeMillis()

        val prevProg = syncDao.getUserProgressOnce(userId)
        syncDao.upsertUserProgress(
            (prevProg ?: OfflineUserProgressEntity(
                userId = userId,
                displayName = displayName.trim().ifBlank { "Siswa Fisika" }.take(80)
            )).copy(
                email = cleanEmail,
                photoUri = cleanPhoto,
                updatedAtMillis = now
            )
        )

        val prevSess = syncDao.getStudentSessionOnce(userId)
        if (prevSess != null) {
            syncDao.upsertStudentSession(
                prevSess.copy(
                    email = cleanEmail,
                    photoUri = cleanPhoto,
                    updatedAtMillis = now
                )
            )
        }

        if (nisHash.isNotBlank() && cleanEmail.isNotBlank()) {
            syncDao.findStudentByNisHash(nisHash)?.let { student ->
                syncDao.upsertStudent(student.copy(email = cleanEmail))
            }
        }
    }

    suspend fun switchOfflineStudentToGuest(userId: String) {
        val prevSess = syncDao.getStudentSessionOnce(userId)
        val prevProg = syncDao.getUserProgressOnce(userId)
        syncDao.upsertStudentSession(
            OfflineStudentSessionEntity(
                userId = userId,
                role = StudentAccessMode.TAMU.firestoreValue,
                nis = "",
                nisHash = "",
                fullName = "",
                gender = "",
                classLevel = ClassLevel.X.code,
                classRoom = "",
                email = prevProg?.email ?: prevSess?.email.orEmpty(),
                photoUri = prevProg?.photoUri ?: prevSess?.photoUri.orEmpty()
            )
        )
    }

    suspend fun recordOfflineModuleCompleted(userId: String, displayName: String, moduleId: String, xpReward: Long = 30L) {
        val current = syncDao.getUserProgressOnce(userId) ?: OfflineUserProgressEntity(
            userId = userId,
            displayName = displayName
        )
        val completed = com.example.data.decodeStringList(current.completedModuleIdsJson).toMutableList()
        if (!completed.contains(moduleId) && completed.size < 100) {
            completed.add(moduleId)
            syncDao.upsertUserProgress(
                current.copy(
                    totalXp = (current.totalXp + xpReward).coerceAtMost(1_000_000L),
                    completedModuleIdsJson = encodeStringList(completed),
                    updatedAtMillis = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun toggleOfflineBookmark(userId: String, displayName: String, moduleId: String) {
        val current = syncDao.getUserProgressOnce(userId) ?: OfflineUserProgressEntity(
            userId = userId,
            displayName = displayName
        )
        val bookmarks = com.example.data.decodeStringList(current.bookmarkedModuleIdsJson).toMutableList()
        if (bookmarks.contains(moduleId)) {
            bookmarks.remove(moduleId)
        } else if (bookmarks.size < 100) {
            bookmarks.add(moduleId)
        }
        syncDao.upsertUserProgress(
            current.copy(
                bookmarkedModuleIdsJson = encodeStringList(bookmarks),
                updatedAtMillis = System.currentTimeMillis()
            )
        )
    }

    suspend fun saveOfflineAssessment(
        userId: String,
        displayName: String,
        mode: String,
        subjectId: String,
        moduleId: String,
        title: String,
        score: Long,
        correctCount: Long,
        totalQuestions: Long,
        durationSeconds: Long,
        passed: Boolean,
        weakTopics: List<String>,
        xpEarned: Long
    ) {
        syncDao.upsertAssessment(
            OfflineAssessmentEntity(
                id = UUID.randomUUID().toString(),
                userId = userId,
                mode = mode,
                subjectId = subjectId,
                moduleId = moduleId,
                title = title,
                score = score,
                correctCount = correctCount,
                totalQuestions = totalQuestions,
                durationSeconds = durationSeconds,
                passed = passed,
                weakTopicsJson = encodeStringList(weakTopics),
                createdAtMillis = System.currentTimeMillis(),
                syncStatus = SyncRecordStatus.PENDING_CREATE
            )
        )
        if (xpEarned > 0L) {
            val current = syncDao.getUserProgressOnce(userId) ?: OfflineUserProgressEntity(
                userId = userId,
                displayName = displayName
            )
            syncDao.upsertUserProgress(
                current.copy(
                    totalXp = (current.totalXp + xpEarned).coerceAtMost(1_000_000L),
                    updatedAtMillis = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun saveOfflineNote(userId: String, moduleId: String, moduleTitle: String, content: String) {
        syncDao.upsertNote(
            OfflineNoteEntity(
                id = "${userId}_$moduleId",
                userId = userId,
                moduleId = moduleId,
                moduleTitle = moduleTitle,
                content = content.trim().take(1000),
                updatedAtMillis = System.currentTimeMillis(),
                syncStatus = SyncRecordStatus.PENDING_CREATE
            )
        )
    }

    suspend fun deleteOfflineNote(userId: String, moduleId: String) {
        syncDao.deleteNoteById("${userId}_$moduleId")
    }
}
