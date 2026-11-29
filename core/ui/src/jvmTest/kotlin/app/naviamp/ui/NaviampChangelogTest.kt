package app.naviamp.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NaviampChangelogTest {
    @Test fun release210DescribesExactStorageFoldersAndSafeRelocation() {
        val about = NaviampAboutUi()
        assertEquals("v2.1.0", about.version)
        assertEquals("70", about.buildNumber)
        assertEquals(listOf("Features", "Upgrade notes", "Known issues"), about.changelog.map { it.title })
        val sections = about.changelog.associate { it.title to it.entries }
        val features = sections.getValue("Features")
        assertTrue(features.first().contains("selected folder directly") && features.first().contains("without adding a subfolder"))
        assertTrue(features.any { it.contains("existing songs") && it.contains("metadata") && it.contains("cache folder") && it.contains("unrelated files") })
        assertTrue(features.any { it.contains("system picker") && it.contains("persistent access") && it.contains("this device") })
        val upgrades = sections.getValue("Upgrade notes")
        assertTrue(upgrades.any { it.contains("No special installation steps") && it.contains("1.2.0") && it.contains("retained") })
        assertTrue(upgrades.any { it.contains("schema 2") })
        assertTrue(upgrades.any { it.contains("do not change on upgrade") && it.contains("different folders") })
        assertTrue(upgrades.any { it.contains("second copy") && it.contains("queued for later cleanup") })
        assertTrue(upgrades.any { it.contains("uninstall") && it.contains("build 70") && it.contains("same signing key") })
        val limitations = sections.getValue("Known issues")
        assertTrue(limitations.any { it.contains("seekable") && it.contains("renaming") && it.contains("unsupported") })
        assertTrue(limitations.any { it.contains("Nearby") && it.contains("camera scanning is not yet acceptance-verified") })
        assertTrue(limitations.any { it.contains("not publisher-signed") && it.contains("Only Windows x64 and Android") })
        assertTrue(limitations.any { it.contains("Windows startup") && it.contains("provider timeouts") })
        assertTrue(about.changelog.flatMap { it.entries }.none { it.contains("https://") })
    }
}
