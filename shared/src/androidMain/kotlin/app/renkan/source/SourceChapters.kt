package app.renkan.source

import eu.kanade.tachiyomi.source.model.SChapter

/** Extensions name the groups in the list when their app offers one, and older ones all in one text. */
internal fun SChapter.toListed() = ListedChapter(
    url, name, chapter_number.takeIf { it >= 0 },
    scanlators.ifEmpty { listOfNotNull(scanlator) }.filter { it.isNotBlank() }.take(SourceWire.MAX_GROUPS),
)

/** The chapter as the source listed it, since one may need the groups or the number to find its pages. */
internal fun ListedChapter.toSource(): SChapter = SChapter.create().also { chapter ->
    chapter.url = key
    chapter.name = name
    chapter.chapter_number = number ?: -1f
    chapter.scanlators = groups
    chapter.scanlator = groups.joinToString(", ").ifEmpty { null }
}
