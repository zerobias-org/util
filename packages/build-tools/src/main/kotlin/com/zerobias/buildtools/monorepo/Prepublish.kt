package com.zerobias.buildtools.monorepo

import com.fasterxml.jackson.core.util.DefaultIndenter
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter
import com.fasterxml.jackson.core.util.Separators
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File

/**
 * Kotlin port of `org/devops/tools/scripts/prepublish-standalone.js`.
 *
 * Prepares a workspace package for standalone publishing by:
 * 1. Scanning source files (TS/JS), shell scripts, npm scripts, config files,
 *    and YAML files for package references
 * 2. Resolving each reference against root `package.json` dependencies +
 *    devDependencies + workspace package versions
 * 3. Writing a modified `package.json` to the package dir (or `--target-dir`)
 *    with the resolved dependency set, sorted alphabetically, no devDependencies,
 *    plus root overrides copied verbatim
 *
 * Two deliberate differences from the JS script: a package's own `peerDependencies`
 * and `optionalDependencies` stay out of `dependencies` (a peer copied in at the
 * workspace's pinned version makes consumers install a second copy of it), and
 * imports found only in test files (`*.spec.*`, `*.test.*`) are not runtime deps.
 * Root overrides are copied in, but not one that conflicts with the package's own spec for a
 * direct dependency (see [withoutDirectDependencyConflicts]).
 * [Result.excludedDeps] names what these rules left out. The package still builds
 * and tests against those, so [Result.gateDependencies] keeps them, resolved as the
 * JS script resolves them, and the gate's snapshot ([resolveRootDeps]) reads that.
 *
 * **Parity contract:** [Result.gateDependencies] must match what the bash/JS script
 * writes for the same input, and [Result.dependencies] is that minus
 * [Result.excludedDeps]. This is enforced by `PrepublishParityTest`.
 *
 * Used by:
 * - `zb.monorepo-publish` plugin (via PrepublishTask) — full publish flow
 * - `zb.monorepo-gate` plugin (via writeGateStamp) — `resolveRootDeps()` for
 *   the gate stamp's rootDeps snapshot (--dry-run equivalent, no file writes)
 *
 * **NOT used by:** the per-project `zb.base.gradle.kts` flow (which serves
 * `auditlogic/module-gradle` consumers and has its own publish path).
 */
object Prepublish {

    private const val BACKUP_SUFFIX = ".prepublish-backup"

    // ── Static constants (match prepublish-standalone.js) ────────────

    /** Manual overrides for bin → package mappings. Currently empty in JS. */
    private val BIN_PACKAGE_OVERRIDES: Map<String, String> = emptyMap()

    /** Packages that look like real deps but should be ignored (false positives). */
    private val IGNORED_PACKAGES = setOf(
        "src", "dist", "test", "scripts", "node", "bin", "sdk", "api", "lib", "generated",
    )

    /** Hardcoded additional deps required at runtime by codegen templates. */
    private val PACKAGE_ADDITIONAL_DEPS: Map<String, List<String>> = mapOf(
        "@zerobias-org/util-api-client-base" to listOf("qs"),
    )

    /** The hydra-schema package whose locked version is stamped as `schemaVersion`. */
    const val HYDRA_SCHEMA_PACKAGE = "@zerobias-com/hydra-schema"

    /**
     * Runtime hydra deps whose presence means this package should be stamped
     * with the resolved `@zerobias-com/hydra-schema` version (see resolve()).
     *
     * hydra-schema itself is a trigger: a package depending on the DDL directly
     * is the clearest case of "built against a specific schema", yet it was
     * originally excluded — so the one package in platform that declares
     * hydra-schema as a real dependency (platform-content) was the only one the
     * gate noticed on a bump and the only one never stamped. Keep in sync with
     * HYDRA_STAMP_TRIGGERS in prepublish-standalone.js.
     */
    private val HYDRA_STAMP_TRIGGERS = listOf(
        "@zerobias-com/hydra-core",
        "@zerobias-com/hydra-dao",
        HYDRA_SCHEMA_PACKAGE,
    )

    /** Node.js builtin modules that must NEVER appear in published deps. */
    private val NODE_BUILTINS = setOf(
        "fs", "path", "http", "https", "crypto", "stream", "url", "util", "os",
        "child_process", "events", "assert", "buffer", "net", "tls", "dns",
        "readline", "zlib",
    )

    // ── Public API ───────────────────────────────────────────────────

    data class Options(
        val dryRun: Boolean = false,
        val restore: Boolean = false,
        val includeBuildTools: Boolean = false,
        val targetDir: File? = null,
    )

    /**
     * Result of a `resolve()` call.
     *
     * - `dependencies` is the final sorted dep map written to the output file
     * - `overrides` is taken from root `package.json` with npm `$name`
     *   references dereferenced (see [dereferenceOverrides])
     * - `addedDeps` lists deps that were newly added (for the report)
     * - `missingDeps` lists scanned packages NOT found in root (warnings)
     */
    data class Result(
        val dependencies: Map<String, String>,
        val overrides: Map<String, Any?>,
        val addedDeps: List<String>,
        val missingDeps: List<String>,
        val outputPath: File,
        /** Packages left out on purpose: the package's own peers and optional deps, and test-only imports. */
        val excludedDeps: Set<String> = emptySet(),
        /**
         * [dependencies] plus each name in [excludedDeps] that resolves, at the version it would have had there,
         * sorted. The package still builds and tests against those, so the gate's snapshot is taken from this map.
         */
        val gateDependencies: Map<String, String> = dependencies,
    )

    /**
     * Run prepublish on a package.
     *
     * In `--dry-run` mode: returns the Result without modifying any files.
     * In normal mode: writes the modified package.json (with backup) and returns the Result.
     * In `--restore` mode: restores from backup (if present) and returns an empty Result.
     */
    fun resolve(serviceDir: File, rootDir: File, options: Options = Options()): Result {
        val servicePackageJsonPath = File(serviceDir, "package.json")
        val outputPackageJsonPath = options.targetDir
            ?.let { File(it, "package.json") }
            ?: servicePackageJsonPath

        if (options.restore) {
            restoreBackup(outputPackageJsonPath)
            return emptyResult(outputPackageJsonPath)
        }

        // Read root package.json
        val rootPackageJsonPath = File(rootDir, "package.json")
        val rootPackageJson = readJson(rootPackageJsonPath)
        val rootDeps = stringMapField(rootPackageJson, "dependencies")
        val rootDevDeps = stringMapField(rootPackageJson, "devDependencies")
        val rootOverrides = dereferenceOverrides(
            mapField(rootPackageJson, "overrides"),
            rootDeps,
            rootDevDeps,
        )

        // Build workspace map: package name → version, and name → full package.json
        val workspacePackages = mutableMapOf<String, String>()
        val workspacePackageJsons = mutableMapOf<String, Map<String, Any?>>()
        val workspaces = listField<String>(rootPackageJson, "workspaces")
        for (ws in workspaces) {
            val wsPath = File(rootDir, "$ws/package.json")
            if (!wsPath.exists()) continue
            try {
                val wsPkg = readJson(wsPath)
                val name = wsPkg["name"] as? String ?: continue
                val version = wsPkg["version"] as? String ?: continue
                workspacePackages[name] = version
                workspacePackageJsons[name] = wsPkg
            } catch (_: Exception) { /* skip unparseable */ }
        }

        // Read service package.json (the source for scanning)
        val servicePackageJson = readJson(servicePackageJsonPath)
        val outputPackageJson: MutableMap<String, Any?> = if (options.targetDir != null && outputPackageJsonPath.exists()) {
            // ng-packagr style: merge into existing target
            readJson(outputPackageJsonPath).toMutableMap()
        } else {
            servicePackageJson.toMutableMap()
        }

        // Determine if build tools are skipped (default: yes, unless flag or import-artifact: service)
        @Suppress("UNCHECKED_CAST")
        val zerobias = servicePackageJson["zerobias"] as? Map<String, Any?>
        val importArtifact = zerobias?.get("import-artifact") as? String
        val skipBuildTools = !options.includeBuildTools && importArtifact != "service"

        // ── Scan all sources ──
        val scannedImports = scanImports(serviceDir)
        val testOnlyImports = scanTestImports(serviceDir) - scannedImports

        // Shell scripts: scanned if NOT skipping build tools, OR if files-array contains *.sh
        val filesArray = listField<String>(servicePackageJson, "files")
        val hasShellInFiles = filesArray.any { f -> f.endsWith(".sh") || f == "*.sh" || f.contains("*.sh") }
        val shellDeps = if (!skipBuildTools || hasShellInFiles) scanShellScripts(serviceDir) else emptySet()

        // Script dependencies: only when NOT skipping build tools
        val scriptDeps = if (!skipBuildTools) {
            val binMap = discoverBinMap(rootDir)
            extractScriptDependencies(mapField(servicePackageJson, "scripts"), binMap)
        } else emptySet()

        // YAML extends scanning (always runs)
        val yamlDeps = scanYamlFiles(serviceDir)

        // Config file scanning (always runs — eslint/prettier configs)
        val configDeps = scanConfigFiles(serviceDir)

        // Existing service dependencies (preserved)
        val existingDeps = buildMap<String, String> {
            putAll(stringMapField(servicePackageJson, "dependencies"))
            if (options.targetDir != null) {
                putAll(stringMapField(outputPackageJson, "dependencies"))
            }
        }

        // The package's own peers (the consumer provides them) and optional deps (npm installs
        // them from the package's own `optionalDependencies`). Neither belongs in `dependencies`.
        // A name the package also lists in its own `dependencies` stays a dependency.
        val peerNames = buildSet {
            for (pkg in listOf(servicePackageJson, outputPackageJson)) {
                addAll(stringMapField(pkg, "peerDependencies").keys)
                addAll(stringMapField(pkg, "optionalDependencies").keys)
            }
        } - existingDeps.keys

        // ── Build the requiredDeps set ──
        val requiredDeps = mutableSetOf<String>()
        requiredDeps.addAll(scannedImports)
        requiredDeps.addAll(shellDeps)
        requiredDeps.addAll(scriptDeps)
        requiredDeps.addAll(yamlDeps)
        requiredDeps.addAll(configDeps)
        requiredDeps.addAll(existingDeps.keys)

        // Implicit deps based on package name patterns
        val packageName = servicePackageJson["name"] as? String ?: ""
        if (packageName.contains("eslint-config")) {
            requiredDeps.addAll(listOf(
                "eslint",
                "@typescript-eslint/eslint-plugin",
                "@typescript-eslint/parser",
                "eslint-plugin-unicorn",
            ))
        }
        if (packageName.contains("prettier-config")) {
            requiredDeps.add("prettier")
        }

        // Hardcoded additional deps for specific packages
        PACKAGE_ADDITIONAL_DEPS[packageName]?.let { requiredDeps.addAll(it) }

        // Peers go before the transitive expansion, so a workspace peer's own deps stay out too.
        val excludedDeps = requiredDeps.filter { it in peerNames }.toMutableSet()
        requiredDeps.removeAll(excludedDeps)

        // Workspace transitive expansion: if a required dep IS a workspace pkg,
        // pull in its transitive dependencies recursively
        val transitiveDeps = mutableSetOf<String>()
        for (pkg in requiredDeps.toSet()) {
            if (workspacePackageJsons.containsKey(pkg)) {
                transitiveDeps.addAll(getWorkspaceTransitiveDeps(pkg, workspacePackageJsons))
            }
        }
        requiredDeps.addAll(transitiveDeps)
        val transitivePeers = requiredDeps.filter { it in peerNames }
        requiredDeps.removeAll(transitivePeers.toSet())
        excludedDeps.addAll(transitivePeers)
        excludedDeps.addAll(testOnlyImports - requiredDeps)
        // The JS script still expands an excluded workspace package; report what that would have added.
        for (pkg in excludedDeps.toSet()) {
            if (workspacePackageJsons.containsKey(pkg)) {
                excludedDeps.addAll(getWorkspaceTransitiveDeps(pkg, workspacePackageJsons) - requiredDeps)
            }
        }

        // ── Resolve each required dep ──
        val newDependencies = mutableMapOf<String, String>()
        val addedDeps = mutableListOf<String>()
        val missingDeps = mutableListOf<String>()

        for (pkg in requiredDeps) {
            // Skip ignored packages
            if (pkg in IGNORED_PACKAGES) continue
            // Skip self
            if (pkg == packageName) continue

            // 1. Workspace package?
            workspacePackages[pkg]?.let { version ->
                newDependencies[pkg] = version
                if (!existingDeps.containsKey(pkg)) addedDeps.add("$pkg@$version (workspace)")
                return@let
            }
            if (newDependencies.containsKey(pkg)) continue

            // 2. Root deps?
            rootDeps[pkg]?.let { version ->
                newDependencies[pkg] = version
                if (!existingDeps.containsKey(pkg)) addedDeps.add("$pkg@$version")
                return@let
            }
            if (newDependencies.containsKey(pkg)) continue

            // 3. Root devDeps?
            rootDevDeps[pkg]?.let { version ->
                newDependencies[pkg] = version
                if (!existingDeps.containsKey(pkg)) addedDeps.add("$pkg@$version (dev)")
                return@let
            }
            if (newDependencies.containsKey(pkg)) continue

            // 4. Node.js builtin?
            if (pkg in NODE_BUILTINS) continue

            // 5. Existing service dep?
            existingDeps[pkg]?.let { version ->
                newDependencies[pkg] = version
                return@let
            }
            if (newDependencies.containsKey(pkg)) continue

            // 6. Missing
            missingDeps.add(pkg)
        }

        // Sort dependencies alphabetically (matches JS Object.keys().sort())
        val sortedDependencies = newDependencies.toSortedMap()

        val publishedOverrides = withoutDirectDependencyConflicts(
            rootOverrides,
            buildMap {
                for (pkg in listOf(servicePackageJson, outputPackageJson)) {
                    putAll(stringMapField(pkg, "peerDependencies"))
                    putAll(stringMapField(pkg, "optionalDependencies"))
                }
                putAll(sortedDependencies)
            },
        )

        // The excluded names, resolved as the loop above would (none is in existingDeps), for the gate's snapshot.
        val gateDependencies = sortedDependencies.toSortedMap()
        for (pkg in excludedDeps) {
            if (pkg in IGNORED_PACKAGES || pkg == packageName) continue
            (workspacePackages[pkg] ?: rootDeps[pkg] ?: rootDevDeps[pkg])?.let { gateDependencies[pkg] = it }
        }

        if (options.dryRun) {
            return Result(
                dependencies = sortedDependencies,
                overrides = publishedOverrides,
                addedDeps = addedDeps,
                missingDeps = missingDeps,
                outputPath = outputPackageJsonPath,
                excludedDeps = excludedDeps,
                gateDependencies = gateDependencies,
            )
        }

        // Write the modified package.json (with backup if not target-dir mode)
        if (options.targetDir == null) {
            createBackup(servicePackageJsonPath)
        }

        outputPackageJson["dependencies"] = sortedDependencies
        outputPackageJson.remove("devDependencies")
        if (publishedOverrides.isNotEmpty()) {
            outputPackageJson["overrides"] = publishedOverrides
        }

        // Stamp the resolved hydra-schema version for packages that consume the
        // hydra runtime (hydra-core / hydra-dao). Lets downstream tooling know
        // which schema version this package was published against. Read from the
        // root package-lock.json so it reflects the actually-installed version.
        // Parity: prepublish-standalone.js `readHydraSchemaVersion`.
        //
        // Whatever this writes MUST also be recorded in the gate stamp via
        // [resolveSchemaVersion] — it is a publish input the source hash and the
        // rootDeps snapshot cannot see. Both paths go through [schemaVersionFor]
        // so they can't drift apart.
        schemaVersionFor(sortedDependencies.keys, rootDir)?.let { schemaVersion ->
            outputPackageJson["schemaVersion"] = schemaVersion
        }

        writeJson(outputPackageJsonPath, outputPackageJson)

        return Result(
            dependencies = sortedDependencies,
            overrides = publishedOverrides,
            addedDeps = addedDeps,
            missingDeps = missingDeps,
            outputPath = outputPackageJsonPath,
            excludedDeps = excludedDeps,
            gateDependencies = gateDependencies,
        )
    }

    /**
     * Resolve which root deps + overrides this package uses, without writing
     * any files. Used by the gate stamp's rootDeps snapshot. Equivalent to
     * `resolve(... dryRun=true)` followed by extracting the resolved set.
     *
     * Reads [Result.gateDependencies], not [Result.dependencies]: a package's peers and
     * test-only imports stay out of what it publishes, but it still builds and tests
     * against them. So a root bump of one still invalidates the stamp
     * ([StampValidator]), marks the package affected (`ChangeDetector`) and counts as
     * a change for publishing (`PublishChangeDetector`), as it did before they were
     * left out of `dependencies`.
     *
     * Override values are stored as `JSON.stringify(value)` to preserve type
     * information for the rootDeps drift check (matches TS GateStamp.ts).
     */
    fun resolveRootDeps(serviceDir: File, rootDir: File): Map<String, String> {
        val result = resolve(serviceDir, rootDir, Options(dryRun = true))
        val rootPkg = readJson(File(rootDir, "package.json"))
        val rootDeps = stringMapField(rootPkg, "dependencies")
        val rootDevDeps = stringMapField(rootPkg, "devDependencies")
        val rootOverrides = mapField(rootPkg, "overrides")
        val allRootDeps = rootDeps + rootDevDeps

        val resolved = linkedMapOf<String, String>()
        // Resolved deps that came from root (not workspace), peers and test-only imports included
        for ((name, version) in result.gateDependencies) {
            if (allRootDeps[name] == version) {
                resolved[name] = version
            }
        }
        // Plus overrides (always included as JSON-stringified values)
        for ((name, value) in rootOverrides) {
            resolved[name] = jsonStringifyValue(value)
        }
        return resolved
    }

    /**
     * The `schemaVersion` [resolve] would stamp into this package's published
     * manifest, or null when this package isn't stamped. Pure — writes nothing.
     *
     * Exists because `schemaVersion` is a publish input that nothing else in the
     * gate's cache key can see. [resolveRootDeps] derives its snapshot from
     * import-scanned dependencies, and `@zerobias-com/hydra-schema` is DDL/SQL
     * that no service ever `import`s — so bumping hydra-schema changes the
     * published output while leaving sourceHash and rootDeps identical. Without
     * this the gate marks every stamped package VALID, `prepublishPackage` is
     * skipped, and the artifact ships the previous schemaVersion.
     *
     * Read from the lock (not the root package.json range) because that is what
     * [resolve] stamps: a caret range can stay `^2.0.50` while the lock moves
     * 2.0.50 → 2.0.51, which must still invalidate the gate.
     */
    fun resolveSchemaVersion(serviceDir: File, rootDir: File): String? {
        val result = resolve(serviceDir, rootDir, Options(dryRun = true))
        return schemaVersionFor(result.dependencies.keys, rootDir)
    }

    /**
     * Single source of truth for "does this dependency set get a schemaVersion,
     * and what is it". Shared by [resolve]'s write path and [resolveSchemaVersion]
     * so the stamped value and the gate's recorded value cannot diverge.
     * It reads the final `dependencies`, so a hydra package listed only as a peer gets no stamp.
     */
    internal fun schemaVersionFor(dependencyNames: Set<String>, rootDir: File): String? =
        if (HYDRA_STAMP_TRIGGERS.any { dependencyNames.contains(it) }) {
            readHydraSchemaVersion(rootDir)
        } else {
            null
        }

    // ── Scanners ─────────────────────────────────────────────────────

    private val FROM_REGEX = Regex("""\bfrom\s+['"]([^'"]+)['"]""")
    private val BARE_IMPORT_REGEX = Regex("""\bimport\s+['"]([^'"]+)['"]""")
    private val REQUIRE_REGEX = Regex("""\brequire\s*\(\s*['"]([^'"]+)['"]\s*\)""")

    private val IMPORT_FILE_EXTENSIONS = listOf(".ts", ".js", ".mts", ".mjs")
    private val IMPORT_SKIP_DIRS = setOf("node_modules", "dist", ".git", "coverage", "test", "tests", "__tests__")

    /**
     * Test and tooling files beside the source: `*.spec.ts`, `*.test.ts`, `*.e2e-spec.ts`, Cypress
     * `*.cy.ts`, Storybook `*.stories.ts`, and the setup files `test.ts`, `test-setup.ts`, `setupTests.ts`.
     */
    private val TEST_FILE_REGEX =
        Regex("""(\.(spec|test|e2e-spec|cy|stories)|^(test|test-setup|setup-tests|setupTests))\.(ts|js|mts|mjs)$""")

    fun isTestFile(file: File): Boolean = TEST_FILE_REGEX.containsMatchIn(file.name)

    /**
     * Scan TS/JS source files for `import`/`require` statements, skipping test files.
     * Returns the set of distinct package names referenced.
     */
    fun scanImports(serviceDir: File): Set<String> {
        val imports = mutableSetOf<String>()
        scanDirectoryForFiles(serviceDir, IMPORT_FILE_EXTENSIONS, IMPORT_SKIP_DIRS) { file ->
            if (isTestFile(file)) return@scanDirectoryForFiles
            val content = file.readText()
            for (match in FROM_REGEX.findAll(content)) {
                extractPackageName(match.groupValues[1])?.let { imports.add(it) }
            }
            for (match in BARE_IMPORT_REGEX.findAll(content)) {
                extractPackageName(match.groupValues[1])?.let { imports.add(it) }
            }
            for (match in REQUIRE_REGEX.findAll(content)) {
                extractPackageName(match.groupValues[1])?.let { imports.add(it) }
            }
        }

        // Also scan files listed in package.json `files` array (root-level JS entry points)
        val pkgFile = File(serviceDir, "package.json")
        if (pkgFile.exists()) {
            try {
                val pkg = readJson(pkgFile)
                val filesArray = listField<String>(pkg, "files")
                for (filePattern in filesArray) {
                    if (IMPORT_FILE_EXTENSIONS.any { filePattern.endsWith(it) }) {
                        val f = File(serviceDir, filePattern)
                        if (f.exists() && f.isFile) {
                            val content = f.readText()
                            for (match in FROM_REGEX.findAll(content)) extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                            for (match in BARE_IMPORT_REGEX.findAll(content)) extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                            for (match in REQUIRE_REGEX.findAll(content)) extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                        }
                    }
                }
                val main = pkg["main"] as? String
                if (main != null && IMPORT_FILE_EXTENSIONS.any { main.endsWith(it) }) {
                    val f = File(serviceDir, main)
                    if (f.exists() && f.isFile) {
                        val content = f.readText()
                        for (match in FROM_REGEX.findAll(content)) extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                        for (match in BARE_IMPORT_REGEX.findAll(content)) extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                        for (match in REQUIRE_REGEX.findAll(content)) extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                    }
                }
            } catch (_: Exception) { /* ignore parse errors */ }
        }

        return imports
    }

    /** Package names imported by the test files that [scanImports] skips. */
    fun scanTestImports(serviceDir: File): Set<String> {
        val imports = mutableSetOf<String>()
        scanDirectoryForFiles(serviceDir, IMPORT_FILE_EXTENSIONS, IMPORT_SKIP_DIRS) { file ->
            if (!isTestFile(file)) return@scanDirectoryForFiles
            val content = file.readText()
            for (regex in listOf(FROM_REGEX, BARE_IMPORT_REGEX, REQUIRE_REGEX)) {
                for (match in regex.findAll(content)) {
                    extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                }
            }
        }
        return imports
    }

    /**
     * Extract a package name from an import path.
     * Returns null for relative paths and node: protocol imports.
     */
    private fun extractPackageName(importPath: String): String? {
        if (importPath.startsWith(".") || importPath.startsWith("/")) return null
        if (importPath.startsWith("node:")) return null
        return if (importPath.startsWith("@")) {
            val parts = importPath.split("/")
            if (parts.size < 2) null else "${parts[0]}/${parts[1]}"
        } else {
            importPath.split("/")[0]
        }
    }

    // Shell script scanning regexes (case-insensitive)
    private val NODE_MODULES_REGEX = Regex("""node_modules/(@[a-z0-9][-a-z0-9]*/[a-z0-9][-a-z0-9._]*|[a-z0-9][-a-z0-9._]*)""", RegexOption.IGNORE_CASE)
    private val VAR_PATH_REGEX = Regex("""\$\{?[A-Z_]+}?/(@[a-z0-9][-a-z0-9]*/[a-z0-9][-a-z0-9._]*)""", RegexOption.IGNORE_CASE)
    private val SCOPED_PKG_REGEX = Regex("""(?:^|[\s"'])(@[a-z0-9][-a-z0-9]*/[a-z0-9][-a-z0-9._]*)(?:[\s"'\n]|$)""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val NPX_REGEX = Regex("""npx\s+(?:node\s+)?(?:\$[A-Z_]+/)?(?:node_modules/)?(@[a-z0-9][-a-z0-9]*/[a-z0-9][-a-z0-9._]*|[a-z][a-z0-9-]*)""", RegexOption.IGNORE_CASE)

    /**
     * Scan shell scripts for package references.
     */
    fun scanShellScripts(serviceDir: File): Set<String> {
        val packages = mutableSetOf<String>()
        val toScan = mutableListOf<File>()

        // src/, scripts/, and root-level .sh files
        listOf("src", "scripts").forEach { sub ->
            val dir = File(serviceDir, sub)
            if (dir.exists()) {
                dir.walkTopDown().filter { it.isFile && it.name.endsWith(".sh") }.forEach { toScan.add(it) }
            }
        }
        serviceDir.listFiles { f -> f.isFile && f.name.endsWith(".sh") }?.forEach { toScan.add(it) }

        for (file in toScan) {
            val content = try { file.readText() } catch (_: Exception) { continue }
            for (match in NODE_MODULES_REGEX.findAll(content)) {
                val pkg = match.groupValues[1].lowercase()
                if (isValidPackageName(pkg)) packages.add(pkg)
            }
            for (match in VAR_PATH_REGEX.findAll(content)) {
                val pkg = match.groupValues[1].lowercase()
                if (isValidPackageName(pkg)) packages.add(pkg)
            }
            for (match in SCOPED_PKG_REGEX.findAll(content)) {
                val pkg = match.groupValues[1].lowercase()
                if (isValidPackageName(pkg)) packages.add(pkg)
            }
            for (match in NPX_REGEX.findAll(content)) {
                val pkg = match.groupValues[1].lowercase()
                if (isValidPackageName(pkg)) packages.add(pkg)
            }
        }

        return packages
    }

    /**
     * Extract package dependencies from npm script commands.
     * Looks for npx invocations, node_modules/.bin paths, leading bin commands,
     * and `node --import` patterns.
     */
    fun extractScriptDependencies(scripts: Map<String, Any?>, binMap: Map<String, String>): Set<String> {
        val deps = mutableSetOf<String>()

        for ((_, scriptCmdRaw) in scripts) {
            val scriptCmd = scriptCmdRaw as? String ?: continue
            // Split on common command separators
            val parts = scriptCmd.split(';', '&', '|')
            for (part in parts) {
                val trimmed = part.trim()

                // npx <pkg>
                Regex("""npx\s+(?:--[^\s]+\s+)*([^\s]+)""").find(trimmed)?.let { m ->
                    val pkg = m.groupValues[1]
                    if (!pkg.startsWith("-") && !pkg.startsWith(".")) {
                        when {
                            binMap.containsKey(pkg) -> deps.add(binMap[pkg]!!)
                            pkg.startsWith("@") -> {
                                val parts2 = pkg.split("/")
                                if (parts2.size >= 2) deps.add("${parts2[0]}/${parts2[1]}")
                            }
                            else -> deps.add(pkg.split("/")[0])
                        }
                    }
                }

                // node_modules/.bin/<tool>
                Regex("""node_modules/\.bin/([^\s]+)""").find(trimmed)?.let { m ->
                    binMap[m.groupValues[1]]?.let { deps.add(it) }
                }

                // Leading tool name (camelCase or kebab)
                Regex("""^([a-zA-Z][-a-zA-Z0-9]*)""").find(trimmed)?.let { m ->
                    binMap[m.groupValues[1]]?.let { deps.add(it) }
                }

                // node --import <pkg>
                Regex("""node\s+--import\s+([^\s/]+)""").find(trimmed)?.also { m ->
                    val pkg = m.groupValues[1]
                    if (pkg.startsWith("@")) {
                        val parts2 = pkg.split("/")
                        if (parts2.size >= 2) {
                            deps.add("${parts2[0]}/${parts2[1]}")
                        }
                    } else {
                        deps.add(pkg.split("/")[0])
                    }
                }
            }
        }

        return deps
    }

    private val CONFIG_FILE_PATTERNS = listOf(
        "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs",
        ".eslintrc.js", ".eslintrc.cjs", ".eslintrc.mjs",
        "prettier.config.js", "prettier.config.mjs",
        ".prettierrc.js", ".prettierrc.cjs",
    )

    /**
     * Scan eslint/prettier config files for package imports.
     */
    fun scanConfigFiles(serviceDir: File): Set<String> {
        val imports = mutableSetOf<String>()
        for (pattern in CONFIG_FILE_PATTERNS) {
            val file = File(serviceDir, pattern)
            if (!file.exists()) continue
            try {
                val content = file.readText()
                for (match in FROM_REGEX.findAll(content)) {
                    extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                }
                for (match in BARE_IMPORT_REGEX.findAll(content)) {
                    extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                }
                for (match in REQUIRE_REGEX.findAll(content)) {
                    extractPackageName(match.groupValues[1])?.let { imports.add(it) }
                }
            } catch (_: Exception) { /* ignore */ }
        }
        return imports
    }

    private val EXTENDS_ARRAY_REGEX = Regex("""extends:\s*\n((?:\s+-\s+["']?[^\n]+["']?\n?)+)""", RegexOption.IGNORE_CASE)
    private val EXTENDS_ARRAY_ITEM_REGEX = Regex("""-\s+["']?([^"'\n]+)["']?""", RegexOption.IGNORE_CASE)
    private val EXTENDS_SINGLE_REGEX = Regex("""extends:\s+["'](@?[a-z0-9][-a-z0-9._]*(?:/[a-z0-9][-a-z0-9._]*)?)["']""", RegexOption.IGNORE_CASE)

    /**
     * Scan YAML files for `extends:` directives that reference npm packages.
     */
    fun scanYamlFiles(serviceDir: File): Set<String> {
        val packages = mutableSetOf<String>()
        val skipDirs = setOf("node_modules", "dist", ".git", "coverage")

        scanDirectoryForFiles(
            root = serviceDir,
            extensions = listOf(".yml", ".yaml"),
            skipDirs = skipDirs,
        ) { file ->
            val content = file.readText()

            // Array form
            for (match in EXTENDS_ARRAY_REGEX.findAll(content)) {
                val arrayContent = match.groupValues[1]
                for (itemMatch in EXTENDS_ARRAY_ITEM_REGEX.findAll(arrayContent)) {
                    val rawValue = itemMatch.groupValues[1].trim()
                    if (rawValue.contains(":")) continue
                    if (rawValue.startsWith(".") || rawValue.startsWith("/")) continue
                    val pkg = if (rawValue.startsWith("@")) {
                        val parts = rawValue.split("/")
                        if (parts.size >= 2) "${parts[0]}/${parts[1]}" else continue
                    } else {
                        rawValue.split("/")[0]
                    }
                    if (isValidPackageName(pkg)) packages.add(pkg)
                }
            }

            // Single string form
            for (match in EXTENDS_SINGLE_REGEX.findAll(content)) {
                val pkg = match.groupValues[1]
                if (pkg.contains(":")) continue
                if (pkg.startsWith(".") || pkg.startsWith("/")) continue
                if (isValidPackageName(pkg)) packages.add(pkg)
            }
        }

        return packages
    }

    // ── Bin map discovery ────────────────────────────────────────────

    /**
     * Walk node_modules and build a map of bin command name → package name.
     * Reads each package's `bin` field (string or object).
     */
    fun discoverBinMap(rootDir: File): Map<String, String> {
        val binMap = mutableMapOf<String, String>()
        val nodeModulesDir = File(rootDir, "node_modules")
        if (!nodeModulesDir.exists()) return binMap

        fun processPackage(pkgDir: File, packageName: String) {
            val pkgJsonFile = File(pkgDir, "package.json")
            if (!pkgJsonFile.exists()) return
            try {
                val pkgJson = readJson(pkgJsonFile)
                when (val bin = pkgJson["bin"]) {
                    is String -> {
                        // Single bin: command name = package name without scope
                        val cmdName = if (packageName.startsWith("@")) {
                            packageName.split("/").getOrNull(1) ?: packageName
                        } else {
                            packageName
                        }
                        binMap[cmdName] = packageName
                    }
                    is Map<*, *> -> {
                        for (key in bin.keys) {
                            (key as? String)?.let { binMap[it] = packageName }
                        }
                    }
                    else -> { /* no bin */ }
                }
            } catch (_: Exception) { /* skip unparseable */ }
        }

        nodeModulesDir.listFiles()?.forEach { entry ->
            if (!entry.isDirectory || entry.name.startsWith(".")) return@forEach
            if (entry.name.startsWith("@")) {
                // Scoped package: walk @scope/* subdirectories
                entry.listFiles()?.forEach { scopeEntry ->
                    if (scopeEntry.isDirectory) {
                        processPackage(scopeEntry, "${entry.name}/${scopeEntry.name}")
                    }
                }
            } else {
                processPackage(entry, entry.name)
            }
        }

        // Apply overrides
        for ((cmd, pkg) in BIN_PACKAGE_OVERRIDES) binMap[cmd] = pkg

        return binMap
    }

    // ── Workspace transitive expansion ───────────────────────────────

    private fun getWorkspaceTransitiveDeps(
        packageName: String,
        workspacePackageJsons: Map<String, Map<String, Any?>>,
        visited: MutableSet<String> = mutableSetOf(),
    ): Set<String> {
        if (packageName in visited) return emptySet()
        visited.add(packageName)
        val pkgJson = workspacePackageJsons[packageName] ?: return emptySet()
        val deps = mutableSetOf<String>()
        val pkgDeps = stringMapField(pkgJson, "dependencies")
        for (depName in pkgDeps.keys) {
            deps.add(depName)
            if (workspacePackageJsons.containsKey(depName)) {
                deps.addAll(getWorkspaceTransitiveDeps(depName, workspacePackageJsons, visited))
            }
        }
        return deps
    }

    // ── Validation helpers ───────────────────────────────────────────

    private val SCOPE_REGEX = Regex("""^[a-z0-9][-a-z0-9]*$""")
    private val UNSCOPED_REGEX = Regex("""^[a-z0-9][-a-z0-9._]*$""")
    private val SCOPED_NAME_REGEX = Regex("""^[a-z0-9][-a-z0-9._]*$""")

    fun isValidPackageName(name: String?): Boolean {
        if (name.isNullOrEmpty()) return false
        if (name.startsWith(".") || name.startsWith("-") || name.startsWith("$")) return false
        if (name.any { it in "\"';|&=[](){}"  }) return false
        if (name.startsWith("@")) {
            val parts = name.split("/")
            if (parts.size != 2) return false
            val scope = parts[0].substring(1)
            val pkg = parts[1]
            return SCOPE_REGEX.matches(scope) && SCOPED_NAME_REGEX.matches(pkg)
        }
        return UNSCOPED_REGEX.matches(name)
    }

    // ── Backup / Restore ─────────────────────────────────────────────

    private fun createBackup(packageJsonPath: File) {
        val backupPath = File(packageJsonPath.parentFile, packageJsonPath.name + BACKUP_SUFFIX)
        if (!backupPath.exists()) {
            packageJsonPath.copyTo(backupPath, overwrite = false)
        }
    }

    private fun restoreBackup(packageJsonPath: File): Boolean {
        val backupPath = File(packageJsonPath.parentFile, packageJsonPath.name + BACKUP_SUFFIX)
        if (!backupPath.exists()) return false
        backupPath.copyTo(packageJsonPath, overwrite = true)
        backupPath.delete()
        return true
    }

    private fun emptyResult(outputPath: File) = Result(
        dependencies = emptyMap(),
        overrides = emptyMap(),
        addedDeps = emptyList(),
        missingDeps = emptyList(),
        outputPath = outputPath,
    )

    // ── JSON helpers ─────────────────────────────────────────────────

    private val mapper: ObjectMapper = ObjectMapper().registerKotlinModule().apply {
        val indenter = DefaultIndenter("  ", "\n")
        val separators = Separators.createDefaultInstance()
            .withObjectFieldValueSpacing(Separators.Spacing.AFTER)
        val printer = DefaultPrettyPrinter()
            .withSeparators(separators)
            .also { it.indentObjectsWith(indenter) }
            .also { it.indentArraysWith(indenter) }
        setDefaultPrettyPrinter(printer)
        enable(SerializationFeature.INDENT_OUTPUT)
    }

    private fun readJson(file: File): MutableMap<String, Any?> {
        return mapper.readValue(file)
    }

    private fun writeJson(file: File, value: Map<String, Any?>) {
        val json = mapper.writeValueAsString(value)
        file.writeText(json + "\n")
    }

    /**
     * Extract the resolved `@zerobias-com/hydra-schema` version from the root
     * `package-lock.json`. Returns null when there is no lock file or no
     * hydra-schema entry ("if there is one"). Supports lockfileVersion 2/3
     * (`packages["node_modules/<pkg>"]`) with a v1 fallback (`dependencies`).
     * Mirrors `readHydraSchemaVersion` in prepublish-standalone.js.
     *
     * Public so the gate can record the same value it stamps — see
     * [resolveSchemaVersion].
     */
    fun readHydraSchemaVersion(rootDir: File): String? {
        val lockFile = File(rootDir, "package-lock.json")
        if (!lockFile.exists()) return null
        val lock = try {
            readJson(lockFile)
        } catch (_: Exception) {
            return null
        }
        return hydraSchemaVersionFromLock(lock)
    }

    /**
     * [readHydraSchemaVersion] against an already-parsed lock. Split out so
     * callers holding lock JSON from somewhere other than the working tree —
     * e.g. `git show <ref>:package-lock.json` in PublishChangeDetector — resolve
     * the version identically instead of reimplementing the lookup.
     */
    @Suppress("UNCHECKED_CAST")
    fun hydraSchemaVersionFromLock(lock: Map<String, Any?>): String? {
        val packages = lock["packages"] as? Map<String, Any?>
        (packages?.get("node_modules/$HYDRA_SCHEMA_PACKAGE") as? Map<String, Any?>)
            ?.get("version")?.let { return it as? String }
        val deps = lock["dependencies"] as? Map<String, Any?>
        (deps?.get(HYDRA_SCHEMA_PACKAGE) as? Map<String, Any?>)
            ?.get("version")?.let { return it as? String }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun stringMapField(json: Map<String, Any?>, key: String): Map<String, String> {
        val raw = json[key] as? Map<String, Any?> ?: return emptyMap()
        return raw.mapNotNull { (k, v) -> if (v is String) k to v else null }.toMap()
    }

    /**
     * The root overrides less each one that would conflict with the published package's own spec
     * for one of its direct dependencies (`dependencies`, `peerDependencies`, `optionalDependencies`):
     * an override whose value, or `"."` value for a nested one, differs from that spec.
     *
     * npm refuses those outright when it runs in the package's directory, as `npm publish` does:
     *
     *     npm error code EOVERRIDE
     *     npm error Override for @zerobias-org/types-core-js@^2.0.4 conflicts with direct dependency
     *
     * The common case is a peer. clients' root pins `"@zerobias-org/types-core-js": "$@zerobias-org/types-core-js"`,
     * dereferenced to `2.0.4`, and angular-client declares the same package as a peer `^2.0.4`. Before peers were
     * kept out of `dependencies` the peer was also copied in at `2.0.4`, which matched. Dropping the override costs
     * nothing: npm applies only the installing project's own overrides, so a published package's are ignored by
     * its consumers. A nested override without `"."` changes nothing about the dependency itself and stays.
     */
    private fun withoutDirectDependencyConflicts(
        overrides: Map<String, Any?>,
        directSpecs: Map<String, String>,
    ): Map<String, Any?> {
        if (overrides.isEmpty()) return overrides
        val out = linkedMapOf<String, Any?>()
        for ((name, value) in overrides) {
            val own = directSpecs[name]
            val pinned = value as? String ?: (value as? Map<*, *>)?.get(".") as? String
            if (own != null && pinned != null && pinned != own) {
                println(
                    "  [prepublish] dropping override '$name': '$pinned' would conflict with " +
                        "the package's own spec '$own' for it (npm EOVERRIDE)",
                )
                continue
            }
            out[name] = value
        }
        return out
    }

    /**
     * Dereference npm `$name` override references against the root's own
     * dependencies.
     *
     * npm lets an override reuse the version of a direct dependency by name:
     *
     *     "overrides": { "@scope/pkg": "$@scope/pkg" }
     *
     * That resolves relative to the package.json the override lives in. Root
     * declares the dep, so it resolves at the root — but prepublish copies
     * root overrides into the package being published, where the dep does not
     * exist, and `npm publish` then fails with:
     *
     *     npm error Unable to resolve reference $@scope/pkg
     *
     * Substituting the concrete version keeps the author's intent (one source
     * of truth at the root) while producing a package.json that stands alone.
     *
     * A reference that cannot be resolved is dropped rather than copied
     * through: an unresolvable override would fail the publish outright,
     * whereas omitting it only forgoes a pin.
     *
     * NOTE: this is deliberately NOT applied in [resolveRootDeps]. That feeds
     * the gate stamp's rootDeps snapshot, which must keep recording the raw
     * root value — rewriting it there would invalidate every existing
     * gate-stamp in the repo.
     */
    private fun dereferenceOverrides(
        overrides: Map<String, Any?>,
        rootDeps: Map<String, String>,
        rootDevDeps: Map<String, String>,
    ): Map<String, Any?> {
        if (overrides.isEmpty()) return overrides
        val allRootDeps = rootDeps + rootDevDeps
        val out = linkedMapOf<String, Any?>()
        for ((name, value) in overrides) {
            if (value !is String || !value.startsWith("$")) {
                out[name] = value
                continue
            }
            val referenced = value.substring(1)
            val resolved = allRootDeps[referenced]
            if (resolved != null) {
                out[name] = resolved
            } else {
                println(
                    "  [prepublish] dropping override '$name': " +
                        "reference '$value' is not a root dependency",
                )
            }
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun mapField(json: Map<String, Any?>, key: String): Map<String, Any?> {
        return (json[key] as? Map<String, Any?>) ?: emptyMap()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> listField(json: Map<String, Any?>, key: String): List<T> {
        return (json[key] as? List<T>) ?: emptyList()
    }

    /**
     * Match JS `JSON.stringify(value)` for any value.
     */
    private fun jsonStringifyValue(value: Any?): String {
        // Use a non-pretty mapper for compact JSON.stringify equivalent
        return ObjectMapper().registerKotlinModule().writeValueAsString(value)
    }

    // ── File walking ─────────────────────────────────────────────────

    private fun scanDirectoryForFiles(
        root: File,
        extensions: List<String>,
        skipDirs: Set<String>,
        action: (File) -> Unit,
    ) {
        if (!root.exists()) return
        // Only skip subdirectories whose name is in skipDirs — never skip the
        // root directory itself even if its name matches (e.g. a package named
        // "test/"). Mirrors the JS scanDirectory which only checks names of
        // child entries, not the starting directory.
        root.walkTopDown()
            .onEnter { dir -> dir == root || dir.name !in skipDirs }
            .filter { it.isFile && extensions.any { ext -> it.name.endsWith(ext) } }
            .forEach { file ->
                try {
                    action(file)
                } catch (_: Exception) { /* ignore unreadable files */ }
            }
    }
}
