package com.k2fsa.sherpa.onnx

import android.content.res.AssetManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.max

private const val CORRECTION_ASSET_DIR = "post_correction"

enum class EntityType(
    val label: String,
    val singleTokenThreshold: Double,
    val multiTokenThreshold: Double,
) {
    CITY(label = "City", singleTokenThreshold = 0.90, multiTokenThreshold = 0.86),
    PERSON(label = "Name", singleTokenThreshold = 0.93, multiTokenThreshold = 0.88),
}

data class AppliedCorrection(
    val original: String,
    val corrected: String,
    val entityType: EntityType,
    val confidence: Double,
)

data class PostCorrectionResult(
    val cleanedText: String,
    val correctedText: String,
    val appliedCorrections: List<AppliedCorrection>,
)

private data class GazetteerForm(
    val canonical: String,
    val entityType: EntityType,
    val surface: String,
    val normalizedSurface: String,
    val phoneticSurface: String,
    val tokenCount: Int,
)

private data class CandidateScore(
    val form: GazetteerForm,
    val score: Double,
)

private data class SpanCorrection(
    val start: Int,
    val endExclusive: Int,
    val original: String,
    val corrected: String,
    val entityType: EntityType,
    val confidence: Double,
) {
    val tokenLength: Int
        get() = endExclusive - start
}

class PostCorrectionEngine(
    assetManager: AssetManager,
    dynamicPersonEntries: Collection<String> = emptyList(),
) {
    private val formsByTokenCount: Map<Int, List<GazetteerForm>>

    init {
        val loadedForms = buildList {
            addAll(loadForms(assetManager, "indian_cities.txt", EntityType.CITY))
            addAll(loadForms(assetManager, "indian_names.txt", EntityType.PERSON))
            addAll(loadDynamicForms(dynamicPersonEntries, EntityType.PERSON))
        }
        formsByTokenCount = loadedForms
            .distinctBy {
                Triple(
                    it.entityType,
                    it.canonical.lowercase(Locale.ROOT),
                    it.normalizedSurface,
                )
            }
            .groupBy { it.tokenCount }
    }

    fun correct(rawText: String): PostCorrectionResult {
        val cleanedText = cleanupTranscript(rawText)
        if (cleanedText.isBlank()) {
            return PostCorrectionResult(
                cleanedText = cleanedText,
                correctedText = cleanedText,
                appliedCorrections = emptyList(),
            )
        }

        val tokens = cleanedText.split(" ")
        val candidates = mutableListOf<SpanCorrection>()
        val maxPhraseLength = minOf(4, tokens.size)

        for (start in tokens.indices) {
            for (length in maxPhraseLength downTo 1) {
                val endExclusive = start + length
                if (endExclusive > tokens.size) {
                    continue
                }

                val original = tokens.subList(start, endExclusive).joinToString(" ")
                val normalizedOriginal = normalizeForComparison(original)
                if (normalizedOriginal.length < 3 || isStopwordLike(normalizedOriginal)) {
                    continue
                }

                val forms = formsByTokenCount[length].orEmpty()
                if (forms.isEmpty()) {
                    continue
                }

                val best = scoreSpan(
                    original = original,
                    normalizedOriginal = normalizedOriginal,
                    forms = forms,
                ) ?: continue

                candidates += SpanCorrection(
                    start = start,
                    endExclusive = endExclusive,
                    original = original,
                    corrected = best.form.canonical,
                    entityType = best.form.entityType,
                    confidence = best.score,
                )
            }
        }

        val acceptedCorrections = selectCorrections(candidates)
        val correctedText = rebuildTranscript(tokens, acceptedCorrections)

        return PostCorrectionResult(
            cleanedText = cleanedText,
            correctedText = correctedText,
            appliedCorrections = acceptedCorrections
                .sortedBy { it.start }
                .map {
                    AppliedCorrection(
                        original = it.original,
                        corrected = it.corrected,
                        entityType = it.entityType,
                        confidence = it.confidence,
                    )
                },
        )
    }

    private fun loadForms(
        assetManager: AssetManager,
        assetFileName: String,
        entityType: EntityType,
    ): List<GazetteerForm> {
        val forms = mutableListOf<GazetteerForm>()
        assetManager.open("$CORRECTION_ASSET_DIR/$assetFileName").use { inputStream ->
            BufferedReader(InputStreamReader(inputStream)).useLines { lines ->
                lines.forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isBlank() || trimmed.startsWith("#")) {
                        return@forEach
                    }

                    val parts = trimmed.split("|")
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                    if (parts.isEmpty()) {
                        return@forEach
                    }

                    val canonical = parts.first()
                    for (surface in parts.distinct()) {
                        val normalizedSurface = normalizeForComparison(surface)
                        if (normalizedSurface.isBlank()) {
                            continue
                        }

                        forms += GazetteerForm(
                            canonical = canonical,
                            entityType = entityType,
                            surface = surface,
                            normalizedSurface = normalizedSurface,
                            phoneticSurface = phoneticKey(normalizedSurface),
                            tokenCount = normalizedSurface.split(" ").size,
                        )
                    }
                }
            }
        }
        return forms
    }

    private fun loadDynamicForms(
        entries: Collection<String>,
        entityType: EntityType,
    ): List<GazetteerForm> {
        val forms = mutableListOf<GazetteerForm>()
        entries
            .asSequence()
            .mapNotNull { sanitizeDynamicEntry(it) }
            .distinct()
            .forEach { canonical ->
                val normalizedSurface = normalizeForComparison(canonical)
                if (normalizedSurface.isBlank()) {
                    return@forEach
                }

                forms += GazetteerForm(
                    canonical = canonical,
                    entityType = entityType,
                    surface = canonical,
                    normalizedSurface = normalizedSurface,
                    phoneticSurface = phoneticKey(normalizedSurface),
                    tokenCount = normalizedSurface.split(" ").size,
                )
            }
        return forms
    }

    private fun scoreSpan(
        original: String,
        normalizedOriginal: String,
        forms: List<GazetteerForm>,
    ): CandidateScore? {
        val originalPhonetic = phoneticKey(normalizedOriginal)
        val scored = forms.map { form ->
            val lexicalScore = similarity(normalizedOriginal, form.normalizedSurface)
            val phoneticScore = similarity(originalPhonetic, form.phoneticSurface)
            val exactBonus = if (normalizedOriginal == form.normalizedSurface) 0.08 else 0.0
            val prefixBonus = if (
                normalizedOriginal.firstOrNull() == form.normalizedSurface.firstOrNull()
            ) {
                0.02
            } else {
                0.0
            }

            CandidateScore(
                form = form,
                score = (lexicalScore * 0.72) + (phoneticScore * 0.28) + exactBonus + prefixBonus,
            )
        }.sortedByDescending { it.score }

        if (scored.isEmpty()) {
            return null
        }

        val best = scored[0]
        val runnerUpScore = scored.getOrNull(1)?.score ?: 0.0
        val scoreMargin = best.score - runnerUpScore
        val threshold = if (best.form.tokenCount == 1) {
            best.form.entityType.singleTokenThreshold
        } else {
            best.form.entityType.multiTokenThreshold
        }

        val shouldApply = when {
            best.score < threshold -> false
            scoreMargin < 0.06 -> false
            best.form.entityType == EntityType.PERSON && original.length <= 3 -> false
            else -> true
        }

        return if (shouldApply) best else null
    }

    private fun selectCorrections(
        candidates: List<SpanCorrection>,
    ): List<SpanCorrection> {
        val accepted = mutableListOf<SpanCorrection>()
        val occupied = mutableSetOf<Int>()

        candidates
            .sortedWith(
                compareByDescending<SpanCorrection> { it.confidence }
                    .thenByDescending { it.tokenLength }
                    .thenBy { it.start }
            )
            .forEach { candidate ->
                if ((candidate.start until candidate.endExclusive).any { it in occupied }) {
                    return@forEach
                }

                if (
                    normalizeForComparison(candidate.original) ==
                    normalizeForComparison(candidate.corrected)
                ) {
                    accepted += candidate
                    for (index in candidate.start until candidate.endExclusive) {
                        occupied += index
                    }
                    return@forEach
                }

                accepted += candidate
                for (index in candidate.start until candidate.endExclusive) {
                    occupied += index
                }
            }

        return accepted
    }

    private fun rebuildTranscript(
        tokens: List<String>,
        corrections: List<SpanCorrection>,
    ): String {
        if (corrections.isEmpty()) {
            return tokens.joinToString(" ")
        }

        val correctionsByStart = corrections.associateBy { it.start }
        val rebuilt = mutableListOf<String>()
        var index = 0
        while (index < tokens.size) {
            val correction = correctionsByStart[index]
            if (correction == null) {
                rebuilt += tokens[index]
                index += 1
            } else {
                rebuilt += correction.corrected
                index = correction.endExclusive
            }
        }
        return rebuilt.joinToString(" ")
    }

    private fun cleanupTranscript(rawText: String): String {
        val lower = rawText.lowercase(Locale.ROOT).trim()
        val stripped = lower.replace(Regex("[^a-z0-9\\s]"), " ")
        return stripped.replace(Regex("\\s+"), " ").trim()
    }

    private fun normalizeForComparison(text: String): String {
        return text
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("ph", "f")
            .replace("bh", "b")
            .replace("dh", "d")
            .replace("th", "t")
            .replace("sh", "s")
            .replace("chh", "ch")
            .replace("aa", "a")
            .replace("ee", "i")
            .replace("ii", "i")
            .replace("oo", "u")
            .replace("ou", "o")
            .replace("ow", "o")
            .replace("w", "v")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun sanitizeDynamicEntry(entry: String): String? {
        val cleaned = entry
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("[^A-Za-z\\s'.-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (cleaned.isBlank()) {
            return null
        }

        val normalized = normalizeForComparison(cleaned)
        if (normalized.isBlank()) {
            return null
        }

        val tokenCount = normalized.split(" ").size
        if (tokenCount == 0 || tokenCount > 4) {
            return null
        }

        if (tokenCount == 1 && (normalized.length < 3 || isStopwordLike(normalized))) {
            return null
        }

        return cleaned
    }

    private fun phoneticKey(text: String): String {
        return text.split(" ")
            .filter { it.isNotBlank() }
            .joinToString(" ") { token ->
                val collapsed = token
                    .replace(Regex("([a-z])\\1+"), "$1")
                    .replace("iy", "i")
                    .replace("ya", "ia")
                    .replace("ou", "o")

                if (collapsed.length <= 1) {
                    collapsed
                } else {
                    buildString {
                        append(collapsed.first())
                        append(
                            collapsed
                                .drop(1)
                                .replace(Regex("[aeiou]"), "")
                        )
                    }
                }
            }
    }

    private fun similarity(left: String, right: String): Double {
        if (left == right) {
            return 1.0
        }
        if (left.isBlank() || right.isBlank()) {
            return 0.0
        }

        val distance = levenshteinDistance(left, right)
        val scale = max(left.length, right.length)
        return 1.0 - (distance.toDouble() / scale.toDouble())
    }

    private fun levenshteinDistance(left: String, right: String): Int {
        val leftLength = left.length
        val rightLength = right.length

        if (leftLength == 0) {
            return rightLength
        }
        if (rightLength == 0) {
            return leftLength
        }

        val previous = IntArray(rightLength + 1) { it }
        val current = IntArray(rightLength + 1)

        for (i in 1..leftLength) {
            current[0] = i
            for (j in 1..rightLength) {
                val substitutionCost = if (left[i - 1] == right[j - 1]) 0 else 1
                current[j] = minOf(
                    current[j - 1] + 1,
                    previous[j] + 1,
                    previous[j - 1] + substitutionCost,
                )
            }

            for (j in 0..rightLength) {
                previous[j] = current[j]
            }
        }

        return previous[rightLength]
    }

    private fun isStopwordLike(token: String): Boolean {
        return token in STOPWORD_TOKENS
    }

    companion object {
        private val STOPWORD_TOKENS = setOf(
            "a",
            "an",
            "and",
            "are",
            "as",
            "at",
            "be",
            "by",
            "do",
            "for",
            "from",
            "go",
            "he",
            "i",
            "if",
            "in",
            "is",
            "it",
            "me",
            "my",
            "no",
            "of",
            "on",
            "or",
            "so",
            "the",
            "to",
            "up",
            "us",
            "we",
            "you",
        )
    }
}
