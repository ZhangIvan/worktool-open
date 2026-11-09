package cn.worktool.open.app

import cn.worktool.open.core.accessibility.android.RuleConfigLoader
import cn.worktool.open.core.accessibility.rules.RuleConfigException
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Synthetic packaged inputs only. A passing fixture never adds a production calibration entry. */
class ProductionProfileRulesTest {
    @Test fun exactSyntheticBuildLoadsRealParser() {
        val f = ProfileRuleFixture()
        assertNotNull(f.loader().resolve())
        assertEquals(listOf(f.asset), f.opens)
        assertEquals(1, f.reads)
    }

    @Test fun shippedCatalogRejectsOtherVersions() {
        for (name in listOf("5.0.10", "4.1.8", "synthetic-profile-1")) {
            val rules = ProductionProfileRules(
                { ProfileRuleFixture.build.copy(versionName = name, versionCode = 84802L) },
                { error("Empty production catalog must not open any asset") })
            assertNull(rules.resolve())
        }
    }

    @Test fun packagedExactBuildAndHashResolveButOtherCodeDoesNot() {
        val build = ProductionProfileRules.WeComBuild("com.tencent.wework", "5.0.13", 84802L)
        val loader = ProductionProfileRules({ build }, { java.io.File("src/main/assets/$it").inputStream() })
        assertNotNull(loader.resolve())
        assertNull(ProductionProfileRules({ build.copy(versionCode = 84803L) }, { error("unlisted asset") }).resolve())
        assertNull(ProductionProfileRules({ build }, { "altered".byteInputStream() }).resolve())
    }

    @Test fun missingOrMismatchedExactBuildNeverOpensAsset() {
        val b = ProfileRuleFixture.build
        for (build in listOf(null, b.copy(packageName = "synthetic.other"), b.copy(versionName = null),
            b.copy(versionName = ""), b.copy(versionName = "  "), b.copy(versionCode = null),
            b.copy(versionCode = 0), b.copy(versionCode = -1), b.copy(versionCode = b.versionCode!! + 1),
            b.copy(versionName = b.versionName + ".suffix"))) {
            val f = ProfileRuleFixture().apply { observed = build }
            assertNull(f.loader().resolve())
            assertTrue(f.opens.isEmpty())
        }
    }

    @Test fun sameNameWithDifferentLongCodeIsRejectedWithoutTruncation() {
        val b = ProfileRuleFixture.build
        val f = ProfileRuleFixture().apply { observed = b.copy(versionCode = b.versionCode!! + (1L shl 32)) }
        assertNull(f.loader().resolve()); assertTrue(f.opens.isEmpty())
    }

    @Test fun queryExceptionsFailClosedAndFatalErrorsPropagate() {
        for (failure in listOf(SecurityException("private"), IllegalStateException("private"))) {
            val f = ProfileRuleFixture().apply { queryFailure = failure }
            assertNull(f.loader().resolve()); assertTrue(f.opens.isEmpty())
        }
        val fatal = AssertionError("synthetic fatal")
        try {
            ProductionProfileRules({ throw fatal }, { error("Unexpected asset") }).resolve()
            fail("Fatal errors must not be swallowed")
        } catch (caught: AssertionError) { assertSame(fatal, caught) }
    }

    @Test fun missingReadFailureAndCloseFailureNeverFallBack() {
        val f = ProfileRuleFixture()
        for (open in listOf<(String) -> InputStream>(
            { throw FileNotFoundException("private") },
            { object : InputStream() { override fun read(): Int = throw FileNotFoundException("read") } },
            { object : java.io.ByteArrayInputStream(f.json.toByteArray()) {
                override fun close() { throw IllegalStateException("close") }
            } },
        )) {
            var attempts = 0
            assertNull(ProductionProfileRules({ ProfileRuleFixture.build }, { attempts++; open(it) },
                listOf(f.entry())).resolve())
            assertEquals(1, attempts)
        }
    }

    @Test fun strictSharedLoaderDoesNotReadSample() {
        val opens = mutableListOf<String>()
        try {
            RuleConfigLoader.fromAssetSource("missing.json") { opens.add(it); throw FileNotFoundException() }
            fail("Missing explicit asset accepted")
        } catch (_: RuleConfigException) { assertEquals(listOf("missing.json"), opens) }
    }

    @Test fun unlistedOrConflictingEntriesNeverOpenAsset() {
        val f = ProfileRuleFixture()
        for (entries in listOf(emptyList(), listOf(f.entry(), f.entry()),
            listOf(f.entry(), f.entry().copy(fileName = "wework-profile/conflict.json")))) {
            assertNull(f.loader(entries).resolve())
        }
        assertTrue(f.opens.isEmpty())
    }

    @Test fun sampleDefaultTraversalAndInvalidDigestAreNotAdmitted() {
        val f = ProfileRuleFixture()
        for (path in listOf(RuleConfigLoader.SAMPLE_FILE, RuleConfigLoader.DEFAULT_FILE,
            "wework-profile/sample.json", "../profile.json", "/profile.json", "wework-profile/sub/x.json")) {
            assertNull(f.loader(listOf(f.entry().copy(fileName = path))).resolve())
        }
        assertNull(f.loader(listOf(f.entry().copy(sha256 = "bad"))).resolve())
        assertTrue(f.opens.isEmpty())
    }

    @Test fun digestMismatchDoesNotAcceptDifferentParseableRules() {
        val f = ProfileRuleFixture()
        val reviewed = f.entry()
        f.json = f.json.replace("synthetic:name", "synthetic:other-name")
        assertNull(f.loader(listOf(reviewed)).resolve())
        assertEquals(listOf(f.asset), f.opens)
    }

    @Test fun parseErrorsUnknownKeysAndDuplicateSelectorIdsRefuse() {
        for (json in listOf("{", ProfileRuleFixture.json().replace("\"version\":1", "\"version\":2"),
            ProfileRuleFixture.json().replace("\"version\":1", "\"typo\":1,\"version\":1"),
            ProfileRuleFixture.json().replace("wework.me.corp", "wework.me.name"))) {
            assertNull(ProfileRuleFixture().apply { this.json = json }.loader().resolve())
        }
    }

    @Test fun duplicateObjectKeysIncludingEscapedEquivalentKeysRefuse() {
        for (json in listOf(
            ProfileRuleFixture.json().replace("\"version\":1", "\"version\":1,\"version\":1"),
            ProfileRuleFixture.json().replace("\"version\":1", "\"ver\\u0073ion\":1,\"version\":1"),
            ProfileRuleFixture.json().replace("\"resourceId\":\"synthetic:name\"",
                "\"resourceId\":\"synthetic:bad\",\"resourceId\":\"synthetic:name\""))) {
            assertNull(ProfileRuleFixture().apply { this.json = json }.loader().resolve())
        }
    }

    @Test fun everyRequiredSelectorMustBeExplicitAndNoUnrelatedSelectorIsAdmitted() {
        for (id in ProfileRuleFixture.ids) {
            val f = ProfileRuleFixture().apply { json = json.replace(id, "wework.unrelated") }
            assertNull(f.loader().resolve())
        }
    }

    @Test fun emptyBlankClassOnlyAndKnownPlaceholderSelectorsRefuse() {
        for (match in listOf("{}", "{\"textContains\":\"\"}", "{\"text\":\" \"}",
            "{\"className\":\"android.widget.TextView\"}",
            "{\"resourceId\":\"com.tencent.wework:id/me_name\"}",
            "{\"resourceId\":\"com.tencent.wework:id/me_corp\"}")) {
            val f = ProfileRuleFixture().apply {
                json = json.replace("{\"resourceId\":\"synthetic:name\"}", match)
            }
            assertNull(f.loader().resolve())
        }
    }

    @Test fun malformedChainDoesNotFallBackToDefaultSelector() {
        val f = ProfileRuleFixture().apply { json = json.replace("\"chain\":[]",
            "\"chain\":[{\"rel\":\"child\",\"match\":{\"textContains\":\"\"}}]") }
        assertNull(f.loader().resolve())
    }

    @Test fun oversizedAssetReadsAtMostLimitPlusOneAndCloses() {
        val f = ProfileRuleFixture()
        var supplied = 0; var closes = 0
        val stream = object : java.io.ByteArrayInputStream(ByteArray(128 * 1024) { 32 }) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it > 0) supplied += it }
            override fun close() { closes++; super.close() }
        }
        assertNull(ProductionProfileRules({ ProfileRuleFixture.build }, { stream }, listOf(f.entry())).resolve())
        assertEquals(64 * 1024 + 1, supplied)
        assertEquals(1, closes)
    }

    @Test fun malformedUtf8IsRejectedEvenWithAnExactReviewedDigest() {
        val f = ProfileRuleFixture()
        val split = f.json.split("synthetic:name")
        for (bad in listOf(byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf(0xff.toByte()))) {
            val bytes = split[0].toByteArray() + bad + split[1].toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            var closes = 0
            val loader = ProductionProfileRules({ ProfileRuleFixture.build }, {
                object : java.io.ByteArrayInputStream(bytes) {
                    override fun close() { closes++; super.close() }
                }
            }, listOf(f.entry().copy(sha256 = hash)))
            assertNull(loader.resolve())
            assertEquals(1, closes)
        }
    }

    @Test fun exactSizeLimitIsAccepted() {
        val f = ProfileRuleFixture().apply { json = json.padEnd(64 * 1024, ' ') }
        assertNotNull(f.loader().resolve())
    }

    @Test fun shortAndZeroLengthReadsStillLoadAndClose() {
        val f = ProfileRuleFixture()
        var zero = true; var closes = 0
        val loader = ProductionProfileRules({ ProfileRuleFixture.build }, {
            object : java.io.ByteArrayInputStream(f.json.toByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (zero) { zero = false; return 0 }
                    return super.read(buffer, offset, minOf(3, length))
                }
                override fun close() { closes++; super.close() }
            }
        }, listOf(f.entry()))
        assertNotNull(loader.resolve()); assertEquals(1, closes)
    }

    @Test fun legalEscapesAndRepeatedKeysInDifferentObjectsAreAccepted() {
        val f = ProfileRuleFixture().apply {
            json = json.replace("\"version\":1",
                """"_comment":"quote=\" slash=\\ delimiters={[:}]","version":1""")
                .replace("synthetic:name", "synthetic:na\\u006de")
        }
        val rules = f.loader().resolve()
        assertNotNull(rules)
        assertEquals("synthetic:name", rules!!.def("wework.me.name").match.resourceId)
    }

    @Test fun inheritedParserDepthLimitRefusesWithoutASecondParser() {
        val f = ProfileRuleFixture().apply {
            json = json.replace("\"version\":1", "\"_nested\":" + "[".repeat(66) + "0" +
                "]".repeat(66) + ",\"version\":1")
        }
        assertNull(f.loader().resolve())
    }
}

internal class ProfileRuleFixture {
    val asset = "wework-profile/synthetic-profile.json"
    var json = json()
    var observed: ProductionProfileRules.WeComBuild? = build
    var queryFailure: Exception? = null
    var reads = 0
    val opens = mutableListOf<String>()
    fun entry() = ProductionProfileRules.ReviewedAsset(build, asset,
        MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) })
    fun loader(entries: List<ProductionProfileRules.ReviewedAsset> = listOf(entry())) = ProductionProfileRules(
        { reads++; queryFailure?.let { throw it }; observed },
        { opens.add(it); if (it != asset) throw FileNotFoundException(); json.byteInputStream() }, entries)
    companion object {
        val build = ProductionProfileRules.WeComBuild("com.tencent.wework", "synthetic-profile-1", 7L)
        val ids = listOf("wework.nav.contacts_tab", "wework.nav.me_tab", "wework.me.name", "wework.me.corp")
        fun json() = """{"version":1,"selectors":[
            {"id":"wework.nav.contacts_tab","match":{"resourceId":"synthetic:contacts"},"chain":[]},
            {"id":"wework.nav.me_tab","match":{"resourceId":"synthetic:me"},"chain":[]},
            {"id":"wework.me.name","match":{"resourceId":"synthetic:name"},"chain":[]},
            {"id":"wework.me.corp","match":{"resourceId":"synthetic:corp"},"chain":[]}
        ]}""".trimIndent()
    }
}
