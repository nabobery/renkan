package app.renkan.library.storage

/**
 * A library of local chapters with pages, generated in SQLite without the app, so that tests and capacity trials can
 * reach hundreds of thousands of rows in seconds. Identities are lowercase UUIDs, as the app writes them. Each chapter
 * has [revisions] revisions of [pages] pages, a saved place on its latest revision, a completion, a reading time and a
 * file binding. Every tenth chapter is bookmarked. Titles and edition names carry [textLength] characters of text.
 */
data class PageHeavyLibrary(
    val chapters: Int,
    val pages: Int,
    val revisions: Int = 1,
    val chaptersPerSeries: Int = 50,
    val textLength: Int = 0,
) {
    init {
        require(chapters > 0 && pages > 0 && revisions > 0 && chaptersPerSeries > 0 && textLength >= 0)
    }

    val series get() = (chapters + chaptersPerSeries - 1) / chaptersPerSeries

    /** The rows a copy of this library holds, without notes or searches. */
    val rows: Long
        get() = 2L * series + chapters * (1L + revisions + revisions.toLong() * pages + 3) + (chapters + 9) / 10

    /** Fills the empty library at [path], which must already have its schema. */
    fun fill(path: String) {
        val text = if (textLength == 0) "''" else "' ' || substr(replace(hex(zeroblob(${(textLength + 1) / 2})), '00', 'ab'), 1, $textLength)"
        val latest = "(i * $revisions + ${revisions - 1})"
        rawExecute(
            path,
            "BEGIN",
            "INSERT INTO series (id, title) ${numbers(series)} SELECT ${id(1, "i")}, 'Series ' || i || $text FROM n",
            "INSERT INTO edition (id, series_id, name) ${numbers(series)} SELECT ${id(2, "i")}, ${id(1, "i")}, 'Edition' || $text FROM n",
            "INSERT INTO chapter (id, edition_id, number, translation) ${numbers(chapters)} " +
                "SELECT ${id(3, "i")}, ${id(2, "i / $chaptersPerSeries")}, i + 1, 'en' FROM n",
            "INSERT INTO manifest_revision (id, chapter_id, revision, publication_date) ${numbers(chapters.toLong() * revisions)} " +
                "SELECT ${id(4, "i")}, ${id(3, "i / $revisions")}, i % $revisions + 1, '2024-01-01' FROM n",
            "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, width, height, byte_count, orientation) " +
                "${numbers(chapters.toLong() * revisions * pages)} SELECT ${id(5, "i")}, ${id(4, "i / $pages")}, i % $pages, " +
                "printf('Volume %02d/Chapter %05d/%03d.jpg', i / $pages / 100, i / $pages, i % $pages), i % $pages, " +
                "printf('%064x', i), 1600, 2400, 400000 + i % 1000, 1 FROM n",
            "INSERT INTO reading_progress (chapter_id, generation, manifest_revision_id, page_id, page_offset, mode, direction, furthest_page_id, furthest_offset) " +
                "${numbers(chapters)} SELECT ${id(3, "i")}, 1, ${id(4, latest)}, ${id(5, "$latest * $pages")}, 0.5, " +
                "'single_page', 'right_to_left', ${id(5, "$latest * $pages + ${pages - 1}")}, 0.25 FROM n",
            "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) ${numbers(chapters)} SELECT ${id(3, "i")}, 0, ${id(4, latest)} FROM n",
            "INSERT INTO reading_history (chapter_id, read_at) ${numbers(chapters)} SELECT ${id(3, "i")}, 1700000000000 + i FROM n",
            "INSERT INTO chapter_bookmark (chapter_id) ${numbers(chapters)} SELECT ${id(3, "i")} FROM n WHERE i % 10 = 0",
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) ${numbers(chapters)} " +
                "SELECT ${id(6, "i")}, 'file:///library/chapter-' || i || '.cbz', ${id(3, "i")} FROM n",
            "COMMIT",
        )
    }

    private fun numbers(count: Long) = "WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < ${count - 1})"

    private fun numbers(count: Int) = numbers(count.toLong())

    private fun id(kind: Int, number: String) = "printf('%08x-0000-4000-8000-%012x', $kind, $number)"
}
