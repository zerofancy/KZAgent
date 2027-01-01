package com.kzagent.kagent.tools

internal enum class RedirectionKind {
    INPUT,
    OUTPUT,
}

internal data class ShellRedirection(
    val kind: RedirectionKind,
    val target: String,
    val operator: String,
)

internal data class ShellSegment(
    val raw: String,
    val tokens: List<String>,
    val envAssignments: List<Pair<String, String>>,
    val executable: String?,
    val args: List<String>,
    val redirections: List<ShellRedirection>,
    val pipedFromPrevious: Boolean,
)

internal data class ParsedShellCommand(
    val segments: List<ShellSegment>,
    val embeddedCommands: List<ParsedShellCommand> = emptyList(),
    val hasUnclosedSyntax: Boolean = false,
) {
    /** Flattens this command and all nested command substitutions in execution order. */
    fun allSegments(): List<ShellSegment> = buildList {
        addAll(segments)
        for (embedded in embeddedCommands) {
            addAll(embedded.allSegments())
        }
    }
}

/**
 * Lightweight, cross-platform shell lexer and compound-command splitter.
 *
 * Splits compound commands (`&&`, `||`, `;`, `|`, newlines) while respecting quotes,
 * escapes, redirections (`2>&1`, `>/dev/null`, `>> file`), leading env assignments,
 * harmless wrappers (`env`, `time`, `timeout`, `nohup`, `nice`), and recursively extracts
 * command substitutions (`$(...)` and backticks) so guardrails evaluate every subcommand
 * instead of blindly flagging shell composition as high-risk.
 */
internal object ShellCommandParser {
    private const val MAX_NESTING_DEPTH = 4
    private val ENV_ASSIGNMENT_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_]*=.*$""")
    private val SHELL_ESCAPE_TARGETS = setOf(
        ' ', '\t', ';', '&', '|', '<', '>', '(', ')', '\'', '"', '`', '$', '\\', '\n', '\r',
    )

    fun parse(command: String): ParsedShellCommand = parseInternal(command, depth = 0)

    private fun parseInternal(command: String, depth: Int): ParsedShellCommand {
        val segments = mutableListOf<ShellSegment>()
        val embedded = mutableListOf<ParsedShellCommand>()
        var unclosed = false

        var currentTokens = mutableListOf<RawToken>()
        val currentRaw = StringBuilder()
        var pipedFromPrevious = false

        fun flushSegment(nextPiped: Boolean) {
            val rawText = currentRaw.toString().trim()
            if (currentTokens.isNotEmpty()) {
                segments += buildSegment(rawText, currentTokens, pipedFromPrevious)
                currentTokens = mutableListOf()
            }
            currentRaw.clear()
            pipedFromPrevious = nextPiped
        }

        val currentWord = StringBuilder()
        var hasWord = false

        fun flushWord() {
            if (hasWord) {
                currentTokens += RawToken.Word(currentWord.toString())
                currentWord.clear()
                hasWord = false
            }
        }

        var i = 0
        val len = command.length
        while (i < len) {
            val ch = command[i]
            when {
                ch == '\r' || ch == '\n' -> {
                    flushWord()
                    flushSegment(nextPiped = false)
                    i++
                }

                ch == ' ' || ch == '\t' -> {
                    flushWord()
                    currentRaw.append(ch)
                    i++
                }

                ch == '#' && !hasWord && currentTokens.isEmpty() -> {
                    // Comment line in a multi-line script; skip to end of line.
                    while (i < len && command[i] != '\n' && command[i] != '\r') i++
                }

                ch == '\'' -> {
                    hasWord = true
                    currentRaw.append(ch)
                    i++
                    val closed = consumeSingleQuoted(command, i, currentWord, currentRaw)
                    if (closed < 0) {
                        unclosed = true
                        i = len
                    } else {
                        i = closed
                    }
                }

                ch == '"' -> {
                    hasWord = true
                    currentRaw.append(ch)
                    i++
                    val (nextIdx, closedOk) = consumeDoubleQuoted(
                        command = command,
                        start = i,
                        depth = depth,
                        wordOut = currentWord,
                        rawOut = currentRaw,
                        embeddedOut = embedded,
                    )
                    if (!closedOk) unclosed = true
                    i = nextIdx
                }

                ch == '\\' -> {
                    if (i + 1 < len && command[i + 1] == '\n') {
                        // Line continuation
                        i += 2
                    } else if (i + 1 < len && command[i + 1] == '\r' && i + 2 < len && command[i + 2] == '\n') {
                        i += 3
                    } else if (i + 1 < len && command[i + 1] in SHELL_ESCAPE_TARGETS) {
                        hasWord = true
                        currentWord.append(command[i + 1])
                        currentRaw.append(ch).append(command[i + 1])
                        i += 2
                    } else {
                        // Preserve Windows path backslashes such as .\gradlew.bat or src\main
                        hasWord = true
                        currentWord.append(ch)
                        currentRaw.append(ch)
                        i++
                    }
                }

                ch == '$' && i + 1 < len && command[i + 1] == '(' -> {
                    hasWord = true
                    val (subBody, nextIdx, closedOk) = extractDollarSubstitution(command, i + 2)
                    if (!closedOk) unclosed = true
                    val full = command.substring(i, nextIdx)
                    currentWord.append(full)
                    currentRaw.append(full)
                    if (depth < MAX_NESTING_DEPTH && subBody.isNotBlank()) {
                        embedded += parseInternal(subBody, depth + 1)
                    }
                    i = nextIdx
                }

                ch == '`' -> {
                    hasWord = true
                    val (subBody, nextIdx, closedOk) = extractBacktickSubstitution(command, i + 1)
                    if (!closedOk) unclosed = true
                    val full = command.substring(i, nextIdx)
                    currentWord.append(full)
                    currentRaw.append(full)
                    if (depth < MAX_NESTING_DEPTH && subBody.isNotBlank()) {
                        embedded += parseInternal(subBody, depth + 1)
                    }
                    i = nextIdx
                }

                ch == ';' -> {
                    flushWord()
                    flushSegment(nextPiped = false)
                    i++
                }

                ch == '|' -> {
                    flushWord()
                    if (i + 1 < len && command[i + 1] == '|') {
                        flushSegment(nextPiped = false)
                        i += 2
                    } else {
                        flushSegment(nextPiped = true)
                        i++
                    }
                }

                ch == '&' -> {
                    if (i + 1 < len && command[i + 1] == '&') {
                        flushWord()
                        flushSegment(nextPiped = false)
                        i += 2
                    } else if (i + 1 < len && command[i + 1] == '>') {
                        flushWord()
                        val op = if (i + 2 < len && command[i + 2] == '>') "&>>" else "&>"
                        currentTokens += RawToken.Redir(RedirectionKind.OUTPUT, op)
                        currentRaw.append(op)
                        i += op.length
                    } else {
                        flushWord()
                        flushSegment(nextPiped = false)
                        i++
                    }
                }

                ch == '>' || ch == '<' -> {
                    // Check if the just-accumulated word is a bare file descriptor number (e.g. `2>` or `1>&2`).
                    val fdPrefix = if (hasWord && currentWord.length == 1 && currentWord[0].isDigit()) {
                        val fd = currentWord.toString()
                        currentWord.clear()
                        hasWord = false
                        fd
                    } else {
                        flushWord()
                        ""
                    }
                    val (op, kind, nextIdx, inlineTarget) = readRedirectionOperator(command, i, fdPrefix)
                    currentTokens += RawToken.Redir(kind, op)
                    if (inlineTarget != null) {
                        currentTokens += RawToken.Word(inlineTarget)
                    }
                    currentRaw.append(command.substring(i, nextIdx))
                    i = nextIdx
                }

                else -> {
                    hasWord = true
                    currentWord.append(ch)
                    currentRaw.append(ch)
                    i++
                }
            }
        }
        flushWord()
        flushSegment(nextPiped = false)

        return ParsedShellCommand(
            segments = segments,
            embeddedCommands = embedded,
            hasUnclosedSyntax = unclosed,
        )
    }

    private fun consumeSingleQuoted(
        command: String,
        start: Int,
        wordOut: StringBuilder,
        rawOut: StringBuilder,
    ): Int {
        var i = start
        while (i < command.length) {
            val ch = command[i]
            rawOut.append(ch)
            if (ch == '\'') return i + 1
            wordOut.append(ch)
            i++
        }
        return -1
    }

    private fun consumeDoubleQuoted(
        command: String,
        start: Int,
        depth: Int,
        wordOut: StringBuilder,
        rawOut: StringBuilder,
        embeddedOut: MutableList<ParsedShellCommand>,
    ): Pair<Int, Boolean> {
        var i = start
        val len = command.length
        while (i < len) {
            val ch = command[i]
            when {
                ch == '"' -> {
                    rawOut.append(ch)
                    return (i + 1) to true
                }

                ch == '\\' && i + 1 < len && command[i + 1] in charArrayOf('"', '\\', '$', '`') -> {
                    wordOut.append(command[i + 1])
                    rawOut.append(ch).append(command[i + 1])
                    i += 2
                }

                ch == '$' && i + 1 < len && command[i + 1] == '(' -> {
                    val (subBody, nextIdx, closedOk) = extractDollarSubstitution(command, i + 2)
                    val full = command.substring(i, nextIdx)
                    wordOut.append(full)
                    rawOut.append(full)
                    if (depth < MAX_NESTING_DEPTH && subBody.isNotBlank()) {
                        embeddedOut += parseInternal(subBody, depth + 1)
                    }
                    if (!closedOk) return nextIdx to false
                    i = nextIdx
                }

                ch == '`' -> {
                    val (subBody, nextIdx, closedOk) = extractBacktickSubstitution(command, i + 1)
                    val full = command.substring(i, nextIdx)
                    wordOut.append(full)
                    rawOut.append(full)
                    if (depth < MAX_NESTING_DEPTH && subBody.isNotBlank()) {
                        embeddedOut += parseInternal(subBody, depth + 1)
                    }
                    if (!closedOk) return nextIdx to false
                    i = nextIdx
                }

                else -> {
                    wordOut.append(ch)
                    rawOut.append(ch)
                    i++
                }
            }
        }
        return len to false
    }

    private fun extractDollarSubstitution(command: String, bodyStart: Int): Triple<String, Int, Boolean> {
        var i = bodyStart
        var depth = 1
        var inSingle = false
        var inDouble = false
        while (i < command.length) {
            val ch = command[i]
            when {
                inSingle -> if (ch == '\'') inSingle = false
                inDouble -> when {
                    ch == '\\' && i + 1 < command.length -> i++
                    ch == '"' -> inDouble = false
                }
                ch == '\\' && i + 1 < command.length -> i++
                ch == '\'' -> inSingle = true
                ch == '"' -> inDouble = true
                ch == '(' -> depth++
                ch == ')' -> {
                    depth--
                    if (depth == 0) {
                        return Triple(command.substring(bodyStart, i), i + 1, true)
                    }
                }
            }
            i++
        }
        return Triple(command.substring(bodyStart), command.length, false)
    }

    private fun extractBacktickSubstitution(command: String, bodyStart: Int): Triple<String, Int, Boolean> {
        var i = bodyStart
        while (i < command.length) {
            val ch = command[i]
            if (ch == '\\' && i + 1 < command.length) {
                i += 2
                continue
            }
            if (ch == '`') {
                return Triple(command.substring(bodyStart, i), i + 1, true)
            }
            i++
        }
        return Triple(command.substring(bodyStart), command.length, false)
    }

    private data class RedirMatch(
        val op: String,
        val kind: RedirectionKind,
        val nextIdx: Int,
        val inlineTarget: String?,
    )

    private fun readRedirectionOperator(command: String, start: Int, fdPrefix: String): RedirMatch {
        val len = command.length
        val ch = command[start]
        if (ch == '>') {
            if (start + 1 < len && command[start + 1] == '>') {
                return RedirMatch("$fdPrefix>>", RedirectionKind.OUTPUT, start + 2, null)
            }
            if (start + 1 < len && command[start + 1] == '&') {
                // Capture fd duplication such as `2>&1` or `>&2`.
                var end = start + 2
                while (end < len && (command[end].isDigit() || command[end] == '-')) end++
                val target = if (end > start + 2) "&${command.substring(start + 2, end)}" else null
                return RedirMatch("$fdPrefix>&", RedirectionKind.OUTPUT, end, target)
            }
            return RedirMatch("$fdPrefix>", RedirectionKind.OUTPUT, start + 1, null)
        }
        // ch == '<'
        if (start + 2 < len && command[start + 1] == '<' && command[start + 2] == '<') {
            return RedirMatch("$fdPrefix<<<", RedirectionKind.INPUT, start + 3, null)
        }
        if (start + 1 < len && command[start + 1] == '<') {
            return RedirMatch("$fdPrefix<<", RedirectionKind.INPUT, start + 2, null)
        }
        return RedirMatch("$fdPrefix<", RedirectionKind.INPUT, start + 1, null)
    }

    private fun buildSegment(
        raw: String,
        rawTokens: List<RawToken>,
        pipedFromPrevious: Boolean,
    ): ShellSegment {
        val words = mutableListOf<String>()
        val redirections = mutableListOf<ShellRedirection>()
        var idx = 0
        while (idx < rawTokens.size) {
            when (val token = rawTokens[idx]) {
                is RawToken.Redir -> {
                    val target = (rawTokens.getOrNull(idx + 1) as? RawToken.Word)?.text
                    if (target != null) {
                        redirections += ShellRedirection(token.kind, target, token.operator)
                        idx += 2
                    } else {
                        idx++
                    }
                }
                is RawToken.Word -> {
                    words += token.text
                    idx++
                }
            }
        }

        val envAssignments = mutableListOf<Pair<String, String>>()
        var cursor = 0
        while (cursor < words.size && ENV_ASSIGNMENT_PATTERN.matches(words[cursor])) {
            val parts = words[cursor].split('=', limit = 2)
            envAssignments += parts[0] to parts.getOrElse(1) { "" }
            cursor++
        }

        // Unwrap harmless execution wrappers so guardrails inspect the real target command.
        while (cursor < words.size) {
            val exe = normalizeExecutableName(words[cursor])
            when (exe) {
                "env" -> {
                    cursor++
                    while (cursor < words.size) {
                        val next = words[cursor]
                        when {
                            next == "-i" || next == "-" || next == "--ignore-environment" -> cursor++
                            next == "-u" || next == "--unset" -> cursor += 2
                            ENV_ASSIGNMENT_PATTERN.matches(next) -> {
                                val parts = next.split('=', limit = 2)
                                envAssignments += parts[0] to parts.getOrElse(1) { "" }
                                cursor++
                            }
                            else -> break
                        }
                    }
                }
                "time", "nohup" -> cursor++
                "command" -> {
                    cursor++
                    while (cursor < words.size && words[cursor].startsWith("-")) cursor++
                }
                "nice" -> {
                    cursor++
                    if (cursor < words.size && (words[cursor] == "-n" || words[cursor] == "--adjustment")) {
                        cursor += 2
                    } else if (cursor < words.size && words[cursor].startsWith("-")) {
                        cursor++
                    }
                }
                "timeout" -> {
                    cursor++
                    while (cursor < words.size && words[cursor].startsWith("-")) {
                        val opt = words[cursor]
                        cursor += if (opt in setOf("-k", "-s", "--kill-after", "--signal")) 2 else 1
                    }
                    // Skip the duration argument (e.g. `30` or `10s`)
                    if (cursor < words.size) cursor++
                }
                else -> break
            }
        }

        val executable = words.getOrNull(cursor)?.let(::normalizeExecutableName)
        val args = if (cursor + 1 < words.size) words.subList(cursor + 1, words.size) else emptyList()

        return ShellSegment(
            raw = raw,
            tokens = words,
            envAssignments = envAssignments,
            executable = executable,
            args = args,
            redirections = redirections,
            pipedFromPrevious = pipedFromPrevious,
        )
    }

    internal fun normalizeExecutableName(rawToken: String): String {
        val unquoted = rawToken.trim('"', '\'')
        val base = unquoted.substringAfterLast('/').substringAfterLast('\\').lowercase()
        return base
            .removeSuffix(".exe")
            .removeSuffix(".cmd")
            .removeSuffix(".bat")
    }

    private sealed interface RawToken {
        data class Word(val text: String) : RawToken
        data class Redir(val kind: RedirectionKind, val operator: String) : RawToken
    }
}
