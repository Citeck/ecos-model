package ru.citeck.ecos.model.domain.activity.api.records

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.domain.activity.config.ActivityStatus
import ru.citeck.ecos.model.lib.status.constants.StatusConstants
import ru.citeck.ecos.notifications.lib.Notification
import ru.citeck.ecos.notifications.lib.service.NotificationService
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.RecordsServiceFactory
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.entity.EntityRef
import java.time.Instant

class CancelActivityRecordsDaoTest {

    companion object {
        private const val REGULAR_USER = "regular-user"
        private val ACTIVITY_REF = EntityRef.valueOf("emodel/activity@act-1")
        private val OTHER_ACTIVITY_REF = EntityRef.valueOf("emodel/activity@act-other")
        private val EXPECTED_META_ATTS = mapOf(
            "notExists" to "${RecordConstants.ATT_NOT_EXISTS}?bool!false",
            "hasWrite" to "permissions._has.Write?bool!false",
            "isPlannedActivity" to "_type.isSubTypeOf.planned-activity?bool!false",
            "status" to "${StatusConstants.ATT_STATUS}?str"
        )
    }

    private lateinit var recordsService: RecordsService
    private lateinit var notificationService: NotificationService
    private lateinit var dao: CancelActivityRecordsDao

    @BeforeEach
    fun setUp() {
        recordsService = mock()
        notificationService = mock()
        val mockedRecordsService = recordsService
        val factory = object : RecordsServiceFactory() {
            override fun createRecordsService(): RecordsService = mockedRecordsService
        }

        dao = CancelActivityRecordsDao(notificationService)
        dao.setRecordsServiceFactory(factory)
    }

    private fun dto(recordRef: EntityRef = ACTIVITY_REF): CancelActivityRecordsDao.ActivityDto {
        return CancelActivityRecordsDao.ActivityDto(
            recordRef = recordRef,
            responsibleEmail = "resp@example.com",
            participantsEmails = listOf("part@example.com"),
            organizerEmail = "org@example.com",
            activityDate = Instant.parse("2026-12-28T10:00:00Z"),
            duration = "1h",
            description = "Weekly sync",
            calendarEventSummary = "Meeting: Weekly sync",
            calendarEventUid = "uid-123",
            calendarEventSequence = 2
        )
    }

    private fun metaAtts(
        recordRef: EntityRef = ACTIVITY_REF,
        notExists: Boolean? = false,
        hasWrite: Boolean? = true,
        isPlannedActivity: Boolean? = true,
        status: String? = ActivityStatus.PLANNED.id
    ): RecordAtts {
        val atts = RecordAtts(recordRef)
        if (notExists != null) {
            atts["notExists"] = notExists
        }
        if (hasWrite != null) {
            atts["hasWrite"] = hasWrite
        }
        if (isPlannedActivity != null) {
            atts["isPlannedActivity"] = isPlannedActivity
        }
        if (status != null) {
            atts["status"] = status
        }
        return atts
    }

    @Test
    fun `rejects empty ref, blank localId and unsupported sourceId`() {
        val invalidRefs = listOf(
            EntityRef.EMPTY,
            EntityRef.valueOf("emodel/activity@"),
            EntityRef.valueOf("emodel/activity@   "),
            EntityRef.valueOf("emodel/other@123"),
            EntityRef.valueOf("activity@123")
        )

        for (badRef in invalidRefs) {
            assertThrows<IllegalArgumentException> {
                AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                    dao.mutate(dto(badRef))
                }
            }
        }

        verifyNoInteractions(recordsService)
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `undefined or missing permissions fail closed without side effects`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(RecordAtts(ACTIVITY_REF))

        val ex = assertThrows<IllegalStateException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).contains("Permission denied")
        verify(recordsService, never()).query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java))
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `notExists fails closed before type or status checks`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(
                metaAtts(
                    notExists = true,
                    hasWrite = false,
                    isPlannedActivity = false,
                    status = ActivityStatus.COMPLETED.id
                )
            )

        val ex = assertThrows<IllegalStateException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).contains("Permission denied")
        verify(recordsService, never()).query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java))
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `exception during permission check fails closed without side effects`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenThrow(RuntimeException("Records lookup error"))

        val ex = assertThrows<RuntimeException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).isEqualTo("Records lookup error")
        verify(recordsService, never()).query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java))
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `non-planned activity subtype throws IllegalArgumentException without side effects`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(isPlannedActivity = false, status = ActivityStatus.PLANNED.id))

        val ex = assertThrows<IllegalArgumentException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).contains("Only planned activities can be canceled")
        verify(recordsService, never()).query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java))
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `already canceled activity is idempotent no-op`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.CANCELED.id))

        val result = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            dao.mutate(dto())
        }

        assertThat(result).isEqualTo("")
        verify(recordsService, never()).query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java))
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `completed activity is rejected without side effects`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.COMPLETED.id))

        val ex = assertThrows<IllegalStateException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).contains("cannot be canceled in status 'completed'")
        verify(recordsService, never()).query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java))
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @ParameterizedTest
    @ValueSource(strings = ["planned", "expired"])
    fun `cancels planned and expired activities in strict order with scoped runAsSystem`(initialStatus: String) {
        val processRef = EntityRef.valueOf("eproc/bpmn-proc@proc-1")
        val callTrace = mutableListOf<String>()

        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS)).thenAnswer {
            callTrace.add("getAtts:user=${AuthContext.getCurrentUser()}:system=${AuthContext.isRunAsSystem()}")
            metaAtts(status = initialStatus)
        }
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenAnswer {
                callTrace.add("queryProc:system=${AuthContext.isRunAsSystem()}")
                RecsQueryRes(
                    listOf(
                        CancelActivityRecordsDao.BpmnProcessInfo(
                            id = processRef,
                            processDefinitionKey = "ecos-activity-process",
                            businessKey = ACTIVITY_REF.toString(),
                            documentRef = ACTIVITY_REF
                        )
                    )
                )
            }
        whenever(recordsService.mutate(eq(processRef), any<Map<String, Any?>>())).thenAnswer {
            callTrace.add("deleteProc:system=${AuthContext.isRunAsSystem()}")
            processRef
        }
        whenever(recordsService.mutate(eq(ACTIVITY_REF), any<Map<String, Any?>>())).thenAnswer {
            callTrace.add("updateStatus:user=${AuthContext.getCurrentUser()}:system=${AuthContext.isRunAsSystem()}")
            ACTIVITY_REF
        }
        whenever(notificationService.send(any())).thenAnswer {
            callTrace.add("sendNotification:user=${AuthContext.getCurrentUser()}:system=${AuthContext.isRunAsSystem()}")
        }

        val result = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            dao.mutate(dto())
        }

        assertThat(result).isEqualTo("")
        assertThat(callTrace).containsExactly(
            "getAtts:user=$REGULAR_USER:system=false",
            "queryProc:system=true",
            "deleteProc:system=true",
            "updateStatus:user=$REGULAR_USER:system=false",
            "sendNotification:user=$REGULAR_USER:system=false"
        )

        verify(recordsService).mutate(
            processRef,
            mapOf(
                "action" to "DELETE",
                "skipCustomListener" to false,
                "skipIoMapping" to false
            )
        )
        verify(recordsService).mutate(
            ACTIVITY_REF,
            mapOf(StatusConstants.ATT_STATUS to ActivityStatus.CANCELED.id)
        )
        val notificationCaptor = argumentCaptor<Notification>()
        verify(notificationService).send(notificationCaptor.capture())
        assertThat(notificationCaptor.firstValue.recipients).containsExactlyInAnyOrder(
            "part@example.com",
            "resp@example.com"
        )
    }

    @Test
    fun `updateStatus failure prevents notification from being sent`() {
        val processRef = EntityRef.valueOf("eproc/bpmn-proc@proc-1")
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenReturn(
                RecsQueryRes(
                    listOf(
                        CancelActivityRecordsDao.BpmnProcessInfo(
                            id = processRef,
                            processDefinitionKey = "ecos-activity-process",
                            documentRef = ACTIVITY_REF
                        )
                    )
                )
            )
        whenever(recordsService.mutate(eq(ACTIVITY_REF), any<Map<String, Any?>>()))
            .thenThrow(RuntimeException("DB write failed"))

        val ex = assertThrows<RuntimeException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).isEqualTo("DB write failed")
        verify(recordsService).mutate(eq(processRef), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `deleteActiveProcess failure prevents status update and notification`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenThrow(RuntimeException("eproc unavailable"))

        val ex = assertThrows<RuntimeException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message).isEqualTo("eproc unavailable")
        verify(recordsService, never()).mutate(eq(ACTIVITY_REF), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `multi-process and multi-page query deletes only matching ecos-activity-process instances`() {
        val matchingDocRefProc = EntityRef.valueOf("eproc/bpmn-proc@match-doc")
        val matchingBizKeyProc = EntityRef.valueOf("eproc/bpmn-proc@match-biz")
        val otherProcessTypeProc = EntityRef.valueOf("eproc/bpmn-proc@other-def")
        val wrongDocumentProc = EntityRef.valueOf("eproc/bpmn-proc@wrong-doc")

        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))

        val events = mutableListOf<String>()
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenAnswer { invocation ->
                val query = invocation.getArgument<RecordsQuery>(0)
                val skip = query.page.skipCount
                events.add("query:skip=$skip:max=${query.page.maxItems}")
                if (skip == 0) {
                    RecsQueryRes(
                        listOf(
                            CancelActivityRecordsDao.BpmnProcessInfo(
                                id = otherProcessTypeProc,
                                processDefinitionKey = "other-process",
                                businessKey = ACTIVITY_REF.toString(),
                                documentRef = ACTIVITY_REF
                            ),
                            CancelActivityRecordsDao.BpmnProcessInfo(
                                id = matchingDocRefProc,
                                processDefinitionKey = "ecos-activity-process",
                                businessKey = "",
                                documentRef = ACTIVITY_REF
                            ),
                            CancelActivityRecordsDao.BpmnProcessInfo(
                                id = wrongDocumentProc,
                                processDefinitionKey = "ecos-activity-process",
                                businessKey = OTHER_ACTIVITY_REF.toString(),
                                documentRef = OTHER_ACTIVITY_REF
                            ),
                            CancelActivityRecordsDao.BpmnProcessInfo(
                                id = EntityRef.EMPTY,
                                processDefinitionKey = "ecos-activity-process",
                                businessKey = ACTIVITY_REF.toString(),
                                documentRef = ACTIVITY_REF
                            )
                        )
                    ).apply { setHasMore(true) }
                } else {
                    RecsQueryRes(
                        listOf(
                            CancelActivityRecordsDao.BpmnProcessInfo(
                                id = matchingBizKeyProc,
                                processDefinitionKey = "ecos-activity-process",
                                businessKey = ACTIVITY_REF.toString(),
                                documentRef = null
                            )
                        )
                    ).apply { setHasMore(false) }
                }
            }

        whenever(recordsService.mutate(any<EntityRef>(), any<Map<String, Any?>>())).thenAnswer { invocation ->
            val target = invocation.getArgument<EntityRef>(0)
            events.add("mutate:$target")
            target
        }

        AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            dao.mutate(dto())
        }

        // All pages queried before any process deletion; only the two matching processes deleted
        assertThat(events).containsExactly(
            "query:skip=0:max=100",
            "query:skip=4:max=100",
            "mutate:$matchingDocRefProc",
            "mutate:$matchingBizKeyProc",
            "mutate:$ACTIVITY_REF"
        )
        verify(recordsService, never()).mutate(eq(otherProcessTypeProc), any<Map<String, Any?>>())
        verify(recordsService, never()).mutate(eq(wrongDocumentProc), any<Map<String, Any?>>())
        verify(notificationService, times(1)).send(any())
    }

    @Test
    fun `cancels cleanly when activity has no active BPMN process`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenReturn(RecsQueryRes(emptyList()))

        AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            dao.mutate(dto())
        }

        verify(recordsService).mutate(
            ACTIVITY_REF,
            mapOf(StatusConstants.ATT_STATUS to ActivityStatus.CANCELED.id)
        )
        verify(notificationService, times(1)).send(any())
    }

    @Test
    fun `system context bypasses write check but still rejects non-existent activity`() {
        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(notExists = false, hasWrite = false, status = ActivityStatus.PLANNED.id))
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenReturn(RecsQueryRes(emptyList()))

        AuthContext.runAsSystem {
            dao.mutate(dto())
        }
        verify(recordsService).mutate(
            ACTIVITY_REF,
            mapOf(StatusConstants.ATT_STATUS to ActivityStatus.CANCELED.id)
        )

        whenever(recordsService.getAtts(OTHER_ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(recordRef = OTHER_ACTIVITY_REF, notExists = true, hasWrite = false))

        assertThrows<IllegalStateException> {
            AuthContext.runAsSystem {
                dao.mutate(dto(OTHER_ACTIVITY_REF))
            }
        }
    }

    @Test
    fun `fails closed without side effects when BPMN process query exceeds max page limit`() {
        val matchingProc = EntityRef.valueOf("eproc/bpmn-proc@match-page-0")
        val otherProc = EntityRef.valueOf("eproc/bpmn-proc@other-proc")

        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))

        var pageCalls = 0
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenAnswer {
                val pageIdx = pageCalls++
                val item = if (pageIdx == 0) {
                    CancelActivityRecordsDao.BpmnProcessInfo(
                        id = matchingProc,
                        processDefinitionKey = "ecos-activity-process",
                        documentRef = ACTIVITY_REF
                    )
                } else {
                    CancelActivityRecordsDao.BpmnProcessInfo(
                        id = otherProc,
                        processDefinitionKey = "other-process",
                        documentRef = ACTIVITY_REF
                    )
                }
                RecsQueryRes(listOf(item)).apply { setHasMore(true) }
            }

        val ex = assertThrows<IllegalStateException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message)
            .contains("Incomplete BPMN process query")
            .contains("exceeded max page limit (${CancelActivityRecordsDao.MAX_PROCESS_QUERY_PAGES})")
        assertThat(pageCalls).isEqualTo(CancelActivityRecordsDao.MAX_PROCESS_QUERY_PAGES)
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `fails closed without side effects when BPMN process query returns empty page with hasMore true`() {
        val matchingProc = EntityRef.valueOf("eproc/bpmn-proc@match-page-0")

        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))

        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenAnswer { invocation ->
                val query = invocation.getArgument<RecordsQuery>(0)
                if (query.page.skipCount == 0) {
                    RecsQueryRes(
                        listOf(
                            CancelActivityRecordsDao.BpmnProcessInfo(
                                id = matchingProc,
                                processDefinitionKey = "ecos-activity-process",
                                documentRef = ACTIVITY_REF
                            )
                        )
                    ).apply { setHasMore(true) }
                } else {
                    RecsQueryRes<CancelActivityRecordsDao.BpmnProcessInfo>(emptyList()).apply { setHasMore(true) }
                }
            }

        val ex = assertThrows<IllegalStateException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                dao.mutate(dto())
            }
        }

        assertThat(ex.message)
            .contains("Incomplete BPMN process query")
            .contains("empty page returned with hasMore=true")
            .contains("skipCount=1")
        verify(recordsService, never()).mutate(any<EntityRef>(), any<Map<String, Any?>>())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `succeeds at exact max page boundary when final page returns hasMore false`() {
        val firstProc = EntityRef.valueOf("eproc/bpmn-proc@match-first")
        val lastProc = EntityRef.valueOf("eproc/bpmn-proc@match-last")
        val otherProc = EntityRef.valueOf("eproc/bpmn-proc@other-proc")

        whenever(recordsService.getAtts(ACTIVITY_REF, EXPECTED_META_ATTS))
            .thenReturn(metaAtts(status = ActivityStatus.PLANNED.id))

        var pageCalls = 0
        whenever(recordsService.query(any<RecordsQuery>(), eq(CancelActivityRecordsDao.BpmnProcessInfo::class.java)))
            .thenAnswer {
                val pageIdx = pageCalls++
                val isLastPage = pageIdx == CancelActivityRecordsDao.MAX_PROCESS_QUERY_PAGES - 1
                val item = when {
                    pageIdx == 0 -> CancelActivityRecordsDao.BpmnProcessInfo(
                        id = firstProc,
                        processDefinitionKey = "ecos-activity-process",
                        documentRef = ACTIVITY_REF
                    )
                    isLastPage -> CancelActivityRecordsDao.BpmnProcessInfo(
                        id = lastProc,
                        processDefinitionKey = "ecos-activity-process",
                        businessKey = ACTIVITY_REF.toString()
                    )
                    else -> CancelActivityRecordsDao.BpmnProcessInfo(
                        id = otherProc,
                        processDefinitionKey = "other-process",
                        documentRef = ACTIVITY_REF
                    )
                }
                RecsQueryRes(listOf(item)).apply { setHasMore(!isLastPage) }
            }

        AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            dao.mutate(dto())
        }

        assertThat(pageCalls).isEqualTo(CancelActivityRecordsDao.MAX_PROCESS_QUERY_PAGES)
        verify(recordsService, times(1)).mutate(
            firstProc,
            mapOf(
                "action" to "DELETE",
                "skipCustomListener" to false,
                "skipIoMapping" to false
            )
        )
        verify(recordsService, times(1)).mutate(
            lastProc,
            mapOf(
                "action" to "DELETE",
                "skipCustomListener" to false,
                "skipIoMapping" to false
            )
        )
        verify(recordsService, never()).mutate(eq(otherProc), any<Map<String, Any?>>())
        verify(recordsService, times(1)).mutate(
            ACTIVITY_REF,
            mapOf(StatusConstants.ATT_STATUS to ActivityStatus.CANCELED.id)
        )
        verify(notificationService, times(1)).send(any())
    }
}
