package com.zerobias.buildtools.module

import com.zerobias.buildtools.module.DocumentationRules.Kind
import com.zerobias.buildtools.module.DocumentationRules.Mode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class DocumentationRulesTest {

    @TempDir
    lateinit var dir: File

    private val profile = """
        type: object
        properties:
          apiToken: { type: string }
          url: { type: string }
          tokenType: { type: string }
        x-ui-hidden: [tokenType]
    """.trimIndent()

    private val parameters = """
        components:
          schemas:
            Parameters:
              type: object
              properties:
                orgs: { type: array }
                enterprise: { type: string }
    """.trimIndent()

    private fun write(path: String, text: String = "x") = File(dir, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun pkg(files: String?, documentation: String? = "USERGUIDE.md") = write(
        "package.json",
        """{ "name": "p", ${files?.let { "\"files\": $it," } ?: ""}
             "zerobias": { "package": "a.b.module" ${documentation?.let { ", \"documentation\": \"$it\"" } ?: ""} } }""",
    )

    private fun rules(kind: Kind = Kind.CONNECTOR) = DocumentationRules.checkPackage(dir, kind).map { it.rule }

    private fun goodConnector() {
        pkg("""["dist", "USERGUIDE.md", "resources/**"]""")
        write("connectionProfile.yml", profile)
        write("resources/a.png")
        write("USERGUIDE.md", "Set `apiToken` and `url`.\n\n![menu](resources/a.png)\n[guide](https://x.y/z) [top](#top)\n")
    }

    @Test
    fun `a published guide with resolved images and every field passes`() {
        goodConnector()
        assertEquals(listOf<String>(), rules())
    }

    @Test
    fun `missing documentation key and missing file are reported`() {
        goodConnector()
        pkg("""["dist"]""", documentation = null)
        // the unwired USERGUIDE.md is still checked: it and its image are unpublished
        assertEquals(listOf("documentation", "files", "files"), rules())
        pkg("""["dist"]""", documentation = "NOPE.md")
        assertEquals(listOf("documentation"), rules())
    }

    @Test
    fun `doc and linked image left out of files are reported`() {
        goodConnector()
        pkg("""["dist", "*.yml"]""")
        assertEquals(listOf("files", "files"), rules())
    }

    @Test
    fun `broken relative link and local img tag are reported, fenced code is ignored`() {
        goodConnector()
        write(
            "USERGUIDE.md",
            "`apiToken` `url`\n![x](resources/missing.png)\n<img src=./resources/a.png width=10>\n" +
                "```\n![ignored](nowhere.png)\n```\n",
        )
        assertEquals(listOf("link", "img-tag"), rules())
    }

    @Test
    fun `reference definitions and encoded paths resolve`() {
        goodConnector()
        write("resources/my file.png")
        write("USERGUIDE.md", "`apiToken` `url`\n![a][r]\n![b](resources/my%20file.png)\n\n[r]: resources/a.png\n")
        assertEquals(listOf<String>(), rules())
    }

    @Test
    fun `unmentioned connection field is reported, hidden ones are not`() {
        goodConnector()
        write("USERGUIDE.md", "Only the `apiToken` here.")
        val v = DocumentationRules.checkPackage(dir, Kind.CONNECTOR)
        assertEquals(listOf("coverage"), v.map { it.rule })
        assertTrue(v.single().message.contains("`url`"))
    }

    @Test
    fun `collectorbot parameters are checked`() {
        pkg("""["dist", "*.yml", "USERGUIDE.md"]""")
        write("parameters.yml", parameters)
        write("USERGUIDE.md", "`orgs` lists organizations.")
        val v = DocumentationRules.checkPackage(dir, Kind.COLLECTORBOT)
        assertEquals(listOf("coverage"), v.map { it.rule })
        assertTrue(v.single().message.contains("`enterprise`"))
    }

    @Test
    fun `isPacked follows npm files semantics`() {
        assertTrue(DocumentationRules.isPacked("anything", null))
        assertTrue(DocumentationRules.isPacked("README.md", listOf("dist")))
        assertTrue(DocumentationRules.isPacked("resources/a.png", listOf("resources")))
        assertTrue(DocumentationRules.isPacked("resources/a.png", listOf("resources/**")))
        assertTrue(DocumentationRules.isPacked("USERGUIDE.md", listOf("*.md")))
        assertFalse(DocumentationRules.isPacked("USERGUIDE.md", listOf("dist", "*.yml")))
        assertTrue(DocumentationRules.isPacked("resources/a.png", listOf("*.png")))
        assertFalse(DocumentationRules.isPacked("resources/a.png", listOf("dist/*.png")))
    }

    @Test
    fun `mode parsing`() {
        assertEquals(Mode.WARN, DocumentationRules.parseMode(null))
        assertEquals(Mode.ENFORCE, DocumentationRules.parseMode("enforce"))
        assertThrows(IllegalArgumentException::class.java) { DocumentationRules.parseMode("strict") }
    }
}
