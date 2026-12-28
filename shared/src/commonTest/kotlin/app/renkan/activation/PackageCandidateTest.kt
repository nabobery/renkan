package app.renkan.activation

import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.PackageHost
import app.renkan.catalog.PackageSupport
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.UnsupportedReason
import app.renkan.library.storage.RepositoryId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class PackageCandidateTest {

    private val repositoryKey = Sha256("ab".repeat(32))
    private val otherKey = Sha256("cd".repeat(32))
    private val bytes = Sha256("01".repeat(32))
    private val otherBytes = Sha256("02".repeat(32))
    private val repository = RepositoryId("r1")
    private val otherRepository = RepositoryId("r2")
    private val one = "app.example.one"
    private val two = "app.example.two"

    private fun inspected(
        packageName: String = one,
        versionCode: Long = 20,
        library: String? = "1.6",
        signers: Set<Sha256> = setOf(repositoryKey),
        digest: Sha256 = bytes,
        contentWarning: ContentWarning = ContentWarning.Safe,
    ) = InspectedPackage(packageName, versionCode, library, signers, digest, contentWarning, listOf("$packageName.Main"), format = PackageFormat.Apk)

    private fun catalog(library: String = "1.6", versionCode: Long = 20, signingKey: String = repositoryKey.hex, contentWarning: Long = 1): SourceCatalog {
        val index = CatalogFixtures.store(
            listOf(
                extension(one, listOf(source(11)), library = library, versionCode = versionCode, contentWarning = contentWarning),
                extension(two, listOf(source(21)), library = library, versionCode = versionCode),
            ),
            signingKey = signingKey,
        )
        return assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog
    }

    private fun candidate(
        packageName: String = one,
        catalog: SourceCatalog = catalog(),
        repositoryId: RepositoryId = repository,
        stagedDigest: Sha256 = bytes,
        inspected: InspectedPackage = inspected(packageName, 20, "1.6", setOf(repositoryKey), bytes),
    ) = PackageCandidate(repositoryId, catalog.repository, catalog.packages.single { it.packageName == packageName }, stagedDigest, inspected)

    private val approval = PackageApproval(repository, one, repositoryKey, 20, bytes, PackageFormat.Apk)
    private val olderApproval = approval.copy(versionCode = 19, digest = otherBytes)

    private fun PackageCandidate.problems(held: HeldVersions = HeldVersions(), approval: PackageApproval? = this@PackageCandidateTest.approval) =
        assertIs<CandidateVerdict.Rejected>(evaluate(approval, held)).problems

    private fun PackageCandidate.question(approval: PackageApproval?, held: HeldVersions = HeldVersions()) =
        assertIs<CandidateVerdict.NeedsApproval>(evaluate(approval, held))

    private fun PackageCandidate.assertEligible(approval: PackageApproval?, held: HeldVersions = HeldVersions()) =
        assertIs<CandidateVerdict.Eligible>(evaluate(approval, held))

    @Test
    fun eachHostConsidersOnlyItsOwnArtifact() {
        val both = candidate().listed
        val jar = both.copy(apkUrl = "")
        val apk = both.copy(jarUrl = " ")
        assertEquals(both.jarUrl, both.offer(PackageHost.Desktop)?.url)
        assertEquals(both.apkUrl, both.offer(PackageHost.Android)?.url)
        assertEquals(PackageSupport.Supported, jar.support(PackageHost.Desktop))
        assertEquals(PackageSupport.Supported, apk.support(PackageHost.Android))
        assertNull(jar.offer(PackageHost.Android))
        assertNull(apk.offer(PackageHost.Desktop))
        assertNull(both.offer(PackageHost.Other))
        assertEquals(
            PackageSupport.Unsupported(listOf(UnsupportedReason.ExtensionLibrary("1.7"))),
            jar.copy(extensionLibrary = "1.7").support(PackageHost.Desktop),
        )
    }

    @Test
    fun desktopChecksTheSignedVersionNameAndRequiresItsOwnApproval() {
        val android = candidate()
        val jar = android.copy(
            listed = android.listed.copy(apkUrl = ""),
            inspected = android.inspected.copy(format = PackageFormat.Jar, versionName = android.listed.versionName),
        )
        val request = jar.question(approval).request
        assertEquals(PackageFormat.Jar, request.format)
        jar.question(olderApproval)
        jar.assertEligible(request)
        android.question(request)
        jar.copy(listed = android.listed.copy(jarUrl = "")).problems(approval = request)
        jar.copy(inspected = jar.inspected.copy(versionName = "1.6.2")).problems(approval = request)
        jar.copy(inspected = jar.inspected.copy(versionName = null)).problems(approval = request)
    }

    @Test
    fun firstUseAsksAndTheStoredAnswerIsEnough() {
        val question = candidate().question(approval = null)

        assertEquals(listOf<ApprovalReason>(ApprovalReason.NotYetApproved), question.reasons)
        assertEquals(approval, question.request)
        candidate().assertEligible(question.request, HeldVersions())
    }

    @Test
    fun approvalCoversANewerVersionFromTheSameRepositoryAndSigner() {
        val older = HeldPackage(19, otherBytes)
        candidate().assertEligible(olderApproval, HeldVersions(older, older))
    }

    @Test
    fun approvingOnePackageDoesNotApproveAnotherWithTheSameSigner() {
        val question = candidate(two).question(approval)

        assertEquals(listOf<ApprovalReason>(ApprovalReason.NotYetApproved), question.reasons)
        assertEquals(two, question.request.packageName)
    }

    @Test
    fun anotherRepositoryNeedsANewDecision() {
        val moved = candidate(repositoryId = otherRepository)
        val question = moved.question(approval)

        assertEquals(listOf<ApprovalReason>(ApprovalReason.RepositoryChanged(repository)), question.reasons)
        moved.assertEligible(question.request, HeldVersions())
        assertIs<CandidateVerdict.NeedsApproval>(candidate().evaluate(question.request, HeldVersions()))
    }

    @Test
    fun approvalEndsWithItsRepositoryButTheVersionStillCountsAsHeld() {
        val ended = approval.copy(repositoryId = null)

        assertEquals(listOf<ApprovalReason>(ApprovalReason.NotYetApproved), candidate().question(ended).reasons)
        assertEquals(
            listOf<CandidateProblem>(CandidateProblem.OlderThanActive(21, 20)),
            candidate().problems(HeldVersions(active = HeldPackage(21, otherBytes)), approval = ended),
        )
    }

    @Test
    fun changedSignerNeedsANewDecisionEvenWhenTheRepositoryStatesIt() {
        val rotated = candidate(
            catalog = catalog(signingKey = otherKey.hex),
            inspected = inspected(one, 20, "1.6", setOf(otherKey), bytes),
        )
        val question = rotated.question(approval)

        assertEquals(listOf<ApprovalReason>(ApprovalReason.SignerChanged(repositoryKey)), question.reasons)
        rotated.assertEligible(question.request, HeldVersions())
    }

    @Test
    fun secondSignerIsRejectedEvenWithAnExactApproval() {
        val both = setOf(repositoryKey, otherKey)
        val added = candidate(inspected = inspected(one, 20, "1.6", both, bytes))

        for (stored in listOf(approval, approval.copy(signer = otherKey), null)) {
            assertEquals(listOf<CandidateProblem>(CandidateProblem.UnexpectedSigner(repositoryKey.hex, both)), added.problems(approval = stored))
        }
    }

    @Test
    fun repositoryAndSignerChangesAreBothReported() {
        val changed = candidate(
            catalog = catalog(signingKey = otherKey.hex),
            repositoryId = otherRepository,
            inspected = inspected(one, 20, "1.6", setOf(otherKey), bytes),
        )
        assertEquals(
            listOf(ApprovalReason.RepositoryChanged(repository), ApprovalReason.SignerChanged(repositoryKey)),
            changed.question(approval).reasons,
        )
    }

    @Test
    fun rebuiltVersionNeedsADecisionAboutItsExactBytes() {
        val held = HeldPackage(20, otherBytes)
        val before = approval.copy(digest = otherBytes)

        for (versions in listOf(HeldVersions(installed = held), HeldVersions(active = held), HeldVersions(held, held))) {
            val question = candidate().question(before, versions)
            assertEquals(listOf<ApprovalReason>(ApprovalReason.SameVersionRebuilt(20)), question.reasons)
            candidate().assertEligible(question.request, versions)
        }
    }

    @Test
    fun rebuildOfAnApprovedVersionThatWasNeverInstalledNeedsANewDecision() {
        val approved = approval.copy(digest = otherBytes)

        for (held in listOf(HeldVersions(), HeldVersions(active = HeldPackage(19, bytes)))) {
            assertEquals(listOf<ApprovalReason>(ApprovalReason.SameVersionRebuilt(20)), candidate().question(approved, held).reasons)
        }
    }

    @Test
    fun versionOlderThanTheApprovedOneNeedsANewDecision() {
        val question = candidate().question(approval.copy(versionCode = 21, digest = otherBytes))

        assertEquals(listOf<ApprovalReason>(ApprovalReason.OlderThanApproved(21)), question.reasons)
        candidate().assertEligible(question.request)
    }

    @Test
    fun approvalFromAnotherRepositoryDoesNotHideARebuild() {
        val held = HeldVersions(active = HeldPackage(20, otherBytes))
        val elsewhere = approval.copy(repositoryId = otherRepository)

        assertEquals(
            listOf(ApprovalReason.RepositoryChanged(otherRepository), ApprovalReason.SameVersionRebuilt(20)),
            candidate().question(elsewhere, held).reasons,
        )
    }

    @Test
    fun eligibleVersionCarriesItsOwnApproval() {
        assertEquals(approval, candidate().assertEligible(olderApproval).approval)
    }

    @Test
    fun installedUpdateThatIsNotActiveYetIsEligible() {
        val held = HeldVersions(installed = HeldPackage(20, bytes), active = HeldPackage(19, otherBytes))
        candidate().assertEligible(olderApproval, held)
    }

    @Test
    fun downgradeIsMeasuredAgainstTheInstalledAndTheActiveVersionSeparately() {
        val newer = HeldPackage(21, otherBytes)
        val older = HeldPackage(19, otherBytes)

        assertEquals(listOf<CandidateProblem>(CandidateProblem.OlderThanInstalled(21, 20)), candidate().problems(HeldVersions(newer, older)))
        assertEquals(listOf<CandidateProblem>(CandidateProblem.OlderThanActive(21, 20)), candidate().problems(HeldVersions(older, newer)))
        assertEquals(
            listOf(CandidateProblem.OlderThanInstalled(21, 20), CandidateProblem.OlderThanActive(21, 20)),
            candidate().problems(HeldVersions(newer, newer)),
        )
    }

    @Test
    fun exactApprovalDoesNotOutweighChangedBytes() {
        val damaged = candidate(inspected = inspected(one, 20, "1.6", setOf(repositoryKey), otherBytes))

        for (stored in listOf(approval, approval.copy(digest = otherBytes), null)) {
            assertEquals(listOf<CandidateProblem>(CandidateProblem.BytesChanged(bytes, otherBytes)), damaged.problems(approval = stored))
        }
    }

    @Test
    fun unsupportedListedLibraryIsRejectedEvenWithANewerCodeAndAnApproval() {
        val unsupported = candidate(
            catalog = catalog(library = "1.7"),
            inspected = inspected(one, 20, "1.7", setOf(repositoryKey), bytes),
        )
        assertEquals(
            listOf(
                CandidateProblem.UnsupportedListing(listOf(UnsupportedReason.ExtensionLibrary("1.7"))),
                CandidateProblem.UnsupportedLibrary("1.7"),
            ),
            unsupported.problems(HeldVersions(active = HeldPackage(19, otherBytes))),
        )
    }

    @Test
    fun bothSupportedLibrariesAreEligible() {
        for (library in listOf("1.4", "1.6")) {
            candidate(
                catalog = catalog(library = library),
                inspected = inspected(one, 20, library, setOf(repositoryKey), bytes),
            ).assertEligible(approval)
        }
    }

    @Test
    fun supportedPackageCannotVouchForItsListing() {
        assertEquals(
            listOf(
                CandidateProblem.UnsupportedListing(listOf(UnsupportedReason.ExtensionLibrary("1.7"))),
                CandidateProblem.DifferentLibrary("1.7", "1.6"),
            ),
            candidate(catalog = catalog(library = "1.7")).problems(),
        )
    }

    @Test
    fun listingThatNamesAnotherSupportedLibraryIsRejected() {
        for ((listed, found) in listOf("1.4" to "1.6", "1.6" to "1.4")) {
            val mislabelled = candidate(catalog = catalog(library = listed), inspected = inspected(library = found))
            assertEquals(listOf<CandidateProblem>(CandidateProblem.DifferentLibrary(listed, found)), mislabelled.problems())
        }
    }

    @Test
    fun strongerContentWarningThanListedNeedsADecisionForEachVersion() {
        val unknown = ContentWarning.Unrecognized(9)
        for ((code, found) in listOf(
            0L to ContentWarning.Mixed, 0L to ContentWarning.Nsfw,
            1L to ContentWarning.Mixed, 1L to ContentWarning.Nsfw, 1L to unknown,
            2L to ContentWarning.Nsfw, 3L to unknown,
        )) {
            val understated = candidate(catalog = catalog(contentWarning = code), inspected = inspected(contentWarning = found))
            val question = understated.question(olderApproval)

            assertEquals(listOf<ApprovalReason>(ApprovalReason.ContentUnderstated(ContentWarning.of(code), found)), question.reasons)
            // Also for the approved bytes, because the listing may have warned of as much back then.
            assertEquals(question.reasons, understated.question(question.request).reasons)
        }
    }

    @Test
    fun contentWarningNoStrongerThanListedNeedsNoDecision() {
        for ((code, found) in listOf(
            0L to ContentWarning.Safe, 1L to ContentWarning.Safe, 1L to ContentWarning.Unspecified,
            2L to ContentWarning.Mixed, 3L to ContentWarning.Safe, 3L to ContentWarning.Mixed, 3L to ContentWarning.Nsfw,
        )) {
            candidate(catalog = catalog(contentWarning = code), inspected = inspected(contentWarning = found)).assertEligible(olderApproval)
        }
    }

    @Test
    fun supportedListingCannotVouchForTheLibraryInThePackage() {
        for (library in listOf("1.7", "1.60", null)) {
            val candidate = candidate(inspected = inspected(one, 20, library, setOf(repositoryKey), bytes))
            assertEquals(listOf<CandidateProblem>(CandidateProblem.UnsupportedLibrary(library)), candidate.problems())
        }
    }

    @Test
    fun packageOtherThanTheListedOneIsRejected() {
        val swapped = candidate(inspected = inspected(two, 20, "1.6", setOf(repositoryKey), bytes))

        for (stored in listOf(approval, approval.copy(packageName = two))) {
            assertEquals(listOf<CandidateProblem>(CandidateProblem.DifferentPackage(one, two)), swapped.problems(approval = stored))
        }
    }

    @Test
    fun versionOtherThanTheListedOneIsRejected() {
        val stale = candidate(inspected = inspected(one, 19, "1.6", setOf(repositoryKey), bytes))
        assertEquals(listOf<CandidateProblem>(CandidateProblem.DifferentVersion(20, 19)), stale.problems())
    }

    @Test
    fun signerTheRepositoryDoesNotStateIsRejected() {
        val foreign = candidate(inspected = inspected(one, 20, "1.6", setOf(otherKey), bytes))
        assertEquals(
            listOf<CandidateProblem>(CandidateProblem.UnexpectedSigner(repositoryKey.hex, setOf(otherKey))),
            foreign.problems(approval = approval.copy(signer = otherKey)),
        )
        candidate(catalog = catalog(signingKey = repositoryKey.hex.uppercase())).assertEligible(approval)
    }

    @Test
    fun unsignedPackageIsRejected() {
        val unsigned = candidate(inspected = inspected(one, 20, "1.6", emptySet(), bytes))
        assertEquals(listOf<CandidateProblem>(CandidateProblem.Unsigned), unsigned.problems())
    }

    @Test
    fun digestTextMustBeCanonical() {
        for (text in listOf("", "ab".repeat(31), "AB".repeat(32), "zz".repeat(32), "ab".repeat(33))) {
            assertFailsWith<IllegalArgumentException> { Sha256(text) }
        }
    }
}
