package app.naviamp.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NaviampChangelogTest {
    @Test fun release120DescribesQrAccountTransferAndConnectionCompatibility() {
        val about = NaviampAboutUi()
        assertEquals("v1.2.0", about.version)
        assertEquals("69", about.buildNumber)
        assertEquals(listOf("Improvements", "Bug fixes", "Upgrade notes", "Known issues", "Thanks"),
            about.changelog.map { it.title })
        val sections = about.changelog.associate { it.title to it.entries }
        val improvements = sections.getValue("Improvements")
        assertTrue(improvements.first().contains("QR code") && improvements.first().contains("six-digit code"))
        assertTrue(improvements.any { it.contains("selected accounts") && it.contains("portable settings") && it.contains("not deleted") })
        val fixes = sections.getValue("Bug fixes")
        assertTrue(fixes.any { it.contains("Aurral") && it.contains("library folders") && it.contains("cancelling") })
        assertTrue(fixes.any { it.contains("connection editor") && it.contains("spontaneous reconnect remains") })
        assertTrue(fixes.any { it.contains("mini-player heart") && it.contains("Internet Radio") })
        assertTrue(fixes.any { it.contains("media-button") && it.contains("manufacturer-controlled") })
        val upgrades = sections.getValue("Upgrade notes")
        assertTrue(upgrades.any { it.contains("No special installation steps") && it.contains("1.1.1") })
        assertTrue(upgrades.any { it.contains("both devices to 1.2.0") && it.contains("older peers") })
        assertTrue(upgrades.any { it.contains("not session tokens") && it.contains("certificate-file accounts") })
        assertTrue(upgrades.any { it.contains("only to a device you trust") && it.contains("confirmation before pairing") })
        assertTrue(upgrades.any { it.contains("fresh code") && it.contains("duplicate device entries") })
        assertTrue(upgrades.any { it.contains("uninstall") && it.contains("build 69") })
        assertTrue(upgrades.any { it.contains("sync schema 2") })
        val limitations = sections.getValue("Known issues")
        assertTrue(limitations.any { it.contains("Nearby") && it.contains("camera scanning is not yet acceptance-verified") })
        assertTrue(limitations.any { it.contains("not publisher-signed") && it.contains("Only Windows x64 and Android") })
        assertTrue(limitations.any { it.contains("Windows startup") && it.contains("provider timeouts") })
        val thanks = sections.getValue("Thanks")
        assertTrue(thanks.any { it.contains("@ursasmar") && it.contains("account-transfer") && it.contains("Android code/link setup") })
        assertTrue(about.changelog.flatMap { it.entries }.none { it.contains("https://") })
    }
}
