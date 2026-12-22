package com.phuockhanhle.whispervi.core

private val END = Regex("(?<=[.!?…])\\s+(?=[\\p{Lu}\\p{N}«\"'¿¡-])")
private val ABBREVIATION = Regex("(?:^|\\s)(?:M|MM|Mr|Mrs|Ms|Dr|Prof|St|Mme|Mlle|vs|p|\\p{Lu})\\.$")

/** Translation models are trained on single sentences and may drop the rest. */
fun splitSentences(text: String): List<String> {
    val out = ArrayList<String>()
    for (part in text.trim().split(END)) {
        if (part.isBlank()) continue
        val previous = out.lastOrNull()
        if (previous != null && ABBREVIATION.containsMatchIn(previous)) {
            out[out.lastIndex] = "$previous $part"
        } else {
            out += part
        }
    }
    return out
}
