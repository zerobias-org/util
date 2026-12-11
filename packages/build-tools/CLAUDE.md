# Build Tools — Convention Plugins for Hub Modules

**NOTE:** For best results, run Claude Code from meta-repo root (`~/zerobias`) to ensure access to all platform context and cross-module documentation.

## Overview

This package provides Gradle convention plugins that orchestrate the full Hub Module build lifecycle — from OpenAPI validation through code generation, compilation, testing, Docker image building, and publishing. It replaces the previous mix of npm scripts, shell scripts, and CI-only logic with locally reproducible Gradle tasks.

**Package:** `com.zerobias:build-tools`
**Location:** `org/util/packages/build-tools/`
**Branch:** `module-sdlc` on `org/util`
**Consumed by:** `auditlogic/module-gradle/` via Gradle composite build

## Plugin Hierarchy

```
zb.base                          ← Lifecycle skeleton, versioning, env bridge
├── zb.typescript                ← npm, tsc, hub-generator, mocha, Docker
│   ├── zb.typescript-connector  ← Requires connectionProfile.yml
│   └── zb.typescript-agent      ← Forbids connectionProfile.yml
└── zb.java-http                 ← Maven, hub-generator java-http, Docker
```

A standard module's `build.gradle.kts` is 3 lines:

```kotlin
plugins {
    id("zb.typescript-connector")
}
```

## File Structure

```
build-tools/
├── build.gradle.kts                    # kotlin-dsl plugin, dependencies
├── settings.gradle.kts                 # rootProject.name = "build-tools"
├── CLAUDE.md                           # This file
└── src/main/kotlin/
    ├── com/zerobias/buildtools/
    │   ├── ZbExtension.kt       # Shared extension interface
    │   ├── PropertyResolver.kt         # {{driver.path}} value resolution
    │   └── VaultSecretsService.kt      # Gradle BuildService for Vault
    ├── zb.base.gradle.kts      # Base lifecycle + env bridge
    ├── zb.typescript.gradle.kts # TypeScript lifecycle
    ├── zb.typescript-connector.gradle.kts
    ├── zb.typescript-agent.gradle.kts
    └── zb.java-http.gradle.kts # Java HTTP lifecycle
```

## Key Components

### PropertyResolver (`com.zerobias.buildtools.PropertyResolver`)

Resolves `{{driver.path}}` references in property values from `gradle*.properties` files.

| Syntax | Driver | Behavior |
|--------|--------|----------|
| `localhost` | literal | Passthrough (no `{{}}`) |
| `{{env.HOME}}` | env | `System.getenv("HOME")` — fatal if missing |
| `{{vault.operations-kv/ci/github.readPackagesToken}}` | vault | VaultSecretsService lookup — last `.` separates path from field |

Unknown drivers throw `GradleException` (fail fast). Resolution is **lazy** — only happens inside `doFirst` blocks when tasks actually execute.

### VaultSecretsService (`com.zerobias.buildtools.VaultSecretsService`)

Gradle `BuildService` for Vault secret resolution.

- **Lazy connection:** Only contacts Vault when a `{{vault.*}}` property is actually needed by a running task
- **Auth precedence:** `VAULT_TOKEN` env var → `~/.vault-token` file → fatal error
- **Caching:** `ConcurrentHashMap` per secret path — each path fetched once per build
- **KV v2:** Engine version 2 configured, handles `/data/` prefix automatically
- **AutoCloseable:** Cache cleared on build completion

### ZbExtension

Extension registered as `zb` on every module project:

| Property | Type | Convention |
|----------|------|-----------|
| `vendor` | `Property<String>` | Auto-detected from parent directory name |
| `product` | `Property<String>` | Auto-detected from directory name |
| `hasConnectionProfile` | `Property<Boolean>` | `connectionProfile.yml` exists |
| `hasOpenApiSdk` | `Property<Boolean>` | `false` |
| `dockerImageName` | `Property<String>` | `{vendor}-{product}` |

### zb.base (Convention Plugin)

Base plugin applied by all module types. Provides:

**Lifecycle tasks** (all in `lifecycle` group):
```
validate → generate → compile → test → buildArtifacts → gate → publish
                                  ├── unitTest
                                  └── testDocker
                                buildArtifacts:
                                  ├── buildHubSdk
                                  ├── buildOpenApiSdk
                                  └── buildImage
                                publish:
                                  ├── publishNpm
                                  └── publishImage
```

**Version resolution:** Reads `package.json` base version, strips pre-release suffix, appends branch-based suffix:
- `main` → `1.2.3`
- `qa` → `1.2.3-rc.N`
- `dev` → `1.2.3-alpha.N`
- feature branches → `1.2.3-dev.N`

**Environment bridge:** `tasks.withType<Exec>().configureEach { doFirst { ... } }` exports resolved gradle properties as environment variables to all child processes (npm, tsc, docker, mvn). Property-to-env mappings:

| Gradle Property | Env Var |
|-----------------|---------|
| `pgHost` | `PGHOST` |
| `pgPort` | `PGPORT` |
| `npmToken` | `NPM_TOKEN` |
| `dockerRegistry` | `DOCKER_REGISTRY` |
| ... (14 total) | ... |

### Release notes (`util/ChangelogWriter.kt`)

A standard-mode release writes the package's `CHANGELOG.md` from conventional commits, into the same `chore(release)` commit as the version bump. Single-module repos do this in `commitVersion`, multi-module repos in the pre-matrix `versionStandardPackages`. It runs on main only: branch pre-releases make no commit, so they write nothing. The dataloader loads this file into the catalog, where the artifact page shows it.

- **Range:** from the previous release tag to HEAD, along main's first-parent line.
  - The previous tag is `<vendor>-<product>-v<previous version>`, fetched from origin when a local clone lacks it. Without it, the highest earlier tag of exactly that form is used.
  - A package zbb hasn't released yet starts at its lerna-era tag, `<npm name>@<version>`, so its notes continue where lerna's changelog stops.
  - A package with no release tag of either kind is on its first release, and its whole history is listed.
  - Each commit on that line that touched the package is one entry: a squash-merged PR, a GitHub merge commit (the PR title comes from its body), or a direct commit. A PR's own commits never show.
  - A merge that isn't a PR merge is opened up, and its commits are judged one by one.
  - Git narrows the history to the package's path, so the cost follows the package's own changes: all 660 org/product packages take about 30 seconds.
- **What counts:** only changes to the package's own files, relative to the Gradle root (which may be a subdirectory of the repository). These are ignored:
  - `gate-stamp.json` and lockfiles;
  - Markdown at the package root. Nested Markdown counts, because content packages keep content in it;
  - `test/`;
  - package.json edits that only change versions. A change that only moves dependency versions is a dependency update whatever its type says, listed only with `zb.changelog.dependencies=true`.
- **What is listed:**
  - `feat`, `fix`, `perf` and `revert`, plus breaking changes (`!` or `BREAKING CHANGE:`).
  - Left out: other types and non-conventional messages. The publish log names each one and why. Publish's own release commits are dropped silently.
  - A revert and its target in the same release cancel out, and reverting that revert (`Reapply "…"`) puts the change back.
  - When nothing is left there is no section, so versions without real changes have no entry.
- **Existing files:** the section goes above the first release already in the file, at whatever heading level. Lerna wrote minor and major releases as `# [x.y.z]`. A re-run replaces its own section.
- **Shipped in the package:** npm no longer packs a changelog by itself, and the catalog reads it from the published package. So `publishNpmExec` (zb.typescript, zb.typescript-collectorbot, zb.content, zb.npm-only) adds `CHANGELOG.md` to the `files` of the transient package.json right before `npm publish` and takes it out right after. The committed package.json is never changed, so gate stamps are unaffected.
- **Gate stamp:** a few packages cover `CHANGELOG.md` in their committed `files` (org/collectorbot's, through `*.md`), which makes it part of the stamp's source hash.
  - `commitVersion` writes and stages the notes before it refreshes the stamp.
  - `versionStandardPackages` updates a stamp that was current to the new `sourceHash`, using the module's `computeSourceHash` extra. A module whose stamp isn't current gets no notes, so notes can never turn a stamp the matrix would accept into one it refuses.
- **Never blocks a release:** any failure, including a `CHANGELOG.md` that can't be staged, puts the file back, logs a warning, and the release goes on without notes.
- **Switches** (root `gradle.properties` or `-P`): `zb.changelog=false` turns it off; `zb.changelog.dependencies=true` lists dependency updates.
- **Announcement:** `ReleaseAnnouncement.notesFor` sends a release's own section, capped at 20,000 characters, and nothing when the newest section belongs to another version.
- **Known limit:** a commit that lands on main while a single-module release is in flight ends up behind the release tag after `pushVersion` rebases. Neither the next publish's change detection nor its notes see it.

### Release events (`util/ReleaseAnnouncement.kt`)

`publishReleaseEvent` (zb.base) announces a standard-mode publish. Environments load a release when its event reaches them, so an event that is missing means the release is never loaded.

- **The event:** one per published package, sent to the event router Lambda through the `aws` CLI. It carries the published name and version, the package's `zerobias` block and its npm dist-tags. It is sent only when `AWS_REGION` is set and `aws` is on the PATH, which is the case in the publish workflow.
- **The packages file:** `/tmp/published-packages.json` lists what was published as `[{name, version, location}]`. The workflow's announcement step (org/devops `nx-actions/release-announcement`) reads it for its Slack message and sends a release event of its own for every package in it. `-Pzb.publishedPackagesFile=<path>` moves the file; the tests use that.
- **One event per release:** a package whose event zbb sent gets `"releaseEventSent": true` in the file, and the workflow's step skips it.
  - A package is marked only when the send succeeded and the dist-tags in the event name the published version (`namesVersion`). Environments decide what to load from the dist-tags, so an event with none, or with tags read before the registry caught up, loads nowhere.
  - Every other package stays unmarked, and the workflow's step announces it. A wrong mark would mean no event at all, so when in doubt a package is left unmarked.
- **Tests run a real `publish`.** `ChangelogReleaseFunctionalTest` gives its builds an environment of a few allowed variables and an empty home directory. Keep it that way: `publish` posts to Slack and calls AWS whenever its environment holds a webhook or credentials, and a developer's shell does.

### Published shrinkwraps (`util/NpmShrinkwrap.kt`)

A package's tarball can carry an `npm-shrinkwrap.json`. It pins the dependencies of whoever installs from inside the unpacked package, which is what the hub client and the dataloader do: `npm pack`, unpack, `npm ci`. The shrinkwrap is published without the registry URLs (`resolved`) its lockfile records, wherever npm installs the same without them.

- **Why:** npm downloads a locked dependency from its `resolved` URL and does not ask the installer's `.npmrc` about it. A URL on GitHub Packages fails for anyone outside the GitHub org, even though pkg.zerobias.org serves the same package. Without the URL npm looks `name@version` up in the registry the installer's `.npmrc` maps that scope to, and still checks the locked `integrity`.
- **What goes:** the `resolved` of an entry when all of these hold. `version` and `integrity` stay.
  - Every spec that asks for the package is a version or a range (`1.2.3`, `^1.2`, `>=1 <3`).
  - The entry has an `integrity`.
  - The URL is that package's own registry download: `<registry>/<name>/-/<file>`, or GitHub Packages' `/download/<name>/<version>/<hash>`.
  - The registry lists that version under the package's name, with the locked integrity (see the registry check below). URLs on registry.npmjs.org are not asked about.
- **What stays:**
  - **A package asked for by dist-tag (`"latest"`) or by tarball URL, anywhere in the tree.** npm accepts a locked entry for such a spec only while the entry has a URL (arborist `dep-valid.js`). Without one, `npm ci` asks the registry what the tag means today and stops with "package.json and npm-shrinkwrap.json are not in sync" once the tag has moved on. The publish log names these packages. Ask for them by version range and their URL goes too.
  - **An entry with no `integrity`.** npm checks what the installer's registry serves against it. Without one the URL is all that says which tarball was locked.
  - Any other http URL that is not the package's registry download. It may be the only place that tarball exists.
  - **A version the registry does not confirm.** A registry can still serve a version's tarball at its URL after the version has gone from the list npm resolves a name with. pkg.zerobias.org does for `@zerobias-org/util-connector@1.0.40`, which 7 collectorbot lockfiles on main lock (December 2026). Without the URL `npm ci` stops with `ETARGET No matching version found`.
  - git, `file:` and workspace-link entries, which are never touched.
- **Where the specs are read:** every `packages` entry of the lockfile, each entry's `requires` in a v1 lockfile, and the `package.json` next to the lockfile (its four dependency maps and its `overrides`). When neither a package.json nor a root `packages` entry says what the package asks for, every URL stays.
- **The registry check (`util/NpmRegistry.kt`):** before a URL goes, the publish runs `npm view <name>@<version> dist.integrity dist.shasum` in the package directory for each locked package not recorded on registry.npmjs.org, eight at a time. npm picks the registry and the token from its own config there, the one the publish itself uses. Anything but a clear yes keeps the URL: version not listed, other integrity, npm failing or not answering within 90 seconds. For the 60 published collectorbots (around 65 such versions each) it takes about 10 seconds, 22 at most, and about a minute for a tree of 370. The publish log names what stayed.
- **Against npm's `omit-lockfile-registry-resolved`:** the result is byte for byte what npm writes with that setting, except for the URLs listed under "What stays". npm drops those too, and two of them are what `npm ci` then fails on: a package asked for by dist-tag, and a version the registry no longer lists. `NpmShrinkwrapTest` holds npm's own output as fixtures, for lockfile v1, v2 and v3.
- **What counts as a version or range** is decided by a pattern narrower than node-semver (`asksForVersion`). Whatever it does not recognise keeps its URL. `fixtures/npm-shrinkwrap/dependency-specs.*.tsv` hold npm's own verdict (npm-package-arg) on every spec shape in 4,300 of our lockfiles and on 2,954 near misses; the test fails if the pattern takes for a range anything npm does not.
- **Where it happens:**
  - zb.typescript-collectorbot (`stageShrinkwrapForPublish`), zb.schema's TypeScript twin (`stageTsShrinkwrap`) and zb.typescript (`generateShrinkwrap`, only when `files` lists `npm-shrinkwrap.json`) write `package-lock.json` out as the shrinkwrap for the publish and delete it afterwards.
  - zb.content does the same for a package that has only a `package-lock.json`. A committed `npm-shrinkwrap.json` is rewritten inside `publishNpmExec`, after the gate and right before `npm publish`, and put back byte for byte right after, also when the publish fails. So the gate stamp's source hash only ever sees the committed file. It is rewritten only when npm will pack it (`isPacked`: package.json has no `files` list, or the list names it).
- **Never changed:** the working tree's `package-lock.json`, and a committed shrinkwrap outside the moment of `npm publish`. A dry run and an already-published version touch nothing.
- **Never blocks a release:** a lockfile that can't be parsed is published as it is, with a warning. When the registry can't be asked, the URLs it would have been asked about stay.
- **The installer needs a registry for every scope.** With the URLs gone, an `.npmrc` that maps no registry for a scope in the tree sends npm to registry.npmjs.org for it, which answers 404.
- **What it costs the installer.** For every entry without a URL npm first downloads that package's version index, which an install from URLs never does. A collectorbot has about 470 entries; that added 6 to 10 seconds to a 16 to 22 second install (December 2026). GitHub Packages serves these indexes whole and uncompressed (19 MB for `@auditmation/types-microsoft-js`, 0.1 MB from pkg.zerobias.org) and now and then resets the connection: 5 of 53 collectorbot installs failed on one with three running side by side, and 1 of 5 running alone.
- **The running hub client's npm config (`com/hub/image/client/runtime.npmrc`, `/root/.npmrc` in its image) has to map every scope to pkg.zerobias.org before it installs packages published this way.** Mapped to GitHub, as `@auditlogic`, `@auditmation` and `@zerobias-com` were in December 2026, it pays the index cost above. The image build keeps its own config on GitHub (`image/client/.npmrc`): it needs versions published moments earlier, and pkg.zerobias.org caches GitHub's version lists for 5 minutes. With every scope on pkg.zerobias.org, all 59 installable published collectorbots installed to the same tree as from their URLs, with no failed download.
- **The dataloader strips again at install time** (`dataloader/src/importer/lockfile.ts`), by a blunter rule: every http URL, those of dist-tag dependencies included. When `npm ci` then refuses the lockfile it falls back to its older install. The hub client has no such fallback, which is why the rule here is the careful one.
- **Tests:** `NpmShrinkwrapTest` for the rules and `NpmRegistryTest` for the registry check, against a stand-in npm. `ShrinkwrapPublishFunctionalTest` publishes through each of the four plugins to a registry inside the test, with the real npm, and opens the tarball. Three of its tests then install the published package the way the hub client does, from a second registry: a plain one, one with a dist-tag dependency whose tag has moved, and one with a version the registry no longer lists and another it serves with other bytes.

### zb.typescript

Extends base with Node.js/TypeScript lifecycle:

| Phase | Tasks | Tool |
|-------|-------|------|
| Generate | `generateFull`, `generateApi`, `generateTestClient` | NpxTask → hub-generator |
| Install | `npmInstallModule` | NpmTask (input/output tracked) |
| Compile | `transpile` | NpxTask → tsc (input/output tracked) |
| Test | `unitTestExec`, `testDockerExec` | NpxTask → mocha |
| Build | `buildHubSdkExec`, `buildImageExec` | NpxTask / Exec → docker |
| Publish | `publishNpmExec`, `publishImageExec` | NpmTask / Exec |

Node.js version managed by `gradle-node-plugin` (reads `nodeVersion` from `gradle.properties`).

### zb.typescript-connector / zb.typescript-agent

Thin wrappers over `zb.typescript`:
- **Connector:** Sets `hasConnectionProfile=true`, adds `validateConnector` requiring `connectionProfile.yml`
- **Agent:** Sets `hasConnectionProfile=false`, adds `validateAgent` forbidding `connectionProfile.yml`

### zb.java-http

Extends base with Maven/Java lifecycle:

| Phase | Task | Tool |
|-------|------|------|
| Validate | `validatePom` | Requires `java/pom.xml` |
| Generate | `generateJava` | Exec → npx hub-generator java-http |
| Compile | `mavenBuild` | Exec → `mvn package -DskipTests` |
| Test | `mavenTest` | Exec → `mvn test` |
| Build | `buildJavaImage` | Exec → docker build |
| Publish | `publishJavaImage` | Exec → docker push |

### zb.content — element content rules

`validateContent` runs `ElementContentRules` (`content/ElementContentRules.kt`) on every
package with an `elements/` directory (framework, standard, benchmark repos):

- `description` — plain text, no markdown/HTML/newlines, under 200 characters
- `background` — must be a string (long text belongs in `elements/<code>-background.md`)
- `links` — `Record<predicate, alias[]>` shape only; resolving an alias needs the live catalog

`deprecate: true` / `skip: true` elements are exempt. The consumer repo chooses the mode with
`zb.elementRules` in its root `gradle.properties`:

| `zb.elementRules` | Behaviour |
|---|---|
| `enforce` | any description/background violation **fails** (`FAIL_ENFORCED`); `links` shape problems only warn (`WARN_ADVISORY`). No exceptions list — a violating package is fixed, not recorded. |
| `warn` or unset | violations are reported, never fatal (`WARN_UNENFORCED`) — a green build says nothing about the content |

Consumers resolve build-tools at `1.+`, which is why enforcement is opt-in per repo rather
than a default. The content-side rules and the fix procedure are documented in the meta-repo
(`docs/ElementContentRules.md`).

### zb.typescript-connector / zb.typescript-collectorbot — documentation rules

`validateDocumentation` (part of `validate`) runs `DocumentationRules` (`module/DocumentationRules.kt`).
The catalog (dataloader `CatalogFiles`) and the "Connect to" KB generator both read the user doc from
the published tarball, and neither complains when it is missing: the doc falls back to README.md, and a
linked file that wasn't published only logs a warning. The check flags:

- `zerobias.documentation` not set, or naming a file that doesn't exist. When it isn't set, an unwired
  `USERGUIDE.md` is still checked, so the report lists everything the fix needs
- the doc, or a file it links to, not covered by package.json `files` (npm gitignore-style matching)
- a relative markdown link or image that doesn't resolve
- a local `<img src>` tag: the dataloader rewrites and uploads markdown links only
- a `connectionProfile.yml` field (minus `x-ui-hidden`) or a `parameters.yml` parameter the doc never
  names. `$ref`'d profiles aren't resolved

Mode: `zb.docRules` in the root `gradle.properties`, `warn` (default) or `enforce`, the same opt-in as
`zb.elementRules`.

## Dependencies

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.github.node-gradle:gradle-node-plugin:7.0.1")
    implementation("io.github.jopenlibs:vault-java-driver:6.2.0")
}
```

## Build Commands

build-tools is a standalone Gradle build (`settings.gradle.kts` →
`rootProject.name = "build-tools"`) with its own wrapper. The util root
build (`includeBuild` + `pluginManagement`) resolves the plugins from
`mavenLocal` first, so after editing any `.gradle.kts` / Kotlin source you
must republish to Maven local for consumers to pick up the change.

```bash
# From packages/build-tools
./gradlew publishToMavenLocal   # compile + publish plugins to ~/.m2 (run after every edit)
./gradlew compileKotlin         # compile only (fast sanity check, no publish)
```

## Adding a New Convention Plugin

1. Create `zb.{name}.gradle.kts` in `src/main/kotlin/`
2. Apply parent plugin: `id("zb.base")` or `id("zb.typescript")`
3. Register phase-specific tasks and wire into lifecycle tasks via `dependsOn`
4. Access extension: `val zb = extensions.getByType<ZbExtension>()`
5. Access shared values: `val npmDistTag: String = extra["npmDistTag"] as String`
6. Rebuild: `./gradlew build` from module-gradle

## Adding a New Property to Environment Bridge

1. Add the property to `gradle.properties` in module-gradle
2. Add the mapping in `zb.base.gradle.kts` → `envExports` map
3. For vault-resolved values, use `{{vault.mount/path.field}}` syntax in `gradle-ci.properties`

## Related Documentation

- **[auditlogic/module-gradle/CLAUDE.md](../../../auditlogic/module-gradle/CLAUDE.md)** — Consumer of these plugins
- **[Root CLAUDE.md](../../../CLAUDE.md)** — Platform overview
- **[module_sdlc/PLAN.md](../../../projects/module_sdlc/PLAN.md)** — Implementation plan
- **[module_sdlc/GRADLE_SKETCH.md](../../../projects/module_sdlc/GRADLE_SKETCH.md)** — Original design sketch
- **[module_sdlc/JVM_TOOL_ROI_ANALYSIS.md](../../../projects/module_sdlc/JVM_TOOL_ROI_ANALYSIS.md)** — PropertyResolver and Vault design
