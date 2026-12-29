package com.phoneuse.elder

import kotlin.math.max
import kotlin.math.min

/**
 * Taiwan-accent-aware phonetic fuzzy contact matcher & phone number prioritizer for Elderly Voice Mode.
 *
 * 1. Phone priority for Taiwan callers:
 *    - First Taiwan mobile number (`09...` or `+886 9...`) -> auto-dial without asking
 *    - Otherwise first Taiwan landline (`02..08...` or `+886 [2-8]...`) -> auto-dial without asking
 *    - Otherwise (only foreign / non-Taiwan numbers) -> require explicit confirmation
 *
 * 2. Phonetic fuzzy name calibration:
 *    - Converts CJK contact names & ASR transcripts to tone-free Latin syllables via Android's built-in
 *      ICU `Han-Latin` transliterator (available on API 29+, zero external dependencies).
 *    - Collapses common Taiwan Mandarin / Hokkien accent confusions (`zh/z`, `ch/c`, `sh/s`, `n/l`,
 *      `f/h`, `r/l`, `ang/an`, `eng/en`, `ing/in`) so misheard names like 「成自民」 match 「陳志明」.
 */
object ElderContactMatcher {

    enum class PhoneKind {
        TW_MOBILE,
        TW_LANDLINE,
        FOREIGN,
        OTHER,
    }

    data class PhoneSelection(
        val recommendedPhone: String?,
        val policy: String, // "auto_tw_mobile", "auto_tw_landline", "confirm_foreign_only", "none"
    )

    data class ScoredCandidate<T>(
        val item: T,
        val score: Int,
    )

    /** Strips visual formatting characters while preserving a leading `+` if present. */
    fun cleanPhoneDigits(raw: String): String {
        val trimmed = raw.trim()
        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        return if (hasPlus && digits.isNotEmpty()) "+$digits" else digits
    }

    /** Classifies a phone number into Taiwan mobile, Taiwan landline, foreign international, or other. */
    fun classifyPhone(raw: String): PhoneKind {
        val clean = cleanPhoneDigits(raw)
        if (clean.isEmpty()) return PhoneKind.OTHER

        val national = when {
            clean.startsWith("+886") -> "0" + clean.removePrefix("+886").removePrefix("0")
            clean.startsWith("00886") -> "0" + clean.removePrefix("00886").removePrefix("0")
            clean.startsWith("886") && clean.length >= 11 -> "0" + clean.removePrefix("886").removePrefix("0")
            clean.startsWith("+") -> return PhoneKind.FOREIGN
            clean.startsWith("00") && clean.length >= 9 -> return PhoneKind.FOREIGN
            else -> clean
        }

        // Taiwan mobile: 09xx-xxx-xxx (10 digits)
        if (national.startsWith("09") && national.length == 10) {
            return PhoneKind.TW_MOBILE
        }
        // Taiwan landline: 02..08 area codes (9-10 digits, e.g. 02-23456789, 037-123456, 089-123456)
        // Also accept 0800 toll-free domestic lines.
        if (national.length in 8..10 && national.startsWith("0") && national[1] in '2'..'8') {
            return PhoneKind.TW_LANDLINE
        }
        return PhoneKind.OTHER
    }

    /**
     * Picks the preferred phone number according to Taiwan elderly calling rules:
     * 1. First Taiwan mobile (`09...` / `+886 9...`)
     * 2. Else first Taiwan landline (`02..08...` / `+886 [2-8]...`)
     * 3. Else (only foreign/unknown numbers) -> returns `recommendedPhone = null` so the assistant asks to confirm.
     */
    fun selectPreferredPhone(phones: List<String>): PhoneSelection {
        val nonBlank = phones.map { it.trim() }.filter { it.isNotEmpty() }
        if (nonBlank.isEmpty()) return PhoneSelection(null, "none")

        val firstMobile = nonBlank.firstOrNull { classifyPhone(it) == PhoneKind.TW_MOBILE }
        if (firstMobile != null) return PhoneSelection(firstMobile, "auto_tw_mobile")

        val firstLandline = nonBlank.firstOrNull { classifyPhone(it) == PhoneKind.TW_LANDLINE }
        if (firstLandline != null) return PhoneSelection(firstLandline, "auto_tw_landline")

        return PhoneSelection(null, "confirm_foreign_only")
    }

    // ---- Taiwan Phonetic Fuzzy Matching ----

    private val icuTransliterator: Any? by lazy {
        runCatching {
            val clazz = Class.forName("android.icu.text.Transliterator")
            val getInstance = clazz.getMethod("getInstance", String::class.java)
            getInstance.invoke(null, "Han-Latin; NFD; [:Nonspacing Mark:] Remove; NFC")
        }.getOrNull()
    }

    private val icuTransliterateMethod by lazy {
        icuTransliterator?.javaClass?.let { c ->
            runCatching { c.getMethod("transliterate", String::class.java) }.getOrNull()
        }
    }

    /** Converts text to tone-free lowercase Latin syllables using Android ICU `Han-Latin` (falls back to lowercase). */
    fun toLatinSyllables(text: String, customTransliterator: ((String) -> String)? = null): List<String> {
        if (text.isBlank()) return emptyList()
        val latin = when {
            customTransliterator != null -> customTransliterator(text)
            icuTransliterator != null && icuTransliterateMethod != null -> {
                runCatching { icuTransliterateMethod!!.invoke(icuTransliterator, text) as? String }.getOrNull() ?: text
            }
            else -> text
        }
        return latin.lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
    }

    /**
     * Collapses common Taiwan Mandarin / Hokkien accent confusions in a single Pinyin syllable:
     * - Retroflex vs dental: `zh -> z`, `ch -> c`, `sh -> s`
     * - `r -> l -> n` (nasal/lateral confusion)
     * - `f -> h` (Taiwanese Hokkien f/h confusion, e.g. 芬/昏, 福/胡)
     * - Final nasals: `ang -> an`, `eng -> en`, `ing -> in`
     */
    fun normalizeTaiwanSyllable(raw: String): String {
        var s = raw.lowercase().trim()
        if (s.isEmpty()) return s
        s = when {
            s.startsWith("zh") -> "z" + s.substring(2)
            s.startsWith("ch") -> "c" + s.substring(2)
            s.startsWith("sh") -> "s" + s.substring(2)
            s.startsWith("r") -> "n" + s.substring(1)
            s.startsWith("l") -> "n" + s.substring(1)
            s.startsWith("f") -> "h" + s.substring(1)
            else -> s
        }
        s = when {
            s.endsWith("ang") -> s.dropLast(1)
            s.endsWith("eng") -> s.dropLast(1)
            s.endsWith("ing") -> s.dropLast(1)
            else -> s
        }
        return s
    }

    fun fuzzyPhoneticKey(text: String, customTransliterator: ((String) -> String)? = null): List<String> =
        toLatinSyllables(text, customTransliterator).map { normalizeTaiwanSyllable(it) }

    /**
     * Scores how well [candidateName] phonetically matches [query] on a 0..100 scale.
     * Returns >= 65 for strong phonetic matches suitable for auto-suggesting contacts.
     */
    fun scoreNameMatch(
        query: String,
        candidateName: String,
        customTransliterator: ((String) -> String)? = null,
    ): Int {
        val qClean = query.trim().lowercase()
        val cClean = candidateName.trim().lowercase()
        if (qClean.isEmpty() || cClean.isEmpty()) return 0

        if (cClean == qClean) return 100
        if (cClean.contains(qClean) || qClean.contains(cClean)) return 95

        val qSyl = fuzzyPhoneticKey(qClean, customTransliterator)
        val cSyl = fuzzyPhoneticKey(cClean, customTransliterator)
        if (qSyl.isEmpty() || cSyl.isEmpty()) return 0

        val qJoined = qSyl.joinToString(" ")
        val cJoined = cSyl.joinToString(" ")
        if (qJoined == cJoined) return 96
        if (cJoined.contains(qJoined) || qJoined.contains(cJoined)) return 90

        // Best contiguous syllable window alignment (handles titles/notes like "王大明 醫師" vs "王打名")
        val bestWindowSim = bestSyllableWindowSimilarity(qSyl, cSyl)
        val phoneticScore = (bestWindowSim * 88.0).toInt()

        // Bonus for shared raw CJK characters (e.g. same given name "大明" with misheard surname)
        val qChars = qClean.filter { !it.isWhitespace() }.toSet()
        val cChars = cClean.filter { !it.isWhitespace() }.toSet()
        val overlap = qChars.intersect(cChars).size
        val charBonus = if (qChars.isNotEmpty()) ((overlap.toDouble() / qChars.size) * 12.0).toInt() else 0

        return (phoneticScore + charBonus).coerceIn(0, 94)
    }

    /** Ranks [candidates] by phonetic similarity to [query], returning items scoring >= [minScore]. */
    fun <T> rankFuzzyMatches(
        query: String,
        candidates: List<T>,
        nameOf: (T) -> String,
        limit: Int = 5,
        minScore: Int = 65,
        customTransliterator: ((String) -> String)? = null,
    ): List<ScoredCandidate<T>> {
        if (query.isBlank() || candidates.isEmpty()) return emptyList()
        return candidates.mapNotNull { item ->
            val score = scoreNameMatch(query, nameOf(item), customTransliterator)
            if (score >= minScore) ScoredCandidate(item, score) else null
        }.sortedByDescending { it.score }.take(limit)
    }

    private fun bestSyllableWindowSimilarity(a: List<String>, b: List<String>): Double {
        val shorter = if (a.size <= b.size) a else b
        val longer = if (a.size <= b.size) b else a
        if (shorter.isEmpty()) return 0.0
        var best = 0.0
        for (start in 0..(longer.size - shorter.size)) {
            var sum = 0.0
            for (i in shorter.indices) {
                sum += stringSimilarity(shorter[i], longer[start + i])
            }
            val avg = sum / shorter.size
            // Small penalty if lengths differ drastically (e.g. 1-syllable query vs 4-syllable contact)
            val lenFactor = if (shorter.size == 1 && longer.size >= 3) 0.85 else 1.0
            val score = avg * lenFactor
            if (score > best) best = score
        }
        return best
    }

    private fun stringSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dist = levenshtein(a, b)
        return (1.0 - dist.toDouble() / maxLen).coerceAtLeast(0.0)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }
}
