package com.gorunjinian.metrovault.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The app's doors to the outside, as its manifest declares them. Files go through the system's own
 * picker, which needs neither a permission nor a component, so adding them changed nothing here. A
 * change to this test is a change to the security model.
 */
class ManifestTest {

    private val android = "http://schemas.android.com/apk/res/android"
    private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement

    private fun all(tag: String): List<Element> = manifest.getElementsByTagName(tag).let { nodes ->
        (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.android(name: String) = getAttributeNS(android, name)

    @Test
    fun theCameraAndTheFingerprintAreTheOnlyPermissions() {
        assertEquals(
            listOf("android.permission.CAMERA", "android.permission.USE_BIOMETRIC"),
            all("uses-permission").map { it.android("name") }.sorted()
        )
        assertTrue(all("uses-permission-sdk-23").isEmpty())
    }

    @Test
    fun otherAppsCanOnlyLaunchIt() {
        assertEquals(listOf(".app.MainActivity"), all("activity").filter { it.android("exported") == "true" }.map { it.android("name") })
        for (tag in listOf("service", "receiver", "provider", "activity-alias")) assertTrue(tag, all(tag).isEmpty())
        assertEquals(listOf("android.intent.action.MAIN"), all("action").map { it.android("name") })
        assertTrue("no file types or links to open the app with", all("data").isEmpty())
    }
}
