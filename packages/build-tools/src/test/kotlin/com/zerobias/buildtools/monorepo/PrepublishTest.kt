package com.zerobias.buildtools.monorepo

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class PrepublishTest {

    // ── isValidPackageName ───────────────────────────────────────────

    @Test
    fun `isValidPackageName accepts unscoped packages`() {
        assertTrue(Prepublish.isValidPackageName("lodash"))
        assertTrue(Prepublish.isValidPackageName("react-dom"))
        assertTrue(Prepublish.isValidPackageName("foo.bar"))
        assertTrue(Prepublish.isValidPackageName("foo_bar"))
    }

    @Test
    fun `isValidPackageName accepts scoped packages`() {
        assertTrue(Prepublish.isValidPackageName("@scope/pkg"))
        assertTrue(Prepublish.isValidPackageName("@zerobias-com/util-core"))
        assertTrue(Prepublish.isValidPackageName("@types/node"))
    }

    @Test
    fun `isValidPackageName rejects invalid names`() {
        assertFalse(Prepublish.isValidPackageName(""))
        assertFalse(Prepublish.isValidPackageName(".rc"))
        assertFalse(Prepublish.isValidPackageName("-flag"))
        assertFalse(Prepublish.isValidPackageName("\$VAR"))
        assertFalse(Prepublish.isValidPackageName("foo;bar"))
        assertFalse(Prepublish.isValidPackageName("foo|bar"))
        assertFalse(Prepublish.isValidPackageName("@scope"))  // missing pkg
        assertFalse(Prepublish.isValidPackageName("@/pkg"))  // empty scope
        assertFalse(Prepublish.isValidPackageName("Foo"))  // uppercase
    }

    // ── scanImports ──────────────────────────────────────────────────

    @Test
    fun `scanImports extracts ES6 from clauses`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "src/index.ts").writeText("""
            import { foo } from 'lodash';
            import bar from '@scope/pkg';
            import { multi } from 'multi-line/sub';
        """.trimIndent())

        val imports = Prepublish.scanImports(pkg)
        assertTrue(imports.contains("lodash"))
        assertTrue(imports.contains("@scope/pkg"))
        assertTrue(imports.contains("multi-line"))
    }

    @Test
    fun `scanImports handles multi-line imports`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "src/a.ts").writeText("""
            import {
              one,
              two,
              three,
            } from '@multi/line-pkg';
        """.trimIndent())

        val imports = Prepublish.scanImports(pkg)
        assertTrue(imports.contains("@multi/line-pkg"))
    }

    @Test
    fun `scanImports extracts CommonJS require`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "src/legacy.js").writeText("""
            const fs = require('fs');
            const { x } = require('@scope/legacy-pkg');
            const helper = require('helper-pkg/sub/path');
        """.trimIndent())

        val imports = Prepublish.scanImports(pkg)
        assertTrue(imports.contains("fs"))
        assertTrue(imports.contains("@scope/legacy-pkg"))
        assertTrue(imports.contains("helper-pkg"))
    }

    @Test
    fun `scanImports extracts side-effect imports`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "src/init.ts").writeText("""
            import 'reflect-metadata';
            import '@scope/polyfills';
        """.trimIndent())

        val imports = Prepublish.scanImports(pkg)
        assertTrue(imports.contains("reflect-metadata"))
        assertTrue(imports.contains("@scope/polyfills"))
    }

    @Test
    fun `scanImports skips relative paths and node protocol`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "src/a.ts").writeText("""
            import { x } from './local-file';
            import { y } from '../sibling';
            import { readFileSync } from 'node:fs';
            import http from 'node:http';
            import { real } from 'real-pkg';
        """.trimIndent())

        val imports = Prepublish.scanImports(pkg)
        assertFalse(imports.contains("./local-file"))
        assertFalse(imports.contains("node:fs"))
        assertFalse(imports.contains("node:http"))
        assertTrue(imports.contains("real-pkg"))
    }

    @Test
    fun `scanImports skips test directories`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "test").mkdirs()
        File(pkg, "src/index.ts").writeText("import { x } from 'real-dep';")
        File(pkg, "test/index.test.ts").writeText("import { y } from 'test-only-dep';")

        val imports = Prepublish.scanImports(pkg)
        assertTrue(imports.contains("real-dep"))
        assertFalse(imports.contains("test-only-dep")) {
            "test/ should be skipped per IMPORT_SKIP_DIRS"
        }
    }

    // ── scanShellScripts ─────────────────────────────────────────────

    @Test
    fun `scanShellScripts finds packages in node_modules paths`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "scripts").mkdirs()
        File(pkg, "scripts/run.sh").writeText("""
            #!/bin/bash
            node node_modules/@zerobias-com/util-tool/bin/cli
            node node_modules/lodash/index.js
        """.trimIndent())

        val deps = Prepublish.scanShellScripts(pkg)
        assertTrue(deps.contains("@zerobias-com/util-tool"))
        assertTrue(deps.contains("lodash"))
    }

    @Test
    fun `scanShellScripts finds variable-based paths`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "scripts").mkdirs()
        File(pkg, "scripts/run.sh").writeText("""
            #!/bin/bash
            EXEC=${'$'}{NODE_MODULES_DIR}/@zerobias-com/hydra-schema-principal/bin/loader
            EXEC2=${'$'}NODE_MODULES_DIR/@zerobias-org/some-pkg/bin/cli
        """.trimIndent())

        val deps = Prepublish.scanShellScripts(pkg)
        assertTrue(deps.contains("@zerobias-com/hydra-schema-principal"))
        assertTrue(deps.contains("@zerobias-org/some-pkg"))
    }

    @Test
    fun `scanShellScripts finds standalone scoped names`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "scripts").mkdirs()
        // Note: regex consumes trailing whitespace, so two scoped pkgs with only
        // a single space between them only match the first. Use separate lines or
        // double-spacing to find both. This matches the JS regex behavior exactly.
        File(pkg, "scripts/loader.sh").writeText("""
            SCHEMAS="@zerobias-com/hydra-schema-principal
            @zerobias-com/hydra-schema-resource"
            echo @scope/foo
            echo @scope/bar
        """.trimIndent())

        val deps = Prepublish.scanShellScripts(pkg)
        assertTrue(deps.contains("@zerobias-com/hydra-schema-principal")) { "principal missing from $deps" }
        assertTrue(deps.contains("@zerobias-com/hydra-schema-resource")) { "resource missing from $deps" }
        assertTrue(deps.contains("@scope/foo")) { "foo missing from $deps" }
        assertTrue(deps.contains("@scope/bar")) { "bar missing from $deps" }
    }

    @Test
    fun `scanShellScripts finds npx invocations`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "scripts").mkdirs()
        File(pkg, "scripts/build.sh").writeText("""
            #!/bin/bash
            npx tsx build.ts
            npx @zerobias-com/codegen-tool generate
        """.trimIndent())

        val deps = Prepublish.scanShellScripts(pkg)
        assertTrue(deps.contains("tsx"))
        assertTrue(deps.contains("@zerobias-com/codegen-tool"))
    }

    @Test
    fun `scanShellScripts only scans src scripts and root sh files`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "scripts").mkdirs()
        File(pkg, "other-dir").mkdirs()
        File(pkg, "src/in-src.sh").writeText("node node_modules/in-src-pkg/x")
        File(pkg, "scripts/in-scripts.sh").writeText("node node_modules/in-scripts-pkg/x")
        File(pkg, "root-level.sh").writeText("node node_modules/root-pkg/x")
        File(pkg, "other-dir/excluded.sh").writeText("node node_modules/other-dir-pkg/x")

        val deps = Prepublish.scanShellScripts(pkg)
        assertTrue(deps.contains("in-src-pkg"))
        assertTrue(deps.contains("in-scripts-pkg"))
        assertTrue(deps.contains("root-pkg"))
        assertFalse(deps.contains("other-dir-pkg")) { "other-dir should NOT be scanned" }
    }

    // ── extractScriptDependencies ────────────────────────────────────

    @Test
    fun `extractScriptDependencies finds npx with scoped pkg`() {
        val scripts = mapOf(
            "build" to "npx @zerobias-com/codegen run",
            "lint" to "npx eslint --fix .",
        )
        val binMap = mapOf("eslint" to "eslint")
        val deps = Prepublish.extractScriptDependencies(scripts, binMap)
        assertTrue(deps.contains("@zerobias-com/codegen"))
        assertTrue(deps.contains("eslint"))
    }

    @Test
    fun `extractScriptDependencies finds bin commands via binMap`() {
        val scripts = mapOf(
            "test" to "mocha --recursive test/",
            "tsc" to "tsc -b",
        )
        val binMap = mapOf("mocha" to "mocha", "tsc" to "typescript")
        val deps = Prepublish.extractScriptDependencies(scripts, binMap)
        assertTrue(deps.contains("mocha"))
        assertTrue(deps.contains("typescript")) { "tsc should resolve to typescript via binMap" }
    }

    @Test
    fun `extractScriptDependencies finds node_modules bin paths`() {
        val scripts = mapOf("clean" to "node_modules/.bin/rimraf dist/")
        val binMap = mapOf("rimraf" to "rimraf")
        val deps = Prepublish.extractScriptDependencies(scripts, binMap)
        assertTrue(deps.contains("rimraf"))
    }

    @Test
    fun `extractScriptDependencies handles node --import`() {
        val scripts = mapOf("test" to "node --import tsx/esm test/foo.test.ts")
        val deps = Prepublish.extractScriptDependencies(scripts, emptyMap())
        assertTrue(deps.contains("tsx"))
    }

    // ── scanYamlFiles ────────────────────────────────────────────────

    @Test
    fun `scanYamlFiles finds extends array form`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, ".spectral.yaml").writeText("""
            extends:
              - "@stoplight/spectral-rules"
              - "@zerobias-com/spectral-config"
            rules:
              foo: warn
        """.trimIndent())

        val deps = Prepublish.scanYamlFiles(pkg)
        assertTrue(deps.contains("@stoplight/spectral-rules"))
        assertTrue(deps.contains("@zerobias-com/spectral-config"))
    }

    @Test
    fun `scanYamlFiles skips built-in references with colon`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, ".spectral.yaml").writeText("""
            extends:
              - "spectral:oas"
              - "@real/pkg"
        """.trimIndent())

        val deps = Prepublish.scanYamlFiles(pkg)
        assertFalse(deps.contains("spectral")) { "spectral:oas is a built-in" }
        assertTrue(deps.contains("@real/pkg"))
    }

    // ── discoverBinMap ───────────────────────────────────────────────

    @Test
    fun `discoverBinMap reads single-string bin field`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val nm = File(root, "node_modules/some-tool")
        nm.mkdirs()
        File(nm, "package.json").writeText("""
            {"name": "some-tool", "bin": "./bin/cli.js"}
        """.trimIndent())

        val binMap = Prepublish.discoverBinMap(root)
        assertEquals("some-tool", binMap["some-tool"])
    }

    @Test
    fun `discoverBinMap reads object bin field with multiple commands`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val nm = File(root, "node_modules/multi-tool")
        nm.mkdirs()
        File(nm, "package.json").writeText("""
            {
              "name": "multi-tool",
              "bin": {
                "cmd-a": "./bin/a.js",
                "cmd-b": "./bin/b.js"
              }
            }
        """.trimIndent())

        val binMap = Prepublish.discoverBinMap(root)
        assertEquals("multi-tool", binMap["cmd-a"])
        assertEquals("multi-tool", binMap["cmd-b"])
    }

    @Test
    fun `discoverBinMap handles scoped packages`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val nm = File(root, "node_modules/@scope/scoped-tool")
        nm.mkdirs()
        File(nm, "package.json").writeText("""
            {"name": "@scope/scoped-tool", "bin": "./cli.js"}
        """.trimIndent())

        val binMap = Prepublish.discoverBinMap(root)
        // Scoped: command name is the part after the slash (without the scope)
        assertEquals("@scope/scoped-tool", binMap["scoped-tool"])
    }

    // ── resolve() with publishConfig.directory (ng-packagr layout) ───────

    @Test
    fun `resolve writes to targetDir for ng-packagr layout`(@TempDir tmp: Path) {
        val root = tmp.toFile()

        // Root package.json with workspaces and the dep our package imports
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib"],
              "dependencies": { "lodash": "^4.17.21" },
              "devDependencies": {}
            }
        """.trimIndent())

        // Service package: source at packages/lib/src, published artifact at packages/lib/dist
        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText("""
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "publishConfig": { "directory": "dist" },
              "dependencies": {}
            }
        """.trimIndent())
        File(pkgDir, "src/index.ts").writeText("""
            import _ from 'lodash';
            export const x = _.identity(1);
        """.trimIndent())

        // Pre-existing dist/package.json (as ng-packagr would have generated)
        val distDir = File(pkgDir, "dist")
        distDir.mkdirs()
        File(distDir, "package.json").writeText("""
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "main": "index.js",
              "dependencies": {}
            }
        """.trimIndent())

        val targetDir = distDir
        val result = Prepublish.resolve(
            pkgDir, root,
            Prepublish.Options(targetDir = targetDir),
        )

        // Resolved deps written to dist/package.json, not source package.json
        assertEquals(distDir.resolve("package.json").absolutePath, result.outputPath.absolutePath)
        assertEquals("^4.17.21", result.dependencies["lodash"])

        // Source package.json should remain untouched
        val sourcePkgContent = File(pkgDir, "package.json").readText()
        assertTrue(sourcePkgContent.contains("\"dependencies\": {}"),
            "Source package.json should not have been mutated")

        // No backup created on the source side
        assertFalse(File(pkgDir, "package.json.prepublish-backup").exists(),
            "Source package.json.prepublish-backup should not exist when targetDir is set")

        // dist/package.json should keep its `main` field (merged, not overwritten)
        val mapper = com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
        @Suppress("UNCHECKED_CAST")
        val distPkg = mapper.readValue(distDir.resolve("package.json"), Map::class.java) as Map<String, Any?>
        assertEquals("index.js", distPkg["main"], "main field from existing dist/package.json should be preserved")
        @Suppress("UNCHECKED_CAST")
        val distDeps = distPkg["dependencies"] as? Map<String, Any?> ?: emptyMap()
        assertEquals("^4.17.21", distDeps["lodash"], "resolved dep should appear in dist/package.json")
    }

    // ── peers and test files ─────────────────────────────────────────

    private fun angularLikeWorkspace(root: File, pkgJson: String, distPkgJson: String? = null): File {
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib"],
              "dependencies": { "@test/client": "^2.0.0", "lodash": "^4.17.21" },
              "devDependencies": { "@angular/material": "~21.2.14", "vitest": "^4.1.0", "ts-md5": "^2.0.0" }
            }
        """.trimIndent())
        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText(pkgJson.trimIndent())
        File(pkgDir, "src/dialog.ts").writeText("""
            import { MatDialog } from '@angular/material/dialog';
            import { Client } from '@test/client';
            import _ from 'lodash';
        """.trimIndent())
        File(pkgDir, "src/dialog.spec.ts").writeText("""
            import { describe, it } from 'vitest';
            import _ from 'lodash';
        """.trimIndent())
        if (distPkgJson != null) {
            File(pkgDir, "dist").mkdirs()
            File(pkgDir, "dist/package.json").writeText(distPkgJson.trimIndent())
        }
        return pkgDir
    }

    @Test
    fun `scanImports skips spec and test files, scanTestImports reads them`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "src").mkdirs()
        File(pkg, "src/a.ts").writeText("import x from 'runtime-pkg';")
        File(pkg, "src/a.spec.ts").writeText("import { it } from 'vitest';")
        File(pkg, "src/b.test.mjs").writeText("import { test } from 'jest-thing';")

        assertEquals(setOf("runtime-pkg"), Prepublish.scanImports(pkg))
        assertEquals(setOf("vitest", "jest-thing"), Prepublish.scanTestImports(pkg))
    }

    @Test
    fun `resolve keeps a package's own peers out of dependencies`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "dependencies": { "@test/client": "^2.0.0" },
              "peerDependencies": { "@angular/material": "^21.0.0", "ts-md5": "^2.0.0" },
              "peerDependenciesMeta": { "ts-md5": { "optional": true } }
            }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertEquals(setOf("@test/client", "lodash"), result.dependencies.keys)
        assertTrue("@angular/material" in result.excludedDeps)
    }

    @Test
    fun `resolve leaves test-only imports out and reports them`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {} }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertFalse("vitest" in result.dependencies, "a spec-only import is not a runtime dependency")
        assertEquals("^4.17.21", result.dependencies["lodash"], "an import in both spec and source stays")
        assertTrue("vitest" in result.excludedDeps)
        assertFalse("lodash" in result.excludedDeps)
    }

    @Test
    fun `resolve reads peers from the ng-packagr target package json too`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "publishConfig": { "directory": "dist" }, "dependencies": {} }
        """, distPkgJson = """
            { "name": "@test/lib", "version": "1.0.0", "peerDependencies": { "@angular/material": "^21.0.0" }, "dependencies": { "tslib": "^2.3.0" } }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(targetDir = File(pkgDir, "dist")))

        assertFalse("@angular/material" in result.dependencies)
        val mapper = com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
        @Suppress("UNCHECKED_CAST")
        val written = mapper.readValue(File(pkgDir, "dist/package.json"), Map::class.java) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val writtenDeps = written["dependencies"] as Map<String, Any?>
        assertFalse("@angular/material" in writtenDeps, "the peer is not copied into dependencies")
        assertTrue(written.containsKey("peerDependencies"), "the peer section is kept")
        assertEquals("~21.2.14", result.gateDependencies["@angular/material"], "the write path reports it for the gate too")
    }

    @Test
    fun `a workspace peer's own dependencies stay out too`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib", "packages/sdk"],
              "dependencies": { "axios": "^1.0.0" }
            }
        """.trimIndent())
        val sdkDir = File(root, "packages/sdk").apply { mkdirs() }
        File(sdkDir, "package.json").writeText("""
            { "name": "@test/sdk", "version": "2.0.0", "dependencies": { "axios": "^1.0.0" } }
        """.trimIndent())
        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText("""
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {}, "peerDependencies": { "@test/sdk": "^2.0.0" } }
        """.trimIndent())
        File(pkgDir, "src/index.ts").writeText("import { Api } from '@test/sdk';")

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertEquals(emptySet<String>(), result.dependencies.keys)
        assertTrue("@test/sdk" in result.excludedDeps)
        assertTrue("axios" in result.excludedDeps, "what the JS script would add by expanding the peer is reported")
        assertEquals(mapOf("@test/sdk" to "2.0.0", "axios" to "^1.0.0"), result.gateDependencies)
        assertEquals(
            mapOf("axios" to "^1.0.0"),
            Prepublish.resolveRootDeps(pkgDir, root),
            "the gate snapshot keeps what the peer pulls in; the workspace version is not a root dep",
        )
    }

    @Test
    fun `resolve keeps optionalDependencies out of dependencies`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {}, "optionalDependencies": { "lodash": "^4.17.21" } }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertFalse("lodash" in result.dependencies)
        assertTrue("lodash" in result.excludedDeps)
    }

    @Test
    fun `a dependency of the ng-packagr target package json is not dropped as a peer`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {}, "peerDependencies": { "lodash": "^4.0.0" } }
        """, distPkgJson = """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": { "lodash": "^4.17.21" } }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(targetDir = File(pkgDir, "dist")))

        assertEquals("^4.17.21", result.dependencies["lodash"])
    }

    @Test
    fun `scanImports skips test setup files`(@TempDir tmp: Path) {
        val pkg = tmp.toFile()
        File(pkg, "test-setup.ts").writeText("import 'zone-testing-thing';")
        File(pkg, "src").mkdirs()
        File(pkg, "src/setupTests.js").writeText("require('jest-dom-thing');")
        File(pkg, "src/test-setup-helpers.ts").writeText("import x from 'runtime-pkg';")
        File(pkg, "src/test.ts").writeText("import 'karma-thing';")
        File(pkg, "src/app.e2e-spec.ts").writeText("import { browser } from 'protractor';")
        File(pkg, "src/login.cy.ts").writeText("import 'cypress';")
        File(pkg, "src/button.stories.ts").writeText("import type { Meta } from '@storybook/angular';")
        File(pkg, "src/contest.ts").writeText("import y from 'other-runtime-pkg';")

        assertEquals(setOf("runtime-pkg", "other-runtime-pkg"), Prepublish.scanImports(pkg))
        assertEquals(
            setOf("zone-testing-thing", "jest-dom-thing", "karma-thing", "protractor", "cypress", "@storybook/angular"),
            Prepublish.scanTestImports(pkg),
        )
    }

    @Test
    fun `a name in both dependencies and peerDependencies stays a dependency`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "dependencies": { "@angular/material": "~21.2.14" },
              "peerDependencies": { "@angular/material": "^21.0.0" }
            }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertEquals("~21.2.14", result.dependencies["@angular/material"])
        assertFalse("@angular/material" in result.excludedDeps)
    }

    @Test
    fun `the gate snapshot keeps a package's peers and test-only imports`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = angularLikeWorkspace(root, """
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "dependencies": { "@test/client": "^2.0.0" },
              "peerDependencies": { "@angular/material": "^21.0.0", "ts-md5": "^2.0.0" },
              "peerDependenciesMeta": { "ts-md5": { "optional": true } }
            }
        """)
        val gated = mapOf(
            "@angular/material" to "~21.2.14",
            "@test/client" to "^2.0.0",
            "lodash" to "^4.17.21",
            "vitest" to "^4.1.0",
        )

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))
        val rootDeps = Prepublish.resolveRootDeps(pkgDir, root)

        assertEquals(setOf("@test/client", "lodash"), result.dependencies.keys)
        assertEquals(gated, result.gateDependencies)
        assertEquals(gated.keys.toList(), result.gateDependencies.keys.toList(), "sorted, like dependencies")
        assertEquals(gated, rootDeps, "a root bump of the peer or of vitest must still re-gate the package")
        assertEquals(gated.keys.toList(), rootDeps.keys.toList(), "the stamp keeps the order it has today")
    }

    @Test
    fun `Workspace exposes publishConfig directory on WorkspacePackage`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib", "packages/plain"]
            }
        """.trimIndent())

        val libDir = File(root, "packages/lib").apply { mkdirs() }
        File(libDir, "package.json").writeText("""
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "publishConfig": { "directory": "dist", "registry": "https://example.com/" }
            }
        """.trimIndent())

        val plainDir = File(root, "packages/plain").apply { mkdirs() }
        File(plainDir, "package.json").writeText("""
            {
              "name": "@test/plain",
              "version": "1.0.0",
              "publishConfig": { "registry": "https://example.com/" }
            }
        """.trimIndent())

        val packages = Workspace.discoverWorkspaces(root)
        assertEquals("dist", packages["@test/lib"]?.publishDirectory)
        assertEquals(null, packages["@test/plain"]?.publishDirectory,
            "publishDirectory should be null when publishConfig.directory is absent")
    }

    // ── override $-reference dereferencing ───────────────────────────

    @Test
    fun `resolve dereferences dollar-reference overrides against root deps`(@TempDir tmp: Path) {
        val root = tmp.toFile()

        // Root pins the version once and reuses it in overrides via `$name`.
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib"],
              "dependencies": { "@scope/types": "^2.0.4" },
              "devDependencies": {},
              "overrides": {
                "@scope/types": "${'$'}@scope/types",
                "lodash": "^4.17.21"
              }
            }
        """.trimIndent())

        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText("""
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "dependencies": {}
            }
        """.trimIndent())
        File(pkgDir, "src/index.ts").writeText("export const x = 1;")

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options())

        // The `$` reference becomes the concrete root version — the published
        // package.json has no direct dep for npm to resolve it against.
        assertEquals("^2.0.4", result.overrides["@scope/types"],
            "\$-reference should be replaced with the root's declared version")
        assertEquals("^4.17.21", result.overrides["lodash"],
            "literal overrides should pass through untouched")

        val written = File(pkgDir, "package.json").readText()
        assertFalse(written.contains("${'$'}@scope/types"),
            "written package.json must not contain an unresolvable \$-reference")
    }

    @Test
    fun `resolve drops dollar-reference overrides that root cannot satisfy`(@TempDir tmp: Path) {
        val root = tmp.toFile()

        // Override references a package the root does NOT declare.
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib"],
              "dependencies": {},
              "devDependencies": {},
              "overrides": { "@scope/missing": "${'$'}@scope/missing" }
            }
        """.trimIndent())

        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText("""
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "dependencies": {}
            }
        """.trimIndent())
        File(pkgDir, "src/index.ts").writeText("export const x = 1;")

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options())

        // Dropped rather than copied through: an unresolvable override fails
        // `npm publish` outright, omitting it only forgoes a pin.
        assertFalse(result.overrides.containsKey("@scope/missing"),
            "unresolvable \$-reference should be dropped, not copied verbatim")
    }

    @Test
    fun `resolveRootDeps keeps raw dollar-reference for gate stamp stability`(@TempDir tmp: Path) {
        val root = tmp.toFile()

        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib"],
              "dependencies": { "@scope/types": "^2.0.4" },
              "devDependencies": {},
              "overrides": { "@scope/types": "${'$'}@scope/types" }
            }
        """.trimIndent())

        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText("""
            {
              "name": "@test/lib",
              "version": "1.0.0",
              "dependencies": {}
            }
        """.trimIndent())
        File(pkgDir, "src/index.ts").writeText("export const x = 1;")

        val rootDeps = Prepublish.resolveRootDeps(pkgDir, root)

        // Stamps must keep recording the raw root value. Dereferencing here
        // would change every existing stamp's rootDeps snapshot and invalidate
        // the whole repo's gate stamps.
        assertEquals("\"${'$'}@scope/types\"", rootDeps["@scope/types"],
            "gate stamp snapshot should record the raw \$-reference")
    }

    // ── overrides ────────────────────────────────────────────────────

    /** A clients-like workspace: the root pins types-core-js and overrides it by reference, as clients' root does. */
    private fun overridesWorkspace(root: File, pkgJson: String): File {
        File(root, "package.json").writeText("""
            {
              "name": "@test/root",
              "private": true,
              "workspaces": ["packages/lib"],
              "dependencies": { "@zerobias-org/types-core-js": "2.0.4", "lodash": "^4.17.21", "express-openapi-validator": "^5.6.0" },
              "overrides": {
                "@zerobias-org/types-core-js": "${'$'}@zerobias-org/types-core-js",
                "axios": "1.19.0",
                "express-openapi-validator": { "js-yaml": "^5.2.2" }
              }
            }
        """.trimIndent())
        val pkgDir = File(root, "packages/lib")
        File(pkgDir, "src").mkdirs()
        File(pkgDir, "package.json").writeText(pkgJson.trimIndent())
        File(pkgDir, "src/index.ts").writeText("""
            import { UUID } from '@zerobias-org/types-core-js';
            import _ from 'lodash';
            import { middleware } from 'express-openapi-validator';
        """.trimIndent())
        return pkgDir
    }

    @Suppress("UNCHECKED_CAST")
    private fun readPackageJson(file: File): Map<String, Any?> =
        com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
            .readValue(file, Map::class.java) as Map<String, Any?>

    @Test
    fun `an override that conflicts with the package's own peer is not published, and the rest are`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = overridesWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {}, "peerDependencies": { "@zerobias-org/types-core-js": "^2.0.4" } }
        """)

        val result = Prepublish.resolve(pkgDir, root)

        val written = readPackageJson(File(pkgDir, "package.json"))
        @Suppress("UNCHECKED_CAST")
        val overrides = written["overrides"] as Map<String, Any?>
        assertFalse("@zerobias-org/types-core-js" in overrides, "npm refuses 2.0.4 against the peer's ^2.0.4 (EOVERRIDE)")
        assertEquals("1.19.0", overrides["axios"], "an override of a transitive dependency stays")
        assertEquals(mapOf("js-yaml" to "^5.2.2"), overrides["express-openapi-validator"], "a nested override without '.' stays")
        assertEquals(overrides, result.overrides)
        assertFalse("@zerobias-org/types-core-js" in (written["dependencies"] as Map<*, *>), "the peer stays out of dependencies")
    }

    @Test
    fun `an override that matches the package's own peer spec is published`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = overridesWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {}, "peerDependencies": { "@zerobias-org/types-core-js": "2.0.4" } }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertEquals("2.0.4", result.overrides["@zerobias-org/types-core-js"])
    }

    @Test
    fun `an override of a dependency resolved from the root is published as before`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = overridesWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {} }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertEquals("2.0.4", result.dependencies["@zerobias-org/types-core-js"])
        assertEquals("2.0.4", result.overrides["@zerobias-org/types-core-js"], "the dereferenced override matches the dependency")
        assertEquals(setOf("@zerobias-org/types-core-js", "axios", "express-openapi-validator"), result.overrides.keys)
    }

    @Test
    fun `a dry run reports the overrides a publish would write`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val pkgDir = overridesWorkspace(root, """
            { "name": "@test/lib", "version": "1.0.0", "dependencies": {}, "peerDependencies": { "@zerobias-org/types-core-js": "^2.0.4" } }
        """)

        val result = Prepublish.resolve(pkgDir, root, Prepublish.Options(dryRun = true))

        assertEquals(setOf("axios", "express-openapi-validator"), result.overrides.keys)
    }
}

