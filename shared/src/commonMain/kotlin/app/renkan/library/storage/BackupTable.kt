package app.renkan.library.storage

internal enum class BackupType { Text, Integer, Real }

internal class BackupColumn(
    val name: String,
    val type: BackupType,
    val nullable: Boolean,
    val derived: Boolean = false,
)

private fun text(name: String) = BackupColumn(name, BackupType.Text, false)
private fun optionalText(name: String) = BackupColumn(name, BackupType.Text, true)
private fun integer(name: String) = BackupColumn(name, BackupType.Integer, false)
private fun optionalInteger(name: String) = BackupColumn(name, BackupType.Integer, true)
private fun offset(name: String) = BackupColumn(name, BackupType.Real, true)
private fun origin(optional: Boolean = false) = BackupColumn("origin", BackupType.Integer, optional, derived = true)

/** Only these fields can leave the library. An origin groups records within a copy without storing the key used to connect. */
internal enum class BackupTable(val table: String, vararg fields: BackupColumn) {
    Series("series", text("id"), text("title"), origin(optional = true)),
    Edition("edition", text("id"), text("series_id"), optionalText("name"), integer("favorite"), optionalInteger("removed_at")),
    Chapter("chapter", text("id"), text("edition_id"), optionalText("number"), optionalText("translation")),
    Revision("manifest_revision", text("id"), text("chapter_id"), integer("revision"), optionalText("publication_date")),
    Page(
        "page", text("id"), text("manifest_revision_id"), integer("ordinal"), text("entry_name"),
        optionalInteger("source_ordinal"), optionalText("content_sha256"), optionalText("failure"),
        optionalInteger("width"), optionalInteger("height"), optionalInteger("byte_count"), optionalInteger("orientation"),
    ),
    Progress(
        "reading_progress", text("chapter_id"), integer("generation"), optionalText("manifest_revision_id"),
        optionalText("page_id"), offset("page_offset"), optionalText("mode"), optionalText("direction"),
        optionalText("furthest_page_id"), offset("furthest_offset"),
    ),
    Completion("chapter_completion", text("chapter_id"), integer("generation"), text("manifest_revision_id")),
    Bookmark("chapter_bookmark", text("chapter_id")),
    History("reading_history", text("chapter_id"), integer("read_at")),
    Category("category", text("id"), text("name"), integer("hidden")),
    Membership("edition_category", text("edition_id"), text("category_id")),
    RemoteEdition("remote_edition", text("edition_id"), origin(), integer("refreshed_at"), integer("added")),
    RemoteChapter("remote_chapter", text("chapter_id"), text("edition_id"), optionalText("name"), integer("position"), integer("listed")),
    RemoteGroup("remote_chapter_group", text("chapter_id"), integer("position"), text("name")),
    Collection("import_collection", text("id"), text("format")),
    ImportedSource("imported_source", text("collection_id"), origin(), optionalText("label"), optionalText("shown_label")),
    ImportedEdition(
        "imported_edition", text("edition_id"), text("collection_id"), origin(), integer("added"), optionalInteger("in_library"),
        optionalText("title"), optionalText("artist"), optionalText("author"), optionalText("description"), optionalInteger("status"),
        optionalText("notes"), optionalInteger("added_at_ms"), optionalInteger("membership_changed_at_s"), optionalInteger("changed_at_s"),
        optionalInteger("legacy_viewer"), optionalInteger("viewer_flags"), optionalInteger("chapter_flags"), optionalInteger("update_strategy"),
        optionalInteger("has_details"),
    ),
    ImportedText("imported_edition_text", text("edition_id"), text("kind"), integer("position"), text("value")),
    ImportedChapter(
        "imported_chapter", text("chapter_id"), text("edition_id"), integer("position"), optionalInteger("source_order"),
        optionalText("name"), optionalText("translation"), optionalInteger("number_bits"), optionalInteger("fetched_at_ms"),
        optionalInteger("uploaded_at_ms"), optionalInteger("changed_at_s"), integer("generation"), optionalInteger("read"),
        optionalInteger("bookmarked"), optionalInteger("last_page"), optionalInteger("read_at"), optionalInteger("read_duration_ms"),
    ),
    ImportedCategory(
        "imported_category", text("id"), text("collection_id"), optionalText("category_id"), text("name"),
        optionalInteger("source_order"), optionalInteger("source_category_id"), optionalInteger("flags"), optionalInteger("hidden"),
    ),
    ImportedMembership("imported_edition_category", text("collection_id"), text("edition_id"), text("imported_category_id")),
    Receipt(
        "import_receipt", text("attempt_id"), text("collection_id"), text("content_sha256"), integer("adapter_version"),
        optionalText("app"), integer("applied_at"), text("mode"), optionalInteger("merge_version"), optionalText("decision_sha256"),
    ),
    ReceiptGroup("import_receipt_group", text("attempt_id"), text("name")),
    ReceiptCount("import_receipt_count", text("attempt_id"), text("record"), text("outcome"), integer("count")),
    Commit("import_commit", integer("sequence"), text("attempt_id")),
    ImportedSearch(
        "imported_saved_search", text("id"), text("collection_id"), origin(), integer("source_written"),
        text("name"), optionalText("query"), optionalText("filters"),
    ),
    Search("saved_search", text("id"), origin(), text("name"), text("query")),
    Filter(
        "saved_search_filter", text("search_id"), integer("position"), text("kind"), optionalText("label"),
        optionalInteger("number"), optionalInteger("among"), optionalInteger("ascending"),
    ),
    FilterStep("saved_search_filter_step", text("search_id"), integer("position"), integer("depth"), text("name"), integer("earlier"), integer("among")),
    ;

    val columns = fields.toList()
}

internal data class BackupRow(val kind: BackupTable, val values: List<Any?>) {
    operator fun get(name: String): Any? = values[kind.columns.indexOfFirst { it.name == name }]
}

internal data class BackupSelection(val notes: Boolean = false, val searches: Boolean = false)

internal data class SnapshotLimits(val rows: Int, val textBytes: Long) {
    init {
        require(rows >= 0 && textBytes >= 0)
    }
}

internal class SnapshotTooLargeException : Exception()
