package app.flit.share.harness.shell

/**
 * Semantic role of a span of shell text. [Tone.PLAIN] is never styled; every other
 * tone maps to one fixed 16-colour SGR prefix and one reset suffix.
 */
enum class Tone { PLAIN, MUTED, LABEL, VALUE, PROMPT, HEADING, SUCCESS, WARN, ERROR, SELECTED }

/**
 * Raw terminal signals. Detection stays a pure function: the launcher probes the
 * process and fills these fields in, so nothing in here reads the environment.
 *
 * [flitTty] is the launcher's own stdout TTY probe result (exported as FLIT_TTY).
 * [fd1Target] is the `/proc/self/fd/1` symlink target, or null when the probe is
 * unavailable. [consoleAttached] is recorded for diagnostics but is never
 * authoritative: a `System.console()` object alone must not turn color on.
 */
data class TermEnv(
    val flitTty: String?,
    val noColor: String?,
    val term: String?,
    val fd1Target: String?,
    val consoleAttached: Boolean,
)

/**
 * Resolved shell presentation. [colors] controls whether [render] emits SGR bytes;
 * [interactive] controls whether numbered selection and number-key entry are used.
 * A piped or redirected stdout resolves to [PLAIN], which keeps ordinary text
 * byte-identical but drops injected ISO control bytes rather than relaying them.
 */
data class Theme(val colors: Boolean, val interactive: Boolean) {
    companion object {
        /** Plain rendering: no ESC byte is emitted; printable text is unchanged. */
        val PLAIN: Theme = Theme(colors = false, interactive = false)

        private const val ESC = "\u001B"
        private val RESET = ESC + "[0m"

        // Foreground 30-37/90-97 and background 40-47 only: no 256-colour (38;5)
        // or truecolor (38;2) sequences. The trailing reset is always SGR 0.
        private val SGR: Map<Tone, Pair<String, String>> = mapOf(
            Tone.PLAIN to ("" to ""),
            Tone.MUTED to ("${ESC}[90m" to RESET),
            Tone.LABEL to ("${ESC}[36m" to RESET),
            Tone.VALUE to ("${ESC}[37m" to RESET),
            Tone.PROMPT to ("${ESC}[1;36m" to RESET),
            Tone.HEADING to ("${ESC}[1;34m" to RESET),
            Tone.SUCCESS to ("${ESC}[32m" to RESET),
            Tone.WARN to ("${ESC}[33m" to RESET),
            Tone.ERROR to ("${ESC}[31m" to RESET),
            Tone.SELECTED to ("${ESC}[30;46m" to RESET),
        )

        // Closed allowlist: TERM=dumb, unset, or anything unrecognised disables
        // color. Suffixes are listed explicitly; a made-up "*-256color" is not
        // allowed to pass by prefix.
        private val KNOWN_TERMS: Set<String> = setOf(
            "ansi", "cygwin", "alacritty", "alacritty-direct", "foot", "foot-direct",
            "wezterm", "konsole", "konsole-256color", "rxvt", "rxvt-unicode",
            "rxvt-unicode-256color", "st", "st-256color", "eterm-color",
            "linux", "vt100", "vt102", "vt220",
            "screen", "screen-256color", "screen.xterm-256color",
            "tmux", "tmux-256color", "tmux-direct",
            "xterm", "xterm-color", "xterm-256color", "xterm-direct",
        )

        /**
         * Fail-closed decision. With no FLIT_TTY signal and no usable fd1 probe,
         * the result is [PLAIN] even when a console object exists. A foreground
         * fd1 target grants interactivity; color additionally needs a non-empty
         * NO_COLOR gate and a known TERM. When FLIT_TTY is present it is
         * authoritative, including an explicit negative value.
         */
        fun decide(env: TermEnv): Theme {
            if (!hasTty(env)) return PLAIN
            val colors = env.noColor.isNullOrEmpty() && isKnownTerm(env.term)
            return Theme(colors = colors, interactive = true)
        }

        private fun hasTty(env: TermEnv): Boolean {
            val flag = env.flitTty
            if (flag != null) {
                return when (flag.trim().lowercase()) {
                    "", "0", "false", "no", "off" -> false
                    else -> true
                }
            }
            val target = env.fd1Target?.trim() ?: return false
            return target.startsWith("/dev/pts/") ||
                target.startsWith("/dev/tty") ||
                target == "/dev/console"
        }

        private fun isKnownTerm(term: String?): Boolean =
            term != null && term.lowercase() in KNOWN_TERMS
    }

    /**
     * Styles [text] for [tone] with one SGR prefix and a reset in colour mode.
     * With `colors == false`, no ESC byte is emitted: ISO control bytes in the
     * input are dropped so hostile text cannot inject terminal sequences, while
     * tab, newline and every printable character stay byte-identical.
     * With [Tone.PLAIN] or blank text, colour-mode rendering is the identity.
     */
    /** Scrub raw data first, then style. The only safe order for a themed sink. */
    fun renderSafe(tone: Tone, text: String, secrets: Collection<String>): String =
        render(tone, ShellRedact.scrub(text, secrets))

    fun render(tone: Tone, text: String): String {
        if (!colors) return withoutTerminalControls(text)
        if (tone == Tone.PLAIN || text.isEmpty()) return text
        val (open, close) = SGR[tone] ?: return text
        return open + text + close
    }
}

/**
 * Plain-mode output must never relay an injected ESC (or any other ISO control
 * byte). Tab and newline are kept so ordinary text is unaffected; if nothing is
 * removed the original string is returned unchanged.
 */
private fun withoutTerminalControls(text: String): String {
    if (text.isEmpty()) return text
    val kept = StringBuilder(text.length)
    var removed = false
    for (ch in text) {
        if (ch == '\t' || ch == '\n' || !ch.isISOControl()) {
            kept.append(ch)
        } else {
            removed = true
        }
    }
    return if (removed) kept.toString() else text
}
