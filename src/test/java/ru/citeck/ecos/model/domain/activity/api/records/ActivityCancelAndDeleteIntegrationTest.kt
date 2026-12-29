package ru.citeck.ecos.model.domain.activity.api.records

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.apps.app.service.LocalAppService
import ru.citeck.ecos.commons.exception.I18nRuntimeException
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.AuthoritiesHelper
import ru.citeck.ecos.model.EcosModelApp
import ru.citeck.ecos.model.TestNotificationService
import ru.citeck.ecos.model.domain.activity.config.ActivityConfiguration
import ru.citeck.ecos.model.domain.activity.config.ActivityStatus
import ru.citeck.ecos.model.domain.authorities.constant.PersonConstants
import ru.citeck.ecos.model.domain.comments.api.records.COMMENT_DAO_ID
import ru.citeck.ecos.model.domain.comments.config.CommentDesc
import ru.citeck.ecos.model.lib.authorities.AuthorityType
import ru.citeck.ecos.model.lib.status.constants.StatusConstants
import ru.citeck.ecos.model.lib.workspace.USER_WORKSPACE_PREFIX
import ru.citeck.ecos.notifications.lib.service.NotificationService
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.PredicateUtils
import ru.citeck.ecos.records2.predicate.model.Predicate
import ru.citeck.ecos.records2.predicate.model.ValuePredicate
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.dto.LocalRecordAtts
import ru.citeck.ecos.records3.record.atts.schema.annotation.AttName
import ru.citeck.ecos.records3.record.atts.value.AttValue
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.atts.RecordAttsDao
import ru.citeck.ecos.records3.record.dao.mutate.RecordMutateDao
import ru.citeck.ecos.records3.record.dao.query.RecordsQueryDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.api.entity.toEntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EcosModelApp::class])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ActivityCancelAndDeleteIntegrationTest {

    companion object {
        private const val BPMN_PROC_SOURCE_ID = "eproc/bpmn-proc"
        private const val ACTIVITY_PROCESS_KEY = "ecos-activity-process"
        private const val OTHER_PROCESS_KEY = "other-document-process"
        private const val CANCEL_ACTIVITY_REF = "emodel/cancel-activity@"
        private const val SHARED_PARENT_SOURCE_ID = "act-cancel-test-shared-parent"
        private const val SHARED_PARENT_LOCAL_ID = "shared-doc"
    }

    @Autowired
    private lateinit var recordsService: RecordsService

    @Autowired
    private lateinit var localAppService: LocalAppService

    @Autowired
    private lateinit var authoritiesHelper: AuthoritiesHelper

    @Autowired
    private lateinit var notificationService: NotificationService

    private val runId = UUID.randomUUID().toString().substring(0, 8)
    private val creatorUser = "act-creator-$runId"
    private val responsibleUser = "act-resp-$runId"
    private val otherUser = "act-other-$runId"
    private val adminUser = "act-admin-$runId"

    private lateinit var creatorPersonalWs: EntityRef
    private lateinit var adminPersonalWs: EntityRef
    private lateinit var sharedParentRef: EntityRef
    private lateinit var fakeBpmnProcDao: FakeBpmnProcessRecordsDao

    private val createdPersons = mutableListOf<EntityRef>()
    private val createdRecordsInTest = mutableListOf<EntityRef>()

    private val testNotifications: TestNotificationService.NotificationServiceTestImpl
        get() = notificationService as TestNotificationService.NotificationServiceTestImpl

    @BeforeAll
    fun setUpAll() {
        creatorPersonalWs = EntityRef.create(AppName.EMODEL, "workspace", "$USER_WORKSPACE_PREFIX$creatorUser")
        adminPersonalWs = EntityRef.create(AppName.EMODEL, "workspace", "$USER_WORKSPACE_PREFIX$adminUser")

        AuthContext.runAsSystem {
            localAppService.deployLocalArtifacts("model/type")

            createdPersons.add(
                authoritiesHelper.createPerson(
                    creatorUser,
                    PersonConstants.ATT_EMAIL to "$creatorUser@example.com"
                )
            )
            createdPersons.add(
                authoritiesHelper.createPerson(
                    responsibleUser,
                    PersonConstants.ATT_EMAIL to "$responsibleUser@example.com"
                )
            )
            createdPersons.add(
                authoritiesHelper.createPerson(
                    otherUser,
                    PersonConstants.ATT_EMAIL to "$otherUser@example.com"
                )
            )
            createdPersons.add(
                authoritiesHelper.createPerson(
                    adminUser,
                    PersonConstants.ATT_EMAIL to "$adminUser@example.com"
                )
            )
        }

        fakeBpmnProcDao = FakeBpmnProcessRecordsDao()
        recordsService.register(fakeBpmnProcDao)
        recordsService.register(SharedParentRecordsDao())
        sharedParentRef = EntityRef.create(AppName.EMODEL, SHARED_PARENT_SOURCE_ID, SHARED_PARENT_LOCAL_ID)
    }

    @BeforeEach
    fun setUpEach() {
        fakeBpmnProcDao.reset()
        testNotifications.cleanNotificationStorage()
    }

    @AfterEach
    fun tearDownEach() {
        AuthContext.runAsSystem {
            for (ref in createdRecordsInTest.reversed()) {
                try {
                    recordsService.delete(ref)
                } catch (_: Exception) {
                }
            }
        }
        createdRecordsInTest.clear()
        fakeBpmnProcDao.reset()
        testNotifications.cleanNotificationStorage()
    }

    @AfterAll
    fun tearDownAll() {
        AuthContext.runAsSystem {
            for (personRef in createdPersons.reversed()) {
                try {
                    recordsService.delete(personRef)
                } catch (_: Exception) {
                }
            }
        }
        recordsService.unregister(BPMN_PROC_SOURCE_ID)
        recordsService.unregister(SHARED_PARENT_SOURCE_ID)
        createdPersons.clear()
    }

    private fun <T> runAsRegularUser(user: String, action: () -> T): T {
        return AuthContext.runAs(user, listOf(AuthRole.USER), action)
    }

    private fun <T> runAsAdmin(user: String = adminUser, action: () -> T): T {
        return AuthContext.runAs(user, listOf(AuthRole.USER, AuthRole.ADMIN), action)
    }

    private fun createMeetingActivity(
        creator: String,
        creatorRoles: List<String> = listOf(AuthRole.USER),
        parent: EntityRef,
        responsible: String = responsibleUser,
        status: ActivityStatus = ActivityStatus.PLANNED
    ): EntityRef {
        val ref = AuthContext.runAs(creator, creatorRoles) {
            recordsService.create(
                "${AppName.EMODEL}/${ActivityConfiguration.ACTIVITY_DAO_ID}",
                mapOf(
                    RecordConstants.ATT_TYPE to "emodel/type@meeting-activity",
                    RecordConstants.ATT_PARENT to parent,
                    "topic" to "Meeting-$runId-${UUID.randomUUID().toString().substring(0, 6)}",
                    "text" to "Agenda details",
                    "activityDate" to Instant.now().plusSeconds(3600),
                    "activityDuration" to "1h",
                    "responsible" to AuthorityType.PERSON.getRef(responsible),
                    "calendarEventUid" to "uid-${UUID.randomUUID()}",
                    "calendarEventSequence" to 1
                )
            )
        }
        createdRecordsInTest.add(ref)

        if (status != ActivityStatus.PLANNED) {
            AuthContext.runAsSystem {
                recordsService.mutate(ref, mapOf(StatusConstants.ATT_STATUS to status.id))
            }
        }

        val actualCreator = AuthContext.runAsSystem {
            recordsService.getAtt(ref, "_creator?localId").asText()
        }
        assertThat(actualCreator).isEqualTo(creator)
        return ref
    }

    private fun createComment(author: String, parent: EntityRef, text: String = "Comment"): EntityRef {
        val ref = runAsRegularUser(author) {
            recordsService.create(
                "${AppName.EMODEL}/$COMMENT_DAO_ID",
                mapOf(
                    CommentDesc.ATT_RECORD to parent,
                    CommentDesc.ATT_TEXT to text
                )
            )
        }
        createdRecordsInTest.add(ref)
        return ref
    }

    private fun cancelActivityViaDao(activityRef: EntityRef) {
        val cancelAtts = recordsService.getAtts(
            activityRef,
            mapOf(
                "recordRef" to "?id",
                "responsibleEmail" to "responsible.email!",
                "participantsEmails" to "participants[].email!",
                "organizerEmail" to "_creator.email!",
                "activityDate" to "activityDate",
                "duration" to "activityDuration",
                "description" to "text",
                "calendarEventSummary" to "calendarEventSummary",
                "calendarEventUid" to "calendarEventUid",
                "calendarEventSequence" to "calendarEventSequence"
            )
        ).getAtts()
        if (cancelAtts.get("recordRef").asText().isBlank()) {
            cancelAtts["recordRef"] = activityRef.toString()
        }
        recordsService.mutate(CANCEL_ACTIVITY_REF, cancelAtts)
    }

    private fun readStatusAsSystem(ref: EntityRef): String {
        return AuthContext.runAsSystem {
            recordsService.getAtt(ref, "${StatusConstants.ATT_STATUS}?str").asText()
        }
    }

    private fun existsAsSystem(ref: EntityRef): Boolean {
        return AuthContext.runAsSystem {
            !recordsService.getAtt(ref, "${RecordConstants.ATT_NOT_EXISTS}?bool!false").asBoolean()
        }
    }

    @Test
    fun `regular creator cancels planned meeting-activity in personal workspace and stops only activity process`() {
        val activityRef = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val activityProcId = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, activityRef)
        val otherProcId = fakeBpmnProcDao.addProcess(OTHER_PROCESS_KEY, activityRef)

        runAsRegularUser(creatorUser) {
            cancelActivityViaDao(activityRef)
        }

        assertThat(readStatusAsSystem(activityRef)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(fakeBpmnProcDao.isActive(activityProcId)).isFalse()
        assertThat(fakeBpmnProcDao.isActive(otherProcId)).isTrue()
        assertThat(fakeBpmnProcDao.deletedProcessIds).containsExactly(activityProcId)
        assertThat(testNotifications.getNotifications()).hasSize(1)
    }

    @Test
    fun `regular responsible cancels planned and expired meeting-activity`() {
        val plannedRef = createMeetingActivity(
            creator = creatorUser,
            parent = sharedParentRef,
            responsible = responsibleUser,
            status = ActivityStatus.PLANNED
        )
        val expiredRef = createMeetingActivity(
            creator = creatorUser,
            parent = sharedParentRef,
            responsible = responsibleUser,
            status = ActivityStatus.EXPIRED
        )
        val plannedProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, plannedRef)
        val expiredProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, expiredRef)

        runAsRegularUser(responsibleUser) {
            cancelActivityViaDao(plannedRef)
            cancelActivityViaDao(expiredRef)
        }

        assertThat(readStatusAsSystem(plannedRef)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(readStatusAsSystem(expiredRef)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(fakeBpmnProcDao.isActive(plannedProc)).isFalse()
        assertThat(fakeBpmnProcDao.isActive(expiredProc)).isFalse()
        assertThat(testNotifications.getNotifications()).hasSize(2)
    }

    @Test
    fun `regular creator deletes planned meeting-activity in personal workspace`() {
        val activityRef = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val activityProcId = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, activityRef)
        val otherProcId = fakeBpmnProcDao.addProcess(OTHER_PROCESS_KEY, activityRef)

        runAsRegularUser(creatorUser) {
            recordsService.delete(activityRef)
        }

        assertThat(existsAsSystem(activityRef)).isFalse()
        assertThat(fakeBpmnProcDao.isActive(activityProcId)).isFalse()
        assertThat(fakeBpmnProcDao.isActive(otherProcId)).isTrue()
        assertThat(testNotifications.getNotifications()).hasSize(1)
    }

    @Test
    fun `regular creator deletes completed and canceled meeting-activity without stopping process or notifying`() {
        val completedRef = createMeetingActivity(
            creator = creatorUser,
            parent = creatorPersonalWs,
            status = ActivityStatus.COMPLETED
        )
        val canceledRef = createMeetingActivity(
            creator = creatorUser,
            parent = creatorPersonalWs,
            status = ActivityStatus.CANCELED
        )
        val completedProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, completedRef)
        val canceledProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, canceledRef)

        runAsRegularUser(creatorUser) {
            recordsService.delete(listOf(completedRef, canceledRef))
        }

        assertThat(existsAsSystem(completedRef)).isFalse()
        assertThat(existsAsSystem(canceledRef)).isFalse()
        assertThat(fakeBpmnProcDao.queryCount.get()).isZero()
        assertThat(fakeBpmnProcDao.deletedProcessIds).isEmpty()
        assertThat(fakeBpmnProcDao.isActive(completedProc)).isTrue()
        assertThat(fakeBpmnProcDao.isActive(canceledProc)).isTrue()
        assertThat(testNotifications.getNotifications()).isEmpty()
    }

    @Test
    fun `repeat cancel on already canceled meeting-activity is idempotent`() {
        val activityRef = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val procId = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, activityRef)

        runAsRegularUser(creatorUser) {
            cancelActivityViaDao(activityRef)
        }
        assertThat(fakeBpmnProcDao.isActive(procId)).isFalse()
        assertThat(testNotifications.getNotifications()).hasSize(1)

        val queriesAfterFirst = fakeBpmnProcDao.queryCount.get()
        val deletesAfterFirst = fakeBpmnProcDao.deletedProcessIds.size

        runAsRegularUser(creatorUser) {
            cancelActivityViaDao(activityRef)
        }

        assertThat(readStatusAsSystem(activityRef)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(fakeBpmnProcDao.queryCount.get()).isEqualTo(queriesAfterFirst)
        assertThat(fakeBpmnProcDao.deletedProcessIds).hasSize(deletesAfterFirst)
        assertThat(testNotifications.getNotifications()).hasSize(1)
    }

    @Test
    fun `unauthorized user with read access to shared parent is denied on cancel and delete without side effects`() {
        val activityRef = createMeetingActivity(creator = creatorUser, parent = sharedParentRef)
        val procId = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, activityRef)

        // Verify otherUser actually has Read access to the activity via sharedParentRef, but NOT Write access
        runAsRegularUser(otherUser) {
            assertThat(recordsService.getAtt(activityRef, "${RecordConstants.ATT_NOT_EXISTS}?bool!false").asBoolean())
                .isFalse()
            assertThat(recordsService.getAtt(activityRef, "permissions._has.Read?bool!false").asBoolean()).isTrue()
            assertThat(recordsService.getAtt(activityRef, "permissions._has.Write?bool!false").asBoolean()).isFalse()
        }

        val cancelEx = assertThrows<Exception> {
            runAsRegularUser(otherUser) {
                cancelActivityViaDao(activityRef)
            }
        }
        assertThat(cancelEx.message).contains("Permission denied: current user cannot cancel")

        val deleteEx = assertThrows<Exception> {
            runAsRegularUser(otherUser) {
                recordsService.delete(activityRef)
            }
        }
        assertThat(findI18nException(deleteEx)?.messageKey).isEqualTo("ecos-data.permission-denied.delete")

        assertThat(existsAsSystem(activityRef)).isTrue()
        assertThat(readStatusAsSystem(activityRef)).isEqualTo(ActivityStatus.PLANNED.id)
        assertThat(fakeBpmnProcDao.isActive(procId)).isTrue()
        assertThat(fakeBpmnProcDao.queryCount.get()).isZero()
        assertThat(testNotifications.getNotifications()).isEmpty()
    }

    @Test
    fun `unauthorized user without read access to private personal workspace is denied fail-closed`() {
        val activityRef = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val procId = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, activityRef)

        val cancelEx = assertThrows<Exception> {
            runAsRegularUser(otherUser) {
                recordsService.mutate(
                    CANCEL_ACTIVITY_REF,
                    mapOf("recordRef" to activityRef.toString())
                )
            }
        }
        assertThat(cancelEx.message).contains("Permission denied")

        val deleteEx = assertThrows<Exception> {
            runAsRegularUser(otherUser) {
                recordsService.delete(activityRef)
            }
        }
        assertThat(findI18nException(deleteEx)?.messageKey).isEqualTo("ecos-data.permission-denied.delete")

        assertThat(existsAsSystem(activityRef)).isTrue()
        assertThat(readStatusAsSystem(activityRef)).isEqualTo(ActivityStatus.PLANNED.id)
        assertThat(fakeBpmnProcDao.isActive(procId)).isTrue()
        assertThat(fakeBpmnProcDao.queryCount.get()).isZero()
        assertThat(testNotifications.getNotifications()).isEmpty()
    }

    @Test
    fun `mixed batch delete with foreign activity fails upfront with zero side effects`() {
        val myActivity = createMeetingActivity(creator = creatorUser, parent = sharedParentRef)
        val foreignActivity = createMeetingActivity(
            creator = otherUser,
            parent = sharedParentRef,
            responsible = otherUser
        )
        val myProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, myActivity)
        val foreignProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, foreignActivity)

        val ex = assertThrows<Exception> {
            runAsRegularUser(creatorUser) {
                recordsService.delete(listOf(myActivity, foreignActivity))
            }
        }
        assertThat(findI18nException(ex)?.messageKey).isEqualTo("ecos-data.permission-denied.delete")

        assertThat(existsAsSystem(myActivity)).isTrue()
        assertThat(existsAsSystem(foreignActivity)).isTrue()
        assertThat(readStatusAsSystem(myActivity)).isEqualTo(ActivityStatus.PLANNED.id)
        assertThat(readStatusAsSystem(foreignActivity)).isEqualTo(ActivityStatus.PLANNED.id)
        assertThat(fakeBpmnProcDao.isActive(myProc)).isTrue()
        assertThat(fakeBpmnProcDao.isActive(foreignProc)).isTrue()
        assertThat(fakeBpmnProcDao.queryCount.get()).isZero()
        assertThat(testNotifications.getNotifications()).isEmpty()
    }

    @Test
    fun `mixed batch delete with foreign comment fails upfront with zero side effects`() {
        val myActivity = createMeetingActivity(creator = creatorUser, parent = sharedParentRef)
        val foreignComment = createComment(author = otherUser, parent = sharedParentRef, text = "Not yours")
        val foreignCommentViaActivity = EntityRef.create(
            AppName.EMODEL,
            ActivityConfiguration.ACTIVITY_DAO_ID,
            "${ActivityRecordsProxy.COMMENT_ID_PREFIX}${foreignComment.getLocalId()}"
        )
        val myProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, myActivity)

        val ex = assertThrows<Exception> {
            runAsRegularUser(creatorUser) {
                recordsService.delete(listOf(myActivity, foreignCommentViaActivity))
            }
        }
        assertThat(findI18nException(ex)?.messageKey).isEqualTo("ecos-data.permission-denied.delete")

        assertThat(existsAsSystem(myActivity)).isTrue()
        assertThat(existsAsSystem(foreignComment)).isTrue()
        assertThat(readStatusAsSystem(myActivity)).isEqualTo(ActivityStatus.PLANNED.id)
        assertThat(fakeBpmnProcDao.isActive(myProc)).isTrue()
        assertThat(fakeBpmnProcDao.queryCount.get()).isZero()
        assertThat(testNotifications.getNotifications()).isEmpty()
    }

    @Test
    fun `activity with no active BPMN process cancels and deletes cleanly`() {
        val cancelTarget = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val deleteTarget = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)

        runAsRegularUser(creatorUser) {
            cancelActivityViaDao(cancelTarget)
            recordsService.delete(deleteTarget)
        }

        assertThat(readStatusAsSystem(cancelTarget)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(existsAsSystem(deleteTarget)).isFalse()
        assertThat(fakeBpmnProcDao.deletedProcessIds).isEmpty()
        assertThat(testNotifications.getNotifications()).hasSize(2)
    }

    @Test
    fun `admin cancels and deletes own activity while denied on another user's activity`() {
        val adminActivity = createMeetingActivity(
            creator = adminUser,
            creatorRoles = listOf(AuthRole.USER, AuthRole.ADMIN),
            parent = adminPersonalWs,
            responsible = adminUser
        )
        val adminProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, adminActivity)

        runAsAdmin {
            cancelActivityViaDao(adminActivity)
        }
        assertThat(readStatusAsSystem(adminActivity)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(fakeBpmnProcDao.isActive(adminProc)).isFalse()

        val adminActivityToDelete = createMeetingActivity(
            creator = adminUser,
            creatorRoles = listOf(AuthRole.USER, AuthRole.ADMIN),
            parent = adminPersonalWs,
            responsible = adminUser
        )
        val adminDeleteProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, adminActivityToDelete)
        runAsAdmin {
            recordsService.delete(adminActivityToDelete)
        }
        assertThat(existsAsSystem(adminActivityToDelete)).isFalse()
        assertThat(fakeBpmnProcDao.isActive(adminDeleteProc)).isFalse()

        // Admin without creator/responsible write permission on another user's activity is denied
        val userActivity = createMeetingActivity(
            creator = creatorUser,
            parent = creatorPersonalWs,
            responsible = responsibleUser
        )
        val userProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, userActivity)

        val cancelEx = assertThrows<Exception> {
            runAsAdmin {
                cancelActivityViaDao(userActivity)
            }
        }
        assertThat(cancelEx.message).contains("Permission denied")

        val deleteEx = assertThrows<Exception> {
            runAsAdmin {
                recordsService.delete(userActivity)
            }
        }
        assertThat(findI18nException(deleteEx)?.messageKey).isEqualTo("ecos-data.permission-denied.delete")

        assertThat(existsAsSystem(userActivity)).isTrue()
        assertThat(readStatusAsSystem(userActivity)).isEqualTo(ActivityStatus.PLANNED.id)
        assertThat(fakeBpmnProcDao.isActive(userProc)).isTrue()
    }

    @Test
    fun `system context cancels and deletes a regular user's planned activity cleanly`() {
        val cancelTarget = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val cancelProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, cancelTarget)
        val deleteTarget = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val deleteProc = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, deleteTarget)

        AuthContext.runAsSystem {
            cancelActivityViaDao(cancelTarget)
            recordsService.delete(deleteTarget)
        }

        assertThat(readStatusAsSystem(cancelTarget)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(fakeBpmnProcDao.isActive(cancelProc)).isFalse()
        assertThat(existsAsSystem(deleteTarget)).isFalse()
        assertThat(fakeBpmnProcDao.isActive(deleteProc)).isFalse()
        assertThat(testNotifications.getNotifications()).hasSize(2)
    }

    @Test
    fun `regular user cancels planned meeting when payload contains only recordRef`() {
        val activityRef = createMeetingActivity(creator = creatorUser, parent = creatorPersonalWs)
        val procId = fakeBpmnProcDao.addProcess(ACTIVITY_PROCESS_KEY, activityRef)

        runAsRegularUser(creatorUser) {
            recordsService.mutate(
                CANCEL_ACTIVITY_REF,
                mapOf("recordRef" to activityRef.toString())
            )
        }

        assertThat(readStatusAsSystem(activityRef)).isEqualTo(ActivityStatus.CANCELED.id)
        assertThat(fakeBpmnProcDao.isActive(procId)).isFalse()
        assertThat(testNotifications.getNotifications()).isEmpty()
    }

    private fun findI18nException(ex: Throwable): I18nRuntimeException? {
        var cur: Throwable? = ex
        while (cur != null) {
            if (cur is I18nRuntimeException) {
                return cur
            }
            cur = cur.cause
        }
        return null
    }

    private class FakeBpmnProcessRecordsDao :
        AbstractRecordsDao(),
        RecordsQueryDao,
        RecordMutateDao {

        private val processes = CopyOnWriteArrayList<FakeProcessRecord>()
        val deletedProcessIds = CopyOnWriteArrayList<String>()
        val queryCount = AtomicInteger(0)

        override fun getId(): String = BPMN_PROC_SOURCE_ID

        fun addProcess(
            processDefinitionKey: String,
            documentRef: EntityRef,
            businessKey: String = documentRef.toString()
        ): String {
            val id = "proc-${UUID.randomUUID()}"
            processes.add(
                FakeProcessRecord(
                    id = EntityRef.create("eproc", "bpmn-proc", id),
                    processDefinitionKey = processDefinitionKey,
                    businessKey = businessKey,
                    documentRef = documentRef
                )
            )
            return id
        }

        fun isActive(procId: String): Boolean {
            return processes.any { it.id.getLocalId() == procId }
        }

        fun reset() {
            processes.clear()
            deletedProcessIds.clear()
            queryCount.set(0)
        }

        override fun queryRecords(recsQuery: RecordsQuery): RecsQueryRes<*> {
            queryCount.incrementAndGet()
            var documentFilter: EntityRef? = null
            var bpmnDefEngine: String? = null

            val predicate = recsQuery.getQuery(Predicate::class.java)
            PredicateUtils.mapValuePredicates(
                predicate,
                { vp ->
                    if (vp.getType() == ValuePredicate.Type.EQ) {
                        when (vp.getAttribute()) {
                            "document" -> documentFilter = vp.getValue().asText().toEntityRef()
                            "bpmnDefEngine" -> bpmnDefEngine = vp.getValue().asText()
                            // Intentionally ignore "processDefinitionKey", matching ecos-process BpmnProcQuery
                        }
                    }
                    vp
                },
                onlyAnd = true,
                optimize = false,
                filterEmptyComposite = false
            )

            if (AuthContext.isNotRunAsSystemOrAdmin() && bpmnDefEngine.isNullOrBlank()) {
                error("Bpmn definition engine is mandatory for query process instances")
            }

            val filtered = processes.filter { proc ->
                documentFilter == null ||
                    proc.documentRef == documentFilter ||
                    proc.businessKey == documentFilter.toString()
            }

            val skip = recsQuery.page.skipCount.coerceAtLeast(0)
            val max = recsQuery.page.maxItems.takeIf { it > 0 } ?: 100
            val page = filtered.drop(skip).take(max)

            val res = RecsQueryRes<Any>()
            res.setRecords(page)
            res.setTotalCount(filtered.size.toLong())
            res.setHasMore(skip + page.size < filtered.size)
            return res
        }

        override fun mutate(record: LocalRecordAtts): String {
            if (record.getAtt("action").asText() == "DELETE") {
                if (AuthContext.isNotRunAsSystemOrAdmin()) {
                    error("Permission denied: current user cannot delete BPMN process ${record.id}")
                }
                processes.removeIf { it.id.getLocalId() == record.id }
                deletedProcessIds.add(record.id)
            }
            return record.id
        }

        data class FakeProcessRecord(
            @AttName("?id")
            val id: EntityRef,
            val processDefinitionKey: String,
            val businessKey: String,
            val documentRef: EntityRef
        )
    }

    private class SharedParentRecordsDao :
        AbstractRecordsDao(),
        RecordAttsDao,
        RecordMutateDao {

        override fun getId(): String = SHARED_PARENT_SOURCE_ID

        override fun getRecordAtts(recordId: String): Any? {
            return if (recordId == SHARED_PARENT_LOCAL_ID) {
                SharedParentAttValue(EntityRef.create(AppName.EMODEL, SHARED_PARENT_SOURCE_ID, recordId))
            } else {
                null
            }
        }

        override fun mutate(record: LocalRecordAtts): String = record.id

        private class SharedParentAttValue(private val id: EntityRef) : AttValue {
            override fun getId(): Any = id

            override fun getDisplayName(): Any = "Shared Parent"

            override fun getAtt(name: String): Any? {
                return when (name) {
                    RecordConstants.ATT_NOT_EXISTS -> false
                    "permissions" -> object : AttValue {
                        override fun has(name: String): Boolean = name.equals("Read", ignoreCase = true)
                    }
                    else -> null
                }
            }
        }
    }
}
