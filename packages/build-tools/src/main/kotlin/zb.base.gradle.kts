import com.zerobias.buildtools.module.ZbExtension
import com.zerobias.buildtools.core.PropertyResolver
import com.zerobias.buildtools.core.VaultSecretsService
import com.zerobias.buildtools.monorepo.RegistryInjectionService
import com.zerobias.buildtools.util.SourceHasher
import com.zerobias.buildtools.standard.StandardGateStampValidator
import com.zerobias.buildtools.lifecycle.EventEmitter
import com.zerobias.buildtools.tasks.DATALOADER_TASK_NAME
import com.zerobias.buildtools.tasks.DataloaderOrgJobTask
import com.zerobias.buildtools.tasks.ResolveOrgVersionTask
import com.zerobias.buildtools.tasks.VerifyOrgPublishTask
import com.zerobias.buildtools.tasks.checkedDataloaderEnv
import com.zerobias.buildtools.util.PathConstants.ZBB_GRADLE_DIR
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.kotlin.dsl.support.serviceOf
import com.zerobias.buildtools.util.ZbbDispatch

// ────────────────────────────────────────────────────────────
// Extension: project-level configuration
// ────────────────────────────────────────────────────────────
// A machine that builds through zbb only (a workspace) takes no Gradle run zbb didn't start (ZbbDispatch).
ZbbDispatch.check(project)
ZbbDispatch.skipDockerWhenAsked(project)

val zb = extensions.create<ZbExtension>("zb").apply {
    // Auto-detect vendor from parent directory name
    vendor.convention(project.projectDir.parentFile.name)
    product.convention(project.projectDir.name)
    hasConnectionProfile.convention(
        project.file("connectionProfile.yml").exists()
    )
    hasOpenApiSdk.convention(false)
    // Docker image name derived from package.json NPM name — same name the Hub Node uses.
    // @auditlogic/module-github-github → auditlogic-module-github-github
    // One name for local, ECR, GHCR, and pkg-proxy.
    dockerImageName.convention(provider {
        val pkgJson = project.file("package.json")
        if (pkgJson.exists()) {
            val match = Regex(""""name"\s*:\s*"@([^/]+)/([^"]+)"""").find(pkgJson.readText())
            if (match != null) {
                val (scope, name) = match.destructured
                "$scope-$name"
            } else {
                // No scoped name — fall back to vendor-product (non-module projects)
                "${vendor.get()}-${product.get()}"
            }
        } else {
            "${vendor.get()}-${product.get()}"
        }
    })
    // Drives spec shape (whether dist/{module}.yml retains components.schemas.ConnectionProfile).
    // Same disk fact as hasConnectionProfile — keep them in sync. Spec shape is a property of the
    // module, not its implementation language, so language plugins must not override this.
    includeConnectionProfileInDist.convention(
        project.file("connectionProfile.yml").exists()
    )
    generatorArgs.convention(emptyList())
}

// ────────────────────────────────────────────────────────────
// Event emitter — feeds the zbb TTY display via .zbb-gradle/events.jsonl
//
// Shared across monorepo mode (zb.monorepo-base registers this exact same
// service) and standard mode (every zb.base subproject registers it too).
// `registerIfAbsent` deduplicates — the first caller wins, subsequent
// callers get the same instance. The BuildEventsListener subscription is
// gated by an extra property on rootProject so we don't double-subscribe
// if BOTH zb.monorepo-base AND zb.base register listeners in the same
// build. The first to run wins.
// ────────────────────────────────────────────────────────────
val zbbBaseEventFile = System.getenv("ZBB_MONOREPO_EVENT_FILE")
    ?: rootProject.file("$ZBB_GRADLE_DIR/events.jsonl").absolutePath
val zbbBaseLogsDir = rootProject.file("$ZBB_GRADLE_DIR/logs")

val zbbBaseEventEmitter = gradle.sharedServices.registerIfAbsent(
    "monorepoEventEmitter",
    EventEmitter::class.java,
) {
    parameters.eventFilePath.set(zbbBaseEventFile)
}

run {
    val listenerRegisteredKey = "zbbMonorepoEventListenerRegistered"
    val rootExtra = rootProject.extensions.extraProperties
    if (!rootExtra.has(listenerRegisteredKey)) {
        val registry = project.serviceOf<BuildEventsListenerRegistry>()
        registry.onTaskCompletion(zbbBaseEventEmitter)
        rootExtra.set(listenerRegisteredKey, true)
    }
}

// ────────────────────────────────────────────────────────────
// VaultSecretsService registration
// ────────────────────────────────────────────────────────────
val vaultService = gradle.sharedServices.registerIfAbsent("vaultSecrets", VaultSecretsService::class) {
    parameters {
        vaultAddress.set(providers.gradleProperty("vaultAddr").orElse(
            providers.environmentVariable("VAULT_ADDR").orElse("")
        ))
    }
}

// ────────────────────────────────────────────────────────────
// RegistryInjectionService — Verdaccio-aware npm install handling
//
// Detects whether the active zbb slot has a healthy local Verdaccio registry
// stack with locally-published packages. When so, install lifecycles (both
// monorepo and standard) opt in via `usesService` + a doFirst that
// short-circuits when state is already fresh.
//
// Registered here at the base level so it's available to every applied
// plugin (zb.base, zb.typescript, zb.monorepo-build, zb.monorepo-gate, …).
// `registerIfAbsent` keeps registration idempotent — duplicate calls from
// downstream plugins are a no-op.
// ────────────────────────────────────────────────────────────
val registryInjection = gradle.sharedServices.registerIfAbsent(
    "registryInjection",
    RegistryInjectionService::class.java
) {
    parameters.repoRoot.set(rootProject.layout.projectDirectory)
}

// ────────────────────────────────────────────────────────────
// verifyNoLocalRegistry — gate-side guard for accidental localhost lockfile
//
// Local dev legitimately resolves zbb-tracked scopes through Verdaccio,
// which leaves `resolved` URLs like `http://localhost:15016/...` in
// `package-lock.json`. Those are unsafe to commit (CI can't reach the
// developer's Verdaccio) and the gate must block any path that would
// publish or tag with a localhost-tainted lockfile.
//
// Behavior:
//   - No localhost URL found → silent pass.
//   - Found, no -Pcleanlocalregistry → throw with a two-block message:
//     why it's blocked + how to fix (rerun with -Pcleanlocalregistry, or
//     manually rm the lockfile and reinstall).
//   - Found, -Pcleanlocalregistry set → rm -rf each offending node_modules
//     entry, set forcePublic=true on the registry service so subsequent
//     install tasks skip injection, and pass through. The next install
//     will rewrite the lockfile against the public registry.
// ────────────────────────────────────────────────────────────
val verifyNoLocalRegistry by tasks.registering {
    group = "lifecycle"
    description = "Fail fast if package-lock.json carries localhost registry URLs (zbb local dev state)"
    usesService(registryInjection)

    doLast {
        val repoRoot = rootProject.rootDir
        val offenders = com.zerobias.buildtools.monorepo.LocalRegistryScanner.scan(repoRoot)
        if (offenders.isEmpty()) return@doLast

        val cleanFlag = project.hasProperty("cleanlocalregistry")
        if (!cleanFlag) {
            throw GradleException(
                com.zerobias.buildtools.monorepo.LocalRegistryScanner.buildFailureMessage(offenders)
            )
        }

        val cleaned = com.zerobias.buildtools.monorepo.LocalRegistryScanner
            .cleanOffendingNodeModules(repoRoot, offenders)
        val removedEntries = com.zerobias.buildtools.monorepo.LocalRegistryScanner
            .cleanOffendingLockfileEntries(repoRoot, offenders)
        registryInjection.get().forcePublic = true
        if (cleaned.isNotEmpty()) {
            logger.lifecycle("verifyNoLocalRegistry: --clean — wiped ${cleaned.size} node_modules entries:")
            for (entry in cleaned.take(10)) logger.lifecycle("  - $entry")
            if (cleaned.size > 10) logger.lifecycle("  ...and ${cleaned.size - 10} more")
        }
        if (removedEntries > 0) {
            logger.lifecycle("verifyNoLocalRegistry: --clean — removed $removedEntries lockfile entries")
        }
        if (cleaned.isEmpty() && removedEntries == 0) {
            logger.lifecycle("verifyNoLocalRegistry: --clean — nothing to wipe; forcing public registry on next install.")
        }
        logger.lifecycle("verifyNoLocalRegistry: forcing public registry for the rest of this build (forcePublic=true).")
    }
}

// ────────────────────────────────────────────────────────────
// PropertyResolver instance (lazy — only resolves when tasks execute)
// ────────────────────────────────────────────────────────────
val propertyResolver = PropertyResolver(vaultService)

// ────────────────────────────────────────────────────────────
// Versioning — package.json is the version source of truth.
// VersionBumper patch-bumps it when it's already published; ChangelogWriter
// writes the release notes from conventional commits.
// Branch determines pre-release suffix and npm dist-tag.
// ────────────────────────────────────────────────────────────
val branch: String = providers.exec {
    commandLine("git", "rev-parse", "--abbrev-ref", "HEAD")
}.standardOutput.asText.get().trim()

// Pre-release counter always starts at 0; resolvePreReleaseVersion increments
// only if that version is already published on the registry.
val preReleaseCounter: String = "0"

// Read base version from package.json (source of truth)
// Returns the clean semver without pre-release suffix
fun readBaseVersion(): String {
    val pkgJson = project.file("package.json")
    if (!pkgJson.exists()) {
        throw GradleException("package.json not found in ${project.projectDir} — cannot determine version")
    }
    val match = Regex(""""version"\s*:\s*"([^"]+)"""").find(pkgJson.readText())
    val raw = match?.groupValues?.get(1)
        ?: throw GradleException("Cannot find 'version' in package.json at ${pkgJson.absolutePath}")
    return raw.replace(Regex("-.*"), "")
}

// Read full version from package.json including any pre-release suffix
fun readFullVersion(): String {
    val pkgJson = project.file("package.json")
    if (!pkgJson.exists()) {
        throw GradleException("package.json not found in ${project.projectDir} — cannot determine version")
    }
    val match = Regex(""""version"\s*:\s*"([^"]+)"""").find(pkgJson.readText())
    return match?.groupValues?.get(1)
        ?: throw GradleException("Cannot find 'version' in package.json at ${pkgJson.absolutePath}")
}

val baseVersion = readBaseVersion()

// For non-main branches, resolve a pre-release version that doesn't collide
// with already-published versions on the registry.
fun resolvePreReleaseVersion(base: String, suffix: String, startCounter: Int): String {
    val pkgJson = project.file("package.json")
    if (!pkgJson.exists()) return "${base}-${suffix}.${startCounter}"
    val name = Regex(""""name"\s*:\s*"([^"]+)"""").find(pkgJson.readText())?.groupValues?.get(1)
        ?: return "${base}-${suffix}.${startCounter}"

    fun isPublished(v: String): Boolean = try {
        val output = providers.exec {
            commandLine("npm", "view", "${name}@${v}", "version")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
        output == v
    } catch (e: Exception) { false }

    // Delegate the actual version arithmetic to the pure, unit-tested resolver.
    // It advances the base past any already-published release before appending
    // the branch suffix (so a post-release dev push cuts 2.0.3-dev.0, not
    // 2.0.2-dev.0, which would sort BELOW 2.0.2 and move the dist-tag backwards),
    // and otherwise just walks the suffix counter past collisions.
    return com.zerobias.buildtools.util.VersionBumper
        .resolvePreRelease(base, suffix, startCounter) { isPublished(it) }
}

val gitCounter = preReleaseCounter.toIntOrNull() ?: 0
val fullVersion = readFullVersion()

// If package.json already has the correct branch suffix, use it directly.
// Only re-resolve if the suffix doesn't match the current branch.
// Standard lifecycle: dev → qa → uat → latest. The pre-release suffix matches
// the branch/dist-tag (the legacy "qa -> rc" mapping is gone).
val branchSuffix: String? = when (branch) {
    "main" -> null
    "qa"   -> "qa"
    "dev"  -> "dev"
    "uat"  -> "uat"
    else   -> "uat"
}

// At config time, compute version without querying registry.
// resolvePreReleaseVersion (registry check + increment) only runs during publish.
version = if (branch == "main") {
    baseVersion
} else if (branchSuffix != null && fullVersion.contains("-${branchSuffix}.")) {
    // package.json already has the right suffix (e.g. 6.11.0-uat.0) — use as-is
    fullVersion
} else {
    // Default: base version + branch suffix + git counter (no registry check)
    "${baseVersion}-${branchSuffix!!}.${gitCounter}"
}

val npmDistTag: String = when (branch) {
    "main" -> "latest"
    "qa"   -> "qa"
    "dev"  -> "dev"
    "uat"  -> "uat"
    else   -> "uat"
}

// Promotion order: dev → qa → uat → latest (main)
// Publishing on a branch tags all lower dist-tags too.
val npmDistTags: List<String> = when (branch) {
    "main" -> listOf("dev", "qa", "uat", "latest")
    "uat"  -> listOf("dev", "qa", "uat")
    "qa"   -> listOf("dev", "qa")
    "dev"  -> listOf("dev")
    else   -> listOf("dev", "qa", "uat")  // feature branches act as uat level
}

// Detect interface-only modules (no Docker build needed)
// Set "interface": true in package.json to skip all Docker tasks.
val isInterface: Boolean = run {
    val pkgJson = project.file("package.json")
    if (pkgJson.exists()) {
        Regex(""""interface"\s*:\s*true""").containsMatchIn(pkgJson.readText())
    } else false
}
if (isInterface) {
    logger.lifecycle("Interface module detected — Docker tasks will be skipped")
}

// Store as extra properties for child plugins to access
extra["npmDistTag"] = npmDistTag
extra["npmDistTags"] = npmDistTags
extra["isInterface"] = isInterface

// ────────────────────────────────────────────────────────────
// bumpVersion — package.json version bump (VersionBumper: the first
// unpublished patch). Only runs on main branch publish. Dev branches use
// current version + suffix.
// ────────────────────────────────────────────────────────────
val moduleRelativePath = project.projectDir.relativeTo(project.rootDir).path
val tagPrefix = "${zb.vendor.get()}-${zb.product.get()}-v"

// Release notes: zb.changelog=false turns them off, zb.changelog.dependencies=true lists dependency updates.
val changelogOptions = com.zerobias.buildtools.util.ChangelogWriter.Options.from { findProperty(it) }

val bumpVersion by tasks.registering {
    group = "publish"
    description = "Bump package.json version on main branch (in-memory only)"
    // Run as late as possible in the publish chain: only after the full build
    // phase has produced artifacts. If an earlier build/install/generate task
    // fails we must not have bumped the version. Using `buildArtifacts` as the
    // barrier (vs. `gate`) because gate can be skipped when its stamp is valid,
    // which breaks the mustRunAfter ordering for anything gate transitively
    // depends on — whereas buildArtifacts aggregates all the real build work.
    mustRunAfter(buildArtifacts)
    // Skip when no module files changed since the last release tag — avoids
    // computing a phantom next-version (e.g. 2.0.0 → 2.0.1) that will never
    // be published but would confuse downstream promote/tag tasks.
    //
    // -PversionAlreadyCommitted=true: a pre-matrix versionStandardPackages
    // run is the authoritative version-bumper. The matrix must publish exactly
    // what the version job decided — running bumpVersion again here would
    // double-bump (e.g. version-job picks 2.1.2; matrix sees 2.1.2 already on
    // npm from a flaky earlier run and bumps to 2.1.3). The result is that
    // npm gets 2.1.3 while tagVersion (which reads from package.json on disk)
    // tags 2.1.2 — a confusing version-vs-tag mismatch.
    //
    // -PorgPublish=true: resolveOrgVersion is the authoritative version source
    // for an org publish. A conventional-commits bump here would overwrite the
    // org rc version and publish the artifact into the shared catalog line.
    onlyIf { branch == "main" && changedSinceTag && !versionAlreadyCommitted && !isOrgPublish }
    doLast {
        // CRITICAL: do NOT write to package.json here. Keep the computed version
        // in memory only via `project.version`. Writing here used to leave the
        // working tree dirty on any downstream failure (preflight, publish,
        // flatten, anything between bump and commit). commitVersion is the
        // single authoritative writer + committer for main-branch publishes,
        // and patchPackageJson handles the transient write-for-npm-publish
        // dance (with restorePackageJson as its finalizer).
        val decision = com.zerobias.buildtools.util.VersionBumper.decide(project.projectDir)
            ?: throw GradleException("Cannot read name/version from package.json in ${project.projectDir}")
        project.version = decision.newVersion
        if (decision.bumped) {
            logger.lifecycle("Version bumped: ${decision.currentVersion} → ${decision.newVersion} (previous version already published)")
        } else {
            logger.lifecycle("Version ${decision.currentVersion} not yet published — using as-is")
        }
    }
}

// Tag after successful publish (not during bump)
val tagVersion by tasks.registering {
    group = "publish"
    description = "Create git tag for published version"
    // changedSinceTag: if no module files changed since the previous release
    // tag, the current package.json version matches that tag — re-creating
    // it with `git tag -a` would fail "tag already exists".
    // isOrgPublish: an org publish is not a release of this repository — it
    // must leave no tag, commit, or push behind.
    onlyIf { branch == "main" && !isDryRun && promoteAllSucceeded && changedSinceTag && !isOrgPublish }
    doLast {
        val ver = readBaseVersion()
        val tag = "${tagPrefix}${ver}"
        com.zerobias.buildtools.util.ExecUtils.exec(
            command = listOf("git", "tag", "-a", tag, "-m", "Release ${zb.vendor.get()}-${zb.product.get()} v${ver}"),
            workingDir = project.rootDir,
            throwOnError = true
        )
        logger.lifecycle("Created tag: $tag")
    }
}

// ────────────────────────────────────────────────────────────
// Dry-run flag — publish tasks check this to skip actual push
// Usage: ./gradlew publish -PdryRun=true
// ────────────────────────────────────────────────────────────
val isDryRun: Boolean = project.findProperty("dryRun") == "true"
extra["isDryRun"] = isDryRun

// ────────────────────────────────────────────────────────────
// orgPublish — publish this artifact PRIVATELY to the org declared in
// package.json's `zerobias.orgId`, instead of to the shared catalog.
//
// Deliberately a MODE of the normal publish pipeline rather than a parallel
// task graph: an org publish must do everything a catalog publish does —
// gate, preflight, image build + ECR/GHCR push, npm publish, SDK publishes —
// so the two can't drift. What differs is only:
//   - the version (resolveOrgVersion, not bumpVersion/resolvePublishVersion)
//   - no repo-release side effects (commit / tag / push / promote / announce);
//     an org publish is not a release of this repository
//   - the catalog load is driven directly via dataloader-service /jobs
//     (dataloaderOrgJob) instead of the release-event pipeline
//
// A project property (not a task name) because the flag has to be visible at
// CONFIGURATION time — the guards below and the npm publish args are decided
// before any task runs.
// Usage: ./gradlew publish -PorgPublish=true   (or simply `zbb publishOrg`)
// ────────────────────────────────────────────────────────────
val isOrgPublish: Boolean = project.findProperty("orgPublish") == "true"
extra["isOrgPublish"] = isOrgPublish

// ────────────────────────────────────────────────────────────
// versionAlreadyCommitted — set by CI workflows that ran the
// versionStandardPackages task on a single runner before fanning out the
// publish matrix. When true, per-package commit/push are no-ops; tagging +
// tag-push still happen per-matrix because tags are unique refs and don't race.
// Usage: ./gradlew publish -PversionAlreadyCommitted=true
// ────────────────────────────────────────────────────────────
val versionAlreadyCommitted: Boolean = project.findProperty("versionAlreadyCommitted") == "true"

// ────────────────────────────────────────────────────────────
// Changed-since detection — publish tasks skip unchanged modules
// On main: compares against last version tag (what changed since last release)
// On branches: always publish (dev versions are cheap, skip detection adds friction)
// ────────────────────────────────────────────────────────────
val changedSinceTag: Boolean by lazy {
    // An org publish is not tag-relative: it publishes an org-scoped rc
    // version off whatever is in the working tree, and never creates or reads
    // a release tag. Leaving the tag comparison in charge would skip the
    // publish (and, worse, the image pushes) whenever the package happened to
    // be unchanged since the last catalog release.
    if (isOrgPublish) {
        true
    } else try {
        val projectRelativePath = project.projectDir.relativeTo(project.rootDir).path
        val modTagPrefix = "${zb.vendor.get()}-${zb.product.get()}-v"

        // Find main's latest tag for this module
        val lastTag = providers.exec {
            commandLine("git", "describe", "--tags", "--match", "${modTagPrefix}*", "--abbrev=0", "origin/main")
        }.standardOutput.asText.get().trim()

        val tagVersion = lastTag.removePrefix(modTagPrefix)

        if (branch == "main") {
            // Main: check if module files changed since the last tag
            // This catches new commits that touched this package
            val changedFiles = providers.exec {
                commandLine("git", "diff", "--name-only", lastTag, "HEAD")
            }.standardOutput.asText.get().trim()

            val hasModuleChanges = changedFiles.lines().any {
                it.startsWith(projectRelativePath) &&
                !it.endsWith("gate-stamp.json")
            }

            if (hasModuleChanges) {
                true
            } else {
                logger.lifecycle("No module changes since $lastTag — skipping publish")
                false
            }
        } else {
            // Branches (dev/qa/uat): check if module files differ from origin/main
            // This catches both:
            //   - New work on the branch (should publish -uat.0)
            //   - Pure merge-back from main with no branch changes (should skip)
            val changedFiles = providers.exec {
                commandLine("git", "diff", "--name-only", "origin/main", "HEAD")
            }.standardOutput.asText.get().trim()

            val hasModuleChanges = changedFiles.lines().any {
                it.startsWith(projectRelativePath) &&
                !it.endsWith("gate-stamp.json") &&
                !it.endsWith("package-lock.json")
            }

            if (hasModuleChanges) {
                true
            } else {
                logger.lifecycle("No module changes vs origin/main — in sync with main, skipping")
                false
            }
        }
    } catch (e: Exception) {
        // No tag or origin/main not reachable — always publish
        true
    }
}

extra["changedSinceTag"] = changedSinceTag

// ────────────────────────────────────────────────────────────
// Preflight checks — validates publish readiness
// dryRun runs these checks + logs intent (not skip-with-log)
// Real publish also runs these as a safety gate
// ────────────────────────────────────────────────────────────
val preflightChecks by tasks.registering {
    group = "publish"
    description = "Validate publish readiness: registry auth, version, Docker, working tree"
    dependsOn(gate)
    // Preflight is a publish-readiness gate: NPM_TOKEN, multi-arch buildx, AWS
    // identity, ECR creds. None of that is relevant in dry-run — dry-run
    // rehearses the task graph without publishing anything, so failing on env
    // validation for a publish that will never happen is pure noise.
    onlyIf { !isDryRun }
    doLast {
        val ver = project.version.toString()
        val (pkgName, _) = if (project.file("package.json").exists()) {
            val text = project.file("package.json").readText()
            val nameMatch = Regex(""""name"\s*:\s*"([^"]+)"""").find(text)
            val name = nameMatch?.groupValues?.get(1) ?: "unknown"
            name to ver
        } else {
            "unknown" to ver
        }
        logger.lifecycle("Preflight: version = $ver, package = $pkgName")

        // 0. Gate stamp — already validated by whenReady block (CI fails fast there if invalid)
        logger.lifecycle("Preflight: gate stamp validated at build start")

        // 1. Registry auth — verify NPM_TOKEN is set
        val npmToken = System.getenv("NPM_TOKEN")
        if (npmToken.isNullOrBlank()) {
            throw GradleException("Preflight FAILED: NPM_TOKEN not set — npm publish requires auth")
        }
        logger.lifecycle("Preflight: NPM_TOKEN is set")

        // 2. Check version is not "unspecified"
        if (ver == "unspecified" || ver == Project.DEFAULT_VERSION) {
            throw GradleException("Preflight FAILED: version is '$ver' — reckon not configured or no git tags")
        }
        logger.lifecycle("Preflight: version '$ver' is valid")

        // 3. Clean working tree (no uncommitted changes)
        val gitStatus = providers.exec {
            commandLine("git", "status", "--porcelain")
        }.standardOutput.asText.get().trim()
        if (gitStatus.isNotEmpty()) {
            logger.warn("Preflight WARNING: working tree is dirty:\n$gitStatus")
        } else {
            logger.lifecycle("Preflight: working tree is clean")
        }

        // 4–8. Docker + registry checks (skip for interface modules)
        val needsDocker = !isInterface && project.file("connectionProfile.yml").exists()
        if (needsDocker) {
            // 4. Docker daemon
            try {
                val dockerCheck = providers.exec {
                    commandLine("docker", "info")
                    isIgnoreExitValue = true
                }
                if (dockerCheck.result.get().exitValue != 0) {
                    throw GradleException("Preflight FAILED: Docker daemon not running")
                }
                logger.lifecycle("Preflight: Docker daemon is running")
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: Docker not available — ${e.message}")
            }

            // 5. Docker buildx multi-platform — must be ready at this point
            try {
                val buildxCheck = providers.exec {
                    commandLine("docker", "buildx", "ls")
                    isIgnoreExitValue = true
                }
                val output = buildxCheck.standardOutput.asText.get()
                if (output.contains("linux/amd64") && output.contains("linux/arm64")) {
                    logger.lifecycle("Preflight: Docker buildx multi-platform available")
                } else {
                    throw GradleException("Preflight FAILED: no builder with linux/amd64 + linux/arm64 found\n  Fix: docker buildx create --name multiarch --driver docker-container --platform linux/amd64,linux/arm64 --use && docker buildx inspect --bootstrap")
                }
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: Docker buildx not available — ${e.message}")
            }

            // 5b. arm64 EXECUTION probe — `docker buildx ls` lists arm64 as
            // an advertised platform even when no QEMU/binfmt handler is
            // registered, so the prior check passes silently and the multi-
            // arch publishImageEcr step then fails with "exec format error"
            // at the first arm64 RUN. Probe by actually running a tiny arm64
            // binary; without QEMU this returns non-zero immediately.
            // CI runners get binfmt for free via docker/setup-buildx-action;
            // local hosts need a one-time install.
            try {
                val arm64Probe = providers.exec {
                    commandLine("docker", "run", "--rm", "--platform", "linux/arm64",
                        "alpine:3", "/bin/true")
                    isIgnoreExitValue = true
                }
                val probeExit = arm64Probe.result.get().exitValue
                if (probeExit != 0) {
                    val combined = (arm64Probe.standardOutput.asText.get() +
                        arm64Probe.standardError.asText.get()).trim()
                    throw GradleException(
                        "Preflight FAILED: arm64 execution not supported — " +
                        "multi-arch buildx will fail at the first arm64 RUN step.\n" +
                        "  Fix (one-time, host-wide): " +
                        "docker run --privileged --rm tonistiigi/binfmt --install all\n" +
                        "  Probe output: $combined"
                    )
                }
                logger.lifecycle("Preflight: arm64 execution verified")
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: arm64 execution probe errored — ${e.message}")
            }

            // 6. ECR — validate env vars and actual login
            val ecrRegistry = System.getenv("ECR_REGISTRY")
            val awsRegion = System.getenv("AWS_REGION")
            if (ecrRegistry.isNullOrBlank()) {
                throw GradleException("Preflight FAILED: ECR_REGISTRY not set in slot env")
            }
            if (awsRegion.isNullOrBlank()) {
                throw GradleException("Preflight FAILED: AWS_REGION not set in slot env")
            }
            // Verify AWS identity resolves (credentials are valid)
            try {
                val identityProc = ProcessBuilder("aws", "sts", "get-caller-identity", "--region", awsRegion)
                    .redirectErrorStream(true).start()
                val identityOutput = identityProc.inputStream.bufferedReader().readText().trim()
                val identityExit = identityProc.waitFor()
                if (identityExit != 0) {
                    throw GradleException("Preflight FAILED: aws sts get-caller-identity failed — no valid AWS credentials\n  $identityOutput")
                }
                logger.lifecycle("Preflight: AWS identity verified")
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: AWS credential check failed — ${e.message}")
            }

            // Verify ECR token + docker login
            try {
                val tokenProc = ProcessBuilder("aws", "ecr", "get-login-password", "--region", awsRegion)
                    .redirectErrorStream(true).start()
                val tokenOutput = tokenProc.inputStream.bufferedReader().readText().trim()
                val tokenExit = tokenProc.waitFor()
                if (tokenExit != 0 || tokenOutput.isEmpty()) {
                    throw GradleException("Preflight FAILED: aws ecr get-login-password failed (exit $tokenExit) — check AWS credentials\n  Output: $tokenOutput")
                }
                val loginProc = ProcessBuilder("docker", "login", "--username", "AWS", "--password-stdin", ecrRegistry)
                    .redirectErrorStream(true).start()
                loginProc.outputStream.bufferedWriter().use { it.write(tokenOutput) }
                val loginOutput = loginProc.inputStream.bufferedReader().readText().trim()
                val loginExit = loginProc.waitFor()
                if (loginExit != 0) {
                    throw GradleException("Preflight FAILED: docker login to ECR failed — $loginOutput")
                }
                logger.lifecycle("Preflight: ECR login successful ($ecrRegistry)")
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: ECR auth check failed — ${e.message}")
            }

            // Verify ECR push permissions (describe + put)
            val imageName = zb.dockerImageName.get()
            try {
                // ecr:DescribeRepositories verifies read access
                val descProc = ProcessBuilder("aws", "ecr", "describe-repositories",
                    "--repository-names", imageName, "--region", awsRegion)
                    .redirectErrorStream(true).start()
                val descOutput = descProc.inputStream.bufferedReader().readText().trim()
                val descExit = descProc.waitFor()
                if (descExit != 0) {
                    if (descOutput.contains("RepositoryNotFoundException")) {
                        logger.lifecycle("Preflight: ECR repo '$imageName' does not exist yet (will be created)")
                        // Verify we can create repos
                        val dryCreateProc = ProcessBuilder("aws", "ecr", "describe-registry", "--region", awsRegion)
                            .redirectErrorStream(true).start()
                        val dryCreateOutput = dryCreateProc.inputStream.bufferedReader().readText().trim()
                        val dryCreateExit = dryCreateProc.waitFor()
                        if (dryCreateExit != 0 && dryCreateOutput.contains("AccessDenied")) {
                            throw GradleException("Preflight FAILED: no ECR write access — cannot create repositories\n  $dryCreateOutput")
                        }
                    } else if (descOutput.contains("AccessDenied")) {
                        throw GradleException("Preflight FAILED: AccessDenied on ECR — role lacks ecr:DescribeRepositories permission\n  $descOutput")
                    } else {
                        throw GradleException("Preflight FAILED: ECR describe-repositories failed\n  $descOutput")
                    }
                } else {
                    logger.lifecycle("Preflight: ECR repo '$imageName' exists and is accessible")
                }

                // ecr:GetAuthorizationToken already verified above (get-login-password uses it)
                // ecr:BatchCheckLayerAvailability + ecr:PutImage — dry-run not possible, but if
                // we got this far (describe + login), the role almost certainly has push perms.
                // The one gap: a role with read-only ECR. Verify with ecr:InitiateLayerUpload.
                val initProc = ProcessBuilder("aws", "ecr", "batch-check-layer-availability",
                    "--repository-name", imageName,
                    "--layer-digests", "sha256:0000000000000000000000000000000000000000000000000000000000000000",
                    "--region", awsRegion)
                    .redirectErrorStream(true).start()
                val initOutput = initProc.inputStream.bufferedReader().readText().trim()
                val initExit = initProc.waitFor()
                if (initExit != 0 && initOutput.contains("AccessDenied")) {
                    throw GradleException("Preflight FAILED: AccessDenied on ECR — role lacks push permissions (ecr:BatchCheckLayerAvailability)\n  $initOutput")
                }
                logger.lifecycle("Preflight: ECR push permissions verified")
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: ECR permission check failed — ${e.message}")
            }

            // 7. GHCR — validate env vars, login, and push permissions
            val ghcrRegistry = System.getenv("GHCR_REGISTRY")
            if (ghcrRegistry.isNullOrBlank()) {
                throw GradleException("Preflight FAILED: GHCR_REGISTRY not set in slot env")
            }
            if (npmToken.isNullOrBlank()) {
                throw GradleException("Preflight FAILED: NPM_TOKEN not set — needed for GHCR push")
            }
            try {
                val loginProc = ProcessBuilder("docker", "login", "ghcr.io", "--username", "auditlogic", "--password-stdin")
                    .redirectErrorStream(true).start()
                loginProc.outputStream.bufferedWriter().use { it.write(npmToken) }
                val loginOutput = loginProc.inputStream.bufferedReader().readText().trim()
                val loginExit = loginProc.waitFor()
                if (loginExit != 0) {
                    throw GradleException("Preflight FAILED: docker login to GHCR failed — $loginOutput")
                }
                logger.lifecycle("Preflight: GHCR login successful (ghcr.io)")
            } catch (e: GradleException) {
                throw e
            } catch (e: Exception) {
                throw GradleException("Preflight FAILED: GHCR auth check failed — ${e.message}")
            }
            // docker login succeeded — GHCR push credentials are valid
        } else if (isInterface) {
            logger.lifecycle("Preflight: interface module — skipping Docker/ECR/GHCR checks")
        }

        // 8. Verify npm registry auth (whoami against the registry in .npmrc)
        try {
            // Resolve the registry the way npm does: the package's own scope wins, and
            // config is inherited from parent directories up to the repo root.
            //
            // Reading only the package's own .npmrc is not enough. In the content repos
            // that file is frequently a one-line relative path pointing at the root
            // .npmrc rather than npm config, so it carries no `registry=` of its own.
            // The old lookup then yielded null and fell through to `npm whoami` with no
            // --registry, i.e. the public registry, where a GitHub Packages NPM_TOKEN is
            // not valid. That reported "npm whoami failed against default registry —
            // NPM_TOKEN may be invalid or expired" against a token that was fine, which
            // is a long way from the actual problem.
            val scope = Regex("""^@([^/]+)/""").find(pkgName)?.groupValues?.get(1)
            val searched = mutableListOf<String>()
            val registry = run {
                var dir: java.io.File? = project.projectDir
                while (dir != null) {
                    val candidate = java.io.File(dir, ".npmrc")
                    if (candidate.isFile) {
                        searched += candidate.path
                        val lines = candidate.readLines()
                            .map { it.trim() }
                            .filterNot { it.startsWith("//") || it.startsWith("#") || it.startsWith(";") }
                        // A scoped entry for this package's own scope beats a bare default.
                        val hit = scope?.let { s -> lines.firstOrNull { it.startsWith("@$s:registry=") } }
                            ?: lines.firstOrNull { it.startsWith("registry=") }
                        if (hit != null) return@run hit.substringAfter("registry=").trim()
                    }
                    if (dir == project.rootDir) break
                    dir = dir.parentFile
                }
                null
            }
            if (registry == null) {
                // Publishing a scoped package to the public registry is legitimate, so
                // this stays a warning rather than a failure -- this plugin is shared and
                // hard-failing here would break those repos. It is worth saying out loud,
                // though: silently defaulting is what made the original fault read as a
                // bad token.
                logger.warn(
                    "Preflight WARNING: no registry resolved for " +
                        (scope?.let { "scope @$it" } ?: "package $pkgName") +
                        " — searched ${if (searched.isEmpty()) "no .npmrc files" else searched.joinToString(", ")}; " +
                        "falling back to the npm default registry"
                )
            }
            val registryLabel = registry ?: "default registry"

            val whoamiCmd = if (registry != null) {
                listOf("npm", "whoami", "--registry", registry)
            } else {
                listOf("npm", "whoami")
            }
            val whoami = providers.exec {
                commandLine(whoamiCmd)
                isIgnoreExitValue = true
            }
            val username = whoami.standardOutput.asText.get().trim()
            val exitCode = whoami.result.get().exitValue
            if (exitCode != 0 || username.isEmpty()) {
                throw GradleException("Preflight FAILED: npm whoami failed against $registryLabel — NPM_TOKEN may be invalid or expired for that registry")
            }
            logger.lifecycle("Preflight: npm authenticated as '$username' ($registryLabel)")
        } catch (e: GradleException) {
            throw e
        } catch (e: Exception) {
            throw GradleException("Preflight FAILED: npm auth check failed — ${e.message}")
        }

        // 9. Check if version already published (npm view — non-fatal check)
        if (pkgName != "unknown") {
            try {
                val npmView = providers.exec {
                    commandLine("npm", "view", "${pkgName}@${ver}", "version")
                    isIgnoreExitValue = true
                }
                val existing = npmView.standardOutput.asText.get().trim()
                if (existing == ver) {
                    logger.warn("Preflight WARNING: ${pkgName}@${ver} already published — publish will skip or fail with duplicate")
                } else {
                    logger.lifecycle("Preflight: ${pkgName}@${ver} not yet published")
                }
            } catch (e: Exception) {
                logger.lifecycle("Preflight: could not check registry (offline?) — proceeding")
            }
        }

        // 10. Verify .npmrc exists and points to a registry
        val npmrc = project.file(".npmrc")
        if (!npmrc.exists()) {
            throw GradleException("Preflight FAILED: .npmrc not found in ${project.projectDir} — npm publish requires registry config")
        } else {
            val npmrcContent = npmrc.readText()
            if (!npmrcContent.contains("registry=")) {
                logger.warn("Preflight WARNING: .npmrc exists but contains no registry= line")
            } else {
                logger.lifecycle("Preflight: .npmrc found with registry config")
            }
        }

        logger.lifecycle("Preflight checks complete.")
    }
}

extra["preflightChecks"] = preflightChecks

// ────────────────────────────────────────────────────────────
// Utility tasks
// ────────────────────────────────────────────────────────────
val printVersion by tasks.registering {
    group = "lifecycle"
    description = "Print resolved version"
    doLast { println(project.version) }
}

// ────────────────────────────────────────────────────────────
// CLEAN — remove build outputs
// ────────────────────────────────────────────────────────────

val clean by tasks.registering(Delete::class) {
    group = "lifecycle"
    description = "Remove build outputs (dist/, generated/, build/)"
    delete("dist", "generated", "build")
}

// ────────────────────────────────────────────────────────────
// Lifecycle phases — ordered via dependsOn
// Flavor plugins fill in the implementations.
// ────────────────────────────────────────────────────────────

// Phase 1: VALIDATE — filled by flavor plugins
val validate by tasks.registering {
    group = "lifecycle"
    description = "Run all validation checks"
}

// LINT — code quality checks, filled by flavor plugins
val lint by tasks.registering {
    group = "lifecycle"
    description = "Run code quality checks (eslint, etc.)"
}

// Phase 2: GENERATE — filled by flavor plugins
val generate by tasks.registering {
    group = "lifecycle"
    description = "Generate code from OpenAPI specification"
    dependsOn(validate)
}

// Phase 3: COMPILE — filled by flavor plugins
val compile by tasks.registering {
    group = "lifecycle"
    description = "Compile source code"
    dependsOn(generate)
}

// Phase 4: TEST
val testUnit by tasks.registering {
    group = "lifecycle"
    description = "Run unit tests (in-process, fast)"
    dependsOn(compile)
}

val testIntegration by tasks.registering {
    group = "lifecycle"
    description = "Run integration tests (in-process, may need external deps)"
    dependsOn(compile)
}

val testDirect by tasks.registering {
    group = "lifecycle"
    description = "Run e2e tests in Direct mode (in-process, live API)"
    dependsOn(compile)
}

val testDocker by tasks.registering {
    group = "lifecycle"
    description = "Run e2e tests in Docker mode (container, wire protocol)"
    dependsOn(compile)
}

val test by tasks.registering {
    group = "lifecycle"
    description = "Run all in-process tests (unit + integration)"
    dependsOn(testUnit, testIntegration)
}

// Phase 5: BUILD ARTIFACTS
val buildHubSdk by tasks.registering {
    group = "lifecycle"
    description = "Generate hub-server caller SDK"
    dependsOn(compile)
}

val buildOpenApiSdk by tasks.registering {
    group = "lifecycle"
    description = "Generate standalone OpenAPI SDK"
    dependsOn(compile)
    onlyIf { zb.hasOpenApiSdk.get() }
}

val buildImage by tasks.registering {
    group = "lifecycle"
    description = "Build Docker image"
    dependsOn(compile)
    onlyIf { !isInterface }
}

// ── Docker runtime — start/stop module container for local dev ──
val startModule by tasks.registering {
    group = "docker"
    description = "Start module Docker container (use -Pport=N to set port)"
    dependsOn(buildImage)
    onlyIf { !isInterface }
}

val stopModule by tasks.registering {
    group = "docker"
    description = "Stop module Docker container"
    onlyIf { !isInterface }
}

val buildArtifacts by tasks.registering {
    group = "lifecycle"
    description = "Build all artifacts"
    dependsOn(buildHubSdk, buildOpenApiSdk, buildImage)
}

// Alias: build → buildArtifacts (standard Gradle convention)
val build by tasks.registering {
    group = "lifecycle"
    description = "Build all artifacts (alias for buildArtifacts)"
    dependsOn(buildArtifacts)
}

val testDataloader by tasks.registering {
    group = "lifecycle"
    description = "Run dataloader test (create Neon branch, load artifacts, validate)"
    dependsOn(compile)
}

// Phase 6: GATE — full CI validation
val gate by tasks.registering {
    group = "lifecycle"
    description = "Full CI gate — all checks must pass"
    dependsOn(verifyNoLocalRegistry, validate, lint, compile, test, testDirect, testDocker, testDataloader, buildArtifacts)
}

// ── Gate stamp — written after gate passes, verified before publish ──
//
// Two hashes, BOTH computed over files tracked by git (via `git ls-files`):
//
//   sourceHash — committed source files that define the module's behavior
//                (src/, api.yml, tsconfig.json). If this changes, gate must
//                re-run. Validated by CI before publish to ensure the
//                committed stamp matches the committed source.
//
//   testHash   — committed test files (test/**). If ONLY this changes, we
//                can skip everything except test tasks on the next run.
//
// `tasks` records each gate task's result. A package with a dataloader step
// also records `dataloaderExec`, the load itself, because `testDataloader`
// counts as passed even when the load was skipped (no ZB_TOKEN).
// StandardGateStampValidator refuses a stamp whose load is anything but
// "passed"; stamps without the entry (no dataloader step, or written before
// the entry existed) are not checked for it. A gate whose load doesn't run
// keeps the passing load of the stamp it replaces if sourceHash is unchanged
// (StandardGateStampValidator.recordedLoad).
//
// Git-only enumeration is critical: filesystem walks picked up untracked
// local artifacts (.DS_Store, coverage output, build output, temp files)
// which produce different hashes between local and CI and cause the
// committed stamp to fail CI validation. This is the SAME bug we fixed
// for monorepo SourceHasher.hashTests, now unified here via the shared
// SourceHasher implementation.
//
// package.json and lockfiles are not in these defaults. Plugins opt in by
// listing them in sourceFiles: SourceHasher strips the package's own version
// from package.json and from a listed lockfile, so release bumps and
// `npm install` rewrites don't invalidate the stamp. zb.schema lists
// package.json; zb.typescript and zb.typescript-collectorbot list package.json
// and the lockfiles, so dependency-only changes (Renovate) re-gate.
//
// Defaults are TypeScript-module shape (api.yml, tsconfig.json, src/, test/).
// Other plugins (zb.schema, future zb.content opt-ins) can override via
// project.extra:
//
//     project.extra["sourceFiles"] = listOf("package.json", "catalog.yml")
//     project.extra["sourceDirs"]  = listOf("classes", "interfaces", ...)
//     project.extra["testDirs"]    = listOf<String>()
//
// Reading at hash-compute time (not at plugin-apply time) so plugins
// applied AFTER zb.base can still set the extras before the first gate-stamp
// check runs.
val defaultSourceFiles = listOf("api.yml", "tsconfig.json")
val defaultSourceDirs = listOf("src")
val defaultTestDirs = listOf("test")

@Suppress("UNCHECKED_CAST")
fun resolvedSourceFiles(): List<String> =
    (project.extra.properties["sourceFiles"] as? List<String>) ?: defaultSourceFiles

@Suppress("UNCHECKED_CAST")
fun resolvedSourceDirs(): List<String> =
    (project.extra.properties["sourceDirs"] as? List<String>) ?: defaultSourceDirs

@Suppress("UNCHECKED_CAST")
fun resolvedTestDirs(): List<String> =
    (project.extra.properties["testDirs"] as? List<String>) ?: defaultTestDirs

fun computeSourceHash(): String =
    SourceHasher.hashSources(
        project.projectDir, resolvedSourceFiles(), resolvedSourceDirs(),
        SourceHasher.readFilesPatterns(project.projectDir),
    )

// For zb.workspace's versionStandardPackages, which refreshes the stamp after writing CHANGELOG.md.
extra["computeSourceHash"] = { computeSourceHash() }

fun computeTestHash(): String =
    SourceHasher.hashTests(project.projectDir, resolvedTestDirs())

val gateStampFile = project.layout.projectDirectory.file("gate-stamp.json")

// Count expected test cases — delegated to the shared SourceHasher so both
// the standard gate path and the monorepo gate path use identical counting
// logic.
fun countExpectedTests(testDir: java.io.File): Int =
    SourceHasher.countExpectedTests(testDir)

/**
 * Check gate stamp validity. Returns a result indicating what can be skipped:
 *
 *   - VALID:         sourceHash AND testHash match, all recorded task
 *                    results were successful — gate + all child tasks can
 *                    skip. Rebuild is still required if dist/ is missing;
 *                    that's handled by each task's own up-to-date check.
 *   - TESTS_CHANGED: sourceHash matches, testHash differs — rerun tests
 *                    only, skip validate/lint/compile/buildArtifacts.
 *   - INVALID:       sourceHash mismatch, stamp missing, or a recorded
 *                    task result was "failed"/"not-run" — rerun everything.
 *
 * All hashing goes through SourceHasher (git ls-files based) so local and
 * CI compute byte-identical values regardless of untracked files.
 */
// Type alias kept for backward-compatibility with the rest of this script
// plugin, which references `GateStampResult.VALID`/`TESTS_CHANGED`/`INVALID`
// in the publish-aware task graph configuration below.
typealias GateStampResult = StandardGateStampValidator.Result

fun checkGateStamp(): GateStampResult {
    val stampFile = gateStampFile.asFile
    return try {
        val content = if (stampFile.exists()) stampFile.readText() else null
        val testSuiteDirs = listOf(
            "unit" to project.file("test/unit"),
            "integration" to project.file("test/integration"),
            "e2e" to project.file("test/e2e"),
        )
        val suiteCounts = testSuiteDirs.map { (name, dir) ->
            StandardGateStampValidator.SuiteCount(name, countExpectedTests(dir))
        }
        val untrackedPublished = SourceHasher.findUntrackedPublishedFiles(
            project.projectDir, SourceHasher.readFilesPatterns(project.projectDir),
        )
        if (untrackedPublished.isNotEmpty()) {
            // The package would ship files git neither tracks nor ignores — the
            // gate can't see their content (hashing is git-tracked only), so
            // force a gate instead of silently passing never-committed content.
            logger.lifecycle(
                "Gate stamp invalid — untracked published file(s) in package.json `files`: " +
                "${untrackedPublished.joinToString(", ")} (commit/stage them so the gate can validate what ships)",
            )
            GateStampResult.INVALID
        } else {
            val outcome = StandardGateStampValidator.validate(
                stampContent = content,
                currentSourceHash = computeSourceHash(),
                currentTestHash = computeTestHash(),
                currentTestCounts = suiteCounts,
                distTag = npmDistTag,
            )
            when (outcome.result) {
                StandardGateStampValidator.Result.INVALID ->
                    logger.lifecycle("Gate stamp invalid — ${outcome.reason}")
                StandardGateStampValidator.Result.TESTS_CHANGED ->
                    logger.lifecycle("Gate stamp: ${outcome.reason} — rerunning tests")
                StandardGateStampValidator.Result.VALID ->
                    logger.lifecycle("Gate stamp valid — skipping gate tasks")
            }
            outcome.result
        }
    } catch (e: Exception) {
        logger.warn("Gate stamp unreadable: ${e.message}")
        GateStampResult.INVALID
    }
}

val gateStampResult: GateStampResult by lazy { checkGateStamp() }

val writeGateStamp by tasks.registering {
    group = "lifecycle"
    description = "Write gate stamp after successful gate pass"
    mustRunAfter(gate)
    outputs.upToDateWhen { false } // Always rewrite — stamp captures task-state for the just-completed run
    doLast {
        val sourceHash = computeSourceHash()
        val testHash = computeTestHash()
        val previousStamp = gateStampFile.asFile.takeIf { it.isFile }?.readText()
        val hasDataloaderStep = project.tasks.findByName(DATALOADER_TASK_NAME) != null
        // testDataloader counts as executed even when it skipped the load, so the load records its own result.
        val taskNames = listOf(
            "validate", "lint", "compile",
            "test", "testDirect", "testDocker", "testDataloader",
            "buildArtifacts",
        ) + listOfNotNull(DATALOADER_TASK_NAME.takeIf { hasDataloaderStep })
        val taskStatuses = taskNames.associateWith { taskName ->
            val state = project.tasks.findByName(taskName)?.state
            when {
                state == null -> "not-found"
                state.skipped -> "skipped"
                state.executed -> "passed"
                state.upToDate -> "up-to-date"
                else -> "unknown"
            }
        }
        val load = taskStatuses[DATALOADER_TASK_NAME]?.let {
            StandardGateStampValidator.recordedLoad(it, checkedDataloaderEnv(), sourceHash, previousStamp)
        }
        val recordedStatuses = load?.let { taskStatuses + (DATALOADER_TASK_NAME to it.status) } ?: taskStatuses
        val taskResults = recordedStatuses.map { (taskName, status) -> """"$taskName": "$status"""" }

        // Count expected tests from source files
        val testSuites = mapOf(
            "unit" to project.file("test/unit"),
            "integration" to project.file("test/integration"),
            "e2e" to project.file("test/e2e")
        )
        val testEntries = testSuites.map { (suite, dir) ->
            val expected = countExpectedTests(dir)
            val taskName = when (suite) {
                "unit" -> "testUnit"
                "integration" -> "testIntegration"
                "e2e" -> "testDirect"
                else -> suite
            }
            val task = project.tasks.findByName(taskName)
            val ran = task?.state?.executed == true
            val skipped = task?.state?.skipped == true
            val passed = if (ran) expected else 0
            val status = when {
                skipped || expected == 0 -> "skipped"
                ran -> "passed"
                else -> "not-run"
            }
            """      "$suite": { "expected": $expected, "ran": $passed, "status": "$status" }"""
        }

        // A non-prod check (DATALOADER_ENV or dataloader-service) is recorded so uat/main publishes refuse it.
        val dataloaderEnvLine = load?.env?.let { "\n  \"dataloaderEnv\": \"$it\"," } ?: ""
        val stamp = """{
  "version": "${project.version}",
  "branch": "$branch",
  "sourceHash": "$sourceHash",
  "testHash": "$testHash",$dataloaderEnvLine
  "tasks": {
    ${taskResults.joinToString(",\n    ")}
  },
  "tests": {
${testEntries.joinToString(",\n")}
  }
}
"""
        val stampFile = gateStampFile.asFile
        stampFile.parentFile.mkdirs()
        stampFile.writeText(stamp)

        logger.lifecycle("Gate stamp written:")
        for ((suite, dir) in testSuites) {
            val expected = countExpectedTests(dir)
            if (expected > 0) {
                logger.lifecycle("  $suite: $expected/$expected passed")
            }
        }
        when {
            load == null -> {}
            load.carried -> logger.lifecycle(
                "  $DATALOADER_TASK_NAME: ${taskStatuses[DATALOADER_TASK_NAME]} this run — keeping the passing " +
                "load the previous stamp recorded for this unchanged source"
            )
            load.status != StandardGateStampValidator.DATALOADER_PASSING_STATUS -> logger.warn(
                "  $DATALOADER_TASK_NAME: ${load.status} — the package was not loaded, so gate --check and publish " +
                "refuse this stamp. Re-run zbb gate with ZB_TOKEN set."
            )
        }

        // Emit the gate_stamp_written event so the TUI display can render
        // the stamp footer line, identical to the monorepo path.
        zbbBaseEventEmitter.get().emitGateStampWritten(
            stampFile.relativeTo(rootProject.projectDir).path,
            1,  // standard mode writes one stamp per gate (this package)
        )
    }
}

gate.configure {
    finalizedBy(writeGateStamp)
}

// ── gateCheck — cheap CI preflight ──────────────────────────────
//
// Analogous to monorepoGateCheck in the monorepo plugin. Runs only the
// validation logic (reads the committed gate-stamp.json, re-hashes via
// SourceHasher, checks recorded task results) and exits 0/1 WITHOUT
// running any gate child tasks. Used by CI matrix cells to skip the
// full gate when the committed stamp is still valid.
//
// Writes `.zbb-module/gate-check.marker` so CI can distinguish:
//   - marker present, valid=true  → stamp is current, skip full gate
//   - marker present, valid=false → stamp is stale, run full gate
//   - marker absent               → validation crashed (plugin error,
//                                    JVM crash, missing build-tools) →
//                                    infrastructure failure
val gateCheck by tasks.registering {
    group = "lifecycle"
    description = "Validate gate-stamp.json against current source. Exit 0 if valid, 1 otherwise. Cheap — no build/test/vault required."

    doLast {
        val markerDir = project.layout.buildDirectory.dir(".zbb-module").get().asFile
        val markerFile = java.io.File(markerDir, "gate-check.marker")
        markerDir.mkdirs()
        markerFile.delete()

        fun writeMarker(valid: Boolean, reason: String) {
            markerFile.writeText("valid=$valid\nreason=$reason\nts=${java.time.Instant.now()}\n")
        }

        val stampFile = gateStampFile.asFile
        if (!stampFile.exists()) {
            writeMarker(valid = false, reason = "stamp-missing")
            logger.error("✗ no gate-stamp.json found at ${stampFile.absolutePath}")
            logger.error("  Run `zbb gate` locally and commit the stamp before pushing.")
            throw GradleException("gate-stamp.json missing or unreadable")
        }

        when (val result = checkGateStamp()) {
            GateStampResult.VALID -> {
                writeMarker(valid = true, reason = "stamp-valid")
                logger.lifecycle("✓ gate stamp valid — source/test hashes match, all recorded task results OK")
            }
            GateStampResult.TESTS_CHANGED -> {
                writeMarker(valid = false, reason = "tests-changed")
                logger.error("✗ gate stamp: test files changed since last gate")
                logger.error("  Run `zbb gate` to re-run tests and update the stamp.")
                throw GradleException("gate-stamp.json invalid — tests changed")
            }
            GateStampResult.INVALID -> {
                writeMarker(valid = false, reason = "stamp-invalid")
                logger.error("✗ gate stamp: source changed or task result missing/failed since last gate")
                logger.error("  Run `zbb gate` to refresh the stamp.")
                throw GradleException("gate-stamp.json invalid — source/task drift")
            }
        }
    }
}

// When publish is in the task graph, decide what to skip based on gate stamp.
//
// LOCAL scenarios:
//   1. No stamp or sourceHash mismatch (INVALID) → gate runs fully, writes new stamp
//   2. sourceHash matches, testHash mismatch (TESTS_CHANGED) → rerun tests only,
//      keep build/validation skipped since source is unchanged
//   3. sourceHash AND testHash match (VALID) → skip gate + all child tasks;
//      gradle's own inputs/outputs handle any missing dist/ rebuild on demand
//
// CI scenarios:
//   4. INVALID or TESTS_CHANGED → preflight hard-fails (handled in preflight check)
//   5. VALID → skip gate entirely
gradle.taskGraph.whenReady {
    // `publishOrg` needs no separate check: it depends on `publish`, so the
    // org-private path is already covered by the `publish` test below and gets
    // the same "gate stamp valid → skip test/validation/build" treatment.
    val publishInGraph = try {
        hasTask(tasks.named("publish").get()) ||
        hasTask(tasks.named("publishAll").get())
    } catch (_: Exception) { false }

    if (!publishInGraph) return@whenReady

    val testAndValidationTasks = setOf(
        "validate", "validateSpec", "lint", "lintExec",
        "test", "testUnit", "testUnitExec",
        "testIntegration", "testIntegrationExec",
        "testDirect", "testDirectExec",
        "testDocker", "testDockerExec",
        "testHub", "testHubExec",
        "testDataloader", "dataloaderExec",
        "startModule", "startModuleExec",
        "stopModule", "stopModuleExec"
    )

    val buildTasks = setOf(
        "compile", "compileExec", "compileServer",
        "buildArtifacts", "buildHubSdk", "buildHubSdkExec",
        "buildOpenApiSdk", "buildImage", "buildImageExec", "build",
        "installServerDeps", "generateServerApi", "generateServerEntry", "generateDockerfile",
        "assembleSpec", "bundleSpec", "dereferenceSpec", "generateCode",
        "npmInstall", "installDeps"
    )

    val isCI = System.getenv("CI") == "true"

    when (gateStampResult) {
        GateStampResult.VALID -> {
            // sourceHash + testHash + recorded task results all match.
            // Skip every test/validation/build task — each task's own
            // inputs/outputs declaration will still handle rebuilding dist/
            // on demand if it's missing (no more distHash shortcut needed).
            for (task in project.tasks) {
                if (task.name in testAndValidationTasks) {
                    task.enabled = false
                }
            }
            project.tasks.findByName("gate")?.enabled = false
            project.tasks.findByName("writeGateStamp")?.enabled = false
        }
        GateStampResult.TESTS_CHANGED -> {
            if (isCI) {
                throw GradleException("gate-stamp.json test hash/counts don't match current test files — run zbb gate locally and commit the stamp")
            } else {
                // Local: source + build are clean, but tests changed. Let
                // the test tasks run (they'll be cheap since nothing else
                // needs to rebuild), then writeGateStamp updates the stamp.
                for (task in project.tasks) {
                    if (task.name in buildTasks) {
                        task.enabled = false
                    }
                }
                logger.lifecycle("Gate stamp: tests changed — re-running tests")
            }
        }
        GateStampResult.INVALID -> {
            if (isCI) {
                // CI: fail fast — don't attempt to run gate, it will fail anyway
                throw GradleException("gate-stamp.json is missing or invalid — run zbb gate locally and commit the stamp before publishing")
            }
            // Local: let gate run fully — it writes a new stamp
            logger.lifecycle("Gate stamp invalid — full gate will run")
        }
    }
}

// Phase 7: PUBLISH
val publishNpm by tasks.registering {
    group = "publish"
    description = "Publish npm package to GitHub Packages"
    dependsOn(gate)
}

val publishImage by tasks.registering {
    group = "publish"
    description = "Push Docker image to registry"
    dependsOn(gate, buildImage)
    onlyIf { !isInterface }
}

val publishSdk by tasks.registering {
    group = "publish"
    description = "Publish generated API client SDK"
    dependsOn(gate)
}

val publishHubSdk by tasks.registering {
    group = "publish"
    description = "Publish generated Hub SDK"
    dependsOn(gate)
}

// On branches, resolve version against registry before publishing to avoid conflicts.
// On main, bumpVersion handles this via commit-and-tag-version.
val resolvePublishVersion by tasks.registering {
    group = "publish"
    description = "Resolve a non-conflicting version for branch publish"
    // Same reasoning as bumpVersion: hold version resolution until the full
    // build phase is done, so a build failure never leaves us with a partially-
    // bumped or partially-computed version.
    mustRunAfter(buildArtifacts)
    // isOrgPublish: resolveOrgVersion owns version resolution in org mode.
    onlyIf { branch != "main" && branchSuffix != null && !isOrgPublish }
    doLast {
        val resolved = resolvePreReleaseVersion(baseVersion, branchSuffix!!, gitCounter)
        if (resolved != project.version.toString()) {
            logger.lifecycle("Resolved publish version: ${project.version} → $resolved")
            project.version = resolved
        }
    }
}

// ── Org-private publish (-PorgPublish=true) ─────────────────────────────
//
// Three tasks replace the catalog-release parts of the pipeline. Everything
// else — gate, preflight, buildImage, publishImageEcr/Ghcr, publishNpm,
// publishSdk, publishHubSdk — is shared with the normal publish, which is the
// whole point: the org path cannot silently lose a step the catalog path has.
val verifyOrgPublish by tasks.registering(VerifyOrgPublishTask::class) {
    packageDir.set(project.layout.projectDirectory)
}

val resolveOrgVersion by tasks.registering(ResolveOrgVersionTask::class) {
    packageDir.set(project.layout.projectDirectory)
    // Same barrier as bumpVersion / resolvePublishVersion: hold version
    // resolution until the build phase is done, so a build failure never
    // burns an increment on the org's version line.
    mustRunAfter(buildArtifacts)
    doLast {
        project.version = orgVersion.get()
        logger.lifecycle("Org publish version: ${project.version}")
    }
}

val dataloaderOrgJob by tasks.registering(DataloaderOrgJobTask::class) {
    packageDir.set(project.layout.projectDirectory)
    // project.version, not package.json — restorePackageJson has already put
    // the original version back on disk by the time this runs.
    artifactVersion.set(provider { project.version.toString() })
}

val publishAll by tasks.registering {
    group = "publish"
    description = "Publish all artifacts (staging -- uses --tag next)"
    dependsOn(bumpVersion, resolvePublishVersion, publishNpm, publishImage, publishSdk, publishHubSdk)
}

// Ensure version resolution runs before any publish task reads version
listOf("publishNpm", "publishImage", "publishSdk", "publishHubSdk").forEach { taskName ->
    tasks.named(taskName) { mustRunAfter(bumpVersion, resolvePublishVersion) }
}

// The lifecycle tasks above are not enough: Gradle orders a task's own
// dependencies independently, so the tasks that actually read project.version —
// patchPackageJson, the publish/promote execs, image pushes, preflight — could run
// before the version resolved. A dev publish then patched package.json to X-dev.0,
// npm published X-dev.0, and promoteNpm 404'd tagging the resolved Y-dev.0
// (zerobias-org/framework run 37686651611). Order every version reader after every
// version resolver. The plugins applied on top of zb.base register these tasks;
// configureEach covers whichever of them exist.
val versionReaders = setOf(
    "patchPackageJson", "preflightChecks",
    "publishNpmExec", "publishSdkExec", "publishHubSdkExec",
    "publishImageEcr", "publishImageGhcr",
    "promoteNpm", "promoteSdk", "promoteHubSdk",
)
tasks.matching { it.name in versionReaders }.configureEach {
    mustRunAfter(bumpVersion, resolvePublishVersion, resolveOrgVersion)
}
// A promote must also follow its own publish, or it tags a version that is not
// on the registry yet (same failure: E404 on dist-tag add).
mapOf(
    "promoteNpm" to "publishNpmExec",
    "promoteSdk" to "publishSdkExec",
    "promoteHubSdk" to "publishHubSdkExec",
).forEach { (promote, publishExec) ->
    tasks.matching { it.name == promote }.configureEach {
        mustRunAfter(tasks.matching { it.name == publishExec })
    }
}

if (isOrgPublish) {
    // Fail before gate: a missing orgId or a non-admin token should cost
    // seconds, not a full validate/build/test/dataloader cycle.
    gate.configure { dependsOn(verifyOrgPublish) }

    publishAll.configure { dependsOn(resolveOrgVersion) }
    listOf("publishNpm", "publishImage", "publishSdk", "publishHubSdk").forEach { taskName ->
        tasks.named(taskName) { mustRunAfter(resolveOrgVersion) }
    }

    // patchPackageJson writes `project.version` INTO package.json, and
    // resolveOrgVersion reads its base version back OUT of that same file.
    // Ordering them is not optional.
    //
    // The mustRunAfter above constrains publishNpm, but Gradle does not
    // propagate that to a task's own dependencies — and patchPackageJson is a
    // dependency of publishNpmExec, so it stays free to run first. On `main`
    // that is harmless: project.version is the plain baseVersion, so the
    // round-trip is a no-op. Off `main` it is fatal — branchSuffix makes
    // project.version `X.Y.Z-uat.<n>`, resolveOrgVersion reads that back and
    // rejects it ("must be plain semver"). Which is precisely backwards: the
    // org-first SDLC does its publishOrg from a feature branch by design.
    //
    // Failing here also leaks the patched version onto disk, because
    // restorePackageJson is finalizedBy publishNpmExec — a task that never
    // runs once resolveOrgVersion fails.
    tasks.matching { it.name == "patchPackageJson" }.configureEach {
        mustRunAfter(resolveOrgVersion)
    }

    // The catalog load runs LAST, after publishAll — which includes
    // publishImage. A module whose row lands before its image is in the
    // registry is deployable-but-unpullable, and the failure surfaces on the
    // node at `docker pull`, far from the publish that caused it.
    dataloaderOrgJob.configure {
        mustRunAfter(publishAll)
        // A dry run must not reach the platform. publishNpmExec already
        // short-circuits under -PdryRun=true, so without this guard the job
        // is queued for a version that was deliberately NOT published — it
        // POSTs to the real dataloader, then fails on `npm view` E404 after
        // burning a job record. Every other step honours dry-run; this one
        // was the only outward-facing task that did not.
        onlyIf {
            if (isDryRun) {
                logger.lifecycle("[DRY RUN] Would queue a dataloader job for the org-published artifact")
            }
            !isDryRun
        }
    }
}

// Guard lifecycle publish stubs: skip if module has no changes since last tag.
// Belt-and-suspenders: exec tasks also have this guard (added in flavor plugins).
// Capture at project config time -- inside tasks.named{} the `extra` refers to
// task.extra (not project.extra), so capture must be done at plugin scope.
val changedSinceTagForGuard: Boolean = extra["changedSinceTag"] as Boolean
listOf("publishNpm", "publishImage", "publishSdk", "publishHubSdk").forEach { taskName ->
    tasks.named(taskName) {
        onlyIf {
            if (!changedSinceTagForGuard) {
                logger.lifecycle("[$taskName] Skipping -- no changes since last tag")
            }
            changedSinceTagForGuard
        }
    }
}

// Shared success flags for publish pipeline coordination.
// publishAllSucceeded: gates promoteAll
// promoteAllSucceeded: gates tagVersion, pushVersion, publishReleaseEvent
// (commitVersion now runs BEFORE publish; gated only on branch==main && !isDryRun)
var publishAllSucceeded = false
var promoteAllSucceeded = false

// Track which npm packages were staged to 'next' (for rollback on failure)
val stagedPackages = mutableListOf<Pair<String, java.io.File>>() // (packageName, workingDir)
extra["stagedPackages"] = stagedPackages

publishAll.configure {
    doLast {
        // publishAll's dependents (publishNpm, publishImage, publishSdk,
        // publishHubSdk) skip when changedSinceTag is false, but Gradle still
        // runs publishAll's own doLast. Guard the success flag so downstream
        // tasks gated on `publishAllSucceeded` correctly see "nothing to do".
        if (!changedSinceTag) {
            logger.lifecycle("[publishAll] No changes since last tag -- nothing staged to promote")
            return@doLast
        }
        publishAllSucceeded = true
        logger.lifecycle("All staging publishes succeeded -- ready to promote")
    }
}

// Rollback on any publish failure — remove 'next' dist-tags and revert package.json bump.
// Fires on both partial staging failure and promote failure.
gradle.buildFinished {
    // !isOrgPublish: an org publish never promotes, so promoteAllSucceeded is
    // false on the SUCCESS path too. Without this guard a clean org publish
    // would end by stripping a 'next' tag it never set and reverting a
    // package.json restorePackageJson already restored.
    if (!isDryRun && branch == "main" && !isOrgPublish
        && stagedPackages.isNotEmpty() && !promoteAllSucceeded) {
        logger.warn("⚠ Publish pipeline failed — rolling back ${stagedPackages.size} staged package(s)")

        // Remove 'next' dist-tags for all packages that were staged
        for ((pkgName, workDir) in stagedPackages) {
            try {
                com.zerobias.buildtools.util.ExecUtils.exec(
                    command = listOf("npm", "dist-tag", "rm", pkgName, "next"),
                    workingDir = workDir,
                    throwOnError = false
                )
                logger.warn("  Removed 'next' dist-tag from $pkgName")
            } catch (e: Exception) {
                logger.warn("  Failed to remove 'next' tag from $pkgName: ${e.message}")
            }
        }

        // Revert package.json bump. Since commitVersion now runs BEFORE publish,
        // the bump may already be in a local commit — `checkout --` only restores
        // if the working-tree copy differs from HEAD (i.e. bumpVersion ran but
        // commitVersion was skipped or failed). If the bump was committed and
        // then publish failed, the commit stays on the ephemeral CI runner and
        // is discarded with the job; on dev, the committed bump will no-op on
        // the next run (git diff will be empty so commitVersion skips).
        try {
            com.zerobias.buildtools.util.ExecUtils.exec(
                command = listOf("git", "checkout", "--", "package.json"),
                workingDir = project.projectDir,
                throwOnError = false
            )
            logger.warn("  Reverted working-tree package.json (if not already committed)")
        } catch (e: Exception) {
            logger.warn("  Failed to revert package.json: ${e.message}")
        }
        // A tracked CHANGELOG.md that commitVersion wrote but didn't commit goes back too.
        val changelogName = com.zerobias.buildtools.util.ChangelogWriter.FILE_NAME
        val changelogTracked = project.file(changelogName).exists() && com.zerobias.buildtools.util.ExecUtils.execCapture(
            command = listOf("git", "ls-files", "--", changelogName),
            workingDir = project.projectDir,
            throwOnError = false
        ).isNotBlank()
        if (changelogTracked) {
            com.zerobias.buildtools.util.ExecUtils.exec(
                command = listOf("git", "checkout", "--", changelogName),
                workingDir = project.projectDir,
                throwOnError = false
            )
        }
    }
}

val promoteAll by tasks.registering {
    group = "publish"
    description = "Promote all NPM packages from 'next' tag to correct dist-tag (only after publishAll succeeds)"
    mustRunAfter(publishAll)
    onlyIf {
        // Org publishes intentionally stay on their rc version with no
        // dist-tag: promoting one to dev/qa/uat/latest would surface a single
        // org's private artifact as the default for every consumer.
        if (isOrgPublish) {
            logger.lifecycle("[promoteAll] Skipping -- org publish keeps its rc version untagged")
            return@onlyIf false
        }
        if (!publishAllSucceeded) {
            logger.lifecycle("[promoteAll] Skipping -- publishAll did not succeed or was not run")
        }
        publishAllSucceeded
    }
    doLast {
        // Individual promote tasks skip when changedSinceTag is false (see
        // zb.typescript.gradle.kts), so promoteAll's doLast should only
        // declare success when there was actually work to do. Without this
        // guard, tagVersion / pushVersion / publishReleaseEvent would run
        // with promoteAllSucceeded=true even though nothing was promoted.
        if (!changedSinceTag) {
            logger.lifecycle("[promoteAll] No changes since last tag -- nothing promoted")
            return@doLast
        }
        promoteAllSucceeded = true
        logger.lifecycle("All promotions succeeded")
    }
}

// Commit published version after successful promote
// Commit the bumped package.json + refreshed gate-stamp BEFORE the actual
// publish runs — so the npm tarball's git HEAD matches the version it
// claims. Mirrors the zb.monorepo-publish.commitVersionBumps ordering.
// Gated to main only; branches publish pre-release versions without a commit.
val commitVersion by tasks.registering {
    group = "publish"
    description = "Commit bumped package.json version + updated gate stamp (main branch, pre-publish)"
    mustRunAfter(bumpVersion, resolvePublishVersion)
    // No changes since last tag ⇒ bumpVersion skipped, project.version still
    // matches the committed package.json — nothing to write, nothing to commit.
    // -PversionAlreadyCommitted=true ⇒ a pre-matrix `versionStandardPackages`
    // run already wrote and pushed the bump; this task would create a duplicate
    // commit on top.
    // isOrgPublish: nothing to commit — the org rc version is never written to
    // the tracked package.json (patchPackageJson/restorePackageJson handle the
    // transient write), and an org publish must not touch git history.
    onlyIf { branch == "main" && !isDryRun && changedSinceTag && !versionAlreadyCommitted && !isOrgPublish }
    doLast {
        val ver = project.version.toString()
        val pkgFile = project.file("package.json")
        // Relative to rootDir, where the git commands run: plain "package.json" when the project is the build's root.
        val pkgPath = pkgFile.relativeTo(project.rootDir).path
        val stampPath = gateStampFile.asFile.relativeTo(project.rootDir).path

        // Notes first: release() stages them, so the stamp refresh below hashes them (CHANGELOG.md is often in `files`).
        com.zerobias.buildtools.util.ChangelogWriter.release(
            repoRoot = project.rootDir,
            packageDir = project.projectDir,
            tagPrefix = tagPrefix,
            previousVersion = readBaseVersion(),
            newVersion = ver,
            options = changelogOptions,
            info = { logger.lifecycle(it) },
            warn = { logger.warn(it) },
        )

        // commitVersion is the single authoritative writer for the committed
        // package.json version on main. bumpVersion only updates project.version
        // in memory (so a failure between bump and commit leaves the tree clean);
        // this task writes the bumped version to disk now, stages it, and commits.
        // If the version didn't change, the `git diff --cached` check below
        // makes the commit a no-op.
        run {
            val content = pkgFile.readText()
            val updated = content.replace(
                Regex(""""version"\s*:\s*"[^"]+""""),
                """"version": "$ver""""
            )
            if (content != updated) {
                pkgFile.writeText(updated)
            }
        }

        // Refresh gate-stamp.json so the committed stamp matches the version
        // being published. sourceHash/testHash are recomputed in case earlier
        // tasks touched tracked files during the build phase.
        val stampFile = gateStampFile.asFile
        if (stampFile.exists()) {
            val stampContent = stampFile.readText()
            val newSourceHash = computeSourceHash()
            val newTestHash = computeTestHash()
            // Strip any pre-existing "timestamp" line (older stamps had one) so
            // we don't carry it forward. The line + trailing comma + newline are
            // removed in one pass; if no match, this is a no-op.
            val updatedStamp = stampContent
                .replace(Regex("""\s*"timestamp"\s*:\s*"[^"]+",?\n"""), "\n")
                .replace(Regex(""""sourceHash"\s*:\s*"[^"]+""""), """"sourceHash": "$newSourceHash"""")
                .replace(Regex(""""testHash"\s*:\s*"[^"]+""""), """"testHash": "$newTestHash"""")
                .replace(Regex(""""version"\s*:\s*"[^"]+""""), """"version": "$ver"""")
            stampFile.writeText(updatedStamp)
            logger.lifecycle("Updated gate-stamp.json for v${ver}")
        }

        com.zerobias.buildtools.util.ExecUtils.exec(
            command = listOf("git", "add", pkgPath, stampPath),
            workingDir = project.rootDir,
            throwOnError = true
        )

        // Skip the commit if nothing is staged — happens when bumpVersion
        // decided not to bump and the stamp was already up to date.
        val staged = com.zerobias.buildtools.util.ExecUtils.execCapture(
            command = listOf("git", "diff", "--cached", "--name-only"),
            workingDir = project.rootDir,
            throwOnError = false
        ).trim()
        if (staged.isEmpty()) {
            logger.lifecycle("No staged changes — skipping commit for v${ver}")
            return@doLast
        }

        com.zerobias.buildtools.util.ExecUtils.exec(
            command = listOf("git", "commit", "-m", "chore(release): ${zb.vendor.get()}-${zb.product.get()} v${ver}"),
            workingDir = project.rootDir,
            throwOnError = true
        )
        logger.lifecycle("Committed version bump: v${ver}")
    }
}

// Release announcement: Slack webhook + Lambda event for each published package.
// Gated on env vars — silently skips Slack when SLACK_RELEASES_WEBHOOK is absent,
// skips Lambda when AWS_REGION / aws CLI is absent (i.e. local runs).
val publishReleaseEvent by tasks.registering {
    group = "publish"
    description = "Send release announcement (Slack + Lambda event)"
    mustRunAfter(tagVersion)
    // isOrgPublish: a private org publish is not announceable — it is visible
    // to exactly one org and has no release notes or tag to point at.
    onlyIf { !isDryRun && promoteAllSucceeded && changedSinceTag && !isOrgPublish }
    doLast {
        val ver = project.version.toString()

        // Build the announcement list from `stagedPackages` — the same list
        // that publishNpmExec, publishHubSdkExec, publishSdkExec push into as
        // they successfully publish. This guarantees every npm artifact that
        // actually shipped (module package + hub-sdk + any SDK) gets a Slack
        // notification + Lambda event, not just the main module.
        //
        // Falling back to the project's own package.json keeps the legacy
        // behavior when stagedPackages is empty (older flows / dry-runs).
        val pkgs = mutableListOf<com.zerobias.buildtools.util.ReleaseAnnouncement.PublishedPackage>()
        if (stagedPackages.isNotEmpty()) {
            for ((pkgName, pkgDir) in stagedPackages) {
                val location = pkgDir.relativeTo(project.rootDir).path
                pkgs.add(com.zerobias.buildtools.util.ReleaseAnnouncement.PublishedPackage(pkgName, ver, location))
            }
        } else {
            val pkgJson = project.file("package.json")
            val name = if (pkgJson.exists()) {
                Regex(""""name"\s*:\s*"([^"]+)"""").find(pkgJson.readText())?.groupValues?.get(1) ?: "unknown"
            } else "unknown"
            val location = project.projectDir.relativeTo(project.rootDir).path
            pkgs.add(com.zerobias.buildtools.util.ReleaseAnnouncement.PublishedPackage(name, ver, location))
        }
        val githubRepo = com.zerobias.buildtools.util.ReleaseAnnouncement.detectGithubRepo(project.rootDir)
        // Emit /tmp/published-packages.json with the actually-published
        // name+version so the CI workflow's release-announcement step uses
        // these values instead of its raw-package.json fallback (which can
        // report a pre-release suffix zbb already stripped on main).
        val packagesFile = java.io.File((project.findProperty("zb.publishedPackagesFile") as String?) ?: "/tmp/published-packages.json")
        com.zerobias.buildtools.util.ReleaseAnnouncement.writePackagesFile(pkgs, project.rootDir, packagesFile, logger)
        val eventSent = com.zerobias.buildtools.util.ReleaseAnnouncement.announce(pkgs, project.rootDir, branch, githubRepo, logger)
        // Written again with the packages whose release event went out, so the workflow's step doesn't announce them twice.
        if (eventSent.isNotEmpty()) {
            com.zerobias.buildtools.util.ReleaseAnnouncement.writePackagesFile(pkgs, project.rootDir, packagesFile, logger, eventSent)
        }
    }
}

// Top-level publish task: bump → stage → promote → commit → tag → release event
// Push version commit and tags to remote
val pushVersion by tasks.registering {
    group = "publish"
    description = "Push version commit and tags to remote (retries with rebase on fast-forward rejection)"
    mustRunAfter(tagVersion)
    // -PversionAlreadyCommitted=true: pushTag handles the per-matrix tag push;
    // there is no commit on the local branch to push.
    onlyIf { !isDryRun && promoteAllSucceeded && changedSinceTag && !versionAlreadyCommitted && !isOrgPublish }
    doLast {
        // Concurrent publish jobs from sibling modules can race on the same main
        // branch — when two jobs build in parallel and both produce a release
        // commit, whichever pushes first wins and the loser hits a fast-forward
        // rejection. Retry by rebasing our local commit on top of whatever
        // landed and pushing again. The release commit only touches this
        // module's package.json + gate-stamp.json (+ optional CHANGELOG), so
        // rebase conflicts against another module's release commit are
        // structurally impossible — different files entirely.
        //
        // Tag handling: tagVersion creates an annotated tag at HEAD before this
        // task runs. A rebase rewrites HEAD to a new SHA, orphaning the tag
        // (it still points at the pre-rebase commit, which is no longer an
        // ancestor of HEAD). `git push --follow-tags` only pushes tags reachable
        // from the pushed commits, so the orphaned tag would silently fail to
        // upload. After each rebase we force-move the tag to the new HEAD so
        // it stays reachable.
        //
        // Failing loudly on final exhaustion is intentional. Previous behavior
        // swallowed the push error as "non-fatal", which left main's bookkeeping
        // silently out of sync with the npm registry whenever the race fired.
        // A loud failure here forces a human to reconcile (npm has the artifact;
        // git just needs to catch up).

        // Compute tag identity the same way tagVersion does, so we can re-point
        // it after a rebase if needed.
        val ver = readBaseVersion()
        val tag = "${tagPrefix}${ver}"
        val tagMessage = "Release ${zb.vendor.get()}-${zb.product.get()} v${ver}"

        val maxAttempts = 5
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                com.zerobias.buildtools.util.ExecUtils.exec(
                    command = listOf("git", "push", "--follow-tags"),
                    workingDir = project.rootDir,
                    throwOnError = true
                )
                logger.lifecycle("Pushed version commit and tags to remote (attempt $attempt)")
                return@doLast
            } catch (e: Exception) {
                lastError = e
                logger.warn("Push attempt $attempt/$maxAttempts failed: ${e.message}")
                if (attempt == maxAttempts) break

                // Rebase our local commit onto the current remote main. If the
                // rebase itself conflicts (extraordinarily rare for a release
                // commit), abort cleanly and bail — pushing in a half-rebased
                // state would corrupt main.
                try {
                    com.zerobias.buildtools.util.ExecUtils.exec(
                        command = listOf("git", "pull", "--rebase", "origin", "main"),
                        workingDir = project.rootDir,
                        throwOnError = true
                    )
                    logger.lifecycle("Rebased onto remote main; retrying push")
                } catch (rebaseErr: Exception) {
                    com.zerobias.buildtools.util.ExecUtils.exec(
                        command = listOf("git", "rebase", "--abort"),
                        workingDir = project.rootDir,
                        throwOnError = false
                    )
                    throw GradleException(
                        "pushVersion: rebase failed after push rejection — manual reconciliation required (npm artifact already published, git state diverged): ${rebaseErr.message}",
                        rebaseErr
                    )
                }

                // The rebase moved HEAD to a new SHA, orphaning any tag that
                // tagVersion created earlier. Force-move the tag back onto HEAD
                // so `git push --follow-tags` sees it as reachable.
                try {
                    com.zerobias.buildtools.util.ExecUtils.exec(
                        command = listOf("git", "tag", "-f", "-a", tag, "-m", tagMessage),
                        workingDir = project.rootDir,
                        throwOnError = true
                    )
                    logger.lifecycle("Re-pointed tag $tag to rebased HEAD")
                } catch (tagErr: Exception) {
                    // Non-fatal: the commit will still push on the next retry,
                    // but the tag won't. Log and continue — a missing tag is
                    // less bad than a missing commit.
                    logger.warn("Failed to re-point tag $tag after rebase: ${tagErr.message}")
                }

                // Brief jittered backoff to thin out a thundering herd if many
                // sibling jobs are racing the same remote.
                Thread.sleep(500L * attempt + (Math.random() * 250).toLong())
            }
        }
        throw GradleException(
            "pushVersion: failed after $maxAttempts attempts (npm artifact already published, git state diverged — manual reconciliation required): ${lastError?.message}",
            lastError
        )
    }
}

// pushTag — push only this module's annotated tag (no commits).
// Used in CI when -PversionAlreadyCommitted=true: a pre-matrix
// versionStandardPackages run already pushed the version-bump commit, so
// the matrix only needs to publish each tag. Tags are unique refs, so
// concurrent matrix jobs pushing different tags don't race.
val pushTag by tasks.registering {
    group = "publish"
    description = "Push this module's release tag (used when version commit was made by a pre-matrix step)"
    mustRunAfter(tagVersion)
    onlyIf { !isDryRun && promoteAllSucceeded && changedSinceTag && versionAlreadyCommitted && !isOrgPublish }
    doLast {
        val ver = readBaseVersion()
        val tag = "${tagPrefix}${ver}"
        try {
            com.zerobias.buildtools.util.ExecUtils.exec(
                command = listOf("git", "push", "origin", tag),
                workingDir = project.rootDir,
                throwOnError = true,
            )
            logger.lifecycle("Pushed tag: $tag")
        } catch (e: Exception) {
            // If the tag already exists upstream (e.g. a re-run), don't fail
            // the publish — npm publish has been the authoritative success
            // gate, and a matching tag is already on the remote.
            logger.warn("pushTag: $tag — ${e.message}")
        }
    }
}

// Top-level publish: bump → commit → stage (publish) → promote → tag → push → release event
val publish by tasks.registering {
    group = "publish"
    description = "Publish all artifacts then promote from 'next' to correct dist-tag (staging-then-promote)"
    dependsOn(verifyNoLocalRegistry, publishAll, promoteAll, commitVersion, tagVersion, pushVersion, pushTag, publishReleaseEvent)
}

// ── publishOrg — discoverable alias for `publish -PorgPublish=true` ──
//
// The flag has to come from the command line because it is read at
// configuration time, so this task cannot set it itself. It exists so
// `./gradlew publishOrg` and `zbb publishOrg` name the same thing, and so
// running it without the flag fails LOUDLY instead of quietly doing a public
// catalog release.
val publishOrg by tasks.registering {
    group = "publish"
    description = "Publish privately to the org in package.json's zerobias.orgId (requires -PorgPublish=true)"
    dependsOn(publish)
}

if (isOrgPublish) {
    publish.configure { dependsOn(dataloaderOrgJob) }
} else {
    // whenReady, not doFirst: task dependencies run BEFORE a task's own
    // actions, so a doFirst check here would fire only after `publish` had
    // already pushed the artifact to the public catalog.
    gradle.taskGraph.whenReady {
        if (hasTask(publishOrg.get())) {
            throw GradleException(
                "publishOrg requires -PorgPublish=true — the flag is read at configuration time.\n" +
                "  Run `zbb publishOrg`, or `./gradlew publishOrg -PorgPublish=true`.\n" +
                "Refusing to continue: without it this would run a normal public catalog publish."
            )
        }
    }
}

// Ordering:
//   bump → commit → publish (stage) → promote → tag → push → release event
// commit runs BEFORE the actual publish so the npm tarball's git HEAD
// matches the version it claims. Matches the zb.monorepo-publish ordering.
listOf("publishNpm", "publishImage", "publishSdk", "publishHubSdk").forEach { taskName ->
    tasks.named(taskName) { mustRunAfter(commitVersion) }
}
tagVersion.configure { mustRunAfter(commitVersion) }
pushVersion.configure { mustRunAfter(tagVersion) }
pushTag.configure { mustRunAfter(tagVersion) }
publishReleaseEvent.configure { mustRunAfter(pushVersion, pushTag) }

// ────────────────────────────────────────────────────────────
// Metadata sync — utility task (not in default build chain)
// Syncs package.json version/name/desc into api.yml.
// Run manually or add to publish chain.
// ────────────────────────────────────────────────────────────
val syncMeta by tasks.registering {
    group = "lifecycle"
    description = "Sync package.json metadata into api.yml info block"
    doLast {
        com.zerobias.buildtools.module.MetadataSyncer.sync(project.projectDir)
    }
}

// ────────────────────────────────────────────────────────────
// Environment bridge: export resolved properties as env vars
// to all Exec and JavaExec child processes
// ────────────────────────────────────────────────────────────
val envExports = mapOf(
    "pgHost" to "PGHOST",
    "pgPort" to "PGPORT",
    "pgUser" to "PGUSER",
    "pgPassword" to "PGPASSWORD",
    "pgDatabase" to "PGDATABASE",
    "awsRegion" to "AWS_DEFAULT_REGION",
    "npmToken" to "NPM_TOKEN",
    "writeToken" to "WRITE_TOKEN",
    "zbToken" to "ZB_TOKEN",
    "zbApiKey" to "ZB_API_KEY",
    "dispatchToken" to "DISPATCH_TOKEN",
    "username" to "GITHUB_USERNAME",
    "dockerRegistry" to "DOCKER_REGISTRY",
    "logLevel" to "LOG_LEVEL",
    "vaultAddr" to "VAULT_ADDR"
)

tasks.withType<Exec>().configureEach {
    doFirst {
        envExports.forEach { (prop, envVar) ->
            val value = project.findProperty(prop)?.toString()
            if (value != null) {
                environment(envVar, propertyResolver.resolve(value))
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    doFirst {
        envExports.forEach { (prop, envVar) ->
            val value = project.findProperty(prop)?.toString()
            if (value != null) {
                environment(envVar, propertyResolver.resolve(value))
            }
        }
    }
}

// ────────────────────────────────────────────────────────────
// TTY display event wiring
//
// Hook doFirst on every zb.base / zb.typescript task that should appear
// in the display. Each hook calls emitStart(projectPath, taskName) which
// writes a task_start event to .zbb-gradle/events.jsonl. Task finish
// events are automatically emitted by the BuildEventsListener subscribed
// above.
//
// The same per-task stdout/stderr log capture used in zb.monorepo-base
// is applied here too, so per-task logs live at .zbb-gradle/logs/
// regardless of which plugin wired the task.
// ────────────────────────────────────────────────────────────
val zbbBasePhaseTaskNames = setOf(
    // Install — surfaced as a step so users see "install running" instead
    // of a silent pause while npm churns through 500+ packages on cold
    // node_modules. NpmTask extends Exec, so the per-task log capture
    // (below) also tees output to the file + terminal.
    "npmInstallModule", "npmInstallCollectorbot",
    // Validation + build phase
    "validate", "validateSpec", "validateConnector",
    "lint", "lintExec",
    "generate", "generateApi", "generateServerApi", "generateServerEntry",
    "assembleSpec", "bundleSpec", "dereferenceSpec", "generateCode",
    "compile", "compileExec", "compileServer",
    "transpile", "transpileExec",
    "buildHubSdk", "buildHubSdkExec",
    "buildOpenApiSdk",
    "buildImage", "buildImageExec",
    "buildArtifacts",
    // Test phase
    "test", "testUnit", "testUnitExec",
    "testIntegration", "testIntegrationExec",
    "testDirect", "testDirectExec",
    "testDocker", "testDockerExec",
    "testHub", "testHubExec",
    "testDataloader", "dataloaderExec",
    // Gate + stamp
    "gate", "gateCheck", "writeGateStamp",
)

gradle.taskGraph.whenReady {
    // Truncate gradle.log ONCE per build before any task writes.
    //
    // Skip when zbb is driving (ZBB_MONOREPO_EVENT_FILE set in env). zbb
    // already opens gradle.log in 'w' mode via Node's createWriteStream;
    // truncating here while Node has an open FD with non-zero position
    // causes a sparse-file zero-fill (Node's next pipe write goes at its
    // tracked position, leaving the gap as NULL bytes). See the matching
    // hook in zb.monorepo-build.gradle.kts for the full byte-by-byte
    // explanation.
    if (System.getenv("ZBB_MONOREPO_EVENT_FILE") == null) {
        val centralLog = rootProject.file("$ZBB_GRADLE_DIR/gradle.log")
        centralLog.parentFile.mkdirs()
        centralLog.writeText("")
    }

    val subprojectPath = if (project.path == ":") ":" else project.path
    val emitterProvider = zbbBaseEventEmitter
    zbbBaseLogsDir.mkdirs()

    for (taskName in zbbBasePhaseTaskNames) {
        val task = project.tasks.findByName(taskName) ?: continue
        val capturedProjectPath = subprojectPath
        val capturedTaskName = taskName

        task.usesService(emitterProvider)

        // Per-task log file path
        val safeName = subprojectPath.removePrefix(":").replace(":", "-")
            .ifEmpty { project.name }
        val logFile = zbbBaseLogsDir.resolve("$safeName-$taskName.log")

        // Tee stdout/stderr to the per-task log file AND the terminal
        // (System.out / System.err). The per-task file is what the TTY
        // display reads for inline failure replay; the terminal forwarding
        // ensures non-TTY runs (`zbb lint` from a pipe, CI, IDE) still
        // surface tool errors to the user. Without this, eslint/tsc errors
        // went silently to the file and the user saw "BUILD FAILED" with
        // no detail.
        //
        // Three task types need handling:
        //   1. Exec      — set standardOutput/errorOutput via BaseExecSpec
        //   2. NpxTask   — set execOverrides (gradle-node-plugin's ExecSpec
        //                  customization hook). NpxTask extends DefaultTask,
        //                  not Exec, so the BaseExecSpec cast doesn't apply.
        //   3. NpmTask   — same as NpxTask. Used for npmInstall*.
        //
        // Without the NpxTask/NpmTask branches, transpile/generateApi/
        // generateServerApi/etc. (all NpxTask) produced no per-task log
        // files at all — only the actual Exec tasks (lintExec, buildImageExec)
        // got captured.
        val centralLog = rootProject.file("$ZBB_GRADLE_DIR/gradle.log")

        fun openTeeStream(): Triple<java.io.OutputStream, java.io.OutputStream, java.io.OutputStream> {
            logFile.parentFile.mkdirs()
            centralLog.parentFile.mkdirs()
            // SynchronizedOutputStream wrap is critical: gradle reads stdout
            // and stderr from the spawned process on separate threads, both
            // of which call write() on the same underlying BufferedOutputStream.
            // Without synchronization, count++ races produce gaps of zero-
            // filled bytes (NULL) at random offsets in the log files.
            val perTask = com.zerobias.buildtools.util.SynchronizedOutputStream(
                logFile.outputStream()
            )
            val central = com.zerobias.buildtools.util.SynchronizedOutputStream(
                java.io.BufferedOutputStream(java.io.FileOutputStream(centralLog, /* append = */ true))
            )
            central.write("\n===== ${capturedProjectPath}:${capturedTaskName} =====\n".toByteArray())
            central.flush()
            val outTee = org.apache.tools.ant.util.TeeOutputStream(
                org.apache.tools.ant.util.TeeOutputStream(perTask, central),
                System.out,
            )
            val errTee = org.apache.tools.ant.util.TeeOutputStream(
                org.apache.tools.ant.util.TeeOutputStream(perTask, central),
                System.err,
            )
            // Return both tees AND the file/central streams so doLast can
            // close them. (Tees wrap them but don't manage their lifecycle
            // independently — closing the tee doesn't necessarily close
            // System.out, which we want to leave open.)
            return Triple(outTee, errTee, perTask)
        }

        // Write a `$ <cmd>` line at the top of the tee'd section so silent
        // tools (eslint/tsc passing with no output, npm scripts that exit
        // 0 with nothing on stdout) leave a breadcrumb behind. Without
        // this, gradle.log shows just `===== ...:lintExec =====` followed
        // by a blank line — gives the reader no idea what actually ran.
        fun writeCmdLine(out: java.io.OutputStream, line: String) {
            try {
                out.write("$ $line\n".toByteArray())
                out.flush()
            } catch (_: Exception) {}
        }

        when (task) {
            is Exec -> {
                val execTask: Exec = task
                var perTaskStream: java.io.OutputStream? = null
                execTask.doFirst {
                    val (outTee, errTee, perTask) = openTeeStream()
                    perTaskStream = perTask
                    writeCmdLine(outTee, execTask.commandLine.joinToString(" "))
                    @Suppress("DEPRECATION")
                    (execTask as org.gradle.process.BaseExecSpec).standardOutput = outTee
                    @Suppress("DEPRECATION")
                    (execTask as org.gradle.process.BaseExecSpec).errorOutput = errTee
                }
                execTask.doLast {
                    try { perTaskStream?.flush(); perTaskStream?.close() } catch (_: Exception) {}
                }
            }
            is com.github.gradle.node.npm.task.NpxTask -> {
                val npxTask: com.github.gradle.node.npm.task.NpxTask = task
                var perTaskStream: java.io.OutputStream? = null
                npxTask.doFirst {
                    val (outTee, errTee, perTask) = openTeeStream()
                    perTaskStream = perTask
                    val cmd = npxTask.command.orNull ?: ""
                    val args = npxTask.args.getOrElse(emptyList()).joinToString(" ")
                    writeCmdLine(outTee, "npx $cmd $args".trim())
                    npxTask.execOverrides {
                        standardOutput = outTee
                        errorOutput = errTee
                    }
                }
                npxTask.doLast {
                    try { perTaskStream?.flush(); perTaskStream?.close() } catch (_: Exception) {}
                }
            }
            is com.github.gradle.node.npm.task.NpmTask -> {
                val npmTask: com.github.gradle.node.npm.task.NpmTask = task
                var perTaskStream: java.io.OutputStream? = null
                npmTask.doFirst {
                    val (outTee, errTee, perTask) = openTeeStream()
                    perTaskStream = perTask
                    val args = npmTask.args.getOrElse(emptyList()).joinToString(" ")
                    writeCmdLine(outTee, "npm $args".trim())
                    npmTask.execOverrides {
                        standardOutput = outTee
                        errorOutput = errTee
                    }
                }
                npmTask.doLast {
                    try { perTaskStream?.flush(); perTaskStream?.close() } catch (_: Exception) {}
                }
            }
            is com.zerobias.buildtools.tasks.NeonDataloaderTask -> {
                // NeonDataloaderTask is a DefaultTask that runs the
                // `dataloader` CLI via ProcessBuilder internally, so the
                // Exec/NpxTask/NpmTask tee branches above don't apply. Its
                // captured output is written to `displayLogPath` (the per-
                // task log). Mirror that into the central gradle.log so the
                // build timeline isn't a one-line `===== lintExec =====`.
                val ndlTask = task
                ndlTask.doFirst {
                    try {
                        centralLog.parentFile.mkdirs()
                        java.io.FileOutputStream(centralLog, /* append = */ true).use {
                            it.write("\n===== ${capturedProjectPath}:${capturedTaskName} =====\n".toByteArray())
                        }
                    } catch (_: Exception) {}
                }
                ndlTask.doLast {
                    val perTaskFile = ndlTask.displayLogPath.orNull?.asFile
                    if (perTaskFile != null && perTaskFile.exists()) {
                        try {
                            java.io.FileOutputStream(centralLog, /* append = */ true).use {
                                it.write(perTaskFile.readBytes())
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        // Emit task_start via doFirst. doFirst PREPENDS the action so it
        // runs BEFORE any other doFirst hooks that were registered earlier.
        task.doFirst {
            emitterProvider.get().emitStart(capturedProjectPath, capturedTaskName)
        }
    }
}
