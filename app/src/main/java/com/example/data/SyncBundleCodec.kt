package com.example.data

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

data class SyncBundle(
    val revision: Long,
    val generatedAtMillis: Long,
    val serverName: String,
    val config: SyncedConfigEntity,
    val materials: List<SyncedMaterialEntity>,
    val questions: List<SyncedQuestionEntity>,
    val students: List<SyncedStudentEntity>
)

private data class SyncBundleWire(
    val version: Int = 1,
    val revision: Long = 1L,
    val generatedAtMillis: Long = 0L,
    val serverName: String = "Server Lokal CerdasFisika",
    val config: ConfigWire? = null,
    val materials: List<MaterialWire> = emptyList(),
    val questions: List<QuestionWire> = emptyList(),
    val students: List<StudentWire> = emptyList()
)

private data class ConfigWire(
    val id: String = "quiz_exam",
    val ulanganQuestionCount: Long = 10L,
    val quizCardCount: Long = 30L,
    val examDurationMinutes: Long = 15L,
    val passingScore: Long = 75L,
    val shuffleQuestions: Boolean = true,
    val shuffleOptions: Boolean = false,
    val chapterOverrides: Map<String, String> = emptyMap(),
    val updatedBy: String = "",
    val revision: Long = 1L,
    val updatedAtMillis: Long = 0L
)

private data class MaterialWire(
    val id: String = "",
    val classLevel: String = "X",
    val chapterTitle: String = "",
    val subChapterTitle: String = "",
    val summary: String = "",
    val contentBody: String = "",
    val formula: String = "",
    val imageUri: String = "",
    val videoUri: String = "",
    val simulationUrl: String = "",
    val estimatedMinutes: Long = 8L,
    val createdBy: String = "",
    val createdAtMillis: Long = 0L
)

private data class QuestionWire(
    val id: String = "",
    val classLevel: String = "X",
    val chapterId: String = "umum",
    val subChapterId: String = "umum",
    val questionType: String = "PILIHAN_GANDA",
    val difficultyLevel: String = "MUDAH",
    val points: Long = 10L,
    val prompt: String = "",
    val imageUri: String = "",
    val options: List<String> = emptyList(),
    val correctIndices: List<Long> = emptyList(),
    val hint: String = "",
    val explanation: String = "",
    val createdBy: String = "",
    val createdAtMillis: Long = 0L
)

private data class StudentWire(
    val nisHash: String = "",
    val docId: String = "",
    val nis: String = "",
    val fullName: String = "",
    val gender: String = "L",
    val classLevel: String = "X",
    val classRoom: String = "-",
    val email: String = "",
    val createdAtMillis: Long = 0L
)

object SyncBundleCodec {
    private val moshi: Moshi by lazy {
        Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    }
    private val adapter by lazy { moshi.adapter(SyncBundleWire::class.java) }

    fun encode(bundle: SyncBundle): String {
        val wire = SyncBundleWire(
            version = 1,
            revision = bundle.revision,
            generatedAtMillis = bundle.generatedAtMillis,
            serverName = bundle.serverName,
            config = ConfigWire(
                id = bundle.config.id,
                ulanganQuestionCount = bundle.config.ulanganQuestionCount,
                quizCardCount = bundle.config.quizCardCount,
                examDurationMinutes = bundle.config.examDurationMinutes,
                passingScore = bundle.config.passingScore,
                shuffleQuestions = bundle.config.shuffleQuestions,
                shuffleOptions = bundle.config.shuffleOptions,
                chapterOverrides = decodeStringMap(bundle.config.chapterOverridesJson),
                updatedBy = bundle.config.updatedBy,
                revision = bundle.config.revision,
                updatedAtMillis = bundle.config.updatedAtMillis
            ),
            materials = bundle.materials.map { m ->
                MaterialWire(
                    id = m.id,
                    classLevel = m.classLevel,
                    chapterTitle = m.chapterTitle,
                    subChapterTitle = m.subChapterTitle,
                    summary = m.summary,
                    contentBody = m.contentBody,
                    formula = m.formula,
                    imageUri = m.imageUri,
                    videoUri = m.videoUri,
                    simulationUrl = m.simulationUrl,
                    estimatedMinutes = m.estimatedMinutes,
                    createdBy = m.createdBy,
                    createdAtMillis = m.createdAtMillis
                )
            },
            questions = bundle.questions.map { q ->
                QuestionWire(
                    id = q.id,
                    classLevel = q.classLevel,
                    chapterId = q.chapterId,
                    subChapterId = q.subChapterId,
                    questionType = q.questionType,
                    difficultyLevel = q.difficultyLevel,
                    points = q.points,
                    prompt = q.prompt,
                    imageUri = q.imageUri,
                    options = decodeStringList(q.optionsJson),
                    correctIndices = decodeLongList(q.correctIndicesJson),
                    hint = q.hint,
                    explanation = q.explanation,
                    createdBy = q.createdBy,
                    createdAtMillis = q.createdAtMillis
                )
            },
            students = bundle.students.map { s ->
                StudentWire(
                    nisHash = s.nisHash,
                    docId = s.docId,
                    nis = s.nis,
                    fullName = s.fullName,
                    gender = s.gender,
                    classLevel = s.classLevel,
                    classRoom = s.classRoom,
                    email = s.email,
                    createdAtMillis = s.createdAtMillis
                )
            }
        )
        return adapter.toJson(wire)
    }

    fun decode(jsonString: String): SyncBundle {
        val wire = adapter.fromJson(jsonString)
            ?: throw IllegalArgumentException("Payload sync tidak valid.")
        val revision = wire.revision.coerceAtLeast(1L)
        val generatedAt = if (wire.generatedAtMillis > 0L) wire.generatedAtMillis else System.currentTimeMillis()
        val serverName = wire.serverName.ifBlank { "Server Lokal CerdasFisika" }

        val cfg = wire.config
        val config = if (cfg != null) {
            SyncedConfigEntity(
                id = cfg.id.ifBlank { "quiz_exam" },
                ulanganQuestionCount = cfg.ulanganQuestionCount.coerceIn(1L, 50L),
                quizCardCount = cfg.quizCardCount.coerceIn(10L, 30L),
                examDurationMinutes = cfg.examDurationMinutes.coerceIn(5L, 120L),
                passingScore = cfg.passingScore.coerceIn(50L, 100L),
                shuffleQuestions = cfg.shuffleQuestions,
                shuffleOptions = cfg.shuffleOptions,
                chapterOverridesJson = encodeStringMap(cfg.chapterOverrides.filterValues { it.isNotBlank() }),
                updatedBy = cfg.updatedBy,
                revision = if (cfg.revision > 0L) cfg.revision else revision,
                updatedAtMillis = if (cfg.updatedAtMillis > 0L) cfg.updatedAtMillis else generatedAt,
                syncStatus = SyncRecordStatus.SYNCED
            )
        } else {
            SyncedConfigEntity(revision = revision, updatedAtMillis = generatedAt)
        }

        val materials = wire.materials.mapNotNull { m ->
            val id = m.id.trim()
            val chapter = m.chapterTitle.trim()
            val sub = m.subChapterTitle.trim()
            if (id.isEmpty() || chapter.isEmpty() || sub.isEmpty()) return@mapNotNull null
            SyncedMaterialEntity(
                id = id,
                classLevel = ClassLevel.fromCode(m.classLevel).code,
                chapterTitle = chapter,
                subChapterTitle = sub,
                summary = m.summary,
                contentBody = m.contentBody,
                formula = m.formula,
                imageUri = m.imageUri,
                videoUri = m.videoUri,
                simulationUrl = m.simulationUrl,
                estimatedMinutes = m.estimatedMinutes.coerceIn(1L, 120L),
                createdBy = m.createdBy,
                createdAtMillis = if (m.createdAtMillis > 0L) m.createdAtMillis else generatedAt,
                syncStatus = SyncRecordStatus.SYNCED
            )
        }

        val questions = wire.questions.mapNotNull { q ->
            val id = q.id.trim()
            val prompt = q.prompt.trim()
            val opts = q.options.map { it.trim() }.filter { it.isNotEmpty() }
            if (id.isEmpty() || prompt.isEmpty() || opts.size < 2 || q.correctIndices.isEmpty()) {
                return@mapNotNull null
            }
            SyncedQuestionEntity(
                id = id,
                classLevel = ClassLevel.fromCode(q.classLevel).code,
                chapterId = q.chapterId.ifBlank { "umum" },
                subChapterId = q.subChapterId.ifBlank { "umum" },
                questionType = QuestionType.fromString(q.questionType).firestoreValue,
                difficultyLevel = DifficultyLevel.fromString(q.difficultyLevel).firestoreValue,
                points = q.points.coerceIn(5L, 100L),
                prompt = prompt,
                imageUri = q.imageUri,
                optionsJson = encodeStringList(opts),
                correctIndicesJson = encodeLongList(q.correctIndices),
                hint = q.hint,
                explanation = q.explanation,
                createdBy = q.createdBy,
                createdAtMillis = if (q.createdAtMillis > 0L) q.createdAtMillis else generatedAt,
                syncStatus = SyncRecordStatus.SYNCED
            )
        }

        val students = wire.students.mapNotNull { s ->
            val nis = s.nis.trim()
            val nisHash = s.nisHash.trim()
            val fullName = s.fullName.trim()
            if (nisHash.isEmpty() || fullName.isEmpty()) return@mapNotNull null
            SyncedStudentEntity(
                nisHash = nisHash,
                docId = s.docId.trim().ifBlank { nisHash },
                nis = nis,
                fullName = fullName,
                gender = s.gender.trim().ifBlank { "L" },
                classLevel = ClassLevel.fromCode(s.classLevel).code,
                classRoom = s.classRoom.trim().ifBlank { "-" },
                email = s.email,
                createdAtMillis = if (s.createdAtMillis > 0L) s.createdAtMillis else generatedAt,
                syncStatus = SyncRecordStatus.SYNCED
            )
        }

        return SyncBundle(
            revision = revision,
            generatedAtMillis = generatedAt,
            serverName = serverName,
            config = config,
            materials = materials,
            questions = questions,
            students = students
        )
    }
}
