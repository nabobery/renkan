package app.renkan.library.offline

import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.DownloadSource
import app.renkan.source.SourceFailure
import app.renkan.source.SourceProblem
import kotlinx.coroutines.flow.MutableStateFlow

/** Desktop can manage stored requests but cannot run extensions. */
object DesktopDownloadSource : DownloadSource {
    override val sourceChanges = MutableStateFlow(0L)
    override val waitingForTurn = MutableStateFlow(false)
    override suspend fun group(chapterId: ChapterId): SourceInstanceId? = null
    override suspend fun openForDownload(chapterId: ChapterId): Nothing = throw SourceFailure(SourceProblem.Unavailable)
    override suspend fun account(source: SourceInstanceId): Nothing = throw SourceFailure(SourceProblem.Unavailable)
    override suspend fun <T> asAccount(source: SourceInstanceId, shown: AccountToken, write: (LibraryWriter) -> T): T =
        throw SourceFailure(SourceProblem.Unavailable)
}
