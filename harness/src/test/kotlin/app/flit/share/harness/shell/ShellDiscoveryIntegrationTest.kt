package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** PURE composition of the W2 discovery seams; no sockets, no device, no clock. */
class ShellDiscoveryIntegrationTest {

    @Test
    fun `commands register find peers use and info with deterministic aliases`() {
        val specs = ShellDiscoveryCommands.commands()
        assertEquals(listOf("peers", "find", "use", "info"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Discovery" })
        assertEquals(setOf("scan"), specs.first { it.name == "find" }.aliases)
        assertEquals(setOf("select"), specs.first { it.name == "use" }.aliases)
    }

    @Test
    fun `plain discovery output carries no secret version or escape`() {
        val out = mutableListOf<String>()
        val theme = Theme.PLAIN
        out += theme.render(Tone.VALUE, "peer fp=abcdef0123456789")
        out += theme.render(Tone.WARN, "no peers found")
        val text = out.joinToString("\n")
        assertFalse(text.contains('\u001B'))
        assertFalse(text.contains("0.3.1"))
        assertFalse(text.contains("v0.3"))
        assertEquals(2, out.size)
    }
}
