package ru.citeck.ecos.model.app.api.rest

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import org.springframework.web.server.ResponseStatusException
import ru.citeck.ecos.apps.app.service.LocalAppService
import ru.citeck.ecos.commons.json.Json
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.data.sql.domain.DbDomainConfig
import ru.citeck.ecos.data.sql.domain.DbDomainFactory
import ru.citeck.ecos.data.sql.records.DbRecordsDaoConfig
import ru.citeck.ecos.data.sql.records.perms.DbPermsComponent
import ru.citeck.ecos.data.sql.records.perms.DbRecordPerms
import ru.citeck.ecos.data.sql.service.DbDataServiceConfig
import ru.citeck.ecos.model.EcosModelApp
import ru.citeck.ecos.model.domain.contentcheckout.service.ContentCheckoutService
import ru.citeck.ecos.model.lib.utils.ModelUtils
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.request.RequestContext
import ru.citeck.ecos.webapp.api.content.EcosContentApi
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EcosModelApp::class])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ContentVersionControllerTest {

    companion object {
        private const val SOURCE_ID = "content-version-ctrl-test"
        private const val TYPE_ID = "content-checkout-test"

        private const val USER_WRITER = "cvWriter"
        private const val USER_WRITER_2 = "cvWriter2"
        private const val USER_NO_ACCESS = "cvNoAccess"
        private const val USER_READ_ONLY = "cvReadOnly"
        private const val USER_PROTECTED = "cvProtected"
    }

    @Autowired
    private lateinit var controller: ContentVersionController

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var localAppService: LocalAppService

    @Autowired
    private lateinit var dbDomainFactory: DbDomainFactory

    @Autowired
    private lateinit var ecosContentApi: EcosContentApi

    @Autowired
    private lateinit var checkoutService: ContentCheckoutService

    private val refsToDelete = mutableListOf<EntityRef>()

    @BeforeAll
    fun setUp() {
        AuthContext.runAsSystem {
            localAppService.deployLocalArtifacts("model/type")
        }

        val dao = dbDomainFactory.create(
            DbDomainConfig.create()
                .withRecordsDao(
                    DbRecordsDaoConfig.create {
                        withId(SOURCE_ID)
                        withTypeRef(ModelUtils.getTypeRef(TYPE_ID))
                    }
                )
                .withDataService(
                    DbDataServiceConfig.create {
                        withTable("test_content_version_ctrl")
                        withStoreTableMeta(true)
                    }
                ).build()
        ).withSchema("ecos_data")
            .withPermsComponent(TestPermsComponent())
            .build()

        recordsService.register(dao)
    }

    @AfterAll
    fun tearDown() {
        AuthContext.runAsSystem {
            for (ref in refsToDelete.reversed()) {
                try {
                    recordsService.delete(ref)
                } catch (_: Exception) {
                }
            }
        }
        recordsService.unregister(SOURCE_ID)
    }

    @Test
    fun emptyAndMissingRefsReturn403Forbidden() {
        val file = mockFile("blocked-upload")
        val missingRef = EntityRef.create(SOURCE_ID, "missing-${System.nanoTime()}").toString()

        for (targetRef in listOf("", "@", missingRef)) {
            val ex = assertThrows<ResponseStatusException> {
                runAsUser(USER_WRITER) {
                    controller.handleFileUpload(file, targetRef, "desc", false)
                }
            }
            assertThat(ex.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
            assertThat(ex.reason).isEqualTo("Permission Denied")
        }
    }

    @Test
    fun noAccessReadOnlyAndProtectedContentReturn403WithoutLeakingCheckoutState() {
        val recordRef = createRecord("initial-version")
        val uploadFile = mockFile("unauthorized-version")

        // Lock the record as USER_WRITER (MANUAL) to ensure denied users never learn checkout state
        runAsUser(USER_WRITER) {
            checkoutService.checkout(recordRef, ContentCheckoutService.Mode.MANUAL)
        }

        for (deniedUser in listOf(USER_NO_ACCESS, USER_READ_ONLY, USER_PROTECTED)) {
            val ex = assertThrows<ResponseStatusException> {
                runAsUser(deniedUser) {
                    controller.handleFileUpload(uploadFile, recordRef.toString(), "attempt", false)
                }
            }
            assertThat(ex.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
            assertThat(ex.reason).isEqualTo("Permission Denied")
        }

        assertThat(readContentText(recordRef)).isEqualTo("initial-version")
    }

    @Test
    fun authorizedUserBlockedWhenCheckedOutByAnotherUserOrEditor() {
        val recordRef = createRecord("locked-version")
        val uploadFile = mockFile("other-user-version")

        runAsUser(USER_WRITER) {
            checkoutService.checkout(recordRef, ContentCheckoutService.Mode.MANUAL)
        }
        val manualEx = assertThrows<ResponseStatusException> {
            runAsUser(USER_WRITER_2) {
                controller.handleFileUpload(uploadFile, recordRef.toString(), "attempt", false)
            }
        }
        assertThat(manualEx.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(manualEx.reason).contains("checked out by another user")

        runAsUser(USER_WRITER) {
            checkoutService.cancelCheckout(recordRef)
            checkoutService.checkout(recordRef, ContentCheckoutService.Mode.EDITOR)
        }
        val editorEx = assertThrows<ResponseStatusException> {
            runAsUser(USER_WRITER) {
                controller.handleFileUpload(uploadFile, recordRef.toString(), "attempt", false)
            }
        }
        assertThat(editorEx.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(editorEx.reason).contains("document editor")
        assertThat(readContentText(recordRef)).isEqualTo("locked-version")
    }

    @Test
    fun authorizedUploadSucceedsAndReplacesContent() {
        val recordRef = createRecord("v1-content")
        val uploadFile = mockFile("v2-content")

        val response = runAsUser(USER_WRITER) {
            controller.handleFileUpload(uploadFile, recordRef.toString(), "new version", false)
        }

        val json = Json.mapper.readData(response)
        assertThat(json["nodeRef"].asText()).isEqualTo(recordRef.toString())
        assertThat(json["status"]["code"].asInt()).isEqualTo(200)
        assertThat(readContentText(recordRef)).isEqualTo("v2-content")
    }

    private fun createRecord(initialText: String): EntityRef {
        val tempRef = RequestContext.doWithCtx {
            ecosContentApi.uploadTempFile()
                .withName("init-${System.nanoTime()}.txt")
                .withMimeType("text/plain")
                .writeContent { writer ->
                    writer.writeStream(ByteArrayInputStream(initialText.toByteArray(StandardCharsets.UTF_8)))
                }
        }
        val ref = AuthContext.runAsSystem {
            recordsService.create(
                SOURCE_ID,
                mapOf(
                    RecordConstants.ATT_TYPE to "emodel/type@$TYPE_ID",
                    "name" to "cv-record-${System.nanoTime()}",
                    RecordConstants.ATT_CONTENT to tempRef
                )
            )
        }
        refsToDelete.add(ref)
        return ref
    }

    private fun readContentText(ref: EntityRef): String? {
        return AuthContext.runAsSystem {
            val contentData = ecosContentApi.getContent(ref) ?: return@runAsSystem null
            contentData.readContent { it.readAllBytes().toString(StandardCharsets.UTF_8) }
        }
    }

    private fun mockFile(content: String): MockMultipartFile {
        return MockMultipartFile(
            "filedata",
            "upload.txt",
            "text/plain",
            content.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private inline fun <T> runAsUser(user: String, crossinline action: () -> T): T {
        return AuthContext.runAsFull(user, listOf(AuthRole.USER)) {
            action.invoke()
        }
    }

    private class TestPermsComponent : DbPermsComponent {
        override fun getRecordPerms(user: String, authorities: Set<String>, record: Any): DbRecordPerms {
            val canRead = user != USER_NO_ACCESS
            val canWrite = user == USER_WRITER || user == USER_WRITER_2 || user == USER_PROTECTED
            val canWriteContent = user == USER_WRITER || user == USER_WRITER_2
            return object : DbRecordPerms {
                override fun getAdditionalPerms(): Set<String> = emptySet()
                override fun getAuthoritiesWithReadPermission(): Set<String> = setOf(AuthRole.ADMIN, AuthRole.SYSTEM)
                override fun hasReadPerms(): Boolean = canRead
                override fun hasWritePerms(): Boolean = canWrite
                override fun hasAttWritePerms(name: String): Boolean = if (name == "content") canWriteContent else canWrite
                override fun hasAttReadPerms(name: String): Boolean = canRead
            }
        }
    }
}
