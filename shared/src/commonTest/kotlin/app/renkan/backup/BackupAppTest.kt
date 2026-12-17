package app.renkan.backup

import app.renkan.backup.AndroidBackupApp.Komikku
import app.renkan.backup.AndroidBackupApp.Mihon
import app.renkan.backup.AppEvidence.MihonNextUpdate
import app.renkan.backup.AppEvidence.SyncFields
import app.renkan.catalog.ProtoWriter
import app.renkan.catalog.proto
import kotlin.test.Test
import kotlin.test.assertEquals

class BackupAppTest {

    private val komikkuFields = mapOf<String, Fields>(
        "hidden category" to { category("a") { varint(900, 1) } },
        "visible category" to { category("a") { varint(900, 0) } },
        "saved search" to { message(600) { text(1, "a") } },
        "feed" to { message(610) {} },
        "merged" to { series(1, "a") { message(600) { listOf(1, 2, 3, 4, 5).forEach { varint(it, 0) }; text(6, "a"); text(7, "b"); varint(8, 1) } } },
        "gallery metadata" to { series(1, "a") { message(601) {} } },
        "own status" to { series(1, "a") { varint(602, 1) } },
        "own title" to { series(1, "a") { text(800, "b") } },
    )

    private val syncFields = listOf<Fields>(
        { series(1, "a") { varint(106, 1) } },
        { series(1, "a") { varint(109, 1) } },
        { series(1, "a") { chapter("c") { varint(11, 1) } } },
        { series(1, "a") { chapter("c") { varint(12, 1) } } },
    )

    private val nextUpdate: Fields = { series(1, "a") { varint(113, 1) } }

    private suspend fun app(named: AndroidBackupApp? = null, fields: Fields) = decoded(named, fields = fields).snapshot.app

    private fun ProtoWriter.both(first: Fields, second: Fields) {
        message(1) { varint(1, 2); text(2, "other") }
        first()
        second()
    }

    @Test
    fun commonFieldsLeaveTheAppUnknown() = decoding {
        val common: Fields = { series(1, "a") { chapter("c") { varint(4, 0) } } }
        assertEquals(null, app(fields = common))
        assertEquals(Mihon, app(Mihon, common))
        assertEquals(Komikku, app(Komikku, common))
    }

    @Test
    fun komikkuFieldsSelectItsLayoutAndCannotBeForcedToMihon() = decoding {
        komikkuFields.forEach { (name, fields) ->
            assertEquals(Komikku, app(fields = fields), name)
            assertEquals(BackupProblem.AppContradicted, problem(proto(fields), Mihon), name)
            syncFields.forEach { assertEquals(Komikku, app(fields = { both(it, fields) }), name) }
            assertEquals(Komikku, app(fields = { both(nextUpdate, fields) }), name)
        }
    }

    @Test
    fun syncFieldsAloneNeedTheAppBecauseOlderMihonVersionsWroteThem() = decoding {
        syncFields.forEach { fields ->
            assertEquals(BackupDecoding.SourceAppNeeded(setOf(SyncFields), setOf(Mihon, Komikku)), decode(proto(fields)))
            assertEquals(Mihon, app(Mihon, fields))
            assertEquals(Komikku, app(Komikku, fields))
            assertEquals(BackupDecoding.SourceAppNeeded(setOf(MihonNextUpdate, SyncFields), setOf(Mihon, Komikku)), decode(proto { both(nextUpdate, fields) }))
        }
    }

    @Test
    fun nextUpdateSelectsMihonUnlessKomikkuIsNamed() = decoding {
        assertEquals(Mihon, app(fields = nextUpdate))
        val forced = decoded(Komikku, fields = nextUpdate)
        assertEquals(Komikku, forced.snapshot.app)
        assertEquals(listOf(UnusedField(BackupGroup.Series, "113", 1)), forced.report.unusedFields)
    }

    /** The same numbers in another record are unknown fields and say nothing about the app. */
    @Test
    fun numbersCountOnlyWhereTheAppDefinesThem() = decoding {
        assertEquals(
            null,
            app {
                varint(900, 1)
                varint(113, 1)
                varint(109, 1)
                series(1, "a") { varint(900, 1); varint(11, 1); varint(803, 1); chapter("c") { varint(106, 1); varint(600, 1) } }
            },
        )
        assertEquals(BackupProblem.WrongWireType("category", 900, 2), problem(proto { category("a") { text(900, "1") } }))
    }

    @Test
    fun fieldsTheAppDoesNotUseAreKeptAndCountedApartFromLosses() = decoding {
        val fields: Fields = {
            series(1, "a") {
                varint(106, 5)
                varint(109, 6)
                varint(113, 7)
                repeat(3) { number -> chapter("$number") { varint(11, 8); if (number > 0) varint(12, 9) } }
            }
            series(1, "b") { varint(106, 0); varint(113, 0) }
        }
        val unused = mapOf(
            Mihon to listOf(
                UnusedField(BackupGroup.Series, "106", 2),
                UnusedField(BackupGroup.Series, "109", 1),
                UnusedField(BackupGroup.Chapters, "11", 3),
                UnusedField(BackupGroup.Chapters, "12", 2),
            ),
            Komikku to listOf(UnusedField(BackupGroup.Series, "113", 2)),
        )
        for ((app, expected) in unused) {
            val result = decoded(app, fields = fields)
            assertEquals(expected, result.report.unusedFields)
            assertEquals(emptyList(), result.report.losses)
            val (first, second) = result.snapshot.series
            assertEquals(Stated(ImportedTime(5, TimeUnit.EpochSeconds), true), first.changedAt)
            assertEquals(Stated(6L, true), first.version)
            assertEquals(Stated(ImportedTime(7, TimeUnit.EpochMilliseconds), true), first.nextUpdateAt)
            assertEquals(Stated(ImportedTime(8, TimeUnit.EpochSeconds), true), first.chapters.last().changedAt)
            assertEquals(Stated(9L, true), first.chapters.last().version)
            assertEquals(listOf(true, false, true), listOf(second.changedAt, second.version, second.nextUpdateAt).map { it.isWritten })
        }
        assertEquals(emptyList(), decoded { series(1, "a") { chapter("c") } }.report.unusedFields)
    }
}
