package app.renkan.library.storage

/** Pages with the given names, each at the source ordinal of its position, without digests. */
fun pagesNamed(vararg names: String): List<LocalPageImport> = names.toList().asPages()

fun List<String>.asPages(): List<LocalPageImport> = mapIndexed { ordinal, name -> LocalPageImport(name, ordinal) }

val LocalChapterImport.pageNames: List<String> get() = pages.map { it.entryName }
