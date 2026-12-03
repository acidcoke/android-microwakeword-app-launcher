package io.github.acidcoke.wwlauncher.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        WakeWordEntity::class,
        BindingEntity::class,
        DetectionEntity::class,
        FalsePositiveEntity::class,
        FalsePositiveWakeWordEntity::class,
        KaldiModelEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun wakeWords(): WakeWordDao
    abstract fun bindings(): BindingDao
    abstract fun detections(): DetectionDao
    abstract fun falsePositives(): FalsePositiveDao
    abstract fun kaldiModels(): KaldiModelDao

    companion object {
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "wakeword-launcher.db").build()

        fun inMemory(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, AppDatabase::class.java).allowMainThreadQueries().build()
    }
}
