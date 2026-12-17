package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.flow.Flow

object SyncRecordStatus {
    const val SYNCED = "SYNCED"
    const val PENDING_CREATE = "PENDING_CREATE"
    const val PENDING_DELETE = "PENDING_DELETE"
}

@Entity(tableName = "synced_config")
data class SyncedConfigEntity(
    @PrimaryKey val id: String = "quiz_exam",
    val ulanganQuestionCount: Long = 10L,
    val quizCardCount: Long = 30L,
    val examDurationMinutes: Long = 15L,
    val passingScore: Long = 75L,
    val shuffleQuestions: Boolean = true,
    val shuffleOptions: Boolean = false,
    val chapterOverridesJson: String = "{}",
    val updatedBy: String = "",
    val revision: Long = 1L,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncRecordStatus.SYNCED
) {
    fun toQuizExamConfig(): QuizExamConfig = QuizExamConfig(
        id = id,
        ulanganQuestionCount = ulanganQuestionCount,
        quizCardCount = quizCardCount,
        examDurationMinutes = examDurationMinutes,
        passingScore = passingScore,
        shuffleQuestions = shuffleQuestions,
        shuffleOptions = shuffleOptions,
        chapterTitleOverrides = decodeStringMap(chapterOverridesJson),
        updatedBy = updatedBy
    )
}

@Entity(tableName = "synced_materials")
data class SyncedMaterialEntity(
    @PrimaryKey val id: String,
    val classLevel: String,
    val chapterTitle: String,
    val subChapterTitle: String,
    val summary: String,
    val contentBody: String,
    val formula: String,
    val imageUri: String,
    val videoUri: String,
    val simulationUrl: String,
    val estimatedMinutes: Long,
    val createdBy: String = "",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncRecordStatus.SYNCED
) {
    fun toPhysicsMaterialDoc(): PhysicsMaterialDoc = PhysicsMaterialDoc(
        id = id,
        classLevel = classLevel,
        chapterTitle = chapterTitle,
        subChapterTitle = subChapterTitle,
        summary = summary,
        contentBody = contentBody,
        formula = formula,
        imageUri = imageUri,
        videoUri = videoUri,
        simulationUrl = simulationUrl,
        estimatedMinutes = estimatedMinutes,
        createdBy = createdBy
    )
}

@Entity(tableName = "synced_questions")
data class SyncedQuestionEntity(
    @PrimaryKey val id: String,
    val classLevel: String,
    val chapterId: String,
    val subChapterId: String,
    val questionType: String,
    val difficultyLevel: String,
    val points: Long,
    val prompt: String,
    val imageUri: String,
    val optionsJson: String,
    val correctIndicesJson: String,
    val hint: String,
    val explanation: String,
    val createdBy: String = "",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncRecordStatus.SYNCED
) {
    fun toPhysicsQuestionDoc(): PhysicsQuestionDoc = PhysicsQuestionDoc(
        id = id,
        classLevel = classLevel,
        chapterId = chapterId,
        subChapterId = subChapterId,
        questionType = questionType,
        difficultyLevel = difficultyLevel,
        points = points,
        prompt = prompt,
        imageUri = imageUri,
        options = decodeStringList(optionsJson),
        correctIndices = decodeLongList(correctIndicesJson),
        hint = hint,
        explanation = explanation,
        createdBy = createdBy
    )
}

@Entity(tableName = "synced_students")
data class SyncedStudentEntity(
    @PrimaryKey val nisHash: String,
    val docId: String,
    val nis: String,
    val fullName: String,
    val gender: String,
    val classLevel: String,
    val classRoom: String,
    val email: String = "",
    val createdBy: String = "",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncRecordStatus.SYNCED
) {
    fun toStudentRecord(): StudentRecord = StudentRecord(
        id = docId.ifBlank { nisHash },
        nis = nis,
        fullName = fullName,
        gender = gender,
        classLevel = classLevel,
        classRoom = classRoom,
        email = email,
        createdBy = createdBy
    )
}

@Entity(tableName = "offline_user_progress")
data class OfflineUserProgressEntity(
    @PrimaryKey val userId: String,
    val displayName: String,
    val email: String = "",
    val photoUri: String = "",
    val totalXp: Long = 0L,
    val completedModuleIdsJson: String = "[]",
    val bookmarkedModuleIdsJson: String = "[]",
    val updatedAtMillis: Long = System.currentTimeMillis()
) {
    fun toUserProgress(): UserProgress = UserProgress(
        id = userId,
        userId = userId,
        displayName = displayName,
        email = email,
        photoUri = photoUri,
        totalXp = totalXp,
        completedModuleIds = decodeStringList(completedModuleIdsJson),
        bookmarkedModuleIds = decodeStringList(bookmarkedModuleIdsJson)
    )
}

@Entity(tableName = "offline_assessments")
data class OfflineAssessmentEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val mode: String,
    val subjectId: String,
    val moduleId: String,
    val title: String,
    val score: Long,
    val correctCount: Long,
    val totalQuestions: Long,
    val durationSeconds: Long,
    val passed: Boolean,
    val weakTopicsJson: String,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncRecordStatus.SYNCED
) {
    fun toAssessmentAttempt(): AssessmentAttempt = AssessmentAttempt(
        id = id,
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
        weakTopics = decodeStringList(weakTopicsJson)
    )
}

@Entity(tableName = "offline_notes")
data class OfflineNoteEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val moduleId: String,
    val moduleTitle: String,
    val content: String,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: String = SyncRecordStatus.SYNCED
) {
    fun toStudyNote(): StudyNote = StudyNote(
        id = moduleId,
        userId = userId,
        moduleId = moduleId,
        moduleTitle = moduleTitle,
        content = content
    )
}

@Entity(tableName = "offline_student_session")
data class OfflineStudentSessionEntity(
    @PrimaryKey val userId: String,
    val role: String,
    val nis: String,
    val nisHash: String,
    val fullName: String,
    val gender: String = "",
    val classLevel: String,
    val classRoom: String,
    val email: String = "",
    val photoUri: String = "",
    val updatedAtMillis: Long = System.currentTimeMillis()
) {
    fun toStudentSession(): StudentSession = StudentSession(
        role = StudentAccessMode.fromString(role),
        nis = nis,
        nisHash = nisHash,
        fullName = fullName,
        gender = gender,
        classLevel = ClassLevel.fromCode(classLevel),
        classRoom = classRoom,
        email = email,
        photoUri = photoUri
    )
}

@Dao
interface SyncDao {
    // Config
    @Query("SELECT * FROM synced_config WHERE id = 'quiz_exam' LIMIT 1")
    fun observeConfig(): Flow<SyncedConfigEntity?>

    @Query("SELECT * FROM synced_config WHERE id = 'quiz_exam' LIMIT 1")
    suspend fun getConfigOnce(): SyncedConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConfig(config: SyncedConfigEntity)

    // Materials
    @Query("SELECT * FROM synced_materials WHERE syncStatus != 'PENDING_DELETE' ORDER BY createdAtMillis DESC")
    fun observeActiveMaterials(): Flow<List<SyncedMaterialEntity>>

    @Query("SELECT * FROM synced_materials WHERE syncStatus != 'PENDING_DELETE' ORDER BY createdAtMillis DESC")
    suspend fun getActiveMaterialsOnce(): List<SyncedMaterialEntity>

    @Query("SELECT * FROM synced_materials WHERE syncStatus != 'SYNCED'")
    suspend fun getPendingMaterials(): List<SyncedMaterialEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMaterial(material: SyncedMaterialEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMaterials(materials: List<SyncedMaterialEntity>)

    @Query("DELETE FROM synced_materials WHERE id = :id")
    suspend fun deleteMaterialById(id: String)

    @Query("DELETE FROM synced_materials WHERE syncStatus = 'SYNCED'")
    suspend fun clearSyncedMaterials()

    // Questions
    @Query("SELECT * FROM synced_questions WHERE syncStatus != 'PENDING_DELETE' ORDER BY createdAtMillis DESC")
    fun observeActiveQuestions(): Flow<List<SyncedQuestionEntity>>

    @Query("SELECT * FROM synced_questions WHERE syncStatus != 'PENDING_DELETE' ORDER BY createdAtMillis DESC")
    suspend fun getActiveQuestionsOnce(): List<SyncedQuestionEntity>

    @Query("SELECT * FROM synced_questions WHERE syncStatus != 'SYNCED'")
    suspend fun getPendingQuestions(): List<SyncedQuestionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertQuestion(question: SyncedQuestionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertQuestions(questions: List<SyncedQuestionEntity>)

    @Query("DELETE FROM synced_questions WHERE id = :id")
    suspend fun deleteQuestionById(id: String)

    @Query("DELETE FROM synced_questions WHERE syncStatus = 'SYNCED'")
    suspend fun clearSyncedQuestions()

    // Students directory
    @Query("SELECT * FROM synced_students WHERE syncStatus != 'PENDING_DELETE' ORDER BY createdAtMillis DESC")
    fun observeActiveStudents(): Flow<List<SyncedStudentEntity>>

    @Query("SELECT * FROM synced_students WHERE syncStatus != 'PENDING_DELETE' ORDER BY createdAtMillis DESC")
    suspend fun getActiveStudentsOnce(): List<SyncedStudentEntity>

    @Query("SELECT * FROM synced_students WHERE syncStatus != 'SYNCED'")
    suspend fun getPendingStudents(): List<SyncedStudentEntity>

    @Query("SELECT * FROM synced_students WHERE nisHash = :nisHash AND syncStatus != 'PENDING_DELETE' LIMIT 1")
    suspend fun findStudentByNisHash(nisHash: String): SyncedStudentEntity?

    @Query("SELECT * FROM synced_students WHERE docId = :docId LIMIT 1")
    suspend fun findStudentByDocId(docId: String): SyncedStudentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStudent(student: SyncedStudentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStudents(students: List<SyncedStudentEntity>)

    @Query("DELETE FROM synced_students WHERE nisHash = :nisHash")
    suspend fun deleteStudentByNisHash(nisHash: String)

    @Query("DELETE FROM synced_students WHERE syncStatus = 'SYNCED'")
    suspend fun clearSyncedStudents()

    @Query(
        "SELECT " +
            "(SELECT COUNT(*) FROM synced_config WHERE syncStatus != 'SYNCED') + " +
            "(SELECT COUNT(*) FROM synced_materials WHERE syncStatus != 'SYNCED') + " +
            "(SELECT COUNT(*) FROM synced_questions WHERE syncStatus != 'SYNCED') + " +
            "(SELECT COUNT(*) FROM synced_students WHERE syncStatus != 'SYNCED')"
    )
    fun observePendingAdminUploadCount(): Flow<Int>

    @Transaction
    suspend fun applyRemoteSnapshot(
        config: SyncedConfigEntity,
        materials: List<SyncedMaterialEntity>,
        questions: List<SyncedQuestionEntity>,
        students: List<SyncedStudentEntity>?,
        keepPendingAdminChanges: Boolean
    ) {
        if (!keepPendingAdminChanges) {
            upsertConfig(config)
            clearSyncedMaterials()
            upsertMaterials(materials)
            clearSyncedQuestions()
            upsertQuestions(questions)
            if (students != null) {
                clearSyncedStudents()
                upsertStudents(students)
            }
        } else {
            val currentCfg = getConfigOnce()
            if (currentCfg == null || currentCfg.syncStatus == SyncRecordStatus.SYNCED) {
                upsertConfig(config)
            }
            val pendingMaterialIds = getPendingMaterials().map { it.id }.toSet()
            clearSyncedMaterials()
            upsertMaterials(materials.filter { it.id !in pendingMaterialIds })

            val pendingQuestionIds = getPendingQuestions().map { it.id }.toSet()
            clearSyncedQuestions()
            upsertQuestions(questions.filter { it.id !in pendingQuestionIds })

            if (students != null) {
                val pendingHashes = getPendingStudents().map { it.nisHash }.toSet()
                clearSyncedStudents()
                upsertStudents(students.filter { it.nisHash !in pendingHashes })
            }
        }
    }

    // Offline Student Session / Progress / Assessments / Notes
    @Query("SELECT * FROM offline_student_session WHERE userId = :userId LIMIT 1")
    fun observeStudentSession(userId: String): Flow<OfflineStudentSessionEntity?>

    @Query("SELECT * FROM offline_student_session WHERE userId = :userId LIMIT 1")
    suspend fun getStudentSessionOnce(userId: String): OfflineStudentSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStudentSession(session: OfflineStudentSessionEntity)

    @Query("SELECT * FROM offline_user_progress WHERE userId = :userId LIMIT 1")
    fun observeUserProgress(userId: String): Flow<OfflineUserProgressEntity?>

    @Query("SELECT * FROM offline_user_progress WHERE userId = :userId LIMIT 1")
    suspend fun getUserProgressOnce(userId: String): OfflineUserProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUserProgress(progress: OfflineUserProgressEntity)

    @Query("SELECT * FROM offline_assessments WHERE userId = :userId ORDER BY createdAtMillis DESC")
    fun observeAssessments(userId: String): Flow<List<OfflineAssessmentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAssessment(attempt: OfflineAssessmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAssessments(attempts: List<OfflineAssessmentEntity>)

    @Query("SELECT * FROM offline_notes WHERE userId = :userId AND syncStatus != 'PENDING_DELETE' ORDER BY updatedAtMillis DESC")
    fun observeNotes(userId: String): Flow<List<OfflineNoteEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertNote(note: OfflineNoteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertNotes(notes: List<OfflineNoteEntity>)

    @Query("DELETE FROM offline_notes WHERE id = :id")
    suspend fun deleteNoteById(id: String)
}

@Database(
    entities = [
        SyncedConfigEntity::class,
        SyncedMaterialEntity::class,
        SyncedQuestionEntity::class,
        SyncedStudentEntity::class,
        OfflineUserProgressEntity::class,
        OfflineAssessmentEntity::class,
        OfflineNoteEntity::class,
        OfflineStudentSessionEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncDao(): SyncDao

    companion object {
        @Volatile
        private var INSTANCE: SyncDatabase? = null

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE offline_user_progress ADD COLUMN email TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE offline_user_progress ADD COLUMN photoUri TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE offline_student_session ADD COLUMN email TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE offline_student_session ADD COLUMN photoUri TEXT NOT NULL DEFAULT ''")
            }
        }

        fun getInstance(context: Context): SyncDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncDatabase::class.java,
                    "cerdasbelajar_sync.db"
                )
                    .addMigrations(MIGRATION_3_4)
                    .fallbackToDestructiveMigration(true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

private val syncMoshi: Moshi by lazy {
    Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
}

private val stringListAdapter by lazy {
    syncMoshi.adapter<List<String>>(
        Types.newParameterizedType(List::class.java, String::class.java)
    )
}

private val longListAdapter by lazy {
    syncMoshi.adapter<List<Long>>(
        Types.newParameterizedType(List::class.java, java.lang.Long::class.java)
    )
}

fun encodeStringList(items: List<String>): String =
    stringListAdapter.toJson(items)

fun decodeStringList(raw: String): List<String> = try {
    if (raw.isBlank()) emptyList()
    else stringListAdapter.fromJson(raw).orEmpty().filter { it.isNotEmpty() }
} catch (_: Exception) {
    emptyList()
}

fun encodeLongList(items: List<Long>): String =
    longListAdapter.toJson(items)

fun decodeLongList(raw: String): List<Long> = try {
    if (raw.isBlank()) emptyList()
    else longListAdapter.fromJson(raw).orEmpty()
} catch (_: Exception) {
    emptyList()
}

private val stringMapAdapter by lazy {
    syncMoshi.adapter<Map<String, String>>(
        Types.newParameterizedType(Map::class.java, String::class.java, String::class.java)
    )
}

fun encodeStringMap(map: Map<String, String>): String =
    stringMapAdapter.toJson(map)

fun decodeStringMap(raw: String): Map<String, String> = try {
    if (raw.isBlank()) emptyMap()
    else stringMapAdapter.fromJson(raw).orEmpty().filterValues { it.isNotBlank() }
} catch (_: Exception) {
    emptyMap()
}
