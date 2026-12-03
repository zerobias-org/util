package com.zerobias.buildtools.util

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class NpmShrinkwrapTest {

    @TempDir
    lateinit var tmp: File

    private val json = ObjectMapper()

    private val bom = Char(0xFEFF).toString()

    /** Every lockfile is staged next to a package.json, as it is in a package. This one asks for nothing. */
    @BeforeEach
    fun writePackageJson() {
        file("package.json", "{ \"name\": \"pkg\", \"version\": \"1.0.0\" }\n")
    }

    /**
     * A v3 lockfile whose registry entries cover the URL layouts our registries serve: npm's own,
     * plain http, a scoped name written with `%2f`, GitHub Packages, and a GitHub package that
     * Verdaccio proxies (no `.tgz`). It also has an alias and one each of git, `file:` and
     * workspace link. Every http URL in it is a registry download, so all seven go.
     */
    private val v3Lockfile = """
        {
          "name": "pkg",
          "version": "1.0.0",
          "lockfileVersion": 3,
          "requires": true,
          "packages": {
            "": {
              "name": "pkg",
              "version": "1.0.0",
              "dependencies": {
                "ms": "^2.0.0",
                "ms-alias": "npm:ms@2.1.3"
              }
            },
            "node_modules/@auditlogic/proxied": {
              "version": "4.5.6",
              "resolved": "https://pkg.zerobias.org/@auditlogic/proxied/-/9d22c95ebefbc40a185d2c0f7a2b7e0c3c1f6f4e",
              "integrity": "sha512-proxied"
            },
            "node_modules/@scope/encoded": {
              "version": "2.0.0",
              "resolved": "https://registry.example.com/@scope%2fencoded/-/encoded-2.0.0.tgz",
              "integrity": "sha512-encoded"
            },
            "node_modules/@zerobias-org/logger": {
              "version": "1.2.3",
              "resolved": "https://npm.pkg.github.com/download/@zerobias-org/logger/1.2.3/0123abcd0123abcd0123abcd0123abcd0123abcd",
              "integrity": "sha512-logger"
            },
            "node_modules/file-dep": {
              "version": "1.0.0",
              "resolved": "file:../file-dep-1.0.0.tgz",
              "integrity": "sha512-file"
            },
            "node_modules/git-dep": {
              "version": "1.0.0",
              "resolved": "git+https://github.com/acme/git-dep.git#0123abcd"
            },
            "node_modules/insecure": {
              "version": "0.1.0",
              "resolved": "http://registry.example.com/insecure/-/insecure-0.1.0.tgz",
              "integrity": "sha512-insecure"
            },
            "node_modules/ms": {
              "version": "2.0.0",
              "resolved": "https://registry.npmjs.org/ms/-/ms-2.0.0.tgz",
              "integrity": "sha512-ms",
              "license": "MIT"
            },
            "node_modules/ms-alias": {
              "name": "ms",
              "version": "2.1.3",
              "resolved": "https://registry.npmjs.org/ms/-/ms-2.1.3.tgz",
              "integrity": "sha512-ms-alias"
            },
            "node_modules/sibling": {
              "resolved": "packages/sibling",
              "link": true
            },
            "node_modules/sibling/node_modules/ms": {
              "version": "2.1.2",
              "resolved": "https://registry.npmjs.org/ms/-/ms-2.1.2.tgz",
              "integrity": "sha512-ms-nested"
            },
            "packages/sibling": {
              "name": "sibling",
              "version": "1.0.0"
            }
          }
        }
    """.trimIndent() + "\n"

    private fun file(name: String, text: String? = null): File =
        File(tmp, name).also { if (text != null) it.writeText(text) }

    private fun entry(lockfile: File, key: String): JsonNode = json.readTree(lockfile)["packages"][key]

    /** A lockfile npm 10.9.4 wrote for `fixtures/npm-shrinkwrap/kitchen-sink.package.json`, copied into the temp directory. */
    private fun fixture(name: String): File =
        file(name).also { it.writeBytes(javaClass.classLoader.getResource("fixtures/npm-shrinkwrap/$name")!!.readBytes()) }

    /** Stages [lockfile] as `npm-shrinkwrap.json` and returns the shrinkwrap, the count and what was warned. */
    private fun stage(lockfile: File): Triple<File, Int, List<String>> {
        val shrinkwrap = file("npm-shrinkwrap.json")
        val warnings = mutableListOf<String>()
        val removed = NpmShrinkwrap.stage(lockfile, shrinkwrap) { warnings += it }
        return Triple(shrinkwrap, removed, warnings)
    }

    @Test
    fun `stage removes registry URLs and keeps version and integrity`() {
        val (shrinkwrap, removed, warnings) = stage(file("package-lock.json", v3Lockfile))

        assertEquals(7, removed)
        assertEquals(emptyList<String>(), warnings)
        for ((key, version, integrity) in listOf(
            Triple("node_modules/@auditlogic/proxied", "4.5.6", "sha512-proxied"),
            Triple("node_modules/@scope/encoded", "2.0.0", "sha512-encoded"),
            Triple("node_modules/@zerobias-org/logger", "1.2.3", "sha512-logger"),
            Triple("node_modules/insecure", "0.1.0", "sha512-insecure"),
            Triple("node_modules/ms", "2.0.0", "sha512-ms"),
            Triple("node_modules/ms-alias", "2.1.3", "sha512-ms-alias"),
            Triple("node_modules/sibling/node_modules/ms", "2.1.2", "sha512-ms-nested"),
        )) {
            val stripped = entry(shrinkwrap, key)
            assertFalse(stripped.has("resolved"), "$key kept its URL")
            assertEquals(version, stripped["version"].asText())
            assertEquals(integrity, stripped["integrity"].asText())
        }
        assertEquals("MIT", entry(shrinkwrap, "node_modules/ms")["license"].asText())
        assertEquals("ms", entry(shrinkwrap, "node_modules/ms-alias")["name"].asText())
    }

    @Test
    fun `stage leaves git, file and workspace link entries alone`() {
        val (shrinkwrap) = stage(file("package-lock.json", v3Lockfile))

        assertEquals("git+https://github.com/acme/git-dep.git#0123abcd", entry(shrinkwrap, "node_modules/git-dep")["resolved"].asText())
        assertEquals("file:../file-dep-1.0.0.tgz", entry(shrinkwrap, "node_modules/file-dep")["resolved"].asText())
        assertEquals("packages/sibling", entry(shrinkwrap, "node_modules/sibling")["resolved"].asText())
        assertTrue(entry(shrinkwrap, "node_modules/sibling")["link"].asBoolean())
    }

    /**
     * npm takes a locked entry for a tarball URL only while the entry records that URL, so it keeps
     * the URL and so does this. The spec can sit in any of the four dependency maps of any entry,
     * and every entry installed under that name keeps its URL.
     */
    @Test
    fun `stage keeps the URL of a dependency asked for by URL`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 3,
              "packages": {
                "": {
                  "dependencies": { "pinned": "https://registry.npmjs.org/pinned/-/pinned-1.0.0.tgz", "plain": "^1.0.0" },
                  "devDependencies": { "dev-pinned": "http://example.com/dev-pinned/-/dev-pinned-1.0.0.tgz" }
                },
                "node_modules/dev-pinned": { "version": "1.0.0", "resolved": "http://example.com/dev-pinned/-/dev-pinned-1.0.0.tgz", "integrity": "sha512-dev" },
                "node_modules/opt-pinned": { "version": "1.0.0", "resolved": "https://example.com/opt-pinned/-/opt-pinned-1.0.0.tgz", "integrity": "sha512-opt" },
                "node_modules/peer-pinned": { "version": "1.0.0", "resolved": "https://example.com/peer-pinned/-/peer-pinned-1.0.0.tgz", "integrity": "sha512-peer" },
                "node_modules/pinned": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/pinned/-/pinned-1.0.0.tgz", "integrity": "sha512-pinned" },
                "node_modules/plain": {
                  "version": "1.0.0",
                  "resolved": "https://registry.npmjs.org/plain/-/plain-1.0.0.tgz",
                  "integrity": "sha512-plain",
                  "optionalDependencies": { "opt-pinned": "https://example.com/opt-pinned/-/opt-pinned-1.0.0.tgz" },
                  "peerDependencies": { "peer-pinned": "https://example.com/peer-pinned/-/peer-pinned-1.0.0.tgz" }
                },
                "node_modules/plain/node_modules/pinned": { "version": "2.0.0", "resolved": "https://registry.npmjs.org/pinned/-/pinned-2.0.0.tgz", "integrity": "sha512-pinned2" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(1, removed)
        assertFalse(entry(shrinkwrap, "node_modules/plain").has("resolved"))
        for (key in listOf("node_modules/dev-pinned", "node_modules/opt-pinned", "node_modules/peer-pinned", "node_modules/pinned", "node_modules/plain/node_modules/pinned")) {
            assertTrue(entry(shrinkwrap, key).has("resolved"), "$key lost its URL")
        }
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().startsWith("package-lock.json keeps the URL of 4 package(s) asked for by dist-tag or URL"), warnings.single())
        assertTrue("pinned (https://registry.npmjs.org/pinned/-/pinned-1.0.0.tgz)" in warnings.single(), warnings.single())
    }

    /**
     * npm takes a locked entry for a dist-tag only while the entry has a URL. Without one `npm ci`
     * asks the registry what the tag means today, and fails when that is no longer the locked
     * version. So every entry installed under a name that anything asks for by tag keeps its URL,
     * wherever the spec sits, and an alias counts by the spec it carries.
     */
    @Test
    fun `stage keeps the URL of a dependency asked for by dist-tag`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 3,
              "packages": {
                "": {
                  "dependencies": { "alias-ok": "npm:real@^2.0.0", "aliased": "npm:real@next", "plain": "^1.0.0", "tagged": "latest" },
                  "devDependencies": { "dev-tagged": "beta" }
                },
                "node_modules/alias-ok": { "name": "real", "version": "2.0.0", "resolved": "https://registry.npmjs.org/real/-/real-2.0.0.tgz", "integrity": "sha512-a" },
                "node_modules/aliased": { "name": "real", "version": "3.0.0-next.1", "resolved": "https://registry.npmjs.org/real/-/real-3.0.0-next.1.tgz", "integrity": "sha512-b" },
                "node_modules/dev-tagged": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/dev-tagged/-/dev-tagged-1.0.0.tgz", "integrity": "sha512-c" },
                "node_modules/opt-tagged": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/opt-tagged/-/opt-tagged-1.0.0.tgz", "integrity": "sha512-d" },
                "node_modules/peer-tagged": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/peer-tagged/-/peer-tagged-1.0.0.tgz", "integrity": "sha512-e" },
                "node_modules/plain": {
                  "version": "1.0.0",
                  "resolved": "https://registry.npmjs.org/plain/-/plain-1.0.0.tgz",
                  "integrity": "sha512-f",
                  "optionalDependencies": { "opt-tagged": "canary" },
                  "peerDependencies": { "peer-tagged": "latest" }
                },
                "node_modules/plain/node_modules/tagged": { "version": "1.5.0", "resolved": "https://registry.npmjs.org/tagged/-/tagged-1.5.0.tgz", "integrity": "sha512-g" },
                "node_modules/tagged": { "version": "2.0.0", "resolved": "https://npm.pkg.github.com/download/tagged/2.0.0/0123abcd", "integrity": "sha512-h" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(2, removed)
        assertFalse(entry(shrinkwrap, "node_modules/plain").has("resolved"))
        assertFalse(entry(shrinkwrap, "node_modules/alias-ok").has("resolved"))
        for (key in listOf("node_modules/aliased", "node_modules/dev-tagged", "node_modules/opt-tagged", "node_modules/peer-tagged", "node_modules/plain/node_modules/tagged", "node_modules/tagged")) {
            assertEquals(entry(lock, key), entry(shrinkwrap, key), "$key changed")
        }
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().startsWith("package-lock.json keeps the URL of 5 package(s) asked for by dist-tag or URL"), warnings.single())
        assertTrue(warnings.single().endsWith(": aliased (npm:real@next), dev-tagged (beta), opt-tagged (canary), peer-tagged (latest), tagged (latest)"), warnings.single())
    }

    /**
     * `npm ci` takes the package's own specs from package.json, and its `overrides` replace specs
     * anywhere in the tree. A lockfile's root entry can lag behind the first and records none of
     * the second, so both are read from the package.json next to the lockfile.
     */
    @Test
    fun `stage reads the specs and overrides of the package json next to the lockfile`() {
        file(
            "package.json",
            """
            {
              "name": "pkg",
              "version": "1.0.0",
              "dependencies": { "drifted": "latest", "plain-ref": "^1.0.0", "ranged": "^1.0.0", "tag-ref": "next" },
              "overrides": {
                "by-missing-ref": "${'$'}nowhere",
                "by-plain-ref": "${'$'}plain-ref",
                "by-tag-ref": "${'$'}tag-ref",
                "over-range": "^1.2.0",
                "over-tag": "latest",
                "over-url@^1": "https://example.com/over-url-1.0.0.tgz",
                "parent": { ".": "1.0.0", "child": "next", "@scope/deep@2": { "deeper": "canary" } }
              }
            }
            """.trimIndent()
        )
        val names = listOf("@scope/deep", "by-missing-ref", "by-plain-ref", "by-tag-ref", "child", "deeper", "drifted", "over-range", "over-tag", "over-url", "parent", "plain-ref", "ranged", "tag-ref")
        val entries = names.joinToString(",\n") {
            """"node_modules/$it": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/$it/-/${it.substringAfter('/')}-1.0.0.tgz", "integrity": "sha512-x" }"""
        }
        val lock = file(
            "package-lock.json",
            """{ "lockfileVersion": 3, "packages": { "": { "dependencies": { "drifted": "^1.0.0", "ranged": "^1.0.0" } },""" + "\n$entries\n} }"
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        val kept = names.filter { entry(shrinkwrap, "node_modules/$it").has("resolved") }
        assertEquals(listOf("by-missing-ref", "by-tag-ref", "child", "deeper", "drifted", "over-tag", "over-url", "tag-ref"), kept)
        assertEquals(6, removed)
        assertTrue(warnings.single().startsWith("package-lock.json keeps the URL of 8 package(s)"), warnings.single())
        assertTrue(warnings.single().endsWith(" and 3 more"), warnings.single())
    }

    /** A v3 lockfile records what the package asks for in its root entry, which is enough when package.json is missing or unreadable. */
    @ParameterizedTest(name = "[{index}] package.json: {0}")
    @ValueSource(strings = ["missing", "not json", "[]", ""])
    fun `stage goes by the lockfile's root entry when package json says nothing`(packageJson: String) {
        if (packageJson == "missing") file("package.json").delete() else file("package.json", packageJson)

        val (_, removed, warnings) = stage(file("package-lock.json", v3Lockfile))

        assertEquals(7, removed)
        assertEquals(emptyList<String>(), warnings)
    }

    /**
     * Without a package.json, and without the root entry a v2 or v3 lockfile has, nothing says how
     * the package asks for its dependencies. Any of them could be asked for by dist-tag, so every
     * URL stays and the lockfile is copied as it is.
     */
    @Test
    fun `stage keeps every URL when nothing says what the package asks for`() {
        file("package.json").delete()
        val text = """
            {
              "lockfileVersion": 1,
              "dependencies": {
                "a": {
                  "version": "1.0.0",
                  "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz",
                  "dependencies": {
                    "b": { "version": "2.0.0", "resolved": "https://registry.npmjs.org/b/-/b-2.0.0.tgz" }
                  }
                }
              }
            }
        """.trimIndent()

        val (shrinkwrap, removed, warnings) = stage(file("package-lock.json", text))

        assertEquals(0, removed)
        assertEquals(text, shrinkwrap.readText())
        assertTrue(warnings.single().startsWith("package-lock.json keeps its 2 registry URL(s): no package.json next to it"), warnings.single())
    }

    /**
     * What an `overrides` entry or a hand edit can leave behind: a URL that no registry would
     * serve that package from. Looking the package up by name instead could fetch something else,
     * so the URL stays.
     */
    @Test
    fun `stage keeps a URL that is not a registry download of that package`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 3,
              "packages": {
                "": { "dependencies": { "elsewhere": "^1.0.0", "ok": "^1.0.0" } },
                "node_modules/@acme/wrong-version": { "version": "1.0.0", "resolved": "https://npm.pkg.github.com/download/@acme/wrong-version/9.9.9/0123abcd", "integrity": "sha512-a" },
                "node_modules/bad-url": { "version": "1.0.0", "resolved": "https://exa mple.com/bad-url/-/bad-url-1.0.0.tgz", "integrity": "sha512-b" },
                "node_modules/elsewhere": { "version": "1.0.0", "resolved": "https://example.com/builds/elsewhere-1.0.0.tgz", "integrity": "sha512-c" },
                "node_modules/gh-archive": { "version": "1.0.0", "resolved": "https://github.com/acme/gh-archive/archive/refs/tags/v1.0.0.tar.gz", "integrity": "sha512-d" },
                "node_modules/ok": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/ok/-/ok-1.0.0.tgz", "integrity": "sha512-e" },
                "node_modules/other-name": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/different/-/different-1.0.0.tgz", "integrity": "sha512-f" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(1, removed)
        assertFalse(entry(shrinkwrap, "node_modules/ok").has("resolved"))
        for (key in listOf("node_modules/@acme/wrong-version", "node_modules/bad-url", "node_modules/elsewhere", "node_modules/gh-archive", "node_modules/other-name")) {
            assertTrue(entry(shrinkwrap, key).has("resolved"), "$key lost its URL")
        }
        assertTrue(warnings.single().startsWith("package-lock.json keeps 5 URL(s) that are not the registry download of the package they install: "), warnings.single())
        assertTrue("node_modules/elsewhere -> https://example.com/builds/elsewhere-1.0.0.tgz" in warnings.single(), warnings.single())
    }

    @Test
    fun `stage does not change the lockfile it reads`() {
        val lock = file("package-lock.json", v3Lockfile)

        stage(lock)

        assertEquals(v3Lockfile, lock.readText())
    }

    /** Only the URL lines go: indentation, key order, `": "` and the trailing newline are npm's. */
    @Test
    fun `stage writes the shrinkwrap the way npm writes a lockfile`() {
        val (shrinkwrap) = stage(file("package-lock.json", v3Lockfile))

        val expected = v3Lockfile.lines().filterNot { Regex("""^\s*"resolved": "https?://""").containsMatchIn(it) }.joinToString("\n")
        assertEquals(expected, shrinkwrap.readText())
    }

    /**
     * The fixtures are npm's own output for one project that has every kind of dependency: plain,
     * scoped, nested, aliased, bundled, optional, peer and dev registry packages, a git repository,
     * a tarball URL in a registry's layout and one outside it, a `file:` tarball, a linked
     * directory and two workspaces. `kitchen-sink.v<n>.lock.json` came from
     * `npm install --package-lock-only --lockfile-version <n>`, and `.npm-omit.json` from the same
     * command with `--omit-lockfile-registry-resolved`. Staging the first next to that
     * package.json must give the second, byte for byte. Nothing in the project is asked for by
     * dist-tag, which is where this and npm's setting part ways.
     */
    @ParameterizedTest(name = "lockfile v{0}")
    @ValueSource(ints = [1, 2, 3])
    fun `stage writes what npm writes with omit-lockfile-registry-resolved`(version: Int) {
        fixture("kitchen-sink.package.json").copyTo(file("package.json"), overwrite = true)

        val (shrinkwrap, removed) = stage(fixture("kitchen-sink.v$version.lock.json"))

        assertEquals(if (version == 2) 26 else 13, removed)
        assertArrayEquals(fixture("kitchen-sink.v$version.npm-omit.json").readBytes(), shrinkwrap.readBytes())
    }

    @Test
    fun `stage writes empty objects and arrays as npm does`() {
        val lock = file(
            "package-lock.json",
            """{"lockfileVersion":3,"packages":{"":{"dependencies":{}},"node_modules/a":{"version":"1.0.0","resolved":"https://registry.npmjs.org/a/-/a-1.0.0.tgz","integrity":"sha512-a","os":[],"cpu":["x64","arm64"]}}}"""
        )

        val (shrinkwrap) = stage(lock)

        assertEquals(
            """
            {
              "lockfileVersion": 3,
              "packages": {
                "": {
                  "dependencies": {}
                },
                "node_modules/a": {
                  "version": "1.0.0",
                  "integrity": "sha512-a",
                  "os": [],
                  "cpu": [
                    "x64",
                    "arm64"
                  ]
                }
              }
            }
            """.trimIndent() + "\n",
            shrinkwrap.readText()
        )
    }

    /**
     * Lockfile v1 nests entries under `dependencies`, and v2 carries that tree next to `packages`.
     * In it an alias names its package in `version`, a tarball dependency has the URL as its
     * `version` and no `resolved`, and `requires` holds the specs.
     */
    @Test
    fun `stage walks the nested v1 dependencies tree`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 1,
              "requires": true,
              "dependencies": {
                "a": {
                  "version": "1.0.0",
                  "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz",
                  "integrity": "sha512-a",
                  "requires": { "b": "^2.0.0", "pinned": "https://example.com/pinned/-/pinned-1.0.0.tgz" },
                  "dependencies": {
                    "b": { "version": "2.0.0", "resolved": "https://registry.npmjs.org/b/-/b-2.0.0.tgz", "integrity": "sha512-b" }
                  }
                },
                "g": { "version": "git+ssh://git@github.com/acme/g.git#0123abcd", "from": "g@github:acme/g" },
                "ms-alias": { "version": "npm:ms@2.1.3", "resolved": "https://registry.npmjs.org/ms/-/ms-2.1.3.tgz", "integrity": "sha512-ms" },
                "pinned": { "version": "1.0.0", "resolved": "https://example.com/pinned/-/pinned-1.0.0.tgz", "integrity": "sha512-pinned" },
                "tarball": { "version": "https://example.com/tarball-1.0.0.tgz", "integrity": "sha512-tarball" },
                "types-alias": { "version": "npm:@types/ms@0.7.34", "resolved": "https://registry.npmjs.org/@types/ms/-/ms-0.7.34.tgz", "integrity": "sha512-types" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(4, removed)
        val tree = json.readTree(shrinkwrap)["dependencies"]
        assertFalse(tree["a"].has("resolved"))
        assertFalse(tree["a"]["dependencies"]["b"].has("resolved"))
        assertFalse(tree["ms-alias"].has("resolved"))
        assertFalse(tree["types-alias"].has("resolved"))
        assertEquals("sha512-b", tree["a"]["dependencies"]["b"]["integrity"].asText())
        assertEquals("^2.0.0", tree["a"]["requires"]["b"].asText())
        assertEquals("npm:ms@2.1.3", tree["ms-alias"]["version"].asText())
        assertEquals("git+ssh://git@github.com/acme/g.git#0123abcd", tree["g"]["version"].asText())
        assertEquals("https://example.com/tarball-1.0.0.tgz", tree["tarball"]["version"].asText())
        assertEquals("https://example.com/pinned/-/pinned-1.0.0.tgz", tree["pinned"]["resolved"].asText())
        assertTrue(warnings.single().endsWith(": pinned (https://example.com/pinned/-/pinned-1.0.0.tgz)"), warnings.toString())
    }

    /**
     * A v1 lockfile does not record what the package itself asks for, so that comes from
     * package.json. What its dependencies ask for is in each entry's `requires`.
     */
    @Test
    fun `stage reads a v1 lockfile's specs from package json and requires`() {
        file("package.json", """{ "name": "pkg", "version": "1.0.0", "dependencies": { "a": "^1.0.0", "root-tagged": "latest" } }""")
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 1,
              "requires": true,
              "dependencies": {
                "a": {
                  "version": "1.0.0",
                  "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz",
                  "integrity": "sha512-a",
                  "requires": { "b": "~2.0.0", "nested-tagged": "next" },
                  "dependencies": {
                    "nested-tagged": { "version": "3.0.0", "resolved": "https://registry.npmjs.org/nested-tagged/-/nested-tagged-3.0.0.tgz", "integrity": "sha512-n" }
                  }
                },
                "b": { "version": "2.0.1", "resolved": "https://registry.npmjs.org/b/-/b-2.0.1.tgz", "integrity": "sha512-b" },
                "root-tagged": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/root-tagged/-/root-tagged-1.0.0.tgz", "integrity": "sha512-r" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(2, removed)
        val tree = json.readTree(shrinkwrap)["dependencies"]
        assertFalse(tree["a"].has("resolved"))
        assertFalse(tree["b"].has("resolved"))
        assertTrue(tree["a"]["dependencies"]["nested-tagged"].has("resolved"))
        assertTrue(tree["root-tagged"].has("resolved"))
        assertTrue(warnings.single().endsWith(": nested-tagged (next), root-tagged (latest)"), warnings.toString())
    }

    /** A lockfile v2 holds every package twice, once in each section, and both lose the URL. */
    @Test
    fun `stage strips both sections of a v2 lockfile`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 2,
              "packages": {
                "node_modules/a": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz", "integrity": "sha512-a" }
              },
              "dependencies": {
                "a": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz", "integrity": "sha512-a" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed) = stage(lock)

        assertEquals(2, removed)
        val tree = json.readTree(shrinkwrap)
        assertFalse(tree["packages"]["node_modules/a"].has("resolved"))
        assertFalse(tree["dependencies"]["a"].has("resolved"))
        assertEquals(listOf("lockfileVersion", "packages", "dependencies"), tree.fieldNames().asSequence().toList())
    }

    /** Whatever the file looks like, byte order mark, CRLF and tabs included, it is copied and not rewritten. */
    @Test
    fun `stage copies a lockfile with no registry URLs byte for byte`() {
        val bytes = "$bom{\"lockfileVersion\":3,\r\n\t\"packages\": { \"node_modules/a\": { \"version\": \"1.0.0\", \"integrity\": \"sha512-a\" } } }".toByteArray()
        val lock = file("package-lock.json").also { it.writeBytes(bytes) }

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(0, removed)
        assertEquals(emptyList<String>(), warnings)
        assertArrayEquals(bytes, shrinkwrap.readBytes())
    }

    @Test
    fun `stage replaces a shrinkwrap that is already there`() {
        file("npm-shrinkwrap.json", "{ \"stale\": true }\n")

        val (shrinkwrap) = stage(file("package-lock.json", v3Lockfile))

        assertFalse(json.readTree(shrinkwrap).has("stale"))
        assertFalse(entry(shrinkwrap, "node_modules/ms").has("resolved"))
    }

    /** As before the URLs were removed: the publish goes on with the lockfile it has, and the log says why. */
    @Test
    fun `stage copies a lockfile that is not JSON and says so`() {
        val text = "<<<<<<< HEAD\n{ \"lockfileVersion\": 3 }\n"

        val (shrinkwrap, removed, warnings) = stage(file("package-lock.json", text))

        assertEquals(0, removed)
        assertEquals(text, shrinkwrap.readText())
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().startsWith("package-lock.json is not valid JSON"), warnings.single())
    }

    /** Files that parse but are no lockfile, like the `{}` some content packages commit, are copied without a word. */
    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = [
        "",
        "{}",
        "[]",
        "null",
        "\"text\"",
        "{\"packages\": [], \"dependencies\": \"x\"}",
        "{\"packages\": {\"node_modules/a\": null, \"node_modules/b\": \"x\", \"node_modules/c\": {\"resolved\": 1}}}",
    ])
    fun `stage copies a file with nothing to strip`(text: String) {
        val (shrinkwrap, removed, warnings) = stage(file("package-lock.json", text))

        assertEquals(0, removed)
        assertEquals(emptyList<String>(), warnings)
        assertEquals(text, shrinkwrap.readText())
    }

    @Test
    fun `stage reads a lockfile that starts with a byte order mark`() {
        val lock = file("package-lock.json", bom + v3Lockfile)

        val (shrinkwrap, removed) = stage(lock)

        assertEquals(7, removed)
        assertEquals('{', shrinkwrap.readText().first())
    }

    /** Nothing but `resolved` changes: text with quotes, backslashes and non-ASCII letters, numbers, nested values and null. */
    @Test
    fun `stage keeps every other value as it was`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 3,
              "packages": {
                "node_modules/a": {
                  "version": "1.0.0",
                  "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz",
                  "integrity": "sha512-a",
                  "license": "Café ☕ – \"quoted\" \\ back/slash \t tab",
                  "funding": [{ "type": "github", "url": "https://github.com/sponsors/a" }],
                  "engines": { "node": ">=18 <23" },
                  "optional": true,
                  "weight": 1.5,
                  "count": 12345678901234567890,
                  "nothing": null
                }
              }
            }
            """.trimIndent()
        )
        val expected = json.readTree(lock)
        (expected["packages"]["node_modules/a"] as ObjectNode).remove("resolved")

        val (shrinkwrap, removed) = stage(lock)

        assertEquals(1, removed)
        assertEquals(expected, json.readTree(shrinkwrap))
        val text = shrinkwrap.readText()
        assertTrue("\"license\": \"Café ☕ – \\\"quoted\\\" \\\\ back/slash \\t tab\"" in text, text)
        assertTrue("\"url\": \"https://github.com/sponsors/a\"" in text, text)
        assertTrue("\"count\": 12345678901234567890" in text, text)
    }

    @Test
    fun `staging a staged shrinkwrap changes nothing`() {
        val (first) = stage(file("package-lock.json", v3Lockfile))
        val once = first.readBytes()
        val again = file("again.json")

        assertEquals(0, NpmShrinkwrap.stage(first, again))

        assertArrayEquals(once, again.readBytes())
    }

    /** A bundle's lockfile lists hundreds of packages; this one has 20,000. */
    @Test
    fun `stage handles a large lockfile`() {
        val entries = (1..20_000).joinToString(",\n") {
            """"node_modules/@scope/pkg-$it": { "version": "1.0.$it", "resolved": "https://pkg.zerobias.org/@scope/pkg-$it/-/pkg-$it-1.0.$it.tgz", "integrity": "sha512-$it" }"""
        }

        val (shrinkwrap, removed) = stage(file("package-lock.json", "{ \"lockfileVersion\": 3, \"packages\": {\n$entries\n} }"))

        assertEquals(20_000, removed)
        val packages = json.readTree(shrinkwrap)["packages"]
        assertEquals(20_000, packages.size())
        assertFalse(packages.any { it.has("resolved") })
        assertEquals("sha512-20000", packages["node_modules/@scope/pkg-20000"]["integrity"].asText())
    }

    @Test
    fun `stripInPlace rewrites the shrinkwrap and returns its original bytes`() {
        val shrinkwrap = file("npm-shrinkwrap.json", v3Lockfile)

        val original = NpmShrinkwrap.stripInPlace(shrinkwrap)

        assertArrayEquals(v3Lockfile.toByteArray(), original)
        assertFalse(entry(shrinkwrap, "node_modules/ms").has("resolved"))
        assertEquals("sha512-ms", entry(shrinkwrap, "node_modules/ms")["integrity"].asText())
        assertEquals("packages/sibling", entry(shrinkwrap, "node_modules/sibling")["resolved"].asText())
    }

    /**
     * What goes back after the publish is the file as it was committed, whatever its formatting:
     * here a byte order mark, CRLF, four-space indent, no final newline, and a byte that is not
     * valid UTF-8.
     */
    @Test
    fun `stripInPlace returns bytes that put the file back exactly`() {
        val text = "$bom{\r\n    \"lockfileVersion\": 3,\r\n    \"packages\": {\r\n        \"node_modules/a\": { \"version\": \"1.0.0\", \"resolved\": \"https://registry.npmjs.org/a/-/a-1.0.0.tgz\", \"integrity\": \"sha512-a\", \"note\": \"X\" }\r\n    }\r\n}"
        val committed = text.toByteArray().also { it[it.indexOf('X'.code.toByte())] = 0xFF.toByte() }
        val shrinkwrap = file("npm-shrinkwrap.json").also { it.writeBytes(committed) }

        val original = NpmShrinkwrap.stripInPlace(shrinkwrap)

        assertFalse(entry(shrinkwrap, "node_modules/a").has("resolved"))
        assertFalse(shrinkwrap.readText().contains('\r'))
        shrinkwrap.writeBytes(original!!)
        assertArrayEquals(committed, shrinkwrap.readBytes())
    }

    @Test
    fun `stripInPlace leaves a shrinkwrap with no registry URLs alone`() {
        val text = "{ \"lockfileVersion\": 3, \"packages\": { \"node_modules/a\": { \"version\": \"1.0.0\" } } }"
        val shrinkwrap = file("npm-shrinkwrap.json", text)
        val modified = shrinkwrap.lastModified()

        assertNull(NpmShrinkwrap.stripInPlace(shrinkwrap))

        assertEquals(text, shrinkwrap.readText())
        assertEquals(modified, shrinkwrap.lastModified())
    }

    @Test
    fun `stripInPlace does nothing when there is no shrinkwrap`() {
        val shrinkwrap = file("npm-shrinkwrap.json")

        assertNull(NpmShrinkwrap.stripInPlace(shrinkwrap))

        assertFalse(shrinkwrap.exists())
    }

    @Test
    fun `stripInPlace leaves a shrinkwrap that is not JSON alone and says so`() {
        val shrinkwrap = file("npm-shrinkwrap.json", "not json")
        val warnings = mutableListOf<String>()

        assertNull(NpmShrinkwrap.stripInPlace(shrinkwrap) { warnings += it })

        assertEquals("not json", shrinkwrap.readText())
        assertTrue(warnings.single().startsWith("npm-shrinkwrap.json is not valid JSON"), warnings.single())
    }

    /** A link entry is skipped whatever its `resolved` holds, and a `resolved` that is no string is not a URL. */
    /**
     * A registry can go on serving a version's tarball at its URL after the version is gone from
     * the list npm resolves a name with: pkg.zerobias.org does for `@zerobias-org/util-connector@1.0.40`.
     * So a publish asks before a URL goes. This lockfile has one such version next to packages the
     * registry lists, one of them an alias, and to entries nothing is asked about: a public-registry
     * URL, which goes, and a dist-tag dependency and an entry without integrity, which stay anyway.
     */
    private val lockfileToAskAbout = """
        {
          "lockfileVersion": 2,
          "packages": {
            "": { "dependencies": { "@zerobias-org/listed": "^1.0.0", "@zerobias-org/lost": "^1.0.0", "@auditlogic/listed": "^2.0.0", "ms": "^2.0.0", "aliased": "npm:@zerobias-org/real@^3.0.0", "tagged": "latest" } },
            "node_modules/@zerobias-org/listed": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/@zerobias-org/listed/-/listed-1.0.0.tgz", "integrity": "sha512-listed" },
            "node_modules/@zerobias-org/lost": { "version": "1.0.40", "resolved": "https://pkg.zerobias.org/@zerobias-org/lost/-/lost-1.0.40.tgz", "integrity": "sha512-lost" },
            "node_modules/@auditlogic/listed": { "version": "2.0.0", "resolved": "https://npm.pkg.github.com/download/@auditlogic/listed/2.0.0/abc", "integrity": "sha512-gh" },
            "node_modules/ms": { "version": "2.0.0", "resolved": "https://registry.npmjs.org/ms/-/ms-2.0.0.tgz", "integrity": "sha512-ms" },
            "node_modules/aliased": { "name": "@zerobias-org/real", "version": "3.0.0", "resolved": "https://pkg.zerobias.org/@zerobias-org/real/-/real-3.0.0.tgz", "integrity": "sha512-real" },
            "node_modules/tagged": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/tagged/-/tagged-1.0.0.tgz", "integrity": "sha512-tagged" },
            "node_modules/unchecked": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/unchecked/-/unchecked-1.0.0.tgz" }
          },
          "dependencies": {
            "@zerobias-org/lost": { "version": "1.0.40", "resolved": "https://pkg.zerobias.org/@zerobias-org/lost/-/lost-1.0.40.tgz", "integrity": "sha512-lost" },
            "aliased": { "version": "npm:@zerobias-org/real@3.0.0", "resolved": "https://pkg.zerobias.org/@zerobias-org/real/-/real-3.0.0.tgz", "integrity": "sha512-real" },
            "ms": { "version": "2.0.0", "resolved": "https://registry.npmjs.org/ms/-/ms-2.0.0.tgz", "integrity": "sha512-ms" }
          }
        }
    """.trimIndent()

    private val firstParty = setOf(
        NpmShrinkwrap.Locked("@zerobias-org/listed", "1.0.0", "sha512-listed"),
        NpmShrinkwrap.Locked("@zerobias-org/lost", "1.0.40", "sha512-lost"),
        NpmShrinkwrap.Locked("@auditlogic/listed", "2.0.0", "sha512-gh"),
        NpmShrinkwrap.Locked("@zerobias-org/real", "3.0.0", "sha512-real"),
    )

    @Test
    fun `stage keeps the URL of a package the registry does not confirm`() {
        val lock = file("package-lock.json", lockfileToAskAbout)
        val shrinkwrap = file("npm-shrinkwrap.json")
        val asked = mutableListOf<Set<NpmShrinkwrap.Locked>>()
        val warnings = mutableListOf<String>()

        val removed = NpmShrinkwrap.stage(lock, shrinkwrap, { locked -> asked += locked; locked.filterTo(HashSet()) { it.name != "@zerobias-org/lost" } }) { warnings += it }

        assertEquals(listOf(firstParty), asked)
        assertEquals(6, removed)
        for (gone in listOf("@zerobias-org/listed", "@auditlogic/listed", "ms", "aliased")) assertFalse(entry(shrinkwrap, "node_modules/$gone").has("resolved"), gone)
        for (kept in listOf("@zerobias-org/lost", "tagged", "unchecked")) assertTrue(entry(shrinkwrap, "node_modules/$kept").has("resolved"), kept)
        val tree = json.readTree(shrinkwrap)["dependencies"]
        assertTrue(tree["@zerobias-org/lost"].has("resolved"))
        assertFalse(tree["aliased"].has("resolved"))
        assertFalse(tree["ms"].has("resolved"))
        assertEquals(3, warnings.size, warnings.toString())
        assertEquals(
            "package-lock.json keeps the URL of 1 package(s) that the registry did not confirm it serves under that name, version and integrity, " +
                "so only the URL is known to work: @zerobias-org/lost@1.0.40",
            warnings.last()
        )
    }

    @Test
    fun `stage removes every URL the registry confirms`() {
        val lock = file("package-lock.json", lockfileToAskAbout)
        val shrinkwrap = file("npm-shrinkwrap.json")
        val warnings = mutableListOf<String>()

        val removed = NpmShrinkwrap.stage(lock, shrinkwrap, { it }) { warnings += it }

        assertEquals(8, removed)
        assertFalse(entry(shrinkwrap, "node_modules/@zerobias-org/lost").has("resolved"))
        assertEquals(2, warnings.size, warnings.toString())
    }

    /** With the registry unreachable nothing is confirmed, so every URL it would have been asked about stays. */
    @Test
    fun `stage keeps the URLs it could not ask the registry about`() {
        val lock = file("package-lock.json", lockfileToAskAbout)
        val shrinkwrap = file("npm-shrinkwrap.json")
        val warnings = mutableListOf<String>()

        val removed = NpmShrinkwrap.stage(lock, shrinkwrap, { error("registry down\nand more") }) { warnings += it }

        assertEquals(2, removed)
        assertFalse(entry(shrinkwrap, "node_modules/ms").has("resolved"))
        for (kept in listOf("@zerobias-org/listed", "@zerobias-org/lost", "@auditlogic/listed", "aliased")) assertTrue(entry(shrinkwrap, "node_modules/$kept").has("resolved"), kept)
        assertTrue("package-lock.json: the registry could not be asked what it serves: registry down" in warnings, warnings.toString())
        assertTrue(warnings.last().endsWith("@auditlogic/listed@2.0.0, @zerobias-org/listed@1.0.0, @zerobias-org/lost@1.0.40, @zerobias-org/real@3.0.0"), warnings.last())
    }

    @Test
    fun `stage asks the registry nothing about the public registry's URLs`() {
        val lock = file(
            "package-lock.json",
            """{ "lockfileVersion": 3, "packages": { "": {}, "node_modules/ms": { "version": "2.0.0", "resolved": "https://REGISTRY.npmjs.org/ms/-/ms-2.0.0.tgz", "integrity": "sha512-ms" } } }"""
        )

        val removed = NpmShrinkwrap.stage(lock, file("npm-shrinkwrap.json"), { error("asked about $it") })

        assertEquals(1, removed)
    }

    /** An entry can lack a version. The registry is still asked, and has nothing to confirm it by. */
    @Test
    fun `stage hands an entry without a version to the registry as it is`() {
        val lock = file(
            "package-lock.json",
            """{ "lockfileVersion": 3, "packages": { "": {}, "node_modules/@zerobias-org/a": { "resolved": "https://pkg.zerobias.org/@zerobias-org/a/-/a-1.0.0.tgz", "integrity": "sha512-a" } } }"""
        )
        val asked = mutableListOf<Set<NpmShrinkwrap.Locked>>()

        val removed = NpmShrinkwrap.stage(lock, file("npm-shrinkwrap.json"), { asked += it; emptySet() })

        assertEquals(0, removed)
        assertEquals(listOf(setOf(NpmShrinkwrap.Locked("@zerobias-org/a", "", "sha512-a"))), asked)
    }

    @Test
    fun `stripInPlace leaves the file alone when the registry confirms nothing`() {
        val text = """{ "lockfileVersion": 3, "packages": { "": {}, "node_modules/@zerobias-org/a": { "version": "1.0.0", "resolved": "https://pkg.zerobias.org/@zerobias-org/a/-/a-1.0.0.tgz", "integrity": "sha512-a" } } }"""
        val shrinkwrap = file("npm-shrinkwrap.json", text)
        val modified = shrinkwrap.lastModified()
        val warnings = mutableListOf<String>()

        assertNull(NpmShrinkwrap.stripInPlace(shrinkwrap, { emptySet() }) { warnings += it })

        assertEquals(text, shrinkwrap.readText())
        assertEquals(modified, shrinkwrap.lastModified())
        assertEquals(1, warnings.size, warnings.toString())
    }

    @Test
    fun `stripInPlace removes the URLs the registry confirms`() {
        val shrinkwrap = file("npm-shrinkwrap.json", lockfileToAskAbout)

        val original = NpmShrinkwrap.stripInPlace(shrinkwrap, { locked -> locked.filterTo(HashSet()) { it.name != "@zerobias-org/lost" } })

        assertEquals(lockfileToAskAbout, original!!.decodeToString())
        assertFalse(entry(shrinkwrap, "node_modules/@zerobias-org/listed").has("resolved"))
        assertTrue(entry(shrinkwrap, "node_modules/@zerobias-org/lost").has("resolved"))
    }

    /**
     * npm checks what the consumer's registry serves against the locked `integrity`. An entry
     * without one would install whatever that registry holds under the name, so its URL stays.
     */
    @Test
    fun `stage keeps the URL of an entry locked without an integrity`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "lockfileVersion": 2,
              "packages": {
                "": { "dependencies": { "checked": "^1.0.0", "unchecked": "^1.0.0", "blank": "^1.0.0", "odd": "^1.0.0" } },
                "node_modules/checked": { "version": "1.0.0", "resolved": "https://npm.pkg.github.com/download/checked/1.0.0/abc", "integrity": "sha512-checked" },
                "node_modules/unchecked": { "version": "1.0.0", "resolved": "https://npm.pkg.github.com/download/unchecked/1.0.0/abc" },
                "node_modules/blank": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/blank/-/blank-1.0.0.tgz", "integrity": " " },
                "node_modules/odd": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/odd/-/odd-1.0.0.tgz", "integrity": 512 }
              },
              "dependencies": {
                "checked": { "version": "1.0.0", "resolved": "https://npm.pkg.github.com/download/checked/1.0.0/abc", "integrity": "sha512-checked" },
                "unchecked": {
                  "version": "1.0.0",
                  "resolved": "https://npm.pkg.github.com/download/unchecked/1.0.0/abc",
                  "dependencies": {
                    "nested": { "version": "2.0.0", "resolved": "https://registry.npmjs.org/nested/-/nested-2.0.0.tgz" }
                  }
                }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(2, removed)
        assertFalse(entry(shrinkwrap, "node_modules/checked").has("resolved"))
        for (kept in listOf("unchecked", "blank", "odd")) assertTrue(entry(shrinkwrap, "node_modules/$kept").has("resolved"), kept)
        val tree = json.readTree(shrinkwrap)["dependencies"]
        assertFalse(tree["checked"].has("resolved"))
        assertTrue(tree["unchecked"].has("resolved"))
        assertTrue(tree["unchecked"]["dependencies"]["nested"].has("resolved"))
        assertEquals(
            listOf(
                "package-lock.json keeps the URL of 5 package(s) locked without an integrity, which nothing else would check the download against: " +
                    "unchecked, unchecked > nested, node_modules/unchecked, node_modules/blank, node_modules/odd"
            ),
            warnings
        )
    }

    @Test
    fun `stage skips link entries and resolved values that are not strings`() {
        val lock = file(
            "package-lock.json",
            """
            {
              "packages": {
                "node_modules/linked": { "resolved": "https://registry.npmjs.org/linked/-/linked-1.0.0.tgz", "link": true },
                "node_modules/odd": { "version": "1.0.0", "resolved": true },
                "node_modules/a": { "version": "1.0.0", "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz", "integrity": "sha512-a" }
              }
            }
            """.trimIndent()
        )

        val (shrinkwrap, removed, warnings) = stage(lock)

        assertEquals(1, removed)
        assertEquals(emptyList<String>(), warnings)
        assertTrue(entry(shrinkwrap, "node_modules/linked").has("resolved"))
        assertTrue(entry(shrinkwrap, "node_modules/odd").has("resolved"))
        assertFalse(entry(shrinkwrap, "node_modules/a").has("resolved"))
    }

    /** The lines of a `dependency-specs` fixture: npm's verdict on a spec, and the spec. */
    private fun specs(name: String): List<Pair<String, String>> =
        javaClass.classLoader.getResource("fixtures/npm-shrinkwrap/$name")!!.readText().split('\n').filter { it.isNotEmpty() }
            .map { it.substringBefore('\t') to json.readTree(it.substringAfter('\t')).asText() }

    /**
     * `dependency-specs.*.tsv` hold npm's own verdict on each spec, from the npm-package-arg that
     * npm 10.9.4 checks a locked entry with: `range` when npm compares versions, `other` for a
     * dist-tag, a URL, a git or file spec, and one npm rejects. The `real` file has one spec of
     * every shape found in 4,300 of our lockfiles; the `synthetic` one has near misses built to
     * look like ranges. What npm does not read as a version or range must never be taken for one,
     * or a URL npm needs would go.
     */
    @ParameterizedTest
    @ValueSource(strings = ["dependency-specs.real.tsv", "dependency-specs.synthetic.tsv"])
    fun `asksForVersion never takes for a range what npm does not`(fixture: String) {
        val others = specs(fixture).filter { it.first == "other" }.map { it.second }

        assertTrue(others.isNotEmpty())
        assertEquals(emptyList<String>(), others.filter { NpmShrinkwrap.asksForVersion(it) })
    }

    /**
     * The other direction costs only a URL that could have gone. It holds for every range in our
     * lockfiles but one, which npm reads only by skipping the word in the middle of it.
     */
    @Test
    fun `asksForVersion reads the ranges our lockfiles use`() {
        val ranges = specs("dependency-specs.real.tsv").filter { it.first == "range" }.map { it.second }

        assertTrue(ranges.size > 100, ranges.size.toString())
        assertEquals(listOf(">=2.806.0 && <3.0.0"), ranges.filterNot { NpmShrinkwrap.asksForVersion(it) })
    }

    /** Of the made-up specs npm reads as ranges, most are read here too; the rest are its lenient forms. */
    @Test
    fun `asksForVersion reads most of the ranges npm reads`() {
        val ranges = specs("dependency-specs.synthetic.tsv").filter { it.first == "range" }.map { it.second }

        val read = ranges.count { NpmShrinkwrap.asksForVersion(it) }

        assertTrue(read * 2 > ranges.size, "$read of ${ranges.size}")
    }

    @ParameterizedTest(name = "[{index}] \"{0}\"")
    @ValueSource(strings = [
        "", " ", "*", "x", "1", "1.2", "1.2.3", "v1.2.3", "=1.2.3", "^1.2.3", "~1.2", "~>1.2.3", ">=1.0.0 <2.0.0", ">= 1.0.0", "1.x", "1.2.x",
        "1.2.3 - 2.3.4", "^1.0.0 || ^2.0.0", "^1||^2", "1.0.0-beta.1", "1.0.0-rc.1+build.5", "1.0.3-SNAPSHOT-20261201-1311.0",
        "npm:other@^1.2.3", "npm:@scope/other@1.0.0", "npm:other",
    ])
    fun `asksForVersion is true for a version or a range`(spec: String) {
        assertTrue(NpmShrinkwrap.asksForVersion(spec))
    }

    @ParameterizedTest(name = "[{index}] \"{0}\"")
    @ValueSource(strings = [
        "latest", "next", "beta", "v2-beta", "npm:other@latest", "npm:other@npm:third@1", "https://example.com/a.tgz",
        "git+ssh://git@github.com/a/b.git", "github:a/b", "a/b", "file:../a", "../a", "workspace:*", "1.2.3-rc.tgz", "1.2.3.4", "^^1.0.0",
        ">=1.0.0 && <2.0.0", "1.2.3 || latest", "99999999999999999999.0.0",
    ])
    fun `asksForVersion is false for anything else`(spec: String) {
        assertFalse(NpmShrinkwrap.asksForVersion(spec))
    }

    /**
     * npm 9 and later pack a shrinkwrap when package.json has no `files` list or the list names it.
     * A pattern that might match counts as naming it, and so does a package.json that can't be read.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = [
        "{}",
        "{ \"files\": null }",
        "{ \"files\": \"dist\" }",
        "{ \"files\": [\"dist\", \"npm-shrinkwrap.json\"] }",
        "{ \"files\": [\"./npm-shrinkwrap.json\"] }",
        "{ \"files\": [\"/npm-shrinkwrap.json\"] }",
        "{ \"files\": [\"NPM-Shrinkwrap.json\"] }",
        "{ \"files\": [\"*.json\"] }",
        "{ \"files\": [\"**\"] }",
        "{ \"files\": [\".\"] }",
        "{ \"files\": [\"./\"] }",
        "{ \"files\": [\"\"] }",
        "{ \"files\": [\"dist\", \"!npm-shrinkwrap.json\"] }",
        "{ \"files\": [\"npm-{shrinkwrap,other}.json\"] }",
        "{ \"files\": [7] }",
        "not json",
        "",
    ])
    fun `isPacked says yes when files is absent, names the shrinkwrap or might`(packageJson: String) {
        assertTrue(NpmShrinkwrap.isPacked(file("package.json", packageJson)))
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = [
        "{ \"files\": [] }",
        "{ \"files\": [\"dist\"] }",
        "{ \"files\": [\"index.yml\", \"package-lock.json\", \"lib/npm-shrinkwrap.json\"] }",
        "{ \"files\": [\"dist/\", \"./lib\", \"README.md\"] }",
    ])
    fun `isPacked says no when files lists other paths only`(packageJson: String) {
        assertFalse(NpmShrinkwrap.isPacked(file("package.json", packageJson)))
    }

    @Test
    fun `isPacked says yes when there is no package json`() {
        file("package.json").delete()

        assertTrue(NpmShrinkwrap.isPacked(file("package.json")))
    }
}
