package app.flit.share.harness.shell

/**
 * A bounded, dependency-free shell line lexer for the interactive CLI.
 *
 * The grammar is deliberately small and finite. It splits on unquoted blanks,
 * honours single and double quotes, and lets a backslash escape the next
 * character outside quotes and inside double quotes. It performs **no**
 * expansion, pipe interpretation or globbing: `$`, `|`, `*` and friends are
 * ordinary characters and never change meaning.
 *
 * Bounds and fixed outcomes: a line longer than [MAX_LINE_LENGTH], a line with
 * an unterminated quote, and a line ending in a dangling escape are all
 * rejected with `emptyList()`. Blank input and a leading-`#` comment are also
 * `emptyList()`. No input throws and no input can make the scanner loop without
 * advancing, so every call is terminal.
 */
object ShellLine {

    /** Hard cap on accepted input length. Longer lines are rejected wholesale. */
    const val MAX_LINE_LENGTH: Int = 4096

    /**
     * Turn one input line into argument tokens.
     *
     * - blank / whitespace-only and leading-`#` comment lines -> `emptyList()`
     * - single quotes: every character inside is literal (no escapes)
     * - double quotes: `\"`, `\\`, `\$` (and `\X` generally) yield `X` literally
     * - outside quotes: `\X` yields `X` literally, so `\ ` is an escaped blank
     * - adjacent quoted and bare segments concatenate into one token
     * - empty quoted segments (`''`, `""`) still produce an empty token
     * - `$`, `|`, `*`, `?`, `[` etc. are never expanded or reinterpreted
     * - over-long, unterminated-quote or trailing-escape input -> `emptyList()`
     */
    fun tokenize(line: String): List<String> {
        if (line.length > MAX_LINE_LENGTH) return emptyList()

        val n = line.length
        var i = 0
        while (i < n && isSeparator(line[i])) i++
        if (i == n) return emptyList()
        if (line[i] == '#') return emptyList()

        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var tokenStarted = false
        var quote: Char? = null

        while (i < n) {
            val c = line[i]
            when {
                quote == null -> when {
                    isSeparator(c) -> {
                        if (tokenStarted) {
                            tokens.add(current.toString())
                            current.setLength(0)
                            tokenStarted = false
                        }
                        i++
                    }
                    c == '\\' -> {
                        if (i + 1 >= n) return emptyList()
                        current.append(line[i + 1])
                        tokenStarted = true
                        i += 2
                    }
                    c == '\'' || c == '"' -> {
                        quote = c
                        tokenStarted = true
                        i++
                    }
                    else -> {
                        current.append(c)
                        tokenStarted = true
                        i++
                    }
                }
                quote == '\'' -> {
                    // Single quotes are fully literal: a backslash has no power
                    // here and only a matching quote ends the segment.
                    if (c == '\'') {
                        quote = null
                        i++
                    } else {
                        current.append(c)
                        i++
                    }
                }
                else -> when {
                    c == '"' -> {
                        quote = null
                        i++
                    }
                    c == '\\' -> {
                        if (i + 1 >= n) return emptyList()
                        current.append(line[i + 1])
                        i += 2
                    }
                    else -> {
                        current.append(c)
                        i++
                    }
                }
            }
        }

        if (quote != null) return emptyList()
        if (tokenStarted) tokens.add(current.toString())
        return tokens
    }

    private fun isSeparator(c: Char): Boolean = c == ' ' || c == '\t'
}
