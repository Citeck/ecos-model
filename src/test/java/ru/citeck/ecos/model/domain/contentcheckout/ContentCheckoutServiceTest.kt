package ru.citeck.ecos.model.domain.contentcheckout

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.apps.app.service.LocalAppService
import ru.citeck.ecos.commons.data.DataValue
import ru.citeck.ecos.commons.data.ObjectData
import ru.citeck.ecos.commons.json.Json
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.data.sql.domain.DbDomainConfig
import ru.citeck.ecos.data.sql.domain.DbDomainFactory
import ru.citeck.ecos.data.sql.records.DbRecordsDaoConfig
import ru.citeck.ecos.data.sql.records.listener.DbRecordChangedEvent
import ru.citeck.ecos.data.sql.records.listener.DbRecordsListenerAdapter
import ru.citeck.ecos.data.sql.records.perms.DbPermsComponent
import ru.citeck.ecos.data.sql.records.perms.DbRecordPerms
import ru.citeck.ecos.data.sql.service.DbDataServiceConfig
import ru.citeck.ecos.model.EcosModelApp
import ru.citeck.ecos.model.domain.contentcheckout.service.ContentCheckoutService
import ru.citeck.ecos.model.domain.doceditor.onlyoffice.OnlyOfficeAppProps
import ru.citeck.ecos.model.domain.doceditor.onlyoffice.api.OnlyOfficeDocEditorCallbackController
import ru.citeck.ecos.model.domain.doceditor.onlyoffice.api.OnlyOfficeDocEditorCallbackJwt
import ru.citeck.ecos.model.domain.doceditor.onlyoffice.api.OnlyOfficeDocEditorConfigController
import ru.citeck.ecos.model.lib.utils.ModelUtils
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.schema.ScalarType
import ru.citeck.ecos.records3.record.dao.impl.mem.InMemDataRecordsDao
import ru.citeck.ecos.records3.record.request.RequestContext
import ru.citeck.ecos.webapp.api.content.EcosContentApi
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.remote.callback.RemoteCallbackService
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EcosModelApp::class])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ContentCheckoutServiceTest {

    companion object {
        private const val USER_A = "userA"
        private const val USER_B = "userB"
        private const val USER_NO_ACCESS = "checkoutNoAccess"
        private const val USER_READ_ONLY = "checkoutReadOnly"
        private const val USER_PROTECTED_CONTENT = "checkoutProtectedContent"
        private const val USER_UNREADABLE_CONTENT = "checkoutUnreadableContent"

        private const val TEST_SOURCE_ID = "content-checkout-test"
        private const val TEST_RESTRICTED_SOURCE_ID = "content-checkout-restricted-test"
        private const val TEST_NO_PERMS_SOURCE_ID = "content-checkout-no-perms-test"
        private const val TEST_TYPE_ID = "content-checkout-test"
    }

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var localAppService: LocalAppService

    @Autowired
    private lateinit var contentCheckoutService: ContentCheckoutService

    @Autowired
    private lateinit var dbDomainFactory: DbDomainFactory

    @Autowired
    private lateinit var ecosContentApi: EcosContentApi

    @Autowired
    private lateinit var onlyOfficeConfigController: OnlyOfficeDocEditorConfigController

    @Autowired
    private lateinit var onlyOfficeCallbackController: OnlyOfficeDocEditorCallbackController

    @Autowired
    private lateinit var remoteCallbackService: RemoteCallbackService

    private val refsToDelete = mutableListOf<EntityRef>()
    private lateinit var permsComponent: MutableTestPermsComponent
    private val noPermsDao = InMemDataRecordsDao(TEST_NO_PERMS_SOURCE_ID)
    private val testDaoMutationCount = AtomicInteger(0)

    @BeforeAll
    fun setUp() {
        AuthContext.runAsSystem {
            localAppService.deployLocalArtifacts("model/type")
        }
        permsComponent = MutableTestPermsComponent(recordsService)

        val dao = dbDomainFactory.create(
            DbDomainConfig.create()
                .withRecordsDao(
                    DbRecordsDaoConfig.create {
                        withId(TEST_SOURCE_ID)
                        withTypeRef(ModelUtils.getTypeRef(TEST_TYPE_ID))
                    }
                )
                .withDataService(
                    DbDataServiceConfig.create {
                        withTable("test_content_checkout")
                        withStoreTableMeta(true)
                    }
                ).build()
        ).withSchema("ecos_data").build()
        dao.addListener(object : DbRecordsListenerAdapter() {
            override fun onChanged(event: DbRecordChangedEvent) {
                testDaoMutationCount.incrementAndGet()
            }
        })

        val restrictedDao = dbDomainFactory.create(
            DbDomainConfig.create()
                .withRecordsDao(
                    DbRecordsDaoConfig.create {
                        withId(TEST_RESTRICTED_SOURCE_ID)
                        withTypeRef(ModelUtils.getTypeRef(TEST_TYPE_ID))
                    }
                )
                .withDataService(
                    DbDataServiceConfig.create {
                        withTable("test_content_checkout_restricted")
                        withStoreTableMeta(true)
                    }
                ).build()
        ).withSchema("ecos_data")
            .withPermsComponent(permsComponent)
            .build()

        recordsService.register(dao)
        recordsService.register(restrictedDao)
        recordsService.register(noPermsDao)
    }

    @AfterEach
    fun resetPermsOverrides() {
        permsComponent.clearOverrides()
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
        recordsService.unregister(TEST_SOURCE_ID)
        recordsService.unregister(TEST_RESTRICTED_SOURCE_ID)
        recordsService.unregister(TEST_NO_PERMS_SOURCE_ID)
    }

    private fun createFileRecord(
        sourceId: String = TEST_SOURCE_ID,
        initialContent: String? = null,
        secondaryContent: String? = null
    ): EntityRef {
        val tempRef = initialContent?.let { uploadTempFile(it) }
        val secondaryTempRef = secondaryContent?.let { uploadTempFile(it) }
        val ref = AuthContext.runAsSystem {
            val atts = mutableMapOf<String, Any>(
                RecordConstants.ATT_TYPE to "emodel/type@$TEST_TYPE_ID",
                "name" to "test-file-${System.nanoTime()}"
            )
            if (tempRef != null) {
                atts[RecordConstants.ATT_CONTENT] = tempRef
            }
            if (secondaryTempRef != null) {
                atts["secondaryContent"] = secondaryTempRef
            }
            recordsService.create(sourceId, atts)
        }
        refsToDelete.add(ref)
        return ref
    }

    private fun uploadTempFile(
        text: String,
        name: String = "temp-${System.nanoTime()}.txt",
        mimeType: String = "text/plain"
    ): EntityRef {
        return RequestContext.doWithCtx {
            ecosContentApi.uploadTempFile()
                .withName(name)
                .withMimeType(mimeType)
                .writeContent { writer ->
                    writer.writeStream(ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)))
                }
        }
    }

    private fun readContentText(ref: EntityRef, att: String = ""): String? {
        return AuthContext.runAsSystem {
            val contentData = ecosContentApi.getContent(ref, att) ?: return@runAsSystem null
            contentData.readContent { stream ->
                stream.readAllBytes().toString(StandardCharsets.UTF_8)
            }
        }
    }

    private fun stateAsSystem(ref: EntityRef): ContentCheckoutService.CheckoutState {
        return AuthContext.runAsSystem {
            contentCheckoutService.getCheckoutState(ref)
        }
    }

    // --- MANUAL mode: checkout ---

    @Test
    fun manualCheckoutSetsAttributesAndAspect() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
            assertThat(contentCheckoutService.isCheckedOut(fileRef)).isTrue()
            assertThat(contentCheckoutService.getCheckedOutBy(fileRef)).isEqualTo(USER_A)
            assertThat(contentCheckoutService.getCheckedOutMode(fileRef)).isEqualTo(ContentCheckoutService.Mode.MANUAL)
        }

        val hasAspect = AuthContext.runAsSystem {
            recordsService.getAtt(fileRef, "_aspects._has.content-checkout?bool").asBoolean()
        }
        assertThat(hasAspect).isTrue()
    }

    @Test
    fun manualCheckoutIsIdempotentForSameUser() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
            contentCheckoutService.checkout(fileRef)
            assertThat(contentCheckoutService.isCheckedOut(fileRef)).isTrue()
            assertThat(contentCheckoutService.getCheckedOutBy(fileRef)).isEqualTo(USER_A)
        }
    }

    @Test
    fun manualCheckoutFailsIfLockedByAnotherUser() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }

        val exception = assertThrows<RuntimeException> {
            runAsUser(USER_B) {
                contentCheckoutService.checkout(fileRef)
            }
        }
        assertThat(exception.message).contains("already checked out")
    }

    // --- MANUAL mode: cancelCheckout ---

    @Test
    fun manualCancelCheckoutByAuthorClearsLock() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
            contentCheckoutService.cancelCheckout(fileRef)
            assertThat(contentCheckoutService.isCheckedOut(fileRef)).isFalse()
            assertThat(contentCheckoutService.getCheckedOutBy(fileRef)).isEmpty()
            assertThat(contentCheckoutService.getCheckedOutMode(fileRef)).isNull()
        }
    }

    @Test
    fun manualCancelCheckoutByAdminSucceeds() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }

        AuthContext.runAs(USER_B, listOf(AuthRole.ADMIN)) {
            contentCheckoutService.cancelCheckout(fileRef)
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
    }

    @Test
    fun manualCancelCheckoutByOtherUserFails() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }

        val exception = assertThrows<RuntimeException> {
            runAsUser(USER_B) {
                contentCheckoutService.cancelCheckout(fileRef)
            }
        }
        assertThat(exception.message).contains("Only the user who checked out")
    }

    @Test
    fun cancelCheckoutOnNonLockedDocumentIsNoOp() {
        val fileRef = createFileRecord()
        testDaoMutationCount.set(0)

        runAsUser(USER_A) {
            contentCheckoutService.cancelCheckout(fileRef)
        }
        AuthContext.runAs(USER_B, listOf(AuthRole.ADMIN)) {
            contentCheckoutService.cancelCheckout(fileRef)
        }
        AuthContext.runAsSystem {
            contentCheckoutService.cancelCheckout(fileRef)
        }

        assertThat(testDaoMutationCount.get()).isZero()
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        // Positive control: cancelCheckout on a locked document mutates the record and clears the lock
        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }
        testDaoMutationCount.set(0)
        runAsUser(USER_A) {
            contentCheckoutService.cancelCheckout(fileRef)
        }
        assertThat(testDaoMutationCount.get()).isGreaterThan(0)
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
    }

    // --- MANUAL mode: checkin ---

    @Test
    fun manualCheckinByAuthorReplacesContentAndClearsLock() {
        val fileRef = createFileRecord(initialContent = "manual-v1")

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
            val newContent = uploadTempFile("manual-v2")
            contentCheckoutService.checkin(fileRef, newContent, "updated by userA", false)
        }

        val state = stateAsSystem(fileRef)
        assertThat(state.isCheckedOut).isFalse()
        assertThat(state.checkedOutBy).isEmpty()
        assertThat(readContentText(fileRef)).isEqualTo("manual-v2")
    }

    @Test
    fun manualCheckinByOtherUserFails() {
        val fileRef = createFileRecord(initialContent = "original-content")

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }

        val newContent = runAsUser(USER_B) { uploadTempFile("userB-attempt") }
        val exception = assertThrows<RuntimeException> {
            runAsUser(USER_B) {
                contentCheckoutService.checkin(fileRef, newContent)
            }
        }
        assertThat(exception.message).contains("Only the user who checked out")
        assertThat(readContentText(fileRef)).isEqualTo("original-content")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
    }

    @Test
    fun manualCheckinByAdminFails() {
        val fileRef = createFileRecord(initialContent = "original-content")

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }

        val newContent = AuthContext.runAs(USER_B, listOf(AuthRole.ADMIN)) { uploadTempFile("admin-attempt") }
        val exception = assertThrows<RuntimeException> {
            AuthContext.runAs(USER_B, listOf(AuthRole.ADMIN)) {
                contentCheckoutService.checkin(fileRef, newContent, "admin checkin", true)
            }
        }
        assertThat(exception.message).contains("Only the user who checked out")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
        assertThat(readContentText(fileRef)).isEqualTo("original-content")
    }

    @Test
    fun checkinOnNonCheckedOutDocumentFails() {
        val fileRef = createFileRecord(initialContent = "original-content")

        val newContent = runAsUser(USER_A) { uploadTempFile("unlocked-attempt") }
        val exception = assertThrows<RuntimeException> {
            runAsUser(USER_A) {
                contentCheckoutService.checkin(fileRef, newContent)
            }
        }
        assertThat(exception.message).contains("not checked out")
        assertThat(readContentText(fileRef)).isEqualTo("original-content")
    }

    // --- EDITOR mode ---

    @Test
    fun editorCheckoutSetsEditorMode() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        val state = stateAsSystem(fileRef)
        assertThat(state.isCheckedOut).isTrue()
        assertThat(state.checkedOutMode).isEqualTo(ContentCheckoutService.Mode.EDITOR)
    }

    @Test
    fun editorCheckoutAllowsMultipleUsers() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        runAsUser(USER_B) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
    }

    @Test
    fun editorCheckoutBlocksManualCheckout() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        val exception = assertThrows<RuntimeException> {
            runAsUser(USER_B) {
                contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.MANUAL)
            }
        }
        assertThat(exception.message).contains("already checked out")
        assertThat(exception.message).contains("document editor")
    }

    @Test
    fun manualCheckoutBlocksEditorCheckout() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.MANUAL)
        }

        val exception = assertThrows<RuntimeException> {
            runAsUser(USER_B) {
                contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
            }
        }
        assertThat(exception.message).contains("already checked out")
    }

    @Test
    fun editorCancelCheckoutByAnotherUserSucceeds() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        runAsUser(USER_B) {
            contentCheckoutService.cancelCheckout(fileRef)
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
    }

    @Test
    fun editorCheckinByAnotherUserReplacesContentAndSucceeds() {
        val fileRef = createFileRecord(initialContent = "editor-v1")

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR, "content")
        }

        runAsUser(USER_B) {
            val newContent = uploadTempFile("editor-v2")
            contentCheckoutService.checkin(fileRef, newContent, contentAtt = "content")
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
        assertThat(readContentText(fileRef)).isEqualTo("editor-v2")
    }

    @Test
    fun editorCancelCheckoutBySystemSucceeds() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        AuthContext.runAsSystem {
            contentCheckoutService.cancelCheckout(fileRef)
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
    }

    @Test
    fun systemCheckoutAndCheckinSucceedOnRestrictedRecord() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "sys-v1")
        val newContent = AuthContext.runAsSystem { uploadTempFile("sys-v2") }

        AuthContext.runAsSystem {
            contentCheckoutService.checkout(fileRef)
            contentCheckoutService.checkin(fileRef, newContent)
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
        assertThat(readContentText(fileRef)).isEqualTo("sys-v2")
    }

    // --- full cycle ---

    @Test
    fun fullManualCycleAllowsRelock() {
        val fileRef = createFileRecord()

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()

        runAsUser(USER_A) {
            contentCheckoutService.cancelCheckout(fileRef)
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        runAsUser(USER_B) {
            contentCheckoutService.checkout(fileRef)
        }
        val state = stateAsSystem(fileRef)
        assertThat(state.isCheckedOut).isTrue()
        assertThat(state.checkedOutBy).isEqualTo(USER_B)
    }

    // --- Fail-closed security tests: no-access user ---

    @Test
    fun noAccessUserDeniedOnCheckoutCheckinCancelAndCannotReadCheckoutState() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "secret-v1")
        val attackerTempFile = runAsUser(USER_NO_ACCESS) { uploadTempFile("attacker-payload") }

        // Unlocked record: checkout, checkin, cancelCheckout all fail with Permission denied (no state leak)
        val checkoutEx = assertThrows<RuntimeException> {
            runAsUser(USER_NO_ACCESS) {
                contentCheckoutService.checkout(fileRef)
            }
        }
        assertThat(checkoutEx.message).contains("Permission denied")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        val unlockedCheckinEx = assertThrows<RuntimeException> {
            runAsUser(USER_NO_ACCESS) {
                contentCheckoutService.checkin(fileRef, attackerTempFile)
            }
        }
        assertThat(unlockedCheckinEx.message)
            .contains("Permission denied")
            .doesNotContain("not checked out")

        val unlockedCancelEx = assertThrows<RuntimeException> {
            runAsUser(USER_NO_ACCESS) {
                contentCheckoutService.cancelCheckout(fileRef)
            }
        }
        assertThat(unlockedCancelEx.message).contains("Permission denied")

        // Now lock record as authorized USER_A
        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef)
        }

        // No-access user must NOT see checkout state via public getters
        runAsUser(USER_NO_ACCESS) {
            val state = contentCheckoutService.getCheckoutState(fileRef)
            assertThat(state.isCheckedOut).isFalse()
            assertThat(state.checkedOutBy).isEmpty()
            assertThat(state.checkedOutMode).isNull()
            assertThat(contentCheckoutService.isCheckedOut(fileRef)).isFalse()
            assertThat(contentCheckoutService.getCheckedOutBy(fileRef)).isEmpty()
            assertThat(contentCheckoutService.getCheckedOutMode(fileRef)).isNull()
        }

        // No-access user on locked record: checkin & cancelCheckout must fail with Permission denied (no author leak)
        val lockedCheckinEx = assertThrows<RuntimeException> {
            runAsUser(USER_NO_ACCESS) {
                contentCheckoutService.checkin(fileRef, attackerTempFile)
            }
        }
        assertThat(lockedCheckinEx.message)
            .contains("Permission denied")
            .doesNotContain(USER_A)

        val lockedCancelEx = assertThrows<RuntimeException> {
            runAsUser(USER_NO_ACCESS) {
                contentCheckoutService.cancelCheckout(fileRef)
            }
        }
        assertThat(lockedCancelEx.message)
            .contains("Permission denied")
            .doesNotContain(USER_A)

        // Lock and content remain untouched
        val actualState = stateAsSystem(fileRef)
        assertThat(actualState.isCheckedOut).isTrue()
        assertThat(actualState.checkedOutBy).isEqualTo(USER_A)
        assertThat(readContentText(fileRef)).isEqualTo("secret-v1")
    }

    // --- Fail-closed security tests: missing record, empty ref, custom DAO with null perms ---

    @Test
    fun missingRecordEmptyRefAndCustomDaoWithoutPermsFailClosed() {
        val tempFile = runAsUser(USER_A) { uploadTempFile("payload") }
        val missingRef = EntityRef.create(TEST_RESTRICTED_SOURCE_ID, "non-existent-${System.nanoTime()}")
        val noPermsRef = AuthContext.runAsSystem {
            recordsService.create(TEST_NO_PERMS_SOURCE_ID, mapOf("name" to "custom-no-perms"))
        }

        for (targetRef in listOf(missingRef, EntityRef.EMPTY, noPermsRef)) {
            runAsUser(USER_A) {
                assertPermissionDenied { contentCheckoutService.checkout(targetRef) }
                assertPermissionDenied { contentCheckoutService.checkin(targetRef, tempFile) }
                assertPermissionDenied { contentCheckoutService.cancelCheckout(targetRef) }
            }
        }

        // Empty ref rejected even for SYSTEM
        AuthContext.runAsSystem {
            assertPermissionDenied { contentCheckoutService.checkout(EntityRef.EMPTY) }
            assertPermissionDenied { contentCheckoutService.checkin(EntityRef.EMPTY, tempFile) }
            assertPermissionDenied { contentCheckoutService.cancelCheckout(EntityRef.EMPTY) }

            assertThat(contentCheckoutService.getCheckoutState(EntityRef.EMPTY))
                .isEqualTo(ContentCheckoutService.CheckoutState(false, "", null))
        }
    }

    // --- Fail-closed security tests: read-only & protected content ---

    @Test
    fun readOnlyUserDeniedOnCheckoutCheckinAndCancelCheckout() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "readonly-v1")
        val tempFile = runAsUser(USER_READ_ONLY) { uploadTempFile("readonly-attempt") }

        runAsUser(USER_READ_ONLY) {
            assertPermissionDenied { contentCheckoutService.checkout(fileRef) }
            assertPermissionDenied { contentCheckoutService.checkin(fileRef, tempFile) }
            assertPermissionDenied { contentCheckoutService.cancelCheckout(fileRef) }
        }

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        runAsUser(USER_READ_ONLY) {
            assertThat(contentCheckoutService.isCheckedOut(fileRef)).isTrue()

            assertPermissionDenied { contentCheckoutService.checkin(fileRef, tempFile) }
            assertPermissionDenied { contentCheckoutService.cancelCheckout(fileRef) }
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
        assertThat(readContentText(fileRef)).isEqualTo("readonly-v1")
    }

    @Test
    fun protectedContentUserDeniedOnCheckoutCheckinAndCancelCheckout() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "protected-v1")
        val tempFile = runAsUser(USER_PROTECTED_CONTENT) { uploadTempFile("protected-attempt") }

        runAsUser(USER_PROTECTED_CONTENT) {
            assertPermissionDenied { contentCheckoutService.checkout(fileRef) }
            assertPermissionDenied {
                contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR, "content")
            }
            assertPermissionDenied { contentCheckoutService.checkin(fileRef, tempFile) }
            assertPermissionDenied { contentCheckoutService.cancelCheckout(fileRef) }
        }

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR)
        }

        runAsUser(USER_PROTECTED_CONTENT) {
            assertPermissionDenied {
                contentCheckoutService.checkin(fileRef, tempFile, contentAtt = "content")
            }
            assertPermissionDenied { contentCheckoutService.cancelCheckout(fileRef) }
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
        assertThat(readContentText(fileRef)).isEqualTo("protected-v1")
    }

    // --- Revoked write permission mid-flow (MANUAL & EDITOR) ---

    @Test
    fun revokedWritePermissionBetweenCheckoutAndCheckinFailsInManualMode() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "manual-before-revoke")
        val newContent = runAsUser(USER_A) { uploadTempFile("manual-after-revoke") }

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.MANUAL)
        }

        permsComponent.setPolicy(USER_A, fileRef.getLocalId(), PermPolicy.READ_ONLY)

        val ex = assertThrows<RuntimeException> {
            runAsUser(USER_A) {
                contentCheckoutService.checkin(fileRef, newContent)
            }
        }
        assertThat(ex.message).contains("Permission denied")
        assertThat(readContentText(fileRef)).isEqualTo("manual-before-revoke")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
    }

    @Test
    fun revokedWritePermissionBetweenCheckoutAndCheckinFailsInEditorMode() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "editor-before-revoke")
        val newContent = runAsUser(USER_A) { uploadTempFile("editor-after-revoke") }

        runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR, "content")
        }

        permsComponent.setPolicy(USER_A, fileRef.getLocalId(), PermPolicy.NO_ACCESS)

        val ex = assertThrows<RuntimeException> {
            runAsUser(USER_A) {
                contentCheckoutService.checkin(fileRef, newContent, contentAtt = "content")
            }
        }
        assertThat(ex.message).contains("Permission denied")
        assertThat(readContentText(fileRef)).isEqualTo("editor-before-revoke")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
    }

    // --- Content exfiltration prevention via checkin(ownDoc, secretContentRef) ---

    @Test
    fun checkinRejectsInaccessibleUnreadableMissingAndEmptySourceContentRefs() {
        val ownDoc = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "own-original")
        val secretDoc = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "top-secret-data")
        val unreadableContentDoc = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "unreadable-attr-data")
        val missingContentRef = EntityRef.create(TEST_RESTRICTED_SOURCE_ID, "missing-secret-${System.nanoTime()}")

        permsComponent.setPolicy(USER_A, secretDoc.getLocalId(), PermPolicy.NO_ACCESS)
        permsComponent.setPolicy(USER_A, unreadableContentDoc.getLocalId(), PermPolicy.UNREADABLE_CONTENT)

        runAsUser(USER_A) {
            contentCheckoutService.checkout(ownDoc)
        }

        for (badSourceRef in listOf(secretDoc, unreadableContentDoc, missingContentRef, EntityRef.EMPTY)) {
            val ex = assertThrows<RuntimeException> {
                runAsUser(USER_A) {
                    contentCheckoutService.checkin(ownDoc, badSourceRef)
                }
            }
            assertThat(ex.message).contains("Permission denied: current user cannot read source content")
            assertThat(readContentText(ownDoc)).isEqualTo("own-original")
            assertThat(stateAsSystem(ownDoc).isCheckedOut).isTrue()
        }
    }

    // --- ContentCheckoutRecordsDao ---

    @Test
    fun checkoutCheckinAndCancelViaRecordsDaoRespectPermissions() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "dao-v1")
        val attackerTemp = runAsUser(USER_NO_ACCESS) { uploadTempFile("dao-attacker") }

        // Unauthorized & read-only users rejected on all 3 DAO actions
        for (deniedUser in listOf(USER_NO_ACCESS, USER_READ_ONLY)) {
            runAsUser(deniedUser) {
                assertPermissionDenied {
                    recordsService.mutate(
                        EntityRef.valueOf("emodel/content-checkout@"),
                        ObjectData.create()
                            .set("action", "CHECKOUT")
                            .set("recordRef", fileRef)
                    )
                }

                assertPermissionDenied {
                    recordsService.mutate(
                        EntityRef.valueOf("emodel/content-checkout@"),
                        ObjectData.create()
                            .set("action", "CHECKIN")
                            .set("recordRef", fileRef)
                            .set("content", attackerTemp.toString())
                    )
                }

                assertPermissionDenied {
                    recordsService.mutate(
                        EntityRef.valueOf("emodel/content-checkout@"),
                        ObjectData.create()
                            .set("action", "CANCEL_CHECKOUT")
                            .set("recordRef", fileRef)
                    )
                }
            }
        }

        // Authorized user completes full CHECKOUT -> CHECKIN cycle via DAO with file upload array structure
        runAsUser(USER_A) {
            recordsService.mutate(
                EntityRef.valueOf("emodel/content-checkout@"),
                ObjectData.create()
                    .set("action", "CHECKOUT")
                    .set("recordRef", fileRef)
            )
            assertThat(contentCheckoutService.isCheckedOut(fileRef)).isTrue()
            assertThat(contentCheckoutService.getCheckedOutBy(fileRef)).isEqualTo(USER_A)

            // Blank content ref is rejected by DAO
            val blankContentEx = assertThrows<RuntimeException> {
                recordsService.mutate(
                    EntityRef.valueOf("emodel/content-checkout@"),
                    ObjectData.create()
                        .set("action", "CHECKIN")
                        .set("recordRef", fileRef)
                        .set("content", "   ")
                )
            }
            assertThat(blankContentEx.message).contains("Content is required for checkin")

            val tempFile = uploadTempFile("dao-v2")
            val uploadPayload = DataValue.createArr().add(
                DataValue.createObj()
                    .set("storage", "url")
                    .set("data", DataValue.createObj().set("entityRef", tempFile.toString()))
            )
            recordsService.mutate(
                EntityRef.valueOf("emodel/content-checkout@"),
                ObjectData.create()
                    .set("action", "CHECKIN")
                    .set("recordRef", fileRef)
                    .set("content", uploadPayload)
                    .set("versionComment", "dao checkin")
                    .set("majorVersion", false)
            )
        }

        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
        assertThat(readContentText(fileRef)).isEqualTo("dao-v2")

        // Authorized CANCEL_CHECKOUT via DAO
        runAsUser(USER_A) {
            recordsService.mutate(
                EntityRef.valueOf("emodel/content-checkout@"),
                ObjectData.create()
                    .set("action", "CHECKOUT")
                    .set("recordRef", fileRef)
            )
            recordsService.mutate(
                EntityRef.valueOf("emodel/content-checkout@"),
                ObjectData.create()
                    .set("action", "CANCEL_CHECKOUT")
                    .set("recordRef", fileRef)
            )
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
    }

    // --- OnlyOffice Config & Callback Controllers ---

    @Test
    fun onlyOfficeConfigDeniesProtectedAndUnauthorizedUsersAndCallbackCancelsCheckout() {
        val fileRef = createFileRecord(TEST_RESTRICTED_SOURCE_ID, initialContent = "onlyoffice-v1")

        // Unauthorized and protected-content users rejected at OnlyOffice config checkout
        for (deniedUser in listOf(USER_NO_ACCESS, USER_READ_ONLY, USER_PROTECTED_CONTENT)) {
            val ex = assertThrows<RuntimeException> {
                runAsUser(deniedUser) {
                    onlyOfficeConfigController.getConfig(fileRef.toString(), "content")
                }
            }
            assertThat(ex.message).contains("Permission denied")
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        // Authorized user checks out in EDITOR mode, then OnlyOffice status=4 callback cancels checkout under JWT user
        val jwt = runAsUser(USER_A) {
            contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR, "content")
            remoteCallbackService.createJwtToken(
                OnlyOfficeDocEditorCallbackJwt(fileRef, "content"),
                Duration.ofMinutes(5)
            )
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
        assertThat(stateAsSystem(fileRef).checkedOutMode).isEqualTo(ContentCheckoutService.Mode.EDITOR)

        onlyOfficeCallbackController.postStatus(jwt, """{"status":4}""")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        // End-to-end OnlyOffice status=2 callback: JWT user context -> uploadTempFile -> checkin(contentAtt="content")
        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/download") { exchange ->
            val bytes = "onlyoffice-saved-v2".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        httpServer.start()
        try {
            val callbackController = OnlyOfficeDocEditorCallbackController(
                recordsService = recordsService,
                callbackService = remoteCallbackService,
                contentApi = ecosContentApi,
                onlyOfficeProps = OnlyOfficeAppProps(host = "127.0.0.1", port = httpServer.address.port),
                checkoutService = contentCheckoutService
            )

            val saveJwt = runAsUser(USER_A) {
                contentCheckoutService.checkout(fileRef, ContentCheckoutService.Mode.EDITOR, "content")
                remoteCallbackService.createJwtToken(
                    OnlyOfficeDocEditorCallbackJwt(fileRef, ""),
                    Duration.ofMinutes(5)
                )
            }
            callbackController.postStatus(saveJwt, """{"status":2,"url":"http://onlyoffice/onlyoffice/download"}""")

            assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
            assertThat(readContentText(fileRef)).isEqualTo("onlyoffice-saved-v2")
        } finally {
            httpServer.stop(0)
        }
    }

    @Test
    fun onlyOfficeSecondaryContentFlowSucceedsWhenPrimaryContentIsProtected() {
        val fileRef = createFileRecord(
            sourceId = TEST_RESTRICTED_SOURCE_ID,
            initialContent = "primary-v1",
            secondaryContent = "secondary-v1"
        )

        // Primary content is write-protected for USER_PROTECTED_CONTENT, so getConfig(ref, null) is denied
        assertPermissionDenied {
            runAsUser(USER_PROTECTED_CONTENT) {
                onlyOfficeConfigController.getConfig(fileRef.toString(), null)
            }
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        // Secondary content is writable for USER_PROTECTED_CONTENT, so getConfig(ref, "secondaryContent") succeeds
        val configBytes = runAsUser(USER_PROTECTED_CONTENT) {
            onlyOfficeConfigController.getConfig(fileRef.toString(), "secondaryContent")
        }
        val configState = stateAsSystem(fileRef)
        assertThat(configState.isCheckedOut).isTrue()
        assertThat(configState.checkedOutMode).isEqualTo(ContentCheckoutService.Mode.EDITOR)

        val callbackUrl = Json.mapper.readData(configBytes)["editorConfig"]["callbackUrl"].asText()
        val jwt = extractJwtFromUrl(callbackUrl)

        // status == 4 cancels EDITOR checkout using jwtData.att ("secondaryContent")
        onlyOfficeCallbackController.postStatus(jwt, """{"status":4}""")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        // Re-open editor and verify status == 6 also cancels EDITOR checkout cleanly
        val configBytes2 = runAsUser(USER_PROTECTED_CONTENT) {
            onlyOfficeConfigController.getConfig(fileRef.toString(), "secondaryContent")
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
        val jwt2 = extractJwtFromUrl(Json.mapper.readData(configBytes2)["editorConfig"]["callbackUrl"].asText())
        onlyOfficeCallbackController.postStatus(jwt2, """{"status":6}""")
        assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()

        // Re-open editor and verify status == 2 saves into secondaryContent without modifying primary content
        val configBytes3 = runAsUser(USER_PROTECTED_CONTENT) {
            onlyOfficeConfigController.getConfig(fileRef.toString(), "secondaryContent")
        }
        assertThat(stateAsSystem(fileRef).isCheckedOut).isTrue()
        val jwt3 = extractJwtFromUrl(Json.mapper.readData(configBytes3)["editorConfig"]["callbackUrl"].asText())

        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/download") { exchange ->
            val bytes = "secondary-v2".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        httpServer.start()
        try {
            val callbackController = OnlyOfficeDocEditorCallbackController(
                recordsService = recordsService,
                callbackService = remoteCallbackService,
                contentApi = ecosContentApi,
                onlyOfficeProps = OnlyOfficeAppProps(host = "127.0.0.1", port = httpServer.address.port),
                checkoutService = contentCheckoutService
            )
            callbackController.postStatus(jwt3, """{"status":2,"url":"http://onlyoffice/onlyoffice/download"}""")

            assertThat(stateAsSystem(fileRef).isCheckedOut).isFalse()
            assertThat(readContentText(fileRef, "secondaryContent")).isEqualTo("secondary-v2")
            assertThat(readContentText(fileRef, "content")).isEqualTo("primary-v1")
        } finally {
            httpServer.stop(0)
        }
    }

    private fun extractJwtFromUrl(url: String): String {
        val query = URI.create(url).rawQuery ?: error("Missing query string in callbackUrl: $url")
        return query.split("&")
            .firstOrNull { it.startsWith("jwt=") }
            ?.substringAfter("jwt=")
            ?.takeIf { it.isNotBlank() }
            ?: error("Missing jwt parameter in callbackUrl: $url")
    }

    private fun assertPermissionDenied(action: () -> Unit) {
        val ex = assertThrows<RuntimeException> { action.invoke() }
        assertThat(ex.message).contains("Permission denied")
    }

    private inline fun <T> runAsUser(user: String, crossinline action: () -> T): T {
        return AuthContext.runAsFull(user, listOf(AuthRole.USER)) {
            action.invoke()
        }
    }

    private enum class PermPolicy {
        NO_ACCESS,
        READ_ONLY,
        PROTECTED_CONTENT,
        UNREADABLE_CONTENT,
        FULL_WRITE
    }

    private class MutableTestPermsComponent(
        private val recordsService: RecordsService
    ) : DbPermsComponent {

        private val userRecordOverrides = ConcurrentHashMap<Pair<String, String>, PermPolicy>()

        fun setPolicy(user: String, recordId: String, policy: PermPolicy) {
            userRecordOverrides[user to recordId] = policy
        }

        fun clearOverrides() {
            userRecordOverrides.clear()
        }

        override fun getRecordPerms(user: String, authorities: Set<String>, record: Any): DbRecordPerms {
            val recordId = recordsService.getAtt(record, ScalarType.LOCAL_ID_SCHEMA).asText()
            val policy = recordId.takeIf { it.isNotBlank() }?.let { userRecordOverrides[user to it] }
                ?: defaultPolicyFor(user)

            val canRead = policy != PermPolicy.NO_ACCESS
            val canWrite = policy == PermPolicy.FULL_WRITE ||
                policy == PermPolicy.PROTECTED_CONTENT ||
                policy == PermPolicy.UNREADABLE_CONTENT
            val contentWritable = policy == PermPolicy.FULL_WRITE || policy == PermPolicy.UNREADABLE_CONTENT
            val contentReadable = policy != PermPolicy.NO_ACCESS && policy != PermPolicy.UNREADABLE_CONTENT

            return object : DbRecordPerms {
                override fun getAdditionalPerms(): Set<String> = emptySet()
                override fun getAuthoritiesWithReadPermission(): Set<String> = setOf(AuthRole.ADMIN, AuthRole.SYSTEM)
                override fun hasReadPerms(): Boolean = canRead
                override fun hasWritePerms(): Boolean = canWrite
                override fun hasAttWritePerms(name: String): Boolean {
                    return if (name == "content") contentWritable else canWrite
                }

                override fun hasAttReadPerms(name: String): Boolean {
                    return if (name == "content") contentReadable else canRead
                }
            }
        }

        private fun defaultPolicyFor(user: String): PermPolicy {
            return when (user) {
                USER_NO_ACCESS -> PermPolicy.NO_ACCESS
                USER_READ_ONLY -> PermPolicy.READ_ONLY
                USER_PROTECTED_CONTENT -> PermPolicy.PROTECTED_CONTENT
                USER_UNREADABLE_CONTENT -> PermPolicy.UNREADABLE_CONTENT
                else -> PermPolicy.FULL_WRITE
            }
        }
    }
}
