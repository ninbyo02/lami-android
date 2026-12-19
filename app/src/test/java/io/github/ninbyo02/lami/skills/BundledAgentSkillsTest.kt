package io.github.ninbyo02.lami.skills

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BundledAgentSkillsTest {
    @Test fun deviceMotionSkillAndNativeContractAreBundled() {
        val loader = BundledAgentSkills { path -> java.io.File("../$path").readText() }
        assertEquals("device-motion", loader.load("device-motion").name)
        assertTrue(loader.readReference("device-motion", "references/android.md").contains("TYPE_ACCELEROMETER"))
        assertEquals(listOf("device-motion"), loader.activeCatalog(setOf("device-motion")).map { it.name })
    }
    @Test fun linkTestPaymentSkillAndNativeContractAreBundled() {
        val loader = BundledAgentSkills { path -> java.io.File("../$path").readText() }
        assertEquals("link-test-payment", loader.load("link-test-payment").name)
        assertTrue(loader.readReference("link-test-payment", "references/android.md").contains("--test"))
        assertEquals(listOf("link-test-payment"), loader.activeCatalog(setOf("link-test-payment")).map { it.name })
    }
    private val document = "---\nname: web-search\ndescription: Explicit public search.\n---\nUse web_search."

    @Test fun calendarSkillAndAndroidContractAreBundledAlongsideSearch() {
        val loader = BundledAgentSkills { path -> java.io.File("../$path").readText() }
        val definition = loader.load("google-calendar")
        assertEquals("google-calendar", definition.name)
        assertTrue(definition.allowedTools.orEmpty().contains("calendar_create"))
        assertTrue(loader.readReference("google-calendar", "references/android.md").contains("CalendarContract.Events"))
        assertEquals(listOf("google-calendar", "web-search"), loader.activeCatalog(setOf("google-calendar", "web-search")).map { it.name })
    }

    @Test fun disabledCatalogDoesNotReadInstructionsOrAnyOtherAssets() {
        val loader = BundledAgentSkills { error("Disabled skills must not be read") }
        assertTrue(loader.activeCatalog(emptySet()).isEmpty())
    }

    @Test fun enabledMetadataActivationAndReferenceStayInsideTheKnownSkillRoot() {
        val reads = mutableListOf<String>()
        val loader = BundledAgentSkills { path ->
            reads += path
            when (path) {
                "skills/web-search/SKILL.md" -> document
                "skills/web-search/references/android.md" -> "Use the native adapter."
                else -> error("Unexpected asset")
            }
        }
        assertEquals(listOf("web-search"), loader.activeCatalog(setOf("web-search")).map { it.name })
        assertEquals("Use web_search.", loader.load("web-search").body)
        assertEquals("Use the native adapter.", loader.readReference("web-search", "references/android.md"))
        assertTrue(reads.all { it.startsWith("skills/web-search/") })
    }

    @Test fun pathTraversalAndForeignNamesAreRejectedBeforeReading() {
        val loader = BundledAgentSkills { error("Invalid paths must not reach assets") }
        listOf("../web-search", "web-search/../other", "/web-search", "unknown").forEach { name ->
            try { loader.load(name); fail("Unknown skill accepted") } catch (_: IllegalArgumentException) { }
        }
        listOf("../SKILL.md", "/references/android.md", "references/../SKILL.md", "references\\android.md",
            "references/%2e%2e/android.md", "https://example.invalid/android.md").forEach { path ->
            try { loader.readReference("web-search", path); fail("Invalid reference accepted") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun missingOrMismatchedAssetsCannotActivate() {
        val missing = BundledAgentSkills { throw IOException("Asset not found") }
        try { missing.load("web-search"); fail("Missing skill accepted") } catch (_: IOException) { }
        val wrongName = BundledAgentSkills { document.replace("name: web-search", "name: another-skill") }
        try { wrongName.load("web-search"); fail("Wrong directory accepted") } catch (_: IllegalArgumentException) { }
        val emptyReference = BundledAgentSkills { " " }
        try { emptyReference.readReference("web-search", "references/android.md"); fail("Empty reference accepted") }
        catch (_: IllegalArgumentException) { }
    }
}
