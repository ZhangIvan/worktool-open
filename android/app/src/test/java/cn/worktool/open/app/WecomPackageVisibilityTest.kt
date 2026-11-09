package cn.worktool.open.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Manifest contract only: a JVM test does not emulate Android package filtering. */
class WecomPackageVisibilityTest {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    private fun hasNarrowVisibility(xml: String): Boolean {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val manifest = factory.newDocumentBuilder().parse(xml.byteInputStream()).documentElement
        val queries = manifest.getElementsByTagName("queries")
        if (queries.length != 1 || queries.item(0).parentNode != manifest) return false
        val children = queries.item(0).childNodes
        val entries = (0 until children.length).mapNotNull { children.item(it) as? Element }
        if (entries.size != 1 || entries.single().tagName != "package" ||
            entries.single().getAttributeNS(androidNamespace, "name") != WecomCompatCheck.WECOM_PACKAGE
        ) return false
        val permissions = manifest.getElementsByTagName("uses-permission")
        return (0 until permissions.length).none {
            (permissions.item(it) as Element).getAttributeNS(androidNamespace, "name") ==
                "android.permission.QUERY_ALL_PACKAGES"
        }
    }

    private fun fixture(queries: String, permission: String = "") =
        """<manifest xmlns:android="$androidNamespace">$queries$permission<application /></manifest>"""

    private val exactQuery = """<queries><package android:name="com.tencent.wework" /></queries>"""

    @Test fun `main manifest exposes only the queried WeCom package`() {
        // Gradle Test's default working directory is the app project directory.
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue("Expected app manifest at ${manifest.absolutePath}", manifest.isFile)
        assertTrue(hasNarrowVisibility(manifest.readText(Charsets.UTF_8)))
    }

    @Test fun `missing query is rejected`() {
        assertFalse(hasNarrowVisibility(fixture("")))
    }

    @Test fun `wrong or extra package is rejected`() {
        assertFalse(hasNarrowVisibility(fixture(exactQuery.replace("com.tencent.wework", "invalid.example"))))
        assertFalse(hasNarrowVisibility(fixture(exactQuery.replace("</queries>", """<package android:name="invalid.example" /></queries>"""))))
    }

    @Test fun `broad inventory permission is rejected`() {
        assertFalse(hasNarrowVisibility(fixture(exactQuery,
            """<uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />""")))
    }

    @Test fun `intent and provider visibility are rejected`() {
        for (entry in listOf("<intent />", "<provider />")) {
            assertFalse(hasNarrowVisibility(fixture(exactQuery.replace("</queries>", "$entry</queries>"))))
        }
    }
}
