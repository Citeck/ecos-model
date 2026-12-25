package ru.citeck.ecos.model.domain.search.api

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import ru.citeck.ecos.apps.app.service.LocalAppService
import ru.citeck.ecos.commons.data.MLText
import ru.citeck.ecos.commons.utils.resource.ResourceUtils
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.data.sql.domain.DbDomainConfig
import ru.citeck.ecos.data.sql.domain.DbDomainFactory
import ru.citeck.ecos.data.sql.records.DbRecordsDaoConfig
import ru.citeck.ecos.data.sql.service.DbDataServiceConfig
import ru.citeck.ecos.model.AuthoritiesHelper
import ru.citeck.ecos.model.EcosModelApp
import ru.citeck.ecos.model.domain.authorities.constant.PersonConstants
import ru.citeck.ecos.model.domain.search.service.SemanticSearchService
import ru.citeck.ecos.model.domain.workspace.desc.WorkspaceDesc
import ru.citeck.ecos.model.domain.workspace.dto.Workspace
import ru.citeck.ecos.model.domain.workspace.dto.WorkspaceMember
import ru.citeck.ecos.model.domain.workspace.dto.WorkspaceMemberRole
import ru.citeck.ecos.model.domain.workspace.dto.WorkspaceVisibility
import ru.citeck.ecos.model.domain.workspace.service.EmodelWorkspaceService
import ru.citeck.ecos.model.lib.attributes.dto.AttributeDef
import ru.citeck.ecos.model.lib.attributes.dto.AttributeType
import ru.citeck.ecos.model.lib.authorities.AuthorityType
import ru.citeck.ecos.model.lib.type.dto.QueryPermsPolicy
import ru.citeck.ecos.model.lib.type.dto.TypeModelDef
import ru.citeck.ecos.model.lib.type.dto.WorkspaceScope
import ru.citeck.ecos.model.lib.utils.ModelUtils
import ru.citeck.ecos.model.type.service.TypesService
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.atts.schema.annotation.AttName
import ru.citeck.ecos.records3.record.dao.query.RecordsQueryDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.apps.EcosRemoteWebAppsApi
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.model.type.dto.TypeDef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.net.ConnectException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(
    classes = [EcosModelApp::class],
    properties = [
        "ecos.model.search.semantic.timeout=300ms",
        "ecos.model.search.semantic.maxConcurrentRequests=2"
    ]
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchRecordsDaoIntegrationTest {

    companion object {
        private const val SEARCH_TOKEN = "SearchInt696Token"
        private const val REGULAR_USER = "search-int-696-user"
        private const val OTHER_USER = "search-int-696-other"
        private const val ACCESSIBLE_WS = "search-int-696-ws-accessible"
        private const val INACCESSIBLE_WS = "search-int-696-ws-secret"
        private const val DOC_SOURCE_ID = "test-search-int-696-docs"
        private const val DOC_TYPE_ID = "test-search-int-696-doc"
        private const val RAG_SOURCE_ID = "rag/rag-search"

        private val SEARCH_RESULT_ATTS = mapOf(
            "displayName" to "displayName",
            "groupType" to "groupType",
            "ecosType" to "ecosType?id"
        )
    }

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var searchRecordsDao: SearchRecordsDao

    @Autowired
    private lateinit var semanticSearchService: SemanticSearchService

    @Autowired
    private lateinit var localAppService: LocalAppService

    @Autowired
    private lateinit var workspaceService: EmodelWorkspaceService

    @Autowired
    private lateinit var dbDomainFactory: DbDomainFactory

    @Autowired
    private lateinit var typesService: TypesService

    @Autowired
    private lateinit var authoritiesHelper: AuthoritiesHelper

    @MockitoSpyBean
    private lateinit var remoteWebAppsApi: EcosRemoteWebAppsApi

    private val refsToDelete = mutableListOf<EntityRef>()
    private val workspacesToDelete = mutableListOf<String>()
    private lateinit var accessibleDocRef: EntityRef
    private lateinit var inaccessibleDocRef: EntityRef
    private lateinit var semanticDocRef: EntityRef

    @Volatile
    private var ragBehavior: (RecordsQuery) -> RecsQueryRes<*> = { RecsQueryRes<Any>() }

    private class StubRagRecord(
        val id: EntityRef,
        @AttName("_disp")
        val disp: String,
        @AttName("_type")
        val type: EntityRef,
        @AttName("_created")
        val created: Instant,
        @AttName("_modified")
        val modified: Instant
    )

    private val stubRagDao = object : RecordsQueryDao {
        override fun getId(): String = RAG_SOURCE_ID

        override fun queryRecords(recsQuery: RecordsQuery): Any? {
            return ragBehavior.invoke(recsQuery)
        }
    }

    @BeforeAll
    fun setUp() {
        AuthContext.runAsSystem {
            localAppService.deployLocalArtifacts(ResourceUtils.getFile("classpath:eapps/artifacts"))

            refsToDelete.add(
                authoritiesHelper.createPerson(
                    REGULAR_USER,
                    PersonConstants.ATT_FIRST_NAME to SEARCH_TOKEN,
                    PersonConstants.ATT_LAST_NAME to "Regular"
                )
            )
            refsToDelete.add(
                authoritiesHelper.createPerson(
                    OTHER_USER,
                    PersonConstants.ATT_FIRST_NAME to "Other",
                    PersonConstants.ATT_LAST_NAME to "Owner"
                )
            )

            workspacesToDelete.add(
                workspaceService.deployWorkspace(
                    Workspace.create()
                        .withId(ACCESSIBLE_WS)
                        .withName(MLText("$SEARCH_TOKEN Accessible Workspace"))
                        .withVisibility(WorkspaceVisibility.PRIVATE)
                        .withWorkspaceMembers(
                            listOf(
                                WorkspaceMember.create()
                                    .withMemberId("member-regular")
                                    .withAuthorities(listOf(AuthorityType.PERSON.getRef(REGULAR_USER)))
                                    .withMemberRole(WorkspaceMemberRole.USER)
                                    .build()
                            )
                        )
                        .build()
                )
            )

            workspacesToDelete.add(
                workspaceService.deployWorkspace(
                    Workspace.create()
                        .withId(INACCESSIBLE_WS)
                        .withName(MLText("$SEARCH_TOKEN Secret Workspace"))
                        .withVisibility(WorkspaceVisibility.PRIVATE)
                        .withWorkspaceMembers(
                            listOf(
                                WorkspaceMember.create()
                                    .withMemberId("member-other")
                                    .withAuthorities(listOf(AuthorityType.PERSON.getRef(OTHER_USER)))
                                    .withMemberRole(WorkspaceMemberRole.MANAGER)
                                    .build()
                            )
                        )
                        .build()
                )
            )

            typesService.save(
                TypeDef.create()
                    .withId(DOC_TYPE_ID)
                    .withSourceId(DOC_SOURCE_ID)
                    .withDispNameTemplate(MLText("\${title}"))
                    .withModel(
                        TypeModelDef.create()
                            .withAttributes(
                                listOf(
                                    AttributeDef.create()
                                        .withId("title")
                                        .withType(AttributeType.TEXT)
                                        .build()
                                )
                            )
                            .build()
                    )
                    .withWorkspaceScope(WorkspaceScope.PRIVATE)
                    .withDefaultWorkspace(ACCESSIBLE_WS)
                    .withQueryPermsPolicy(QueryPermsPolicy.OWN)
                    .build()
            )

            val docsDao = dbDomainFactory.create(
                DbDomainConfig.create()
                    .withRecordsDao(
                        DbRecordsDaoConfig.create {
                            withId(DOC_SOURCE_ID)
                            withTypeRef(ModelUtils.getTypeRef(DOC_TYPE_ID))
                        }
                    )
                    .withDataService(
                        DbDataServiceConfig.create {
                            withTable("test_search_int_696_docs")
                            withStoreTableMeta(true)
                        }
                    )
                    .build()
            ).withSchema("ecos_data").build()
            recordsService.register(docsDao)

            accessibleDocRef = recordsService.create(
                DOC_SOURCE_ID,
                mapOf(
                    "title" to "$SEARCH_TOKEN Accessible Doc",
                    RecordConstants.ATT_WORKSPACE to ACCESSIBLE_WS
                )
            )
            refsToDelete.add(accessibleDocRef)

            inaccessibleDocRef = recordsService.create(
                DOC_SOURCE_ID,
                mapOf(
                    "title" to "$SEARCH_TOKEN Secret Doc",
                    RecordConstants.ATT_WORKSPACE to INACCESSIBLE_WS
                )
            )
            refsToDelete.add(inaccessibleDocRef)

            semanticDocRef = EntityRef.create("emodel", DOC_SOURCE_ID, "semantic-hit-696")

            searchRecordsDao.setGlobalSearchConfig(
                SearchRecordsDao.GlobalSearchConfig(
                    documentTypesToSearch = listOf(
                        SearchRecordsDao.GlobalSearchConfig.DocumentTypeToSearch(
                            typeRef = ModelUtils.getTypeRef(DOC_TYPE_ID),
                            attsToSearch = listOf("title")
                        )
                    )
                )
            )

            recordsService.register(stubRagDao)
        }
    }

    @BeforeEach
    fun resetMocks() {
        whenever(remoteWebAppsApi.isAppAvailable("rag")).thenReturn(true)
        ragBehavior = { RecsQueryRes<Any>() }
    }

    @AfterAll
    fun tearDown() {
        searchRecordsDao.setGlobalSearchConfig(SearchRecordsDao.GlobalSearchConfig())
        recordsService.unregister(RAG_SOURCE_ID)
        AuthContext.runAsSystem {
            refsToDelete.reversed().forEach { ref ->
                try {
                    recordsService.delete(ref)
                } catch (_: Exception) {
                    // ignore cleanup errors
                }
            }
            workspacesToDelete.reversed().forEach { wsId ->
                try {
                    workspaceService.deleteWorkspace(wsId)
                } catch (_: Exception) {
                    // ignore cleanup errors
                }
            }
        }
        recordsService.unregister(DOC_SOURCE_ID)
    }

    private fun queryAutocomplete(): List<RecordAtts> {
        return recordsService.query(
            RecordsQuery.create()
                .withSourceId("emodel/search")
                .withQuery(
                    SearchRecordsDao.SearchQuery(
                        text = SEARCH_TOKEN,
                        types = listOf("PEOPLE", "WORKSPACES", "DOCUMENTS", "SEMANTIC"),
                        maxItemsForType = 5,
                        workspaceId = ACCESSIBLE_WS
                    )
                )
                .withMaxItems(20)
                .build(),
            SEARCH_RESULT_ATTS
        ).getRecords()
    }

    private fun queryJournal(): List<RecordAtts> {
        return recordsService.query(
            RecordsQuery.create()
                .withSourceId("emodel/search")
                .withLanguage(PredicateService.LANGUAGE_PREDICATE)
                .withQuery(
                    Predicates.and(
                        Predicates.contains("ALL", SEARCH_TOKEN),
                        Predicates.inVals("types", listOf("PEOPLE", "WORKSPACES", "DOCUMENTS", "SEMANTIC"))
                    )
                )
                .withWorkspaces(listOf(ACCESSIBLE_WS))
                .withMaxItems(20)
                .build(),
            SEARCH_RESULT_ATTS
        ).getRecords()
    }

    private fun assertPermissionBoundedRegularResults(results: List<RecordAtts>) {
        val byGroup = results.groupBy { it.getAtt("groupType").asText() }

        assertThat(byGroup["PEOPLE"].orEmpty().map { it.getId().getLocalId() })
            .contains(REGULAR_USER)
        assertThat(byGroup["WORKSPACES"].orEmpty().map { it.getId() })
            .contains(WorkspaceDesc.getRef(ACCESSIBLE_WS))
            .doesNotContain(WorkspaceDesc.getRef(INACCESSIBLE_WS))
        assertThat(byGroup["DOCUMENTS"].orEmpty().map { it.getId().getLocalId() })
            .contains(accessibleDocRef.getLocalId())
            .doesNotContain(inaccessibleDocRef.getLocalId())
    }

    private fun awaitPermits(expectedPermits: Int, timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (semanticSearchService.availablePermits() == expectedPermits) {
                return
            }
            Thread.sleep(10)
        }
        assertThat(semanticSearchService.availablePermits()).isEqualTo(expectedPermits)
    }

    @Test
    fun `spring binds semantic search timeout and max concurrent requests properties`() {
        assertThat(semanticSearchService.timeout).isEqualTo(Duration.ofMillis(300))
        assertThat(semanticSearchService.maxConcurrentRequests).isEqualTo(2)
        assertThat(semanticSearchService.availablePermits()).isEqualTo(2)
    }

    @Test
    fun `healthy rag returns semantic results with user auth and workspace permission boundaries`() {
        val capturedUser = AtomicReference<String>()
        val capturedAuthorities = AtomicReference<List<String>>()
        val capturedWorkspace = AtomicReference<String>()
        val capturedSourceType = AtomicReference<String>()

        ragBehavior = { query ->
            capturedUser.set(AuthContext.getCurrentUser())
            capturedAuthorities.set(AuthContext.getCurrentAuthorities())
            val payload = query.query.asMap(String::class.java, Any::class.java)
            capturedWorkspace.set(payload["workspaceId"]?.toString())
            capturedSourceType.set(payload["sourceType"]?.toString())

            val semanticRec = StubRagRecord(
                id = semanticDocRef,
                disp = "$SEARCH_TOKEN Semantic Hit",
                type = ModelUtils.getTypeRef(DOC_TYPE_ID),
                created = Instant.now(),
                modified = Instant.now()
            )
            RecsQueryRes(listOf(semanticRec)).apply { setTotalCount(1) }
        }

        AuthContext.runAsFull(REGULAR_USER, listOf(AuthRole.USER)) {
            listOf(queryAutocomplete(), queryJournal()).forEach { results ->
                assertPermissionBoundedRegularResults(results)
                val semanticRecords = results.filter { it.getAtt("groupType").asText() == "SEMANTIC" }
                assertThat(semanticRecords).hasSize(1)
                assertThat(semanticRecords.single().getId().getLocalId()).isEqualTo(semanticDocRef.getLocalId())
                assertThat(semanticRecords.single().getAtt("displayName").asText())
                    .isEqualTo("$SEARCH_TOKEN Semantic Hit")
                assertThat(semanticRecords.single().getAtt("ecosType").asText())
                    .isEqualTo(ModelUtils.getTypeRef(DOC_TYPE_ID).toString())
                assertThat(capturedUser.get()).isEqualTo(REGULAR_USER)
                assertThat(capturedAuthorities.get()).contains(AuthRole.USER)
                assertThat(capturedAuthorities.get()).doesNotContain(AuthRole.ADMIN, AuthRole.SYSTEM)
                assertThat(capturedWorkspace.get()).isEqualTo(ACCESSIBLE_WS)
                assertThat(capturedSourceType.get()).isEqualTo("ECOS")
            }
        }
        assertThat(semanticSearchService.availablePermits()).isEqualTo(2)
    }

    @Test
    fun `failing rag preserves permission bounded regular search results in autocomplete and journal`() {
        ragBehavior = {
            throw RuntimeException("Connection refused to rag", ConnectException("Connection refused"))
        }

        AuthContext.runAsFull(REGULAR_USER, listOf(AuthRole.USER)) {
            listOf(queryAutocomplete(), queryJournal()).forEach { results ->
                assertPermissionBoundedRegularResults(results)
                assertThat(results.filter { it.getAtt("groupType").asText() == "SEMANTIC" }).isEmpty()
            }
        }
        assertThat(semanticSearchService.availablePermits()).isEqualTo(2)
    }

    @Test
    fun `slow rag times out within configured bound and preserves permission bounded regular results`() {
        val releaseSlowRag = CountDownLatch(1)
        ragBehavior = {
            releaseSlowRag.await(10, TimeUnit.SECONDS)
            RecsQueryRes<Any>()
        }

        try {
            AuthContext.runAsFull(REGULAR_USER, listOf(AuthRole.USER)) {
                listOf(::queryAutocomplete, ::queryJournal).forEach { queryFn ->
                    val startNanos = System.nanoTime()
                    val results = queryFn.invoke()
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

                    assertThat(elapsedMs).isLessThan(2_000L)
                    assertPermissionBoundedRegularResults(results)
                    assertThat(results.filter { it.getAtt("groupType").asText() == "SEMANTIC" }).isEmpty()
                }
            }
        } finally {
            releaseSlowRag.countDown()
        }

        awaitPermits(2)
    }
}
