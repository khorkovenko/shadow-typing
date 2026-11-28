package io.github.khorkovenko.shadowtyping

import com.intellij.openapi.util.TextRange

/**
 * Compares what was typed in a shadow copy with the original, line by line: line 5 of the copy is line 5 of the
 * original, whatever is typed on the other lines. On a line, each typed character is checked against the character at
 * the same place in the original; a line typed only half way has no mistakes, it is just not finished.
 */
object ShadowDiff {

    class Result(
        /** Ranges of the typed text that differ from the original: wrong characters, extra spaces, extra text. */
        val mistakes: List<TextRange>,
        /** How many typed characters are right. */
        val correct: Int,
        /** How many characters the original has to type (line breaks and blank lines not counted). */
        val total: Int,
        val done: Boolean,
    ) {
        val percent: Int
            get() = when {
                done -> 100
                total == 0 -> 0
                else -> (correct.coerceAtMost(total) * 100L / total).toInt().coerceAtMost(99)
            }
    }

    fun compare(typed: CharSequence, original: String): Result {
        val lines = original.split('\n')
        val mistakes = ArrayList<TextRange>()
        var correct = 0
        var done = true
        var start = 0
        var line = 0
        while (true) {
            var end = start
            while (end < typed.length && typed[end] != '\n') end++
            val wanted = if (line < lines.size) lines[line] else ""
            val length = end - start
            // A line that should be empty may hold the indent the editor put there
            if (!(wanted.isBlank() && isBlank(typed, start, end))) {
                val before = mistakes.size
                var from = -1
                for (i in 0 until length) {
                    if (i < wanted.length && typed[start + i] == wanted[i]) {
                        correct++
                        if (from >= 0) {
                            mistakes += TextRange(start + from, start + i)
                            from = -1
                        }
                    } else if (from < 0) from = i
                }
                if (from >= 0) mistakes += TextRange(start + from, end)
                if (length != wanted.length || mistakes.size != before) done = false
            }
            line++
            if (end >= typed.length) break
            start = end + 1
        }
        if (line < lines.size && lines.subList(line, lines.size).any { it.isNotBlank() }) done = false
        val total = lines.sumOf { if (it.isBlank()) 0 else it.length }
        return Result(mistakes, correct, total, done)
    }

    private fun isBlank(text: CharSequence, start: Int, end: Int): Boolean {
        for (i in start until end) if (!text[i].isWhitespace()) return false
        return true
    }
}
