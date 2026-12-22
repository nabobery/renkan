package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.backup.CategoryChoice
import app.renkan.backup.CategoryQuestion
import app.renkan.backup.ChapterOffer
import app.renkan.backup.ChapterPage
import app.renkan.backup.CollectionPage
import app.renkan.backup.CollectionRow
import app.renkan.backup.DEVICE_FILES
import app.renkan.backup.LONGEST_NAME
import app.renkan.backup.MergeActions
import app.renkan.backup.MergeAnswers
import app.renkan.backup.MergeConsent
import app.renkan.backup.MergeEdit
import app.renkan.backup.MergeFrame
import app.renkan.backup.MergeItem
import app.renkan.backup.MergeOutcome
import app.renkan.backup.MergePreview
import app.renkan.backup.MergeProblem
import app.renkan.backup.MergeResult
import app.renkan.backup.MergeRow
import app.renkan.backup.MergeStage
import app.renkan.backup.MergeStep
import app.renkan.backup.MergeTarget
import app.renkan.backup.OfferedClaim
import app.renkan.backup.PreviewGroup
import app.renkan.backup.QUESTION_ROWS
import app.renkan.backup.SupportedGroups
import app.renkan.backup.TitlePage
import app.renkan.backup.TitleValue
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord

/**
 * [names] holds what is typed for each category until it is used. It belongs in no saved state.
 *
 * Each control is keyed by [actions], which every frame replaces, so that a press or a retained click on one ends with its
 * frame. The items keep their keys, so the list stays where it is, and page buttons are keyed by what they page through, so
 * the one pressed keeps the keyboard focus.
 */
internal fun LazyListScope.mergeSections(frame: MergeFrame, actions: MergeActions, names: SnapshotStateMap<Int, String>, needsFocus: () -> Boolean, onFocused: () -> Unit) {
    if (frame.stage == MergeStage.Asking) questions(frame, actions) else comparison(frame, actions, names, needsFocus, onFocused)
}

internal val MergeFrame.isBusy: Boolean get() = stage == MergeStage.Comparing || preview != null && preview.revision != choices.revision ||
    step == MergeStep.Checking || step == MergeStep.Preparing

internal fun MergeFrame.status(): String = when {
    problem != null -> "${problem.explanation()} Nothing was imported."
    stage == MergeStage.Asking -> "Nothing was imported. Say where the file belongs."
    stage == MergeStage.Comparing -> "Comparing the file with your library…"
    step == MergeStep.Checking -> "Preparing the import…"
    step == MergeStep.Confirm -> "Check what would change, then confirm the import. Nothing was imported yet."
    step == MergeStep.Preparing -> "Importing…"
    step == MergeStep.Checked -> "Your library was checked again. There is nothing to import."
    isBusy -> "Working out what would change…"
    else -> "This is only a comparison. Nothing was imported."
}

private fun MergeProblem.explanation() = when (this) {
    MergeProblem.NotEnoughMemory -> "There isn't enough memory to compare this now."
    MergeProblem.TooLarge -> "The file and your library are too large to compare on this device."
    MergeProblem.Unavailable -> "Renkan couldn't read your library. Try again."
    MergeProblem.NoRoomToImport -> "There isn't enough memory to import this now."
    MergeProblem.LibraryBusy -> "Your library was changing. Review the import again."
    MergeProblem.NotEnoughSpace -> NOT_ENOUGH_SPACE
}

private fun LazyListScope.questions(frame: MergeFrame, actions: MergeActions) {
    val answers = frame.answers
    item(key = "merge about") {
        Explanation("Your library has content already. Renkan compares the file with it and shows what would change. Nothing is imported until you confirm it.")
    }
    item { Heading("Where the file belongs") }
    val collections = frame.collections
    if (collections == null) {
        item(key = "merge again") {
            key(actions) {
                Column(Modifier.repositoryContent()) {
                    Line("Your imported collections can't be listed.")
                    TextButton(onClick = actions::lookFurther) { Text("Try again") }
                }
            }
        }
    } else collections(collections, frame.session, answers, actions)
    item(key = "merge separate") {
        key(actions) {
            Option(
                "A new collection of its own", "It matches nothing. It gets its own copies of what you choose, also of titles you have already.",
                answers.target == MergeTarget.Separate,
            ) { actions.answer(answers.copy(target = MergeTarget.Separate)) }
        }
    }
    (answers.target as? MergeTarget.Collection)?.let { collection(it.number, answers, actions) }
    if (frame.sources.isNotEmpty()) {
        item { Heading("Sources in the file") }
        itemsIndexed(frame.sources, key = { at, _ -> "merge source $at" }) { at, source ->
            val name = listOfNotNull(source.name ?: DEVICE_FILES, source.id).joinToString(" · ")
            val isForcedOut = source.name == null && answers.leavesOutDeviceFiles
            key(actions) {
                Toggle(name, isOn = at !in answers.excluded && !isForcedOut, isEnabled = !isForcedOut) { isIncluded ->
                    actions.answer(answers.copy(excluded = if (isIncluded) answers.excluded - at else answers.excluded + at))
                }
            }
        }
    }
    if (frame.unlistedSources > 0) item { Line("${counted(frame.unlistedSources, "source")} that no listed title uses can't be left out here.") }
    item(key = "merge compare") { key(actions) { Button(onClick = actions::compare, enabled = answers.isComplete && (collections != null || answers.target !is MergeTarget.Collection)) { Text("Compare") } } }
}

private fun LazyListScope.collections(page: CollectionPage, session: Long, answers: MergeAnswers, actions: MergeActions) {
    if (page.isTooMany) item { Line("You have more collections than Renkan can list, so only a new one can be chosen.") }
    items(page.rows, key = { "merge collection ${it.number}" }) { row ->
        key(actions) {
            Option("Collection ${row.number}", row.detail(), answers.target == MergeTarget.Collection(row.number)) { actions.answer(answers.copy(target = MergeTarget.Collection(row.number))) }
        }
    }
    val chosen = (answers.target as? MergeTarget.Collection)?.number
    if (chosen != null && page.rows.none { it.number == chosen }) item { Line("You chose collection $chosen on another page.") }
    if (page.count > CollectionPage.ROWS) pages("collections", session, page.index, page.index + 1 < (page.count + CollectionPage.ROWS - 1) / CollectionPage.ROWS, actions::showCollections)
    if (page.unseen == 0) return
    item(key = "merge further") {
        key(actions) {
            Column(Modifier.repositoryContent()) {
                if (page.canLookFurther) {
                    Line("${counted(page.unseen, "more collection")} from later imports. Looking further takes a moment.")
                    TextButton(onClick = actions::lookFurther) { Text("Look further") }
                } else Line("${counted(page.unseen, "more collection")} without a recorded import can't be chosen.")
            }
        }
    }
}

private fun CollectionRow.detail() = "First import ${since.utcDate()} · " + if (titles == null) "Too many titles to count" else "${counted(titles, "title")} showing now"

private fun LazyListScope.collection(number: Int, answers: MergeAnswers, actions: MergeActions) {
    item { Heading("Is the file from the same library as collection $number?") }
    item { Line("No backup says which account or profile it came from, so only you can tell.") }
    item(key = "merge same library") {
        key(actions) { Choice(answers.isSameLibrary, "Yes, from the same library", "No, or I don't know") { actions.answer(answers.copy(isSameLibrary = it)) } }
    }
    if (answers.isSameLibrary == false) item { Line("Titles with the same key can then be different ones. Choose a new collection instead.") }
    item { Heading("Is it from the same device?") }
    item { Line("Titles from files on the other device can only be matched with those of the same device.") }
    item(key = "merge same device") {
        key(actions) { Choice(answers.isSameDevice, "Yes, from the same device", "No, or I don't know. Leave such files out.") { actions.answer(answers.copy(isSameDevice = it)) } }
    }
}

private fun LazyListScope.comparison(
    frame: MergeFrame, actions: MergeActions, names: SnapshotStateMap<Int, String>, needsFocus: () -> Boolean, onFocused: () -> Unit,
) {
    item(key = "merge target") {
        Column(Modifier.repositoryContent()) {
            Line(
                when (val target = frame.answers.target) {
                    is MergeTarget.Collection -> "Compared with collection ${target.number}."
                    else -> "Compared as a new collection of its own."
                },
            )
            key(actions) { OutlinedButton(onClick = actions::reconsider) { Text(if (frame.stage == MergeStage.Comparing) "Stop comparing" else "Change these answers") } }
        }
    }
    if (frame.stage == MergeStage.Comparing && frame.preview == null) return
    item(key = "merge result") { ResultHeading("What to include", needsFocus, onFocused) }
    items(PreviewGroup.entries.filter { it in SupportedGroups }, key = { "merge group $it" }) { group ->
        key(actions) { Toggle(group.label(), isOn = group in frame.choices.groups) { actions.change(MergeEdit.Group(group, it)) } }
    }
    val preview = frame.preview ?: return
    item { Line("An import would add and change only what is chosen here. A read mark or bookmark that the other app took back changes nothing unless you accept it below.") }
    result(preview)
    agreements(frame, preview, actions)
    categories(frame, preview, actions, names)
    decision(frame, preview, actions)
    titles(frame, preview, actions)
}

private fun LazyListScope.decision(frame: MergeFrame, preview: MergePreview, actions: MergeActions) {
    item(key = "merge decision") {
        key(actions) {
            Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    !frame.isComplete -> Line("The file may be incomplete. Choose a fresh gzip backup to import.")
                    frame.step == MergeStep.Checking -> TextButton(onClick = actions::withdraw) { Text("Go back") }
                    frame.step == MergeStep.Confirm -> {
                        Line("Only what is chosen above changes, and what is hidden here only as you agreed.")
                        Line("Keep the file. An import can't be undone.")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = actions::confirm) { Text("Confirm import") }
                            TextButton(onClick = actions::withdraw) { Text("Go back") }
                        }
                    }
                    frame.step == MergeStep.Preparing -> TextButton(onClick = actions::withdraw) { Text("Cancel") }
                    preview.result == MergeResult.NeedsTitleOrCategory -> {}
                    preview.result == MergeResult.Changes -> Button(onClick = actions::review, enabled = frame.canReview) { Text("Review import") }
                    else -> Button(onClick = actions::review, enabled = frame.canReview) { Text("Check again") }
                }
            }
        }
    }
}

private fun LazyListScope.result(preview: MergePreview) {
    item { Heading("What would happen") }
    item(key = "merge outcome") { Line(preview.result.explanation()) }
    if (preview.overlaps) {
        item { Line("Right now your library shows at least one of these titles already. A new collection makes its own copies, so a title can then be there twice.") }
    }
    items(preview.counts.entries.sortedBy { it.key }, key = { "merge count ${it.key}" }) { (record, outcomes) ->
        Line("${record.label()} · " + outcomes.entries.sortedBy { it.key }.joinToString { (outcome, count) -> "$count ${outcome.explanation()}" })
    }
    if (preview.sourceNames > 0) item { Line("${counted(preview.sourceNames, "source name")} would be added.") }
    if (preview.membershipDifferences > 0) {
        item { Line("${counted(preview.membershipDifferences, "title")} joined or left the library of the other app. Renkan leaves that as it is here.") }
    }
    if (preview.detailDifferences > 0) item { Line("${counted(preview.detailDifferences, "record")} differ only in details that Renkan doesn't show. They stay as they are.") }
}

private fun LazyListScope.agreements(frame: MergeFrame, preview: MergePreview, actions: MergeActions) {
    val choices = frame.choices
    val hidden = preview.hidden
    fun agreement(consent: MergeConsent, text: String, isGiven: Boolean) = item(key = "merge agreement $consent") {
        key(actions) { Toggle(text, isOn = isGiven, isEnabled = preview.isAnswerable) { actions.change(MergeEdit.Consent(consent, it)) } }
    }
    val asksForReading = PreviewGroup.Reading in choices.groups && frame.answers.target is MergeTarget.Collection
    val asksForFiling = PreviewGroup.Categories in choices.groups && frame.answers.target is MergeTarget.Collection
    if (!asksForReading && !asksForFiling && hidden.titles + hidden.filedInHidden + hidden.newCategories + hidden.newlyHidden == 0) return
    item { Heading("What needs your agreement") }
    if (asksForReading) agreement(MergeConsent.FillMissingReading, "Fill in reading progress of chapters here that have none from the other app", choices.fillsMissingReading)
    if (asksForFiling) agreement(MergeConsent.FileExistingTitles, "File titles that are here already under more of the categories in the file", choices.filesExistingTitles)
    if (hidden.titles > 0 || hidden.filedInHidden > 0) {
        agreement(
            MergeConsent.ChangeHidden,
            listOfNotNull(
                hidden.titles.takeIf { it > 0 }?.let { "Change ${counted(it, "title")} hidden here. For some, only a missing record of the category may be added." },
                hidden.filedInHidden.takeIf { it > 0 }?.let { "Add ${counted(it, "title")} to categories that are hidden here." },
            ).joinToString("\n"),
            choices.changesHidden,
        )
    }
    if (hidden.newCategories > 0) {
        agreement(
            MergeConsent.CreateHiddenCategories,
            "Create ${if (hidden.newCategories == 1) "1 hidden category" else "${hidden.newCategories} hidden categories"}. Titles that need them come with them.", choices.createsHiddenCategories,
        )
    }
    if (hidden.newlyHidden > 0) {
        agreement(
            MergeConsent.HideShownTitles,
            "Hide ${counted(hidden.newlyHidden, "title")} showing now. One that goes to a category already hidden here also needs the agreement to add it there.", choices.hidesShownTitles,
        )
    }
}

private fun LazyListScope.categories(frame: MergeFrame, preview: MergePreview, actions: MergeActions, names: SnapshotStateMap<Int, String>) {
    if (preview.categoryQuestions == 0) return
    item { Heading("${counted(preview.categoryQuestions, "category name")} to settle") }
    items(preview.categories, key = { "merge category ${it.category}" }) { question ->
        CategoryAnswer(
            question, actions, frame.comparison, preview.isAnswerable, frame.choices.categories[question.category], names[question.category].orEmpty(),
            { names[question.category] = it },
        ) { actions.change(MergeEdit.Category(question.category, it)) }
    }
    if (preview.categoryQuestions > QUESTION_ROWS) {
        pages("categories", frame.comparison, preview.categoryPage, (preview.categoryPage + 1) * QUESTION_ROWS < preview.categoryQuestions, actions::showCategories)
    }
}

@Composable
private fun CategoryAnswer(
    question: CategoryQuestion,
    actions: MergeActions,
    comparison: Long?,
    isEnabled: Boolean,
    choice: CategoryChoice?,
    name: String,
    onName: (String) -> Unit,
    onChoice: (CategoryChoice) -> Unit,
) {
    Column(Modifier.repositoryContent().padding(top = 8.dp)) {
        val shown = "“${question.name}”" + question.place?.let { ", number $it of this name in the file" }.orEmpty()
        Text(shown, style = MaterialTheme.typography.bodyLarge)
        CategoryOptions(shown, question.canReuse, actions, isEnabled, choice, onChoice)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Not by the actions, which change while the person types, so the field keeps the keyboard.
            key(comparison, question.category) {
                OutlinedTextField(name, { onName(it.take(LONGEST_NAME)) }, Modifier.weight(1f), label = { Text("Another name for $shown") }, singleLine = true)
            }
            key(actions) { TextButton(onClick = { onChoice(CategoryChoice.Rename(name)) }, enabled = isEnabled) { Text("Use this name") } }
        }
        when {
            !question.isChecked -> {}
            choice is CategoryChoice.Rename && !question.isUnanswered -> Line("It would be called “${choice.name.trim()}”.")
            choice is CategoryChoice.Rename -> Line("This name can't be used. Choose another one.")
            question.isUnanswered -> Line("Not settled. Until then the category and its assignments are left out.")
        }
    }
}

/**
 * Its own composable because, on Compose Multiplatform 1.13.0, these keyed options beside the keyed button in the row of
 * [CategoryAnswer] left that composition with a wrong count of nodes once the actions changed.
 */
@Composable
private fun CategoryOptions(shown: String, canReuse: Boolean, actions: MergeActions, isEnabled: Boolean, choice: CategoryChoice?, onChoice: (CategoryChoice) -> Unit) {
    key(actions) {
        if (canReuse) Option("Use your category of this name for $shown", null, choice == CategoryChoice.Reuse, isEnabled) { onChoice(CategoryChoice.Reuse) }
        Option("Leave out $shown", null, choice == CategoryChoice.Skip, isEnabled) { onChoice(CategoryChoice.Skip) }
    }
}

private fun LazyListScope.titles(frame: MergeFrame, preview: MergePreview, actions: MergeActions) {
    val page = preview.page
    val first = page.index * TitlePage.ROWS + 1
    item { Heading(if (page.rows.isEmpty()) "No titles to list" else "Titles $first–${first + page.rows.size - 1} of ${page.visible}") }
    if (page.visible > TitlePage.ROWS) pages("titles", frame.comparison, page.index, (page.index + 1) * TitlePage.ROWS < page.visible, actions::showTitles)
    for (row in page.rows) {
        item(key = "merge title ${row.title}") { MergedTitle(row) }
        items(row.offered.toList(), key = { "merge value ${row.title} $it" }) { value ->
            val item = MergeItem.Title(row.title, value)
            key(actions) { Toggle(value.offer(row.fileTitle), isOn = item in frame.choices.items, isEnabled = preview.isAnswerable) { actions.change(MergeEdit.Item(item, it)) } }
        }
        val chapters = frame.chapters?.takeIf { it.title == row.title }
        if (row.hasChapterOffers) {
            item(key = "merge chapters ${row.title}") {
                key(actions) {
                    TextButton(onClick = { actions.showChapters(if (chapters == null) row.title else null) }, Modifier.repositoryContent()) {
                        Text((if (chapters == null) "Show" else "Hide") + " chapters that differ in ${row.name ?: "Untitled"}")
                    }
                }
            }
        }
        if (chapters != null) chapters(chapters, frame, actions)
    }
}

private fun LazyListScope.chapters(page: ChapterPage, frame: MergeFrame, actions: MergeActions) {
    for (offer in page.offers) {
        val name = listOfNotNull(offer.number?.let { "Chapter $it" } ?: "Chapter", offer.translation).joinToString(" · ")
        for ((item, text) in offer.choices(page.title)) {
            item(key = "merge chapter $item") {
                key(actions) { Toggle("$name: $text", isOn = item in frame.choices.items, isEnabled = frame.preview?.isAnswerable == true) { actions.change(MergeEdit.Item(item, it)) } }
            }
        }
    }
    if (page.index > 0 || page.hasMore) pages("chapters", frame.comparison to page.title, page.index, page.hasMore) { actions.showChapters(page.title, it) }
}

private fun ChapterOffer.choices(title: Int): List<Pair<MergeItem, String>> = listOfNotNull(
    claim?.let { MergeItem.Claim(title, chapter) to it.explanation() },
    bookmark?.let { MergeItem.Bookmark(title, chapter) to if (it) "Add the bookmark" else "Remove the bookmark" },
    if (history) MergeItem.History(title, chapter) to "Use the last-read time in the file" else null,
)

private fun OfferedClaim.explanation(): String {
    val place = page?.let { if (it < 0 || it == Long.MAX_VALUE) "set the place to page index $it (from 0)" else "set the place to page ${it + 1}" }
    val mark = isRead?.let { if (it) "mark as read in the other app" else "mark as unread in the other app" }
    return listOfNotNull(mark, place).joinToString(" and ").replaceFirstChar { it.uppercase() }
}

@Composable
private fun MergedTitle(row: MergeRow) {
    Column(Modifier.repositoryContent().heightIn(min = 48.dp).padding(top = 8.dp)) {
        Text(row.name ?: "Untitled", style = MaterialTheme.typography.bodyLarge)
        Text(
            listOf(row.source ?: DEVICE_FILES, if (row.isKnown) "In this collection" else "Not in this collection").joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Keyed by [scope], what is paged through, rather than the actions, so the button pressed keeps the focus as pages turn. */
private fun LazyListScope.pages(noun: String, scope: Any?, index: Int, isMore: Boolean, show: (Int) -> Unit) {
    item(key = "merge pages $noun") {
        key(scope) {
            Row(Modifier.repositoryContent(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { show(index - 1) }, enabled = index > 0) { Text("Previous $noun") }
                TextButton(onClick = { show(index + 1) }, enabled = isMore) { Text("Next $noun") }
            }
        }
    }
}

@Composable
private fun Choice(answer: Boolean?, yes: String, no: String, onAnswer: (Boolean) -> Unit) {
    Column(Modifier.repositoryContent()) {
        Option(yes, null, answer == true) { onAnswer(true) }
        Option(no, null, answer == false) { onAnswer(false) }
    }
}

@Composable
private fun Option(text: String, detail: String?, isChosen: Boolean, isEnabled: Boolean = true, onChoose: () -> Unit) {
    val modifier = Modifier.repositoryContent().heightIn(min = 48.dp)
    Row(
        // The click of the semantics is this composition's own, so one retained from an earlier frame ends with it.
        (if (isEnabled) modifier.semantics { onClick { onChoose(); true } } else modifier).selectable(isChosen, isEnabled, role = Role.RadioButton, onClick = onChoose),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(isChosen, onClick = null, enabled = isEnabled)
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Toggle(text: String, isOn: Boolean, isEnabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val modifier = Modifier.repositoryContent().heightIn(min = 48.dp)
    Row(
        (if (isEnabled) modifier.semantics { onClick { onChange(!isOn); true } } else modifier).toggleable(isOn, isEnabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(isOn, onCheckedChange = null, enabled = isEnabled)
        Spacer(Modifier.size(12.dp))
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
    }
}

private fun MergeResult.explanation(): String = when (this) {
    MergeResult.NothingSelected -> "Nothing is chosen."
    MergeResult.NoRecords -> "The file has nothing of the kinds you chose."
    MergeResult.AllLeftOut -> "Everything of the kinds you chose would be left out."
    MergeResult.Unchanged -> "Your library would stay as it is."
    MergeResult.NeedsTitleOrCategory -> "A new collection needs at least one title or category."
    MergeResult.Changes -> "Your library would change like this."
}

/** What happened to records of a merge, after their number. */
internal fun ImportOutcome.explanation(): String = when (this) {
    ImportOutcome.Stored -> "stored"
    ImportOutcome.Changed -> "changed"
    ImportOutcome.Unchanged -> "unchanged"
    ImportOutcome.KeptLocal -> "kept as they were here"
    ImportOutcome.Partial -> "partly taken"
    ImportOutcome.Linked -> "left alone, since files or a source lead to the title"
    ImportOutcome.Removed -> "left alone because you removed them here"
    ImportOutcome.SourceExcluded -> "from sources you left out"
    ImportOutcome.Unsupported -> "not supported"
    ImportOutcome.NotSelected -> "not chosen"
    ImportOutcome.Unclear -> "unclear"
    ImportOutcome.NoReadingSelected -> "without chosen reading"
    ImportOutcome.NeedsTitle -> "without their title"
    ImportOutcome.NeedsCategories -> "without their categories"
    ImportOutcome.NeedsMember -> "of titles that were left out"
    ImportOutcome.MissingRecord -> "missing a record"
    ImportOutcome.UnknownTime -> "without a time"
    ImportOutcome.NeedsChoice -> "waiting for your choice"
    ImportOutcome.Repeated -> "in the file more than once"
    ImportOutcome.Unstorable -> "with text that can't be kept safely"
}

private fun TitleValue.offer(fileTitle: String?): String = when (this) {
    TitleValue.Title -> "Use the title in the file: “${fileTitle ?: "Untitled"}”"
    TitleValue.Artist -> "Use the artist in the file"
    TitleValue.Author -> "Use the author in the file"
    TitleValue.Description -> "Use the description in the file"
    TitleValue.Genres -> "Use the genres in the file"
    TitleValue.Status -> "Use the publishing status in the file"
    TitleValue.Notes -> "Use the notes in the file"
}

internal fun ImportRecord.label(): String = when (this) {
    ImportRecord.Title -> "Titles"
    ImportRecord.Nonmember -> "Titles outside the library of the other app"
    ImportRecord.TitleField -> "Details of titles"
    ImportRecord.Chapter -> "Chapters"
    ImportRecord.ChapterField -> "Details of chapters"
    ImportRecord.Category -> "Categories"
    ImportRecord.Assignment -> "Category assignments"
    ImportRecord.Reading -> "Read marks, bookmarks and places"
    ImportRecord.History -> "Last-read times"
    ImportRecord.Tracker -> "Tracker links"
    ImportRecord.SavedSearch -> "Saved searches"
    ImportRecord.Feed -> "Feeds"
    ImportRecord.Merge -> "Merged titles"
    ImportRecord.CustomDetails -> "Edited details"
}

private fun MergeOutcome.explanation(): String = when (this) {
    MergeOutcome.Stored -> "added"
    MergeOutcome.Changed -> "changed"
    MergeOutcome.Unchanged -> "already here"
    MergeOutcome.KeptLocal -> "kept as here"
    MergeOutcome.Partial -> "partly changed"
    MergeOutcome.Linked -> "left alone because files or a source belong to them"
    MergeOutcome.Removed -> "left alone because you removed them here"
    MergeOutcome.SourceExcluded -> "of a source you left out"
    MergeOutcome.Unsupported -> "Renkan can't import yet"
    MergeOutcome.NotSelected -> "not chosen"
    MergeOutcome.Unclear -> "unclear, so left out"
    MergeOutcome.NoReadingSelected -> "without chosen reading progress"
    MergeOutcome.NeedsTitle -> "that need Titles, which is off, or a title that is left out"
    MergeOutcome.NeedsCategories -> "hidden, so they need a hidden category to come with them"
    MergeOutcome.NeedsMember -> "that merge a title left out"
    MergeOutcome.MissingRecord -> "of something the file doesn't hold"
    MergeOutcome.UnknownTime -> "without a known time"
    MergeOutcome.NeedsChoice -> "that wait for your choice or agreement"
    MergeOutcome.Unstorable -> "with text that can't be kept safely"
    MergeOutcome.Repeated -> "repeated"
}
