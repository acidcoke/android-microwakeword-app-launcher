package io.github.acidcoke.wwlauncher.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface WakeWordDao {
    @Transaction
    @Query("SELECT * FROM wake_words WHERE source != 'INTERNAL' ORDER BY sortOrder, name")
    fun observeVisible(): Flow<List<WakeWordWithBinding>>

    @Transaction
    @Query("SELECT * FROM wake_words ORDER BY sortOrder, name")
    suspend fun allWithBindings(): List<WakeWordWithBinding>

    @Query("SELECT * FROM wake_words")
    fun observeAll(): Flow<List<WakeWordEntity>>

    @Query("SELECT * FROM wake_words WHERE id = :id")
    suspend fun get(id: String): WakeWordEntity?

    @Transaction
    @Query("SELECT * FROM wake_words WHERE id = :id")
    fun observe(id: String): Flow<WakeWordWithBinding?>

    @Query("SELECT * FROM wake_words WHERE phrase = :phrase AND source = 'CUSTOM' LIMIT 1")
    suspend fun findCustomByPhrase(phrase: String): WakeWordEntity?

    @Upsert
    suspend fun upsert(wakeWord: WakeWordEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(wakeWord: WakeWordEntity): Long

    @Update
    suspend fun update(wakeWord: WakeWordEntity)

    @Query("UPDATE wake_words SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE wake_words SET cutoff = :cutoff, windowSize = :windowSize WHERE id = :id")
    suspend fun setSensitivity(id: String, cutoff: Float, windowSize: Int)

    @Query("UPDATE wake_words SET name = :name WHERE id = :id")
    suspend fun rename(id: String, name: String)

    @Query("DELETE FROM wake_words WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface BindingDao {
    @Query("SELECT * FROM bindings WHERE wakeWordId = :wakeWordId")
    suspend fun forWakeWord(wakeWordId: String): BindingEntity?

    @Query("SELECT * FROM bindings")
    fun observeAll(): Flow<List<BindingEntity>>

    @Query("SELECT * FROM bindings WHERE packageName = :packageName")
    suspend fun forPackage(packageName: String): List<BindingEntity>

    @Query("DELETE FROM bindings WHERE wakeWordId = :wakeWordId")
    suspend fun deleteForWakeWord(wakeWordId: String)

    @Insert
    suspend fun insert(binding: BindingEntity): Long

    /** Replaces the wake word's binding (one app per wake word). */
    @Transaction
    suspend fun bind(binding: BindingEntity) {
        deleteForWakeWord(binding.wakeWordId)
        insert(binding.copy(id = 0))
    }

    @Query("UPDATE bindings SET missing = :missing WHERE packageName = :packageName")
    suspend fun setMissing(packageName: String, missing: Boolean)
}

@Dao
interface DetectionDao {
    @Insert
    suspend fun insert(detection: DetectionEntity): Long

    @Update
    suspend fun update(detection: DetectionEntity)

    @Query("SELECT * FROM detections WHERE id = :id")
    suspend fun get(id: Long): DetectionEntity?

    @Query("SELECT * FROM detections ORDER BY ts DESC LIMIT :limit")
    fun observeRecent(limit: Int = 300): Flow<List<DetectionEntity>>

    @Query("UPDATE detections SET outcome = :outcome WHERE id = :id")
    suspend fun setOutcome(id: Long, outcome: DetectionOutcome)

    @Query("UPDATE detections SET pinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: Long, pinned: Boolean)

    @Query("UPDATE detections SET clipPath = :clipPath, featurePath = :featurePath WHERE id = :id")
    suspend fun setFiles(id: Long, clipPath: String?, featurePath: String?)

    /** True positives: launched (or a "Stop" that acted) and never undone, or pinned. */
    @Query("SELECT * FROM detections WHERE wakeWordId = :wakeWordId AND featurePath IS NOT NULL AND (pinned = 1 OR outcome IN ('LAUNCHED', 'STOP')) ORDER BY ts DESC LIMIT :limit")
    suspend fun truePositives(wakeWordId: String, limit: Int = 50): List<DetectionEntity>

    /** The latest flagged detection of another wake word in [after, before): the launch a "Stop" cancelled. */
    @Query("SELECT * FROM detections WHERE wakeWordId != :stopId AND outcome = 'FLAGGED' AND ts >= :after AND ts < :before ORDER BY ts DESC LIMIT 1")
    suspend fun flaggedBetween(stopId: String, after: Long, before: Long): DetectionEntity?

    @Query("SELECT * FROM detections WHERE clipPath IS NOT NULL ORDER BY ts")
    suspend fun withClips(): List<DetectionEntity>

    /** Ordinary detections older than [before]; flagged and pinned ones are kept (plan §7.3). */
    @Query("SELECT * FROM detections WHERE ts < :before AND pinned = 0 AND outcome != 'FLAGGED'")
    suspend fun expired(before: Long): List<DetectionEntity>

    @Query("SELECT COUNT(*) FROM detections WHERE wakeWordId = :wakeWordId AND outcome = 'FLAGGED' AND ts >= :since")
    suspend fun flaggedSince(wakeWordId: String, since: Long): Int

    @Delete
    suspend fun delete(detections: List<DetectionEntity>)

    @Query("DELETE FROM detections")
    suspend fun deleteAll()
}

@Dao
interface FalsePositiveDao {
    @Transaction
    @Query("SELECT * FROM false_positives ORDER BY ts DESC")
    fun observeAll(): Flow<List<FalsePositiveWithTargets>>

    @Transaction
    @Query("SELECT * FROM false_positives ORDER BY ts DESC")
    suspend fun all(): List<FalsePositiveWithTargets>

    @Transaction
    @Query("SELECT * FROM false_positives WHERE id = :id")
    suspend fun get(id: Long): FalsePositiveWithTargets?

    @Insert
    suspend fun insert(entry: FalsePositiveEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTargets(targets: List<FalsePositiveWakeWordEntity>)

    @Query("DELETE FROM false_positive_wake_words WHERE falsePositiveId = :id")
    suspend fun clearTargets(id: Long)

    @Transaction
    suspend fun insertWithTargets(entry: FalsePositiveEntity, wakeWordIds: Set<String>?): Long {
        val id = insert(entry.copy(appliesToAll = wakeWordIds == null))
        if (wakeWordIds != null) insertTargets(wakeWordIds.map { FalsePositiveWakeWordEntity(id, it) })
        return id
    }

    @Transaction
    suspend fun setTargets(id: Long, wakeWordIds: Set<String>?) {
        clearTargets(id)
        setAppliesToAll(id, wakeWordIds == null)
        if (wakeWordIds != null) insertTargets(wakeWordIds.map { FalsePositiveWakeWordEntity(id, it) })
    }

    @Query("UPDATE false_positives SET appliesToAll = :all WHERE id = :id")
    suspend fun setAppliesToAll(id: Long, all: Boolean)

    @Query("UPDATE false_positives SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("UPDATE false_positives SET label = :label WHERE id = :id")
    suspend fun rename(id: Long, label: String)

    @Query("DELETE FROM false_positives WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE false_positives SET audioPath = :audioPath, featurePath = :featurePath WHERE id = :id")
    suspend fun setFiles(id: Long, audioPath: String?, featurePath: String?)

    @Query("UPDATE false_positives SET audioPath = NULL")
    suspend fun clearAudioPaths()

    @Query("SELECT * FROM false_positives WHERE detectionId = :detectionId LIMIT 1")
    suspend fun forDetection(detectionId: Long): FalsePositiveEntity?
}

@Dao
interface KaldiModelDao {
    @Query("SELECT * FROM kaldi_models")
    fun observeAll(): Flow<List<KaldiModelEntity>>

    @Query("SELECT * FROM kaldi_models WHERE language = :language")
    suspend fun get(language: String): KaldiModelEntity?

    @Upsert
    suspend fun upsert(model: KaldiModelEntity)

    @Query("DELETE FROM kaldi_models WHERE language = :language")
    suspend fun delete(language: String)
}
