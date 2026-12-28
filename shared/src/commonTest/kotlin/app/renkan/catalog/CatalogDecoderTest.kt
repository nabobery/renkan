package app.renkan.catalog

import app.renkan.catalog.CatalogFixtures.contact
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.resources
import app.renkan.catalog.CatalogFixtures.sample
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.CatalogFixtures.store
import app.renkan.catalog.CatalogProblem.Counted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.fail

class CatalogDecoderTest {

    private fun decoded(index: ByteArray, limits: CatalogLimits = CatalogLimits()): SourceCatalog =
        when (val result = CatalogDecoder.decode(index, limits)) {
            is CatalogDecoding.Decoded -> result.catalog
            is CatalogDecoding.Rejected -> fail("Rejected: ${result.problem}")
        }

    private fun problem(index: ByteArray, limits: CatalogLimits = CatalogLimits()): CatalogProblem =
        when (val result = CatalogDecoder.decode(index, limits)) {
            is CatalogDecoding.Decoded -> fail("Decoded: ${result.catalog}")
            is CatalogDecoding.Rejected -> result.problem
        }

    private fun oneSource(sourceTweak: Tweak, id: Long = 1, name: String = "Source $id", language: String = "en", homeUrl: String = "https://example.org/$id") =
        store(listOf(extension("app.example", listOf(source(id, name = name, language = language, homeUrl = homeUrl, tweak = sourceTweak)))))

    private fun onePackage(tweak: Tweak) = store(listOf(extension("app.example", listOf(source(1)), tweak = tweak)))

    private val expectedSample = SourceCatalog(
        CatalogRepository("Example", "EX", "ab".repeat(32), "https://example.org", "https://chat.example.org", null),
        listOf(
            CatalogPackage(
                "Name of app.example.one", "app.example.one", "https://example.org/app.example.one.apk",
                "https://example.org/app.example.one.png", "https://example.org/app.example.one.jar", "1.6", 106_001, "1.6.1",
                ContentWarning.Safe,
                listOf(
                    CatalogSource(SourceId(11), "Source 11", "en", "https://example.org/11", listOf("https://mirror.example.org"), null),
                    CatalogSource(SourceId(12), "Source 12", "en", "https://example.org/12", emptyList(), "Moved"),
                ),
            ),
            CatalogPackage(
                "Name of app.example.two", "app.example.two", "https://example.org/app.example.two.apk",
                "https://example.org/app.example.two.png", "https://example.org/app.example.two.jar", "1.6", 106_001, "1.6.1",
                ContentWarning.Safe,
                listOf(CatalogSource(SourceId(-21), "Source -21", "ja", "https://example.org/-21", emptyList(), null)),
            ),
        ),
        separateListUrl = null,
    )

    @Test
    fun repositoryPackagesAndSourcesAreDecodedInIndexOrder() {
        val catalog = decoded(sample)
        assertEquals(expectedSample, catalog)
        assertEquals(listOf(11L, 12L, -21L), catalog.sources.map { it.id.value })
        assertEquals(listOf(PackageSupport.Supported, PackageSupport.Supported), catalog.packages.map { it.support(PackageHost.Android) })
    }

    @Test
    fun optionalFieldsMayBeAbsent() {
        val index = store(
            listOf(extension("app.example", listOf(source(1, tweak = Tweak(omit = setOf(4)))), jarUrl = null)),
            contact = contact(discord = null),
        )
        val catalog = decoded(index)
        assertEquals(null, catalog.repository.discord)
        assertEquals("", catalog.packages.single().jarUrl)
        assertEquals(CatalogSource(SourceId(1), "Source 1", "en", "", emptyList(), null), catalog.sources.single())
    }

    @Test
    fun textIsKeptVerbatim() {
        val index = store(listOf(extension("007", listOf(source(7, name = "007", language = "pt-BR", message = " 日本語 😀 ")), versionName = "007")))
        val catalog = decoded(index)
        val source = catalog.sources.single()
        assertEquals("007", catalog.packages.single().packageName)
        assertEquals("007", catalog.packages.single().versionName)
        assertEquals("007", source.name)
        assertEquals("pt-BR", source.language)
        assertEquals(" 日本語 😀 ", source.message)
        assertEquals("7", source.id.toString())
    }

    @Test
    fun separatelyPublishedListIsKeptWithoutFetchingIt() {
        assertEquals(SourceCatalog(expectedSample.repository, emptyList(), "https://example.org/list.pb"), decoded(store(null, separateListUrl = "https://example.org/list.pb")))
        assertEquals(SourceCatalog(expectedSample.repository, emptyList(), " list "), decoded(store(null, separateListUrl = " list ")))
    }

    @Test
    fun anExplicitlyEmptyEmbeddedListIsACatalogWithNoPackages() {
        assertEquals(SourceCatalog(expectedSample.repository, emptyList(), null), decoded(store(emptyList())))
    }

    @Test
    fun theIndexMustHoldExactlyOnePackageListRepresentation() {
        val url = "https://example.org/list.pb"
        assertEquals(CatalogProblem.ConflictingPackageLists, problem(store(sampleExtensions(), separateListUrl = url)))
        assertEquals(CatalogProblem.ConflictingPackageLists, problem(store(null, separateListUrl = url, tweak = Tweak(extra = { message(101) {} }))))
        assertEquals(CatalogProblem.ConflictingPackageLists, problem(store(emptyList(), separateListUrl = "")))
        assertEquals(CatalogProblem.NoPackageList, problem(store(null)))
        assertEquals(CatalogProblem.BlankPackageListUrl, problem(store(null, separateListUrl = "")))
        assertEquals(CatalogProblem.BlankPackageListUrl, problem(store(null, separateListUrl = " \t\n")))
    }

    private fun sampleExtensions() = listOf(
        extension("app.example.one", listOf(source(11, mirrors = listOf("https://mirror.example.org")), source(12, message = "Moved"))),
        extension("app.example.two", listOf(source(-21, language = "ja"))),
    )

    @Test
    fun unknownFieldsAreSkippedWithoutDecodingTheirContents() {
        val unknown: ProtoWriter.() -> Unit = {
            varint(900, -1)
            key(901, 1)
            raw(1, 2, 3, 4, 5, 6, 7, 8)
            bytes(902, byteArrayOf(0x0B, -1, -1, 0x07))
            key(903, 5)
            raw(1, 2, 3, 4)
            varint((1 shl 29) - 1, 1)
        }
        var nested = byteArrayOf()
        repeat(2_000) { nested = proto { bytes(1, nested) } }
        val index = store(
            listOf(
                extension(
                    "app.example.one",
                    listOf(
                        source(11, mirrors = listOf("https://mirror.example.org"), tweak = Tweak(extra = { varint(6, 3); unknown() })),
                        source(12, message = "Moved", tweak = Tweak(extra = unknown)),
                    ),
                    resources = resources("https://example.org/app.example.one.apk", "https://example.org/app.example.one.png", "https://example.org/app.example.one.jar", Tweak(extra = unknown)),
                    tweak = Tweak(extra = unknown),
                ),
                extension("app.example.two", listOf(source(-21, language = "ja"))),
            ),
            contact = contact(tweak = Tweak(extra = unknown)),
            listExtra = { unknown(); bytes(2, nested) },
            tweak = Tweak(extra = unknown),
        )
        assertEquals(expectedSample, decoded(index))
    }

    @Test
    fun repositoryIconIsAnOptionalTextField() {
        val icon = "https://example.org/icon.png"
        assertEquals(icon, decoded(store(emptyList(), tweak = Tweak(extra = { text(5, icon) }))).repository.iconUrl)
        assertEquals("", decoded(store(emptyList(), tweak = Tweak(extra = { text(5, "") }))).repository.iconUrl)
        assertEquals(null, decoded(store(emptyList())).repository.iconUrl)
        assertEquals(CatalogProblem.RepeatedField("store", 5), problem(store(emptyList(), tweak = Tweak(extra = { text(5, icon); text(5, icon) }))))
        assertEquals(CatalogProblem.WrongWireType("store", 5, 0), problem(store(emptyList(), tweak = Tweak(extra = { varint(5, 1) }))))
        assertEquals(CatalogProblem.InvalidText("store", 5), problem(store(emptyList(), tweak = Tweak(extra = { bytes(5, byteArrayOf(0xFF.toByte())) }))))
        assertEquals(CatalogProblem.TextTooLong("store", 5, 99), problem(store(emptyList(), tweak = Tweak(extra = { text(5, "a".repeat(100)) })), CatalogLimits(maxTextBytes = 99)))
    }

    @Test
    fun unsupportedPackagesStayListedWithTheirReasons() {
        val index = store(
            listOf(
                extension("app.example.next", listOf(source(1)), library = "1.7"),
                extension("app.example.padded", listOf(source(2)), library = "1.60"),
                extension("app.example.older", listOf(source(3)), library = "1.4"),
                extension("app.example.desktop", listOf(source(4)), apkUrl = ""),
                extension("app.example.unrated", listOf(source(5)), contentWarning = 0),
                extension("app.example.rated", listOf(source(6)), contentWarning = 9),
                extension("app.example.empty", emptyList()),
                extension("app.example.all", emptyList(), library = "", apkUrl = "", contentWarning = -1),
                extension("app.example.local", listOf(source(7), source(0)), apkUrl = ""),
            ),
        )
        val catalog = decoded(index)
        assertEquals(
            listOf(
                PackageSupport.Unsupported(listOf(UnsupportedReason.ExtensionLibrary("1.7"))),
                PackageSupport.Unsupported(listOf(UnsupportedReason.ExtensionLibrary("1.60"))),
                PackageSupport.Supported,
                PackageSupport.Unsupported(listOf(UnsupportedReason.NoAndroidPackage)),
                PackageSupport.Supported,
                PackageSupport.Unsupported(listOf(UnsupportedReason.UnrecognizedContentWarning(9))),
                PackageSupport.Unsupported(listOf(UnsupportedReason.NoSources)),
                PackageSupport.Unsupported(
                    listOf(
                        UnsupportedReason.ExtensionLibrary(""),
                        UnsupportedReason.NoAndroidPackage,
                        UnsupportedReason.UnrecognizedContentWarning(-1),
                        UnsupportedReason.NoSources,
                    ),
                ),
                PackageSupport.Unsupported(listOf(UnsupportedReason.NoAndroidPackage, UnsupportedReason.ReservedSourceId(SourceId(0)))),
            ),
            catalog.packages.map { it.support(PackageHost.Android) },
        )
        assertEquals(ContentWarning.Unspecified, catalog.packages[4].contentWarning)
        assertEquals(ContentWarning.Unrecognized(9), catalog.packages[5].contentWarning)
        assertEquals((1L..6L).toList() + listOf(7L, 0L), catalog.sources.map { it.id.value })
    }

    @Test
    fun signedIdsKeepEveryBit() {
        val twoTo53 = 1L shl 53
        val ids = listOf(Long.MIN_VALUE, -1, 0, 1, twoTo53 - 1, twoTo53, twoTo53 + 1, twoTo53 + 2, Long.MAX_VALUE)
        val catalog = decoded(store(listOf(extension("app.example", ids.map { source(it, name = "S") }))))
        assertEquals(ids, catalog.sources.map { it.id.value })
        assertEquals(ids.map { it.toString() }, catalog.sources.map { it.id.toString() })
        assertEquals(catalog.sources.map { it.id }, catalog.sources.map { SourceId.parse(it.id.toString()) })
    }

    @Test
    fun varintsLongerThanSixtyFourBitsAreRejected() {
        val minimum = oneSource(Tweak(omit = setOf(1), extra = { key(1, 0); raw(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01) }))
        assertEquals(Long.MIN_VALUE, decoded(minimum).sources.single().id.value)
        val tooWide = oneSource(Tweak(omit = setOf(1), extra = { key(1, 0); raw(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x02) }))
        assertEquals(CatalogProblem.VarintTooLong("source"), problem(tooWide))
        val tooLong = oneSource(Tweak(omit = setOf(1), extra = { key(1, 0); raw(0x81, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x00) }))
        assertEquals(CatalogProblem.VarintTooLong("source"), problem(tooLong))
        assertEquals(CatalogProblem.VarintTooLong("store"), problem(proto { raw(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01) }))
    }

    @Test
    fun invalidFieldNumbersAreRejected() {
        assertEquals(CatalogProblem.InvalidFieldNumber("store"), problem(store(emptyList(), tweak = Tweak(extra = { raw(0x00) }))))
        assertEquals(CatalogProblem.InvalidFieldNumber("store"), problem(store(emptyList(), tweak = Tweak(extra = { raw(0x02, 0x00) }))))
        assertEquals(CatalogProblem.InvalidFieldNumber("package"), problem(onePackage(Tweak(extra = { key(1 shl 29, 0); raw(0) }))))
    }

    @Test
    fun groupsAndUndefinedWireTypesAreRejected() {
        listOf(3, 4, 6, 7).forEach { wireType ->
            assertEquals(CatalogProblem.UnsupportedWireType("store", 900, wireType), problem(store(emptyList(), tweak = Tweak(extra = { key(900, wireType) }))))
            assertEquals(CatalogProblem.UnsupportedWireType("source", 2, wireType), problem(oneSource(Tweak(omit = setOf(2), extra = { key(2, wireType) }))))
        }
        assertEquals(CatalogProblem.UnsupportedWireType("list", 1, 3), problem(store(emptyList(), listExtra = { key(1, 3); key(1, 4) })))
    }

    @Test
    fun knownFieldsWithTheWrongWireTypeAreRejected() {
        assertEquals(CatalogProblem.WrongWireType("store", 101, 0), problem(store(null, tweak = Tweak(extra = { varint(101, 1) }))))
        assertEquals(CatalogProblem.WrongWireType("package", 2, 0), problem(onePackage(Tweak(omit = setOf(2), extra = { varint(2, 5) }))))
        assertEquals(CatalogProblem.WrongWireType("package", 5, 1), problem(onePackage(Tweak(omit = setOf(5), extra = { key(5, 1); raw(0, 0, 0, 0, 0, 0, 0, 0) }))))
        assertEquals(CatalogProblem.WrongWireType("package", 8, 0), problem(onePackage(Tweak(extra = { varint(8, 1) }))))
        assertEquals(CatalogProblem.WrongWireType("source", 1, 2), problem(oneSource(Tweak(omit = setOf(1), extra = { text(1, "1") }))))
        assertEquals(CatalogProblem.WrongWireType("source", 5, 5), problem(oneSource(Tweak(extra = { key(5, 5); raw(0, 0, 0, 0) }))))
        assertEquals(CatalogProblem.WrongWireType("resources", 501, 0), problem(store(listOf(extension("app.example", listOf(source(1)), resources = resources("a", "b", null, Tweak(extra = { varint(501, 1) })))))))
    }

    @Test
    fun singleValuedFieldsMayAppearOnlyOnce() {
        assertEquals(CatalogProblem.RepeatedField("store", 1), problem(store(emptyList(), tweak = Tweak(extra = { text(1, "Example") }))))
        assertEquals(CatalogProblem.RepeatedField("store", 4), problem(store(emptyList(), tweak = Tweak(extra = { message(4, contact()) }))))
        assertEquals(CatalogProblem.RepeatedField("store", 101), problem(store(emptyList(), tweak = Tweak(extra = { message(101) {} }))))
        assertEquals(CatalogProblem.RepeatedField("store", 102), problem(store(null, separateListUrl = "a", tweak = Tweak(extra = { text(102, "a") }))))
        assertEquals(CatalogProblem.RepeatedField("contact", 2), problem(store(emptyList(), contact = contact(tweak = Tweak(extra = { text(2, "b") })))))
        assertEquals(CatalogProblem.RepeatedField("package", 2), problem(onePackage(Tweak(extra = { text(2, "app.example") }))))
        assertEquals(CatalogProblem.RepeatedField("package", 7), problem(onePackage(Tweak(extra = { varint(7, 1) }))))
        assertEquals(CatalogProblem.RepeatedField("resources", 501), problem(store(listOf(extension("app.example", listOf(source(1)), resources = resources("a", "b", "c", Tweak(extra = { text(501, "c") })))))))
        assertEquals(CatalogProblem.RepeatedField("source", 1), problem(oneSource(Tweak(extra = { varint(1, 1) }))))
        assertEquals(CatalogProblem.RepeatedField("source", 7), problem(store(listOf(extension("app.example", listOf(source(1, message = "a", tweak = Tweak(extra = { text(7, "a") }))))))))
    }

    @Test
    fun nestedRecordsMustBePresent() {
        assertEquals(CatalogProblem.MissingField("store", 4), problem(store(emptyList(), tweak = Tweak(omit = setOf(4)))))
        assertEquals(CatalogProblem.MissingField("package", 3), problem(onePackage(Tweak(omit = setOf(3)))))
    }

    /** Each implicit scalar written at its proto3 default and left out, as the publisher's encoder does. */
    private val implicitDefaults: List<Pair<String, (Boolean) -> ByteArray>> = listOf(
        "store 1" to { omit -> store(emptyList(), name = "", tweak = Tweak(omit = if (omit) setOf(1) else emptySet())) },
        "store 2" to { omit -> store(emptyList(), badgeLabel = "", tweak = Tweak(omit = if (omit) setOf(2) else emptySet())) },
        "contact 1" to { omit -> store(emptyList(), contact = contact(website = "", tweak = Tweak(omit = if (omit) setOf(1) else emptySet()))) },
        "package 1" to { omit -> onePackageWith(name = "", omit = if (omit) 1 else null) },
        "package 4" to { omit -> onePackageWith(library = "", omit = if (omit) 4 else null) },
        "package 5" to { omit -> onePackageWith(versionCode = 0, omit = if (omit) 5 else null) },
        "package 6" to { omit -> onePackageWith(versionName = "", omit = if (omit) 6 else null) },
        "package 7" to { omit -> onePackageWith(contentWarning = 0, omit = if (omit) 7 else null) },
        "resources 1" to { omit -> oneResources(apkUrl = "", omit = if (omit) 1 else null) },
        "resources 2" to { omit -> oneResources(iconUrl = "", omit = if (omit) 2 else null) },
        "resources 501" to { omit -> oneResources(jarUrl = if (omit) null else "") },
        "source 1" to { omit -> oneSource(Tweak(omit = if (omit) setOf(1) else emptySet()), id = 0) },
        "source 2" to { omit -> oneSource(Tweak(omit = if (omit) setOf(2) else emptySet()), name = "") },
        "source 3" to { omit -> oneSource(Tweak(omit = if (omit) setOf(3) else emptySet()), language = "") },
        "source 4" to { omit -> oneSource(Tweak(omit = if (omit) setOf(4) else emptySet()), homeUrl = "") },
    )

    private fun onePackageWith(
        name: String = "Name of app.example",
        library: String = "1.6",
        versionCode: Long = 106_001,
        versionName: String = "1.6.1",
        contentWarning: Long = 1,
        omit: Int?,
    ) = store(
        listOf(
            extension(
                "app.example", listOf(source(1)), name = name, library = library, versionCode = versionCode, versionName = versionName,
                contentWarning = contentWarning, tweak = Tweak(omit = setOfNotNull(omit)),
            ),
        ),
    )

    private fun oneResources(apkUrl: String = "a", iconUrl: String = "b", jarUrl: String? = "c", omit: Int? = null) =
        store(listOf(extension("app.example", listOf(source(1)), resources = resources(apkUrl, iconUrl, jarUrl, Tweak(omit = setOfNotNull(omit))))))

    @Test
    fun omittedImplicitScalarsDecodeAsTheirExplicitDefaults() {
        implicitDefaults.forEach { (field, index) ->
            assertEquals(decoded(index(false)), decoded(index(true)), field)
        }
    }

    @Test
    fun omittedDefaultsKeepTheirMeaning() {
        val unrated = decoded(onePackageWith(contentWarning = 0, omit = 7)).packages.single()
        assertEquals(ContentWarning.Unspecified, unrated.contentWarning)

        val noApk = decoded(oneResources(omit = 1)).packages.single()
        assertEquals("", noApk.apkUrl)
        assertEquals(PackageSupport.Unsupported(listOf(UnsupportedReason.NoAndroidPackage)), noApk.support(PackageHost.Android))
        for (blank in listOf("", " ", "\t\n")) {
            val unusable = decoded(oneResources(apkUrl = blank)).packages.single()
            assertEquals(blank, unusable.apkUrl)
            assertEquals(PackageSupport.Unsupported(listOf(UnsupportedReason.NoAndroidPackage)), unusable.support(PackageHost.Android), "'$blank'")
        }

        listOf(oneSource(Tweak(omit = setOf(1)), id = 0), oneSource(Tweak(), id = 0)).forEach { index ->
            val pkg = decoded(index).packages.single()
            assertEquals(SourceId(0), pkg.sources.single().id)
            assertEquals(PackageSupport.Unsupported(listOf(UnsupportedReason.ReservedSourceId(SourceId(0)))), pkg.support(PackageHost.Android))
        }

        val minimal = decoded(store(emptyList(), contact = { }, tweak = Tweak(omit = setOf(1, 2)))).repository
        assertEquals(CatalogRepository("", "", "ab".repeat(32), "", null, null), minimal)
    }

    @Test
    fun sourcesWithOmittedIdsStillCollide() {
        val noId = Tweak(omit = setOf(1))
        val twoPackages = store(listOf(extension("app.a", listOf(source(5, tweak = noId))), extension("app.b", listOf(source(6, tweak = noId)))))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(0)), problem(twoPackages))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(0)), problem(store(listOf(extension("app.a", listOf(source(0), source(7, tweak = noId)))))))
    }

    @Test
    fun packageNameAndSigningKeyMustNotBeBlank() {
        listOf("", " ", "\t\n").forEach { blank ->
            assertEquals(CatalogProblem.BlankPackageName, problem(store(listOf(extension(blank, listOf(source(1)))))), "'$blank'")
            assertEquals(CatalogProblem.BlankSigningKey, problem(store(emptyList(), signingKey = blank)), "'$blank'")
        }
        assertEquals(CatalogProblem.BlankPackageName, problem(onePackage(Tweak(omit = setOf(2)))))
        assertEquals(CatalogProblem.BlankSigningKey, problem(store(emptyList(), tweak = Tweak(omit = setOf(3)))))
    }

    /** Bytes the Protobuf Java runtime writes from the publisher's proto3 definition. It omits every scalar at its default. */
    @Test
    fun publisherEncodingsDecode() {
        val repository = CatalogRepository("", "", "k", "", null, null)
        val defaults = decoded(hex("1a016b2200aa06090a071201701a004200"))
        val bare = CatalogPackage("", "p", "", "", "", "", 0, "", ContentWarning.Unspecified, listOf(CatalogSource(SourceId(0), "", "", "", emptyList(), null)))
        assertEquals(SourceCatalog(repository, listOf(bare), null), defaults)
        assertEquals(
            PackageSupport.Unsupported(listOf(UnsupportedReason.ExtensionLibrary(""), UnsupportedReason.NoAndroidPackage, UnsupportedReason.ReservedSourceId(SourceId(0)))),
            defaults.packages.single().support(PackageHost.Android),
        )

        assertEquals(SourceCatalog(repository, emptyList(), null), decoded(hex("1a016b2200aa0600")))
        assertEquals(
            SourceCatalog(repository, emptyList(), "https://example.org/list.pb"),
            decoded(hex("1a016b2200b2061b68747470733a2f2f6578616d706c652e6f72672f6c6973742e7062")),
        )

        val ordinary = decoded(
            hex(
                "0a074578616d706c65120245581a016b222f0a1368747470733a2f2f6578616d706c652e6f7267121868747470733a2f2f636861742e6578616d706c652e6f7267" +
                    "2a1c68747470733a2f2f6578616d706c652e6f72672f69636f6e2e706e67aa0685010a82010a014112056170702e611a360a1968747470733a2f2f6578616d706c652e" +
                    "6f72672f612e61706b121968747470733a2f2f6578616d706c652e6f72672f612e706e672203312e3628073205312e362e373803422e08feffffffffffffffff0112" +
                    "01531a026a61221368747470733a2f2f6578616d706c652e6f72673a054d6f766564",
            ),
        )
        assertEquals(
            SourceCatalog(
                CatalogRepository("Example", "EX", "k", "https://example.org", "https://chat.example.org", "https://example.org/icon.png"),
                listOf(
                    CatalogPackage(
                        "A", "app.a", "https://example.org/a.apk", "https://example.org/a.png", "", "1.6", 7, "1.6.7", ContentWarning.Nsfw,
                        listOf(CatalogSource(SourceId(-2), "S", "ja", "https://example.org", emptyList(), "Moved")),
                    ),
                ),
                null,
            ),
            ordinary,
        )
        assertEquals(PackageSupport.Supported, ordinary.packages.single().support(PackageHost.Android))
    }

    @Test
    fun duplicatePackagesAndSourceIdsAreRejectedWhetherOrNotTheyAgree() {
        val one = extension("app.example", listOf(source(1)))
        assertEquals(CatalogProblem.DuplicatePackage("app.example"), problem(store(listOf(one, one))))
        assertEquals(CatalogProblem.DuplicatePackage("app.example"), problem(store(listOf(one, extension("app.example", listOf(source(2)), versionCode = 2)))))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(1)), problem(store(listOf(one, extension("app.other", listOf(source(1)))))))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(1)), problem(store(listOf(one, extension("app.other", listOf(source(1, name = "Other")))))))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(-1)), problem(store(listOf(extension("app.example", listOf(source(-1), source(-1)))))))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(-1)), problem(store(listOf(extension("app.example", listOf(source(-1), source(-1, language = "fr")))))))
    }

    @Test
    fun lengthsBeyondTheirRecordAreRejected() {
        assertEquals(CatalogProblem.Truncated("store"), problem(store(null, tweak = Tweak(extra = { key(101, 2); rawVarint(100); raw(1, 2, 3) }))))
        assertEquals(CatalogProblem.Truncated("store"), problem(store(emptyList(), tweak = Tweak(extra = { key(900, 2); rawVarint(1L shl 40) }))))
        assertEquals(CatalogProblem.Truncated("store"), problem(store(emptyList(), tweak = Tweak(extra = { key(900, 2); rawVarint(-1) }))))
        assertEquals(CatalogProblem.Truncated("store"), problem(store(emptyList(), tweak = Tweak(extra = { key(900, 1); raw(1, 2, 3) }))))
        assertEquals(CatalogProblem.Truncated("store"), problem(store(emptyList(), tweak = Tweak(extra = { key(900, 5); raw(1, 2, 3) }))))
        assertEquals(CatalogProblem.Truncated("store"), problem(store(emptyList(), tweak = Tweak(extra = { key(900, 0); raw(0x80) }))))
        assertEquals(CatalogProblem.Truncated("store"), problem(store(emptyList(), tweak = Tweak(extra = { raw(0x80) }))))
        val shortSource = oneSource(Tweak(extra = { key(900, 2); rawVarint(5); raw(1) }))
        assertEquals(CatalogProblem.Truncated("source"), problem(shortSource))
    }

    @Test
    fun everyProperPrefixIsRejected() {
        val separate = store(null, separateListUrl = "https://example.org/list.pb")
        listOf(sample, separate, store(emptyList())).forEach { index ->
            assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index))
            for (length in 0 until index.size) {
                assertIs<CatalogDecoding.Rejected>(CatalogDecoder.decode(index.copyOf(length)), "Prefix of $length bytes")
            }
        }
        val beforeList = store(null)
        assertEquals(beforeList.toList(), sample.copyOf(beforeList.size).toList())
        assertEquals(CatalogProblem.NoPackageList, problem(beforeList))
    }

    @Test
    fun everySingleByteChangeIsDecodedOrRejected() {
        for (position in sample.indices) {
            for (value in 0..255) {
                val changed = sample.copyOf()
                changed[position] = value.toByte()
                when (val result = CatalogDecoder.decode(changed)) {
                    is CatalogDecoding.Decoded -> if (value.toByte() == sample[position]) assertEquals(expectedSample, result.catalog)
                    is CatalogDecoding.Rejected -> Unit
                }
            }
        }
    }

    @Test
    fun textMustBeWellFormedUtf8() {
        val invalid = listOf(
            byteArrayOf(0xC0.toByte(), 0x80.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xFF.toByte()),
            byteArrayOf(0x41, 0xE3.toByte(), 0x81.toByte()),
            byteArrayOf(0x80.toByte()),
        )
        invalid.forEach { text ->
            assertEquals(CatalogProblem.InvalidText("package", 1), problem(onePackage(Tweak(omit = setOf(1), extra = { bytes(1, text) }))), text.joinToString())
            assertEquals(CatalogProblem.InvalidText("source", 5), problem(oneSource(Tweak(extra = { bytes(5, text) }))), text.joinToString())
        }
    }

    @Test
    fun limitsAdmitTheirBoundAndRejectOneMore() {
        assertEquals(expectedSample, decoded(sample, CatalogLimits(maxInflatedBytes = sample.size)))
        assertEquals(CatalogProblem.InflatedTooLarge(sample.size - 1), problem(sample, CatalogLimits(maxInflatedBytes = sample.size - 1)))

        assertEquals(expectedSample, decoded(sample, CatalogLimits(maxPackages = 2)))
        assertEquals(CatalogProblem.TooMany(Counted.Packages, 1), problem(sample, CatalogLimits(maxPackages = 1)))

        val largest = sampleExtensions().maxOf { proto(it).size }
        assertEquals(expectedSample, decoded(sample, CatalogLimits(maxPackageBytes = largest)))
        assertEquals(CatalogProblem.RecordTooLarge("package", largest - 1), problem(sample, CatalogLimits(maxPackageBytes = largest - 1)))

        assertEquals(expectedSample, decoded(sample, CatalogLimits(maxSourcesPerPackage = 2)))
        assertEquals(CatalogProblem.TooMany(Counted.SourcesInPackage, 1), problem(sample, CatalogLimits(maxSourcesPerPackage = 1)))

        assertEquals(expectedSample, decoded(sample, CatalogLimits(maxSources = 3)))
        assertEquals(CatalogProblem.TooMany(Counted.Sources, 2), problem(sample, CatalogLimits(maxSources = 2)))

        val mirrored = store(listOf(extension("app.example", listOf(source(1, mirrors = listOf("a", "b"))))))
        assertEquals(listOf("a", "b"), decoded(mirrored, CatalogLimits(maxMirrorsPerSource = 2)).sources.single().mirrorUrls)
        assertEquals(CatalogProblem.TooMany(Counted.MirrorsInSource, 1), problem(mirrored, CatalogLimits(maxMirrorsPerSource = 1)))
        val extraMirrorIsInvalid = oneSource(Tweak(extra = { text(5, "a"); bytes(5, byteArrayOf(0xFF.toByte())) }))
        assertEquals(CatalogProblem.TooMany(Counted.MirrorsInSource, 1), problem(extraMirrorIsInvalid, CatalogLimits(maxMirrorsPerSource = 1)))
        val extraMirrorIsTooLong = oneSource(Tweak(extra = { text(5, "a"); text(5, "b".repeat(100)) }))
        assertEquals(CatalogProblem.TooMany(Counted.MirrorsInSource, 1), problem(extraMirrorIsTooLong, CatalogLimits(maxMirrorsPerSource = 1, maxTextBytes = 99)))
        assertEquals(CatalogProblem.TooMany(Counted.MirrorsInSource, 0), problem(extraMirrorIsTooLong, CatalogLimits(maxMirrorsPerSource = 0, maxTextBytes = 99)))

        val longName = "日".repeat(100)
        val named = store(listOf(extension("app.example", listOf(source(1)), name = longName)))
        assertEquals(longName, decoded(named, CatalogLimits(maxTextBytes = 300)).packages.single().name)
        assertEquals(CatalogProblem.TextTooLong("package", 1, 299), problem(named, CatalogLimits(maxTextBytes = 299)))
    }

    /** The `ExtensionList` message as published on its own. */
    private fun separateList(vararg extensions: ProtoWriter.() -> Unit) = proto { extensions.forEach { message(1, it) } }

    private val indexWithSeparateList = (CatalogDecoder.decode(CatalogFixtures.store(null, separateListUrl = "list.pb")) as CatalogDecoding.Decoded).catalog

    @Test
    fun separateListIsReadLikeAnEmbeddedOne() {
        val extensions = arrayOf(extension("app.one", listOf(source(1), source(2))), extension("app.two", listOf(source(Long.MIN_VALUE))))
        val embedded = (CatalogDecoder.decode(CatalogFixtures.store(extensions.toList())) as CatalogDecoding.Decoded).catalog

        val result = CatalogDecoder.decodeSeparateList(separateList(*extensions), indexWithSeparateList)

        assertEquals(CatalogDecoding.Decoded(embedded.copy(separateListUrl = "list.pb")), result)
        assertEquals(CatalogDecoding.Decoded(indexWithSeparateList), CatalogDecoder.decodeSeparateList(ByteArray(0), indexWithSeparateList))
    }

    @Test
    fun separateListIsHeldToTheSameRulesAndLimits() {
        val one = extension("app.one", listOf(source(1)))
        fun problem(list: ByteArray, limits: CatalogLimits = CatalogLimits()) =
            (CatalogDecoder.decodeSeparateList(list, indexWithSeparateList, limits) as CatalogDecoding.Rejected).problem

        assertEquals(CatalogProblem.DuplicatePackage("app.one"), problem(separateList(one, one)))
        assertEquals(CatalogProblem.DuplicateSourceId(SourceId(1)), problem(separateList(one, extension("app.two", listOf(source(1))))))
        assertEquals(CatalogProblem.TooMany(CatalogProblem.Counted.Packages, 0), problem(separateList(one), CatalogLimits(maxPackages = 0)))
        assertEquals(CatalogProblem.Truncated("list"), problem(separateList(one).dropLast(1).toByteArray()))
        assertEquals(CatalogProblem.InflatedTooLarge(3), problem(separateList(one), CatalogLimits(maxInflatedBytes = 3)))
        // A whole index is not a package list.
        assertTrue(CatalogDecoder.decodeSeparateList(CatalogFixtures.sample, indexWithSeparateList) is CatalogDecoding.Rejected)
    }
}
