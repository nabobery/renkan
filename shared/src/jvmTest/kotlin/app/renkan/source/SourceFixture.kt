package app.renkan.source

import app.renkan.activation.ActiveCode
import app.renkan.activation.PackageApproval
import app.renkan.activation.PackageCode
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceServer
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertIs
import kotlin.time.Instant

internal object SourceFixture {
    const val KOMGA = "eu.kanade.tachiyomi.extension.all.komga"
    val server = SourceServer.parse("https://library.example/komga")!!
    val sourceIds = listOf(4508733312114627536, 8074481155021144106).map(::SourceId)
    val signer = Sha256("ab".repeat(32))

    fun digest(versionCode: Long) = Sha256(versionCode.toString().padStart(64, '0'))

    /** Adds a repository that lists [packageName] with [sources], and approves its version [versionCode]. */
    fun LibraryWriter.approveExtension(
        packageName: String = KOMGA,
        versionCode: Long = 1,
        address: String = "https://$packageName.example/index.pb",
        sources: List<SourceId> = sourceIds,
    ): SourceOrigin {
        activation.record(packageName).active?.takeIf { it.versionCode == versionCode }?.let { return SourceOrigin(it.repositoryId!!, it.signer) }
        val id = listExtension(packageName, versionCode, address, sources)
        val version = PackageApproval(id, packageName, signer, versionCode, digest(versionCode), PackageFormat.Apk)
        activation.startProbe(version, checkNotNull(catalog.repository(id)).snapshot)
        activation.activate(version)
        return SourceOrigin(id, signer)
    }

    /** Adds the repository at [address] if needed, and makes version [versionCode] of [packageName] the one it lists. */
    fun LibraryWriter.listExtension(
        packageName: String = KOMGA,
        versionCode: Long,
        address: String = "https://$packageName.example/index.pb",
        sources: List<SourceId> = sourceIds,
    ): RepositoryId {
        val id: RepositoryId = catalog.repositories().firstOrNull { it.address == address }?.id ?: catalog.addRepository(address)
        val listed = CatalogFixtures.extension(
            packageName,
            sources.mapIndexed { index, source -> CatalogFixtures.source(source.value, name = if (index == 0) "Komga" else "Komga (${index + 1})") },
            versionCode = versionCode,
        )
        val index = CatalogFixtures.store(listOf(listed), signingKey = signer.hex)
        catalog.activateCatalog(catalog.beginRefresh(id), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog, Instant.fromEpochSeconds(1))
        return id
    }

    suspend fun LibraryDatabase.addSource(source: SourceId = sourceIds[0], packageName: String = KOMGA): SourceInstanceId = write { writer ->
        writer.remote.addSource(SourceConfiguration(packageName, source, server), writer.approveExtension(packageName), SourceLabels("Komga", "all"))
    }

    fun code(versionCode: Long = 1, usesRuntime: Boolean = false) =
        ActiveCode(PackageCode(Path.of("$versionCode.apk"), listOf("app.example.Komga")), usesRuntime)
}

internal class FakeSecrets : SourceSecrets {
    val kept = ConcurrentHashMap<SourceInstanceId, String>()

    /** Sources whose kept secret can no longer be read, as after the device lost its key. */
    val unreadable: MutableSet<SourceInstanceId> = ConcurrentHashMap.newKeySet()

    /** What the key store answers while it is set: reads and writes fail with it, and deletions still work. */
    @Volatile var locked: KeyStoreProblem? = null

    /** Run before and after a secret is kept. One that throws fails the write. */
    @Volatile var keeping: suspend () -> Unit = {}
    @Volatile var keptOne: suspend () -> Unit = {}

    /** Run before and after a secret is deleted. One that throws first fails the deletion. */
    @Volatile var deleting: suspend () -> Unit = {}
    @Volatile var deletedOne: suspend () -> Unit = {}

    /** How many calls asked the store: checks, and reads of a source with something kept. */
    val storeReads = java.util.concurrent.atomic.AtomicInteger()

    /** Runs on the reading thread before each read, without suspending, so what reads cannot be cancelled meanwhile. */
    @Volatile var reading: () -> Unit = {}

    /** How many checks asked the store. */
    val checks = java.util.concurrent.atomic.AtomicInteger()

    /** Run at the start of each check, before it reads [locked]. */
    @Volatile var checking: suspend () -> Unit = {}

    override suspend fun checkKeyStore(): KeyStoreCheck {
        checks.incrementAndGet()
        storeReads.incrementAndGet()
        checking()
        return locked?.let(KeyStoreCheck::Waiting) ?: KeyStoreCheck.Ready
    }

    override suspend fun read(id: SourceInstanceId): String? {
        reading()
        // As DesktopSourceSecrets does, a source with nothing kept reads as none without asking the store.
        val secret = kept[id] ?: return null
        storeReads.incrementAndGet()
        locked?.let { throw SourceSecretsUnavailableException(it) }
        return secret.takeIf { id !in unreadable }
    }

    /** The server key kept for [id], without the account it is kept with. */
    fun key(id: SourceInstanceId): String? = kept[id]?.let { ServerKey.decode(it)?.key }

    override suspend fun write(id: SourceInstanceId, secret: String) {
        locked?.let { throw SourceSecretsUnavailableException(it) }
        keeping()
        kept[id] = secret
        unreadable -= id
        keptOne()
    }

    override suspend fun delete(id: SourceInstanceId) {
        deleting()
        kept.remove(id)
        unreadable -= id
        deletedOne()
    }
}
