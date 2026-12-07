package ru.citeck.ecos.model.domain.workspace

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.apps.app.service.LocalAppService
import ru.citeck.ecos.commons.data.MLText
import ru.citeck.ecos.commons.exception.I18nRuntimeException
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.AuthoritiesHelper
import ru.citeck.ecos.model.EcosModelApp
import ru.citeck.ecos.model.domain.workspace.desc.WorkspaceDesc
import ru.citeck.ecos.model.domain.workspace.dto.Workspace
import ru.citeck.ecos.model.domain.workspace.dto.WorkspaceMember
import ru.citeck.ecos.model.domain.workspace.dto.WorkspaceMemberRole
import ru.citeck.ecos.model.domain.workspace.dto.WorkspaceVisibility
import ru.citeck.ecos.model.domain.workspace.service.EmodelWorkspaceService
import ru.citeck.ecos.model.lib.authorities.AuthorityType
import ru.citeck.ecos.model.lib.permissions.dto.PermissionLevel
import ru.citeck.ecos.model.lib.utils.ModelUtils
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.model.VoidPredicate
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.model.perms.registry.TypePermissionsRegistry
import ru.citeck.ecos.webapp.lib.model.type.registry.EcosTypesRegistry
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.util.UUID

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EcosModelApp::class])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WikiPermissionsTest {

    companion object {
        private const val WIKI_SOURCE_ID = "${AppName.EMODEL}/wiki"
        private const val WIKI_ROOT_ATT = "wikiRoot"
        private const val ATT_CHILDREN = "children"
        private const val ATT_HAS_WRITE = "permissions._has.Write?bool!"
        private const val ATT_NOT_EXISTS = "${RecordConstants.ATT_NOT_EXISTS}?bool!"
        private const val MUTATION_FROM_PARENT_FLAG = "__mutationFromParent"
        private const val RELEASE_CHILD_FLAG = "__releaseChild"

        private const val MANAGER_USER = "wiki-perms-manager"
        private const val MEMBER_USER = "wiki-perms-member"
        private const val ADMIN_USER = "wiki-perms-admin"
        private const val OUTSIDER_USER = "wiki-perms-outsider"
    }

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var localAppService: LocalAppService

    @Autowired
    private lateinit var workspaceService: EmodelWorkspaceService

    @Autowired
    private lateinit var authoritiesHelper: AuthoritiesHelper

    @Autowired
    private lateinit var typesRegistry: EcosTypesRegistry

    @Autowired
    private lateinit var typePermissionsRegistry: TypePermissionsRegistry

    @BeforeAll
    fun setUp() {
        AuthContext.runAsSystem {
            localAppService.deployLocalArtifacts("model/permissions")
            authoritiesHelper.createPerson(MANAGER_USER)
            authoritiesHelper.createPerson(MEMBER_USER)
            authoritiesHelper.createPerson(ADMIN_USER)
            authoritiesHelper.createPerson(OUTSIDER_USER)
        }
    }

    private fun createPrivateWorkspace(
        idPrefix: String,
        adminRole: String = WorkspaceMemberRole.USER
    ): String {
        val wsId = "$idPrefix-${UUID.randomUUID().toString().take(8)}"
        return AuthContext.runAsSystem {
            workspaceService.deployWorkspace(
                Workspace.create()
                    .withId(wsId)
                    .withName(MLText(wsId))
                    .withVisibility(WorkspaceVisibility.PRIVATE)
                    .withWorkspaceMembers(
                        listOf(
                            WorkspaceMember.create()
                                .withMemberId("manager")
                                .withMemberRole(WorkspaceMemberRole.MANAGER)
                                .withAuthorities(listOf(AuthorityType.PERSON.getRef(MANAGER_USER)))
                                .build(),
                            WorkspaceMember.create()
                                .withMemberId("member")
                                .withMemberRole(WorkspaceMemberRole.USER)
                                .withAuthorities(listOf(AuthorityType.PERSON.getRef(MEMBER_USER)))
                                .build(),
                            WorkspaceMember.create()
                                .withMemberId("admin")
                                .withMemberRole(adminRole)
                                .withAuthorities(listOf(AuthorityType.PERSON.getRef(ADMIN_USER)))
                                .build()
                        )
                    )
                    .build()
            )
        }
    }

    private fun wikiRootRef(wsId: String): EntityRef {
        return EntityRef.create(AppName.EMODEL, "wiki", "$wsId\$ROOT")
    }

    private fun createArticle(wsId: String, parentRef: EntityRef, title: String, text: String = "Body"): EntityRef {
        return recordsService.create(
            WIKI_SOURCE_ID,
            mapOf(
                "title" to title,
                "text" to text,
                RecordConstants.ATT_PARENT to parentRef,
                RecordConstants.ATT_PARENT_ATT to ATT_CHILDREN,
                RecordConstants.ATT_WORKSPACE to wsId
            )
        )
    }

    @Test
    fun `wiki type and permissions matrix are auto-deployed without affecting publication`() {
        val wikiTypeRef = ModelUtils.getTypeRef("wiki")
        val wikiType = typesRegistry.getValue("wiki")
        assertThat(wikiType).isNotNull()
        assertThat(wikiType!!.parentRef).isEqualTo(ModelUtils.getTypeRef("publication"))
        assertThat(wikiType.model.statuses.map { it.id }).contains("EMPTY")
        assertThat(wikiType.model.roles.map { it.id }).contains("EVERYONE")

        val wikiPerms = typePermissionsRegistry.getPermissionsForType(wikiTypeRef)
        assertThat(wikiPerms).isNotNull()
        assertThat(wikiPerms!!.id).isEqualTo("wiki-permissions")
        assertThat(wikiPerms.typeRef).isEqualTo(wikiTypeRef)
        assertThat(wikiPerms.permissions.matrix["EVERYONE"]?.get("ANY")).isEqualTo(PermissionLevel.WRITE)

        val publicationPerms = typePermissionsRegistry.getPermissionsForType(ModelUtils.getTypeRef("publication"))
        assertThat(publicationPerms).isNull()

        val workspaceType = typesRegistry.getValue("workspace")
        assertThat(workspaceType).isNotNull()
        val wikiRootAtt = workspaceType!!.model.attributes.find { it.id == WIKI_ROOT_ATT }
        assertThat(wikiRootAtt).isNotNull()
        assertThat(wikiRootAtt!!.config.get("child", false)).isTrue()
        assertThat(wikiRootAtt.config.get("allowChildDetach", false)).isTrue()
    }

    @Test
    fun `member with USER role can manage articles but cannot write workspace or delete wiki root`() {
        val wsId = createPrivateWorkspace("wiki-user")
        val wsRef = WorkspaceDesc.getRef(wsId)
        val rootRef = wikiRootRef(wsId)

        try {
            AuthContext.runAs(MEMBER_USER, listOf(AuthRole.USER)) {
                assertThat(recordsService.getAtt(rootRef, ATT_HAS_WRITE).asBoolean()).isTrue()
                assertThat(recordsService.getAtt(wsRef, ATT_HAS_WRITE).asBoolean()).isFalse()

                val topArticle = createArticle(wsId, rootRef, "Top Article", "Initial text")
                val secondTopArticle = createArticle(wsId, rootRef, "Second Top Article", "Second text")
                val childArticle = createArticle(wsId, topArticle, "Child Article", "Child text")

                recordsService.mutate(
                    childArticle,
                    mapOf(
                        "title" to "Child Article Updated",
                        "text" to "Updated child body"
                    )
                )
                assertThat(recordsService.getAtt(childArticle, "title").asText()).isEqualTo("Child Article Updated")
                assertThat(recordsService.getAtt(childArticle, "text").asText()).isEqualTo("Updated child body")

                // Move child article to another parent article
                recordsService.mutate(
                    childArticle,
                    mapOf(
                        RecordConstants.ATT_PARENT to secondTopArticle,
                        RecordConstants.ATT_PARENT_ATT to ATT_CHILDREN
                    )
                )
                assertThat(
                    recordsService.getAtt(childArticle, "${RecordConstants.ATT_PARENT}?id").asText()
                ).isEqualTo(secondTopArticle.toString())

                // Delete regular article
                val removableArticle = createArticle(wsId, rootRef, "Removable Article")
                recordsService.delete(removableArticle)
                assertThat(recordsService.getAtt(removableArticle, ATT_NOT_EXISTS).asBoolean()).isTrue()

                // Direct delete of $ROOT must be denied
                assertWikiRootDeleteDenied {
                    recordsService.delete(rootRef)
                }

                assertRootAndArticlesIntact(wsRef, rootRef, listOf(topArticle, secondTopArticle, childArticle))

                // Bypass delete via __mutationFromParent=true & _parent=null must be denied and roll back cascade
                assertWikiRootDeleteDenied {
                    recordsService.mutate(
                        rootRef,
                        mapOf(
                            MUTATION_FROM_PARENT_FLAG to true,
                            RecordConstants.ATT_PARENT to null
                        )
                    )
                }

                assertRootAndArticlesIntact(wsRef, rootRef, listOf(topArticle, secondTopArticle, childArticle))

                // Bypass detach via __mutationFromParent=true & __releaseChild=true must be denied
                assertThatThrownBy {
                    recordsService.mutate(
                        rootRef,
                        mapOf(
                            MUTATION_FROM_PARENT_FLAG to true,
                            RELEASE_CHILD_FLAG to true,
                            RecordConstants.ATT_PARENT to null,
                            RecordConstants.ATT_PARENT_ATT to null
                        )
                    )
                }.isInstanceOf(Exception::class.java)

                assertRootAndArticlesIntact(wsRef, rootRef, listOf(topArticle, secondTopArticle, childArticle))
                AuthContext.runAsSystem {
                    assertThat(recordsService.getAtt(rootRef, "${RecordConstants.ATT_PARENT}?id").asText())
                        .isEqualTo(wsRef.toString())
                }
            }
        } finally {
            AuthContext.runAsSystem {
                workspaceService.deleteWorkspace(wsId)
            }
        }
    }

    @Test
    fun `manager has full wiki permissions, cannot delete wiki root, and deleting workspace preserves detached wiki tree`() {
        val wsId = createPrivateWorkspace("wiki-mgr")
        val wsRef = WorkspaceDesc.getRef(wsId)
        val rootRef = wikiRootRef(wsId)

        val article = AuthContext.runAs(MANAGER_USER, listOf(AuthRole.USER)) {
            assertThat(recordsService.getAtt(rootRef, ATT_HAS_WRITE).asBoolean()).isTrue()
            assertThat(recordsService.getAtt(wsRef, ATT_HAS_WRITE).asBoolean()).isTrue()

            val created = createArticle(wsId, rootRef, "Manager Article", "Manager text")
            recordsService.mutate(created, mapOf("title" to "Manager Article Edited"))
            assertThat(recordsService.getAtt(created, "title").asText()).isEqualTo("Manager Article Edited")

            val child = createArticle(wsId, created, "Manager Child")

            // Direct deletion of $ROOT is unconditionally denied even for workspace manager
            assertWikiRootListenerDenied {
                recordsService.delete(rootRef)
            }
            assertRootAndArticlesIntact(wsRef, rootRef, listOf(created, child))

            // Deleting workspace detaches $ROOT without deleting wiki root or articles
            recordsService.delete(wsRef)

            created to child
        }

        assertWorkspaceDeletedWithDetachedWikiTree(wsRef, rootRef, article.first, article.second)

        // Direct deletion of detached $ROOT remains denied for manager and SYSTEM
        AuthContext.runAs(MANAGER_USER, listOf(AuthRole.USER)) {
            assertWikiRootDeleteDenied {
                recordsService.delete(rootRef)
            }
        }
        AuthContext.runAsSystem {
            assertWikiRootListenerDenied {
                recordsService.delete(rootRef)
            }
        }
        assertDetachedWikiTreeIntact(rootRef, article.first, article.second)
    }

    @Test
    fun `admin and system cannot delete wiki root, and deleting workspace preserves detached wiki tree`() {
        val wsId = createPrivateWorkspace("wiki-adm", adminRole = WorkspaceMemberRole.MANAGER)
        val wsRef = WorkspaceDesc.getRef(wsId)
        val rootRef = wikiRootRef(wsId)

        val article = AuthContext.runAs(ADMIN_USER, listOf(AuthRole.ADMIN, AuthRole.USER)) {
            assertThat(recordsService.getAtt(rootRef, ATT_HAS_WRITE).asBoolean()).isTrue()
            assertThat(recordsService.getAtt(wsRef, ATT_HAS_WRITE).asBoolean()).isTrue()

            val created = createArticle(wsId, rootRef, "Admin Article", "Admin text")
            recordsService.mutate(created, mapOf("title" to "Admin Article Edited"))
            assertThat(recordsService.getAtt(created, "title").asText()).isEqualTo("Admin Article Edited")

            val child = createArticle(wsId, created, "Admin Child")

            // Direct deletion of $ROOT is unconditionally denied even for admin
            assertWikiRootListenerDenied {
                recordsService.delete(rootRef)
            }
            assertRootAndArticlesIntact(wsRef, rootRef, listOf(created, child))

            created to child
        }

        // Direct deletion of $ROOT is unconditionally denied even for SYSTEM
        AuthContext.runAsSystem {
            assertWikiRootListenerDenied {
                recordsService.delete(rootRef)
            }
        }
        assertRootAndArticlesIntact(wsRef, rootRef, listOf(article.first, article.second))

        // Admin deleting workspace succeeds and detaches $ROOT while keeping wiki tree intact
        AuthContext.runAs(ADMIN_USER, listOf(AuthRole.ADMIN, AuthRole.USER)) {
            recordsService.delete(wsRef)
        }

        assertWorkspaceDeletedWithDetachedWikiTree(wsRef, rootRef, article.first, article.second)

        // Direct deletion of detached $ROOT remains denied for admin and SYSTEM
        AuthContext.runAs(ADMIN_USER, listOf(AuthRole.ADMIN, AuthRole.USER)) {
            assertWikiRootDeleteDenied {
                recordsService.delete(rootRef)
            }
        }
        AuthContext.runAsSystem {
            assertWikiRootListenerDenied {
                recordsService.delete(rootRef)
            }
        }
        assertDetachedWikiTreeIntact(rootRef, article.first, article.second)
    }

    @Test
    fun `system workspace deletion succeeds and preserves detached wiki root and articles`() {
        val wsId = createPrivateWorkspace("wiki-sys")
        val wsRef = WorkspaceDesc.getRef(wsId)
        val rootRef = wikiRootRef(wsId)

        val article = AuthContext.runAs(MEMBER_USER, listOf(AuthRole.USER)) {
            val created = createArticle(wsId, rootRef, "System WS Article", "Body")
            val child = createArticle(wsId, created, "System WS Child", "Child body")
            created to child
        }

        AuthContext.runAsSystem {
            assertWikiRootListenerDenied {
                recordsService.delete(rootRef)
            }
            workspaceService.deleteWorkspace(wsId)
        }

        assertWorkspaceDeletedWithDetachedWikiTree(wsRef, rootRef, article.first, article.second)
    }

    @Test
    fun `recreating workspace with same id reattaches existing wiki root without overwriting its content`() {
        val wsId = createPrivateWorkspace("wiki-recreate")
        val wsRef = WorkspaceDesc.getRef(wsId)
        val rootRef = wikiRootRef(wsId)
        val customRootTitle = "Custom Preserved Root Title"
        val customRootText = "Custom Preserved Root Text"

        try {
            val article = AuthContext.runAs(MEMBER_USER, listOf(AuthRole.USER)) {
                recordsService.mutate(
                    rootRef,
                    mapOf(
                        "title" to customRootTitle,
                        "text" to customRootText
                    )
                )
                val created = createArticle(wsId, rootRef, "Preserved Article", "Preserved body")
                val child = createArticle(wsId, created, "Preserved Child", "Preserved child body")
                created to child
            }

            AuthContext.runAs(MANAGER_USER, listOf(AuthRole.USER)) {
                recordsService.delete(wsRef)
            }

            assertWorkspaceDeletedWithDetachedWikiTree(wsRef, rootRef, article.first, article.second)

            AuthContext.runAsSystem {
                workspaceService.deployWorkspace(
                    Workspace.create()
                        .withId(wsId)
                        .withName(MLText("$wsId-recreated"))
                        .withVisibility(WorkspaceVisibility.PRIVATE)
                        .withWorkspaceMembers(
                            listOf(
                                WorkspaceMember.create()
                                    .withMemberId("manager")
                                    .withMemberRole(WorkspaceMemberRole.MANAGER)
                                    .withAuthorities(listOf(AuthorityType.PERSON.getRef(MANAGER_USER)))
                                    .build()
                            )
                        )
                        .build()
                )
            }

            AuthContext.runAsSystem {
                assertThat(recordsService.getAtt(wsRef, ATT_NOT_EXISTS).asBoolean()).isFalse()
                assertThat(recordsService.getAtt(wsRef, "$WIKI_ROOT_ATT?id").asText())
                    .isEqualTo(rootRef.toString())
                assertThat(recordsService.getAtt(rootRef, "${RecordConstants.ATT_PARENT}?id").asText())
                    .isEqualTo(wsRef.toString())
                assertThat(recordsService.getAtt(rootRef, RecordConstants.ATT_PARENT_ATT).asText())
                    .isEqualTo(WIKI_ROOT_ATT)
                assertThat(recordsService.getAtt(rootRef, "title").asText()).isEqualTo(customRootTitle)
                assertThat(recordsService.getAtt(rootRef, "text").asText()).isEqualTo(customRootText)

                assertThat(recordsService.getAtt(article.first, ATT_NOT_EXISTS).asBoolean()).isFalse()
                assertThat(recordsService.getAtt(article.first, "title").asText()).isEqualTo("Preserved Article")
                assertThat(recordsService.getAtt(article.first, "${RecordConstants.ATT_PARENT}?id").asText())
                    .isEqualTo(rootRef.toString())
                assertThat(recordsService.getAtt(article.second, ATT_NOT_EXISTS).asBoolean()).isFalse()
                assertThat(recordsService.getAtt(article.second, "${RecordConstants.ATT_PARENT}?id").asText())
                    .isEqualTo(article.first.toString())
            }
        } finally {
            AuthContext.runAsSystem {
                workspaceService.deleteWorkspace(wsId)
            }
        }
    }

    @Test
    fun `outsider cannot see query create or edit wiki articles in private workspace`() {
        val wsId = createPrivateWorkspace("wiki-out")
        val rootRef = wikiRootRef(wsId)

        try {
            val article = AuthContext.runAs(MEMBER_USER, listOf(AuthRole.USER)) {
                createArticle(wsId, rootRef, "Private Article", "Secret text")
            }

            AuthContext.runAs(OUTSIDER_USER, listOf(AuthRole.USER)) {
                assertThat(recordsService.getAtt(rootRef, ATT_NOT_EXISTS).asBoolean()).isTrue()
                assertThat(recordsService.getAtt(article, ATT_NOT_EXISTS).asBoolean()).isTrue()

                val queryRes = recordsService.query(
                    RecordsQuery.create()
                        .withSourceId(WIKI_SOURCE_ID)
                        .withWorkspaces(listOf(wsId))
                        .withQuery(VoidPredicate.INSTANCE)
                        .build()
                )
                assertThat(queryRes.getRecords()).isEmpty()

                assertThatThrownBy {
                    createArticle(wsId, rootRef, "Unauthorized Article")
                }.isInstanceOf(Exception::class.java)

                assertThatThrownBy {
                    recordsService.mutate(article, mapOf("title" to "Hacked Title"))
                }.isInstanceOf(Exception::class.java)

                // Direct deletion of article and wiki root by non-member must be denied (COREDEV-786)
                assertThatThrownBy {
                    recordsService.delete(article)
                }.isInstanceOf(Exception::class.java)

                assertWikiRootDeleteDenied {
                    recordsService.delete(rootRef)
                }

                assertWikiRootDeleteDenied {
                    recordsService.mutate(
                        rootRef,
                        mapOf(
                            MUTATION_FROM_PARENT_FLAG to true,
                            RecordConstants.ATT_PARENT to null
                        )
                    )
                }
            }

            assertRootAndArticlesIntact(WorkspaceDesc.getRef(wsId), rootRef, listOf(article))
            AuthContext.runAsSystem {
                assertThat(recordsService.getAtt(article, "title").asText()).isEqualTo("Private Article")
            }
        } finally {
            AuthContext.runAsSystem {
                workspaceService.deleteWorkspace(wsId)
            }
        }
    }

    private fun assertWikiRootListenerDenied(action: () -> Unit) {
        val thrown = catchThrowable { action() }
        assertThat(thrown)
            .describedAs("Expected WikiRootProtectionListener to deny wiki root deletion")
            .isInstanceOf(Exception::class.java)

        val chain = generateSequence(thrown) { it.cause }.toList()
        val isRootProtectionDenial = chain.any {
            it is IllegalStateException &&
                it.message?.contains("Permission denied to delete wiki root") == true
        }
        assertThat(isRootProtectionDenial)
            .withFailMessage(
                "Expected IllegalStateException from WikiRootProtectionListener, but got: %s",
                thrown
            )
            .isTrue()
    }

    private fun assertWikiRootDeleteDenied(action: () -> Unit) {
        val thrown = catchThrowable { action() }
        assertThat(thrown)
            .describedAs("Expected exception denying wiki root deletion")
            .isInstanceOf(Exception::class.java)

        val chain = generateSequence(thrown) { it.cause }.toList()
        val isRootProtectionDenial = chain.any {
            it is IllegalStateException &&
                it.message?.contains("Permission denied to delete wiki root") == true
        }
        val isDataDeleteDenial = chain.any {
            (it is I18nRuntimeException && it.messageKey == "ecos-data.permission-denied.delete") ||
                it.message?.let { msg ->
                    msg.contains("ecos-data.permission-denied.delete") ||
                        msg.contains("Permissions Denied") ||
                        msg.contains("You can't delete record")
                } == true
        }

        assertThat(isRootProtectionDenial || isDataDeleteDenial)
            .withFailMessage(
                "Expected wiki root deletion denial from WikiRootProtectionListener or ecos-data, but got: %s",
                thrown
            )
            .isTrue()
    }

    private fun assertWorkspaceDeletedWithDetachedWikiTree(
        wsRef: EntityRef,
        rootRef: EntityRef,
        topArticle: EntityRef,
        childArticle: EntityRef
    ) {
        AuthContext.runAsSystem {
            assertThat(recordsService.getAtt(wsRef, ATT_NOT_EXISTS).asBoolean()).isTrue()
        }
        assertDetachedWikiTreeIntact(rootRef, topArticle, childArticle)
    }

    private fun assertDetachedWikiTreeIntact(
        rootRef: EntityRef,
        topArticle: EntityRef,
        childArticle: EntityRef
    ) {
        AuthContext.runAsSystem {
            assertThat(recordsService.getAtt(rootRef, ATT_NOT_EXISTS).asBoolean()).isFalse()
            assertThat(recordsService.getAtt(rootRef, "${RecordConstants.ATT_PARENT}?id").asText()).isEmpty()
            assertThat(recordsService.getAtt(rootRef, RecordConstants.ATT_PARENT_ATT).asText()).isEmpty()

            assertThat(recordsService.getAtt(topArticle, ATT_NOT_EXISTS).asBoolean()).isFalse()
            assertThat(recordsService.getAtt(topArticle, "${RecordConstants.ATT_PARENT}?id").asText())
                .isEqualTo(rootRef.toString())
            assertThat(recordsService.getAtt(topArticle, RecordConstants.ATT_PARENT_ATT).asText())
                .isEqualTo(ATT_CHILDREN)

            assertThat(recordsService.getAtt(childArticle, ATT_NOT_EXISTS).asBoolean()).isFalse()
            assertThat(recordsService.getAtt(childArticle, "${RecordConstants.ATT_PARENT}?id").asText())
                .isEqualTo(topArticle.toString())
            assertThat(recordsService.getAtt(childArticle, RecordConstants.ATT_PARENT_ATT).asText())
                .isEqualTo(ATT_CHILDREN)
        }
    }

    private fun assertRootAndArticlesIntact(wsRef: EntityRef, rootRef: EntityRef, articles: List<EntityRef>) {
        AuthContext.runAsSystem {
            assertThat(recordsService.getAtt(rootRef, ATT_NOT_EXISTS).asBoolean()).isFalse()
            assertThat(recordsService.getAtt(wsRef, "$WIKI_ROOT_ATT?id").asText()).isEqualTo(rootRef.toString())
            articles.forEach { articleRef ->
                assertThat(recordsService.getAtt(articleRef, ATT_NOT_EXISTS).asBoolean()).isFalse()
            }
        }
    }
}
