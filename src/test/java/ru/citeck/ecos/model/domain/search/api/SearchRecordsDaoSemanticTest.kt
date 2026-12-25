package ru.citeck.ecos.model.domain.search.api

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.io.ClassPathResource
import ru.citeck.ecos.commons.data.DataValue
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.context.lib.ctx.GlobalEcosContext
import ru.citeck.ecos.model.domain.search.service.SemanticSearchService
import ru.citeck.ecos.model.domain.workspace.desc.WorkspaceDesc
import ru.citeck.ecos.model.domain.workspace.service.EmodelWorkspaceService
import ru.citeck.ecos.model.domain.workspace.service.UserWorkspaces
import ru.citeck.ecos.model.lib.ModelServiceFactory
import ru.citeck.ecos.model.lib.authorities.AuthorityType
import ru.citeck.ecos.model.lib.type.dto.TypeModelDef
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.atts.schema.ScalarType
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.apps.EcosRemoteWebAppsApi
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.model.type.dto.TypeDef
import ru.citeck.ecos.webapp.lib.model.type.registry.EcosTypesRegistry
import java.net.ConnectException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SearchRecordsDaoSemanticTest {

    companion object {
        private const val RAG_SEARCH_SOURCE_ID = "rag/rag-search"
        private const val DOC_SOURCE_ID = "emodel/test-doc"
        private const val DOC_TYPE_ID = "test-doc"
        private const val WORKSPACE_ID = "ws-sales"
        private const val FALLBACK_WORKSPACE_ID = "ws-fallback"
        private val CREATED_AT = Instant.parse("2026-03-01T10:00:00Z")
        private val MODIFIED_AT = Instant.parse("2026-03-02T11:30:00Z")
    }

    private lateinit var recordsService: RecordsService
    private lateinit var typesRegistry: EcosTypesRegistry
    private lateinit var workspaceService: EmodelWorkspaceService
    private lateinit var remoteWebAppsApi: EcosRemoteWebAppsApi
    private lateinit var modelServiceFactory: ModelServiceFactory

    private val createdServices = mutableListOf<SemanticSearchService>()
    private lateinit var logger: Logger
    private var previousLoggerLevel: Level? = null
    private lateinit var logAppender: ListAppender<ILoggingEvent>

    @BeforeEach
    fun setUp() {
        recordsService = mock()
        typesRegistry = mock()
        workspaceService = mock()
        remoteWebAppsApi = mock()
        modelServiceFactory = mock()
        whenever(modelServiceFactory.computedAttsService).thenReturn(mock())
        whenever(remoteWebAppsApi.isAppAvailable("rag")).thenReturn(true)

        val docTypeDef = TypeDef.create()
            .withId(DOC_TYPE_ID)
            .withSourceId(DOC_SOURCE_ID)
            .withModel(TypeModelDef.EMPTY)
            .build()
        whenever(typesRegistry.getValue(DOC_TYPE_ID)).thenReturn(docTypeDef)

        logger = LoggerFactory.getLogger(SemanticSearchService::class.java) as Logger
        previousLoggerLevel = logger.level
        logger.level = Level.DEBUG
        logAppender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logAppender)
    }

    @AfterEach
    fun tearDown() {
        createdServices.forEach { it.destroy() }
        createdServices.clear()
        logger.detachAppender(logAppender)
        logger.level = previousLoggerLevel
    }

    private fun createSemanticSearchService(
        timeout: Duration = SemanticSearchService.DEFAULT_TIMEOUT,
        maxConcurrentRequests: Int = SemanticSearchService.DEFAULT_MAX_CONCURRENT_REQUESTS,
        remoteAppsApi: EcosRemoteWebAppsApi = remoteWebAppsApi
    ): SemanticSearchService {
        val service = SemanticSearchService(
            recordsService = recordsService,
            ecosContext = GlobalEcosContext.getContext(),
            remoteWebAppsApi = remoteAppsApi,
            semanticSearchTimeout = timeout,
            semanticSearchMaxConcurrentRequests = maxConcurrentRequests
        )
        createdServices.add(service)
        return service
    }

    private fun createDao(
        semanticSearchService: SemanticSearchService = createSemanticSearchService(),
        configureDocuments: Boolean = true
    ): SearchRecordsDao {
        val dao = SearchRecordsDao(
            recordsService = recordsService,
            typesRegistry = typesRegistry,
            ecosContext = GlobalEcosContext.getContext(),
            workspaceService = workspaceService,
            semanticSearchService = semanticSearchService,
            modelServiceFactory = modelServiceFactory
        )
        if (configureDocuments) {
            dao.setGlobalSearchConfig(
                SearchRecordsDao.GlobalSearchConfig(
                    documentTypesToSearch = listOf(
                        SearchRecordsDao.GlobalSearchConfig.DocumentTypeToSearch(
                            typeRef = EntityRef.create("emodel", "type", DOC_TYPE_ID),
                            attsToSearch = listOf("_name")
                        )
                    )
                )
            )
        }
        return dao
    }

    private fun stubRegularSearchGroups(
        ragHandler: (RecordsQuery, Map<String, *>) -> RecsQueryRes<RecordAtts>
    ) {
        val personAtts = createRecordAtts(
            EntityRef.create("emodel", "person", "alice"),
            "Alice Doe",
            "emodel/type@person"
        )
        val docAtts = createRecordAtts(
            EntityRef.create("emodel", "test-doc", "doc-1"),
            "Contract Document",
            "emodel/type@$DOC_TYPE_ID"
        )
        val wsRef = WorkspaceDesc.getRef(WORKSPACE_ID)
        val wsAtts = createRecordAtts(wsRef, "Sales Workspace", "emodel/type@workspace")

        whenever(
            workspaceService.getUserWorkspaces(any(), any(), any(), anyOrNull(), any(), any())
        ).thenReturn(UserWorkspaces(setOf(WORKSPACE_ID), 1L))
        whenever(recordsService.getAtts(any<Collection<EntityRef>>(), any<Map<String, *>>()))
            .thenReturn(listOf(wsAtts))

        doAnswer { invocation ->
            val query = invocation.getArgument<RecordsQuery>(0)
            @Suppress("UNCHECKED_CAST")
            val atts = invocation.getArgument<Map<String, *>>(1)
            when (query.sourceId) {
                AuthorityType.PERSON.sourceId -> RecsQueryRes(listOf(personAtts)).apply { setTotalCount(1) }
                DOC_SOURCE_ID -> RecsQueryRes(listOf(docAtts)).apply { setTotalCount(1) }
                RAG_SEARCH_SOURCE_ID -> ragHandler(query, atts)
                else -> RecsQueryRes()
            }
        }.whenever(recordsService).query(any<RecordsQuery>(), any<Map<String, *>>())
    }

    private fun createRecordAtts(ref: EntityRef, dispName: String, ecosType: String): RecordAtts {
        return RecordAtts(ref).apply {
            setAtt("dispName", dispName)
            setAtt("ecosType", ecosType)
            setAtt("created", CREATED_AT)
            setAtt("modified", MODIFIED_AT)
        }
    }

    private fun autocompleteQuery(
        text: String = "contract",
        types: List<String> = listOf("PEOPLE", "WORKSPACES", "DOCUMENTS", "SEMANTIC"),
        maxItemsForType: Int = 5,
        workspaceId: String? = WORKSPACE_ID,
        fallbackWorkspaces: List<String> = emptyList(),
        maxItems: Int = 20
    ): RecordsQuery {
        return RecordsQuery.create()
            .withSourceId(SearchRecordsDao.ID)
            .withQuery(
                SearchRecordsDao.SearchQuery(
                    text = text,
                    types = types,
                    maxItemsForType = maxItemsForType,
                    workspaceId = workspaceId
                )
            )
            .withWorkspaces(fallbackWorkspaces)
            .withMaxItems(maxItems)
            .build()
    }

    private fun journalQuery(
        text: String = "contract",
        types: List<String> = listOf("PEOPLE", "WORKSPACES", "DOCUMENTS", "SEMANTIC"),
        workspaceId: String? = WORKSPACE_ID,
        fallbackWorkspaces: List<String> = emptyList(),
        maxItems: Int = 20
    ): RecordsQuery {
        val predicates = mutableListOf(
            Predicates.contains("ALL", text),
            Predicates.inVals("types", types)
        )
        if (workspaceId != null) {
            predicates.add(Predicates.eq("workspaceId", workspaceId))
        }
        return RecordsQuery.create()
            .withSourceId(SearchRecordsDao.ID)
            .withLanguage(PredicateService.LANGUAGE_PREDICATE)
            .withQuery(Predicates.and(*predicates.toTypedArray()))
            .withWorkspaces(fallbackWorkspaces)
            .withMaxItems(maxItems)
            .build()
    }

    @Suppress("UNCHECKED_CAST")
    private fun executeSearch(dao: SearchRecordsDao, query: RecordsQuery): List<SearchRecordsDao.SearchRecord> {
        return dao.queryRecords(query) as List<SearchRecordsDao.SearchRecord>
    }

    private fun awaitPermits(service: SemanticSearchService, expectedPermits: Int, timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (service.availablePermits() == expectedPermits) {
                return
            }
            Thread.sleep(10)
        }
        assertThat(service.availablePermits()).isEqualTo(expectedPermits)
    }

    @Test
    fun `connection refused in rag returns other search groups and logs error for autocomplete and journal`() {
        val semanticSearchService = createSemanticSearchService()
        val dao = createDao(semanticSearchService)
        stubRegularSearchGroups { _, _ ->
            throw RuntimeException("Failed to call rag", ConnectException("Connection refused"))
        }

        val queries = listOf(
            autocompleteQuery(),
            journalQuery(),
            journalQuery(workspaceId = null, fallbackWorkspaces = listOf(FALLBACK_WORKSPACE_ID))
        )

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            queries.forEach { query ->
                logAppender.list.clear()
                val records = executeSearch(dao, query)

                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
                assertThat(semanticSearchService.availablePermits())
                    .isEqualTo(semanticSearchService.maxConcurrentRequests)
                assertThat(logAppender.list).anySatisfy { event ->
                    assertThat(event.level).isEqualTo(Level.ERROR)
                    assertThat(event.formattedMessage).contains("Semantic search failed")
                    assertThat(event.throwableProxy?.cause?.className).isEqualTo(ConnectException::class.java.name)
                }
            }
        }
    }

    @Test
    fun `runtime exception in rag returns other search groups and logs error for autocomplete and journal`() {
        val semanticSearchService = createSemanticSearchService()
        val dao = createDao(semanticSearchService)
        stubRegularSearchGroups { _, _ ->
            throw IllegalStateException("RAG 500 internal error")
        }

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            listOf(autocompleteQuery(), journalQuery()).forEach { query ->
                logAppender.list.clear()
                val records = executeSearch(dao, query)

                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
                assertThat(semanticSearchService.availablePermits())
                    .isEqualTo(semanticSearchService.maxConcurrentRequests)
                assertThat(logAppender.list).anySatisfy { event ->
                    assertThat(event.level).isEqualTo(Level.ERROR)
                    assertThat(event.formattedMessage).contains(WORKSPACE_ID)
                    assertThat(event.throwableProxy?.message).contains("RAG 500 internal error")
                }
            }
        }
    }

    @Test
    fun `exception during record mapping is isolated inside semantic search service`() {
        val semanticSearchService = createSemanticSearchService(maxConcurrentRequests = 3)
        val dao = createDao(semanticSearchService)
        val malformedRecord = mock<RecordAtts>()
        whenever(malformedRecord.getId()).thenReturn(EntityRef.create("emodel", "test-doc", "malformed-1"))
        whenever(malformedRecord.getAtt("dispName")).thenReturn(DataValue.create("Broken Record"))
        whenever(malformedRecord.getAtt("ecosType"))
            .thenThrow(IllegalArgumentException("Malformed RAG ecosType attribute"))

        stubRegularSearchGroups { _, _ ->
            RecsQueryRes(listOf(malformedRecord)).apply { setTotalCount(1) }
        }

        val typesWithSemanticInMiddle = listOf("PEOPLE", "SEMANTIC", "WORKSPACES")
        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            listOf(
                autocompleteQuery(types = typesWithSemanticInMiddle),
                journalQuery(types = typesWithSemanticInMiddle)
            ).forEach { query ->
                logAppender.list.clear()
                val records = executeSearch(dao, query)

                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES")
                assertThat(semanticSearchService.availablePermits()).isEqualTo(3)
                assertThat(logAppender.list).anySatisfy { event ->
                    assertThat(event.level).isEqualTo(Level.ERROR)
                    assertThat(event.formattedMessage).contains("Semantic search failed").contains(WORKSPACE_ID)
                    assertThat(event.throwableProxy?.className).isEqualTo(IllegalArgumentException::class.java.name)
                    assertThat(event.throwableProxy?.message).contains("Malformed RAG ecosType attribute")
                }
            }

            logAppender.list.clear()
            val directResult = semanticSearchService.search<String>(
                text = "contract",
                maxItemsForType = 5,
                workspaceId = WORKSPACE_ID,
                attsToRequest = emptyMap(),
                recordMapper = { throw IllegalStateException("Mapper exploded") }
            )
            assertThat(directResult).isEmpty()
            assertThat(semanticSearchService.availablePermits()).isEqualTo(3)
            assertThat(logAppender.list).anySatisfy { event ->
                assertThat(event.level).isEqualTo(Level.ERROR)
                assertThat(event.formattedMessage).contains("Semantic search failed").contains(WORKSPACE_ID)
                assertThat(event.throwableProxy?.message).contains("Mapper exploded")
            }
        }
    }

    @Test
    fun `hung rag exceeding timeout returns within bounded time logs warning and releases permit only on completion`() {
        val timeout = Duration.ofMillis(150)
        val semanticSearchService = createSemanticSearchService(timeout = timeout, maxConcurrentRequests = 2)
        val dao = createDao(semanticSearchService)
        val releaseHungCall = CountDownLatch(1)
        val workerInterrupted = AtomicBoolean(false)

        stubRegularSearchGroups { _, _ ->
            try {
                releaseHungCall.await(10, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                workerInterrupted.set(true)
                throw e
            }
            throw IllegalStateException("Late RAG failure after timeout")
        }

        try {
            AuthContext.runAs("alice", listOf(AuthRole.USER)) {
                val startNanos = System.nanoTime()
                val autocompleteRes = executeSearch(dao, autocompleteQuery())
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

                assertThat(autocompleteRes.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
                assertThat(elapsedMs).isBetween(100L, 2_000L)
                // Worker must NOT be cancelled/interrupted on timeout; it keeps holding the permit
                assertThat(workerInterrupted.get()).isFalse()
                assertThat(semanticSearchService.availablePermits()).isEqualTo(1)
                assertThat(logAppender.list).anySatisfy { event ->
                    assertThat(event.level).isEqualTo(Level.WARN)
                    assertThat(event.formattedMessage).contains("timed out").contains(WORKSPACE_ID)
                }

                logAppender.list.clear()
                val journalStartNanos = System.nanoTime()
                val journalRes = executeSearch(dao, journalQuery())
                val journalElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - journalStartNanos)

                assertThat(journalRes.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
                assertThat(journalElapsedMs).isBetween(100L, 2_000L)
                assertThat(semanticSearchService.availablePermits()).isEqualTo(0)
                assertThat(logAppender.list).anySatisfy { event ->
                    assertThat(event.level).isEqualTo(Level.WARN)
                    assertThat(event.formattedMessage).contains("timed out").contains(WORKSPACE_ID)
                }
            }
        } finally {
            releaseHungCall.countDown()
        }

        awaitPermits(semanticSearchService, 2)
        assertThat(workerInterrupted.get()).isFalse()
        assertThat(logAppender.list).anySatisfy { event ->
            assertThat(event.level).isEqualTo(Level.DEBUG)
            assertThat(event.formattedMessage).contains("Late semantic search failure after timeout")
        }
    }

    @Test
    fun `concurrency saturation fails fast skips rag logs warning and recovers after permits release`() {
        val timeout = Duration.ofMillis(400)
        val semanticSearchService = createSemanticSearchService(timeout = timeout, maxConcurrentRequests = 2)
        val dao = createDao(semanticSearchService)
        val releaseHungCalls = CountDownLatch(1)
        val ragInvocations = AtomicInteger(0)
        val failHungCalls = AtomicBoolean(true)
        val fastTypes = listOf("PEOPLE", "WORKSPACES", "SEMANTIC")

        val semanticRecord = createRecordAtts(
            EntityRef.create("emodel", "test-doc", "semantic-1"),
            "Semantic Match",
            "emodel/type@$DOC_TYPE_ID"
        )

        stubRegularSearchGroups { _, _ ->
            ragInvocations.incrementAndGet()
            if (failHungCalls.get()) {
                releaseHungCalls.await(10, TimeUnit.SECONDS)
                RecsQueryRes()
            } else {
                RecsQueryRes(listOf(semanticRecord)).apply { setTotalCount(1) }
            }
        }

        try {
            AuthContext.runAs("alice", listOf(AuthRole.USER)) {
                // Saturate both permits via 2 hung requests that time out while workers remain in flight
                executeSearch(dao, autocompleteQuery(types = fastTypes))
                executeSearch(dao, journalQuery(types = fastTypes))
                assertThat(ragInvocations.get()).isEqualTo(2)
                assertThat(semanticSearchService.availablePermits()).isEqualTo(0)

                // Subsequent autocomplete and journal searches must fail fast without calling rag/rag-search
                listOf(autocompleteQuery(types = fastTypes), journalQuery(types = fastTypes)).forEach { query ->
                    logAppender.list.clear()
                    val startNanos = System.nanoTime()
                    val records = executeSearch(dao, query)
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

                    assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES")
                    assertThat(elapsedMs).isLessThan(150L)
                    assertThat(ragInvocations.get()).isEqualTo(2)
                    assertThat(logAppender.list).anySatisfy { event ->
                        assertThat(event.level).isEqualTo(Level.WARN)
                        assertThat(event.formattedMessage)
                            .contains("concurrency limit (2)")
                            .contains(WORKSPACE_ID)
                    }
                }
            }
        } finally {
            failHungCalls.set(false)
            releaseHungCalls.countDown()
        }

        // Wait for background hung workers to finish and release permits
        awaitPermits(semanticSearchService, 2)

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            val recoveredAutocomplete = executeSearch(dao, autocompleteQuery(types = fastTypes))
            assertThat(recoveredAutocomplete.map { it.groupType })
                .containsExactly("PEOPLE", "WORKSPACES", "SEMANTIC")
            assertThat(recoveredAutocomplete.last().getDisplayName()).isEqualTo("Semantic Match")

            val recoveredJournal = executeSearch(dao, journalQuery(types = fastTypes))
            assertThat(recoveredJournal.map { it.groupType })
                .containsExactly("PEOPLE", "WORKSPACES", "SEMANTIC")
            assertThat(ragInvocations.get()).isEqualTo(4)
            assertThat(semanticSearchService.availablePermits()).isEqualTo(2)
        }
    }

    @Test
    fun `healthy rag returns semantic results preserves query contract and propagates real EcosContext and AuthContext`() {
        val semanticSearchService = createSemanticSearchService()
        val dao = createDao(semanticSearchService)
        val capturedQuery = AtomicReference<RecordsQuery>()
        val capturedAtts = AtomicReference<Map<String, *>>()
        val capturedUser = AtomicReference<String>()
        val capturedAuthorities = AtomicReference<List<String>>()
        val capturedThreadName = AtomicReference<String>()
        val capturedIsVirtual = AtomicBoolean(false)

        val semanticRef = EntityRef.create("emodel", "test-doc", "semantic-hit-1")
        val semanticAtts = createRecordAtts(semanticRef, "Semantic Contract", "emodel/type@$DOC_TYPE_ID")

        stubRegularSearchGroups { query, atts ->
            capturedQuery.set(query)
            capturedAtts.set(atts)
            capturedUser.set(AuthContext.getCurrentUser())
            capturedAuthorities.set(AuthContext.getCurrentAuthorities())
            capturedThreadName.set(Thread.currentThread().name)
            capturedIsVirtual.set(Thread.currentThread().isVirtual)
            RecsQueryRes(listOf(semanticAtts)).apply { setTotalCount(1) }
        }

        val cases = listOf(
            Triple(
                autocompleteQuery(text = "  contract  ", maxItemsForType = 7, workspaceId = WORKSPACE_ID),
                WORKSPACE_ID,
                7
            ),
            Triple(
                autocompleteQuery(
                    text = "contract",
                    maxItemsForType = 6,
                    workspaceId = null,
                    fallbackWorkspaces = listOf(FALLBACK_WORKSPACE_ID)
                ),
                FALLBACK_WORKSPACE_ID,
                6
            ),
            Triple(
                journalQuery(text = "contract", workspaceId = WORKSPACE_ID, maxItems = 15),
                WORKSPACE_ID,
                15
            ),
            Triple(
                journalQuery(
                    text = "contract",
                    workspaceId = null,
                    fallbackWorkspaces = listOf(FALLBACK_WORKSPACE_ID),
                    maxItems = 12
                ),
                FALLBACK_WORKSPACE_ID,
                12
            )
        )

        AuthContext.runAs("alice", listOf(AuthRole.USER, "GROUP_sales-team")) {
            cases.forEach { (query, expectedWs, expectedMaxItems) ->
                val records = executeSearch(dao, query)

                assertThat(records.map { it.groupType })
                    .containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS", "SEMANTIC")
                val semantic = records.last()
                assertThat(semantic.rec).isEqualTo(semanticRef)
                assertThat(semantic.getDisplayName()).isEqualTo("Semantic Contract")
                assertThat(semantic.getEcosType()).isEqualTo(EntityRef.create("emodel", "type", DOC_TYPE_ID))
                assertThat(semantic.getCreated()).isEqualTo(CREATED_AT)
                assertThat(semantic.getModified()).isEqualTo(MODIFIED_AT)

                val ragQuery = capturedQuery.get()
                assertThat(ragQuery.sourceId).isEqualTo(RAG_SEARCH_SOURCE_ID)
                assertThat(ragQuery.page.maxItems).isEqualTo(expectedMaxItems)
                val queryMap = ragQuery.query.asMap(String::class.java, Any::class.java)
                assertThat(queryMap["text"]).isEqualTo("contract")
                assertThat((queryMap["maxItemsForType"] as Number).toInt()).isEqualTo(expectedMaxItems)
                assertThat(queryMap["workspaceId"]).isEqualTo(expectedWs)
                assertThat(queryMap["sourceType"]).isEqualTo("ECOS")

                assertThat(capturedAtts.get()).isEqualTo(
                    mapOf(
                        "dispName" to ScalarType.DISP.schema,
                        "ecosType" to RecordConstants.ATT_TYPE + ScalarType.ID.schema,
                        "created" to RecordConstants.ATT_CREATED,
                        "modified" to RecordConstants.ATT_MODIFIED
                    )
                )

                assertThat(capturedUser.get()).isEqualTo("alice")
                assertThat(capturedAuthorities.get()).containsExactlyInAnyOrder(AuthRole.USER, "GROUP_sales-team")
                assertThat(capturedThreadName.get()).startsWith("semantic-search-")
                assertThat(capturedIsVirtual.get()).isTrue()
                assertThat(semanticSearchService.availablePermits())
                    .isEqualTo(semanticSearchService.maxConcurrentRequests)
            }
        }
    }

    @Test
    fun `unregistered rag missing workspace and query without semantic skip rag and leave permits untouched`() {
        val semanticSearchService = createSemanticSearchService()
        val dao = createDao(semanticSearchService)
        val ragInvocations = AtomicInteger(0)
        stubRegularSearchGroups { _, _ ->
            ragInvocations.incrementAndGet()
            RecsQueryRes()
        }

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            // 1. Unregistered RAG
            whenever(remoteWebAppsApi.isAppAvailable("rag")).thenReturn(false)
            listOf(autocompleteQuery(), journalQuery()).forEach { query ->
                val records = executeSearch(dao, query)
                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
            }
            assertThat(ragInvocations.get()).isZero()
            assertThat(semanticSearchService.availablePermits())
                .isEqualTo(semanticSearchService.maxConcurrentRequests)

            // 2. Missing / blank workspaceId (no fallback workspaces)
            whenever(remoteWebAppsApi.isAppAvailable("rag")).thenReturn(true)
            listOf(
                autocompleteQuery(workspaceId = null),
                autocompleteQuery(workspaceId = "   "),
                journalQuery(workspaceId = null),
                journalQuery(workspaceId = "  ")
            ).forEach { query ->
                val records = executeSearch(dao, query)
                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
            }
            assertThat(ragInvocations.get()).isZero()
            assertThat(semanticSearchService.availablePermits())
                .isEqualTo(semanticSearchService.maxConcurrentRequests)
        }

        // 3. Query without SEMANTIC group must not even check isAppAvailable
        val freshRemoteWebAppsApi: EcosRemoteWebAppsApi = mock()
        val noSemanticService = createSemanticSearchService(remoteAppsApi = freshRemoteWebAppsApi)
        val daoNoSemantic = createDao(noSemanticService, configureDocuments = false)

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            listOf(
                autocompleteQuery(types = listOf("PEOPLE", "WORKSPACES")),
                journalQuery(types = listOf("PEOPLE", "WORKSPACES"))
            ).forEach { query ->
                val records = executeSearch(daoNoSemantic, query)
                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES")
            }
        }
        verify(freshRemoteWebAppsApi, never()).isAppAvailable(any())
        assertThat(ragInvocations.get()).isZero()
        assertThat(noSemanticService.availablePermits())
            .isEqualTo(noSemanticService.maxConcurrentRequests)
    }

    @Test
    fun `non semantic search failures propagate and are not swallowed in autocomplete and journal`() {
        val dao = createDao()

        // PEOPLE failure must propagate
        doAnswer { invocation ->
            val query = invocation.getArgument<RecordsQuery>(0)
            if (query.sourceId == AuthorityType.PERSON.sourceId) {
                throw IllegalStateException("Person search failure")
            }
            RecsQueryRes<RecordAtts>()
        }.whenever(recordsService).query(any<RecordsQuery>(), any<Map<String, *>>())

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            listOf(autocompleteQuery(), journalQuery()).forEach { query ->
                assertThatThrownBy { dao.queryRecords(query) }
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessage("Person search failure")
            }
        }

        // WORKSPACES failure must propagate
        stubRegularSearchGroups { _, _ -> RecsQueryRes() }
        whenever(
            workspaceService.getUserWorkspaces(any(), any(), any(), anyOrNull(), any(), any())
        ).thenThrow(IllegalArgumentException("Workspace service failure"))

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            listOf(autocompleteQuery(), journalQuery()).forEach { query ->
                assertThatThrownBy { dao.queryRecords(query) }
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessage("Workspace service failure")
            }
        }
    }

    @Test
    fun `jvm error from rag propagates instead of being swallowed`() {
        val semanticSearchService = createSemanticSearchService()
        val dao = createDao(semanticSearchService)
        stubRegularSearchGroups { _, _ ->
            throw AssertionError("Fatal JVM error")
        }

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            assertThatThrownBy { dao.queryRecords(autocompleteQuery()) }
                .isInstanceOf(AssertionError::class.java)
                .hasMessage("Fatal JVM error")
        }
        assertThat(semanticSearchService.availablePermits())
            .isEqualTo(semanticSearchService.maxConcurrentRequests)
    }

    @Test
    fun `caller thread interruption restores interrupt flag returns other groups and preserves permit ownership`() {
        val semanticSearchService = createSemanticSearchService(
            timeout = Duration.ofSeconds(5),
            maxConcurrentRequests = 1
        )
        val dao = createDao(semanticSearchService)
        val workerStarted = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)

        stubRegularSearchGroups { _, _ ->
            workerStarted.countDown()
            releaseWorker.await(10, TimeUnit.SECONDS)
            RecsQueryRes()
        }

        val interruptedFlagObserved = AtomicBoolean(false)
        val resultRef = AtomicReference<List<SearchRecordsDao.SearchRecord>>()
        val callerThread = Thread {
            AuthContext.runAs("alice", listOf(AuthRole.USER)) {
                resultRef.set(executeSearch(dao, autocompleteQuery()))
                interruptedFlagObserved.set(Thread.currentThread().isInterrupted)
            }
        }
        callerThread.start()

        try {
            assertThat(workerStarted.await(3, TimeUnit.SECONDS)).isTrue()
            callerThread.interrupt()
            callerThread.join(3_000)

            assertThat(callerThread.isAlive).isFalse()
            assertThat(interruptedFlagObserved.get()).isTrue()
            assertThat(resultRef.get().map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
            // Worker is still running so permit MUST still be held
            assertThat(semanticSearchService.availablePermits()).isZero()
            assertThat(logAppender.list).anySatisfy { event ->
                assertThat(event.level).isEqualTo(Level.WARN)
                assertThat(event.formattedMessage).contains("interrupted").contains(WORKSPACE_ID)
            }
        } finally {
            releaseWorker.countDown()
        }

        awaitPermits(semanticSearchService, 1)
    }

    @Test
    fun `non positive config values fall back to defaults and application yml defines defaults`() {
        val zeroService = createSemanticSearchService(timeout = Duration.ZERO, maxConcurrentRequests = 0)
        assertThat(zeroService.timeout).isEqualTo(Duration.ofSeconds(5))
        assertThat(zeroService.maxConcurrentRequests).isEqualTo(10)
        assertThat(zeroService.availablePermits()).isEqualTo(10)

        val negativeService = createSemanticSearchService(
            timeout = Duration.ofSeconds(-3),
            maxConcurrentRequests = -2
        )
        assertThat(negativeService.timeout).isEqualTo(Duration.ofSeconds(5))
        assertThat(negativeService.maxConcurrentRequests).isEqualTo(10)
        assertThat(negativeService.availablePermits()).isEqualTo(10)

        val warnMessages = logAppender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertThat(warnMessages).hasSizeGreaterThanOrEqualTo(4)
        assertThat(warnMessages).anyMatch { it.contains("ecos.model.search.semantic.maxConcurrentRequests=0") }
        assertThat(warnMessages).anyMatch { it.contains("ecos.model.search.semantic.maxConcurrentRequests=-2") }

        val yamlFactory = YamlPropertiesFactoryBean().apply {
            setResources(ClassPathResource("config/application.yml"))
        }
        val props = requireNotNull(yamlFactory.`object`)
        assertThat(props.getProperty("ecos.model.search.semantic.timeout")).isEqualTo("5s")
        assertThat(props.getProperty("ecos.model.search.semantic.maxConcurrentRequests")).isEqualTo("10")

        AnnotationConfigApplicationContext().use { ctx ->
            ctx.environment.propertySources.addFirst(PropertiesPropertySource("applicationYml", props))
            ctx.beanFactory.conversionService = ApplicationConversionService.getSharedInstance()
            ctx.beanFactory.registerSingleton("recordsService", recordsService)
            ctx.beanFactory.registerSingleton("ecosContext", GlobalEcosContext.getContext())
            ctx.beanFactory.registerSingleton("remoteWebAppsApi", remoteWebAppsApi)
            ctx.register(PropertySourcesPlaceholderConfigurer::class.java, SemanticSearchService::class.java)
            ctx.refresh()

            val springBoundService = ctx.getBean(SemanticSearchService::class.java)
            assertThat(springBoundService.timeout).isEqualTo(Duration.ofSeconds(5))
            assertThat(springBoundService.maxConcurrentRequests).isEqualTo(10)
            assertThat(springBoundService.availablePermits()).isEqualTo(10)
        }
    }

    @Test
    fun `rag availability check exception preserves surrounding groups skips rag keeps permits and logs error`() {
        val semanticSearchService = createSemanticSearchService(maxConcurrentRequests = 3)
        val dao = createDao(semanticSearchService)
        val ragInvocations = AtomicInteger(0)
        stubRegularSearchGroups { _, _ ->
            ragInvocations.incrementAndGet()
            RecsQueryRes()
        }
        whenever(remoteWebAppsApi.isAppAvailable("rag"))
            .thenThrow(IllegalStateException("Pinned route for 'rag' is not available"))

        val typesWithSemanticInMiddle = listOf("PEOPLE", "SEMANTIC", "WORKSPACES")
        val queries = listOf(
            autocompleteQuery(types = typesWithSemanticInMiddle),
            journalQuery(types = typesWithSemanticInMiddle)
        )

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            queries.forEach { query ->
                logAppender.list.clear()
                val records = executeSearch(dao, query)

                assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES")
                assertThat(ragInvocations.get()).isZero()
                assertThat(semanticSearchService.availablePermits()).isEqualTo(3)
                assertThat(logAppender.list).anySatisfy { event ->
                    assertThat(event.level).isEqualTo(Level.ERROR)
                    assertThat(event.formattedMessage)
                        .contains("Failed to check availability of 'rag' app")
                        .contains(WORKSPACE_ID)
                    assertThat(event.throwableProxy?.className).isEqualTo(IllegalStateException::class.java.name)
                }
            }
        }
    }

    @Test
    fun `jvm error from rag availability check propagates instead of being swallowed`() {
        val semanticSearchService = createSemanticSearchService(maxConcurrentRequests = 2)
        val dao = createDao(semanticSearchService)
        stubRegularSearchGroups { _, _ -> RecsQueryRes() }
        whenever(remoteWebAppsApi.isAppAvailable("rag"))
            .thenThrow(AssertionError("Fatal availability check error"))

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            assertThatThrownBy { dao.queryRecords(autocompleteQuery()) }
                .isInstanceOf(AssertionError::class.java)
                .hasMessage("Fatal availability check error")
        }
        assertThat(semanticSearchService.availablePermits()).isEqualTo(2)
    }

    @Test
    fun `destroy shuts down semantic executor gracefully without leaking permits`() {
        val semanticSearchService = createSemanticSearchService(maxConcurrentRequests = 2)
        val dao = createDao(semanticSearchService)
        stubRegularSearchGroups { _, _ -> RecsQueryRes() }

        semanticSearchService.destroy()

        AuthContext.runAs("alice", listOf(AuthRole.USER)) {
            val records = executeSearch(dao, autocompleteQuery())
            assertThat(records.map { it.groupType }).containsExactly("PEOPLE", "WORKSPACES", "DOCUMENTS")
        }
        assertThat(semanticSearchService.availablePermits()).isEqualTo(2)
        assertThat(logAppender.list).anySatisfy { event ->
            assertThat(event.level).isEqualTo(Level.WARN)
            assertThat(event.formattedMessage).contains("Failed to submit semantic search request")
        }
    }
}
