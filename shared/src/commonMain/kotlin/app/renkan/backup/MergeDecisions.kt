package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.ImportAttempt

/** Raised when a released change to the rules of a merge or to [writeDecisions] gives the same decisions another meaning or digest. */
internal const val MERGE_VERSION = 1

/** SHA-256 of the added bytes, which the platform supplies. Each one is used once. */
internal interface DecisionHash {
    fun add(bytes: ByteArray)

    fun add(bytes: ByteArray, offset: Int, length: Int) = add(bytes.copyOfRange(offset, offset + length))

    fun finish(): Sha256
}

/**
 * Writes everything a person decided for [attempt], except its ID, so that equal bytes mean equal decisions. Each value is a frame
 * of its section, whether it is present, its length in eight bytes and the value. Whole numbers take eight bytes, the highest first.
 * A list starts with its count. What has no order of its own is sorted.
 */
internal fun writeDecisions(attempt: ImportAttempt, plan: MergePlan, hash: DecisionHash, ensureActive: () -> Unit) =
    DecisionFrames(plan, hash, ensureActive).write(attempt)

private class DecisionFrames(private val plan: MergePlan, private val hash: DecisionHash, private val ensureActive: () -> Unit) {
    private val facts = plan.facts
    private val snapshot = facts.contents.snapshot
    private var section: Byte = 0

    fun write(attempt: ImportAttempt) {
        val scope = facts.incoming.scope
        val choices = plan.choices
        section(1) { text("renkan.merge"); number(MERGE_VERSION) }
        section(2) { text(attempt.sha256.hex); text(attempt.format.code); number(attempt.adapterVersion); text(attempt.app) }
        section(3) { flag(scope.destination is MergeDestination.Existing); text(attempt.collection.value) }
        section(4) { flag(scope.isSameProfile); flag(scope.isSameDevice); list(scope.excludedSources.sorted(), ::text) }
        section(5) { list(attempt.groups.map { it.code }.sorted(), ::text) }
        section(6) {
            flag(choices.filesExistingTitles)
            flag(choices.fillsMissingReading)
            flag(choices.changesHidden)
            number(plan.hidden.titles)
            number(plan.hidden.filedInHidden)
            flag(choices.createsHiddenCategories)
            number(plan.hidden.newCategories)
            flag(choices.hidesShownTitles)
            number(plan.hidden.newlyHidden)
        }
        section(7) { list(snapshot.categories.indices.toList(), ::category) }
        section(8) { list(choices.items.sortedWith(itemOrder), ::item) }
        section(9) { list(plan.effects, ::effect) }
    }

    private fun category(position: Int) {
        val choice = plan.choices.categories[position]
        val match = facts.categories[position]
        text(
            when (choice) {
                null -> null
                CategoryChoice.Reuse -> "reuse"
                CategoryChoice.Skip -> "skip"
                is CategoryChoice.Rename -> "rename"
            },
        )
        text((choice as? CategoryChoice.Rename)?.name)
        text(match?.exact?.id)
        text(match?.mapped?.id?.value)
        text(match?.live?.id?.value)
    }

    private fun item(item: MergeItem) {
        val title = facts.titles.getOrNull(item.title) as? TitleMatch.Open
        val chapter = item.chapter
        text(item.kind)
        number(item.title)
        number(chapter)
        text((item as? MergeItem.Title)?.value?.code)
        text(if (chapter == null) title?.editionId?.value else title?.chapters?.getOrNull(chapter)?.id?.value)
    }

    private fun effect(effect: MergeEffect) {
        ensureActive()
        when (effect) {
            is MergeEffect.StoreSource -> { text("source"); text(effect.source); text(effect.label); flag(effect.isShown) }
            is MergeEffect.LabelSource -> { text("label"); text(effect.source); text(effect.label) }
            is MergeEffect.StoreCategory -> { text("category"); number(effect.category); text(effect.name); flag(effect.isHidden) }
            is MergeEffect.ReuseCategory -> { text("category_reuse"); number(effect.category); text(effect.live.value) }
            is MergeEffect.StoreTitle -> { text("title"); number(effect.title) }
            is MergeEffect.ChangeTitle -> {
                text("title_change")
                text(effect.edition.value)
                number(effect.title)
                list(effect.values.sorted()) { value(effect.title, it) }
            }
            is MergeEffect.FileTitle -> { text("file_title"); text(effect.edition?.value); number(effect.title); number(effect.category); flag(effect.isFiled) }
            is MergeEffect.StoreChapter -> {
                val number = snapshot.series[effect.title].chapters[effect.chapter].number
                text("chapter")
                text(effect.edition?.value)
                number(effect.title)
                number(effect.chapter)
                number(effect.position)
                number(if (number.isWritten) number.value.toRawBits() else null)
            }
            is MergeEffect.MoveChapter -> { text("move"); text(effect.shift.chapter.value); number(effect.shift.from); number(effect.shift.to) }
            is MergeEffect.SetClaim -> { text("claim"); text(effect.chapter.value); flag(effect.read); number(effect.lastPage); number(effect.generation) }
            is MergeEffect.SetBookmark -> { text("bookmark"); text(effect.chapter.value); flag(effect.bookmarked) }
            is MergeEffect.StoreReading -> { text("reading"); number(effect.title); number(effect.chapter) }
            is MergeEffect.StoreHistory -> {
                val record = snapshot.series[effect.title].history[effect.history]
                text("history")
                text(effect.chapter?.value)
                number(effect.title)
                number(effect.history)
                number(record.lastReadAt.epochMilliseconds)
                number(if (record.durationMilliseconds.isWritten) record.durationMilliseconds.value else null)
            }
            is MergeEffect.StoreSearch -> { text("search"); number(effect.search) }
        }
    }

    private fun value(title: Int, value: TitleValue) {
        val series = snapshot.series[title]
        text(value.code)
        when (value) {
            TitleValue.Title -> text(series.title.value)
            TitleValue.Artist -> text(series.artist)
            TitleValue.Author -> text(series.author)
            TitleValue.Description -> text(series.description)
            TitleValue.Genres -> list(series.genres, ::text)
            TitleValue.Status -> number(series.status.value)
            TitleValue.Notes -> text(series.notes.value)
        }
    }

    private fun section(number: Byte, content: () -> Unit) {
        ensureActive()
        section = number
        content()
    }

    private fun <T> list(values: List<T>, write: (T) -> Unit) {
        number(values.size)
        values.forEach(write)
    }

    private fun text(value: String?) = frame(value?.encodeToByteArray(throwOnInvalidSequence = true))

    private fun flag(value: Boolean?) = frame(value?.let { byteArrayOf(if (it) 1 else 0) })

    private fun number(value: Int?) = number(value?.toLong())

    private fun number(value: Long?) = frame(value?.let(::bigEndian))

    private fun frame(value: ByteArray?) {
        hash.add(byteArrayOf(section, if (value == null) 0 else 1))
        if (value == null) return
        hash.add(bigEndian(value.size.toLong()))
        hash.add(value)
    }

    private fun bigEndian(value: Long) = ByteArray(Long.SIZE_BYTES) { (value ushr (Long.SIZE_BITS - Byte.SIZE_BITS * (it + 1))).toByte() }

    private companion object {
        val itemOrder = compareBy<MergeItem> { it.kind }.thenBy { it.title }.thenBy { it.chapter }.thenBy { (it as? MergeItem.Title)?.value }
    }
}

private val MergeItem.kind: String get() = when (this) {
    is MergeItem.Title -> "title"
    is MergeItem.Claim -> "claim"
    is MergeItem.Bookmark -> "bookmark"
    is MergeItem.History -> "history"
}

private val MergeItem.chapter: Int? get() = when (this) {
    is MergeItem.Title -> null
    is MergeItem.Claim -> chapter
    is MergeItem.Bookmark -> chapter
    is MergeItem.History -> chapter
}

private val TitleValue.code: String get() = when (this) {
    TitleValue.Title -> "title"
    TitleValue.Artist -> "artist"
    TitleValue.Author -> "author"
    TitleValue.Description -> "description"
    TitleValue.Genres -> "genres"
    TitleValue.Status -> "status"
    TitleValue.Notes -> "notes"
}
