package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ClaimedPlaceTest {

    private fun facts(
        format: ImportFormat? = ImportFormat.Android,
        storedPage: Long? = 5,
        claimedRead: Boolean? = false,
        claimActive: Boolean = true,
        match: ClaimedMatch = ClaimedMatch.Source,
        importedTranslation: String? = "Group",
        linkedTranslation: String? = "Group",
        revisions: List<Int> = listOf(1),
        pageCount: Int = 20,
        readHere: Boolean = false,
    ) = ClaimedPlaceFacts(
        format = format,
        storedPage = storedPage,
        claimedRead = claimedRead,
        claimActive = claimActive,
        match = match,
        importedTranslation = importedTranslation,
        linkedTranslation = linkedTranslation,
        revisions = revisions,
        pageCount = pageCount,
        readHere = readHere,
    )

    @Test
    fun theBaselineOffersItsStoredPage() {
        assertEquals(5, facts().page())
    }

    @Test
    fun aChapterInAnotherFormatOffersNothing() {
        assertNull(facts(format = null).page())
    }

    @Test
    fun aMissingStoredPageOffersNothing() {
        assertNull(facts(storedPage = null).page())
    }

    @Test
    fun aStoredPageOfZeroOffersNothing() {
        assertNull(facts(storedPage = 0).page())
    }

    @Test
    fun aStoredPageOfOneOffersOne() {
        assertEquals(1, facts(storedPage = 1).page())
    }

    @Test
    fun theSecondToLastPageIsOffered() {
        assertEquals(18, facts(storedPage = 18).page())
    }

    @Test
    fun thePageBeforeThePageCountOffersNothing() {
        assertNull(facts(storedPage = 19).page())
    }

    @Test
    fun aStoredPageAtThePageCountOffersNothing() {
        assertNull(facts(storedPage = 20).page())
    }

    @Test
    fun aNegativeStoredPageOffersNothing() {
        assertNull(facts(storedPage = -1).page())
    }

    @Test
    fun theLargestLongOffersNothing() {
        assertNull(facts(storedPage = Long.MAX_VALUE).page())
    }

    @Test
    fun aStoredPageBeyondIntRangeOffersNothing() {
        assertNull(facts(storedPage = Int.MAX_VALUE.toLong() + 1, pageCount = Int.MAX_VALUE).page())
    }

    @Test
    fun chaptersOfOneOrTwoPagesOfferNothing() {
        for (pageCount in 1..2) {
            for (storedPage in 0..2) {
                assertNull(facts(storedPage = storedPage.toLong(), pageCount = pageCount).page())
            }
        }
    }

    @Test
    fun aThreePageChapterOffersOnlyItsMiddlePage() {
        assertNull(facts(storedPage = 0, pageCount = 3).page())
        assertEquals(1, facts(storedPage = 1, pageCount = 3).page())
        assertNull(facts(storedPage = 2, pageCount = 3).page())
    }

    @Test
    fun aClaimThatIsNotActiveOffersNothing() {
        assertNull(facts(claimActive = false).page())
    }

    @Test
    fun aChapterTheBackupReadOffersNothing() {
        assertNull(facts(claimedRead = true).page())
    }

    @Test
    fun aClaimThatDoesNotSayWhetherItWasReadStillOffers() {
        assertEquals(5, facts(claimedRead = null).page())
    }

    @Test
    fun aChapterWithNoMatchOffersNothing() {
        assertNull(facts(match = ClaimedMatch.None).page())
    }

    @Test
    fun aChosenFileThatStatesNoTranslationOffers() {
        assertEquals(
            5,
            facts(
                match = ClaimedMatch.ChosenFile,
                importedTranslation = null,
                linkedTranslation = null,
            ).page(),
        )
    }

    @Test
    fun aChosenFileThatStatesATranslationOffersNothing() {
        assertNull(
            facts(
                match = ClaimedMatch.ChosenFile,
                importedTranslation = "Group",
                linkedTranslation = null,
            ).page(),
        )
    }

    @Test
    fun translationsThatDifferByCaseOfferNothing() {
        assertNull(facts(importedTranslation = "Group", linkedTranslation = "group").page())
    }

    @Test
    fun anEmptyTranslationAgreesWithNoTranslation() {
        assertEquals(5, facts(importedTranslation = "", linkedTranslation = null).page())
    }

    @Test
    fun aBlankTranslationAgreesWithNoTranslation() {
        assertEquals(5, facts(importedTranslation = "  ", linkedTranslation = null).page())
    }

    @Test
    fun aLongerTranslationOffersNothing() {
        assertNull(facts(importedTranslation = "Group", linkedTranslation = "Group, Other").page())
    }

    @Test
    fun aChapterWithoutRevisionsOffersNothing() {
        assertNull(facts(revisions = emptyList()).page())
    }

    @Test
    fun aChapterWithMoreThanOneRevisionOffersNothing() {
        assertNull(facts(revisions = listOf(1, 2)).page())
    }

    @Test
    fun aChapterAtTheSecondRevisionOffersNothing() {
        assertNull(facts(revisions = listOf(2)).page())
    }

    @Test
    fun aChapterReadHereOffersNothing() {
        assertNull(facts(readHere = true).page())
    }
}
