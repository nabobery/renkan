package app.renkan.library.storage

import app.renkan.activation.ActivationRecord
import app.renkan.activation.PackageApproval
import app.renkan.activation.Recovery
import app.renkan.activation.RecoveryOutcome
import app.renkan.activation.Sha256
import app.renkan.activation.Standing
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Instant

class ActivationStorageTest {

    private val address = "https://one.example/index.pb"
    private val key = Sha256("ab".repeat(32))
    private val name = "app.example.one"

    private fun catalog(signingKey: String = key.hex): SourceCatalog =
        assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(CatalogFixtures.store(listOf(extension(name, listOf(source(11)))), signingKey = signingKey))).catalog

    private fun LibraryWriter.addRepository(address: String = this@ActivationStorageTest.address): RepositoryId =
        catalog.addRepository(address).also { publish(it) }

    private fun LibraryWriter.publish(id: RepositoryId, published: SourceCatalog = this@ActivationStorageTest.catalog()) =
        catalog.activateCatalog(catalog.beginRefresh(id), published, Instant.fromEpochSeconds(1))

    private fun version(repository: RepositoryId?, code: Long, packageName: String = name) =
        PackageApproval(repository, packageName, key, code, Sha256(code.toString().padStart(64, '0')), PackageFormat.Apk)

    private fun LibraryWriter.install(version: PackageApproval) {
        activation.startProbe(version, snapshot = checkNotNull(catalog.repository(checkNotNull(version.repositoryId))).snapshot)
        activation.activate(version)
    }

    private suspend fun LibraryDatabase.record(packageName: String = name) = read { it.activation.record(packageName) }

    @Test
    fun versionsAndTheirApprovalsSurviveReopening() = libraryTest { path ->
        val id = withLibrary(path) { db ->
            db.write { writer ->
                writer.addRepository().also {
                    writer.install(version(it, 19))
                    writer.install(version(it, 20))
                    writer.activation.startProbe(version(it, 21), snapshot = 1)
                    writer.install(version(it, Long.MAX_VALUE, "app.example.two"))
                }
            }
        }
        withLibrary(path) { db ->
            val expected = mapOf(
                name to ActivationRecord(active = version(id, 20), lastGood = version(id, 19), probing = version(id, 21)),
                "app.example.two" to ActivationRecord(active = version(id, Long.MAX_VALUE, "app.example.two")),
            )
            assertEquals(expected, db.read { it.activation.records() })
            assertEquals(expected[name], db.record())
            assertEquals(ActivationRecord(), db.record("app.example.three"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedProbeLeavesTheActiveVersionAlone() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { writer -> writer.addRepository().also { writer.install(version(it, 20)) } }
            db.write { it.activation.startProbe(version(id, 21), snapshot = 1) }
            db.write { it.activation.abandonProbe(version(id, 21)) }
            db.write { it.activation.abandonProbe(version(id, 21)) }

            assertEquals(ActivationRecord(active = version(id, 20)), db.record())
            assertFailsWith<LibraryStaleStateException> { db.write { it.activation.activate(version(id, 21)) } }
        }
    }

    @Test
    fun probeStartsOnlyAgainstTheCatalogItWasCheckedAgainst() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.addRepository() }
            val changes = mapOf<String, (LibraryWriter) -> Unit>(
                "refreshed" to { it.publish(id) },
                "turned off" to { it.catalog.setRepositoryEnabled(id, false) },
                "turned off and on again" to {
                    it.catalog.setRepositoryEnabled(id, false)
                    it.catalog.setRepositoryEnabled(id, true)
                },
                "removed" to { it.catalog.removeRepository(id) },
            )
            for ((case, change) in changes) {
                val snapshot = checkNotNull(db.read { it.catalog.repository(id) }).snapshot
                db.write(change)
                assertFailsWith<LibraryStaleStateException>(case) { db.write { it.activation.startProbe(version(id, 20), snapshot) } }
                assertEquals(ActivationRecord(), db.record(), case)
            }
        }
    }

    @Test
    fun staleWriteRollsBackEvenWhenItsBlockGoesOn() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.addRepository() }
            db.write { it.activation.startProbe(version(id, 20), snapshot = 1) }
            val writes = mapOf<String, (ActivationWriter) -> Unit>(
                "start against another catalog" to { it.startProbe(version(id, 5, "app.example.two"), snapshot = 2) },
                "start a second trial" to { it.startProbe(version(id, 21), snapshot = 1) },
                "activate for a missing repository" to { it.activate(version(null, 20)) },
                "activate what is not tried" to { it.activate(version(id, 21)) },
            )
            for ((case, write) in writes) {
                assertFailsWith<LibraryStaleStateException>(case) {
                    db.write { writer ->
                        writer.activation.startProbe(version(id, 1, "app.example.three"), snapshot = 1)
                        runCatching { write(writer.activation) }
                    }
                }
                assertEquals(mapOf(name to ActivationRecord(probing = version(id, 20))), db.read { it.activation.records() }, case)
            }
        }
    }

    @Test
    fun onePackageIsProbedAtATime() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.addRepository() }
            db.write { it.activation.startProbe(version(id, 20), snapshot = 1) }

            assertFailsWith<LibraryStaleStateException> { db.write { it.activation.startProbe(version(id, 21), snapshot = 1) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.activation.activate(version(id, 21)) } }
            db.write { it.activation.startProbe(version(id, 5, "app.example.two"), snapshot = 1) }
            assertEquals(ActivationRecord(probing = version(id, 20)), db.record())
        }
    }

    @Test
    fun lateResultCannotActivateAfterTheRepositoryMovedOn() = libraryTest { path ->
        val changes = mapOf<String, (LibraryWriter, RepositoryId) -> Unit>(
            "removed" to { writer, id -> writer.catalog.removeRepository(id) },
            "removed and added again" to { writer, id ->
                writer.catalog.removeRepository(id)
                writer.addRepository()
            },
            "turned off" to { writer, id -> writer.catalog.setRepositoryEnabled(id, false) },
            "turned off and on again" to { writer, id ->
                writer.catalog.setRepositoryEnabled(id, false)
                writer.catalog.setRepositoryEnabled(id, true)
            },
            "states another key" to { writer, id -> writer.publish(id, catalog(signingKey = "cd".repeat(32))) },
        )
        for ((case, change) in changes) {
            withLibrary(path) { db ->
                val id = db.write { it.addRepository() }
                db.write { it.activation.startProbe(version(id, 20), snapshot = 1) }
                db.write { change(it, id) }

                assertFailsWith<LibraryStaleStateException>(case) { db.write { it.activation.activate(version(id, 20)) } }
                assertEquals(null, db.record().active, case)
                db.write { writer ->
                    writer.catalog.repositories().forEach { writer.catalog.removeRepository(it.id) }
                    writer.activation.remove(name)
                }
            }
        }
    }

    @Test
    fun refreshWithTheSameKeyDoesNotEndAProbe() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.addRepository() }
            db.write { it.activation.startProbe(version(id, 20), snapshot = 1) }
            db.write { it.publish(id, catalog(signingKey = key.hex.uppercase())) }
            db.write { it.activation.activate(version(id, 20)) }

            assertEquals(ActivationRecord(active = version(id, 20)), db.record())
        }
    }

    @Test
    fun removingARepositoryEndsOnlyItsOwnApprovalsAndProbes() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.importEdition(SyntheticSeed.standard) }
            val library = db.contents()
            val one = db.write { it.addRepository() }
            val two = db.write { it.addRepository("https://two.example/index.pb") }
            val kept = version(two, 7, "app.example.two")
            db.write { writer ->
                writer.install(version(two, 19))
                writer.install(version(one, 20))
                writer.activation.startProbe(version(one, 21), snapshot = 1)
                writer.install(kept)
                writer.activation.startProbe(kept.copy(versionCode = 8), snapshot = 1)
            }

            db.write { it.catalog.removeRepository(one) }
            val again = db.write { it.addRepository() }

            assertEquals(ActivationRecord(active = version(null, 20), lastGood = version(two, 19)), db.record())
            assertEquals(ActivationRecord(active = kept, probing = kept.copy(versionCode = 8)), db.record("app.example.two"))
            assertEquals(library, db.contents())
            // The address is back, the approval is not.
            val recovered = db.write { it.activation.recover(emptySet()) }
            assertEquals(RecoveryOutcome.Suspended(version(null, 20), Standing.Revoked), recovered.getValue(name).outcome)
            assertEquals(listOf(two, again), db.read { reader -> reader.catalog.repositories().map { it.id } })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun startingAgainSettlesEveryPackageOnceAndForAll() = libraryTest { path ->
        val id = withLibrary(path) { db ->
            db.write { writer ->
                writer.addRepository().also {
                    writer.install(version(it, 19))
                    writer.install(version(it, 20))
                    writer.activation.startProbe(version(it, 21), snapshot = 1)
                    writer.activation.startProbe(version(it, 1, "app.example.two"), snapshot = 1)
                }
            }
        }
        val damaged = setOf(version(id, 20).digest)
        withLibrary(path) { db ->
            val restored = ActivationRecord(active = version(id, 19))
            assertEquals(
                mapOf(
                    name to Recovery(restored, RecoveryOutcome.Restored(version(id, 19), damaged = version(id, 20)), interrupted = version(id, 21)),
                    "app.example.two" to Recovery(ActivationRecord(), RecoveryOutcome.Inactive, interrupted = version(id, 1, "app.example.two")),
                ),
                db.write { it.activation.recover(damaged) },
            )
        }
        withLibrary(path) { db ->
            assertEquals(mapOf(name to ActivationRecord(active = version(id, 19))), db.read { it.activation.records() })
            assertEquals(
                mapOf(name to Recovery(ActivationRecord(active = version(id, 19)), RecoveryOutcome.Serve(version(id, 19)), interrupted = null)),
                db.write { it.activation.recover(damaged) },
            )
        }
    }

    @Test
    fun versionIsUsableAgainOnceItsRepositoryIsTurnedOn() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { writer -> writer.addRepository().also { writer.install(version(it, 20)) } }
            suspend fun outcome() = db.write { it.activation.recover(emptySet()) }.getValue(name).outcome

            db.write { it.catalog.setRepositoryEnabled(id, false) }
            assertEquals(RecoveryOutcome.Suspended(version(id, 20), Standing.TurnedOff), outcome())
            db.write { it.catalog.setRepositoryEnabled(id, true) }
            assertEquals(RecoveryOutcome.Serve(version(id, 20)), outcome())
        }
    }

    @Test
    fun removedPackageLeavesNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { writer ->
                val id = writer.addRepository()
                writer.install(version(id, 19))
                writer.install(version(id, 20))
                writer.activation.startProbe(version(id, 21), snapshot = 1)
                writer.activation.remove(name)
            }
            assertEquals(emptyMap(), db.read { it.activation.records() })
        }
    }
}
