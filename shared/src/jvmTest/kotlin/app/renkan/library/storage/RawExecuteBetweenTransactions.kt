package app.renkan.library.storage

import app.renkan.library.LibraryController

/**
 * Runs [statements] on a connection of their own while the library's single connection sits in a
 * transaction that reads nothing. The library runs one transaction at a time, so none of its own
 * work overlaps the statements, and neither connection finds the file locked.
 */
suspend fun LibraryDatabase.rawExecuteBetweenTransactions(path: String, vararg statements: String) {
    read { rawExecute(path, *statements) }
}

/** Runs [statements] between the transactions of [LibraryController]'s database, as [LibraryDatabase.rawExecuteBetweenTransactions] does. */
suspend fun LibraryController.rawExecuteBetweenTransactions(path: String, vararg statements: String) =
    openDatabase().rawExecuteBetweenTransactions(path, *statements)
