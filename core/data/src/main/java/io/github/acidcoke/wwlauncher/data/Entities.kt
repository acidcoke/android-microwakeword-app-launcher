package io.github.acidcoke.wwlauncher.data

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

enum class ModelSource {
    /** Shipped in assets/wakeword. */
    BUNDLED,

    /** Installed by the user (plan §13). */
    CUSTOM,

    /** Used by the app itself, hidden from the list and never bound to an app ("stop"). */
    INTERNAL,
}

/** Always DIRECT in v1; the column exists so command mode needs no destructive migration (plan §6.1). */
enum class WakeWordMode { DIRECT, COMMAND }

@Entity(tableName = "wake_words")
data class WakeWordEntity(
    @PrimaryKey val id: String,
    /** Display name (user-editable). */
    val name: String,
    /** The phrase from the manifest ("Okay Nabu"). */
    val phrase: String,
    val source: ModelSource,
    /** `asset:wakeword/x.tflite` for bundled models, an absolute path for custom ones. */
    val modelPath: String,
    val manifestJson: String,
    val cutoff: Float,
    val windowSize: Int,
    val cooldownMs: Int = 2000,
    val enabled: Boolean = false,
    val mode: WakeWordMode = WakeWordMode.DIRECT,
    /** How the phrase is spelled for the speech recogniser ("okay nah boo"), plan §7.4. */
    val spokenAs: String? = null,
    /** Second check with Kaldi for this wake word (only if verification is on globally). */
    val verifyEnabled: Boolean = true,
    /** Optional cutoff used while media is playing (plan §14.2). */
    val mediaCutoff: Float? = null,
    val author: String? = null,
    /** Comma-separated trained languages from the manifest. */
    val languages: String = "",
    val modelVersion: Int = 1,
    val sortOrder: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "bindings",
    indices = [Index(value = ["wakeWordId"], unique = true), Index("packageName")],
    foreignKeys = [
        ForeignKey(entity = WakeWordEntity::class, parentColumns = ["id"], childColumns = ["wakeWordId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class BindingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Exactly one app per wake word; one app may appear in many bindings (plan §6.1). */
    val wakeWordId: String,
    val packageName: String,
    val activityName: String? = null,
    val label: String,
    /** Set when the app was uninstalled; the binding stays so the user sees what broke. */
    val missing: Boolean = false,
)

data class WakeWordWithBinding(
    @Embedded val wakeWord: WakeWordEntity,
    @Relation(parentColumn = "id", entityColumn = "wakeWordId")
    val binding: BindingEntity?,
)

enum class DetectionOutcome {
    LAUNCHED,
    NO_BINDING,
    APP_MISSING,
    LAUNCH_FAILED,
    /** Suppressed by the DTW reject set. */
    REJECTED_REJECT_SET,
    /** Suppressed by the Kaldi phrase check. */
    REJECTED_VERIFIER,
    /** Ignored because accessibility speech (TalkBack) was playing. */
    IGNORED_ACCESSIBILITY_SPEECH,
    /** Undone with "Stop", "Not me" or the undo action: a false positive. */
    FLAGGED,
    /** The internal "Stop" model fired. */
    STOP,
}

@Entity(tableName = "detections", indices = [Index("wakeWordId"), Index("ts")])
data class DetectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val wakeWordId: String,
    val ts: Long,
    /** Sliding-window mean when it fired. */
    val score: Float,
    /** Highest single probability in that window. */
    val peakScore: Float,
    val cutoff: Float,
    val clipPath: String? = null,
    val featurePath: String? = null,
    val outcome: DetectionOutcome,
    val launchedPackage: String? = null,
    val micDeviceType: String? = null,
    val mediaPlaying: Boolean = false,
    val aecOn: Boolean = false,
    /** Kept as a positive training sample (not auto-deleted). */
    val pinned: Boolean = false,
    val modelVersion: Int = 1,
    /** Comma-separated probability trace around the detection (for the history graph). */
    val trace: String? = null,
    val detail: String? = null,
)

enum class FalsePositiveSource { CAPTURED, RECORDED, IMPORTED, TYPED }

@Entity(tableName = "false_positives", indices = [Index("detectionId")])
data class FalsePositiveEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val source: FalsePositiveSource,
    val detectionId: Long? = null,
    val audioPath: String? = null,
    /** Reject-set features (FeatureMatrix file) for audio entries. */
    val featurePath: String? = null,
    /** Typed phrase (Kaldi check, plan §7.4). */
    val text: String? = null,
    val language: String? = null,
    val enabled: Boolean = true,
    /** Applies to every wake word (the global list). */
    val appliesToAll: Boolean = false,
    /** DTW distance threshold, calibrated against true positives when added. */
    val threshold: Float = 0f,
    val ts: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "false_positive_wake_words",
    primaryKeys = ["falsePositiveId", "wakeWordId"],
    indices = [Index("wakeWordId")],
    foreignKeys = [
        ForeignKey(entity = FalsePositiveEntity::class, parentColumns = ["id"], childColumns = ["falsePositiveId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = WakeWordEntity::class, parentColumns = ["id"], childColumns = ["wakeWordId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class FalsePositiveWakeWordEntity(val falsePositiveId: Long, val wakeWordId: String)

data class FalsePositiveWithTargets(
    @Embedded val entry: FalsePositiveEntity,
    @Relation(parentColumn = "id", entityColumn = "falsePositiveId")
    val targets: List<FalsePositiveWakeWordEntity>,
) {
    val wakeWordIds: Set<String>? get() = if (entry.appliesToAll) null else targets.map { it.wakeWordId }.toSet()
}

@Entity(tableName = "kaldi_models")
data class KaldiModelEntity(
    @PrimaryKey val language: String,
    val path: String,
    val version: String,
    val sizeBytes: Long,
    val installedAt: Long = System.currentTimeMillis(),
)
