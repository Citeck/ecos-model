package ru.citeck.ecos.model.domain.comments

import org.assertj.core.api.Assertions.assertThat
import ru.citeck.ecos.model.domain.comments.api.extractor.CommentExtractor
import ru.citeck.ecos.model.domain.comments.api.validator.CommentValidator
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.api.entity.toEntityRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommentExtractorTest {

    companion object {
        private val extractor = CommentExtractor()

        private val JSON_STRING_IN_COMMENT = "{\"type\":\"lexical-file-node\",\"size\": 19932,\"name\":\"test.png\"," +
            "\"fileRecordId\":\"emodel/attachment@test\"}{\"type\":\"lexical-file-node\",\"size\":19932," +
            "\"name\":\"test-2.png\",\"fileRecordId\":\"emodel/attachment@test-2\"}"

        private val COMMENT_EVENT_TEXT = "test-attachment$JSON_STRING_IN_COMMENT"

        private const val LEXICAL_TEXT_WITH_IMAGES = """
            <p class="PlaygroundEditorTheme__paragraph" dir="ltr">
            <span class="LEd__embedBlock" style="white-space: pre-wrap;">text</span><img
        class="PlaygroundEditorTheme__image editor-image"
        src="/gateway/emodel/api/ecos/webapp/content?ref=temp-file%4031ca7535-9b3d-4fa9-9556-ea101925abb0&amp;att=content"
        alt="image.png" width="inherit" height="inherit"></p><p class="PlaygroundEditorTheme__paragraph" dir="ltr"><span
        class="LEd__embedBlock" style="white-space: pre-wrap;">фвцфц</span></p><p
        class="PlaygroundEditorTheme__paragraph"><br></p><p class="PlaygroundEditorTheme__paragraph"><br></p><p
        class="PlaygroundEditorTheme__paragraph" dir="ltr"><span class="LEd__embedBlock" style="white-space: pre-wrap;">text</span>
</p><p class="PlaygroundEditorTheme__paragraph" dir="ltr"><br><span class="LEd__embedBlock"
                                                                    style="white-space: pre-wrap;">text</span></p><p
        class="PlaygroundEditorTheme__paragraph" dir="ltr">
        <p class="PlaygroundEditorTheme__paragraph"><a
        href="/gateway/emodel/api/ecos/webapp/content?ref=emodel/temp-file@c5a75903-d886-4c88-ae1b-9ac6ce1b4385"
        style="">Screenshot_6.png</a></p>
        <span class="LEd__embedBlock" style="white-space: pre-wrap;">text</span>
</p><p class="PlaygroundEditorTheme__paragraph" dir="ltr"><span class="LEd__embedBlock" style="white-space: pre-wrap;">text</span>
</p><p class="PlaygroundEditorTheme__paragraph" dir="ltr"><span class="LEd__embedBlock" style="white-space: pre-wrap;">text</span>
</p><p class="PlaygroundEditorTheme__paragraph">
<img class="PlaygroundEditorTheme__image editor-image"
                                                     src="/gateway/emodel/api/ecos/webapp/content?ref=temp-file%401c00dce5-b34d-4cb5-8706-f6393a9ff822&amp;att=content"
                                                     alt="image.png" width="inherit" height="inherit">
                                                     </p><p
        class="PlaygroundEditorTheme__paragraph" dir="ltr"><br></p>
        """
    }

    private val jsonStrings = extractor.extractJsonStrings(COMMENT_EVENT_TEXT)

    @Test
    fun extractJsonStrings() {
        assertTrue(
            jsonStrings.containsAll(
                JSON_STRING_IN_COMMENT.replace("}{", "}, {").split(", ")
            )
        )
    }

    @Test
    fun extractAttachmentsEntityRefs() {
        val attachmentsRefs = extractor.extractAttachmentsRefs(jsonStrings)

        assertTrue(
            attachmentsRefs.containsAll(
                listOf("emodel/attachment@test", "emodel/attachment@test-2").map { it.toEntityRef() }
            )
        )

        val attachmentsRefs2 = extractor.extractAttachRefsFromText(LEXICAL_TEXT_WITH_IMAGES)

        assertThat(attachmentsRefs2).containsAllEntriesOf(
            mapOf(
                "temp-file%4031ca7535-9b3d-4fa9-9556-ea101925abb0" to EntityRef.valueOf("temp-file@31ca7535-9b3d-4fa9-9556-ea101925abb0"),
                "emodel/temp-file@c5a75903-d886-4c88-ae1b-9ac6ce1b4385" to EntityRef.valueOf("emodel/temp-file@c5a75903-d886-4c88-ae1b-9ac6ce1b4385"),
                "temp-file%401c00dce5-b34d-4cb5-8706-f6393a9ff822" to EntityRef.valueOf("temp-file@1c00dce5-b34d-4cb5-8706-f6393a9ff822"),
            )
        )
    }

    // The safelist in CommentValidator decides what a saved comment keeps, and this extraction is
    // what turns a temp file into a real attachment (CommentsRecordsProxy). Widening the safelist
    // must not cost the extraction the src, the href or the json a file node leaves behind.
    @Test
    fun extractAttachmentsRefsFromCleanedText() {
        val cleaned = CommentValidator.removeVulnerabilities(LEXICAL_TEXT_WITH_IMAGES)

        assertThat(extractor.extractAttachRefsFromText(cleaned).values).containsAll(
            listOf(
                EntityRef.valueOf("temp-file@31ca7535-9b3d-4fa9-9556-ea101925abb0"),
                EntityRef.valueOf("emodel/temp-file@c5a75903-d886-4c88-ae1b-9ac6ce1b4385"),
                EntityRef.valueOf("temp-file@1c00dce5-b34d-4cb5-8706-f6393a9ff822")
            )
        )

        val cleanedJson = CommentValidator.removeVulnerabilities(COMMENT_EVENT_TEXT)

        assertThat(extractor.extractAttachRefsFromText(cleanedJson).values).containsAll(
            listOf(EntityRef.valueOf("emodel/attachment@test"), EntityRef.valueOf("emodel/attachment@test-2"))
        )
    }

    @Test
    fun extractCommentTextWithoutAttachments() {
        val text = extractor.extractCommentTextForEvent(COMMENT_EVENT_TEXT)

        assertEquals(text, "test-attachment")

        val text2 = extractor.extractCommentTextForEvent(LEXICAL_TEXT_WITH_IMAGES)
        assertThat(text2).doesNotContainIgnoringCase("/gateway/")
    }

    @Test
    fun escapedGatewayMarkupDoesNotExtractAttachmentsAndSurvivesEventText() {
        val escaped = "<p>&lt;img src=\"/gateway/emodel/api/ecos/webapp/content?ref=temp-file%4011111111-1111-1111-1111-111111111111&amp;amp;att=content\"&gt; " +
            "&lt;a href=\"/gateway/emodel/api/ecos/webapp/content?ref=emodel/temp-file@22222222-2222-2222-2222-222222222222\"&gt;doc&lt;/a&gt;</p>"

        val cleaned = CommentValidator.removeVulnerabilities(escaped)

        assertThat(extractor.extractAttachRefsFromText(escaped)).isEmpty()
        assertThat(extractor.extractAttachRefsFromText(cleaned)).isEmpty()

        val eventText = extractor.extractCommentTextForEvent(cleaned)
        assertThat(eventText).contains("&lt;img")
        assertThat(eventText).contains("&lt;a")
        assertThat(eventText).contains("temp-file%4011111111-1111-1111-1111-111111111111")
    }

    @Test
    fun mixedRealAndEscapedGatewayRefsExtractOnlyRealAttachment() {
        val mixed = "<p>" +
            "<img src=\"/gateway/emodel/api/ecos/webapp/content?ref=temp-file%40aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa&amp;att=content&amp;v=2\" alt=\"real\">" +
            " example: &lt;img src=\"/gateway/emodel/api/ecos/webapp/content?ref=temp-file%40bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb&amp;att=content\"&gt;" +
            "</p>"

        val cleaned = CommentValidator.removeVulnerabilities(mixed)
        val extracted = extractor.extractAttachRefsFromText(cleaned)

        assertThat(extracted).containsOnlyKeys("temp-file%40aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        assertThat(extracted.values).containsExactly(
            EntityRef.valueOf("temp-file@aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        )

        val eventText = extractor.extractCommentTextForEvent(cleaned)
        assertThat(eventText).doesNotContain("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        assertThat(eventText).contains("&lt;img")
        assertThat(eventText).contains("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
    }
}
