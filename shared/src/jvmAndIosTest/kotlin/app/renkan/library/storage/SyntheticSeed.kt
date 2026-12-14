package app.renkan.library.storage

/**
 * A small invented library: two editions with eight chapters and 23 pages in all.
 *
 * References use a `local/<series title>/<chapter file>` layout. Both editions contain a file named
 * `Ch. 41.cbz`, and the Standard edition has two translations of chapter 42 and a chapter 42.5.
 */
object SyntheticSeed {

    val standard = edition(
        title = "Renkan Fixture Seed - Standard Edition",
        editionName = "Standard",
        SeedChapter("Ch. 41.cbz", "41", null, pages = 3),
        SeedChapter("Ch. 42 - Translation A.cbz", "42", "A", pages = 3),
        SeedChapter("Ch. 42 - Translation B.cbz", "42", "B", pages = 3),
        SeedChapter("Ch. 42.5 - Extra.cbz", "42.5", null, pages = 2),
        SeedChapter("Ch. 43.cbz", "43", null, pages = 3),
    )

    val collector = edition(
        title = "Renkan Fixture Seed - Collector Edition",
        editionName = "Collector",
        SeedChapter("Ch. 41.cbz", "41", null, pages = 3),
        SeedChapter("Ch. 42.cbz", "42", null, pages = 3),
        SeedChapter("Ch. 43.cbz", "43", null, pages = 3),
    )

    val editions = listOf(standard, collector)

    /** What [shape] returns after importing [editions] once. */
    fun expectedShape(): List<String> = buildList {
        for (edition in editions) {
            add("series title=${edition.seriesTitle} source=null")
            add("  edition name=${edition.editionName}")
            for (chapter in edition.chapters) {
                add("    chapter number=${chapter.number} translation=${chapter.translation}")
                add("      revision 1 date=null")
                chapter.pageNames.forEachIndexed { ordinal, name ->
                    add("        page $ordinal $name source=$ordinal sha256=null failure=null")
                }
            }
        }
        for (edition in editions) {
            add("binding ${edition.containerReference} edition modified=null")
            edition.chapters.forEach { add("binding ${it.fileReference} chapter modified=null") }
        }
    }

    private class SeedChapter(val file: String, val number: String, val translation: String?, val pages: Int)

    private fun edition(title: String, editionName: String, vararg chapters: SeedChapter): LocalEditionImport {
        val container = "local/$title"
        return LocalEditionImport(
            seriesTitle = title,
            editionName = editionName,
            containerReference = container,
            chapters = chapters.map { chapter ->
                LocalChapterImport(
                    fileReference = "$container/${chapter.file}",
                    number = chapter.number,
                    translation = chapter.translation,
                    pages = (1..chapter.pages).map { "$it.png" }.asPages(),
                )
            },
        )
    }
}

/** An edition with one single-page chapter under references that no other test uses. */
fun singleChapterEdition(title: String, referencePrefix: String, source: SourceReference? = null) =
    LocalEditionImport(
        seriesTitle = title,
        editionName = null,
        containerReference = referencePrefix,
        chapters = listOf(LocalChapterImport("$referencePrefix/chapter.cbz", "1", null, pagesNamed("1.png"))),
        source = source,
    )
