package io.github.acidcoke.wwlauncher

import io.github.acidcoke.wwlauncher.data.BindingEntity
import io.github.acidcoke.wwlauncher.launch.LaunchPath
import io.github.acidcoke.wwlauncher.ui.Readiness
import io.github.acidcoke.wwlauncher.listening.ConditionMonitor
import io.github.acidcoke.wwlauncher.listening.LaunchDecider
import io.github.acidcoke.wwlauncher.listening.LaunchDecision
import io.github.acidcoke.wwlauncher.models.ModelImporter
import io.github.acidcoke.wwlauncher.models.Sensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Binding tests of plan §10 plus other pure app logic. */
class AppLogicTest {
    private val spotify = BindingEntity(id = 1, wakeWordId = "okay_nabu", packageName = "com.spotify.music", label = "Spotify")
    private val spotify2 = spotify.copy(id = 2, wakeWordId = "hey_mycroft")
    private val maps = BindingEntity(id = 3, wakeWordId = "hey_jarvis", packageName = "com.google.android.apps.maps", label = "Maps")
    private val installed = setOf("com.spotify.music", "com.google.android.apps.maps")
    private val launchable: (String, String?) -> Boolean = { pkg, _ -> pkg in installed }

    @Test
    fun wakeWordResolvesToItsApp() {
        val d = LaunchDecider().decide(maps, launchable, 0)
        assertTrue(d is LaunchDecision.Launch)
        assertEquals("com.google.android.apps.maps", (d as LaunchDecision.Launch).target.packageName)
    }

    @Test
    fun missingBindingIsReported() {
        assertEquals(LaunchDecision.NoBinding, LaunchDecider().decide(null, launchable, 0))
    }

    @Test
    fun uninstalledAppIsReported() {
        val gone = maps.copy(packageName = "com.removed.app")
        assertTrue(LaunchDecider().decide(gone, launchable, 0) is LaunchDecision.AppMissing)
    }

    @Test
    fun twoWakeWordsForTheSameAppLaunchOnce() {
        val decider = LaunchDecider(sameAppWindowMs = 2000)
        val first = decider.decide(spotify, launchable, 1_000)
        assertTrue(first is LaunchDecision.Launch)
        decider.launched("com.spotify.music", 1_000)
        assertTrue(decider.decide(spotify2, launchable, 1_300) is LaunchDecision.Duplicate)
        // A different app in the same moment still opens.
        assertTrue(decider.decide(maps, launchable, 1_300) is LaunchDecision.Launch)
        // Later, the same app opens again.
        assertTrue(decider.decide(spotify2, launchable, 3_500) is LaunchDecision.Launch)
    }

    @Test
    fun launchPathPrefersAssistantThenAccessibilityThenOverlay() {
        val p = Readiness.Companion
        assertEquals(LaunchPath.ASSISTANT, p.bestPath(assistant = true, accessibility = true, overlay = true))
        assertEquals(LaunchPath.ACCESSIBILITY, p.bestPath(assistant = false, accessibility = true, overlay = true))
        assertEquals(LaunchPath.OVERLAY, p.bestPath(assistant = false, accessibility = false, overlay = true))
        assertEquals(LaunchPath.NOTIFICATION, p.bestPath(assistant = false, accessibility = false, overlay = false))
    }

    @Test
    fun quietHoursWrapPastMidnight() {
        assertTrue(ConditionMonitor.inQuietHours(22 * 60, 7 * 60, 23 * 60))
        assertTrue(ConditionMonitor.inQuietHours(22 * 60, 7 * 60, 6 * 60 + 59))
        assertFalse(ConditionMonitor.inQuietHours(22 * 60, 7 * 60, 12 * 60))
        assertTrue(ConditionMonitor.inQuietHours(13 * 60, 14 * 60, 13 * 60 + 30))
        assertFalse(ConditionMonitor.inQuietHours(8 * 60, 8 * 60, 8 * 60))
    }

    @Test
    fun sensitivityPresetsAreOrderedAndRoundTrip() {
        val c = 0.85f
        assertTrue(Sensitivity.LOW.cutoff(c) > Sensitivity.MEDIUM.cutoff(c))
        assertTrue(Sensitivity.HIGH.cutoff(c) < Sensitivity.MEDIUM.cutoff(c))
        Sensitivity.entries.forEach { assertEquals(it, Sensitivity.of(it.cutoff(c), c)) }
        assertTrue(Sensitivity.HIGH.cutoff(0.35f) >= 0.3f)
    }

    @Test
    fun bundledWordsHaveTheirOwnPresets() {
        val dir = File("src/main/assets/wakeword")
        for ((id, presets) in Sensitivity.BUNDLED_PRESETS) {
            val manifestCutoff = io.github.acidcoke.wwlauncher.wakeword.ModelManifest.parse(File(dir, "$id.json").readText()).micro.probabilityCutoff
            // The table must bracket the shipped manifest, or it is silently ignored.
            assertTrue(id, presets.low > manifestCutoff && presets.high < manifestCutoff)
            assertEquals(presets.high, Sensitivity.HIGH.cutoff(manifestCutoff, id))
            assertEquals(manifestCutoff, Sensitivity.MEDIUM.cutoff(manifestCutoff, id))
            Sensitivity.entries.forEach { assertEquals(it, Sensitivity.of(it.cutoff(manifestCutoff, id), manifestCutoff, id)) }
        }
        // hey_mycroft is the trigger-happy one: its HIGH stays closer to the manifest than the generic rule.
        assertTrue(Sensitivity.HIGH.cutoff(0.95f, "hey_mycroft") > Sensitivity.HIGH.cutoff(0.95f))
        // A model update that moves the cutoff outside the table falls back to the generic rule.
        assertEquals(Sensitivity.HIGH.cutoff(0.6f), Sensitivity.HIGH.cutoff(0.6f, "okay_nabu"))
    }

    @Test
    fun genericPresetsChosenBeforeAreMovedToTheWordsOwn() {
        // okay_nabu (0.85) set to High under the generic rule was stored as 0.75.
        assertEquals(0.69f, Sensitivity.migrated(Sensitivity.HIGH.cutoff(0.85f), 0.85f, "okay_nabu"))
        assertEquals(0.92f, Sensitivity.migrated(Sensitivity.LOW.cutoff(0.85f), 0.85f, "okay_nabu"))
        // hey_mycroft's High (0.90) is less sensitive than the generic one (0.85): the user's cutoff stays.
        assertEquals(null, Sensitivity.migrated(Sensitivity.HIGH.cutoff(0.95f), 0.95f, "hey_mycroft"))
        // Already a per-word preset, a custom cutoff, or a word without its own presets: unchanged.
        assertEquals(null, Sensitivity.migrated(0.69f, 0.85f, "okay_nabu"))
        assertEquals(null, Sensitivity.migrated(0.8f, 0.85f, "okay_nabu"))
        assertEquals(null, Sensitivity.migrated(0.8f, 0.9f, "alexa"))
    }

    @Test
    fun githubBlobLinksBecomeRawLinks() {
        assertEquals(
            "https://raw.githubusercontent.com/esphome/micro-wake-word-models/main/models/v2/hey_jarvis.json",
            ModelImporter.normalizeUrl("https://github.com/esphome/micro-wake-word-models/blob/main/models/v2/hey_jarvis.json"),
        )
        assertEquals("https://example.org/a.json", ModelImporter.normalizeUrl("https://example.org/a.json"))
        val raw = "https://raw.githubusercontent.com/esphome/micro-wake-word-models/main/models/v2/okay_nabu.json"
        assertEquals(raw, ModelImporter.normalizeUrl("  github.com/esphome/micro-wake-word-models/blob/main/models/v2/okay_nabu.json "))
        assertEquals(raw, ModelImporter.normalizeUrl("Https://github.com/esphome/micro-wake-word-models/raw/main/models/v2/okay_nabu.json"))
        assertEquals(raw, ModelImporter.normalizeUrl("https://github.com/esphome/micro-wake-word-models/blob/main/models/v2/okay_nabu.tflite?raw=true"))
        assertEquals("http://example.org/a.json", ModelImporter.normalizeUrl("http://example.org/a.json"))
    }

    @Test
    fun zipWithManifestAndModelIsRead() {
        val dir = File("src/main/assets/wakeword")
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("hey_jarvis/hey_jarvis.json")); z.write(File(dir, "hey_jarvis.json").readBytes()); z.closeEntry()
                z.putNextEntry(ZipEntry("hey_jarvis/hey_jarvis.tflite")); z.write(File(dir, "hey_jarvis.tflite").readBytes()); z.closeEntry()
                z.putNextEntry(ZipEntry("README.md")); z.write("hi".toByteArray()); z.closeEntry()
            }
        }.toByteArray()
        val p = ModelImporter.parseZip(zip)
        assertTrue(p.manifestJson.contains("Hey Jarvis"))
        assertEquals(File(dir, "hey_jarvis.tflite").length().toInt(), p.modelBytes.size)
    }

    @Test
    fun largeUnrelatedFilesInTheZipAreSkipped() {
        val dir = File("src/main/assets/wakeword")
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("training_curve.png")); z.write(ByteArray(2 * 1024 * 1024)); z.closeEntry()
                z.putNextEntry(ZipEntry("alexa.json")); z.write(File(dir, "alexa.json").readBytes()); z.closeEntry()
                z.putNextEntry(ZipEntry("alexa.tflite")); z.write(File(dir, "alexa.tflite").readBytes()); z.closeEntry()
            }
        }.toByteArray()
        assertTrue(ModelImporter.parseZip(zip).manifestJson.contains("Alexa"))
    }

    @Test
    fun oversizedModelInTheZipIsReported() {
        val dir = File("src/main/assets/wakeword")
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("alexa.json")); z.write(File(dir, "alexa.json").readBytes()); z.closeEntry()
                z.putNextEntry(ZipEntry("alexa.tflite")); z.write(ByteArray(2 * 1024 * 1024)); z.closeEntry()
            }
        }.toByteArray()
        val e = runCatching { ModelImporter.parseZip(zip) }.exceptionOrNull()
        assertTrue(e?.message, e?.message?.contains("larger than") == true)
    }

    @Test
    fun plainManifestWinsOverEsphomeTwinInZip() {
        val dir = File("src/main/assets/wakeword")
        val plain = File(dir, "alexa.json").readText()
        val twin = plain.replace("\"Alexa\"", "\"Alexa twin\"")
        // Whichever order the zip has, the plain .json is read.
        for (twinFirst in listOf(true, false)) {
            val zip = ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    val entries = listOf("alexa.esphome.json" to twin, "alexa.json" to plain)
                    for ((name, text) in if (twinFirst) entries else entries.reversed()) {
                        z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry()
                    }
                    z.putNextEntry(ZipEntry("alexa.tflite")); z.write(File(dir, "alexa.tflite").readBytes()); z.closeEntry()
                }
            }.toByteArray()
            assertFalse(ModelImporter.parseZip(zip).manifestJson.contains("Alexa twin"))
        }
    }

    @Test
    fun suggestedPhrasesAreAddedOncePerWakeWord() {
        val all = io.github.acidcoke.wwlauncher.fp.SuggestedPhrases
        // The phrases a speech recogniser mistakes real "okay nabu"s for are left out on purpose.
        assertFalse("okay now" in all.BY_WAKE_WORD.getValue("okay_nabu"))
        all.BY_WAKE_WORD.forEach { (id, phrases) -> assertEquals(id, phrases.size, phrases.toSet().size) }
        // Only installed words, and not what the user already typed.
        val missing = all.missing(setOf("okay_nabu", "alexa"), setOf("okay_nabu" to "okay natalie"))
        assertTrue(missing.all { it.first == "okay_nabu" })
        assertFalse(("okay_nabu" to "okay natalie") in missing)
        assertEquals(all.BY_WAKE_WORD.getValue("okay_nabu").size - 1, missing.size)
    }

    @Test
    fun selfTestOnlyWarns() {
        assertTrue(io.github.acidcoke.wwlauncher.models.SelfTestResult(6, 6, "en", "Okay Naboo").message().startsWith("It heard \"Okay Naboo\" in all 6"))
        assertTrue(io.github.acidcoke.wwlauncher.models.SelfTestResult(4, 6, "en").message().contains("4 of 6"))
        assertTrue(io.github.acidcoke.wwlauncher.models.SelfTestResult(0, 0, "de").message().contains("No text-to-speech voice for \"de\""))
    }

    @Test
    fun practiceTryIsReportedWithItsSpeechBoundaries() {
        val session = io.github.acidcoke.wwlauncher.listening.PracticeSession("okay_nabu", 0.85f)
        val quiet = ShortArray(160)
        val loud = ShortArray(160) { if (it % 2 == 0) 8000 else -8000 }
        var total = 0L
        var segment: io.github.acidcoke.wwlauncher.listening.PracticeSession.Segment? = null
        fun feed(chunk: ShortArray, n: Int) = repeat(n) { total += 160; session.onAudio(chunk, 160, total)?.let { segment = it } }
        feed(quiet, 100)              // 1 s of silence
        feed(loud, 80)                // 0.8 s of speech, samples 16000..28800
        feed(quiet, 60)               // 0.6 s of silence ends the try
        val s = segment!!
        assertEquals(16000L, s.startSample)
        assertEquals(28800L, s.endSample)
        assertEquals(1, session.state.value.attempts.size)
        // The model never came near this "try" (no scores were fed): not kept as a positive.
        assertFalse(s.isTake(0.85f))
    }

    @Test
    fun onlyTriesTheModelCameNearAreKept() {
        fun seg(seconds: Float, peak: Float, detected: Boolean = false) =
            io.github.acidcoke.wwlauncher.listening.PracticeSession.Segment(0, (seconds * 16000).toLong(), peak, detected)
        assertTrue(seg(0.8f, 0.9f, detected = true).isTake(0.85f))
        assertTrue(seg(0.8f, 0.5f).isTake(0.85f))        // a close miss: what training should improve
        assertFalse(seg(0.8f, 0.2f).isTake(0.85f))       // "that didn't work" between tries
        assertFalse(seg(0.2f, 0.9f, detected = true).isTake(0.85f)) // too short
        assertFalse(seg(3.0f, 0.9f, detected = true).isTake(0.85f)) // a sentence
    }

    @Test
    fun takesAreKeptPerPersonAndPruned() {
        val dir = kotlin.io.path.createTempDirectory("takes").toFile()
        try {
            val store = io.github.acidcoke.wwlauncher.clips.TakeStore(dir)
            val pcm = ShortArray(16000)
            store.save("okay_nabu", "Jenn", pcm, 0.9f, true, "BUILTIN", now = 1)
            store.save("okay_nabu", " ", pcm, 0.4f, false, null, now = 2)
            store.save("hey_jarvis", "Jenn", pcm, 0.9f, true, null, now = 3)
            assertEquals(mapOf("Jenn" to 1, "Me" to 1), store.countByPerson("okay_nabu"))
            assertEquals(listOf(1L, 2L), store.all("okay_nabu").map { it.meta.ts })
            assertEquals("okay-nabu-mike", io.github.acidcoke.wwlauncher.clips.TakeStore.slug("  Okay/Nabu (Mike) "))
            for (i in 0 until io.github.acidcoke.wwlauncher.clips.TakeStore.MAX_TAKES + 5) store.save("okay_nabu", "Jenn", ShortArray(10), 0.9f, true, null, now = 100L + i)
            val jenn = store.all("okay_nabu").filter { it.meta.person == "Jenn" }
            assertEquals(io.github.acidcoke.wwlauncher.clips.TakeStore.MAX_TAKES, jenn.size)
            assertEquals(105L, jenn.first().meta.ts) // the oldest went
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun scoreHistoryKeepsTheLastSecondsAndRestartsWithANewRuntime() {
        val h = io.github.acidcoke.wwlauncher.listening.ScoreHistory(capacity = 3)
        fun u(frame: Long, mean: Float) = mapOf("okay_nabu" to io.github.acidcoke.wwlauncher.wakeword.ScoreUpdate("okay_nabu", mean, mean, 0.85f, frame))
        h.add(u(10, 0.1f)); h.add(u(10, 0.1f)) // republished: added once
        h.add(u(20, 0.9f)); h.add(u(30, 0.2f))
        var points = h.add(u(40, 0.3f)).getValue("okay_nabu")
        assertEquals(listOf(20L, 30L, 40L), points.map { it.frameIndex })
        assertEquals(listOf(true, false, false), points.map { it.aboveCutoff })
        points = h.add(u(5, 0.0f)).getValue("okay_nabu") // frames count from 0 again
        assertEquals(listOf(5L), points.map { it.frameIndex })
        points = h.add(u(500, 0.0f)).getValue("okay_nabu") // a gap: not joined to the old points
        assertEquals(listOf(500L), points.map { it.frameIndex })
    }

    @Test
    fun takesCanBeDeletedByPersonAndByWakeWord() {
        val dir = kotlin.io.path.createTempDirectory("takes").toFile()
        try {
            val store = io.github.acidcoke.wwlauncher.clips.TakeStore(dir)
            store.save("okay_nabu", "Jenn", ShortArray(10), 0.9f, true, null, now = 1)
            store.save("okay_nabu", "Mike", ShortArray(10), 0.9f, true, null, now = 2)
            store.save("custom-1", "Mike", ShortArray(10), 0.9f, true, null, now = 3)
            store.deletePerson("okay_nabu", "Jenn")
            assertEquals(mapOf("Mike" to 1), store.countByPerson("okay_nabu"))
            store.deleteWakeWord("custom-1")
            assertTrue(store.all("custom-1").isEmpty())
            assertEquals(1, store.all().size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
