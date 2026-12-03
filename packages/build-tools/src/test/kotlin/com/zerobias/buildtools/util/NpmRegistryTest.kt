package com.zerobias.buildtools.util

import com.zerobias.buildtools.util.NpmShrinkwrap.Locked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64

/**
 * [NpmRegistry.serves] against a stand-in `npm`: a script that logs how it was called and answers
 * `npm view` from a table. `ShrinkwrapPublishFunctionalTest` runs the real npm against a registry.
 */
class NpmRegistryTest {

    @TempDir
    lateinit var tmp: File

    private val project get() = File(tmp, "project").apply { mkdirs() }

    private val bin get() = File(tmp, "bin").apply { mkdirs() }

    private val calls get() = File(bin, "calls.log").takeIf { it.exists() }?.readLines().orEmpty()

    /**
     * Puts an `npm` into [bin] that answers a lookup of each spec in [answers] with that exit code
     * and output, and any other spec the way npm reports a version the registry does not list.
     */
    private fun fakeNpm(answers: Map<String, Pair<Int, String>>, secondsEach: String = "0"): String {
        val script = StringBuilder("#!/usr/bin/env bash\n")
        script.append("printf '%s|%s\\n' \"\$PWD\" \"\$*\" >> '${bin.absolutePath}/calls.log'\nsleep $secondsEach\ncase \"\$5\" in\n")
        for ((spec, answer) in answers) script.append("  '$spec') printf '%s' '${answer.second}'; exit ${answer.first} ;;\n")
        script.append("  *) printf '%s' '{\"error\":{\"code\":\"E404\",\"summary\":\"No match found\"}}'; exit 1 ;;\nesac\n")
        File(bin, "npm").apply { writeText(script.toString()); setExecutable(true) }
        return bin.absolutePath
    }

    private fun listed(integrity: String, shasum: String = "00") = 0 to """{"dist.integrity":"$integrity","dist.shasum":"$shasum"}"""

    @Test
    fun `serves returns the packages the registry lists with the locked integrity`() {
        val sha1 = ByteArray(20) { (it * 7).toByte() }
        val same = Locked("@scope/same", "1.0.0", "sha512-AAA")
        val bare = Locked("bare", "2.0.0-rc.1", "sha512-BARE")
        val bySha1 = Locked("@scope/sha1", "1.0.0", "sha1-" + Base64.getEncoder().encodeToString(sha1))
        val oneOfTwo = Locked("@scope/two", "1.0.0", "sha1-AAAA sha512-TWO")
        val otherBytes = Locked("@scope/other-bytes", "1.0.0", "sha512-LOCKED")
        val unlisted = Locked("@scope/unlisted", "1.0.40", "sha512-AAA")
        val garbled = Locked("@scope/garbled", "1.0.0", "sha512-AAA")
        val silent = Locked("@scope/silent", "1.0.0", "sha512-AAA")
        val failedWithAnswer = Locked("@scope/failed", "1.0.0", "sha512-AAA")
        val npm = fakeNpm(
            mapOf(
                "@scope/same@1.0.0" to listed("sha512-AAA"),
                "bare@2.0.0-rc.1" to (0 to "\"sha512-BARE\""),
                "@scope/sha1@1.0.0" to (0 to """{"dist.shasum":"${sha1.joinToString("") { "%02x".format(it) }}"}"""),
                "@scope/two@1.0.0" to listed("sha512-TWO"),
                "@scope/other-bytes@1.0.0" to listed("sha512-REBUILT"),
                "@scope/garbled@1.0.0" to (0 to "not json"),
                "@scope/silent@1.0.0" to (0 to ""),
                "@scope/failed@1.0.0" to (1 to """{"dist.integrity":"sha512-AAA"}"""),
            )
        )
        val warnings = mutableListOf<String>()

        val served = NpmRegistry.serves(project, npm) { warnings += it }(
            setOf(same, bare, bySha1, oneOfTwo, otherBytes, unlisted, garbled, silent, failedWithAnswer)
        )

        assertEquals(setOf(same, bare, bySha1, oneOfTwo), served)
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `serves runs npm view in the directory, with the package after the end of the options`() {
        val npm = fakeNpm(mapOf("@scope/same@1.0.0" to listed("sha512-AAA")))

        NpmRegistry.serves(project, npm)(setOf(Locked("@scope/same", "1.0.0", "sha512-AAA")))

        assertEquals(listOf("${project.canonicalPath}|view --json --no-update-notifier -- @scope/same@1.0.0 dist.integrity dist.shasum"), calls)
    }

    /** A lockfile is input: what it calls a name or a version reaches npm only when it plainly is one. */
    @Test
    fun `serves never hands npm a name or a version that is not plainly one`() {
        val npm = fakeNpm(emptyMap())
        val odd = setOf(
            Locked("--registry=http://elsewhere.test", "1.0.0", "sha512-AAA"),
            Locked("../somewhere", "1.0.0", "sha512-AAA"),
            Locked("@scope/two words", "1.0.0", "sha512-AAA"),
            Locked("@scope/name@1.0.0", "1.0.0", "sha512-AAA"),
            Locked("", "1.0.0", "sha512-AAA"),
            Locked("@scope/name", "", "sha512-AAA"),
            Locked("@scope/name", "latest", "sha512-AAA"),
            Locked("@scope/name", "1.0", "sha512-AAA"),
            Locked("@scope/name", "^1.0.0", "sha512-AAA"),
            Locked("@scope/name", "1.0.0 --registry=http://elsewhere.test", "sha512-AAA"),
        )

        assertEquals(emptySet<Locked>(), NpmRegistry.serves(project, npm)(odd))
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `serves confirms nothing and says so when npm cannot be started`() {
        val empty = File(tmp, "no-npm-here").apply { mkdirs() }.absolutePath
        val warnings = mutableListOf<String>()

        val served = NpmRegistry.serves(project, empty) { warnings += it }(
            setOf(Locked("@scope/same", "1.0.0", "sha512-AAA"), Locked("@scope/other", "1.0.0", "sha512-BBB"))
        )

        assertEquals(emptySet<Locked>(), served)
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().startsWith("npm could not be run to ask the registry what it serves: "), warnings.single())
    }

    @Test
    fun `serves asks nothing when it is handed nothing`() {
        val npm = fakeNpm(emptyMap())

        assertEquals(emptySet<Locked>(), NpmRegistry.serves(project, npm)(emptySet()))
        assertFalse(File(bin, "calls.log").exists())
    }

    /** A collectorbot locks about fifty first-party versions, so the lookups run side by side. */
    @Test
    fun `serves looks many packages up side by side`() {
        val many = (1..40).map { Locked("@scope/pkg-$it", "1.0.$it", "sha512-$it") }
        val npm = fakeNpm(many.associate { "${it.name}@${it.version}" to listed(it.integrity) }, secondsEach = "0.3")

        val started = System.nanoTime()
        val served = NpmRegistry.serves(project, npm)(many.toSet())
        val seconds = (System.nanoTime() - started) / 1e9

        assertEquals(many.toSet(), served)
        assertEquals(40, calls.size)
        assertTrue(seconds < 9.0, "40 lookups of 0.3 s took $seconds s, as long as one after another")
    }
}
