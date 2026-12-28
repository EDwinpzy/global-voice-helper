package com.dongpiandi.voicehelper.assistant

internal object AssistantAnswerFormatter {
    const val MAX_ANSWER_CHARS = 300
    const val MIN_TRUNCATE_CHARS = 120

    fun format(raw: String): String {
        val normalized =
            raw
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace('\u00A0', ' ')
                .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
                .replace(Regex("(?m)^\\s*[-*•]\\s+"), "")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
                .replace(Regex("[ \\t]+\\n"), "\n")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()
        val readable = formatReadableAnswer(normalized)
        if (readable.length <= MAX_ANSWER_CHARS) return readable

        val window = readable.take(MAX_ANSWER_CHARS)
        val boundary = window.indexOfLast { it in ANSWER_BOUNDARIES }
        val cut =
            if (boundary >= MIN_TRUNCATE_CHARS) {
                window.substring(0, boundary + 1)
            } else {
                window
            }
        return cut.trimEnd() + "……"
    }

    private fun formatReadableAnswer(text: String): String {
        if (text.isBlank()) return ""

        val expanded =
            text
                .replace(NUMBER_BEFORE_ITEM, "\n")
                .replace(NUMBERED_LINE_PREFIX, "$1. ")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
        val sentences =
            expanded
                .split(SENTENCE_BREAK)
                .map { it.trim() }
                .filter(String::isNotEmpty)

        val lines = mutableListOf<String>()
        var previousWasNumbered = false
        for (sentence in sentences) {
            val numbered = NUMBERED_SENTENCE_PREFIX.containsMatchIn(sentence)
            if (numbered) {
                if (lines.isNotEmpty() && lines.last().isNotBlank()) lines += ""
                lines += sentence
                previousWasNumbered = true
            } else {
                if (previousWasNumbered && lines.isNotEmpty() && lines.last().isNotBlank()) {
                    lines += ""
                }
                lines += sentence
                previousWasNumbered = false
            }
        }
        return lines.joinToString("\n").trim()
    }

    private val ANSWER_BOUNDARIES = charArrayOf('。', '！', '？', '；', '\n')
    private val NUMBER_BEFORE_ITEM =
        Regex("(?<=[。！？；\\s])(?=\\d{1,2}[.、](?!\\d)\\s*\\S)")
    private val NUMBERED_LINE_PREFIX = Regex("(?m)^(\\d{1,2})[.、]\\s*")
    private val NUMBERED_SENTENCE_PREFIX = Regex("^\\d{1,2}\\.\\s+\\S")
    private val SENTENCE_BREAK = Regex("(?<=[。！？])|\\n+")
}
