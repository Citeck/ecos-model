package ru.citeck.ecos.model.domain.activity.api.records

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import ru.citeck.ecos.commons.data.ObjectData
import ru.citeck.ecos.commons.exception.I18nRuntimeException
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.model.domain.activity.config.ActivityConfiguration
import ru.citeck.ecos.model.domain.activity.config.ActivityStatus
import ru.citeck.ecos.model.domain.comments.api.records.COMMENT_DAO_ID
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.RecordsServiceFactory
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.dao.delete.DelStatus
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef

class ActivityRecordsProxyDeleteTest {

    companion object {
        private const val REGULAR_USER = "regular-user"
        private const val CANCEL_DAO_REF = "emodel/cancel-activity@"
    }

    private lateinit var recordsService: RecordsService
    private lateinit var proxy: ActivityRecordsProxy

    @BeforeEach
    fun setUp() {
        recordsService = mock()
        val mockedRecordsService = recordsService
        val factory = object : RecordsServiceFactory() {
            override fun createRecordsService(): RecordsService = mockedRecordsService
        }

        proxy = ActivityRecordsProxy()
        proxy.setRecordsServiceFactory(factory)
    }

    private fun activityRef(id: String): EntityRef {
        return EntityRef.create(AppName.EMODEL, ActivityConfiguration.ACTIVITY_DAO_ID, id)
    }

    private fun repoRef(id: String): EntityRef {
        return EntityRef.create(ActivityConfiguration.ACTIVITY_REPO_DAO_ID, id)
    }

    private fun commentRef(id: String): EntityRef {
        return EntityRef.create(AppName.EMODEL, COMMENT_DAO_ID, id)
    }

    private fun stubCancelAtts(ref: EntityRef) {
        val atts = RecordAtts(ref)
        atts["recordRef"] = ref.toString()
        whenever(recordsService.getAtts(eq(ref), any<Map<String, String>>())).thenReturn(atts)
    }

    @Test
    fun `empty recordIds returns empty list without touching recordsService`() {
        val result = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            proxy.delete(emptyList())
        }

        assertThat(result).isEmpty()
        verifyNoInteractions(recordsService)
    }

    @Test
    fun `skips cancelActivity for canceled, completed and non-planned activities`() {
        val ids = listOf("canceled-1", "completed-1", "non-planned-1")
        val refs = ids.map { activityRef(it) }

        whenever(recordsService.getAtts(refs, ActivityRecordsProxy.ActivityData::class.java)).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.CANCELED.id
                ),
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.COMPLETED.id
                ),
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = false,
                    status = ActivityStatus.PLANNED.id
                )
            )
        )
        whenever(recordsService.delete(ids.map { repoRef(it) }))
            .thenReturn(listOf(DelStatus.OK, DelStatus.OK, DelStatus.OK))

        val statuses = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            proxy.delete(ids)
        }

        assertThat(statuses).containsExactly(DelStatus.OK, DelStatus.OK, DelStatus.OK)
        verify(recordsService, never()).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
        verify(recordsService).delete(ids.map { repoRef(it) })
    }

    @Test
    fun `denies unauthorized single activity before any cancelActivity or delete`() {
        val ref = activityRef("unauth-1")
        whenever(recordsService.getAtts(listOf(ref), ActivityRecordsProxy.ActivityData::class.java)).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = false,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                )
            )
        )

        val ex = assertThrows<I18nRuntimeException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                proxy.delete(listOf("unauth-1"))
            }
        }

        assertThat(ex.messageKey).isEqualTo("ecos-data.permission-denied.delete")
        assertThat(ex.messageArgs["recordRef"]).isEqualTo(ref)
        verify(recordsService, never()).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
        verify(recordsService, never()).delete(any<List<EntityRef>>())
    }

    @Test
    fun `denies mixed batch with unauthorized activity before cancelling writable planned activity`() {
        val writableRef = activityRef("writable-planned")
        val unauthorizedRef = activityRef("foreign-planned")

        whenever(
            recordsService.getAtts(listOf(writableRef, unauthorizedRef), ActivityRecordsProxy.ActivityData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                ),
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = false,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                )
            )
        )

        val ex = assertThrows<I18nRuntimeException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                proxy.delete(listOf("writable-planned", "foreign-planned"))
            }
        }

        assertThat(ex.messageKey).isEqualTo("ecos-data.permission-denied.delete")
        assertThat(ex.messageArgs["recordRef"]).isEqualTo(unauthorizedRef)
        verify(recordsService, never()).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
        verify(recordsService, never()).delete(any<List<EntityRef>>())
    }

    @Test
    fun `denies mixed batch with unauthorized comment before cancelling writable planned activity`() {
        val writableRef = activityRef("writable-planned")
        val foreignCommentRef = commentRef("foreign-comment")

        whenever(
            recordsService.getAtts(listOf(writableRef), ActivityRecordsProxy.ActivityData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                )
            )
        )
        whenever(
            recordsService.getAtts(listOf(foreignCommentRef), ActivityRecordsProxy.CommentDeleteData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.CommentDeleteData(
                    notExists = false,
                    hasWrite = false
                )
            )
        )

        val ex = assertThrows<I18nRuntimeException> {
            AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
                proxy.delete(listOf("writable-planned", "comment\$foreign-comment"))
            }
        }

        assertThat(ex.messageKey).isEqualTo("ecos-data.permission-denied.delete")
        assertThat(ex.messageArgs["recordRef"]).isEqualTo(foreignCommentRef)
        verify(recordsService, never()).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
        verify(recordsService, never()).delete(any<List<EntityRef>>())
    }

    @Test
    fun `deduplicates cancelActivity for duplicate activity IDs and preserves status count`() {
        val plannedRef = activityRef("dup-1")
        stubCancelAtts(plannedRef)

        whenever(
            recordsService.getAtts(listOf(plannedRef), ActivityRecordsProxy.ActivityData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                )
            )
        )
        whenever(recordsService.delete(listOf(repoRef("dup-1"), repoRef("dup-1"))))
            .thenReturn(listOf(DelStatus.OK, DelStatus.OK))

        val statuses = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            proxy.delete(listOf("dup-1", "dup-1"))
        }

        assertThat(statuses).containsExactly(DelStatus.OK, DelStatus.OK)
        verify(recordsService, times(1)).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
        verify(recordsService, times(1)).delete(listOf(repoRef("dup-1"), repoRef("dup-1")))
    }

    @Test
    fun `preserves exact positional DelStatus order across interleaved comments and activities`() {
        val plannedRef = activityRef("act-planned")
        val completedRef = activityRef("act-completed")
        val c1Ref = commentRef("c1")
        val c2Ref = commentRef("c2")
        stubCancelAtts(plannedRef)

        whenever(
            recordsService.getAtts(listOf(plannedRef, completedRef), ActivityRecordsProxy.ActivityData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.EXPIRED.id
                ),
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = true,
                    isPlannedActivity = true,
                    status = ActivityStatus.COMPLETED.id
                )
            )
        )
        whenever(
            recordsService.getAtts(listOf(c1Ref, c2Ref), ActivityRecordsProxy.CommentDeleteData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.CommentDeleteData(notExists = false, hasWrite = true),
                ActivityRecordsProxy.CommentDeleteData(notExists = false, hasWrite = true)
            )
        )
        whenever(recordsService.delete(listOf(repoRef("act-planned"), repoRef("act-completed"))))
            .thenReturn(listOf(DelStatus.OK, DelStatus.PROTECTED))
        whenever(recordsService.delete(listOf(c1Ref, c2Ref)))
            .thenReturn(listOf(DelStatus.ERROR, DelStatus.OK))

        val statuses = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            proxy.delete(listOf("comment\$c1", "act-planned", "comment\$c2", "act-completed"))
        }

        assertThat(statuses).containsExactly(
            DelStatus.ERROR,
            DelStatus.OK,
            DelStatus.OK,
            DelStatus.PROTECTED
        )
        verify(recordsService, times(1)).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
    }

    @Test
    fun `comment-only batch delegates directly without loading activity data`() {
        val c1Ref = commentRef("c1")
        whenever(recordsService.delete(listOf(c1Ref))).thenReturn(listOf(DelStatus.OK))

        val statuses = AuthContext.runAs(REGULAR_USER, listOf(AuthRole.USER)) {
            proxy.delete(listOf("comment\$c1"))
        }

        assertThat(statuses).containsExactly(DelStatus.OK)
        verify(recordsService, never()).getAtts(any<List<EntityRef>>(), eq(ActivityRecordsProxy.ActivityData::class.java))
        verify(recordsService).delete(listOf(c1Ref))
    }

    @Test
    fun `system context bypasses write check and cancels only existing cancellable planned activities`() {
        val plannedRef = activityRef("sys-planned")
        val missingRef = activityRef("sys-missing")
        stubCancelAtts(plannedRef)

        whenever(
            recordsService.getAtts(listOf(plannedRef, missingRef), ActivityRecordsProxy.ActivityData::class.java)
        ).thenReturn(
            listOf(
                ActivityRecordsProxy.ActivityData(
                    notExists = false,
                    hasWrite = false,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                ),
                ActivityRecordsProxy.ActivityData(
                    notExists = true,
                    hasWrite = false,
                    isPlannedActivity = true,
                    status = ActivityStatus.PLANNED.id
                )
            )
        )
        whenever(recordsService.delete(listOf(repoRef("sys-planned"), repoRef("sys-missing"))))
            .thenReturn(listOf(DelStatus.OK, DelStatus.OK))

        val statuses = AuthContext.runAsSystem {
            proxy.delete(listOf("sys-planned", "sys-missing"))
        }

        assertThat(statuses).containsExactly(DelStatus.OK, DelStatus.OK)
        verify(recordsService, times(1)).mutate(eq(CANCEL_DAO_REF), any<ObjectData>())
        verify(recordsService).delete(listOf(repoRef("sys-planned"), repoRef("sys-missing")))
    }
}
