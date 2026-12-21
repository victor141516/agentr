package com.agentr.secrets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SecretTextTest {
    private val key = "sk-abc/123+XYZ=secret"
    private val hider = SecretText.Hider(mapOf("API_KEY" to key))

    @Test fun referencesAndNames() {
        assertEquals(listOf("API_KEY", "B2"), SecretText.refs("a {{secret:API_KEY}} {{secret:B2}} {{secret:API_KEY}} {{secret:no}}"))
        assertEquals("x $key {{secret:OTHER}}", SecretText.resolve("x {{secret:API_KEY}} {{secret:OTHER}}") { if (it == "API_KEY") key else null })
        assertTrue(SecretText.validName("API_KEY"))
        listOf("", "A", "api", "1A", "A B", "A".repeat(41)).forEach { assertFalse(it, SecretText.validName(it)) }
        assertTrue(SecretText.refs(SecretText.defuse("{{secret:API_KEY}}")).isEmpty())
    }

    @Test fun hidesTheValueAndItsEncodings() {
        assertEquals("key={{secret:API_KEY}}!", hider.hide("key=$key!"))
        val b64 = Base64.getEncoder()
        listOf(
            java.net.URLEncoder.encode(key, "UTF-8"),
            b64.encodeToString(key.toByteArray()),
            b64.encodeToString("user:$key".toByteArray()),
            b64.encodeToString("me:$key\n".toByteArray()),
            b64.encodeToString("a:b:$key and more".toByteArray()),
            Base64.getUrlEncoder().encodeToString("x$key".toByteArray()),
            key.replace("/", "\\/"),
        ).forEach { t -> assertTrue("$t -> ${hider.hide(t)}", hider.hide("<$t>").contains("[secret API_KEY, encoded]")) }
        assertEquals("nothing here", hider.hide("nothing here"))
    }

    @Test fun shortValuesAreNotLookedFor() {
        val pin = SecretText.Hider(mapOf("PIN" to "1234"))
        assertTrue(pin.isEmpty)
        assertEquals("in 1234 days", pin.hide("in 1234 days"))
    }

    @Test fun linesOfAPrivateKey() {
        val h = SecretText.Hider(mapOf("SSH" to "-----BEGIN KEY-----\nabcdefghijklmnopqrstuvwxyz\n0123456789012345678901234\n-----END KEY-----"))
        val out = h.hide("line: 0123456789012345678901234\r\n-----BEGIN KEY-----")
        assertFalse(out.contains("0123456789"))
        assertTrue(out.contains("-----BEGIN KEY-----"))
    }

    @Test fun streamCatchesAValueSplitAnywhere() {
        val text = "start $key middle $key"
        for (size in 1..text.length) {
            val s = SecretText.StreamHider(hider)
            val out = text.chunked(size).joinToString("") { s.next(it) } + s.end()
            assertEquals("chunks of $size", "start {{secret:API_KEY}} middle {{secret:API_KEY}}", out)
        }
    }

    /** Runs the prepared command in a real shell, as ShellJobs does: definitions by standard input. */
    private fun sh(command: String, value: String): String {
        val ready = SecretText.shellCommand(command)!!
        assertFalse(ready.contains(value))
        val p = ProcessBuilder("sh", "-c", "eval \"\$(cat)\"; exec sh -c \"\$1\"", "x", ready).redirectErrorStream(true).start()
        p.outputStream.use { it.write(SecretText.shellExports(mapOf("KEY" to value)).toByteArray()) }
        return p.inputStream.bufferedReader().readText()
    }

    @Test fun shellGetsTheExactValueInAnyQuotes() {
        val nasty = "a'b\"c \$HOME `id` \\ * ; {x}\nsecond"
        assertEquals("[$nasty]", sh("printf '[%s]' {{secret:KEY}}", nasty))
        assertEquals("[k: $nasty]", sh("printf '[%s]' \"k: {{secret:KEY}}\"", nasty))
        assertEquals("[k: $nasty.]", sh("printf '[%s]' 'k: {{secret:KEY}}.'", nasty))
        assertEquals("[$nasty][$nasty]", sh("printf '[%s]' \"it\\\"s\" >/dev/null; # don't\nprintf '[%s]' {{secret:KEY}} '{{secret:KEY}}'", nasty))
    }

    @Test fun hereDocumentsAreRefused() {
        assertNull(SecretText.shellCommand("cat <<EOF\n{{secret:KEY}}\nEOF"))
        assertEquals("cat <<< \"\${AGENTR_SECRET_KEY}\"", SecretText.shellCommand("cat <<< {{secret:KEY}}"))
        assertEquals("cat <<EOF\nhi\nEOF", SecretText.shellCommand("cat <<EOF\nhi\nEOF"))
    }
}
