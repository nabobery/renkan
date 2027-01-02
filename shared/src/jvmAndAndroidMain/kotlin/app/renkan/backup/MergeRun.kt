package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.MergeTooLargeException
import app.renkan.reader.ResourceBudget
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Compares one [file] with a library that has content, as the person answers and chooses, and writes what they confirm through
 * the controller. [lock]
 * guards what it shows. The caller holds it for every call but [run], and passes the frame that the call came from.
 *
 * Each comparison holds its own part of [memory], which is the share that merges may reserve. The decoded file of the
 * preview reserves from the preview's share, so what it holds whole can never be asked of this one. Replacing a
 * comparison ends the earlier one with its facts and its part first.
 */
internal class MergeRun(
    private val file: StagedBackup,
    private val policy: MergePolicy,
    private val target: RestoreTarget,
    private val memory: ResourceBudget,
    private val library: LibraryController,
    private val database: LibraryDatabase,
    private val directory: CollectionDirectory,
    private val lock: Any,
    /** Throws when the file may not stay in memory beside what the library shows. */
    private val checkFile: suspend () -> Unit,
    /** Shows a frame for a version of the listing, or nothing but that the library is read. */
    private val publish: (MergeFrame?, Long?) -> Unit,
    /** The IDs of a new attempt, and of a new collection for it. */
    private val ids: () -> Pair<ImportAttemptId, ImportCollectionId>,
    /** Makes the opaque, increasing numbers that tell sessions and comparisons apart. Called only while [lock] is held. */
    private val nextToken: () -> Long = run {
        var last = 0L
        { ++last }
    },
    /**
     * Writes what was reviewed against a version of the listing. It asks the second function once nothing has to be
     * waited for, and the third, while it holds [lock], whether the review is still wanted. Returns why it promised nothing,
     * or null once it did.
     */
    private val write: suspend (ReviewedMerge, Long, suspend () -> Unit, () -> Boolean) -> MergeProblem?,
) {
    /** One press of Compare, or its restart for another listing. [id] is what the screen sees of it. */
    private class Comparison(val id: Long, val scope: MergeScope)

    /** One request for a page of collections. Another one for the same page is another request. */
    private class Place(val page: Int = 0, val looks: Int = 0)

    /** One press of Review, which ends with any other choice. */
    private class Review {
        @Volatile var step = MergeStep.Checking
        val confirmed = CompletableDeferred<Unit>()
    }

    /** What was already shown decides about a refusal of the library. */
    private class NoRoom : Exception()

    private data class Pages(val titles: Int = 0, val categories: Int = 0, val chapters: Pair<Int, Int>? = null)

    private data class Request(
        val place: Place = Place(),
        val answers: MergeAnswers = MergeAnswers(),
        val comparison: Comparison? = null,
        val choices: MergeChoices = MergeChoices(DefaultGroups),
        val pages: Pages = Pages(),
        val review: Review? = null,
    )

    private data class Listing(val version: Long, val isCurrent: Boolean)

    private val contents = file.contents
    private val listedSources = contents.listed.mapTo(LinkedHashSet()) { contents.snapshot.series[it].key.source }.toList()

    /**
     * Each label as shown differs from every other. A name that two sources share gets the id of each, and again whenever
     * that makes it the same as another label. The other device's own files keep theirs, so another source takes the id.
     */
    private val sources = run {
        val names = listedSources.map { if (it.exactText == LOCAL_FILES) null else (contents.nameOf(it) ?: it.exactText).shortened() }
        val ids = listedSources.map { it.exactText.shortened() }
        val withId = BooleanArray(names.size)
        val groups = HashMap<String, MutableList<Int>>()
        val pending = ArrayDeque<String>()
        val queued = HashSet<String>()
        fun place(at: Int, label: String) {
            val members = groups.getOrPut(label) { ArrayList(1) }
            members.add(at)
            if (members.size > 1 && queued.add(label)) pending.add(label)
        }
        for (at in names.indices) place(at, names[at] ?: DEVICE_FILES)
        while (pending.isNotEmpty()) {
            val label = pending.removeFirst()
            queued.remove(label)
            val members = groups.getValue(label)
            if (members.size < 2) continue
            val moving = members.filter { names[it] != null && !withId[it] }
            if (moving.isEmpty()) continue
            members.removeAll(moving.toSet())
            for (at in moving) {
                withId[at] = true
                place(at, "${names[at]} · ${ids[at]}")
            }
        }
        names.mapIndexed { at, name -> MergeSource(name, ids[at].takeIf { withId[at] }) }
    }

    private val isComplete = contents.evidence.run { isSizeKnown || encoding == BackupEncoding.VerifiedGzip }
    private val requests = MutableStateFlow(Request())
    private var listed: Long? = null
    private var found: FoundCollections? = null
    private var foundAfter = 0
    private var collections: CollectionPage? = null
    private var problem: MergeProblem? = null
    private var preview: MergePreview? = null
    private var chapters: ChapterPage? = null
    private var sessionToken = 0L

    /** Set while the controller's lock is held, once the controller promised to write. */
    @Volatile private var promoted = false
    private val written = CompletableDeferred<Unit>()

    /** The frame of what is above, or null when that changed since. */
    private var latest: MergeFrame? = null

    private fun frame(): MergeFrame = latest ?: requests.value.let { request ->
        val stage = when {
            request.comparison == null -> MergeStage.Asking
            preview == null && problem == null -> MergeStage.Comparing
            else -> MergeStage.Compared
        }
        MergeFrame(collections, sources, contents.unlistedSources, request.answers, stage, problem, request.choices, preview, chapters, request.review?.step ?: MergeStep.Choosing, isComplete, sessionToken, request.comparison?.id).also { latest = it }
    }

    private fun shown(request: Request): MergeFrame {
        latest = null
        requests.value = request
        return frame()
    }

    fun answer(displayed: MergeFrame, answers: MergeAnswers): MergeFrame? {
        val request = requests.value
        val target = answers.target
        if (request.comparison != null || answers.excluded.any { it !in sources.indices }) return null
        val isSameTarget = target == request.answers.target
        if (!isSameTarget && target is MergeTarget.Collection && displayed.collections?.rows?.any { it.number == target.number } != true) return null
        val next = request.copy(answers = if (isSameTarget) answers else MergeAnswers(target, excluded = answers.excluded))
        if (next == request) return null
        if (collections != null) problem = null
        return shown(next)
    }

    fun showCollections(displayed: MergeFrame, page: Int): MergeFrame? {
        val request = requests.value
        if (request.comparison == null && displayed.collections != null && page != request.place.page) requests.value = request.copy(place = Place(page, request.place.looks))
        return null
    }

    fun lookFurther(displayed: MergeFrame): MergeFrame? {
        val request = requests.value
        if (request.comparison == null && displayed.collections?.canLookFurther != false) requests.value = request.copy(place = Place(request.place.page, request.place.looks + 1))
        return null
    }

    fun compare(displayed: MergeFrame): MergeFrame? {
        val request = requests.value
        val answers = request.answers
        if (request.comparison != null || displayed.answers != answers || !answers.isComplete) return null
        val excluded = answers.excluded.mapTo(HashSet()) { listedSources[it].exactText }
        val scope = when (val target = answers.target) {
            null -> return null
            MergeTarget.Separate -> MergeScope(MergeDestination.Separate, isSameProfile = false, isSameDevice = false, excluded)
            is MergeTarget.Collection -> {
                val collection = found?.takeIf { collections != null }?.listed?.find { it.number == target.number } ?: return null
                val isSameDevice = answers.isSameDevice == true
                MergeScope(MergeDestination.Existing(collection.id), isSameProfile = true, isSameDevice, if (answers.leavesOutDeviceFiles) excluded + LOCAL_FILES else excluded)
            }
        }
        problem = null
        return shown(request.copy(comparison = Comparison(nextToken(), scope), choices = request.choices.withoutAgreements(), pages = Pages(), review = null))
    }

    fun reconsider(): MergeFrame? {
        val request = requests.value
        if (request.comparison == null) return null
        withhold()
        return shown(request.copy(comparison = null, choices = request.choices.withoutAgreements(), pages = Pages(), review = null))
    }

    fun review(displayed: MergeFrame): MergeFrame? {
        val request = requests.value
        if (request.comparison == null || !displayed.canReview) return null
        problem = null
        return shown(request.copy(review = Review()))
    }

    fun confirm(displayed: MergeFrame): MergeFrame? {
        val request = requests.value
        val review = request.review
        if (review == null || displayed.step != MergeStep.Confirm || review.step != MergeStep.Confirm) return null
        review.step = MergeStep.Preparing
        review.confirmed.complete(Unit)
        return shown(request)
    }

    fun withdraw(): MergeFrame? {
        val request = requests.value
        if (request.review == null) return null
        return shown(request.copy(review = null))
    }

    fun change(displayed: MergeFrame, edit: MergeEdit): MergeFrame? {
        val request = requests.value
        if (request.comparison == null || displayed.stage != MergeStage.Compared) return null
        val choices = changed(request.choices, displayed, edit) ?: return null
        preview = when (edit) {
            is MergeEdit.Group -> preview?.copy(isAnswerable = false, hidden = HiddenCounts(0, 0, 0, 0))
            is MergeEdit.Category -> preview?.run { copy(categories = categories.map { if (it.category == edit.category) it.copy(isChecked = false) else it }) }
            else -> preview
        }
        problem = null
        return shown(request.copy(choices = choices, review = null))
    }

    fun showTitles(displayed: MergeFrame, page: Int): MergeFrame? = turn(displayed) { it.copy(titles = page, chapters = null) }

    fun showCategories(displayed: MergeFrame, page: Int): MergeFrame? = turn(displayed) { it.copy(categories = page) }

    fun showChapters(displayed: MergeFrame, title: Int?, page: Int): MergeFrame? = turn(displayed) { pages ->
        if (title != null && displayed.preview?.page?.rows?.any { it.title == title && it.hasChapterOffers } != true) return@turn pages
        pages.copy(chapters = title?.let { it to maxOf(page, 0) })
    }

    /** The page shows once it is made. Until then the frame stays, so that its button keeps the focus. */
    private fun turn(displayed: MergeFrame, change: (Pages) -> Pages): MergeFrame? {
        val request = requests.value
        if (request.comparison != null && displayed.preview != null) requests.value = request.copy(pages = change(request.pages))
        return null
    }

    /** Null when [displayed] doesn't offer [edit], or it changes nothing. */
    private fun changed(choices: MergeChoices, displayed: MergeFrame, edit: MergeEdit): MergeChoices? {
        if (edit is MergeEdit.Group) {
            if (edit.group !in SupportedGroups || (edit.group in choices.groups) == edit.isSelected) return null
            // The numbers that were agreed to follow the groups.
            return choices.change(
                groups = if (edit.isSelected) choices.groups + edit.group else choices.groups - edit.group,
                changesHidden = false, createsHiddenCategories = false, hidesShownTitles = false,
            )
        }
        val preview = displayed.preview?.takeIf { it.isAnswerable } ?: return null
        val next = when (edit) {
            is MergeEdit.Group -> return null
            is MergeEdit.Consent -> {
                val hidden = preview.hidden
                fun given(number: Int) = edit.isGiven && number > 0
                when (edit.consent) {
                    MergeConsent.FillMissingReading -> choices.change(fillsMissingReading = edit.isGiven)
                    MergeConsent.FileExistingTitles -> choices.change(filesExistingTitles = edit.isGiven)
                    MergeConsent.ChangeHidden -> choices.change(changesHidden = given(maxOf(hidden.titles, hidden.filedInHidden)))
                    MergeConsent.CreateHiddenCategories -> choices.change(createsHiddenCategories = given(hidden.newCategories))
                    MergeConsent.HideShownTitles -> choices.change(hidesShownTitles = given(hidden.newlyHidden))
                }
            }
            is MergeEdit.Item -> {
                if (edit.isAccepted && !displayed.offers(edit.item)) return null
                choices.change(items = if (edit.isAccepted) choices.items + edit.item else choices.items - edit.item)
            }
            is MergeEdit.Category -> {
                val question = preview.categories.find { it.category == edit.category } ?: return null
                val choice = edit.choice
                if (choice == CategoryChoice.Reuse && !question.canReuse || choice is CategoryChoice.Rename && choice.name.length > LONGEST_NAME) return null
                choices.change(categories = if (choice == null) choices.categories - edit.category else choices.categories + (edit.category to choice))
            }
        }
        return next.takeIf { it != choices.change() }
    }

    private fun MergeFrame.offers(item: MergeItem): Boolean {
        if (item is MergeItem.Title) return preview?.page?.rows?.any { it.title == item.title && item.value in it.offered } == true
        val offers = chapters?.takeIf { it.title == item.title }?.offers ?: return false
        return offers.any {
            when (item) {
                is MergeItem.Title -> false
                is MergeItem.Claim -> it.chapter == item.chapter && it.claim != null
                is MergeItem.Bookmark -> it.chapter == item.chapter && it.bookmark != null
                is MergeItem.History -> it.chapter == item.chapter && it.history
            }
        }
    }

    private fun withhold() {
        latest = null
        preview = null
        chapters = null
        problem = null
    }

    /** Ends once what was reviewed is written, or when it is cancelled. */
    suspend fun run() = coroutineScope {
        val collecting = launch { collect() }
        written.await()
        collecting.cancelAndJoin()
    }

    private suspend fun collect(): Nothing {
        val listings = library.state.map { Listing(it.listingVersion, it.loaded && it.categoriesCurrent) }.distinctUntilChanged()
        combine(listings, requests.map { it.place }.distinctUntilChanged(), ::Pair).collectLatest { (listing, place) ->
            if (!begin(listing)) return@collectLatest
            try {
                checkFile()
            } catch (refusal: PreviewRefusal) {
                // A newer listing or request asks again.
                if (shows(listing) && requests.value.place === place) throw refusal else return@collectLatest
            }
            readCollections(place)
            requests.map { it.comparison }.distinctUntilChanged { old, new -> old === new }.collectLatest { comparison ->
                if (comparison == null) show(listing) else compare(listing, comparison)
            }
        }
        awaitCancellation()
    }

    /** Withholds everything read for another listing, with all that was agreed to. False while the library shows none. */
    private fun begin(listing: Listing): Boolean = synchronized(lock) {
        if (promoted) return false
        if (listing.isCurrent && listed == listing.version) return true
        withhold()
        found = null
        collections = null
        listed = listing.version.takeIf { listing.isCurrent }
        sessionToken = nextToken()
        requests.value = requests.value.let {
            it.copy(comparison = it.comparison?.let { current -> Comparison(nextToken(), current.scope) }, choices = it.choices.withoutAgreements(), pages = Pages(), review = null)
        }
        publish(null, null)
        listing.isCurrent
    }

    private suspend fun readCollections(place: Place) {
        var known = found.takeIf { foundAfter == place.looks }
        val page = try {
            if (known == null) known = directory.find()
            val pages = known.listed.chunked(CollectionPage.ROWS)
            val index = place.page.coerceIn(0, maxOf(0, pages.size - 1))
            val rows = pages.getOrElse(index) { emptyList() }.map { CollectionRow(it.number, it.since, directory.shownTitles(it.id)) }
            CollectionPage(index, rows, known.listed.size, known.unseen, known.canLookFurther, known.isTooMany)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            latest = null
            found = known
            foundAfter = place.looks
            collections = page
            if (page == null) problem = MergeProblem.Unavailable else if (requests.value.comparison == null) problem = null
        }
    }

    /** Shows what is known for [listing], unless the library shows another one by now. */
    private fun show(listing: Listing) = synchronized(lock) {
        if (latest == null && shows(listing)) publish(frame(), listing.version)
    }

    private fun shows(listing: Listing) = library.state.value.let { it.listingVersion == listing.version && it.loaded && it.categoriesCurrent }

    private suspend fun compare(listing: Listing, comparison: Comparison) {
        show(listing)
        val refused = try {
            compared(listing, comparison).also { currentCoroutineContext().ensureActive() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refusal: PreviewRefusal) {
            // Only a review asks the file's policy here, and it decided already that the refusal holds.
            throw refusal
        } catch (_: MergeSizeRefusal) {
            MergeProblem.TooLarge
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            MergeProblem.Unavailable
        }
        synchronized(lock) {
            if (requests.value.comparison !== comparison || !shows(listing)) return
            withhold()
            problem = refused
            requests.value = requests.value.copy(comparison = null, review = null)
        }
    }

    /** Null when the policy declines, or names less than what the limits allow a comparison to keep. */
    private suspend fun admitted(phase: MergePhase, effects: Int = 0): Long? {
        val least = policy.leastBytes ?: return null
        val usage = MergeUsage(phase, checkNotNull(file.usage).beside(library.state.value), policy.limits, effects)
        val bytes = policy.capacity.admit(target, usage)
        currentCoroutineContext().ensureActive()
        return bytes?.takeIf { it in least..memory.capacity }
    }

    /** Returns why there is nothing to show. What it reserved is released by then. */
    private suspend fun compared(listing: Listing, comparison: Comparison): MergeProblem {
        val held = admitted(MergePhase.Compare)?.let(memory::tryReserve) ?: return MergeProblem.NotEnoughMemory
        try {
            return when (val result = compareDestination(contents, comparison.scope, database, policy.limits)) {
                is MergeComparison.Ready -> decide(listing, comparison, result.facts, held.amount)
                MergeComparison.Refused.TooLarge -> MergeProblem.TooLarge
                is MergeComparison.Pending, is MergeComparison.Refused -> MergeProblem.Unavailable
            }
        } finally {
            held.release()
        }
    }

    private suspend fun decide(listing: Listing, comparison: Comparison, facts: MergeFacts, held: Long): Nothing {
        requests.map { it.choices }.distinctUntilChanged { old, new -> old === new }.collectLatest { choices ->
            val needed = admitted(MergePhase.Plan)
            if (needed == null || needed > held) {
                synchronized(lock) {
                    if (requests.value.comparison !== comparison || requests.value.choices !== choices) return@collectLatest
                    withhold()
                    problem = MergeProblem.NotEnoughMemory
                    show(listing)
                }
                return@collectLatest
            }
            val context = currentCoroutineContext()
            val plan = MergePlan(facts, choices) { context.ensureActive() }
            coroutineScope {
                launch {
                    requests.map { it.review }.distinctUntilChanged { old, new -> old === new }.collectLatest { review ->
                        if (review != null) decideOn(listing, comparison, plan, review)
                    }
                }
                showPages(listing, comparison, choices, plan)
            }
        }
        awaitCancellation()
    }

    private suspend fun showPages(listing: Listing, comparison: Comparison, choices: MergeChoices, plan: MergePlan) {
            requests.map { it.pages }.distinctUntilChanged().collectLatest { pages ->
                val made = mergePreviewOf(plan, pages.titles, pages.categories)
                val offers = pages.chapters?.takeIf { (title) -> made.page.rows.any { it.title == title && it.hasChapterOffers } }?.let { (title, page) -> chaptersOf(plan, title, page) }
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    val request = requests.value
                    if (request.comparison !== comparison || request.choices !== choices || request.pages != pages) return@collectLatest
                    withhold()
                    preview = made
                    chapters = offers
                    show(listing)
                }
            }
    }

    /** Prepares what [review] is about, and writes it once it is confirmed. A refusal returns to the choices. */
    private suspend fun decideOn(listing: Listing, comparison: Comparison, plan: MergePlan, review: Review) {
        val refused = try {
            reviewed(listing, comparison, plan, review)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refusal: PreviewRefusal) {
            currentCoroutineContext().ensureActive()
            // The file may not stay. A newer review or listing asks again.
            if (synchronized(lock) { requests.value.review === review && shows(listing) }) throw refusal else return
        } catch (_: NoRoom) {
            MergeProblem.NoRoomToImport
        } catch (_: MergeSpaceRefusal) {
            MergeProblem.NotEnoughSpace
        } catch (_: MergeTooLargeException) {
            MergeProblem.TooLarge
        } catch (_: MergeSizeRefusal) {
            MergeProblem.TooLarge
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            MergeProblem.Unavailable
        } finally {
            if (promoted) written.complete(Unit)
        }
        refused ?: return
        synchronized(lock) {
            val request = requests.value
            if (request.review !== review || !shows(listing)) return
            latest = null
            problem = refused
            requests.value = request.copy(review = null)
            show(listing)
        }
    }

    /** Returns why nothing is written, or null once it is, or nothing has to be. */
    private suspend fun reviewed(listing: Listing, comparison: Comparison, plan: MergePlan, review: Review): MergeProblem? {
        val effects = plan.effects.size
        val bytes = admitted(MergePhase.Prepare, effects) ?: throw NoRoom()
        val second = memory.tryReserve(bytes) ?: throw NoRoom()
        try {
            val scope = comparison.scope
            val (attempt, collection) = ids()
            val merge = ReviewedMerge.of(
                plan, file.digest, file.chosen?.storedName, attempt, collection.takeIf { scope.destination == MergeDestination.Separate },
                policy.limits, JavaDecisionHash(),
            )
            if (merge.result != MergeResult.Changes) return checked(listing, comparison, merge, review)
            if (!step(listing, review, MergeStep.Confirm)) return null
            review.confirmed.await()
            return write(
                merge,
                listing.version,
                {
                    checkFile()
                    val needed = admitted(MergePhase.Commit, effects)
                    if (needed == null || needed > second.amount || second.isReleased) throw NoRoom()
                },
            ) {
                val wanted = requests.value.review === review && review.step == MergeStep.Preparing
                if (wanted) promoted = true
                wanted
            }
        } finally {
            second.release()
        }
    }

    /** Looks at the library again for a review that writes nothing. Compares again when it changed. */
    private suspend fun checked(listing: Listing, comparison: Comparison, merge: ReviewedMerge, review: Review): MergeProblem? =
        when (database.checkMerge(merge)) {
            is MergeCheck.Nothing -> {
                step(listing, review, MergeStep.Checked)
                null
            }
            MergeCheck.Stale -> {
                synchronized(lock) {
                    val request = requests.value
                    if (request.review === review && shows(listing)) {
                        withhold()
                        requests.value = request.copy(comparison = Comparison(nextToken(), comparison.scope), choices = request.choices.withoutAgreements(), pages = Pages(), review = null)
                        show(listing)
                    }
                }
                null
            }
            is MergeCheck.Applied, MergeCheck.Conflict, MergeCheck.Ready -> MergeProblem.Unavailable
        }

    private fun step(listing: Listing, review: Review, next: MergeStep): Boolean = synchronized(lock) {
        if (requests.value.review !== review || !shows(listing)) return false
        review.step = next
        latest = null
        show(listing)
        true
    }

    /** The first page when a changed choice left nothing on [page]. */
    private fun chaptersOf(plan: MergePlan, title: Int, page: Int): ChapterPage {
        val (offers, hasMore) = chapterOffers(plan, title, page)
        return if (offers.isEmpty() && page > 0) chaptersOf(plan, title, 0) else ChapterPage(title, page, offers, hasMore)
    }
}
