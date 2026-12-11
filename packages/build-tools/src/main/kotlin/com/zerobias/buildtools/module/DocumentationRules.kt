package com.zerobias.buildtools.module

import com.fasterxml.jackson.databind.ObjectMapper
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.URLDecoder
import java.nio.file.FileSystems
import java.nio.file.Paths

/**
 * Checks that a connector or collectorbot package ships the user documentation
 * the catalog shows. The dataloader (`CatalogFiles`) reads `zerobias.documentation`
 * from the published tarball (falling back to README.md, the developer doc) and
 * uploads the files its markdown links point at. It cannot tell when the doc or
 * those files were left out of `files`: the doc silently falls back, and a missing
 * linked file only logs a warning. The "Connect to" KB generator reads the same
 * tarball. Since the gradle migration most `files` lists drop USERGUIDE.md and
 * resources/, so this check exists.
 *
 * Flags:
 *  1. `zerobias.documentation` missing, or naming a file that doesn't exist
 *  2. the doc, or a file it links to, not covered by package.json `files`
 *  3. a relative markdown link or image that doesn't resolve
 *  4. a local `<img src>` tag: the dataloader rewrites markdown links only
 *  5. a connectionProfile.yml field (connectors) or a parameters.yml parameter
 *     (collectorbots) the doc never mentions
 *
 * Mode: `zb.docRules` in the repo's root gradle.properties, `warn` (default) or
 * `enforce`. Warn stays the default because consumers resolve build-tools as `1.+`.
 */
object DocumentationRules {

    const val MODE_PROPERTY = "zb.docRules"

    enum class Kind { CONNECTOR, COLLECTORBOT }
    enum class Mode { WARN, ENFORCE }

    data class Violation(val rule: String, val message: String) {
        override fun toString() = "[$rule] $message"
    }

    @JvmStatic
    fun parseMode(value: Any?): Mode = when (value?.toString()?.trim()?.lowercase()) {
        null, "", "warn" -> Mode.WARN
        "enforce" -> Mode.ENFORCE
        else -> throw IllegalArgumentException("$MODE_PROPERTY must be 'enforce' or 'warn' (got '$value')")
    }

    private val FENCE = Regex("(?ms)^\\s*(```|~~~).*?^\\s*\\1")
    private val INLINE_LINK = Regex("!?\\[[^\\]]*]\\(\\s*<?([^)\\s>]+)>?(?:\\s+\"[^\"]*\")?\\s*\\)")
    private val REF_DEF = Regex("(?m)^\\s{0,3}\\[[^\\]]+]:\\s*<?(\\S+?)>?(?:\\s+.*)?$")
    private val IMG_TAG = Regex("<img\\b[^>]*\\bsrc\\s*=\\s*[\"']?([^\"'\\s>]+)", RegexOption.IGNORE_CASE)
    private val EXTERNAL = Regex("^(?:[a-z][a-z0-9+.-]*:|//|#|/)", RegexOption.IGNORE_CASE)

    /** Runs the check for a gate task: logs a pass, warns in warn mode, throws in enforce mode. */
    fun runFor(project: Project, kind: Kind) {
        val violations = checkPackage(project.projectDir, kind)
        if (violations.isEmpty()) {
            project.logger.lifecycle("[doc-rules] ${project.path}: documentation checks passed")
            return
        }
        val listing = violations.joinToString("") { "\n  $it" }
        if (parseMode(project.rootProject.findProperty(MODE_PROPERTY)) == Mode.ENFORCE) {
            throw GradleException("[doc-rules] ${project.path}: ${violations.size} documentation problem(s)$listing")
        }
        project.logger.warn("[doc-rules] ${project.path}: ${violations.size} documentation problem(s), not enforced (set $MODE_PROPERTY=enforce in gradle.properties)$listing")
    }

    fun checkPackage(dir: File, kind: Kind): List<Violation> {
        val pkgFile = File(dir, "package.json")
        if (!pkgFile.isFile) return listOf(Violation("documentation", "package.json not found"))
        val pkg = ObjectMapper().readTree(pkgFile)
        val files = pkg.get("files")?.takeIf { it.isArray }?.map { it.asText() }

        val out = mutableListOf<Violation>()
        val root = dir.absoluteFile.normalize()
        var docPath = pkg.path("zerobias").path("documentation").asText("").trim()
        if (docPath.isEmpty()) {
            out += Violation("documentation", "package.json zerobias.documentation is not set; the catalog falls back to README.md (the developer doc)")
            // Still check an unwired USERGUIDE.md, so the report shows everything the fix needs.
            if (!File(root, "USERGUIDE.md").isFile) return out
            docPath = "USERGUIDE.md"
        }
        val doc = File(root, docPath).normalize()
        if (!doc.isFile) return out + Violation("documentation", "zerobias.documentation names $docPath, which does not exist")

        if (!isPacked(doc.relativeTo(root).invariantSeparatorsPath, files)) out += Violation("files", "$docPath is not in package.json files, so it is not published")

        val raw = doc.readText()
        val text = raw.replace(FENCE, "")
        val docDir = doc.parentFile
        val targets = (INLINE_LINK.findAll(text) + REF_DEF.findAll(text)).map { it.groupValues[1] }
            .filterNot { EXTERNAL.containsMatchIn(it) }
            .map { URLDecoder.decode(it.substringBefore('#').substringBefore('?').replace("+", "%2B"), Charsets.UTF_8) }
            .filter { it.isNotEmpty() }
            .distinct()
        for (target in targets) {
            val resolved = File(docDir, target).normalize()
            val rel = resolved.relativeTo(root).invariantSeparatorsPath
            when {
                !resolved.exists() -> out += Violation("link", "$docPath links to $target, which does not exist")
                rel.startsWith("..") -> out += Violation("link", "$docPath links to $target, outside the package")
                !isPacked(rel, files) -> out += Violation("files", "$docPath links to $rel, which is not in package.json files")
            }
        }
        IMG_TAG.findAll(text).map { it.groupValues[1] }.filterNot { EXTERNAL.containsMatchIn(it) }.distinct().forEach {
            out += Violation("img-tag", "$docPath uses <img src=\"$it\">; use ![alt]($it): the dataloader only uploads markdown links")
        }

        val fields = when (kind) {
            Kind.CONNECTOR -> connectionProfileFields(File(dir, "connectionProfile.yml"))
            Kind.COLLECTORBOT -> parameterNames(File(dir, "parameters.yml"))
        }
        val source = if (kind == Kind.CONNECTOR) "connectionProfile.yml field" else "parameters.yml parameter"
        fields.filterNot { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(raw) }.forEach {
            out += Violation("coverage", "$docPath does not mention the $source `$it`")
        }
        return out
    }

    /**
     * Whether `npm pack` would include [rel]. No `files` → everything. npm also
     * always packs package.json, README* and LICENSE*. A `files` entry names a
     * file, a directory (everything below it) or a glob.
     */
    fun isPacked(rel: String, files: List<String>?): Boolean {
        if (files == null) return true
        if (!rel.contains('/') && Regex("(?i)^(package\\.json|readme(\\..*)?|license(\\..*)?|licence(\\..*)?)$").matches(rel)) return true
        val path = Paths.get(rel)
        return files.any { raw ->
            val p = raw.trim().removePrefix("./").trimEnd('/')
            if (p.isEmpty() || p.startsWith("!")) return@any false
            // gitignore rules: a pattern without a slash matches at any depth
            val globs = if ('/' in p) listOf(p, "$p/**") else listOf(p, "$p/**", "**/$p", "**/$p/**")
            rel == p || rel.startsWith("$p/") ||
                globs.any { FileSystems.getDefault().getPathMatcher("glob:$it").matches(path) }
        }
    }

    /** User-facing connection fields: top-level and allOf `properties`, minus x-ui-hidden. */
    fun connectionProfileFields(file: File): List<String> {
        if (!file.isFile) return emptyList()
        @Suppress("UNCHECKED_CAST")
        val spec = Yaml().load<Any?>(file.readText()) as? Map<String, Any?> ?: return emptyList()
        // shortcut: `$ref`'d profiles (shared OAuth/basic profiles) are not resolved, so their fields go unchecked; resolve them if those profiles start needing docs.
        val parts = listOf(spec) + ((spec["allOf"] as? List<*>)?.filterIsInstance<Map<String, Any?>>() ?: emptyList())
        val hidden = parts.flatMap { (it["x-ui-hidden"] as? List<*>)?.map(Any?::toString) ?: emptyList() }.toSet()
        return parts.flatMap { (it["properties"] as? Map<*, *>)?.keys?.map(Any?::toString) ?: emptyList() }
            .distinct().filterNot { it in hidden }
    }

    /** Top-level properties of `components.schemas.Parameters`. */
    fun parameterNames(file: File): List<String> {
        if (!file.isFile) return emptyList()
        val spec = Yaml().load<Any?>(file.readText()) as? Map<*, *> ?: return emptyList()
        val params = ((spec["components"] as? Map<*, *>)?.get("schemas") as? Map<*, *>)?.get("Parameters") as? Map<*, *>
        return (params?.get("properties") as? Map<*, *>)?.keys?.map(Any?::toString) ?: emptyList()
    }
}
