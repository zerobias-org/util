package com.zerobias.buildtools.standard

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpServer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Publishes throwaway packages for real through every plugin that puts a shrinkwrap into the
 * tarball (zb.content, zb.typescript-collectorbot, zb.schema's TypeScript twin and zb.typescript),
 * and opens the tarball the registry received. The shrinkwrap in it must have no registry URLs,
 * and the package directory must be left as it was committed.
 *
 * Nothing leaves the machine. npm talks to registries that run inside this test, and the builds
 * get the strict environment `ChangelogReleaseFunctionalTest` describes: an empty home directory
 * and no credentials of any kind.
 *
 * The collectorbot, schema and TypeScript publishes run with `-x gate`. Their gates compile,
 * build images and load the artifact into a database, none of which can run here, and the
 * shrinkwrap is staged by the publish itself, after the gate.
 */
class ShrinkwrapPublishFunctionalTest {

    @TempDir
    lateinit var tmp: File

    private val json = ObjectMapper()

    /** One published version: the manifest npm sent with it, and its tarball. */
    private class Release(val manifest: ObjectNode, val tarball: ByteArray)

    /**
     * An npm registry in this JVM. It answers `npm whoami`, takes a publish, and serves what it
     * holds: each package's document, with the download URLs pointing back at itself, and the
     * tarballs. Like the public registry it marks a version whose tarball carries a shrinkwrap.
     * A package it does not hold is reported as having 1.0.0 published, which is what makes zbb
     * release 1.0.1 without asking a real registry.
     */
    private inner class Registry {
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val held = ConcurrentHashMap<String, MutableMap<String, Release>>()

        /** Every request received, as `METHOD path`. */
        val requests = CopyOnWriteArrayList<String>()

        /** When set, a publish is refused with a 403. */
        @Volatile
        var refusesPublish = false

        val host get() = "127.0.0.1:${server.address.port}"
        val url get() = "http://$host/"

        init {
            server.createContext("/") { exchange ->
                val path = URLDecoder.decode(exchange.requestURI.rawPath.removePrefix("/"), "UTF-8")
                val method = exchange.requestMethod
                requests += "$method $path"
                val download = Regex("^(.+)/-/(.+)$").find(path)
                var status = 200
                val body: ByteArray = when {
                    path == "-/whoami" -> """{"username":"zbtest"}""".toByteArray()
                    path.startsWith("-/") -> "{}".toByteArray()
                    method == "PUT" && refusesPublish -> {
                        status = 403
                        """{"error":"forbidden"}""".toByteArray()
                    }
                    method == "PUT" -> {
                        val publish = json.readTree(exchange.requestBody.readBytes())
                        val tarball = Base64.getDecoder().decode(publish["_attachments"].first()["data"].asText())
                        publish["versions"].fields().forEach { (version, manifest) -> hold(path, version, manifest as ObjectNode, tarball) }
                        status = 201
                        """{"ok":true}""".toByteArray()
                    }
                    download != null -> {
                        val (name, file) = download.destructured
                        val version = file.removePrefix(name.substringAfter('/') + "-").removeSuffix(".tgz")
                        held[name]?.get(version)?.tarball ?: ByteArray(0).also { status = 404 }
                    }
                    else -> document(path).toByteArray()
                }
                exchange.responseHeaders.add("Content-Type", if (download != null && status == 200) "application/octet-stream" else "application/json")
                exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
                exchange.responseBody.use { if (body.isNotEmpty()) it.write(body) }
            }
            server.start()
        }

        fun hold(name: String, version: String, manifest: ObjectNode, tarball: ByteArray) {
            held.getOrPut(name) { ConcurrentHashMap() }[version] = Release(manifest, tarball)
        }

        /** Puts `name@version` into the registry: a package of one `package.json` and one `index.js`. */
        fun seed(name: String, version: String) {
            val manifest = json.createObjectNode().put("name", name).put("version", version)
            hold(name, version, manifest, tarballOf(mapOf("package.json" to manifest.toString(), "index.js" to "module.exports = '$version'\n")))
        }

        fun downloadUrl(name: String, version: String) = "$url$name/-/${name.substringAfter('/')}-$version.tgz"

        private fun document(name: String): String {
            val releases = held[name]
            val versions = json.createObjectNode()
            if (releases == null) {
                versions.set<ObjectNode>("1.0.0", json.createObjectNode().put("name", name).put("version", "1.0.0")
                    .set("dist", json.createObjectNode().put("tarball", "http://127.0.0.1/x.tgz").put("shasum", "0")))
            } else {
                for ((version, release) in releases) {
                    val manifest = release.manifest.deepCopy()
                    manifest.put("_hasShrinkwrap", "package/npm-shrinkwrap.json" in tarEntries(release.tarball))
                    manifest.set<ObjectNode>("dist", json.createObjectNode()
                        .put("tarball", downloadUrl(name, version))
                        .put("integrity", integrityOf(release.tarball))
                        .put("shasum", MessageDigest.getInstance("SHA-1").digest(release.tarball).joinToString("") { "%02x".format(it) }))
                    versions.set<ObjectNode>(version, manifest)
                }
            }
            val names = versions.fieldNames().asSequence().toList()
            val time = json.createObjectNode().put("created", "2026-01-01T00:00:00.000Z").put("modified", "2026-01-01T00:00:00.000Z")
            names.forEach { time.put(it, "2026-01-01T00:00:00.000Z") }
            val document = json.createObjectNode().put("_id", name).put("name", name)
            document.set<ObjectNode>("dist-tags", json.createObjectNode().put("latest", names.max()))
            document.set<ObjectNode>("versions", versions)
            document.set<ObjectNode>("time", time)
            return document.toString()
        }

        fun stop() = server.stop(0)
    }

    /** Where the packages under test publish to, and where a consumer's `.npmrc` points. */
    private lateinit var registry: Registry

    /** The registry the lockfiles of the install tests were written against: the host in their `resolved` URLs. */
    private lateinit var recorded: Registry

    /** The two first-party packages [lockfile] locks. The registry holds them, so a publish finds what it asks about. */
    private val lockedDependencies = listOf("@auditlogic/dep-a" to "1.2.3", "@zerobias-org/dep-b" to "2.0.0")

    @BeforeEach
    fun startRegistries() {
        registry = Registry()
        recorded = Registry()
        for ((name, version) in lockedDependencies) registry.seed(name, version)
    }

    /** The integrity of `name@version` as [registry] holds it. */
    private fun heldIntegrity(name: String, version: String): String = integrityOf(registry.held[name]!![version]!!.tarball)

    @AfterEach
    fun stopRegistries() {
        registry.stop()
        recorded.stop()
    }

    private fun integrityOf(bytes: ByteArray): String =
        "sha512-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(bytes))

    /** An npm tarball of [files], each under `package/`. */
    private fun tarballOf(files: Map<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
            for ((name, text) in files) {
                val data = text.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry("package/$name").apply { size = data.size.toLong() })
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** The files inside an npm tarball, by path. */
    private fun untar(tarball: ByteArray): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        TarArchiveInputStream(GZIPInputStream(ByteArrayInputStream(tarball))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (!entry.isDirectory) files[entry.name] = tar.readBytes()
            }
        }
        return files
    }

    private fun tarEntries(tarball: ByteArray): Set<String> = untar(tarball).keys

    /** The tarball of the one version of [name] that was published to [registry]. */
    private fun published(name: String): Map<String, ByteArray> {
        val releases = registry.held[name]
        assertTrue(releases != null && releases.size == 1, "expected one published version of $name, found ${releases?.keys}")
        return untar(releases!!.values.single().tarball)
    }

    private fun git(dir: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.email=test@zerobias.com", "-c", "user.name=test") + args)
            .directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
        return output.trim()
    }

    /** Makes [dir] a repo on `main` with everything in it committed. */
    private fun commit(dir: File) {
        git(dir, "init", "-q", "-b", "main")
        git(dir, "config", "user.email", "test@zerobias.com")
        git(dir, "config", "user.name", "test")
        git(dir, "config", "commit.gpgsign", "false")
        git(dir, "add", "-A")
        git(dir, "commit", "-q", "-m", "feat: a package")
    }

    /** The tracked files of [dir] that differ from what is committed, as `git status` lists them. */
    private fun changedTrackedFiles(dir: File): String = git(dir, "status", "--porcelain", "--untracked-files=no")

    /** The strict environment of `ChangelogReleaseFunctionalTest.env`: what java, git, node and npm need, and an empty home. */
    private fun env(): Map<String, String> {
        val kept = setOf("PATH", "USER", "LOGNAME", "SHELL", "LANG", "TZ", "TERM", "TMPDIR", "TMP", "TEMP", "JAVA_HOME")
        val empty = File(tmp, "empty-config").apply { if (!exists()) writeText("") }.absolutePath
        return System.getenv().filterKeys { it in kept || it.startsWith("LC_") } + mapOf(
            "HOME" to File(tmp, "home").apply { mkdirs() }.absolutePath,
            "GIT_CONFIG_GLOBAL" to empty,
            "GIT_CONFIG_NOSYSTEM" to "1",
            "NPM_TOKEN" to "test-token",
            "AWS_CONFIG_FILE" to empty,
            "AWS_SHARED_CREDENTIALS_FILE" to empty,
            "AWS_EC2_METADATA_DISABLED" to "true",
        )
    }

    private fun gradle(dir: File, vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withEnvironment(env())
            .withArguments(*args, "--stacktrace")

    /** Runs npm in [dir] with the builds' environment and returns its output; fails the test when npm fails. */
    private fun npm(dir: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("npm") + args).directory(dir).redirectErrorStream(true)
            .apply { environment().clear(); environment().putAll(env()) }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "npm ${args.joinToString(" ")} failed in $dir:\n$output" }
        return output
    }

    private fun npmAvailable(): Boolean = try {
        ProcessBuilder("npm", "--version").redirectErrorStream(true).start().waitFor() == 0
    } catch (_: Exception) {
        false
    }

    /** The `.npmrc` that sends everything to [target], with a token for it. */
    private fun npmrc(target: Registry) = "registry=${target.url}\n//${target.host}/:_authToken=test-token\n"

    /**
     * A v3 lockfile for [name] with one package from each host our lockfiles record (GitHub
     * Packages, pkg.zerobias.org, the public registry) and a git dependency.
     */
    private fun lockfile(name: String) = """
        {
          "name": "$name",
          "version": "1.0.1",
          "lockfileVersion": 3,
          "requires": true,
          "packages": {
            "": {
              "name": "$name",
              "version": "1.0.1"
            },
            "node_modules/@auditlogic/dep-a": {
              "version": "1.2.3",
              "resolved": "https://npm.pkg.github.com/download/@auditlogic/dep-a/1.2.3/0123abcd0123abcd0123abcd0123abcd0123abcd",
              "integrity": "${heldIntegrity("@auditlogic/dep-a", "1.2.3")}"
            },
            "node_modules/@zerobias-org/dep-b": {
              "version": "2.0.0",
              "resolved": "https://pkg.zerobias.org/@zerobias-org/dep-b/-/dep-b-2.0.0.tgz",
              "integrity": "${heldIntegrity("@zerobias-org/dep-b", "2.0.0")}"
            },
            "node_modules/git-dep": {
              "version": "1.0.0",
              "resolved": "git+ssh://git@github.com/acme/git-dep.git#0123abcd"
            },
            "node_modules/ms": {
              "version": "2.0.0",
              "resolved": "https://registry.npmjs.org/ms/-/ms-2.0.0.tgz",
              "integrity": "sha512-ms"
            }
          }
        }
    """.trimIndent() + "\n"

    /** [lockfile] as it should be published: the same text without its three registry URL lines. */
    private fun withoutRegistryUrls(lockfile: String): String =
        lockfile.lines().filterNot { Regex("""^\s*"resolved": "https?://""").containsMatchIn(it) }.joinToString("\n")

    /**
     * A package directory at `acme/<product>` that applies [plugin], at version 1.0.1, publishing
     * to [registry]. [packageJson] is what follows the version in package.json, and [files] maps
     * the package's other files to their text.
     */
    private fun pkg(product: String, plugin: String, name: String, packageJson: String, files: Map<String, String>, buildScript: String = "", ignored: String = ""): File {
        val dir = File(tmp, "acme/$product").apply { mkdirs() }
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$product\"\n")
        File(dir, "build.gradle.kts").writeText("plugins { id(\"$plugin\") }\n$buildScript")
        File(dir, "package.json").writeText("""{ "name": "$name", "version": "1.0.1"$packageJson }""" + "\n")
        File(dir, ".npmrc").writeText(npmrc(registry))
        File(dir, ".gitignore").writeText(".gradle/\nbuild/\n.zbb-gradle/\nnode_modules/\n$ignored")
        for ((path, text) in files) File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
        return dir
    }

    private val contentName = "@zbtest/content"

    /** A zb.content package, as `GateStampDataloaderFunctionalTest` builds one: its local gate passes without a database. */
    private fun contentPackage(packageJson: String, files: Map<String, String>, ignored: String = ""): File = pkg(
        "content", "zb.content", contentName, packageJson,
        mapOf("index.yml" to "name: content\n") + files,
        buildScript = "extra[\"contentValidator\"] = { _: org.gradle.api.Project -> }\n",
        ignored = ignored,
    )

    private val listsShrinkwrap = """, "files": ["index.yml", "npm-shrinkwrap.json"]"""

    /**
     * A package that commits its shrinkwrap and lists it in `files`, as product packages do. The
     * tarball gets the shrinkwrap without registry URLs, the committed file is back byte for byte
     * when the build ends, and the gate stamp, whose source hash covers that file, still matches.
     */
    @Test
    fun `a content publish ships a committed shrinkwrap without registry URLs and puts the file back`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        val tarball = published(contentName)
        assertEquals(withoutRegistryUrls(committed), tarball["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertTrue("package/index.yml" in tarball, tarball.keys.toString())
        assertFalse("package/package-lock.json" in tarball, tarball.keys.toString())
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
        assertTrue("Publishing the committed npm-shrinkwrap.json without its registry URLs" in result.output, result.output)

        val stamp = File(dir, "gate-stamp.json").readText()
        gradle(dir, "gate").build()
        assertEquals(sourceHash(stamp), sourceHash(File(dir, "gate-stamp.json").readText()))
    }

    private fun sourceHash(stamp: String): String = Regex(""""sourceHash"\s*:\s*"([^"]+)"""").find(stamp)!!.groupValues[1]

    /** Without a `files` list npm packs the whole directory, which is how a bundle's shrinkwrap ships. */
    @Test
    fun `a content publish strips a committed shrinkwrap of a package without a files list`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = lockfile(contentName)
        val dir = contentPackage("", mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        assertEquals(withoutRegistryUrls(committed), published(contentName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    /**
     * npm leaves out a shrinkwrap that `files` does not name. The publish does not change that,
     * and never rewrites a file that is not going into the tarball.
     */
    @Test
    fun `a content publish does not ship or touch a shrinkwrap that files leaves out`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = lockfile(contentName)
        val dir = contentPackage(""", "files": ["index.yml"]""", mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        val modified = File(dir, "npm-shrinkwrap.json").lastModified()

        val result = gradle(dir, "publishNpmExec").build()

        val tarball = published(contentName)
        assertFalse("package/npm-shrinkwrap.json" in tarball, tarball.keys.toString())
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertEquals(modified, File(dir, "npm-shrinkwrap.json").lastModified())
        assertFalse("Publishing the committed npm-shrinkwrap.json" in result.output, result.output)
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    /** A shrinkwrap that already has no registry URLs, as the ones npm writes with `omit-lockfile-registry-resolved`, is published untouched. */
    @Test
    fun `a content publish leaves a committed shrinkwrap without URLs alone`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = withoutRegistryUrls(lockfile(contentName)).replace("  ", "\t")
        val dir = contentPackage(listsShrinkwrap, mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        assertEquals(committed, published(contentName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertFalse("Publishing the committed npm-shrinkwrap.json" in result.output, result.output)
    }

    /**
     * A package that keeps only `package-lock.json`: the lockfile is written out as the shrinkwrap
     * for the publish, without registry URLs, and removed again. The lockfile itself keeps its URLs.
     */
    @Test
    fun `a content publish stages the lockfile as a shrinkwrap without registry URLs and removes it`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("package-lock.json" to lock), ignored = "npm-shrinkwrap.json\n")
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        val tarball = published(contentName)
        assertEquals(withoutRegistryUrls(lock), tarball["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertFalse("package/package-lock.json" in tarball, tarball.keys.toString())
        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind")
        assertEquals(lock, File(dir, "package-lock.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
        assertTrue("Staged npm-shrinkwrap.json from package-lock.json (3 registry URLs removed)" in result.output, result.output)
    }

    /** A package with no lockfile at all still publishes, with no shrinkwrap. */
    @Test
    fun `a content publish of a package without a lockfile ships no shrinkwrap`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val dir = contentPackage(listsShrinkwrap, emptyMap())
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        assertFalse("package/npm-shrinkwrap.json" in published(contentName), result.output)
        assertFalse(File(dir, "npm-shrinkwrap.json").exists())
    }

    /**
     * A shrinkwrap that can't be parsed is published as it is, with a warning: that is what
     * happened before the URLs were removed, and a release does not stop over it.
     */
    @Test
    fun `a content publish ships a committed shrinkwrap it cannot parse as it is`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = "<<<<<<< HEAD\n" + lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        assertEquals(committed, published(contentName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertTrue("npm-shrinkwrap.json is not valid JSON, so its registry URLs stay" in result.output, result.output)
    }

    /** When npm refuses the publish the build fails, and the committed shrinkwrap and package.json are still put back. */
    @Test
    fun `a failed content publish puts the committed shrinkwrap back`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        registry.refusesPublish = true

        val result = gradle(dir, "publishNpmExec").buildAndFail()

        assertTrue(registry.requests.any { it.startsWith("PUT ") }, "npm never tried to publish:\n${result.output}")
        assertFalse(registry.held.containsKey(contentName), registry.held.keys.toString())
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
        assertTrue("Restored committed npm-shrinkwrap.json" in result.output, result.output)
    }

    /** A failed publish of a lockfile-only package removes the shrinkwrap it staged. */
    @Test
    fun `a failed content publish removes the shrinkwrap it staged`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("package-lock.json" to lock), ignored = "npm-shrinkwrap.json\n")
        commit(dir)
        registry.refusesPublish = true

        val result = gradle(dir, "publishNpmExec").buildAndFail()

        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind:\n${result.output}")
        assertEquals(lock, File(dir, "package-lock.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    /** A dry run publishes nothing and never touches the committed shrinkwrap. */
    @Test
    fun `a content dry run leaves the committed shrinkwrap alone`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        val modified = File(dir, "npm-shrinkwrap.json").lastModified()

        val result = gradle(dir, "publishNpmExec", "-PdryRun=true").build()

        assertTrue("[DRY RUN] Would publish $contentName@1.0.1" in result.output, result.output)
        assertFalse(registry.held.containsKey(contentName), registry.held.keys.toString())
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertEquals(modified, File(dir, "npm-shrinkwrap.json").lastModified())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    /** A version the registry already has is not published again, and its shrinkwrap is not rewritten either. */
    @Test
    fun `a content publish of an already published version leaves the committed shrinkwrap alone`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = lockfile(contentName)
        val dir = contentPackage(listsShrinkwrap, mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        registry.seed(contentName, "1.0.1")
        val modified = File(dir, "npm-shrinkwrap.json").lastModified()

        val result = gradle(dir, "publishNpmExec").build()

        assertTrue("already published" in result.output, result.output)
        assertFalse(registry.requests.any { it.startsWith("PUT ") }, registry.requests.toString())
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        assertEquals(modified, File(dir, "npm-shrinkwrap.json").lastModified())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    private val botName = "@zbtest/collectorbot-acme-bot"

    /** A collectorbot as the real ones are laid out: `package-lock.json` tracked, the shrinkwrap listed in `files` and ignored by git. */
    private fun collectorbot(files: Map<String, String>, ignored: String = "npm-shrinkwrap.json\n"): File = pkg(
        "bot", "zb.typescript-collectorbot", botName,
        """, "files": ["dist", "npm-shrinkwrap.json", "*.yml"]""",
        mapOf("dist/index.js" to "module.exports = {}\n", "collector.yml" to "name: bot\n") + files,
        ignored = ignored,
    )

    /** A collectorbot's shrinkwrap is its lockfile, written out for the publish without registry URLs. */
    @Test
    fun `a collectorbot publish ships the lockfile as a shrinkwrap without registry URLs`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(botName)
        val dir = collectorbot(mapOf("package-lock.json" to lock))
        commit(dir)

        val result = gradle(dir, "publishNpmExec", "-x", "gate").build()

        val tarball = published(botName)
        assertEquals(withoutRegistryUrls(lock), tarball["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertTrue("package/dist/index.js" in tarball && "package/collector.yml" in tarball, tarball.keys.toString())
        assertFalse("package/package-lock.json" in tarball, tarball.keys.toString())
        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind")
        assertEquals(lock, File(dir, "package-lock.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
        assertTrue("(3 registry URLs removed)" in result.output, result.output)
    }

    /** When npm refuses a collectorbot's publish, the staged shrinkwrap is still removed and the lockfile is untouched. */
    @Test
    fun `a failed collectorbot publish removes the shrinkwrap it staged`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(botName)
        val dir = collectorbot(mapOf("package-lock.json" to lock))
        commit(dir)
        registry.refusesPublish = true

        val result = gradle(dir, "publishNpmExec", "-x", "gate").buildAndFail()

        assertTrue(registry.requests.any { it.startsWith("PUT ") }, "npm never tried to publish:\n${result.output}")
        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind")
        assertEquals(lock, File(dir, "package-lock.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    private val moduleName = "@zbtest/module-acme-widget"

    /**
     * A TypeScript module ships a shrinkwrap only when its `files` asks for one. Then the lockfile
     * is written out without registry URLs for the publish and removed afterwards.
     */
    @Test
    fun `a typescript publish ships the lockfile as a shrinkwrap when files asks for it`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(moduleName)
        val dir = pkg(
            "widget", "zb.typescript", moduleName,
            """, "files": ["dist", "npm-shrinkwrap.json"]""",
            mapOf("dist/index.js" to "module.exports = {}\n", "package-lock.json" to lock),
            ignored = "npm-shrinkwrap.json\n",
        )
        commit(dir)

        val result = gradle(dir, "publishNpmExec", "-x", "gate").build()

        val tarball = published(moduleName)
        assertEquals(withoutRegistryUrls(lock), tarball["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the generated shrinkwrap was left behind")
        assertEquals(lock, File(dir, "package-lock.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    /** A module whose `files` does not name the shrinkwrap publishes none, as before. */
    @Test
    fun `a typescript publish ships no shrinkwrap when files does not ask for it`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(moduleName)
        val dir = pkg(
            "widget", "zb.typescript", moduleName,
            """, "files": ["dist"]""",
            mapOf("dist/index.js" to "module.exports = {}\n", "package-lock.json" to lock),
            ignored = "npm-shrinkwrap.json\n",
        )
        commit(dir)

        val result = gradle(dir, "publishNpmExec", "-x", "gate").build()

        assertFalse("package/npm-shrinkwrap.json" in published(moduleName), result.output)
        assertFalse(File(dir, "npm-shrinkwrap.json").exists())
        assertEquals(lock, File(dir, "package-lock.json").readText())
    }

    private val schemaName = "@zbtest/schema-acme-widget"

    /**
     * A schema publishes a second package from `ts/`, its TypeScript twin, whose shrinkwrap is
     * `ts/package-lock.json`. It ships without registry URLs, and `ts/` is left as it was.
     */
    @Test
    fun `a schema publish ships the twin's lockfile as a shrinkwrap without registry URLs`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val twin = "$schemaName-ts"
        val lock = lockfile(twin)
        val dir = pkg(
            "schema", "zb.schema", schemaName,
            """, "files": ["index.yml"]""",
            mapOf(
                "index.yml" to "name: schema\n",
                "ts/package.json" to """{ "name": "$twin", "version": "1.0.1" }""" + "\n",
                "ts/package-lock.json" to lock,
                "ts/index.js" to "module.exports = {}\n",
                "ts/.npmrc" to npmrc(registry),
            ),
            ignored = "npm-shrinkwrap.json\n",
        )
        // The twin is published from ts/ with the .npmrc there, so that is the registry asked about its lockfile.
        File(dir, ".npmrc").writeText(npmrc(recorded))
        commit(dir)

        val result = gradle(dir, "publishTsTwin", "-x", "gate").build()

        val tarball = published(twin)
        assertEquals(withoutRegistryUrls(lock), tarball["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertFalse(File(dir, "ts/npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind")
        assertEquals(lock, File(dir, "ts/package-lock.json").readText())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }

    /**
     * The reason the URLs go, from end to end. A package locks `@zbtest/dep` at 1.0.0 in a
     * shrinkwrap written against one registry ([recorded]) and is published to another
     * ([registry]), which a consumer's `.npmrc` points at. The consumer installs it the way the
     * hub client does: `npm pack`, unpack, `npm ci`.
     *
     * With the committed shrinkwrap npm goes to the recorded registry for the dependency, past the
     * consumer's `.npmrc`. With the published one everything comes from the consumer's registry:
     * the locked 1.0.0 and not the newer 1.1.0, checked against the locked integrity.
     */
    @Test
    fun `a consumer installs a published package's locked dependencies from its own registry`() {
        assumeTrue(npmAvailable(), "npm is needed to publish and install")
        val dep = "@zbtest/dep"
        for (target in listOf(registry, recorded)) {
            target.seed(dep, "1.0.0")
            target.seed(dep, "1.1.0")
        }
        val locked = recorded.held[dep]!!["1.0.0"]!!.tarball
        val committed = """
            {
              "name": "$contentName",
              "version": "1.0.1",
              "lockfileVersion": 3,
              "requires": true,
              "packages": {
                "": {
                  "name": "$contentName",
                  "version": "1.0.1",
                  "dependencies": {
                    "$dep": "^1.0.0"
                  }
                },
                "node_modules/$dep": {
                  "version": "1.0.0",
                  "resolved": "${recorded.downloadUrl(dep, "1.0.0")}",
                  "integrity": "${integrityOf(locked)}"
                }
              }
            }
        """.trimIndent() + "\n"
        val dir = contentPackage("""$listsShrinkwrap, "dependencies": { "$dep": "^1.0.0" }""", mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        File(env().getValue("HOME"), ".npmrc").writeText(npmrc(registry))

        val before = installAsHubClient("before", untar(tarballOf(mapOf("package.json" to File(dir, "package.json").readText(), "npm-shrinkwrap.json" to committed))))
        assertEquals("1.0.0", before)
        assertTrue(recorded.requests.any { it == "GET $dep/-/dep-1.0.0.tgz" }, "npm did not follow the recorded URL: ${recorded.requests}")

        val result = gradle(dir, "publishNpmExec").build()
        assertEquals(withoutRegistryUrls(committed), published(contentName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        recorded.requests.clear()
        registry.requests.clear()

        val consumer = File(tmp, "consumer").apply { mkdirs() }
        npm(consumer, "pack", "$contentName@1.0.1", "--cache", File(tmp, "cache-pack").absolutePath)
        val installed = installAsHubClient("after", untar(File(consumer, "zbtest-content-1.0.1.tgz").readBytes()))

        assertEquals("1.0.0", installed)
        assertEquals(emptyList<String>(), recorded.requests.toList(), "the consumer was sent to the registry the publisher used")
        assertTrue(registry.requests.any { it == "GET $dep/-/dep-1.0.0.tgz" }, registry.requests.toString())
        assertFalse(registry.requests.any { it == "GET $dep/-/dep-1.1.0.tgz" }, registry.requests.toString())
    }

    /**
     * Why a dependency asked for by dist-tag keeps its URL. The package asks for `@zbtest/dep` as
     * `latest` and locks it at 1.0.0; the registry has since released 1.1.0. npm accepts the locked
     * entry for the tag only while it has a URL, so the published shrinkwrap keeps that one URL and
     * the hub client's install still gets 1.0.0. `@zbtest/ranged`, asked for by range, loses its URL
     * and comes from the consumer's registry.
     *
     * The second install is the same tarball with that URL removed as well, which is what npm's
     * `omit-lockfile-registry-resolved` setting writes: `npm ci` refuses it. If a later npm installs
     * it, the dist-tag rule in `NpmShrinkwrap` can go.
     */
    @Test
    fun `a dependency asked for by dist-tag keeps its URL, without which npm ci refuses the lockfile`() {
        assumeTrue(npmAvailable(), "npm is needed to publish and install")
        val dep = "@zbtest/dep"
        val ranged = "@zbtest/ranged"
        for (target in listOf(registry, recorded)) {
            for (name in listOf(dep, ranged)) {
                target.seed(name, "1.0.0")
                target.seed(name, "1.1.0")
            }
        }
        val committed = """
            {
              "name": "$contentName",
              "version": "1.0.1",
              "lockfileVersion": 3,
              "requires": true,
              "packages": {
                "": {
                  "name": "$contentName",
                  "version": "1.0.1",
                  "dependencies": {
                    "$dep": "latest",
                    "$ranged": "^1.0.0"
                  }
                },
                "node_modules/$dep": {
                  "version": "1.0.0",
                  "resolved": "${recorded.downloadUrl(dep, "1.0.0")}",
                  "integrity": "${integrityOf(recorded.held[dep]!!["1.0.0"]!!.tarball)}"
                },
                "node_modules/$ranged": {
                  "version": "1.0.0",
                  "resolved": "${recorded.downloadUrl(ranged, "1.0.0")}",
                  "integrity": "${integrityOf(recorded.held[ranged]!!["1.0.0"]!!.tarball)}"
                }
              }
            }
        """.trimIndent() + "\n"
        val dir = contentPackage("""$listsShrinkwrap, "dependencies": { "$dep": "latest", "$ranged": "^1.0.0" }""", mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        File(env().getValue("HOME"), ".npmrc").writeText(npmrc(registry))

        val result = gradle(dir, "publishNpmExec").build()

        val tarball = published(contentName)
        val shipped = tarball["package/npm-shrinkwrap.json"]!!.decodeToString()
        val packages = json.readTree(shipped)["packages"]
        assertEquals(recorded.downloadUrl(dep, "1.0.0"), packages["node_modules/$dep"]["resolved"]?.asText(), result.output)
        assertFalse(packages["node_modules/$ranged"].has("resolved"), shipped)
        assertTrue("keeps the URL of 1 package(s) asked for by dist-tag or URL" in result.output, result.output)
        assertTrue("$dep (latest)" in result.output, result.output)
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        recorded.requests.clear()
        registry.requests.clear()

        assertEquals("1.0.0", installAsHubClient("tagged", tarball))
        assertEquals("1.0.0", json.readTree(File(tmp, "install-tagged/node_modules/$ranged/package.json"))["version"].asText())
        assertEquals(listOf("GET $dep/-/dep-1.0.0.tgz"), recorded.requests.toList())
        assertTrue(registry.requests.any { it == "GET $ranged/-/ranged-1.0.0.tgz" }, registry.requests.toString())

        val withoutAnyUrl = tarball + ("package/npm-shrinkwrap.json" to withoutRegistryUrls(shipped).toByteArray())
        val refused = assertThrows(IllegalStateException::class.java) { installAsHubClient("omitted", withoutAnyUrl) }
        assertTrue("lock file's $dep@1.0.0 does not satisfy $dep@1.1.0" in refused.message!!, refused.message)
    }

    /**
     * Why a publish asks the registry before it drops a URL. A registry can still serve a version's
     * tarball at its URL after the version has gone from the list npm resolves a name with, as
     * pkg.zerobias.org does for `@zerobias-org/util-connector@1.0.40`. Here `@zbtest/dep` is locked
     * at 1.0.0, which the recorded registry serves at its URL, while the registry the publish and
     * the consumer are configured for lists 1.1.0 only. `@zbtest/rebuilt` is listed there at the
     * locked version, with other bytes. Both keep their URL, and the hub client's install gets
     * what was locked. `@zbtest/ranged` is listed as locked, loses its URL and comes from the
     * consumer's registry.
     *
     * The other two installs are the same tarball with one of the kept URLs removed: npm finds no
     * such version, or a download that fails the locked integrity.
     */
    @Test
    fun `a locked version the registry does not serve as locked keeps its URL, without which npm ci fails`() {
        assumeTrue(npmAvailable(), "npm is needed to publish and install")
        val dep = "@zbtest/dep"
        val ranged = "@zbtest/ranged"
        val rebuilt = "@zbtest/rebuilt"
        recorded.seed(dep, "1.0.0")
        registry.seed(dep, "1.1.0")
        for (target in listOf(registry, recorded)) target.seed(ranged, "1.0.0")
        recorded.seed(rebuilt, "1.0.0")
        val otherBuild = json.createObjectNode().put("name", rebuilt).put("version", "1.0.0")
        registry.hold(rebuilt, "1.0.0", otherBuild, tarballOf(mapOf("package.json" to otherBuild.toString(), "index.js" to "module.exports = 'another build'\n")))
        val names = listOf(dep, ranged, rebuilt)
        val entries = names.joinToString(",\n") { name ->
            """
                "node_modules/$name": {
                  "version": "1.0.0",
                  "resolved": "${recorded.downloadUrl(name, "1.0.0")}",
                  "integrity": "${integrityOf(recorded.held[name]!!["1.0.0"]!!.tarball)}"
                }
            """.trimIndent()
        }
        val asked = names.joinToString(", ") { "\"$it\": \"^1.0.0\"" }
        val committed = """{ "name": "$contentName", "version": "1.0.1", "lockfileVersion": 3, "requires": true, "packages": { "": { "name": "$contentName", "version": "1.0.1", "dependencies": { $asked } }, $entries } }""" + "\n"
        val dir = contentPackage("""$listsShrinkwrap, "dependencies": { $asked }""", mapOf("npm-shrinkwrap.json" to committed))
        commit(dir)
        File(env().getValue("HOME"), ".npmrc").writeText(npmrc(registry))

        val result = gradle(dir, "publishNpmExec").build()

        val tarball = published(contentName)
        val shipped = tarball["package/npm-shrinkwrap.json"]!!.decodeToString()
        val packages = json.readTree(shipped)["packages"]
        assertEquals(recorded.downloadUrl(dep, "1.0.0"), packages["node_modules/$dep"]["resolved"]?.asText(), result.output)
        assertEquals(recorded.downloadUrl(rebuilt, "1.0.0"), packages["node_modules/$rebuilt"]["resolved"]?.asText(), result.output)
        assertFalse(packages["node_modules/$ranged"].has("resolved"), shipped)
        assertTrue("keeps the URL of 2 package(s) that the registry did not confirm it serves" in result.output, result.output)
        assertTrue("$dep@1.0.0, $rebuilt@1.0.0" in result.output, result.output)
        assertEquals(committed, File(dir, "npm-shrinkwrap.json").readText())
        recorded.requests.clear()
        registry.requests.clear()

        assertEquals("1.0.0", installAsHubClient("kept", tarball))
        assertEquals("module.exports = '1.0.0'\n", File(tmp, "install-kept/node_modules/$rebuilt/index.js").readText())
        assertEquals(setOf("GET $dep/-/dep-1.0.0.tgz", "GET $rebuilt/-/rebuilt-1.0.0.tgz"), recorded.requests.toSet())
        assertTrue(registry.requests.any { it == "GET $ranged/-/ranged-1.0.0.tgz" }, registry.requests.toString())

        val unlisted = assertThrows(IllegalStateException::class.java) { installAsHubClient("unlisted", tarball + ("package/npm-shrinkwrap.json" to withoutUrlOf(shipped, dep))) }
        assertTrue("No matching version found for $dep@1.0.0" in unlisted.message!!, unlisted.message)
        val otherBytes = assertThrows(IllegalStateException::class.java) { installAsHubClient("other-bytes", tarball + ("package/npm-shrinkwrap.json" to withoutUrlOf(shipped, rebuilt))) }
        assertTrue("EINTEGRITY" in otherBytes.message!!, otherBytes.message)
    }

    /** [shrinkwrap] with the `resolved` of `node_modules/<name>` removed as well. */
    private fun withoutUrlOf(shrinkwrap: String, name: String): ByteArray {
        val tree = json.readTree(shrinkwrap)
        (tree["packages"]["node_modules/$name"] as ObjectNode).remove("resolved")
        return json.writeValueAsBytes(tree)
    }

    /**
     * Makes [registry] stop listing the version of `@zerobias-org/dep-b` that [lockfile] locks. The
     * URL the lockfile records for it stands, which is the state `@zerobias-org/util-connector@1.0.40`
     * is in on pkg.zerobias.org.
     */
    private fun unlistDepB() {
        registry.held.remove("@zerobias-org/dep-b")
        registry.seed("@zerobias-org/dep-b", "2.0.1")
    }

    /** Checks that [shipped], a published shrinkwrap, kept the URL of the unlisted `@zerobias-org/dep-b` and lost the other two. */
    private fun assertKeepsOnlyTheUnlisted(shipped: String?, output: String) {
        val packages = json.readTree(shipped ?: error("no shrinkwrap was published:\n$output"))["packages"]
        assertEquals("https://pkg.zerobias.org/@zerobias-org/dep-b/-/dep-b-2.0.0.tgz", packages["node_modules/@zerobias-org/dep-b"]["resolved"]?.asText(), output)
        assertFalse(packages["node_modules/@auditlogic/dep-a"].has("resolved"), shipped)
        assertFalse(packages["node_modules/ms"].has("resolved"), shipped)
        assertTrue("keeps the URL of 1 package(s) that the registry did not confirm it serves" in output, output)
        assertTrue("@zerobias-org/dep-b@2.0.0" in output, output)
        assertTrue("(2 registry URLs removed)" in output, output)
    }

    /**
     * Each plugin that stages a lockfile asks the registry first. In these four the package locks a
     * version of `@zerobias-org/dep-b` that the registry has stopped listing: that entry keeps its
     * URL and the others lose theirs.
     */
    @Test
    fun `a collectorbot publish keeps the URL of a locked version the registry does not list`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(botName)
        unlistDepB()
        val dir = collectorbot(mapOf("package-lock.json" to lock))
        commit(dir)

        val result = gradle(dir, "publishNpmExec", "-x", "gate").build()

        assertKeepsOnlyTheUnlisted(published(botName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind")
        assertEquals(lock, File(dir, "package-lock.json").readText())
    }

    @Test
    fun `a content publish that stages a lockfile keeps the URL of a locked version the registry does not list`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(contentName)
        unlistDepB()
        val dir = contentPackage(listsShrinkwrap, mapOf("package-lock.json" to lock), ignored = "npm-shrinkwrap.json\n")
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        assertKeepsOnlyTheUnlisted(published(contentName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertFalse(File(dir, "npm-shrinkwrap.json").exists(), "the staged shrinkwrap was left behind")
    }

    @Test
    fun `a typescript publish keeps the URL of a locked version the registry does not list`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val lock = lockfile(moduleName)
        unlistDepB()
        val dir = pkg(
            "widget", "zb.typescript", moduleName,
            """, "files": ["dist", "npm-shrinkwrap.json"]""",
            mapOf("dist/index.js" to "module.exports = {}\n", "package-lock.json" to lock),
            ignored = "npm-shrinkwrap.json\n",
        )
        commit(dir)

        val result = gradle(dir, "publishNpmExec", "-x", "gate").build()

        assertKeepsOnlyTheUnlisted(published(moduleName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
    }

    @Test
    fun `a schema publish keeps the URL of a locked version the registry does not list`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val twin = "$schemaName-ts"
        val lock = lockfile(twin)
        unlistDepB()
        val dir = pkg(
            "schema", "zb.schema", schemaName,
            """, "files": ["index.yml"]""",
            mapOf(
                "index.yml" to "name: schema\n",
                "ts/package.json" to """{ "name": "$twin", "version": "1.0.1" }""" + "\n",
                "ts/package-lock.json" to lock,
                "ts/index.js" to "module.exports = {}\n",
                "ts/.npmrc" to npmrc(registry),
            ),
            ignored = "npm-shrinkwrap.json\n",
        )
        commit(dir)

        val result = gradle(dir, "publishTsTwin", "-x", "gate").build()

        assertKeepsOnlyTheUnlisted(published(twin)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
    }

    /**
     * Unpacks a package's tarball into a fresh directory and runs the hub client's install in it,
     * with a cache of its own. Returns the version of `@zbtest/dep` that ended up in `node_modules`.
     */
    private fun installAsHubClient(label: String, tarball: Map<String, ByteArray>): String {
        val dir = File(tmp, "install-$label").apply { mkdirs() }
        for ((path, bytes) in tarball) File(dir, path.removePrefix("package/")).apply { parentFile.mkdirs() }.writeBytes(bytes)
        npm(dir, "ci", "--omit=dev", "--ignore-scripts", "--cache", File(tmp, "cache-$label").absolutePath)
        return json.readTree(File(dir, "node_modules/@zbtest/dep/package.json"))["version"].asText()
    }

    /** The staged file's bytes are exactly the committed ones afterwards, so a byte-for-byte check needs no text decoding. */
    @Test
    fun `a content publish puts back a committed shrinkwrap with unusual bytes exactly`() {
        assumeTrue(npmAvailable(), "npm is needed to publish")
        val committed = (Char(0xFEFF) + lockfile(contentName).replace("\n", "\r\n").replace("  ", "    ")).toByteArray()
        val dir = contentPackage(listsShrinkwrap, emptyMap())
        File(dir, "npm-shrinkwrap.json").writeBytes(committed)
        File(dir, ".gitattributes").writeText("* -text\n")
        commit(dir)

        val result = gradle(dir, "publishNpmExec").build()

        assertEquals(withoutRegistryUrls(lockfile(contentName)), published(contentName)["package/npm-shrinkwrap.json"]?.decodeToString(), result.output)
        assertArrayEquals(committed, File(dir, "npm-shrinkwrap.json").readBytes())
        assertEquals("", changedTrackedFiles(dir), result.output)
    }
}
