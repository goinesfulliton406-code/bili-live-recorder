package com.mumaomeme.bilidanmaku.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class OemKeepAliveGuideTest {

    @Test
    fun detectProfile_respectsBrandPrecedenceAndCaseInsensitivity() {
        val legacyHonor = OemKeepAliveGuide.detectProfile("HUAWEI", "HONOR")
        assertEquals(OemBrand.HONOR, legacyHonor.brand)
        assertEquals("荣耀", legacyHonor.brandDisplayName)
        assertTrue(legacyHonor.targets.first().packageName == "com.hihonor.systemmanager")

        val indepHonor = OemKeepAliveGuide.detectProfile("  hOnOr ", "honor")
        assertEquals(OemBrand.HONOR, indepHonor.brand)
        assertEquals("荣耀锁屏保活检查", indepHonor.settingsRowLabel)

        val huawei = OemKeepAliveGuide.detectProfile("HUAWEI", "HUAWEI")
        assertEquals(OemBrand.HUAWEI, huawei.brand)
        assertEquals("华为", huawei.brandDisplayName)

        val redmi = OemKeepAliveGuide.detectProfile("Xiaomi", "Redmi")
        assertEquals(OemBrand.XIAOMI, redmi.brand)
        assertEquals("红米", redmi.brandDisplayName)

        val poco = OemKeepAliveGuide.detectProfile("Xiaomi", "POCO")
        assertEquals(OemBrand.XIAOMI, poco.brand)
        assertEquals("POCO", poco.brandDisplayName)

        val xiaomi = OemKeepAliveGuide.detectProfile("Xiaomi", "Xiaomi")
        assertEquals(OemBrand.XIAOMI, xiaomi.brand)
        assertEquals("小米", xiaomi.brandDisplayName)

        val blackshark = OemKeepAliveGuide.detectProfile("blackshark", "blackshark")
        assertEquals(OemBrand.XIAOMI, blackshark.brand)
        assertEquals("小米", blackshark.brandDisplayName)

        val oneplus = OemKeepAliveGuide.detectProfile("OnePlus", "OnePlus")
        assertEquals(OemBrand.OPPO_FAMILY, oneplus.brand)
        assertEquals("一加", oneplus.brandDisplayName)

        val realme = OemKeepAliveGuide.detectProfile("OPPO", "realme")
        assertEquals(OemBrand.OPPO_FAMILY, realme.brand)
        assertEquals("真我", realme.brandDisplayName)

        val oppo = OemKeepAliveGuide.detectProfile("OPPO", "OPPO")
        assertEquals(OemBrand.OPPO_FAMILY, oppo.brand)
        assertEquals("OPPO", oppo.brandDisplayName)

        val iqoo = OemKeepAliveGuide.detectProfile("vivo", "iQOO")
        assertEquals(OemBrand.VIVO, iqoo.brand)
        assertEquals("iQOO", iqoo.brandDisplayName)

        val vivo = OemKeepAliveGuide.detectProfile("vivo", "vivo")
        assertEquals(OemBrand.VIVO, vivo.brand)
        assertEquals("vivo", vivo.brandDisplayName)

        val samsung = OemKeepAliveGuide.detectProfile("samsung", "samsung")
        assertEquals(OemBrand.SAMSUNG, samsung.brand)
        assertEquals("三星", samsung.brandDisplayName)

        val meizu = OemKeepAliveGuide.detectProfile("Meizu", "meizu")
        assertEquals(OemBrand.MEIZU, meizu.brand)
        assertEquals("魅族", meizu.brandDisplayName)

        val pixel = OemKeepAliveGuide.detectProfile("Google", "google")
        assertEquals(OemBrand.GENERIC, pixel.brand)
        assertFalse(pixel.needsOemManual)
        assertTrue(pixel.targets.isEmpty())

        val empty = OemKeepAliveGuide.detectProfile(null, "   ")
        assertEquals(OemBrand.GENERIC, empty.brand)
        assertEquals("后台保活已就绪", empty.readyCardTitle)
        assertEquals("后台锁屏保活检查", empty.settingsRowLabel)
    }

    @Test
    fun detectProfile_avoidsSubstringCollisionsAndPrefersBrandOverManufacturer() {
        val honorable = OemKeepAliveGuide.detectProfile("Google", "honorable")
        assertEquals(OemBrand.GENERIC, honorable.brand)

        val myVivo = OemKeepAliveGuide.detectProfile("CustomOEM", "myvivoapp")
        assertEquals(OemBrand.GENERIC, myVivo.brand)

        val oppoHub = OemKeepAliveGuide.detectProfile("Test", "oppohub")
        assertEquals(OemBrand.GENERIC, oppoHub.brand)

        val pocoOverRedmi = OemKeepAliveGuide.detectProfile("Redmi", "POCO")
        assertEquals(OemBrand.XIAOMI, pocoOverRedmi.brand)
        assertEquals("POCO", pocoOverRedmi.brandDisplayName)

        val redmiOverPoco = OemKeepAliveGuide.detectProfile("POCO", "Redmi")
        assertEquals(OemBrand.XIAOMI, redmiOverPoco.brand)
        assertEquals("红米", redmiOverPoco.brandDisplayName)

        val onePlusOverOppo = OemKeepAliveGuide.detectProfile("OPPO", "OnePlus")
        assertEquals(OemBrand.OPPO_FAMILY, onePlusOverOppo.brand)
        assertEquals("一加", onePlusOverOppo.brandDisplayName)

        val oppoOverOnePlus = OemKeepAliveGuide.detectProfile("OnePlus", "OPPO")
        assertEquals(OemBrand.OPPO_FAMILY, oppoOverOnePlus.brand)
        assertEquals("OPPO", oppoOverOnePlus.brandDisplayName)

        val hyphenatedRedmi = OemKeepAliveGuide.detectProfile("Xiaomi", "Redmi-Note")
        assertEquals(OemBrand.XIAOMI, hyphenatedRedmi.brand)
        assertEquals("红米", hyphenatedRedmi.brandDisplayName)
    }

    @Test
    fun detectProfile_splitsDualActionOemRoutesCleanly() {
        val xiaomi = OemKeepAliveGuide.detectProfile("Xiaomi", "Xiaomi")
        assertEquals(2, xiaomi.actions.size)
        assertEquals("com.miui.securitycenter", xiaomi.actions[0].targets.first().packageName)
        assertEquals("com.miui.powerkeeper", xiaomi.actions[1].targets.first().packageName)

        val oppo = OemKeepAliveGuide.detectProfile("OPPO", "OPPO")
        assertEquals(2, oppo.actions.size)
        assertEquals("com.oplus.battery", oppo.actions[0].targets.first().packageName)
        assertEquals("com.coloros.safecenter", oppo.actions[1].targets.first().packageName)

        val vivo = OemKeepAliveGuide.detectProfile("vivo", "vivo")
        assertEquals(2, vivo.actions.size)
        assertEquals("com.iqoo.secure", vivo.actions[0].targets.first().packageName)
        assertEquals("com.vivo.abe", vivo.actions[1].targets.first().packageName)

        assertEquals(1, OemKeepAliveGuide.detectProfile("HUAWEI", "HUAWEI").actions.size)
        assertEquals(1, OemKeepAliveGuide.detectProfile("HONOR", "HONOR").actions.size)
        assertEquals(1, OemKeepAliveGuide.detectProfile("samsung", "samsung").actions.size)
        assertEquals(1, OemKeepAliveGuide.detectProfile("Meizu", "Meizu").actions.size)
        assertEquals(0, OemKeepAliveGuide.detectProfile("Google", "Pixel").actions.size)
    }

    @Test
    fun allManualProfiles_haveValidTargetsAndCopy() {
        val samplePairs = listOf(
            "HUAWEI" to "HUAWEI",
            "HONOR" to "HONOR",
            "Xiaomi" to "Xiaomi",
            "Xiaomi" to "Redmi",
            "Xiaomi" to "POCO",
            "OPPO" to "OPPO",
            "OnePlus" to "OnePlus",
            "realme" to "realme",
            "vivo" to "vivo",
            "vivo" to "iQOO",
            "samsung" to "samsung",
            "Meizu" to "Meizu",
        )
        for ((man, br) in samplePairs) {
            val profile = OemKeepAliveGuide.detectProfile(man, br)
            assertTrue("$man/$br should need OEM manual", profile.needsOemManual)
            assertTrue("$man/$br should have actions", profile.actions.isNotEmpty())
            assertTrue("$man/$br should have targets", profile.targets.isNotEmpty())
            assertTrue(profile.settingsRowLabel.isNotBlank())
            assertTrue(profile.readyCardTitle.isNotBlank())
            assertTrue(profile.readyStartupLabel.isNotBlank())
            assertTrue(profile.readyStartupDesc.isNotBlank())
            assertTrue(profile.readyOpenButtonText.isNotBlank())
            assertTrue(profile.warnSummary.isNotBlank())
            assertTrue(profile.stepTitle.isNotBlank())
            assertTrue(profile.stepSubtitle.isNotBlank())
            assertTrue(profile.confirmCheckboxText.isNotBlank())
            assertTrue(profile.confirmSnackbarText.isNotBlank())
            assertTrue(profile.launchToastText.isNotBlank())
            assertTrue(profile.fallbackToastText.isNotBlank())
            assertTrue(profile.fallbackSnackbarText.isNotBlank())
            for (action in profile.actions) {
                assertTrue(action.label.isNotBlank())
                assertTrue(action.hint.isNotBlank())
                assertTrue(action.launchToastText.isNotBlank())
                assertTrue(action.fallbackToastText.isNotBlank())
                assertTrue(action.fallbackSnackbarText.isNotBlank())
                assertTrue(action.targets.isNotEmpty())
                for (target in action.targets) {
                    assertTrue(target.packageName.isNotBlank())
                    assertTrue(target.packageName in OemKeepAliveGuide.ALL_QUERIED_OEM_PACKAGES)
                }
            }
        }
    }

    @Test
    fun resolveExtras_substitutesXiaomiHiddenAppsTokens() {
        val xiaomi = OemKeepAliveGuide.detectProfile("Xiaomi", "Xiaomi")
        val target = xiaomi.targets.first {
            it.className == "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
        }
        val resolved = OemKeepAliveGuide.resolveExtras(
            target = target,
            appPackageName = "com.mumaomeme.bilidanmaku",
            appLabel = "B站直播录制",
        )
        assertEquals("com.mumaomeme.bilidanmaku", resolved["package_name"])
        assertEquals("B站直播录制", resolved["package_label"])
    }

    @Test
    fun androidManifestQueries_coversAllOemPackages() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate AndroidManifest.xml from ${File(".").absolutePath}")

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        val queriesNodes = doc.getElementsByTagName("queries")
        assertTrue("Manifest missing <queries>", queriesNodes.length > 0)

        val pkgNodes = doc.getElementsByTagName("package")
        val declared = mutableSetOf<String>()
        for (i in 0 until pkgNodes.length) {
            val el = pkgNodes.item(i)
            val attr = el.attributes?.getNamedItem("android:name")?.nodeValue
            if (!attr.isNullOrBlank()) {
                declared += attr
            }
        }

        val missing = OemKeepAliveGuide.ALL_QUERIED_OEM_PACKAGES - declared
        assertTrue("Manifest <queries> missing OEM packages: $missing", missing.isEmpty())
    }

    @Test
    fun formatSettingsVersionFooter_formatsCleanly() {
        assertEquals("v1.6.0 · 修改即时保存 · 录制中修改将提示重启", OemKeepAliveGuide.formatSettingsVersionFooter("1.6.0"))
        assertEquals("v1.6.0 · 修改即时保存 · 录制中修改将提示重启", OemKeepAliveGuide.formatSettingsVersionFooter(" v1.6.0 "))
        assertEquals("修改即时保存 · 录制中修改将提示重启", OemKeepAliveGuide.formatSettingsVersionFooter(""))
        assertEquals("修改即时保存 · 录制中修改将提示重启", OemKeepAliveGuide.formatSettingsVersionFooter(null))
    }
}
