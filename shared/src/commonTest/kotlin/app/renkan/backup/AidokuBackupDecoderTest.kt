package app.renkan.backup

import app.renkan.library.storage.RemoteChapterListing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AidokuBackupDecoderTest {

    @Test
    fun keysAreExactTextWithinTheirSource() = decoding {
        val composed = "caf\u00E9"
        val decomposed = "cafe\u0301"
        val keys = listOf("book" to SOURCE, "book" to "fixture.b", composed to SOURCE, decomposed to SOURCE, "book " to SOURCE, "BOOK" to SOURCE)
        val result = aidoku(backup("manga" to keys.map { (key, source) -> mangaRow(key, source) }))

        assertEquals(keys.map { (key, source) -> scoped(key, source) }, result.snapshot.manga!!.map { it.key })
        assertEquals(keys.indices.toList(), result.eligible(BackupGroup.Manga))
    }

    @Test
    fun numberedAndScopedSourcesNeverMatch() {
        assertTrue(sourceKeyOrder.compare(numbered(Long.MAX_VALUE), ImportedSourceKey.Scoped("1")) < 0)
        assertFalse(numbered(1) == ImportedSourceKey.Scoped("1"))
        assertTrue(sourceKeyOrder.compare(ImportedSourceKey.Scoped("a"), ImportedSourceKey.Scoped("b")) < 0)
    }

    @Test
    fun bothContainersGiveTheSameRecords() = decoding {
        val root = backup(
            "library" to listOf(libraryRow("book", listOf("Open"))),
            "manga" to listOf(mangaRow("book", more = arrayOf("tags" to listOf("Drama")))),
            "chapters" to listOf(chapterRow("one", more = arrayOf("chapter" to 42.1f, "volume" to -1))),
            "history" to listOf(historyRow("one", more = arrayOf("progress" to 3, "total" to 8))),
            "categories" to listOf("Open"),
            "sources" to listOf(SOURCE),
        )
        val binary = aidoku(plist(root))
        val text = aidoku(json(root).encodeToByteArray())

        assertEquals(AidokuContainer.BinaryPlist, binary.snapshot.container)
        assertEquals(AidokuContainer.Json, text.snapshot.container)
        assertEquals(binary.snapshot.manga, text.snapshot.manga)
        assertEquals(binary.snapshot.chapters, text.snapshot.chapters)
        assertEquals(binary.snapshot.categories, text.snapshot.categories)
        assertEquals(-1f, binary.snapshot.chapters!!.single().volume)
        assertEquals(42.1f, text.snapshot.chapters!!.single().number)
        val times = listOf(binary, text).map { it.snapshot.history!!.single().lastReadAt }
        assertEquals(listOf(TimeEpoch.Since2001, TimeEpoch.Since1970), times.map { it.epoch })
        assertEquals(1_758_307_200_125, times[0].epochMilliseconds)
        assertEquals(1_758_307_200_125, times[1].epochMilliseconds)
    }

    @Test
    fun pagesStayRawWithAnUnknownBase() = decoding {
        val rows = listOf(-1 to 0, 0 to 8, 8 to 8, 12 to 8)
        val result = aidoku(backup("history" to rows.mapIndexed { index, (progress, total) -> historyRow("c$index", more = arrayOf("progress" to progress, "total" to total)) } + historyRow("none")))

        val history = result.snapshot.history!!
        assertEquals(rows.map { (progress, _) -> ImportedPage(progress.toLong(), PageBase.Unknown) } + null, history.map { it.progress })
        assertEquals(rows.map { (_, total) -> total.toLong() } + null, history.map { it.total })
        assertTrue(history.none { it.isCompleted })
    }

    @Test
    fun onlyProvedMarkersMeanAnUnknownTimeAndOnlyInTheirFields() = decoding {
        val distantPast = -63_114_076_800.0
        val unset = -978_285_600.0
        val result = aidoku(
            backup(
                "history" to listOf(distantPast, unset, 0.0, 665_122_680.0, distantPast + 0.5).mapIndexed { index, date -> historyRow("c$index", date = date) },
                "library" to listOf(libraryRow("book", more = arrayOf("dateAdded" to PlistDate(unset), "lastOpened" to PlistDate(distantPast), "lastUpdated" to PlistDate(0.0)))),
            ),
        )
        assertEquals(listOf(true, false, false, false, false), result.snapshot.history!!.map { it.lastReadAt.isUnknown })
        assertNull(result.snapshot.history.first().lastReadAt.epochMilliseconds)
        assertEquals(distantPast, result.snapshot.history.first().lastReadAt.seconds)
        val membership = result.snapshot.library!!.single()
        assertEquals(listOf(true, false, false), listOf(membership.addedAt, membership.openedAt!!, membership.updatedAt).map { it.isUnknown })
        assertEquals(978_307_200_000, membership.updatedAt.epochMilliseconds)
    }

    @Test
    fun jsonMarkersUseTheOtherEpoch() = decoding {
        val text = """{"date":1758307210.25,"history":[{"chapterId":"c","mangaId":"m","sourceId":"s","dateRead":-62135769600,"completed":true}]}"""
        val row = aidoku(text.encodeToByteArray()).snapshot.history!!.single()
        assertTrue(row.lastReadAt.isUnknown)
        assertTrue(row.isCompleted)
    }

    @Test
    fun everyGroupTellsMissingFromEmpty() = decoding {
        val read = mapOf<String, (AidokuSnapshot) -> List<*>?>(
            "manga" to { it.manga }, "library" to { it.library }, "chapters" to { it.chapters }, "history" to { it.history },
            "trackItems" to { it.trackers }, "categories" to { it.categories }, "sources" to { it.sources },
        )
        read.forEach { (present, group) ->
            listOf(plist(backup(present to emptyList<Any>())), json(backup(present to emptyList<Any>())).encodeToByteArray()).forEach { bytes ->
                val snapshot = aidoku(bytes).snapshot
                assertEquals(emptyList<Any?>(), group(snapshot), present)
                (read - present).forEach { (other, missing) -> assertNull(missing(snapshot), "$other with only $present") }
            }
        }
    }

    @Test
    fun orphanHistorySurvivesMissingAndEmptyTables() = decoding {
        val rows = "history" to listOf(historyRow("gone", manga = "removed"))
        listOf(backup(rows), backup(rows, "manga" to emptyList<Any>(), "library" to emptyList<Any>(), "chapters" to emptyList<Any>())).forEach { root ->
            val result = aidoku(root)
            assertEquals(scoped("removed") to "gone", result.snapshot.history!!.single().let { it.series to it.chapterKey })
            assertEquals(setOf(0), result.report.unresolved(BackupGroup.History))
        }
    }

    @Test
    fun rowsKeepFileOrderAndEveryCopy() = decoding {
        val rows = listOf("a" to "First", "b" to "Other", "a" to "Second").map { (key, title) -> mangaRow(key) + ("title" to title) }
        val result = aidoku(backup("manga" to rows, "library" to listOf("a", "b", "a").map { libraryRow(it) }, "chapters" to listOf(chapterRow("one", "a"), chapterRow("one", "b"))))

        assertEquals(listOf("First", "Other", "Second"), result.snapshot.manga!!.map { it.title })
        assertEquals(listOf("a", "b", "a").map { scoped(it) }, result.snapshot.library!!.map { it.series })
        for (group in listOf(BackupGroup.Manga, BackupGroup.Library)) {
            assertEquals(listOf(setOf(BlockReason.SameSeriesKey), emptySet(), setOf(BlockReason.SameSeriesKey)), result.excluded(group))
            assertEquals(listOf(listOf(0, 2)), result.report.ambiguities.filter { it.group == group }.map { it.positions })
        }
        assertEquals(listOf(setOf(BlockReason.SameSeriesKey), emptySet()), result.excluded(BackupGroup.Chapters))
    }

    @Test
    fun aMissingNumberIsNotZero() = decoding {
        val rows = listOf(chapterRow("none"), chapterRow("zero", more = arrayOf("chapter" to 0, "volume" to 0f)), chapterRow("marked", more = arrayOf("chapter" to -1f, "volume" to -1)))
        listOf(plist(backup("chapters" to rows)), json(backup("chapters" to rows)).encodeToByteArray()).forEach { bytes ->
            val chapters = aidoku(bytes).snapshot.chapters!!
            assertEquals(listOf(null, 0f, -1f), chapters.map { it.number })
            assertEquals(listOf(null, 0f, -1f), chapters.map { it.volume })
        }
    }

    @Test
    fun categoriesAndSourcesHaveTwoForms() = decoding {
        val result = aidoku(
            backup(
                "categories" to listOf("Old", mapOf("title" to "New", "sort" to 1, "group" to false), mapOf("title" to "Saved", "sort" to 2, "group" to true, "data" to byteArrayOf(1))),
                "sources" to listOf("plain", mapOf("id" to "custom", "apiVersion" to "\$null", "config" to byteArrayOf(1))),
            ),
        )
        assertEquals(listOf("Old" to false, "New" to false, "Saved" to true), result.snapshot.categories!!.map { it.title to it.isSavedFilter })
        assertEquals(listOf("plain", "custom").map { ImportedSourceKey.Scoped(it) }, result.snapshot.sources)
        assertEquals(1, result.report.losses.single { it.group == BackupGroup.Sources && it.field == "config" }.count)
    }

    @Test
    fun repeatedChaptersWithholdTheirHistory() = decoding {
        val result = aidoku(
            backup(
                "manga" to listOf(mangaRow("book"), mangaRow("book", "fixture.b")),
                "chapters" to listOf(chapterRow("a"), chapterRow("b"), chapterRow("a"), chapterRow("a", source = "fixture.b")),
                "history" to listOf(historyRow("a"), historyRow("b"), historyRow("a", source = "fixture.b")),
            ),
        )
        val repeated = setOf(BlockReason.SameChapterKey)
        assertEquals(listOf(repeated, emptySet(), repeated, emptySet()), result.excluded(BackupGroup.Chapters))
        assertEquals(listOf(setOf(BlockReason.AmbiguousChapter), emptySet(), emptySet()), result.excluded(BackupGroup.History))
        assertEquals(emptySet(), result.report.unresolved(BackupGroup.History))
    }

    @Test
    fun oneOrphanIsUnresolvedAndTwoAreAlsoRepeated() = decoding {
        suspend fun orphans(count: Int) = aidoku(
            backup("manga" to listOf(mangaRow("book")), "chapters" to listOf(chapterRow("a")), "history" to listOf(historyRow("a")) + List(count) { historyRow("gone") }),
        )
        fun dangling(result: BackupDecoding.AidokuDecoded) =
            result.report.losses.single { it.group == BackupGroup.History && it.reason == LossReason.DanglingReference }.count

        val one = orphans(1)
        assertEquals("gone", one.snapshot.history!![1].chapterKey)
        assertEquals(listOf(emptySet(), emptySet()), one.excluded(BackupGroup.History))
        assertEquals(setOf(1), one.report.unresolved(BackupGroup.History))
        assertEquals(1, dangling(one))
        assertEquals(emptyList(), one.report.ambiguities)

        val two = orphans(2)
        val repeated = setOf(BlockReason.SameHistoryKey)
        assertEquals(listOf(emptySet(), repeated, repeated), two.excluded(BackupGroup.History))
        assertEquals(setOf(1, 2), two.report.unresolved(BackupGroup.History))
        assertEquals(2, dangling(two))
        assertEquals(listOf(listOf(1, 2)), two.report.ambiguities.map { it.positions })
    }

    @Test
    fun repeatedMembershipsAreWithheldWhateverTheySay() = decoding {
        val categories = "categories" to listOf("Open", "Private")
        listOf(listOf("Open") to listOf("Private"), listOf("Open") to listOf("Open"), listOf("Open") to null).forEach { (first, second) ->
            val result = aidoku(backup(categories, "manga" to listOf(mangaRow("book"), mangaRow("other")), "library" to listOf(libraryRow("book", first), libraryRow("book", second), libraryRow("other", listOf("Open")))))
            assertEquals(listOf(2), result.eligible(BackupGroup.Library))
            assertEquals(listOf(1), result.eligible(BackupGroup.Manga))
        }
    }

    @Test
    fun aMissingCategoryWithholdsItsTitleEvenWithTheLockOff() = decoding {
        val titles = listOf("alone", "beside", "fine")
        val result = aidoku(
            backup(
                "categories" to listOf("Open"),
                "library" to listOf(libraryRow("alone", listOf("Gone")), libraryRow("beside", listOf("Open", "Gone")), libraryRow("fine", listOf("Open"))),
                "manga" to titles.map { mangaRow(it) },
                "chapters" to titles.map { chapterRow("one", it) },
                "history" to titles.map { historyRow("one", it) },
                "trackItems" to titles.map { trackerRow("t", it) },
            ),
        )
        for (group in listOf(BackupGroup.Library, BackupGroup.Manga, BackupGroup.Chapters, BackupGroup.History, BackupGroup.Trackers)) {
            assertEquals(listOf(setOf(BlockReason.MissingCategory), setOf(BlockReason.MissingCategory), emptySet()), result.excluded(group), "$group")
        }
        assertEquals(listOf(0), result.eligible(BackupGroup.Categories))
    }

    @Test
    fun anOmittedCategoryListIsNotAMissingCategory() = decoding {
        val result = aidoku(backup("categories" to emptyList<Any>(), "library" to listOf(libraryRow("book", categories = null))))
        assertNull(result.snapshot.library!!.single().categories)
        assertEquals(listOf(0), result.eligible(BackupGroup.Library))
    }

    @Test
    fun repeatedCategoriesWithholdTheirMembers() = decoding {
        val result = aidoku(backup("categories" to listOf("Twice", "Once", "Twice"), "library" to listOf(libraryRow("a", listOf("Twice")), libraryRow("b", listOf("Once")))))
        assertEquals(listOf(1), result.eligible(BackupGroup.Categories))
        assertEquals(listOf(setOf(BlockReason.AmbiguousCategory), emptySet()), result.excluded(BackupGroup.Library))
    }

    @Test
    fun aSavedFilterIsNoCategory() = decoding {
        val rows = listOf(filterRow("Shared"), mapOf("title" to "Shared", "sort" to 1, "group" to false), filterRow("Only"))
        val result = aidoku(backup("categories" to rows, "library" to listOf(libraryRow("a", listOf("Shared")), libraryRow("b", listOf("Only")))))
        assertEquals(listOf(true, false, true), result.snapshot.categories!!.map { it.isSavedFilter })
        assertEquals(listOf(emptySet(), setOf(BlockReason.MissingCategory)), result.excluded(BackupGroup.Library))
        assertEquals(listOf(setOf(BlockReason.SavedFilter), emptySet(), setOf(BlockReason.SavedFilter)), result.excluded(BackupGroup.Categories))
        assertEquals(emptyList(), result.report.ambiguities)
    }

    /** The records stay separate here. An export to Aidoku would join them. */
    @Test
    fun keysThatAidokuWouldJoinAreReportedAndKept() = decoding {
        val composed = "caf\u00E9"
        val decomposed = "cafe\u0301"
        val result = aidoku(
            backup(
                "manga" to listOf(mangaRow(decomposed), mangaRow("book"), mangaRow(composed)),
                "chapters" to listOf(chapterRow(composed), chapterRow(decomposed)),
                "history" to listOf(historyRow(decomposed), historyRow(composed)),
                "categories" to listOf(composed, decomposed, "Open"),
            ),
        )
        val groups = listOf(BackupGroup.Manga, BackupGroup.Chapters, BackupGroup.History, BackupGroup.Categories)
        groups.forEach { assertEquals(result.excluded(it).indices.toList(), result.eligible(it), "$it") }
        assertEquals(setOf(AmbiguityKind.SameCanonicalKey), result.report.ambiguities.map { it.kind }.toSet())
        assertEquals(mapOf(BackupGroup.Manga to listOf(0, 2)) + groups.drop(1).associateWith { listOf(0, 1) }, result.report.ambiguities.associate { it.group to it.positions })
    }

    /** History under one spelling is not proof for a chapter under the other. */
    @Test
    fun aReferenceNeverFollowsAnotherSpelling() = decoding {
        val result = aidoku(
            backup(
                "manga" to listOf(mangaRow("book")), "chapters" to listOf(chapterRow("caf\u00E9")), "history" to listOf(historyRow("cafe\u0301")),
                "categories" to listOf("caf\u00E9"), "library" to listOf(libraryRow("other", listOf("cafe\u0301"))),
            ),
        )
        assertEquals(setOf(0), result.report.unresolved(BackupGroup.History))
        assertEquals(listOf(setOf(BlockReason.MissingCategory)), result.excluded(BackupGroup.Library))
    }

    /** The database on iOS cuts text at a NUL character, so two such keys could become one. */
    @Test
    fun anUnusableKeyBlocksItsRowAndWhatRefersToIt() = decoding {
        val invalid = setOf(BlockReason.InvalidIdentity)
        for (bad in listOf("", "  ", "\u0000", "book\u0000", "bo\u0000ok")) {
            val root = backup(
                "manga" to listOf(mangaRow(bad), mangaRow("book"), mangaRow("book", bad)),
                "library" to listOf(libraryRow(bad), libraryRow("book", listOf("Open")), libraryRow("book", source = bad), libraryRow("member", listOf("Open", bad))),
                "chapters" to listOf(chapterRow(bad), chapterRow("a", bad), chapterRow("a"), chapterRow("a", source = bad)),
                "history" to listOf(historyRow(bad), historyRow("a", bad), historyRow("a"), historyRow("a", source = bad)),
                "trackItems" to listOf(trackerRow(bad), trackerRow("t", bad), trackerRow("t"), trackerRow("t") + ("trackerId" to bad)),
                "categories" to listOf(bad, "Open"),
            )
            for (bytes in listOf(plist(root), json(root).encodeToByteArray())) {
                val result = aidoku(bytes)
                assertEquals(listOf(bad, "book", "book"), result.snapshot.manga!!.map { it.key.key })
                assertEquals(listOf(bad, "Open"), result.snapshot.categories!!.map { it.title })
                assertEquals(listOf(invalid, emptySet(), invalid), result.excluded(BackupGroup.Manga))
                assertEquals(listOf(invalid, emptySet(), invalid, invalid), result.excluded(BackupGroup.Library))
                assertEquals(listOf(invalid, invalid, emptySet(), invalid), result.excluded(BackupGroup.Chapters))
                assertEquals(listOf(invalid, invalid, emptySet(), invalid), result.excluded(BackupGroup.History))
                assertEquals(listOf(invalid, invalid, emptySet(), invalid), result.excluded(BackupGroup.Trackers))
                assertEquals(listOf(invalid, emptySet()), result.excluded(BackupGroup.Categories))
            }
        }
    }

    @Test
    fun anUnusableCategoryNameTheBackupDoesNotHoldIsBothInvalidAndMissing() = decoding {
        val result = aidoku(backup("categories" to listOf("Open"), "library" to listOf(libraryRow("book", listOf("Open", "\u0000")), libraryRow("other", listOf("Open")))))
        assertEquals(listOf(setOf(BlockReason.InvalidIdentity, BlockReason.MissingCategory), emptySet()), result.excluded(BackupGroup.Library))
    }

    @Test
    fun onlyKeysTheLibraryCanStoreAreUsable() {
        listOf("book", " book ", "/a?b=c", "\u0001", "\uD83D\uDCD6", "caf\u00E9", "", " ", "\t\n", "\u00A0", "\u0000", "a\u0000b").forEach { key ->
            assertEquals(runCatching { RemoteChapterListing(key) }.isSuccess, isUsableIdentity(key), "${key.map { it.code }}")
        }
    }

    @Test
    fun nothingPrivateIsKeptOrReported() = decoding {
        val canary = "CANARY"
        val result = aidoku(
            backup(
                "manga" to listOf(mangaRow("book", more = arrayOf("cover" to "file:///$canary", "url" to "https://$canary:secret@fixture.invalid/", "$canary-manga" to canary))),
                "sources" to listOf(mapOf("id" to "custom", "config" to canary.encodeToByteArray())),
                "sourceLists" to listOf("https://fixture.invalid/$canary"),
                "vocabulary" to listOf(mapOf("sentence" to canary)),
                "$canary-root" to mapOf("$canary-inner" to canary),
                settings = unlocked + mapOf("Token.$canary" to canary, "custom.$canary" to listOf(canary)),
            ),
        )
        assertFalse(canary in "$result ${result.snapshot} ${result.report.losses} ${result.report.ambiguities}")
        val details = result.snapshot.manga!!.single()
        assertNull(details.coverAddress)
        assertNull(details.address)
        assertNotNull(result.report.losses.single { it.group == BackupGroup.Manga && it.field == "cover" && it.reason == LossReason.NotImported })
        assertEquals(1, result.report.losses.single { it.group == BackupGroup.Manga && it.reason == LossReason.Unrecognised }.count)
        assertEquals(1, result.report.losses.single { it.group == BackupGroup.Backup && it.reason == LossReason.Unrecognised }.count)
    }

    @Test
    fun aRefusalNamesNoValueOrUnknownKey() = decoding {
        listOf(
            """{"date":1,"manga":[],"CANARY":1,"CANARY":2}""" to BackupProblem.MalformedDocument(DocumentFault.RepeatedKey),
            """{"date":1,"manga":[{"id":"CANARY"}]}""" to BackupProblem.InvalidField("manga", "sourceId", FieldFault.Missing),
            """{"date":1,"history":"CANARY"}""" to BackupProblem.InvalidField("backup", "history", FieldFault.WrongType),
            """{"date":1,"manga":[],"CANARY":tru}""" to BackupProblem.MalformedDocument(DocumentFault.Syntax),
        ).forEach { (text, problem) ->
            assertEquals(problem, aidokuProblem(text.encodeToByteArray()), text)
            assertFalse("CANARY" in problem.toString())
        }
    }

    @Test
    fun aMissingRequiredFieldIsRefused() = decoding {
        listOf("id", "sourceId", "title", "status", "nsfw", "viewer").forEach { field ->
            assertEquals(BackupProblem.InvalidField("manga", field, FieldFault.Missing), aidokuProblem(plist(backup("manga" to listOf(mangaRow("book") - field)))))
        }
        assertEquals(BackupProblem.InvalidField("history", "completed", FieldFault.Missing), aidokuProblem(plist(backup("history" to listOf(historyRow("c") - "completed")))))
        assertEquals(BackupProblem.InvalidField("history", "completed", FieldFault.WrongType), aidokuProblem(plist(backup("history" to listOf(historyRow("c") + ("completed" to 1))))))
        assertEquals(BackupProblem.InvalidField("backup", "date", FieldFault.InvalidValue), aidokuProblem(plist(backup("manga" to emptyList<Any>()) + ("date" to PlistDate(Double.NaN)))))
    }
}
