package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.ImportAttempt
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.MergeBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Which decisions a digest tells apart. Version 1 is stored in libraries, so its bytes never change. */
class MergeDecisionTest {
    private val attempt = ImportAttempt(ImportAttemptId("x"), someCollection, ImportFormat.Android, Sha256("b".repeat(64)), 1, "komikku", emptySet())

    private fun frames(plan: MergePlan, attempt: ImportAttempt = this.attempt): String =
        TestDecisionHash().also { hash -> writeDecisions(attempt.copy(groups = plan.choices.groups.intersect(SupportedGroups).mapTo(HashSet()) { it.importGroup() }), plan, hash) {} }.hex

    /** Also for a scope that is missing an answer, which a comparison would not accept. */
    private suspend fun plan(contents: BackupContents, library: FakeLibrary = FakeLibrary(), choices: MergeChoices = consenting(T), scope: MergeScope = into()): MergePlan {
        val incoming = IncomingRecords(contents, scope) {}
        return MergePlan(MergeFacts(incoming, incoming.read(library, MergeBudget(amplyLimited) {}) as IncomingRecords.Read) {}, choices)
    }

    @Test
    fun theFramesOfVersionOneStayTheSame() = decoding {
        val contents = komikku {
            category("K", 1)
            series(7, "s") { text(4, "B"); chapter("c") { float(9, 1f) }; chapter("d") { float(9, -0f) }; message(104) { text(1, "c"); varint(2, 5) } }
            source(7, "Site")
        }
        val library = FakeLibrary(
            mapOf(storedTitle("s", storedChapter("c", 0, number = 1f, history = ImportedHistoryFacts(1, null)), facts = ImportedTitleFacts("7", "s", artist = "A"))), live = listOf(live("k", "K")),
        )
        val choices = MergeChoices(setOf(H, T)).change(fillsMissingReading = true, categories = mapOf(0 to CategoryChoice.Rename("漫")), items = setOf(MergeItem.Title(0, TitleValue.Artist), MergeItem.History(0, 0)))
        val known = plan(contents, library, choices, into(setOf("9")))
        assertEquals(listOf("ChangeTitle", "StoreChapter", "StoreHistory", "LabelSource"), known.effects.map { "$it" })
        // Written down from the rules of the format by other means, not copied from a run.
        val expected = "0101000000000000000c72656e6b616e2e6d6572676501010000000000000008000000000000000102010000000000000040626262626262626262626262626262626262626262626262626262626262" +
            "6262626262626262626262626262626262626262626262626262626262626262626202010000000000000007616e64726f6964020100000000000000080000000000000001020100000000000000076b" +
            "6f6d696b6b750301000000000000000101030100000000000000016104010000000000000001010401000000000000000101040100000000000000080000000000000001040100000000000000013905" +
            "010000000000000008000000000000000205010000000000000007686973746f7279050100000000000000067469746c6573060100000000000000010006010000000000000001010601000000000000" +
            "0001000601000000000000000800000000000000000601000000000000000800000000000000000601000000000000000100060100000000000000080000000000000000060100000000000000010006" +
            "01000000000000000800000000000000000701000000000000000800000000000000010701000000000000000672656e616d6507010000000000000003e6bcab07000700070100000000000000016b08" +
            "010000000000000008000000000000000208010000000000000007686973746f727908010000000000000008000000000000000008010000000000000008000000000000000008000801000000000000" +
            "000469642d63080100000000000000057469746c650801000000000000000800000000000000000800080100000000000000066172746973740801000000000000000469642d73090100000000000000" +
            "0800000000000000040901000000000000000c7469746c655f6368616e67650901000000000000000469642d730901000000000000000800000000000000000901000000000000000800000000000000" +
            "0109010000000000000006617274697374090100000000000000014209010000000000000007636861707465720901000000000000000469642d73090100000000000000080000000000000000090100" +
            "00000000000008000000000000000109010000000000000008000000000000000109010000000000000008ffffffff8000000009010000000000000007686973746f7279090100000000000000046964" +
            "2d630901000000000000000800000000000000000901000000000000000800000000000000000901000000000000000800000000000000050900090100000000000000056c6162656c09010000000000" +
            "000001370901000000000000000453697465"
        assertEquals(expected, frames(known))
    }

    private suspend fun oneTitle(): BackupContents = komikku { category("K", 1); series(7, "s") { text(4, "B"); chapter("c") { varint(6, 3) } } }

    /** Names of the members, as a data class prints them. */
    private fun members(value: Any) = Regex("(\\w+)=").findAll("$value").map { it.groupValues[1] }.toSet()

    @Test
    fun everyPartOfTheScopeAndTheChoicesCounts() = decoding {
        val contents = oneTitle()
        val scope = MergeScope(null, isSameProfile = false, isSameDevice = false, emptySet())
        val scopes = mapOf(
            "destination" to scope.copy(destination = MergeDestination.Existing(someCollection)), "isSameProfile" to scope.copy(isSameProfile = true),
            "isSameDevice" to scope.copy(isSameDevice = true), "excludedSources" to scope.copy(excludedSources = setOf("9")),
        )
        assertEquals(members(scope), scopes.keys)
        val choices = MergeChoices(emptySet())
        val changes = mapOf(
            "groups" to choices.change(groups = setOf(Q)), "fillsMissingReading" to choices.change(fillsMissingReading = true), "filesExistingTitles" to choices.change(filesExistingTitles = true),
            "changesHidden" to choices.change(changesHidden = true), "createsHiddenCategories" to choices.change(createsHiddenCategories = true), "hidesShownTitles" to choices.change(hidesShownTitles = true),
            "categories" to choices.change(categories = mapOf(0 to CategoryChoice.Skip)), "items" to choices.change(items = setOf(MergeItem.Claim(0, 0))),
        )
        // Only the count of changes made is left out, since the same decisions can be reached in many ways.
        assertEquals(members(choices) - "revision", changes.keys)
        val same = frames(plan(contents, scope = scope, choices = choices))
        assertEquals(same, frames(plan(contents, scope = scope, choices = choices.change().change())))
        val all = scopes.mapValues { frames(plan(contents, scope = it.value, choices = choices)) } + changes.mapValues { frames(plan(contents, scope = scope, choices = it.value)) } + ("same" to same)
        assertEquals(all.size, all.values.distinct().size, "${all.entries.groupBy { it.value }.values.filter { it.size > 1 }.map { twins -> twins.map { it.key } }}")
    }

    @Test
    fun everyPartOfTheAttemptCountsExceptItsId() = decoding {
        val plan = plan(oneTitle())
        val others = listOf(
            attempt, attempt.copy(collection = ImportCollectionId("b")), attempt.copy(sha256 = Sha256("c".repeat(64))), attempt.copy(adapterVersion = 2),
            attempt.copy(app = null), attempt.copy(app = "mihon"),
        )
        assertEquals(others.size, others.map { frames(plan, it) }.distinct().size)
        assertEquals(frames(plan), frames(plan, attempt.copy(id = ImportAttemptId("y"))))
    }

    @Test
    fun aChoiceForACategoryTheFileLacksIsRefused() = decoding {
        for (position in listOf(-1, 1)) {
            val plan = plan(oneTitle(), choices = consenting(T).change(categories = mapOf(position to CategoryChoice.Skip)))
            assertFailsWith<IllegalArgumentException> { ReviewedMerge.of(plan, attempt.sha256, null, attempt.id, null, amplyLimited, TestDecisionHash()) }
        }
    }

    @Test
    fun theOrderOfChoosingDoesNotCount() = decoding {
        val contents = oneTitle()
        val items = listOf(MergeItem.Title(0, TitleValue.Artist), MergeItem.Title(0, TitleValue.Title), MergeItem.History(0, 0), MergeItem.Bookmark(0, 0), MergeItem.Claim(0, 0))
        val groups = listOf(T, K, R, H, Q)
        suspend fun of(items: List<MergeItem>, groups: List<PreviewGroup>, excluded: List<String>) =
            frames(plan(contents, choices = MergeChoices(groups.toSet()).change(items = items.toSet()), scope = into(excluded.toSet())))
        assertEquals(of(items, groups, listOf("8", "9")), of(items.reversed(), groups.reversed(), listOf("9", "8")))
        assertEquals(items.size + 1, (items.map { of(items - it, groups, emptyList()) } + of(items, groups, emptyList())).distinct().size)
    }

    @Test
    fun whatIsWrittenAndWhereCounts() = decoding {
        val accepting = consenting(T, K, R, H)
        suspend fun distinct(vararg frames: suspend () -> String) = assertEquals(frames.size, frames.map { it() }.distinct().size)
        fun stored(edition: String) = storedTitle(edition).second
        // The same decision about another stored title, chapter or category.
        val contents = oneTitle()
        suspend fun swapped(vararg pairs: Pair<String, String>) = frames(plan(komikku { for (key in listOf("x", "y")) series(7, key) { text(4, "B") } }, FakeLibrary(pairs.associate { (key, edition) -> ("7" to key) to stored(edition) }), consenting(T).change(items = setOf(MergeItem.Title(0, TitleValue.Artist)))))
        distinct({ swapped("x" to "1", "y" to "2") }, { swapped("x" to "2", "y" to "1") })
        suspend fun category(id: String) = frames(plan(contents, FakeLibrary(live = listOf(live(id, "K"))), accepting.change(categories = mapOf(0 to CategoryChoice.Reuse))))
        distinct({ category("k") }, { category("l") })
        suspend fun renamed(name: String) = frames(plan(contents, FakeLibrary(live = listOf(live("k", "K"))), accepting.change(categories = mapOf(0 to CategoryChoice.Rename(name)))))
        distinct({ renamed("a") }, { renamed("b") }, { renamed("") })
        suspend fun genres(vararg genres: String) = frames(plan(komikku { series(7, "s") { for (genre in genres) text(7, genre) } }, FakeLibrary(mapOf(storedTitle("s"))), consenting(T).change(items = setOf(MergeItem.Title(0, TitleValue.Genres)))))
        distinct({ genres("ab", "c") }, { genres("a", "bc") }, { genres("abc") }, { genres("c", "ab") }, { genres("abc", "") })
        suspend fun number(number: Float?) = frames(plan(komikku { series(7, "s") { chapter("c") { number?.let { float(9, it) } } } }))
        distinct({ number(null) }, { number(0f) }, { number(-0f) }, { number(Float.fromBits(0x7fc00001)) }, { number(Float.NaN) })
    }

    @Test
    fun theHiddenNumbersThatWereAgreedToCount() = decoding {
        suspend fun plan(hidden: Int, agreed: Boolean) = plan(
            komikku { category("Secret", 1) { varint(900, 1) }; for (at in 0 until hidden) series(7, "n$at") { varint(17, 1) } },
            FakeLibrary(live = listOf(live("x", "Secret", hidden = true)), baselines = listOf(baseline("b", "x", "Secret", hidden = true))), MergeChoices(setOf(K, T)).change(changesHidden = agreed),
        )
        val few = plan(1, false)
        val many = plan(2, false)
        assertTrue(few.effects.isEmpty() && many.effects.isEmpty())
        assertEquals(1 to 2, few.hidden.filedInHidden to many.hidden.filedInHidden)
        assertNotEquals(frames(few), frames(many))
        assertNotEquals(frames(many), frames(plan(2, true)))
    }
}
