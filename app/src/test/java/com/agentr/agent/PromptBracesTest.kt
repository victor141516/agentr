package com.agentr.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Literal double braces in the instructions must survive the template engine, which takes them for tags. */
class PromptBracesTest {
    private fun render(name: String) = PromptTemplates.render(name, mapOf("open" to "{{", "safePlan" to true)) {
        File("src/main/assets/prompt/$it.md").readText()
    }

    @Test fun safeModeKeepsItsExamples() {
        val text = render("safe_mode")
        listOf("{{box:ID}}", "{{name}}", "{{remitente}}", "{{asunto}}").forEach { assertTrue("missing $it", text.contains(it)) }
        assertFalse(text.contains("safePlan"))
    }

    @Test fun secretsKeepTheReference() {
        assertFalse(render("secrets").contains("{{open}}"))
        assertTrue(render("secrets").contains("{{secret:NAME}}"))
        assertTrue(render("secrets").contains("{{secret:OPENAI_API_KEY}}"))
    }
}
