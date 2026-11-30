package app.naviamp.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NaviampChangelogTest {
    @Test fun release211DescribesLocalizationMetadataAndPlaybackFocusFixes() {
        val about = NaviampAboutUi()
        assertEquals("v2.1.1", about.version)
        assertEquals("71", about.buildNumber)
        assertEquals(listOf("Improvements", "Bug fixes", "Upgrade notes", "Known issues", "Thanks"), about.changelog.map { it.title })
        val sections = about.changelog.associate { it.title to it.entries }
        val improvements = sections.getValue("Improvements")
        assertTrue(improvements.first().contains("selected-language"))
        assertTrue(improvements.any { it.contains("settings sync") && it.contains("language change") })
        assertTrue(improvements.any { it.contains("Android Auto") && it.contains("notification channel") })
        assertTrue(improvements.any { it.contains("embedded tags") && it.contains("ReplayGain") && it.contains("Android storage folders") })
        assertTrue(improvements.any { it.contains("accessible toggles") && it.contains("checked state") })
        val fixes = sections.getValue("Bug fixes")
        assertTrue(fixes.any { it.contains("explicit pause") && it.contains("wake lock") && it.contains("permanent focus loss") })
        assertTrue(fixes.any { it.contains("Next/Previous") && it.contains("Loading") && it.contains("silenced promptly") })
        assertTrue(fixes.any { it.contains("obsolete callbacks") && it.contains("pause, stop or replacement") })
        val upgrades = sections.getValue("Upgrade notes")
        assertTrue(upgrades.any { it.contains("No special upgrade steps") && it.contains("2.1.0") && it.contains("schemas are unchanged") })
        assertTrue(upgrades.any { it.contains("build 71") && it.contains("same signing key") })
        val limitations = sections.getValue("Known issues")
        assertTrue(limitations.any { it.contains("seekable") && it.contains("renaming") && it.contains("unsupported") })
        assertTrue(limitations.any { it.contains("Nearby") && it.contains("camera scanning is not yet acceptance-verified") })
        assertTrue(limitations.any { it.contains("not publisher-signed") && it.contains("Only Windows x64 and Android") })
        assertTrue(limitations.any { it.contains("physical vehicle retesting") && it.contains("does not establish a general car-audio fix") })
        assertTrue(sections.getValue("Thanks").single().contains("@ursasmar"))
        assertTrue(sections.getValue("Thanks").none { it.contains("first-time") })
        assertTrue(about.changelog.flatMap { it.entries }.none { it.contains("https://") })
    }
}
