package app.renkan.backup

import app.renkan.backup.BackupProblem.InflatedTooLarge
import app.renkan.backup.BlockReason.*

/** Finds rows by their key. [keys] holds one for each position. */
private class KeyPositions(private val keys: LongArray) {
    private val sorted: List<Int> = keys.indices.sortedBy { keys[it] }

    /** The positions of each key, ascending. */
    inline fun forEachKey(use: (List<Int>) -> Unit) {
        var start = 0
        while (start < sorted.size) {
            var end = start + 1
            while (end < sorted.size && keys[sorted[end]] == keys[sorted[start]]) end++
            use(sorted.subList(start, end))
            start = end
        }
    }

    fun count(key: Long): Int = before(key, orEqual = true) - before(key, orEqual = false)

    private fun before(key: Long, orEqual: Boolean): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val middle = (low + high) ushr 1
            val other = keys[sorted[middle]]
            if (other < key || orEqual && other == key) low = middle + 1 else high = middle
        }
        return low
    }
}

private fun pair(high: Int, low: Int): Long = (high.toLong() shl 32) or low.toLong()

/**
 * Finds repeated identities, unresolved references and what Aidoku hid. References and duplicates compare
 * exact text. What a lock covers compares canonical text, as Aidoku does, so that no record shows under
 * one spelling what another hides.
 */
internal class AidokuReview(
    private val snapshot: AidokuSnapshot,
    private val keys: AidokuKeys,
    private val losses: LossCounter,
    private val canonical: CanonicalText,
    private val maxCanonicalBytes: Long,
    private val ensureActive: () -> Unit,
) {
    private val texts = keys.pool.texts

    /** The same number for equal text, and for canonically equal text. */
    private val exact: IntArray = ranks(texts)
    private val canon: IntArray = canonicalRanks()
    private val isUsable = BooleanArray(texts.size) { isUsableIdentity(texts[it]) }

    /** Text that may equal another although [canon] differs. A lock covers it, because nothing proves that it does not. */
    private val isUncertain = BooleanArray(texts.size) { texts[it].any(::mayBeNewer) }
    private val hasUncertainKey: BooleanArray

    private val tables = listOf(BackupGroup.Manga to keys.manga, BackupGroup.Library to keys.library, BackupGroup.Chapters to keys.chapters, BackupGroup.History to keys.history, BackupGroup.Trackers to keys.trackers)

    /** The title of each row, by table. */
    private val titleOf: Map<BackupGroup, IntArray>
    private val titles: LongArray

    /** The same number for titles whose keys are canonically equal. */
    private val canonicalTitle: IntArray

    /** Sets of reasons as bits, one for each ordinal. */
    private val titleReasons: IntArray
    private val rowReasons: Map<BackupGroup, IntArray>
    private var everyTitle = 0
    private var everyCategory = 0
    private var everyHistory = 0

    private val ambiguities = ArrayList<AidokuAmbiguity>()
    private val unresolved = HashMap<BackupGroup, Set<Int>>()

    init {
        val rowTitles = tables.associate { (group, rows) -> group to LongArray(rows.size) { pair(exact[rows.source[it]], exact[rows.manga[it]]) } }
        titles = distinct(rowTitles.values)
        titleOf = rowTitles.mapValues { (_, rows) -> IntArray(rows.size) { indexOf(titles, rows[it]) } }
        titleReasons = IntArray(titles.size)
        val canonicalKeys = LongArray(titles.size)
        hasUncertainKey = BooleanArray(titles.size)
        for ((group, rows) in tables) {
            val title = titleOf.getValue(group)
            for (row in title.indices) {
                canonicalKeys[title[row]] = pair(canon[rows.source[row]], canon[rows.manga[row]])
                if (isUncertain[rows.source[row]] || isUncertain[rows.manga[row]]) hasUncertainKey[title[row]] = true
                if (!isUsable[rows.source[row]] || !isUsable[rows.manga[row]]) titleReasons.add(title[row], InvalidIdentity)
            }
        }
        val distinctCanonical = distinct(listOf(canonicalKeys))
        canonicalTitle = IntArray(titles.size) { indexOf(distinctCanonical, canonicalKeys[it]) }
        rowReasons = listOf(BackupGroup.Chapters to keys.chapters.size, BackupGroup.History to keys.history.size, BackupGroup.Trackers to keys.trackers.size, BackupGroup.Categories to keys.categories.size)
            .associate { (group, size) -> group to IntArray(size) }
    }

    fun report(): AidokuReport {
        repeatedTitles()
        chaptersAndHistory()
        trackers()
        categories()
        sources()
        historyLock()
        ensureActive()
        return AidokuReport(losses.ordered(), ambiguities, reasonsIn(everyHistory), ::excluded, unresolved)
    }

    private fun excluded(group: BackupGroup, position: Int): Set<BlockReason> {
        val row = rowReasons[group]
        val title = titleOf[group]
        val size = requireNotNull(row?.size ?: title?.size) { "$group has no rows that can be shown." }
        require(position in 0 until size) { "$group has $size rows, not one at $position." }
        var reasons = row?.get(position) ?: 0
        if (title != null) reasons = reasons or titleReasons[title[position]] or everyTitle
        if (group == BackupGroup.Categories) reasons = reasons or everyCategory
        if (group == BackupGroup.History) reasons = reasons or everyHistory
        return reasonsIn(reasons)
    }

    private fun reasonsIn(reasons: Int): Set<BlockReason> = if (reasons == 0) emptySet() else BlockReason.entries.filterTo(LinkedHashSet()) { reasons and bit(it) != 0 }

    private fun bit(reason: BlockReason) = 1 shl reason.ordinal

    private fun IntArray.add(index: Int, reason: BlockReason) {
        this[index] = this[index] or bit(reason)
    }

    /** Numbers [values] so that equal ones share a number. */
    private fun ranks(values: List<String>): IntArray {
        var comparisons = 0
        val order = values.indices.sortedWith { a, b ->
            if (comparisons++ and 0x3FF == 0) ensureActive()
            values[a].compareTo(values[b])
        }
        val ranks = IntArray(values.size)
        for (index in 1 until order.size) {
            ranks[order[index]] = ranks[order[index - 1]] + if (values[order[index]] == values[order[index - 1]]) 0 else 1
        }
        return ranks
    }

    /** ASCII text is already canonical, so most backups need no conversion and no second order. */
    private fun canonicalRanks(): IntArray {
        val converted = HashMap<Int, String>()
        var characters = 0L
        texts.forEachIndexed { index, text ->
            if (text.all { it.code < 0x80 } || exact[index] in converted) return@forEachIndexed
            ensureActive()
            if (hasEndlessMarks(text)) malformed(DocumentFault.BadText)
            val form = canonical.nfc(text)
            characters += form.length
            if (characters * 2 > maxCanonicalBytes) reject(InflatedTooLarge(maxCanonicalBytes))
            converted[exact[index]] = if (form == text) text else form
        }
        return if (converted.isEmpty()) exact else ranks(List(texts.size) { converted[exact[it]] ?: texts[it] })
    }

    /**
     * A normalizer sorts each run of combining marks, some in quadratic time and none so that it can be
     * cancelled. No writing system stacks many.
     */
    private fun hasEndlessMarks(text: String): Boolean {
        var run = 0
        for (index in text.indices) {
            val character = text[index]
            if (character.isLowSurrogate()) continue
            run = if (character.category in MARKS || mayBeNewer(character) || isVariationSelector(text, index)) run + 1 else 0
            if (run > MAX_MARKS) return true
        }
        return false
    }

    /** U+E0100 to U+E01EF, the only marks above the emoji. */
    private fun isVariationSelector(text: String, index: Int): Boolean = text[index] == '\uDB40' && text[index + 1] in '\uDD00'..'\uDDEF'

    /**
     * Whether [character] may be a mark that the platform's tables do not have yet, so that it can't tell
     * which texts are equal. Common code can't look up a surrogate pair, so all below the emoji count.
     */
    private fun mayBeNewer(character: Char): Boolean =
        character.category == CharCategory.UNASSIGNED || character.isHighSurrogate() && character < FIRST_EMOJI_SURROGATE

    private fun distinct(keys: Collection<LongArray>): LongArray {
        val all = LongArray(keys.sumOf { it.size })
        var size = 0
        keys.forEach { part ->
            part.copyInto(all, size)
            size += part.size
        }
        all.sort()
        var count = 0
        for (index in all.indices) if (index == 0 || all[index] != all[index - 1]) all[count++] = all[index]
        return all.copyOf(count)
    }

    private fun indexOf(sorted: LongArray, key: Long): Int {
        var low = 0
        var high = sorted.lastIndex
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sorted[middle] < key) low = middle + 1 else high = middle
        }
        return low
    }

    /** Reports the rows that share a key in [exactKeys], and those Aidoku would join although theirs differ. */
    private fun ambiguous(group: BackupGroup, exactKeys: LongArray, canonicalKeys: LongArray, onRepeated: (Int) -> Unit = {}) {
        ensureActive()
        val found = ArrayList<AidokuAmbiguity>()
        KeyPositions(exactKeys).forEachKey { positions ->
            if (positions.size < 2) return@forEachKey
            found.add(AidokuAmbiguity(group, AmbiguityKind.SameKey, positions.toList()))
            losses.add(group, "key", LossReason.AmbiguousIdentity, positions.size)
            positions.forEach(onRepeated)
        }
        if (canon !== exact) KeyPositions(canonicalKeys).forEachKey { positions ->
            if (positions.any { exactKeys[it] != exactKeys[positions.first()] }) found.add(AidokuAmbiguity(group, AmbiguityKind.SameCanonicalKey, positions.toList()))
        }
        ambiguities.addAll(found.sortedBy { it.positions.first() })
    }

    private fun repeatedTitles() {
        for (group in listOf(BackupGroup.Manga, BackupGroup.Library)) {
            val title = titleOf.getValue(group)
            ambiguous(group, title.asKeys(), LongArray(title.size) { canonicalTitle[title[it]].toLong() }) { titleReasons.add(title[it], SameSeriesKey) }
        }
    }

    private fun IntArray.asKeys() = LongArray(size) { this[it].toLong() }

    private fun itemKeys(group: BackupGroup, rows: RowKeys): LongArray = titleOf.getValue(group).let { title -> LongArray(title.size) { pair(title[it], exact[rows.item[it]]) } }

    private fun repeatedItems(group: BackupGroup, rows: RowKeys, itemKeys: LongArray, reason: BlockReason) {
        val title = titleOf.getValue(group)
        val reasons = rowReasons.getValue(group)
        for (row in title.indices) if (!isUsable[rows.item[row]]) reasons.add(row, InvalidIdentity)
        ambiguous(group, itemKeys, LongArray(title.size) { pair(canonicalTitle[title[it]], canon[rows.item[it]]) }) { reasons.add(it, reason) }
    }

    private fun chaptersAndHistory() {
        val hasDetails = BooleanArray(titles.size)
        titleOf.getValue(BackupGroup.Manga).forEach { hasDetails[it] = true }
        val chapterKeys = itemKeys(BackupGroup.Chapters, keys.chapters)
        repeatedItems(BackupGroup.Chapters, keys.chapters, chapterKeys, SameChapterKey)
        val historyKeys = itemKeys(BackupGroup.History, keys.history)
        repeatedItems(BackupGroup.History, keys.history, historyKeys, SameHistoryKey)

        for (group in listOf(BackupGroup.Library, BackupGroup.Chapters, BackupGroup.Trackers)) {
            val title = titleOf.getValue(group)
            unresolved(group, title.indices.filter { !hasDetails[title[it]] })
        }
        val chapters = KeyPositions(chapterKeys)
        val title = titleOf.getValue(BackupGroup.History)
        val reasons = rowReasons.getValue(BackupGroup.History)
        unresolved(
            BackupGroup.History,
            historyKeys.indices.filter { row ->
                val matches = chapters.count(historyKeys[row])
                if (matches > 1) reasons.add(row, AmbiguousChapter)
                matches == 0 || !hasDetails[title[row]]
            },
        )
    }

    private fun unresolved(group: BackupGroup, positions: List<Int>) {
        if (positions.isEmpty()) return
        unresolved[group] = positions.toSet()
        losses.add(group, "reference", LossReason.DanglingReference, positions.size)
    }

    private fun trackers() {
        snapshot.trackers.orEmpty().forEachIndexed { row, tracker ->
            if (!isUsableIdentity(tracker.id) || !isUsableIdentity(tracker.trackerId)) rowReasons.getValue(BackupGroup.Trackers).add(row, InvalidIdentity)
        }
    }

    private fun sources() {
        val rows = keys.sources
        ambiguous(BackupGroup.Sources, LongArray(rows.size) { exact[rows[it]].toLong() }, LongArray(rows.size) { canon[rows[it]].toLong() })
    }

    private fun categories() {
        val rows = snapshot.categories.orEmpty()
        val reasons = rowReasons.getValue(BackupGroup.Categories)
        val plain = rows.indices.filter { !rows[it].isSavedFilter && keys.categories[it] != TextPool.NONE }
        rows.indices.forEach { row ->
            val text = keys.categories[row]
            if (rows[row].isSavedFilter) reasons.add(row, SavedFilter) else if (text == TextPool.NONE || !isUsable[text]) reasons.add(row, InvalidIdentity)
        }
        repeatedCategories(plain, reasons)

        // By exact text: whether the file has the plain category, and why a title may not use it.
        val isKnown = BooleanArray(texts.size)
        val why = IntArray(texts.size)
        plain.forEach { row ->
            val text = exact[keys.categories[row]]
            isKnown[text] = true
            why[text] = why[text] or reasons[row]
        }
        val isLocked = libraryLock(rows, plain, reasons)
        memberships(isKnown, why, isLocked)
    }

    private fun repeatedCategories(plain: List<Int>, reasons: IntArray) {
        ensureActive()
        val first = ambiguities.size
        val exactKeys = LongArray(plain.size) { exact[keys.categories[plain[it]]].toLong() }
        val canonicalKeys = LongArray(plain.size) { canon[keys.categories[plain[it]]].toLong() }
        ambiguous(BackupGroup.Categories, exactKeys, canonicalKeys) { reasons.add(plain[it], AmbiguousCategory) }
        // Saved filters are no part of [plain], so its positions are not the table's.
        for (index in first until ambiguities.size) ambiguities[index] = ambiguities[index].let { it.copy(positions = it.positions.map(plain::get)) }
    }

    /** Withholds what the library lock covers. Returns the locked titles by canonical text, or null without a lock. */
    private fun libraryLock(rows: List<AidokuCategory>, plain: List<Int>, reasons: IntArray): BooleanArray? {
        val locks = snapshot.locks
        if (locks.library == AidokuLock.Off) return null
        if (locks.library == AidokuLock.Unknown || locks.lockedCategories == null) {
            everyTitle = everyTitle or bit(LibraryLockUnknown)
            everyCategory = everyCategory or bit(LibraryLockUnknown)
            return null
        }
        val isLocked = BooleanArray(texts.size)
        val locked = List(keys.lockedCategories.size) { canon[keys.lockedCategories[it]] }
        locked.forEach { isLocked[it] = true }
        for (text in texts.indices) if (isUncertain[text]) isLocked[canon[text]] = true
        val isPlain = BooleanArray(texts.size)
        plain.forEach { isPlain[canon[keys.categories[it]]] = true }
        var isMatched = locked.all { isPlain[it] }
        rows.indices.forEach { row ->
            val text = keys.categories[row]
            if (text == TextPool.NONE || !isLocked[canon[text]]) return@forEach
            reasons.add(row, LibraryLocked)
            if (rows[row].isSavedFilter) isMatched = false
        }
        if (!isMatched) everyTitle = everyTitle or bit(UnmatchedLock)
        return isLocked
    }

    private fun memberships(isKnown: BooleanArray, why: IntArray, isLocked: BooleanArray?) {
        // Under a lock only a title with rows that all list open categories is shown.
        val isHidden = BooleanArray(titles.size) { true }
        titleOf.getValue(BackupGroup.Library).forEach { isHidden[it] = false }
        val hasSpelling = BooleanArray(texts.size)
        for (text in texts.indices) if (isKnown[exact[text]]) hasSpelling[canon[text]] = true
        var start = 0
        var missing = 0
        titleOf.getValue(BackupGroup.Library).forEachIndexed { row, title ->
            val end = keys.membershipEnds[row]
            if (start == end) isHidden[title] = true
            for (index in start until end) {
                val category = keys.memberships[index]
                titleReasons[title] = titleReasons[title] or why[exact[category]]
                if (!isUsable[category]) titleReasons.add(title, InvalidIdentity)
                if (!isKnown[exact[category]]) {
                    titleReasons.add(title, MissingCategory)
                    missing++
                }
                if (isLocked != null && (isLocked[canon[category]] || !hasSpelling[canon[category]])) isHidden[title] = true
            }
            start = end
        }
        losses.add(BackupGroup.Library, "categories", LossReason.DanglingReference, missing)
        if (isLocked == null) return
        hide(isHidden, LibraryLocked)
    }

    /** Adds [reason] to each title in [isHidden] or with an uncertain key, and to its other spellings. */
    private fun hide(isHidden: BooleanArray, reason: BlockReason) {
        val isProtected = BooleanArray(titles.size)
        for (title in titles.indices) if (isHidden[title] || hasUncertainKey[title]) isProtected[canonicalTitle[title]] = true
        for (title in titles.indices) if (isProtected[canonicalTitle[title]]) titleReasons.add(title, reason)
    }

    /** A title outside the library is in the backup only because it was read. */
    private fun historyLock() {
        val reason = when (snapshot.locks.history) {
            AidokuLock.Off -> return
            AidokuLock.On -> HistoryLocked
            AidokuLock.Unknown -> HistoryLockUnknown
        }
        everyHistory = bit(reason)
        val isHidden = BooleanArray(titles.size) { true }
        titleOf.getValue(BackupGroup.Library).forEach { isHidden[it] = false }
        hide(isHidden, reason)
    }

    private companion object {
        const val MAX_MARKS = 100

        /** Starts the pairs from U+1F000. */
        const val FIRST_EMOJI_SURROGATE = '\uD83C'
        val MARKS = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK)
    }
}
