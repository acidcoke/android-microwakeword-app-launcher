package io.github.acidcoke.wwlauncher.data

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabaseTest {
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = AppDatabase.inMemory(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() = db.close()

    private fun word(id: String, source: ModelSource = ModelSource.BUNDLED) =
        WakeWordEntity(id = id, name = id, phrase = id, source = source, modelPath = "asset:$id", manifestJson = "{}", cutoff = 0.9f, windowSize = 5)

    @Test
    fun oneAppPerWakeWordManyWakeWordsPerApp() = runTest {
        listOf("okay_nabu", "hey_mycroft", "hey_jarvis").forEach { db.wakeWords().upsert(word(it)) }
        db.bindings().bind(BindingEntity(wakeWordId = "okay_nabu", packageName = "com.spotify.music", label = "Spotify"))
        db.bindings().bind(BindingEntity(wakeWordId = "hey_mycroft", packageName = "com.spotify.music", label = "Spotify"))
        db.bindings().bind(BindingEntity(wakeWordId = "hey_jarvis", packageName = "com.spotify.music", label = "Spotify"))
        // Rebinding replaces the old binding.
        db.bindings().bind(BindingEntity(wakeWordId = "hey_jarvis", packageName = "com.google.android.apps.maps", label = "Maps"))

        assertEquals(2, db.bindings().forPackage("com.spotify.music").size)
        assertEquals("Maps", db.bindings().forWakeWord("hey_jarvis")?.label)
        assertEquals(3, db.bindings().observeAll().first().size)
    }

    @Test
    fun deletingWakeWordDeletesItsBindingAndTargets() = runTest {
        db.wakeWords().upsert(word("custom1", ModelSource.CUSTOM))
        db.bindings().bind(BindingEntity(wakeWordId = "custom1", packageName = "a.b", label = "AB"))
        val fp = db.falsePositives().insertWithTargets(
            FalsePositiveEntity(label = "TV", source = FalsePositiveSource.RECORDED), setOf("custom1"),
        )
        db.wakeWords().delete("custom1")
        assertNull(db.bindings().forWakeWord("custom1"))
        assertTrue(db.falsePositives().get(fp)!!.targets.isEmpty())
    }

    @Test
    fun internalModelsAreHiddenFromTheList() = runTest {
        db.wakeWords().upsert(word("okay_nabu"))
        db.wakeWords().upsert(word("stop", ModelSource.INTERNAL))
        assertEquals(listOf("okay_nabu"), db.wakeWords().observeVisible().first().map { it.wakeWord.id })
    }

    @Test
    fun globalFalsePositivesApplyToAll() = runTest {
        db.wakeWords().upsert(word("alexa"))
        val id = db.falsePositives().insertWithTargets(FalsePositiveEntity(label = "jingle", source = FalsePositiveSource.IMPORTED), null)
        assertNull(db.falsePositives().get(id)!!.wakeWordIds)
        db.falsePositives().setTargets(id, setOf("alexa"))
        assertEquals(setOf("alexa"), db.falsePositives().get(id)!!.wakeWordIds)
    }

    @Test
    fun retentionKeepsFlaggedAndPinned() = runTest {
        val old = 1_000L
        val ids = listOf(DetectionOutcome.LAUNCHED, DetectionOutcome.FLAGGED, DetectionOutcome.LAUNCHED).map {
            db.detections().insert(DetectionEntity(wakeWordId = "x", ts = old, score = 1f, peakScore = 1f, cutoff = 0.5f, outcome = it))
        }
        db.detections().setPinned(ids[2], true)
        assertEquals(listOf(ids[0]), db.detections().expired(old + 1).map { it.id })
    }
}
