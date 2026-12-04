package com.appevol.agentsterm.pbt

import kotlin.random.Random

data class PropertyConfig(
    val iterations: Int = 120,
    val baseSeed: Long = 0x5EED_CAFE_1234L,
    val maxShrinkSteps: Int = 400,
) {
    fun resolve(): PropertyConfig {
        val seedOverride = System.getProperty("pbt.seed")?.toLongOrNull() ?: baseSeed
        val iterOverride =
            System.getProperty("pbt.iterations")?.toIntOrNull()?.coerceAtLeast(1) ?: iterations
        return copy(iterations = iterOverride, baseSeed = seedOverride)
    }
}

/** Deterministic PRNG wrapper with convenient generator primitives for property-based tests. */
class PbtRng(seed: Long) {
    private val random = Random(seed)

    fun nextInt(until: Int): Int = random.nextInt(until)

    fun nextInt(from: Int, until: Int): Int = random.nextInt(from, until)

    fun nextLong(): Long = random.nextLong()

    fun nextBoolean(): Boolean = random.nextBoolean()

    fun chance(numerator: Int, denominator: Int): Boolean = random.nextInt(denominator) < numerator

    fun <T> pick(items: List<T>): T = items[random.nextInt(items.size)]

    fun <T> weighted(entries: List<Pair<Int, () -> T>>): T {
        val total = entries.sumOf { it.first }
        var roll = random.nextInt(total)
        for ((weight, factory) in entries) {
            if (roll < weight) return factory()
            roll -= weight
        }
        return entries.last().second()
    }

    fun nextAsciiWord(minLen: Int = 1, maxLen: Int = 8): String {
        val len = nextInt(minLen, maxLen + 1)
        val chars = CharArray(len) { WORD_ALPHABET[nextInt(WORD_ALPHABET.length)] }
        return String(chars)
    }

    private companion object {
        const val WORD_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789_"
    }
}

/**
 * Runs a deterministic seeded property check and shrinks any failing input before rethrowing an
 * [AssertionError] containing the exact seed and minimal counterexample.
 */
fun <T> forAll(
    name: String,
    config: PropertyConfig = PropertyConfig(),
    generate: (PbtRng) -> T,
    shrink: (T, (T) -> Boolean) -> T = { value, _ -> value },
    check: (T) -> Unit,
) {
    val resolved = config.resolve()
    val master = PbtRng(resolved.baseSeed)
    for (iteration in 0 until resolved.iterations) {
        val caseSeed = master.nextLong()
        val sample = generate(PbtRng(caseSeed))
        val failure = runCatching { check(sample) }.exceptionOrNull() ?: continue
        var bestFailure: Throwable = failure
        val minimal =
            shrink(sample) { candidate ->
                val candidateFailure = runCatching { check(candidate) }.exceptionOrNull()
                if (candidateFailure != null) {
                    bestFailure = candidateFailure
                    true
                } else {
                    false
                }
            }
        throw AssertionError(
            "Property '$name' failed on iteration $iteration " +
                "(baseSeed=${resolved.baseSeed}, caseSeed=$caseSeed; " +
                "rerun with -Dpbt.seed=${resolved.baseSeed}).\n" +
                "Shrunk counterexample: $minimal\n" +
                "Failure: ${bestFailure.message}",
            bestFailure,
        )
    }
}

/** Coroutine-friendly variant of [forAll] for `runTest`-based stateful property tests. */
suspend fun <T> forAllSuspend(
    name: String,
    config: PropertyConfig = PropertyConfig(),
    generate: (PbtRng) -> T,
    shrink: suspend (T, suspend (T) -> Boolean) -> T = { value, _ -> value },
    check: suspend (T) -> Unit,
) {
    val resolved = config.resolve()
    val master = PbtRng(resolved.baseSeed)
    for (iteration in 0 until resolved.iterations) {
        val caseSeed = master.nextLong()
        val sample = generate(PbtRng(caseSeed))
        val failure = runCatching { check(sample) }.exceptionOrNull() ?: continue
        var bestFailure: Throwable = failure
        val minimal =
            shrink(sample) { candidate ->
                val candidateFailure = runCatching { check(candidate) }.exceptionOrNull()
                if (candidateFailure != null) {
                    bestFailure = candidateFailure
                    true
                } else {
                    false
                }
            }
        throw AssertionError(
            "Property '$name' failed on iteration $iteration " +
                "(baseSeed=${resolved.baseSeed}, caseSeed=$caseSeed; " +
                "rerun with -Dpbt.seed=${resolved.baseSeed}).\n" +
                "Shrunk counterexample: $minimal\n" +
                "Failure: ${bestFailure.message}",
            bestFailure,
        )
    }
}

/**
 * Delta-debugging (ddmin) shrinker for action sequences and lists. Tries coarse chunks first and
 * narrows down to single-element deletions, preserving original relative ordering.
 */
fun <T> shrinkList(
    items: List<T>,
    maxSteps: Int = 300,
    isFailing: (List<T>) -> Boolean,
): List<T> {
    if (items.size <= 1) return items
    var current = items
    var steps = 0

    // Fast prefix binary search: often the bug triggers early in a long sequence.
    var lo = 1
    var hi = current.size
    while (lo < hi && steps < maxShrinkStepsForPrefix(maxSteps)) {
        val mid = (lo + hi) / 2
        steps++
        if (isFailing(current.subList(0, mid))) {
            current = current.subList(0, mid)
            hi = mid
        } else {
            lo = mid + 1
        }
    }

    var granularity = 2
    while (current.size > 1 && steps < maxSteps) {
        val reduced = shrinkListPass(current, granularity, maxSteps - steps, isFailing)
        steps += reduced.stepsUsed
        if (reduced.list.size < current.size) {
            current = reduced.list
            granularity = maxOf(2, granularity - 1)
        } else if (granularity >= current.size) {
            break
        } else {
            granularity = minOf(current.size, granularity * 2)
        }
    }
    return current
}

/** Suspend variant of [shrinkList] for coroutine-based stateful PBT. */
suspend fun <T> shrinkListSuspend(
    items: List<T>,
    maxSteps: Int = 250,
    isFailing: suspend (List<T>) -> Boolean,
): List<T> {
    if (items.size <= 1) return items
    var current = items
    var steps = 0

    var lo = 1
    var hi = current.size
    while (lo < hi && steps < maxShrinkStepsForPrefix(maxSteps)) {
        val mid = (lo + hi) / 2
        steps++
        if (isFailing(current.subList(0, mid))) {
            current = current.subList(0, mid)
            hi = mid
        } else {
            lo = mid + 1
        }
    }

    var granularity = 2
    while (current.size > 1 && steps < maxSteps) {
        val reduced = shrinkListPassSuspend(current, granularity, maxSteps - steps, isFailing)
        steps += reduced.stepsUsed
        if (reduced.list.size < current.size) {
            current = reduced.list
            granularity = maxOf(2, granularity - 1)
        } else if (granularity >= current.size) {
            break
        } else {
            granularity = minOf(current.size, granularity * 2)
        }
    }
    return current
}

/** Shrinks a multi-line string first by dropping lines, then by dropping characters. */
fun shrinkMarkdownString(
    text: String,
    maxSteps: Int = 300,
    isFailing: (String) -> Boolean,
): String {
    val lines = splitPreservingLineEndings(text)
    val shrunkLines =
        if (lines.size > 1) {
            shrinkList(lines, maxSteps = maxSteps / 2) { candidate ->
                isFailing(candidate.joinToString(""))
            }
        } else {
            lines
        }
    val joined = shrunkLines.joinToString("")
    if (joined.length <= 2) return joined
    val chars = joined.toList()
    val shrunkChars =
        shrinkList(chars, maxSteps = maxSteps / 2) { candidate ->
            isFailing(String(candidate.toCharArray()))
        }
    return String(shrunkChars.toCharArray())
}

private fun maxShrinkStepsForPrefix(maxSteps: Int): Int = (maxSteps / 4).coerceAtLeast(8)

private data class PassResult<T>(val list: List<T>, val stepsUsed: Int)

private fun <T> shrinkListPass(
    current: List<T>,
    granularity: Int,
    budget: Int,
    isFailing: (List<T>) -> Boolean,
): PassResult<T> {
    val size = current.size
    val chunkSize = (size + granularity - 1) / granularity
    var used = 0
    var start = 0
    while (start < size && used < budget) {
        val end = minOf(start + chunkSize, size)
        val complement =
            ArrayList<T>(size - (end - start)).apply {
                addAll(current.subList(0, start))
                addAll(current.subList(end, size))
            }
        if (complement.isNotEmpty()) {
            used++
            if (isFailing(complement)) {
                return PassResult(complement, used)
            }
        }
        start = end
    }
    return PassResult(current, used)
}

private suspend fun <T> shrinkListPassSuspend(
    current: List<T>,
    granularity: Int,
    budget: Int,
    isFailing: suspend (List<T>) -> Boolean,
): PassResult<T> {
    val size = current.size
    val chunkSize = (size + granularity - 1) / granularity
    var used = 0
    var start = 0
    while (start < size && used < budget) {
        val end = minOf(start + chunkSize, size)
        val complement =
            ArrayList<T>(size - (end - start)).apply {
                addAll(current.subList(0, start))
                addAll(current.subList(end, size))
            }
        if (complement.isNotEmpty()) {
            used++
            if (isFailing(complement)) {
                return PassResult(complement, used)
            }
        }
        start = end
    }
    return PassResult(current, used)
}

private fun splitPreservingLineEndings(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val out = ArrayList<String>()
    var start = 0
    var i = 0
    while (i < text.length) {
        if (text[i] == '\n') {
            out.add(text.substring(start, i + 1))
            start = i + 1
        }
        i++
    }
    if (start < text.length) {
        out.add(text.substring(start))
    }
    return out
}
