package com.zerobias.buildtools.util

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * What an npm registry serves, asked through the npm CLI. npm picks the registry and the
 * credentials for each package from its own configuration, so the answer is the one an install
 * with that configuration gets.
 */
object NpmRegistry {

    /** A package name as a registry takes it, with or without a scope. */
    private val PACKAGE_NAME = Regex("""(?:@[a-z0-9~-][a-z0-9._~-]*/)?[a-z0-9~-][a-z0-9._~-]*""", RegexOption.IGNORE_CASE)

    private val EXACT_VERSION = Regex("""\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?""")

    private val WHITESPACE = Regex("""\s+""")

    private const val LOOKUPS_AT_ONCE = 8
    private const val SECONDS_FOR_ONE = 90L
    private const val MINUTES_FOR_ALL = 10L

    private val mapper = ObjectMapper()

    /**
     * A check for [NpmShrinkwrap.stage]: of the locked packages it is handed, the ones the registry
     * lists under that exact name and version, with the locked integrity. npm runs in [directory],
     * so it reads the `.npmrc` a publish from there reads. [nodeBinDir], when given, is where `npm`
     * and `node` are taken from, as the plugins' npm tasks take them.
     *
     * A package is left out whenever the answer is not a clear yes: the version is not listed, the
     * integrity differs, npm fails or takes too long. [warn] hears when npm could not be started.
     */
    fun serves(directory: File, nodeBinDir: String? = null, warn: (String) -> Unit = {}): (Set<NpmShrinkwrap.Locked>) -> Set<NpmShrinkwrap.Locked> = { locked ->
        val unstartable = AtomicReference<String?>()
        val pool = Executors.newFixedThreadPool(minOf(LOOKUPS_AT_ONCE, maxOf(1, locked.size)))
        try {
            val lookups = locked.map { one ->
                Callable {
                    try {
                        one.takeIf { lists(it, directory, nodeBinDir) }
                    } catch (e: IOException) {
                        unstartable.compareAndSet(null, e.message)
                        null
                    }
                }
            }
            val listed = pool.invokeAll(lookups, MINUTES_FOR_ALL, TimeUnit.MINUTES).mapNotNullTo(LinkedHashSet()) { lookup ->
                runCatching { lookup.get() }.getOrNull()
            }
            unstartable.get()?.let { warn("npm could not be run to ask the registry what it serves: ${it.lineSequence().firstOrNull()}") }
            listed
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Whether the registry lists [locked], by `npm view <name>@<version> dist.integrity dist.shasum`.
     * A name or version that is not plainly one is never handed to npm.
     */
    private fun lists(locked: NpmShrinkwrap.Locked, directory: File, nodeBinDir: String?): Boolean {
        if (!PACKAGE_NAME.matches(locked.name) || !EXACT_VERSION.matches(locked.version)) return false
        val npm = nodeBinDir?.let { File(it, "npm").path } ?: "npm"
        val command = listOf(npm, "view", "--json", "--no-update-notifier", "--", "${locked.name}@${locked.version}", "dist.integrity", "dist.shasum")
        val builder = ProcessBuilder(command).directory(directory).redirectError(ProcessBuilder.Redirect.DISCARD)
        if (nodeBinDir != null) builder.environment()["PATH"] = nodeBinDir + File.pathSeparator + (System.getenv("PATH") ?: "")
        val process = builder.start()
        try {
            process.outputStream.close()
            if (!process.waitFor(SECONDS_FOR_ONE, TimeUnit.SECONDS) || process.exitValue() != 0) return false
            val answer = try {
                mapper.readTree(process.inputStream.readBytes())
            } catch (_: Exception) {
                null
            }
            return matches(answer, locked.integrity)
        } finally {
            process.destroyForcibly()
        }
    }

    /**
     * Whether npm's [answer] names one of the hashes in [integrity]. The answer is an object with
     * `dist.integrity` and `dist.shasum`, or the bare value when the registry has only one of them.
     * A locked sha1 is compared with the shasum, which is the same hash in hex.
     */
    private fun matches(answer: JsonNode?, integrity: String): Boolean {
        val theirs = when {
            answer == null -> return false
            answer.isTextual -> listOf(answer.asText())
            else -> listOfNotNull(answer.get("dist.integrity")?.takeIf { it.isTextual }?.asText(), answer.get("dist.shasum")?.takeIf { it.isTextual }?.asText())
        }.flatMap { it.split(WHITESPACE) }.filter { it.isNotEmpty() }.toSet()
        return integrity.split(WHITESPACE).filter { it.isNotEmpty() }.any { hash -> hash in theirs || sha1Hex(hash)?.let { it in theirs } == true }
    }

    /** The hex form of a `sha1-<base64>` hash, or null for any other. */
    private fun sha1Hex(hash: String): String? {
        if (!hash.startsWith("sha1-")) return null
        return try {
            Base64.getDecoder().decode(hash.removePrefix("sha1-")).joinToString("") { "%02x".format(it) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
