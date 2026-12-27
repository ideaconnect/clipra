package tech.idct.clipra.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.edit.Edge
import tech.idct.clipra.core.model.edit.FreezeFrame
import tech.idct.clipra.core.model.edit.SetSpeed
import tech.idct.clipra.core.model.edit.TrimClip

class ProjectJsonTest {
    private val projectJson = ProjectJson()

    private val project = Project(
        id = "p1",
        name = "Lisbon weekend",
        format = Format(
            ratio = AspectRatio.Portrait9x16,
            resolution = Resolution.FHD,
            frameRate = FrameRate.Fps30,
        ),
        createdAtMillis = 1_761_600_000_000,
        media = listOf(
            MediaAsset(
                id = "sha256-abc",
                uri = "content://media/picker/0/video/42",
                kind = MediaKind.Video,
                displayName = "sunset.mp4",
                durationUs = 12_000_000,
                width = 1080,
                height = 1920,
                hasAudio = true,
            ),
        ),
        layers = listOf(
            Layer(
                id = "L1",
                clips = listOf(
                    Clip(
                        id = "c1",
                        type = ClipType.Video,
                        startUs = 0,
                        durationUs = 9_200_000,
                        source = MediaRef(
                            "sha256-abc",
                            inPointUs = 500_000,
                            outPointUs = 9_700_000,
                        ),
                        opacity = Keyframed(
                            1f,
                            listOf(Keyframe(0, 0f), Keyframe(400_000, 1f, Easing.Linear)),
                        ),
                        blend = BlendMode.Screen,
                        effects = listOf(Effect("warm", 0.8f)),
                        audio = AudioSettings(volume = 1.2f, loudnessTarget = -14),
                    ),
                ),
            ),
            Layer(
                id = "L2",
                muted = true,
                clips = listOf(
                    Clip(
                        id = "t1",
                        type = ClipType.Text,
                        startUs = 1_000_000,
                        durationUs = 3_000_000,
                        text = TextSpec("Day one"),
                        transform = Keyframed(Transform(y = -0.3f, scale = 0.8f)),
                    ),
                ),
            ),
        ),
        transitions = listOf(Transition("tr1", "L1", 9_200_000, "dissolve")),
        links = listOf(LinkGroup("g1", listOf("c1", "t1"))),
        transcripts = listOf(
            Transcript(
                "c1",
                "en",
                listOf(Word("We", 0, 200_000), Word("um", 200_000, 500_000, 0.6f, WordKind.Filler)),
            ),
        ),
    )

    @Test
    fun roundTripKeepsEverything() {
        val text = projectJson.encode(project)
        assertEquals(project, projectJson.decode(text))
    }

    @Test
    fun documentsCarryTheSchemaVersion() {
        val document = projectJson.encodeToObject(project)
        assertEquals(
            ProjectJson.SCHEMA_VERSION,
            document["version"]!!.jsonPrimitive.content.toInt(),
        )
    }

    @Test
    fun timesAreMicrosecondsAndNoCachePaths() {
        val text = projectJson.encode(project)
        assertTrue(text.contains("\"durationUs\":9200000"))
        assertFalse(text.contains("/data/"))
        assertFalse(text.contains("cache"))
    }

    @Test
    fun unknownFieldsFromANewerBuildAreIgnored() {
        val document = projectJson.encodeToObject(project)
        val withExtra = JsonObject(document + ("futureField" to JsonPrimitive(true)))
        assertEquals(project, projectJson.decode(withExtra.toString()))
    }

    @Test
    fun aFreezeFramesPartRoundTripsAndOtherClipsWriteNone() {
        // c1 (media 0.5-9.7 s) frozen at 3.5 s: the still holds media 4 s, steadied over the left
        // part's 0.5-4 s (#318).
        val ids = ArrayDeque(listOf("c1-2", "t1-2", "g2", "s1"))
        val withStill = FreezeFrame("c1", atUs = 3_500_000, newId = { ids.removeFirst() })
            .apply(project)

        val text = projectJson.encode(withStill)

        assertEquals(withStill, projectJson.decode(text))
        val clips = Json.parseToJsonElement(text).jsonObject["layers"]!!.jsonArray
            .flatMap { it.jsonObject["clips"]!!.jsonArray }.map { it.jsonObject }
            .associateBy { it["id"]!!.jsonPrimitive.content }
        assertEquals(
            Json.parseToJsonElement(
                """{"mediaId":"sha256-abc","inPointUs":500000,"outPointUs":4000000}""",
            ),
            clips.getValue("s1")["frozenFrom"],
        )
        for (id in listOf("c1", "c1-2", "t1", "t1-2")) {
            assertFalse(id, "frozenFrom" in clips.getValue(id))
        }
    }

    @Test
    fun aRampsWindowIsKeptAndOneWithFewerDigitsOpens() {
        val ramped = SetSpeed("c1", Speed(ramp = "hero")).apply(project)
        val trimmed = TrimClip("c1", Edge.Start, 1_000_000).apply(ramped)

        assertEquals(trimmed, projectJson.decode(projectJson.encode(trimmed)))

        // As Clipra wrote it while the window was kept in floats (#512).
        val older = """{"version":${ProjectJson.SCHEMA_VERSION},"id":"p1","name":"x","layers":""" +
            """[{"id":"L1","clips":[{"id":"c1","type":"Video","startUs":0,"durationUs":34000,""" +
            """"speed":{"ramp":"hero","rampFrom":0.9983153}}]}]}"""
        val speed = projectJson.decode(older).findClip("c1")!!.second.speed
        assertEquals(0.9983153, speed.rampFrom, 0.0)
    }

    @Test
    fun animationLengthsAreWrittenOnlyWhenSet() {
        // As the desktop writes them (#332): left out when not set.
        val fadeIn = project.copy(
            layers = project.layers.map { layer ->
                layer.copy(
                    clips = layer.clips.map {
                        if (it.id == "t1") it.copy(animation = Animation(enter = "fade")) else it
                    },
                )
            },
        )
        val plain = projectJson.encode(fadeIn)
        assertTrue(plain.contains("\"animation\":{\"enter\":\"fade\"}"))
        assertFalse(plain.contains("enterUs"))
        assertFalse(plain.contains("exitUs"))

        val desktop = plain.replace(
            "\"animation\":{\"enter\":\"fade\"}",
            "\"animation\":{\"enter\":\"fade\",\"enterUs\":1500000,\"exitUs\":300000}",
        )
        val read = projectJson.decode(desktop)
        assertEquals(
            Animation(enter = "fade", enterUs = 1_500_000, exitUs = 300_000),
            read.findClip("t1")!!.second.animation,
        )
        assertEquals(desktop, projectJson.encode(read))
    }

    @Test
    fun migrationsRunInOrderUpToTheCurrentVersion() {
        // Version 1 named the project "title"; version 2 calls it "name" (a test-only schema).
        val renameTitle = ProjectJson.Migration { document ->
            val title = document["title"]!!
            JsonObject(document - "title" + ("name" to title))
        }
        val migrating = ProjectJson(migrations = listOf(renameTitle))
        val v1 = """{"version":1,"id":"p1","title":"Old project","format":{"ratio":"Square1x1"}}"""

        val migrated = migrating.decode(v1)

        assertEquals("Old project", migrated.name)
        assertEquals(AspectRatio.Square1x1, migrated.format.ratio)
        assertEquals(2, migrated.version)
    }

    @Test
    fun aDocumentFromANewerVersionIsRefused() {
        val future = """{"version":${ProjectJson.SCHEMA_VERSION + 1},"id":"p1","name":"x"}"""
        assertThrows(ProjectJson.NewerVersionException::class.java) { projectJson.decode(future) }
    }

    @Test
    fun durationIsWhereTheLastClipEnds() {
        assertEquals(9_200_000, project.durationUs)
        assertEquals(0, Project(id = "empty", name = "Empty").durationUs)
    }

    private fun ProjectJson.encodeToObject(project: Project): JsonObject =
        kotlinx.serialization.json.Json.parseToJsonElement(encode(project)).jsonObject
}
