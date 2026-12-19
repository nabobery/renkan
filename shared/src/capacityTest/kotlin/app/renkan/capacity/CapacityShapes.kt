package app.renkan.capacity

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

/**
 * The shapes of library the capacity run measures. Each one writes a backup that a Komikku or Mihon
 * export has, so that restore and merge read it exactly as they read one of theirs.
 */
enum class Shape {
    /** A hundred chapters per title, history on a third of them, twenty categories and ten saved searches. */
    Uniform,

    /** One title with half of the chapters, and the rest over a long tail of titles with fewer and fewer. */
    Skew,

    /** A single title with every chapter, which is the most one series record may hold. */
    LargestTitle,

    /** Titles, chapter names and descriptions in text outside the Basic Multilingual Plane's cheap range. */
    WideText,
}

/** How much library to write. [overBy] adds chapters past [chapters], as a refusal run needs. */
data class CapacitySpec(val shape: Shape, val chapters: Int, val seed: Long, val overBy: Int = 0) {
    init {
        require(chapters > 0 && overBy >= 0 && chapters <= Int.MAX_VALUE - overBy)
    }

    val written: Int get() = chapters + overBy
}

/** What a backup of [CapacitySpec] imports, in the records the library counts. */
data class ExpectedCounts(
    val titles: Int = 0,
    val chapters: Int = 0,
    val history: Int = 0,
    val categories: Int = 0,
    val assignments: Int = 0,
    val searches: Int = 0,
    /** The chapters the run bound from files of its own, which no backup holds. */
    val localChapters: Int = 0,
)

private const val CATEGORIES = 20
private const val SEARCHES = 10
private const val CHUNK = 64 * 1024
private const val HISTORY_EVERY = 3
private const val READ_AT = 1_700_000_000_000L
private const val SOURCE = 7L
private const val WIDE_TEXT = 700

private class TitlePlan(
    val key: String,
    val title: String,
    val description: String?,
    val chapters: Int,
    val historyEvery: Int,
    val categoryOrders: List<Long>,
    val isWide: Boolean,
) {
    val genres = listOf("Action", "Comedy", "Drama")
    val translators = listOf("Translator A")

    val history: Int get() = if (historyEvery <= 0) 0 else (chapters + historyEvery - 1) / historyEvery

    fun chapterKey(at: Int) = "$key/c$at"

    fun chapterName(at: Int) = if (isWide) "第${at}話 ああああああああ" else "Chapter $at of $title"
}

/** The titles, categories, assignments and searches of [spec], chosen from its seed alone. */
private fun plans(spec: CapacitySpec): List<TitlePlan> {
    val total = spec.written
    val seed = spec.seed
    val isWide = spec.shape == Shape.WideText
    fun title(at: Int) = if (isWide) "作品 $at あいうえお" else "Title $at"
    fun description(at: Int) = when {
        isWide -> "あ".repeat(WIDE_TEXT) + " $at"
        at % 10 == 0 -> "A description of title $at, seeded with $seed."
        else -> null
    }
    fun key(at: Int) = "series-$seed-$at"
    fun categories(at: Int): List<Long> {
        if (spec.shape == Shape.LargestTitle) return emptyList()
        val first = (at % CATEGORIES + 1).toLong()
        val second = ((at + 7) % CATEGORIES + 1).toLong()
        return if (first == second) listOf(first) else listOf(first, second)
    }
    fun plan(at: Int, chapters: Int) = TitlePlan(
        key = key(at),
        title = title(at),
        description = description(at),
        chapters = chapters,
        historyEvery = if (spec.shape == Shape.LargestTitle) 0 else HISTORY_EVERY,
        categoryOrders = categories(at),
        isWide = isWide,
    )
    return when (spec.shape) {
        Shape.Uniform, Shape.WideText -> {
            val titles = maxOf(1, total / 100)
            val perTitle = total / titles
            (0 until titles).map { at -> plan(at, if (at == titles - 1) total - perTitle * (titles - 1) else perTitle) }
        }
        Shape.LargestTitle -> listOf(plan(0, total))
        Shape.Skew -> {
            val largest = maxOf(1, total / 2)
            val rest = total - largest
            val titles = minOf(rest, maxOf(1, total / 100))
            val weights = (0 until titles).map { 1.0 / (it + 1) }
            val sum = weights.sum()
            val tail = weights.map { weight -> (rest * weight / sum).toInt().coerceAtLeast(1) }
            val tailTotal = tail.sum()
            val tailWithRest = tail.toMutableList()
            repeat(rest - tailTotal) { at -> tailWithRest[at % tailWithRest.size]++ }
            listOf(plan(0, largest)) + tailWithRest.mapIndexed { at, chapters -> plan(at + 1, chapters) }
        }
    }
}

/** The whole backup of [spec], gzipped, written to [out]. This closes [out]. */
fun writeCapacityBackup(spec: CapacitySpec, out: OutputStream) {
    val plans = plans(spec)
    Gzip(out).use { file ->
        if (spec.shape != Shape.LargestTitle) {
            for (at in 1..CATEGORIES) file.message(2, category(name = "Category $at", order = at.toLong()))
        }
        file.message(101, record { text(1, "Site"); varint(2, SOURCE) })
        for (plan in plans) file.message(1, series(plan))
        if (spec.shape != Shape.LargestTitle) {
            for (at in 1..SEARCHES) file.message(600, search(at, spec.seed))
        }
    }
}

/** What [spec] imports, without decoding it. */
fun expectedCounts(spec: CapacitySpec): ExpectedCounts {
    val plans = plans(spec)
    val isEmpty = spec.shape == Shape.LargestTitle
    return ExpectedCounts(
        titles = plans.size,
        chapters = plans.sumOf { it.chapters },
        history = plans.sumOf { it.history },
        categories = if (isEmpty) 0 else CATEGORIES,
        assignments = plans.sumOf { it.categoryOrders.size },
        searches = if (isEmpty) 0 else SEARCHES,
    )
}

/**
 * What a restore of [spec] stores with the selection a person starts with, which leaves the file's saved
 * searches out. The searches are still previewed, so they count towards what reading the file costs.
 */
fun importedCounts(spec: CapacitySpec): ExpectedCounts = expectedCounts(spec).copy(searches = 0)

private fun series(plan: TitlePlan): ByteArray = record {
    varint(1, SOURCE)
    text(2, plan.key)
    text(3, plan.title)
    text(5, "Author of ${plan.title}")
    plan.description?.let { text(6, it) }
    for (genre in plan.genres) text(7, genre)
    for (order in plan.categoryOrders) varint(17, order)
    for (translator in plan.translators) text(108, translator)
    for (at in 0 until plan.chapters) {
        message(16, chapter(key = plan.chapterKey(at), name = plan.chapterName(at)))
        if (plan.historyEvery > 0 && at % plan.historyEvery == 0) {
            message(104, record { text(1, plan.chapterKey(at)); varint(2, READ_AT + at) })
        }
    }
}

private fun chapter(key: String, name: String): ByteArray = record {
    text(1, key)
    text(2, name)
    varint(4, 0)
    varint(5, 0)
}

private fun category(name: String, order: Long): ByteArray = record {
    text(1, name)
    varint(2, order)
}

private fun search(at: Int, seed: Long): ByteArray = record {
    text(1, "Search $at")
    // The seed is in the query, so that two files of one shape hold searches that a merge can tell apart.
    text(2, "query $at of $seed")
    text(3, "[]")
    varint(4, SOURCE)
}

/** Groups every write, so that a large record is deflated once rather than through the sink. */
private class Gzip(out: OutputStream) : GZIPOutputStream(out, CHUNK) {
    init {
        def.setLevel(Deflater.BEST_SPEED)
    }
}

private class Record : ByteArrayOutputStream() {
    val size get() = count

    fun varint(field: Int, value: Long) {
        number(field.toLong() shl 3)
        number(value)
    }

    fun text(field: Int, value: String) = message(field, value.encodeToByteArray())
}

private fun record(body: Record.() -> Unit): ByteArray = Record().apply(body).toByteArray()

private fun OutputStream.number(value: Long) {
    var rest = value
    while (rest and 0x7FL.inv() != 0L) {
        write(((rest and 0x7F) or 0x80).toInt())
        rest = rest ushr 7
    }
    write(rest.toInt())
}

private fun OutputStream.message(field: Int, body: ByteArray) {
    number(((field.toLong() shl 3) or 2))
    number(body.size.toLong())
    write(body)
}
