package com.zerobias.buildtools.util

import com.fasterxml.jackson.core.util.DefaultIndenter
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter
import com.fasterxml.jackson.core.util.Separators
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.ObjectWriter
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.File
import java.net.URI

/**
 * The `npm-shrinkwrap.json` a package publishes: its lockfile without the registry URLs.
 *
 * npm downloads a locked dependency from the `resolved` URL its lockfile records, whatever registry
 * the installing machine's `.npmrc` maps that scope to. A shrinkwrap published with those URLs
 * sends every consumer to the registry the publisher installed from. Some of our packages live on
 * GitHub Packages and reach everyone else through pkg.zerobias.org, so a recorded GitHub URL fails
 * for a consumer outside the GitHub org. Without `resolved`, npm looks each `name@version` up in
 * the registry the consumer configured. The locked `version` and `integrity` stay, so the install
 * is still exact and verified.
 *
 * A URL goes only when npm installs the entry the same way without it. Four things have to hold:
 *
 * - Every spec that asks for the package is a version or a range. npm accepts a locked entry for
 *   a dist-tag (`latest`) or a tarball URL only while the entry has a URL. Without one, `npm ci`
 *   asks the registry what the tag means today, and fails once that is not the locked version.
 * - The entry has an `integrity`. That is what npm checks the consumer's download against. Without
 *   it the URL is all that says which tarball was locked.
 * - The URL is the registry download of the very package the entry installs. Any other URL may be
 *   the only place that tarball exists.
 * - The registry lists that version under the package's name, with the locked integrity. A publish
 *   asks it ([NpmRegistry.serves]), because a registry can still serve a tarball at its URL after
 *   the version has gone from the list npm resolves a name with. The public npm registry is not
 *   asked.
 *
 * git, `file:` and workspace-link entries are never touched.
 *
 * npm's own `omit-lockfile-registry-resolved` setting writes the same file when every dependency
 * is asked for by version or range and the registry confirms each one. It also drops the URL of a
 * package asked for by dist-tag, and of a version the registry no longer lists, which are the two
 * cases `npm ci` then fails on, so here those URLs stay. The platform dataloader strips at install
 * time as well (`stripRegistryResolved` in dataloader/src/importer/lockfile.ts), by a blunter rule:
 * every http URL goes.
 */
object NpmShrinkwrap {

    private val REMOTE_URL = Regex("^https?://")

    /** The public npm registry. A version it has served stays listed, so nothing is asked about its URLs. */
    private const val PUBLIC_REGISTRY = "registry.npmjs.org"

    /** A spec that ends like this names a tarball file to npm, whatever the rest of it looks like. */
    private val TARBALL_FILE = Regex("""\.(?:tgz|tar\.gz|tar)$""", RegexOption.IGNORE_CASE)

    /** An `npm:<name>@<spec>` alias. The group is the spec it gives the registry. */
    private val ALIAS = Regex("""npm:(?:@[^/@\s]+/)?[^/@\s]+(?:@(.*))?""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** The fields of package.json, and of a `packages` entry, that map a dependency's name to the spec asking for it. */
    private val SPEC_MAPS = listOf("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")

    /** node-semver reads no identifier longer than this, so a longer spec is not taken for a range. */
    private const val LONGEST_SPEC = 250

    /**
     * The versions and ranges node-semver reads: `1.2.3`, `^1.2`, `>=1 <3`, `1.x || 2.0.0-rc.1`,
     * `1.2.3 - 2`. It is narrower than node-semver on purpose and leaves out its lenient forms,
     * such as `1.2.3beta`, or a range with a word in it that node-semver skips. Taking a range for
     * something else only keeps a URL. Taking a dist-tag for a range would drop one npm needs.
     */
    private val VERSION_OR_RANGE: Regex = run {
        val number = """(?:0|[1-9]\d{0,14}|[xX*])"""
        val identifiers = """[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*"""
        val version = """[v=]*$number(?:\.$number(?:\.$number(?:-$identifiers)?(?:\+$identifiers)?)?)?"""
        val comparator = """(?:(?:[<>]=?|=|\^|~>?)\s*)?$version"""
        val alternative = """(?:$version\s+-\s+$version|$comparator(?:\s+$comparator)*)"""
        Regex("""\s*(?:$alternative(?:\s*\|\|\s*$alternative)*)?\s*""")
    }

    private val BYTE_ORDER_MARK = Char(0xFEFF).toString()

    private val mapper = ObjectMapper()

    /** Writes JSON the way npm writes a lockfile: two-space indent, `"key": value`, `{}` when empty. */
    private val npmStyle: ObjectWriter = run {
        val separators = Separators.createDefaultInstance()
            .withObjectFieldValueSpacing(Separators.Spacing.AFTER)
            .withObjectEmptySeparator("")
            .withArrayEmptySeparator("")
        val indenter = DefaultIndenter("  ", "\n")
        val printer = DefaultPrettyPrinter(separators).apply {
            indentObjectsWith(indenter)
            indentArraysWith(indenter)
        }
        mapper.writer(printer)
    }

    /** A locked package that a registry has to serve under its name once its URL is gone. */
    data class Locked(val name: String, val version: String, val integrity: String)

    /** A lockfile's text once its registry URLs are gone, and how many there were. */
    private class Stripped(val json: String, val removed: Int)

    /**
     * One pass over a lockfile. [tied] maps each dependency name that keeps its URLs to a spec that
     * asks for it by dist-tag or URL. It is null when nothing says what the package itself asks
     * for, and then every URL stays. [asksRegistry] says whether a registry is there to confirm
     * what it serves. [leaving] holds the entries whose URL can go, each with the package the
     * registry has to confirm first, or null when nothing has to be asked. The other fields collect
     * what stayed, for the log.
     */
    private class Pass(val tied: Map<String, String>?, val asksRegistry: Boolean) {
        val leaving = ArrayList<Pair<ObjectNode, Locked?>>()
        val keptForSpec = sortedSetOf<String>()
        val keptForIntegrity = linkedSetOf<String>()
        val keptForLayout = linkedSetOf<String>()
        val keptForRegistry = sortedSetOf<String>()
        var keptForRoot = 0
    }

    /**
     * Writes [lockfile] to [shrinkwrap] without its registry URLs, replacing a shrinkwrap already
     * there. A lockfile with no URLs to remove, or one that can't be parsed, is copied as it is:
     * staging did that before, and a release should not stop over this.
     *
     * The specs that decide which URLs stay are read from the lockfile and from the `package.json`
     * next to it. [warn] hears why a lockfile could not be parsed, and which http URLs stayed in
     * the shrinkwrap.
     *
     * [served], when given, is handed the locked packages whose URL is about to go and returns the
     * ones the registry serves under that name, version and integrity ([NpmRegistry.serves]). The
     * rest keep their URL. Packages recorded on the public npm registry are not handed to it.
     *
     * @return the number of URLs removed
     */
    fun stage(lockfile: File, shrinkwrap: File, served: ((Set<Locked>) -> Set<Locked>)? = null, warn: (String) -> Unit = {}): Int {
        val bytes = lockfile.readBytes()
        val stripped = strip(bytes, lockfile, warn, served)
        if (stripped == null) {
            shrinkwrap.writeBytes(bytes)
            return 0
        }
        shrinkwrap.writeText(stripped.json)
        return stripped.removed
    }

    /**
     * Rewrites a committed [shrinkwrap] without its registry URLs, for the length of a publish.
     * [warn] hears what [stage]'s does, and [served] is asked what [stage]'s is.
     *
     * @return the file's original bytes, to write back once the publish is over, or null when the
     *   file was left alone: it is missing, has no URLs to remove, or can't be parsed
     */
    fun stripInPlace(shrinkwrap: File, served: ((Set<Locked>) -> Set<Locked>)? = null, warn: (String) -> Unit = {}): ByteArray? {
        if (!shrinkwrap.isFile) return null
        val original = shrinkwrap.readBytes()
        val stripped = strip(original, shrinkwrap, warn, served) ?: return null
        shrinkwrap.writeText(stripped.json)
        return original
    }

    /**
     * Whether npm puts the `npm-shrinkwrap.json` next to [packageJson] into the tarball. npm 9 and
     * later pack it when package.json has no `files` list, or when the list names it. Answers yes
     * whenever it can't tell: for a list entry with a wildcard, and for a package.json it can't read.
     */
    fun isPacked(packageJson: File): Boolean {
        val files = readJson(packageJson)?.get("files") ?: return true
        if (!files.isArray) return true
        return files.any { entry ->
            val path = entry.asText().trim().removePrefix("./").trim('/')
            !entry.isTextual || path.isEmpty() || path == "." || path.any { it in "*?[]{}!\\" } ||
                path.equals("npm-shrinkwrap.json", ignoreCase = true)
        }
    }

    /**
     * Whether [spec] asks the registry for a version or a range, which npm checks a locked entry
     * against by comparing versions. An alias (`npm:<name>@<spec>`) is judged by the spec it carries.
     * Everything else is false: a dist-tag, a URL, a git or file spec, and a spec this can't read.
     */
    internal fun asksForVersion(spec: String): Boolean {
        val asked = ALIAS.matchEntire(spec)?.let { it.groupValues[1] } ?: spec
        return asked.length <= LONGEST_SPEC && !TARBALL_FILE.containsMatchIn(asked) && VERSION_OR_RANGE.matches(asked)
    }

    /** The JSON in [file], or null when the file is missing or is not JSON. */
    private fun readJson(file: File): JsonNode? = try {
        if (file.isFile) mapper.readTree(file.readText().removePrefix(BYTE_ORDER_MARK)) else null
    } catch (_: Exception) {
        null
    }

    /**
     * The lockfile in [bytes] without its registry URLs, or null when there is nothing to change:
     * it has none to remove, or it is not JSON. [file] is where the lockfile is, which names it in
     * what [warn] hears and locates its `package.json`. [served] is [stage]'s.
     */
    private fun strip(bytes: ByteArray, file: File, warn: (String) -> Unit, served: ((Set<Locked>) -> Set<Locked>)?): Stripped? {
        val lockfile: JsonNode = try {
            mapper.readTree(String(bytes, Charsets.UTF_8).removePrefix(BYTE_ORDER_MARK))
        } catch (e: Exception) {
            warn("${file.name} is not valid JSON, so its registry URLs stay: ${e.message?.lineSequence()?.firstOrNull()}")
            return null
        } ?: return null

        val packageJson = readJson(File(file.absoluteFile.parentFile, "package.json")) as? ObjectNode
        val pass = Pass(namesTiedToTheirUrl(lockfile, packageJson), served != null)
        sortDependencyTree(lockfile.get("dependencies"), pass, "")
        (lockfile.get("packages") as? ObjectNode)?.fields()?.forEach { (path, entry) ->
            val folder = path.substringAfterLast("node_modules/")
            val name = entry.get("name")?.takeIf { it.isTextual }?.asText() ?: folder
            sortEntry(entry, folder, name, entry.textOf("version"), pass, path)
        }
        val removed = removeUrls(pass, served, file.name, warn)
        report(file.name, pass, warn)
        return if (removed == 0) null else Stripped(npmStyle.writeValueAsString(lockfile) + "\n", removed)
    }

    /**
     * Drops the `resolved` of every entry in [pass] whose URL can go, after [served] has confirmed
     * the ones it has to. An entry it does not confirm keeps its URL, and so do all of them when
     * it fails. [name] is the lockfile's, for [warn].
     *
     * @return the number of URLs removed
     */
    private fun removeUrls(pass: Pass, served: ((Set<Locked>) -> Set<Locked>)?, name: String, warn: (String) -> Unit): Int {
        val asked = pass.leaving.mapNotNullTo(LinkedHashSet()) { it.second }
        val confirmed = if (served == null || asked.isEmpty()) asked else try {
            served(asked)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            warn("$name: the registry could not be asked what it serves: ${e.message?.lineSequence()?.firstOrNull()}")
            emptySet()
        }
        var removed = 0
        for ((entry, locked) in pass.leaving) {
            if (locked == null || locked in confirmed) {
                entry.remove("resolved")
                removed++
            } else {
                pass.keptForRegistry += "${locked.name}@${locked.version}"
            }
        }
        return removed
    }

    /** Tells [warn] which URLs stayed in the lockfile called [name], one line for each reason. */
    private fun report(name: String, pass: Pass, warn: (String) -> Unit) {
        if (pass.keptForRoot > 0) {
            warn("$name keeps its ${pass.keptForRoot} registry URL(s): no package.json next to it says how the package asks for its dependencies")
        }
        if (pass.keptForSpec.isNotEmpty()) {
            val shown = pass.keptForSpec.take(5).joinToString(", ") { "$it (${pass.tied?.get(it)})" }
            val more = (pass.keptForSpec.size - 5).takeIf { it > 0 }?.let { " and $it more" } ?: ""
            warn(
                "$name keeps the URL of ${pass.keptForSpec.size} package(s) asked for by dist-tag or URL, which npm installs " +
                    "from a lockfile only by that URL. Ask for a version range to let them follow .npmrc: $shown$more"
            )
        }
        if (pass.keptForIntegrity.isNotEmpty()) {
            val shown = pass.keptForIntegrity.take(5).joinToString(", ")
            val more = (pass.keptForIntegrity.size - 5).takeIf { it > 0 }?.let { " and $it more" } ?: ""
            warn("$name keeps the URL of ${pass.keptForIntegrity.size} package(s) locked without an integrity, which nothing else would check the download against: $shown$more")
        }
        if (pass.keptForLayout.isNotEmpty()) {
            val shown = pass.keptForLayout.take(5).joinToString("; ")
            warn("$name keeps ${pass.keptForLayout.size} URL(s) that are not the registry download of the package they install: $shown")
        }
        if (pass.keptForRegistry.isNotEmpty()) {
            val shown = pass.keptForRegistry.take(5).joinToString(", ")
            val more = (pass.keptForRegistry.size - 5).takeIf { it > 0 }?.let { " and $it more" } ?: ""
            warn(
                "$name keeps the URL of ${pass.keptForRegistry.size} package(s) that the registry did not confirm it serves " +
                    "under that name, version and integrity, so only the URL is known to work: $shown$more"
            )
        }
    }

    /**
     * The dependency names npm installs from a lockfile only by their URL, each with a spec that
     * makes it so: one that is not a version or range. Specs are read from every `packages` entry
     * (lockfile v2 and v3), from each entry's `requires` (v1), and from [packageJson], whose
     * `overrides` replace specs anywhere in the tree.
     *
     * @return null when neither [packageJson] nor a root `packages` entry says what the package
     *   itself asks for
     */
    private fun namesTiedToTheirUrl(lockfile: JsonNode, packageJson: ObjectNode?): Map<String, String>? {
        val packages = lockfile.get("packages") as? ObjectNode
        if (packageJson == null && packages?.get("") !is ObjectNode) return null
        val tied = HashMap<String, String>()
        fun collect(specs: JsonNode?) {
            (specs as? ObjectNode)?.fields()?.forEach { (name, spec) ->
                if (!spec.isTextual || !asksForVersion(spec.asText())) tied.putIfAbsent(name, spec.asText())
            }
        }
        fun walk(dependencies: JsonNode?) {
            (dependencies as? ObjectNode)?.forEach { entry ->
                collect(entry.get("requires"))
                walk(entry.get("dependencies"))
            }
        }
        packages?.forEach { entry -> SPEC_MAPS.forEach { collect(entry.get(it)) } }
        walk(lockfile.get("dependencies"))
        SPEC_MAPS.forEach { collect(packageJson?.get(it)) }
        collectOverrides(packageJson?.get("overrides"), null, packageJson, tied)
        return tied
    }

    /**
     * Adds to [tied] each name that [overrides], a package.json `overrides` object, gives a spec
     * that is not a version or range. A key is a package name, with or without `@<range>`, and `.`
     * stands for the package the enclosing key ([parent]) names. A `$name` value means the spec
     * [packageJson] itself has for `name`.
     */
    private fun collectOverrides(overrides: JsonNode?, parent: String?, packageJson: ObjectNode?, tied: MutableMap<String, String>) {
        (overrides as? ObjectNode)?.fields()?.forEach { (key, value) ->
            val name = if (key == ".") parent else key.substring(0, key.lastIndexOf('@').takeIf { it > 0 } ?: key.length)
            if (value.isObject) {
                collectOverrides(value, name, packageJson, tied)
            } else if (name != null) {
                val text = value.asText()
                val specs = if (text.startsWith("$")) SPEC_MAPS.mapNotNull { packageJson?.get(it)?.get(text.substring(1))?.asText() } else listOf(text)
                if (!value.isTextual || specs.isEmpty() || !specs.all(::asksForVersion)) tied.putIfAbsent(name, text)
            }
        }
    }

    /**
     * Walks a v1 `dependencies` tree, which v2 carries next to `packages`, and every tree nested in
     * it. An alias records what it installs as `npm:<name>@<version>` in `version`.
     */
    private fun sortDependencyTree(dependencies: JsonNode?, pass: Pass, parents: String) {
        (dependencies as? ObjectNode)?.fields()?.forEach { (folder, entry) ->
            val version = entry.textOf("version")
            val alias = version?.takeIf { it.startsWith("npm:") }?.removePrefix("npm:")
            val at = alias?.lastIndexOf('@')?.takeIf { it > 0 }
            val name = if (alias == null) folder else if (at == null) alias else alias.substring(0, at)
            val installed = if (alias == null) version else at?.let { alias.substring(it + 1) }
            sortEntry(entry, folder, name, installed, pass, "$parents$folder")
            sortDependencyTree(entry.get("dependencies"), pass, "$parents$folder > ")
        }
    }

    /**
     * Sorts one entry in [pass]: its `resolved` can go when npm installs it the same way without,
     * and else it stays, noted under the reason. [folder] is the name the entry is installed under
     * and asked for by, [name] the package it installs, which differs for an alias. [where] says
     * which entry it is when the entry itself is what is unusual.
     */
    private fun sortEntry(entry: JsonNode?, folder: String, name: String, version: String?, pass: Pass, where: String) {
        if (entry !is ObjectNode || entry.path("link").asBoolean(false)) return
        val resolved = entry.textOf("resolved") ?: return
        if (!REMOTE_URL.containsMatchIn(resolved)) return
        val tied = pass.tied
        val integrity = entry.textOf("integrity")
        when {
            tied == null -> pass.keptForRoot++
            folder in tied -> pass.keptForSpec += folder
            integrity.isNullOrBlank() -> pass.keptForIntegrity += where
            !isRegistryDownload(resolved, name, version) -> pass.keptForLayout += "$where -> $resolved"
            !pass.asksRegistry || isOnPublicRegistry(resolved) -> pass.leaving += entry to null
            else -> pass.leaving += entry to Locked(name, version.orEmpty(), integrity)
        }
    }

    private fun isOnPublicRegistry(url: String): Boolean =
        try {
            URI(url).host.equals(PUBLIC_REGISTRY, ignoreCase = true)
        } catch (_: Exception) {
            false
        }

    /**
     * Whether [url] is where a registry serves [name] at [version] from. npm's layout is
     * `<registry>/<name>/-/<file>`, which Verdaccio, Artifactory and the rest follow, and GitHub
     * Packages uses `/download/<name>/<version>/<hash>`. The package's own name has to be in the
     * path, so a tarball that merely sits on some server is not taken for one.
     */
    private fun isRegistryDownload(url: String, name: String, version: String?): Boolean {
        val path = try {
            URI(url).path
        } catch (_: Exception) {
            null
        } ?: return false
        return "/$name/-/" in path || (version != null && "/download/$name/$version/" in path)
    }

    private fun JsonNode.textOf(field: String): String? = get(field)?.takeIf { it.isTextual }?.asText()
}
