package ru.citeck.ecos.model.domain.comments

import org.assertj.core.api.Assertions.assertThat
import org.jsoup.Jsoup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.events2.EventsService
import ru.citeck.ecos.model.AuthoritiesHelper
import ru.citeck.ecos.model.EcosModelApp
import ru.citeck.ecos.model.TestNotificationService
import ru.citeck.ecos.model.domain.comments.api.records.COMMENT_DAO_ID
import ru.citeck.ecos.model.domain.comments.api.records.COMMENT_REPO_DAO_ID
import ru.citeck.ecos.model.domain.comments.config.CommentsMentionListener
import ru.citeck.ecos.model.domain.comments.event.CommentCreateEvent
import ru.citeck.ecos.model.domain.comments.event.CommentUpdateEvent
import ru.citeck.ecos.model.lib.authorities.AuthorityType
import ru.citeck.ecos.notifications.lib.service.NotificationService
import ru.citeck.ecos.records2.RecordConstants
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.value.AttValue
import ru.citeck.ecos.records3.record.atts.value.impl.AttValueDelegate
import ru.citeck.ecos.records3.record.dao.impl.mem.InMemDataRecordsDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

@ExtendWith(EcosSpringExtension::class)
@SpringBootTest(classes = [EcosModelApp::class])
class CommentsSanitizationIntegrationTest {

    @Autowired
    private lateinit var records: RecordsService

    @Autowired
    private lateinit var eventsService: EventsService

    @Autowired
    private lateinit var notificationService: NotificationService

    @Autowired
    private lateinit var authoritiesHelper: AuthoritiesHelper

    private val parentsSource = "comment-sanitization-parent-" + UUID.randomUUID()
    private val parents = object : InMemDataRecordsDao(parentsSource) {
        override fun getRecordAtts(recordId: String): Any? {
            val base = super.getRecordAtts(recordId) as? AttValue ?: return null
            return object : AttValueDelegate(base) {
                override fun getAtt(name: String): Any? {
                    if (name == RecordConstants.ATT_NOT_EXISTS) {
                        return false
                    }
                    if (name != "permissions") {
                        return super.getAtt(name)
                    }
                    return object : AttValue {
                        override fun has(name: String): Boolean = name == "Read"
                    }
                }
            }
        }
    }

    private lateinit var parentRef: EntityRef
    private val createdRefs = mutableListOf<EntityRef>()

    private val notificationTestImpl: TestNotificationService.NotificationServiceTestImpl
        get() = notificationService as TestNotificationService.NotificationServiceTestImpl

    @BeforeEach
    fun setUp() {
        records.register(parents)
        parentRef = records.create(parentsSource, mapOf("name" to "Comment parent"))
        notificationTestImpl.cleanNotificationStorage()
    }

    @AfterEach
    fun cleanUp() {
        AuthContext.runAsSystem {
            records.delete(commentsFor(parentRef))
            createdRefs.forEach { ref ->
                runCatching { records.delete(ref) }
            }
            createdRefs.clear()
        }
        records.unregister(parentsSource)
        notificationTestImpl.cleanNotificationStorage()
    }

    @Test
    fun `create read update and re-save preserve escaped HTML and real formatting idempotently`() {
        val createEvents = mutableListOf<CommentCreateEvent>()
        val updateEvents = mutableListOf<CommentUpdateEvent>()
        val createListener = eventsService.addListener<CommentCreateEvent> {
            withEventType(CommentCreateEvent.TYPE)
            withDataClass(CommentCreateEvent::class.java)
            withAction { event ->
                if (event.record == parentRef) {
                    createEvents.add(event)
                }
            }
        }
        val updateListener = eventsService.addListener<CommentUpdateEvent> {
            withEventType(CommentUpdateEvent.TYPE)
            withDataClass(CommentUpdateEvent::class.java)
            withAction { event ->
                if (event.record == parentRef) {
                    updateEvents.add(event)
                }
            }
        }

        try {
            val initialHtml = "<p><strong>Snippet:</strong> " +
                "&lt;img src=\"https://evil.example/pixel.png\"&gt; " +
                "&lt;a href=\"https://evil.example\"&gt;fake&lt;/a&gt; " +
                "&#60;img src=\"https://evil.example/num.png\"&#62; " +
                "&amp;lt;img src=\"https://evil.example/dbl.png\"&amp;gt; " +
                "a &lt; b &amp;&amp; c &gt; d " +
                "<a href=\"https://example.com/real\">real link</a> " +
                "<a type=\"lexical-file-node\" href=\"/v2/dashboard?recordRef=emodel/attachment@doc1\" " +
                "data-file-size=\"42\" data-file-record-id=\"emodel/attachment@doc1\" data-file-name=\"spec.pdf\">spec.pdf</a>" +
                "</p>"

            val commentRef = asUser {
                records.create(
                    COMMENT_DAO_ID,
                    mapOf("record" to parentRef, "text" to initialHtml)
                )
            }

            val savedText = asUser { records.getAtt(commentRef, "text").asText() }
            val savedDoc = Jsoup.parseBodyFragment(savedText)

            assertThat(savedDoc.select("img")).isEmpty()
            assertThat(savedDoc.select("strong")).hasSize(1)
            assertThat(savedDoc.select("a")).hasSize(2)
            assertThat(savedDoc.select("a[href=https://example.com/real]")).hasSize(1)
            val fileNode = savedDoc.selectFirst("a[type=lexical-file-node]")
            assertThat(fileNode).isNotNull
            assertThat(fileNode!!.attr("data-file-record-id")).isEqualTo("emodel/attachment@doc1")
            assertThat(fileNode.attr("data-file-name")).isEqualTo("spec.pdf")
            assertThat(fileNode.attr("data-file-size")).isEqualTo("42")

            assertThat(savedDoc.text()).contains("<img src=\"https://evil.example/pixel.png\">")
            assertThat(savedDoc.text()).contains("<a href=\"https://evil.example\">fake</a>")
            assertThat(savedDoc.text()).contains("<img src=\"https://evil.example/num.png\">")
            assertThat(savedDoc.text()).contains("&lt;img src=\"https://evil.example/dbl.png\"&gt;")
            assertThat(savedDoc.text()).contains("a < b && c > d")

            assertThat(createEvents).hasSize(1)
            assertThat(Jsoup.parseBodyFragment(createEvents[0].text ?: "").select("img")).isEmpty()
            assertThat(createEvents[0].text).contains("&lt;img")

            // Edit and re-save with the read-back HTML plus an XSS attempt: must be idempotent for escaped text and strip XSS.
            asUser {
                records.mutateAtt(commentRef, "text", savedText)
            }
            val resavedText = asUser { records.getAtt(commentRef, "text").asText() }
            assertThat(resavedText).isEqualTo(savedText)

            val updatedHtml = savedText +
                "<p>&lt;a href=\"https://evil.example/v2\"&gt;v2&lt;/a&gt; " +
                "<a href=\"&#106;avascript:alert(1)\">xss</a></p>"
            asUser {
                records.mutateAtt(commentRef, "text", updatedHtml)
            }
            val afterUpdate = asUser { records.getAtt(commentRef, "text").asText() }
            val updatedDoc = Jsoup.parseBodyFragment(afterUpdate)

            assertThat(updatedDoc.select("img")).isEmpty()
            assertThat(updatedDoc.select("a[href*=javascript]")).isEmpty()
            assertThat(updatedDoc.text()).contains("<a href=\"https://evil.example/v2\">v2</a>")
            assertThat(updatedDoc.text()).contains("<img src=\"https://evil.example/pixel.png\">")
            assertThat(updateEvents).isNotEmpty
            assertThat(Jsoup.parseBodyFragment(updateEvents.last().textAfter ?: "").select("img")).isEmpty()
        } finally {
            createListener.remove()
            updateListener.remove()
        }
    }

    @Test
    fun `temp file conversion processes only real gateway img and preserves escaped temp file example`() {
        val realTempFile = AuthContext.runAsSystem {
            records.create(
                "temp-file",
                mapOf("name" to "real-inline-image.png")
            )
        }.also { createdRefs.add(it) }

        val escapedTempId = UUID.randomUUID().toString()
        val realEncodedRef = URLEncoder.encode(realTempFile.withoutAppName().toString(), StandardCharsets.UTF_8)
        val escapedEncodedRef = URLEncoder.encode("temp-file@$escapedTempId", StandardCharsets.UTF_8)

        val commentHtml = "<p>" +
            "<img class=\"PlaygroundEditorTheme__image editor-image\" " +
            "src=\"/gateway/emodel/api/ecos/webapp/content?ref=$realEncodedRef&amp;att=content&amp;v=1\" alt=\"inline\">" +
            " example: &lt;img src=\"/gateway/emodel/api/ecos/webapp/content?ref=$escapedEncodedRef&amp;att=content\"&gt;" +
            "</p>"

        val commentRef = AuthContext.runAsSystem {
            records.create(
                COMMENT_DAO_ID,
                mapOf("record" to parentRef, "text" to commentHtml)
            )
        }

        val savedText = AuthContext.runAsSystem { records.getAtt(commentRef, "text").asText() }
        val doc = Jsoup.parseBodyFragment(savedText)

        val imgs = doc.select("img")
        assertThat(imgs).hasSize(1)
        val realSrc = imgs[0].attr("src")
        assertThat(realSrc).startsWith("/gateway/emodel/api/ecos/webapp/content?ref=attachment@")
        assertThat(realSrc).contains("&att=content&v=1")
        assertThat(realSrc).doesNotContain("temp-file")
        assertThat(savedText).contains("&amp;att=content&amp;v=1")
        assertThat(savedText).doesNotContain("&amp;amp;")

        // Track the created attachment for cleanup.
        val attachmentId = realSrc.substringAfter("ref=").substringBefore("&")
        createdRefs.add(EntityRef.valueOf("emodel/$attachmentId"))

        // Escaped temp-file example must remain untouched plain text and must not have been rewritten to attachment@.
        assertThat(doc.text()).contains(
            "<img src=\"/gateway/emodel/api/ecos/webapp/content?ref=$escapedEncodedRef&att=content\">"
        )
        assertThat(savedText).contains(escapedEncodedRef)
    }

    @Test
    fun `escaped mention does not trigger mention event or notification while real mention does`() {
        val targetUserId = "comment-mention-" + UUID.randomUUID().toString().substring(0, 8)
        val targetEmail = "$targetUserId@example.com"
        val targetPersonRef = AuthContext.runAsSystem {
            authoritiesHelper.createPerson(
                targetUserId,
                "email" to targetEmail
            )
        }.also { createdRefs.add(it) }

        val mentionEvents = mutableListOf<CommentsMentionListener.UserIsMentionedInCommentEvent>()
        val mentionListener = eventsService.addListener<CommentsMentionListener.UserIsMentionedInCommentEvent> {
            withEventType(CommentsMentionListener.UserIsMentionedInCommentEvent.TYPE)
            withDataClass(CommentsMentionListener.UserIsMentionedInCommentEvent::class.java)
            withAction { event ->
                if (event.record == parentRef) {
                    mentionEvents.add(event)
                }
            }
        }

        try {
            val escapedMentionHtml =
                "<p>Example: &lt;span data-mention=\"$targetUserId\"&gt;@$targetUserId&lt;/span&gt;</p>"

            val commentRef = asUser {
                records.create(
                    COMMENT_DAO_ID,
                    mapOf("record" to parentRef, "text" to escapedMentionHtml)
                )
            }

            val savedEscaped = asUser { records.getAtt(commentRef, "text").asText() }
            val escapedDoc = Jsoup.parseBodyFragment(savedEscaped)
            assertThat(escapedDoc.select("span[data-mention]")).isEmpty()
            assertThat(escapedDoc.text()).contains("<span data-mention=\"$targetUserId\">@$targetUserId</span>")
            assertThat(mentionEvents).isEmpty()
            assertThat(notificationTestImpl.getNotifications().filter { targetEmail in it.recipients }).isEmpty()

            // Updating the comment with a real mention must preserve span[data-mention] and trigger event + email notification.
            val realMentionHtml = "<p>Hello <span data-mention=\"$targetUserId\">@$targetUserId</span> " +
                "and literal &lt;span data-mention=\"otherUser\"&gt;@otherUser&lt;/span&gt;</p>"
            asUser {
                records.mutateAtt(commentRef, "text", realMentionHtml)
            }

            val savedReal = asUser { records.getAtt(commentRef, "text").asText() }
            val realDoc = Jsoup.parseBodyFragment(savedReal)
            assertThat(realDoc.select("span[data-mention]")).hasSize(1)
            assertThat(realDoc.selectFirst("span[data-mention]")!!.attr("data-mention")).isEqualTo(targetUserId)

            assertThat(mentionEvents).hasSize(1)
            assertThat(mentionEvents[0].user).isEqualTo(AuthorityType.PERSON.getRef(targetUserId))
            assertThat(mentionEvents[0].user).isEqualTo(targetPersonRef)

            val sentToTarget = notificationTestImpl.getNotifications().filter { targetEmail in it.recipients }
            assertThat(sentToTarget).hasSize(1)
        } finally {
            mentionListener.remove()
        }
    }

    private fun commentsFor(parent: EntityRef): List<EntityRef> = AuthContext.runAsSystem {
        records.query(
            RecordsQuery.create {
                withSourceId(COMMENT_REPO_DAO_ID)
                withLanguage(PredicateService.LANGUAGE_PREDICATE)
                withQuery(Predicates.eq("record", parent))
                withMaxItems(100)
            }
        ).getRecords()
    }

    private fun <T> asUser(action: () -> T): T = AuthContext.runAs("commentSanitizeUser", listOf(AuthRole.USER), action)
}
