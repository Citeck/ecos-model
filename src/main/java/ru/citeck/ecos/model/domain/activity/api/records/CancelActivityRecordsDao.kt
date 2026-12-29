package ru.citeck.ecos.model.domain.activity.api.records

import io.github.oshai.kotlinlogging.KotlinLogging
import net.fortuna.ical4j.model.property.Method
import org.springframework.stereotype.Component
import ru.citeck.ecos.commons.utils.DurationStrUtils
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.model.domain.activity.config.ActivityConfiguration
import ru.citeck.ecos.model.domain.activity.config.ActivityStatus
import ru.citeck.ecos.model.lib.status.constants.StatusConstants
import ru.citeck.ecos.notifications.lib.Notification
import ru.citeck.ecos.notifications.lib.NotificationType
import ru.citeck.ecos.notifications.lib.icalendar.CalendarEvent
import ru.citeck.ecos.notifications.lib.service.NotificationService
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records3.record.atts.schema.annotation.AttName
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.mutate.ValueMutateDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.QueryPage
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import java.time.Instant

@Component
class CancelActivityRecordsDao(
    private val notificationService: NotificationService
) : AbstractRecordsDao(),
    ValueMutateDao<CancelActivityRecordsDao.ActivityDto> {

    companion object {
        const val ID = "cancel-activity"
        internal val CANCELLABLE_STATUSES = setOf(
            ActivityStatus.PLANNED.id,
            ActivityStatus.EXPIRED.id
        )
        private val SOURCE_ID =
            "${AppName.EMODEL}${EntityRef.APP_NAME_DELIMITER}${ActivityConfiguration.ACTIVITY_DAO_ID}"
        private const val PROCESS_SOURCE_ID = "eproc/bpmn-proc"
        private const val PROCESS_DEFINITION_KEY = "ecos-activity-process"
        private const val PROCESS_QUERY_PAGE_SIZE = 100
        internal const val MAX_PROCESS_QUERY_PAGES = 100
        private const val NOTIFICATION_ATTACHMENTS = "_attachments"

        private val log = KotlinLogging.logger {}
        private val notificationTemplate = EntityRef.create(
            AppName.NOTIFICATIONS,
            "template",
            "activity-calendar-event-cancel-notification"
        )
    }

    override fun getId(): String {
        return ID
    }

    override fun mutate(value: ActivityDto): Any? {
        val record = value.recordRef
        val sourceId = "${record.getAppName()}${EntityRef.APP_NAME_DELIMITER}${record.getSourceId()}"
        if (record.isEmpty() || record.getLocalId().isBlank() || SOURCE_ID != sourceId) {
            throw IllegalArgumentException("Action not supported for $record")
        }

        val activityMeta = recordsService.getAtts(
            record,
            mapOf(
                "notExists" to "${RecordConstants.ATT_NOT_EXISTS}?bool!false",
                "hasWrite" to "permissions._has.Write?bool!false",
                "isPlannedActivity" to "_type.isSubTypeOf.planned-activity?bool!false",
                "status" to "${StatusConstants.ATT_STATUS}?str"
            )
        )

        val notExists = activityMeta.getAtt("notExists").asBoolean()
        if (notExists) {
            error("Permission denied: activity $record does not exist or is not accessible")
        }
        val hasWrite = activityMeta.getAtt("hasWrite").asBoolean()
        if (!AuthContext.isRunAsSystem() && !hasWrite) {
            error("Permission denied: current user cannot cancel activity $record")
        }
        val isPlannedActivity = activityMeta.getAtt("isPlannedActivity").asBoolean()
        if (!isPlannedActivity) {
            throw IllegalArgumentException("Only planned activities can be canceled: $record")
        }
        val status = activityMeta.getAtt("status").asText()
        if (status == ActivityStatus.CANCELED.id) {
            log.debug { "Activity $record is already canceled, skipping cancellation" }
            return ""
        }
        if (status !in CANCELLABLE_STATUSES) {
            error("Activity $record cannot be canceled in status '$status'")
        }

        log.debug { "Start cancellation activity $record" }
        deleteActiveProcess(record)
        updateStatus(record)
        sendNotification(value)
        log.debug { "Canceled activity $record" }
        return ""
    }

    private fun deleteActiveProcess(activity: EntityRef) {
        AuthContext.runAsSystem {
            val matchingProcessRefs = LinkedHashSet<EntityRef>()
            var skipCount = 0
            var pagesRead = 0
            var hasMorePages = false

            while (pagesRead < MAX_PROCESS_QUERY_PAGES) {
                val queryRes = recordsService.query(
                    RecordsQuery.create()
                        .withSourceId(PROCESS_SOURCE_ID)
                        .withLanguage(PredicateService.LANGUAGE_PREDICATE)
                        .withQuery(Predicates.eq("document", activity))
                        .withPage(
                            QueryPage.create()
                                .withMaxItems(PROCESS_QUERY_PAGE_SIZE)
                                .withSkipCount(skipCount)
                                .build()
                        )
                        .build(),
                    BpmnProcessInfo::class.java
                )

                val pageRecords = queryRes.getRecords()
                if (queryRes.getHasMore() && pageRecords.isEmpty()) {
                    error(
                        "Incomplete BPMN process query for activity $activity: " +
                            "empty page returned with hasMore=true at skipCount=$skipCount"
                    )
                }

                for (info in pageRecords) {
                    if (matchesActivityProcess(info, activity)) {
                        matchingProcessRefs.add(info.id)
                    }
                }

                pagesRead++
                if (!queryRes.getHasMore()) {
                    hasMorePages = false
                    break
                }
                hasMorePages = true
                skipCount += pageRecords.size
            }

            if (hasMorePages) {
                error(
                    "Incomplete BPMN process query for activity $activity: " +
                        "exceeded max page limit ($MAX_PROCESS_QUERY_PAGES)"
                )
            }

            for (processRef in matchingProcessRefs) {
                recordsService.mutate(
                    processRef,
                    mapOf(
                        "action" to "DELETE",
                        "skipCustomListener" to false,
                        "skipIoMapping" to false
                    )
                )
                log.debug { "Successful delete process $processRef" }
            }
        }
    }

    private fun matchesActivityProcess(info: BpmnProcessInfo, activity: EntityRef): Boolean {
        if (info.id.isEmpty() || info.processDefinitionKey != PROCESS_DEFINITION_KEY) {
            return false
        }
        if (info.documentRef == activity) {
            return true
        }
        val businessKey = info.businessKey
        return !businessKey.isNullOrBlank() && EntityRef.valueOf(businessKey) == activity
    }

    private fun sendNotification(activity: ActivityDto) {
        if (activity.calendarEventSummary == null ||
            activity.activityDate == null ||
            activity.calendarEventUid == null
        ) {
            return
        }
        val eventBuilder = CalendarEvent.Builder(activity.calendarEventSummary, activity.activityDate)
            .uid(activity.calendarEventUid)

        activity.calendarEventSequence?.let {
            val sequence = it + 1
            eventBuilder.sequence(sequence)
        }
        activity.description?.let {
            eventBuilder.description(it)
        }
        activity.duration?.let {
            val durationInMillis = DurationStrUtils.parseDurationToMillis(activity.duration)
            eventBuilder.durationInMillis(durationInMillis)
        }
        activity.organizerEmail?.let {
            eventBuilder.organizer(activity.organizerEmail)
        }

        val recipients = mutableSetOf<String>()
        recipients.addAll(activity.participantsEmails)
        activity.responsibleEmail?.let {
            recipients.add(it)
        }

        val canceledCalendarEvent = eventBuilder
            .attendees(recipients)
            .method(Method.CANCEL)
            .build()
        val canceledCalendarEventAttach = canceledCalendarEvent.createAttachment()
        val additionalMeta = mapOf(
            NOTIFICATION_ATTACHMENTS to canceledCalendarEventAttach
        )

        notificationService.send(
            Notification.Builder()
                .recipients(recipients)
                .record(activity.recordRef)
                .notificationType(NotificationType.EMAIL_NOTIFICATION)
                .templateRef(notificationTemplate)
                .additionalMeta(additionalMeta)
                .build()
        )
    }

    private fun updateStatus(activity: EntityRef) {
        recordsService.mutate(
            activity,
            mapOf(
                StatusConstants.ATT_STATUS to ActivityStatus.CANCELED.id
            )
        )
    }

    data class BpmnProcessInfo(
        @AttName("?id")
        val id: EntityRef = EntityRef.EMPTY,
        @AttName("processDefinitionKey?str")
        val processDefinitionKey: String? = null,
        @AttName("businessKey?str")
        val businessKey: String? = null,
        @AttName("documentRef?id")
        val documentRef: EntityRef? = null
    )

    data class ActivityDto(
        val recordRef: EntityRef = EntityRef.EMPTY,
        val responsibleEmail: String?,
        val participantsEmails: List<String> = emptyList(),
        val organizerEmail: String?,
        val activityDate: Instant?,
        val duration: String?,
        val description: String?,
        val calendarEventSummary: String?,
        val calendarEventUid: String?,
        val calendarEventSequence: Int?
    )
}
