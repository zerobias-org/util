@file:OptIn(ExperimentalStdlibApi::class)

import com.github.gradle.node.npm.task.NpmTask
import com.zerobias.buildtools.tasks.OrgPublish
import com.zerobias.buildtools.tasks.registerDataloader
import com.zerobias.buildtools.tasks.resolveDataloaderForceMode
import com.zerobias.buildtools.util.NpmRegistry
import com.zerobias.buildtools.util.NpmShrinkwrap
import com.zerobias.buildtools.util.PackageJsonReader
import com.zerobias.buildtools.util.declareNodeModulesOutput

/**
 * zb.content — leaf plugin for content-catalog NPM packages that ship
 * YAML / metadata artifacts rather than TypeScript code (vendor, tag,
 * suite, product, framework, standard, crosswalk, benchmark, etc.).
 *
 * No generate/compile/Docker phases. Wires:
 *   validate        → repo-supplied via rootProject.extra["contentValidator"]
 *                      (no default; missing slot is a build-time error —
 *                       compose your validator from SchemaPrimitives)
 *                     + ElementContentRules for packages with elements/:
 *                       fatal with zb.elementRules=enforce in the repo's
 *                       gradle.properties, reported only otherwise
 *   testIntegration → NeonDataloaderTask (loads artifact into ephemeral
 *                      Neon Postgres branch — this is the universal
 *                      "is this loadable?" contract across content types)
 *   publishNpm      → npm publish --tag next + shrinkwrap staging
 *   promoteAll      → dist-tag promotion (next → dev/qa/uat/latest)
 *
 * Per-package build.gradle.kts is one line:
 *   plugins { id("zb.content") }
 *
 * Per-repo validator (root build.gradle.kts) — composed from
 * com.zerobias.buildtools.content.SchemaPrimitives:
 *
 *   import com.zerobias.buildtools.content.SchemaPrimitives
 *   extra["contentValidator"] = { proj: org.gradle.api.Project ->
 *       require(proj.file("index.yml").isFile) { ... }
 *       val doc = SchemaPrimitives.parseYaml(proj.file("index.yml"))
 *       SchemaPrimitives.requireUuid(doc["id"], "id")
 *       // ... rest of repo-specific rules ...
 *   }
 */

plugins {
    id("zb.base")
    id("com.github.node-gradle.node")
}

val npmDistTag: String = extra["npmDistTag"] as String
@Suppress("UNCHECKED_CAST")
val npmDistTags: List<String> = extra["npmDistTags"] as List<String>

// ── Node.js configuration (npm publish path uses NpmTask) ──
// Resolve nvm-managed Node from .nvmrc so the Gradle daemon uses the correct
// version even when its inherited PATH points to a different system Node.
val nvmDir = System.getenv("NVM_DIR")?.let { java.io.File(it) }
    ?: java.io.File(System.getProperty("user.home"), ".nvm")
val nvmrcFile = project.rootDir.resolve(".nvmrc")
val nvmNodeVersion = if (nvmrcFile.exists()) nvmrcFile.readText().trim().removePrefix("v") else null
val nvmNodeBinDir: String? = if (nvmNodeVersion != null) {
    val binDir = nvmDir.resolve("versions/node/v${nvmNodeVersion}/bin")
    if (binDir.exists()) binDir.absolutePath else null
} else null

node {
    download.set(false)
}

if (nvmNodeBinDir != null) {
    tasks.withType<NpmTask>().configureEach {
        val currentPath = System.getenv("PATH") ?: ""
        environment.put("PATH", "${nvmNodeBinDir}:${currentPath}")
    }
}

// ════════════════════════════════════════════════════════════
// VALIDATE phase — repo-supplied content check (strict slot).
//
// Each content repo MUST declare what "valid" means for its artifact
// type by setting `extra["contentValidator"]` on the root project.
// Signature:
//
//     extra["contentValidator"] = { proj: org.gradle.api.Project ->
//         // throw on invalid; return normally on valid
//     }
//
// Util ships SchemaPrimitives (UUID/enum/string/yaml-json parse/etc.)
// in com.zerobias.buildtools.content. Repos compose their validator
// from those primitives + repo-specific rules.
//
// No default — missing slot is a build-time error. The earlier
// vendor-shaped fallback was content-type-specific and pretended to
// cover types it actually didn't (suite/product/framework/etc. with
// different npm-name formulas, deeper layouts, missing index.yml on
// tag, …). Forcing each repo to declare its own validator avoids the
// silent "wrong rules pass for the wrong type" failure mode.
// ════════════════════════════════════════════════════════════

val validateContent by tasks.registering {
    group = "lifecycle"
    description = "Validate content package — repo-supplied via rootProject.extra[\"contentValidator\"]"
    inputs.file("package.json")
    doLast {
        @Suppress("UNCHECKED_CAST")
        val validator: ((org.gradle.api.Project) -> Unit) =
            if (rootProject.extra.has("contentValidator")) {
                rootProject.extra.get("contentValidator") as (org.gradle.api.Project) -> Unit
            } else throw GradleException(
                "[zb.content] No contentValidator declared on root project. " +
                "Set rootProject.extra[\"contentValidator\"] in your root " +
                "build.gradle.kts. Compose from " +
                "com.zerobias.buildtools.content.SchemaPrimitives — see the " +
                "zb.content header comment for an example."
            )

        validator(project)

        // Element content rules are the same for every artifact type that
        // ships elements (framework, standard, benchmark), so they run here
        // rather than in each repo's validator. The repo enforces them with
        // zb.elementRules=enforce in gradle.properties — see ElementContentRules.
        if (project.file("elements").isDirectory) {
            val rules = com.zerobias.buildtools.content.ElementContentRules
            val violations = rules.checkPackage(project.projectDir)
            val mode = rules.parseMode(rootProject.findProperty(rules.MODE_PROPERTY))
            val verdict = rules.judge(project.path, violations, mode)

            // In enforce mode list what fails first; advisory link warnings after.
            val ordered = violations.sortedBy { !it.blocking }
            val shown = if (verdict.outcome.fails) 25 else 5
            val listing = ordered.take(shown).joinToString("") { "\n  $it" } +
                if (ordered.size > shown) "\n  … and ${ordered.size - shown} more" else ""
            when {
                verdict.outcome.fails -> throw GradleException("[element-rules] ${verdict.message}$listing")
                verdict.outcome == com.zerobias.buildtools.content.ElementContentRules.Outcome.PASS ->
                    logger.lifecycle("[element-rules] ${verdict.message}")
                else -> logger.warn("[element-rules] ${verdict.message}$listing")
            }
        }

        logger.lifecycle("[validate] passed for ${project.path}")
    }
}

tasks.named("validate") {
    dependsOn(validateContent)
}

// ════════════════════════════════════════════════════════════
// NPM INSTALL — required for publish (shrinkwrap staging needs lockfile
// with deps resolved). Skipped for packages without dependencies.
// ════════════════════════════════════════════════════════════

val npmInstallContent by tasks.registering(NpmTask::class) {
    group = "lifecycle"
    description = "Install npm dependencies (skipped when package.json declares none)"
    npmCommand.set(listOf("install"))
    // --no-workspaces: install ONLY this package, don't walk up to the
    //   workspace root and resolve sibling packages. zbb still uses the
    //   root `workspaces` declaration for content-package discovery, but
    //   we don't want each per-vendor install to rewrite root
    //   package-lock.json — that left the working tree dirty and broke
    //   zb.base.pushVersion's rebase fallback when the matrix raced.
    //   See zerobias-org/vendor run 25018847869.
    // --no-package-lock: don't write a per-package package-lock.json
    //   either. Content packages have at most one external dep that
    //   lockfile-pins to "latest", so the lockfile carries no real
    //   determinism — it would just be more dirty-tree noise.
    args.set(listOf("--no-workspaces", "--no-package-lock"))
    workingDir.set(project.projectDir)
    inputs.file("package.json")
    declareNodeModulesOutput(project.file("node_modules"))

    // Skip when the package has no dependencies. Running `npm install`
    // on a no-deps content package creates an empty node_modules/
    // containing an internal `.package-lock` cache file that the
    // dataloader recursively walks for some artifact types (e.g.
    // tag's TagArtifactLoader) and chokes on:
    //
    //   error: Unable to handle tag '.package-lock', id is missing
    //
    // Reproduced on zerobias-com/tag run 25090064467. Vendor doesn't
    // hit this only because its dataloader processor reads index.yml
    // directly rather than walking the directory tree.
    onlyIf {
        val pkgFile = project.file("package.json")
        if (!pkgFile.isFile) return@onlyIf false
        val pkgJson = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            .readTree(pkgFile)
        val hasDeps = pkgJson["dependencies"]?.let { it.isObject && it.size() > 0 } == true
        val hasDevDeps = pkgJson["devDependencies"]?.let { it.isObject && it.size() > 0 } == true
        val needsInstall = hasDeps || hasDevDeps
        if (!needsInstall) {
            logger.lifecycle("[npmInstallContent] no deps declared — skipping")
        }
        needsInstall
    }
}

// ════════════════════════════════════════════════════════════
// TEST INTEGRATION — load artifact into an ephemeral Neon branch.
//
// NeonDataloaderTask provisions a Neon Postgres branch on-the-fly via the
// Neon API, runs dataloader with the branch's PG env injected directly
// into the subprocess (overriding any inherited shell PG vars), then
// deletes the branch. Same pattern as zb.typescript's dataloaderExec.
//
// Requires NEON_API_KEY + NEON_PROJECT_ID in the env. Locally these come
// from the slot via vault refs declared in the repo's zbb.yaml; in CI
// they're imported via hashicorp/vault-action before gate runs.
//
// Skips cleanly (no failure) when NEON_API_KEY is absent — keeps local
// gate runs without vault credentials from blowing up.
// ════════════════════════════════════════════════════════════

// Env-aware force selection — see resolveDataloaderForceMode.
// Previously content used no-force (skip on name@version cache hit), which
// meant a content change without a version bump would stamp the gate green
// without ever re-validating. Adopting the same default as typescript /
// collectorbot closes that hole while keeping local runs fast via
// --force-direct (top-level reload only, transitive cache hits skip).
val (useForce, useForceDirect) = resolveDataloaderForceMode()

val dataloaderExec = registerDataloader(force = useForce, forceDirect = useForceDirect) {
    // Dataloader resolves the artifact's dependencies from node_modules; without
    // an explicit dep on npmInstallContent gradle 8+ flags the implicit input
    // and fails the build (validation-type problem on parallel runs).
    dependsOn(npmInstallContent)
    // Content validation must complete before we spend time provisioning a
    // Neon branch + running the dataloader — a structurally invalid artifact
    // would burn ~30s of branch + load before hitting the same validator.
    // dependsOn (not mustRunAfter) so the order also holds when someone
    // runs `:foo:dataloaderExec` directly without going through `gate`.
    dependsOn(validateContent)
}

// Wire the content-master dataloader load into BOTH `testIntegration` (so
// `zbb test` exercises it — content has no other in-process test) and
// `testDataloader` (a direct `gate` dependency in zb.base, mirroring
// zb.typescript-collectorbot). The `testDataloader` edge is what makes the
// load a REQUIRED step of `gate`; the `testIntegration` edge alone did not
// reliably run under gate for content, and left `zbb testDataloader` a no-op.
tasks.named("testIntegration") {
    dependsOn(dataloaderExec)
}
tasks.named("testDataloader") {
    dependsOn(dataloaderExec)
}

// ════════════════════════════════════════════════════════════
// PUBLISH phase — npm publish with version patching & promotion
// (mirrors zb.typescript-collectorbot publish phase, minus Docker)
// ════════════════════════════════════════════════════════════

val isDryRun: Boolean = extra["isDryRun"] as Boolean
val isOrgPublish: Boolean = extra["isOrgPublish"] as Boolean
@Suppress("UNCHECKED_CAST")
val preflightChecks = extra["preflightChecks"] as TaskProvider<*>
@Suppress("UNCHECKED_CAST")
val stagedPackages = extra["stagedPackages"] as MutableList<Pair<String, java.io.File>>

fun patchPackageJsonVersion(pkgFile: java.io.File, newVersion: String): String {
    val originalContent = pkgFile.readText()
    val patchedContent = originalContent.replace(
        Regex(""""version"\s*:\s*"[^"]+""""),
        """"version": "$newVersion""""
    )
    pkgFile.writeText(patchedContent)
    return originalContent
}

var originalPackageJson: String? = null
var packageJsonBeforeChangelog: String? = null

val patchPackageJson by tasks.registering {
    group = "publish"
    description = "Patch package.json with resolved version"
    doLast {
        val pkgFile = project.file("package.json")
        val ver = project.version.toString()
        originalPackageJson = patchPackageJsonVersion(pkgFile, ver)
        logger.lifecycle("Patched package.json version to $ver")
    }
}

val restorePackageJson by tasks.registering {
    group = "publish"
    description = "Restore original package.json after publish"
    doLast {
        val pkgFile = project.file("package.json")
        val content = originalPackageJson
        if (content != null) {
            pkgFile.writeText(content)
            logger.lifecycle("Restored original package.json")
        }
    }
}

// Stage an npm-shrinkwrap.json alongside package-lock.json so the npm pack
// tarball contains a lockfile. npm's `pack` hard-excludes package-lock.json
// but auto-includes npm-shrinkwrap.json. Mirrors the original vendor
// publish.sh which runs `npm shrinkwrap` before publish.
// A package that commits its own npm-shrinkwrap.json (suite, vendor) keeps it:
// staging never overwrites it and cleanup only removes a file staging created.
// Either one ships without registry URLs (NpmShrinkwrap): the staged copy is
// written without them, and publishNpmExec rewrites a committed one for the
// publish only and puts it back.
var shrinkwrapStaged = false
var committedShrinkwrap: ByteArray? = null

val stageShrinkwrapForPublish by tasks.registering {
    group = "publish"
    description = "Write package-lock.json as npm-shrinkwrap.json, without registry URLs, for the publish tarball"
    doLast {
        val lock = project.file("package-lock.json")
        val shrink = project.file("npm-shrinkwrap.json")
        if (shrink.exists()) {
            logger.lifecycle("Using committed npm-shrinkwrap.json")
        } else if (lock.exists()) {
            val served = NpmRegistry.serves(project.projectDir, nvmNodeBinDir) { logger.warn(it) }
            val removed = NpmShrinkwrap.stage(lock, shrink, served) { logger.warn(it) }
            shrinkwrapStaged = true
            logger.lifecycle("Staged npm-shrinkwrap.json from package-lock.json ($removed registry URLs removed)")
        } else {
            logger.warn("No package-lock.json found — tarball will not contain a lockfile")
        }
    }
}

val cleanupShrinkwrapAfterPublish by tasks.registering {
    group = "publish"
    description = "Remove the staged npm-shrinkwrap.json, or restore the committed one, after publish (idempotent)"
    doLast {
        val shrink = project.file("npm-shrinkwrap.json")
        committedShrinkwrap?.let {
            shrink.writeBytes(it)
            committedShrinkwrap = null
            logger.lifecycle("Restored committed npm-shrinkwrap.json")
        }
        if (shrinkwrapStaged && shrink.exists() && shrink.delete()) {
            shrinkwrapStaged = false
            logger.lifecycle("Removed ephemeral npm-shrinkwrap.json")
        }
    }
}

fun readPackageNameVersion(): Pair<String, String> =
    PackageJsonReader.readNameVersion(project.file("package.json"))

fun isAlreadyPublished(name: String, version: String, workDir: java.io.File): Boolean {
    return try {
        val output = com.zerobias.buildtools.util.ExecUtils.execCapture(
            command = listOf("npm", "view", "${name}@${version}", "version"),
            workingDir = workDir,
            throwOnError = false
        ).trim()
        output == version
    } catch (e: Exception) {
        false
    }
}

val publishNpmExec by tasks.registering(NpmTask::class) {
    group = "publish"
    description = if (isOrgPublish) "Publish content npm package privately to the org (no dist-tag)"
        else "Publish content npm package with --tag next (staging)"
    dependsOn(
        tasks.named("gate"),
        npmInstallContent,
        patchPackageJson,
        stageShrinkwrapForPublish,
        preflightChecks
    )
    finalizedBy(restorePackageJson, cleanupShrinkwrapAfterPublish)

    npmCommand.set(listOf("publish"))
    args.set(OrgPublish.npmPublishArgs(isOrgPublish))
    workingDir.set(project.projectDir)

    doFirst {
        val (name, _) = readPackageNameVersion()
        val ver = project.version.toString()
        if (isDryRun) {
            val how = if (isOrgPublish) "privately to the org (no dist-tag)" else "with --tag next"
            logger.lifecycle("[DRY RUN] Would publish ${name}@${ver} $how")
            throw org.gradle.api.tasks.StopExecutionException()
        }
        if (isAlreadyPublished(name, ver, project.projectDir)) {
            logger.lifecycle("[publishNpmExec] ${name}@${ver} already published — skipping (will still promote)")
            stagedPackages.add(name to project.projectDir)
            throw org.gradle.api.tasks.StopExecutionException()
        }
        // CHANGELOG.md goes into the tarball: listed in `files` for the publish only, and taken out again in doLast.
        packageJsonBeforeChangelog = com.zerobias.buildtools.util.ChangelogWriter.shipWith(project.file("package.json"))
        // A committed shrinkwrap that npm packs ships without registry URLs: rewritten for the publish only, and put back in doLast.
        if (!shrinkwrapStaged && NpmShrinkwrap.isPacked(project.file("package.json"))) {
            val served = NpmRegistry.serves(project.projectDir, nvmNodeBinDir) { logger.warn(it) }
            committedShrinkwrap = NpmShrinkwrap.stripInPlace(project.file("npm-shrinkwrap.json"), served) { logger.warn(it) }
            if (committedShrinkwrap != null) logger.lifecycle("Publishing the committed npm-shrinkwrap.json without its registry URLs")
        }
    }
    doLast {
        runCatching { packageJsonBeforeChangelog?.let { project.file("package.json").writeText(it) } }
        runCatching { committedShrinkwrap?.let { project.file("npm-shrinkwrap.json").writeBytes(it) } }
            .onSuccess { committedShrinkwrap = null }
        val (name, _) = readPackageNameVersion()
        stagedPackages.add(name to project.projectDir)
    }
}

tasks.named("publishNpm") {
    dependsOn(publishNpmExec)
}

// Org-private publishing is a MODE of the pipeline above, not a separate task
// — see the `orgPublish` block in zb.base.gradle.kts. Content packages need no
// flavor-specific wiring for it beyond the promote guard below, because they
// have no image to push.

// ── Promotion: move from 'next' tag to correct dist-tags ──

fun promotePackage(name: String, ver: String, workDir: java.io.File, tags: List<String>) {
    for (tag in tags) {
        logger.lifecycle("  Tagging ${name}@${ver} → $tag")
        com.zerobias.buildtools.util.ExecUtils.exec(
            command = listOf("npm", "dist-tag", "add", "${name}@${ver}", tag),
            workingDir = workDir,
            throwOnError = true
        )
    }
    try {
        com.zerobias.buildtools.util.ExecUtils.exec(
            command = listOf("npm", "dist-tag", "rm", name, "next"),
            workingDir = workDir,
            throwOnError = false
        )
    } catch (_: Exception) {}
}

val promoteNpm by tasks.registering {
    group = "publish"
    description = "Promote npm package from 'next' to all applicable dist-tags"
    // Without this, Gradle's scheduler can run promoteNpm before
    // publishNpmExec. promoteNpm then dist-tags a version that was
    // never published (404), the build fail-fasts, and publishNpmExec
    // never runs. Schema worked by scheduling luck; vendor exposed the
    // bug because its task graph happened to surface promote first.
    mustRunAfter(publishNpmExec)
    // promoteAll's own onlyIf does NOT skip its dependencies — gradle runs a
    // dependsOn task even when the depender is skipped. The guard has to live
    // here, or an org publish would dist-tag its private rc version as
    // dev/qa/uat/latest for every consumer of this package.
    onlyIf { !isOrgPublish }
    doLast {
        val (name, _) = readPackageNameVersion()
        val ver = project.version.toString()
        if (isDryRun) {
            logger.lifecycle("[DRY RUN] Would promote ${name}@${ver} to tags: ${npmDistTags.joinToString(", ")}")
            return@doLast
        }
        logger.lifecycle("Promoting ${name}@${ver}")
        promotePackage(name, ver, project.projectDir, npmDistTags)
    }
}

tasks.named("promoteAll") {
    dependsOn(promoteNpm)
}
