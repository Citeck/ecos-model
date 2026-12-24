package ru.citeck.ecos.model.validator;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.citeck.ecos.model.domain.comments.api.validator.CommentValidator;

import static org.assertj.core.api.Assertions.assertThat;

public class CommentValidatorTest {

    @Test
    public void testStyleParams() {

        String src = "<ul class=\"rt-editor-theme__ul\">" +
            "<li class=\"rt-editor-theme__list-item\"><span class=\"PlaygroundEditorTheme__embedBlock\">sdfsdfsdf</span>" +
            "</li></ul>" +
            "<ol class=\"rt-editor-theme__ol1\"><li class=\"rt-editor-theme__list-item\">" +
            "<span class=\"PlaygroundEditorTheme__embedBlock\">sdfsdfsdfdsfsdfsdfdsfsdf</span></li>" +
            "</ol>" +
            "<p class=\"PlaygroundEditorTheme__paragraph\" dir=\"ltr\">" +
            "<span class=\"PlaygroundEditorTheme__embedBlock\" style=\"background-color: rgb(255, 48, 48); font-size: 0.8em\">dsfsdfsdf</span>" +
            "<br></p><p class=\"PlaygroundEditorTheme__paragraph\" dir=\"ltr\">" +
            "<span class=\"PlaygroundEditorTheme__embedBlock\">sdfsdfsdf</span></p>";

        assertThat(Jsoup.parseBodyFragment(CommentValidator.removeVulnerabilities(src)).outerHtml()).isEqualTo(Jsoup.parseBodyFragment(src).outerHtml());
    }

    @Test
    public void testImgWithRelativeUrl() {

        String src = "<p class=\"PlaygroundEditorTheme__paragraph\" dir=\"ltr\">" +
            "<img class=\"PlaygroundEditorTheme__image editor-image\" " +
            "src=\"/gateway/emodel/api/ecos/webapp/content?ref=temp-file%400a8f6f48-61d7-44b0-91c1-714047f1a7a0&amp;att=content\" " +
            "alt=\"\" width=\"inherit\" height=\"inherit\"><span class=\"PlaygroundEditorTheme__embedBlock\">рп</span></p>";

        assertThat(CommentValidator.removeVulnerabilities(src)).isEqualTo(src);
    }

    @Test
    public void shouldCleanInternalCSS() {
        String result = CommentValidator.removeVulnerabilities("<!DOCTYPE html>\n" +
            "<html>\n" +
            "    <head>\n" +
            "        <style>\n" +
            "            p {\n" +
            "                color: #FF7A59;\n" +
            "            }\n" +
            "        </style>\n" +
            "    </head>\n" +
            "    <body>\n" +
            "        <h2>Text message</h2>\n" +
            "    </body>\n" +
            "</html>");

        assertThat(result.contains("<style>")).isFalse();
    }

    @Test
    public void shouldRemoveHref() {
        String result = CommentValidator.removeVulnerabilities("<link rel=\"stylesheet\" type=\"text/css\" rel=\"noopener\" target=\"_blank\" href=\"mystyles.css\">");

        Assertions.assertFalse(result.contains("href"));
    }

    @Test
    public void shouldRemoveScript() {
        String result = CommentValidator.removeVulnerabilities("<script>\n" +
            "document.getElementById(\"demo\").innerHTML = \"Hello JavaScript!\";\n" +
            "</script>");

        Assertions.assertFalse(result.contains("<script>"));
    }

    @Test
    public void shouldNotRemoveRequiredTags() {
        String result = CommentValidator.removeVulnerabilities("<p><strong>strong test </strong>" +
            "<em>test message</em> <u>underscore test</u></p>" +
            "<ul>  <li>list item</li>  <li>list item</li></ul>");

        Assertions.assertTrue(result.contains("<strong>") &&
            result.contains("<em>") &&
            result.contains("<u>") &&
            result.contains("<li>") &&
            result.contains("<ul>"));
    }

    // A file attached to a comment must survive the clean as a file, not as a bare link: the editor
    // rebuilds its node from these attributes.
    @Test
    public void shouldKeepAttachedFileAttributes() {
        String src = "<p><a type=\"lexical-file-node\" href=\"/v2/dashboard?recordRef=emodel/attachment@abc\" " +
            "data-file-size=\"10\" data-file-record-id=\"emodel/attachment@abc\" data-file-name=\"clip.mp4\">clip.mp4</a></p>";

        String result = CommentValidator.removeVulnerabilities(src);

        assertThat(result).contains("type=\"lexical-file-node\"");
        assertThat(result).contains("data-file-record-id=\"emodel/attachment@abc\"");
        assertThat(result).contains("data-file-name=\"clip.mp4\"");
        assertThat(result).contains("data-file-size=\"10\"");
        assertThat(result).contains("href=\"/v2/dashboard?recordRef=emodel/attachment@abc\"");
    }

    @Test
    public void shouldStillCleanScriptAttributesOnAnchor() {
        String result = CommentValidator.removeVulnerabilities(
            "<a href=\"/page\" onclick=\"alert(1)\" onmouseover=\"alert(2)\">link</a>");

        assertThat(result).doesNotContain("onclick");
        assertThat(result).doesNotContain("onmouseover");
    }

    @Test
    public void shouldCleanNonPrintableElementsInTheBeginning(){
        String result = CommentValidator.removeVulnerabilities("<script\\x0C>javascript:alert(1)</script> text message");
        Assertions.assertEquals(" text message", result);
    }

    @Test
    public void shouldCleanNonPrintableElementsInEnd(){
        String result = CommentValidator.removeVulnerabilities("<script>javascript:alert(1)<\\x00/script> text message");
        Assertions.assertEquals(" text message", result);
    }

    @Test
    public void shouldKeepEscapedImgAndAnchorAsPlainText() {
        String src = "<p>&lt;img src=\"https://example.com/pixel.png\" alt=\"demo\"&gt; " +
            "&lt;a href=\"https://example.com\"&gt;link&lt;/a&gt;</p>";

        String result = CommentValidator.removeVulnerabilities(src);
        Document doc = Jsoup.parseBodyFragment(result);

        assertThat(result).contains("&lt;img");
        assertThat(result).contains("&lt;a");
        assertThat(result).doesNotContain("<img");
        assertThat(result).doesNotContain("<a ");
        assertThat(doc.select("img")).isEmpty();
        assertThat(doc.select("a")).isEmpty();
        assertThat(doc.text()).isEqualTo(
            "<img src=\"https://example.com/pixel.png\" alt=\"demo\"> <a href=\"https://example.com\">link</a>"
        );
    }

    @Test
    public void shouldKeepNumericEntitiesDoubleEscapingAndComparisonsAsPlainText() {
        String numericImg = "<p>&#60;img src=\"https://example.com/num.png\"&#62; " +
            "&#x3C;a href=\"https://example.com\"&#x3E;hex&#x3C;/a&#x3E;</p>";
        String numericResult = CommentValidator.removeVulnerabilities(numericImg);
        Document numericDoc = Jsoup.parseBodyFragment(numericResult);
        assertThat(numericDoc.select("img")).isEmpty();
        assertThat(numericDoc.select("a")).isEmpty();
        assertThat(numericDoc.text()).isEqualTo(
            "<img src=\"https://example.com/num.png\"> <a href=\"https://example.com\">hex</a>"
        );

        String doubleEscaped = "<p>&amp;lt;img src=\"https://example.com/double.png\"&amp;gt;</p>";
        String doubleResult = CommentValidator.removeVulnerabilities(doubleEscaped);
        Document doubleDoc = Jsoup.parseBodyFragment(doubleResult);
        assertThat(doubleResult).contains("&amp;lt;img");
        assertThat(doubleDoc.select("img")).isEmpty();
        assertThat(doubleDoc.text()).isEqualTo("&lt;img src=\"https://example.com/double.png\"&gt;");

        String comparison = "<p>a &lt; b &amp;&amp; c &gt; d</p>";
        String compResult = CommentValidator.removeVulnerabilities(comparison);
        Document compDoc = Jsoup.parseBodyFragment(compResult);
        assertThat(compResult).isEqualTo(comparison);
        assertThat(compDoc.select("p")).hasSize(1);
        assertThat(compDoc.text()).isEqualTo("a < b && c > d");
    }

    @Test
    public void shouldPreserveRealFormattingAlongsideEscapedHtmlExamples() {
        String src = "<p><strong>Example:</strong> &lt;img src=\"https://evil.example/x.png\"&gt; " +
            "and <a href=\"https://example.com/docs\">real link</a> " +
            "with &lt;a href=\"https://evil.example\"&gt;fake link&lt;/a&gt; " +
            "and <span data-mention=\"admin\">@admin</span> " +
            "vs &lt;span data-mention=\"ghost\"&gt;@ghost&lt;/span&gt;</p>";

        String result = CommentValidator.removeVulnerabilities(src);
        Document doc = Jsoup.parseBodyFragment(result);

        assertThat(doc.select("img")).isEmpty();
        assertThat(doc.select("strong")).hasSize(1);
        assertThat(doc.select("strong").text()).isEqualTo("Example:");
        assertThat(doc.select("a")).hasSize(1);
        assertThat(doc.selectFirst("a").attr("href")).isEqualTo("https://example.com/docs");
        assertThat(doc.selectFirst("a").text()).isEqualTo("real link");
        assertThat(doc.select("span[data-mention]")).hasSize(1);
        assertThat(doc.selectFirst("span[data-mention]").attr("data-mention")).isEqualTo("admin");
        assertThat(doc.text()).contains("<img src=\"https://evil.example/x.png\">");
        assertThat(doc.text()).contains("<a href=\"https://evil.example\">fake link</a>");
        assertThat(doc.text()).contains("<span data-mention=\"ghost\">@ghost</span>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<p>&lt;img src=\"https://example.com/a.png\"&gt;</p>",
        "<p>&lt;a href=\"https://example.com\"&gt;link&lt;/a&gt;</p>",
        "<p>&amp;lt;img src=\"https://example.com/a.png\"&amp;gt;</p>",
        "<p>&#60;img src=\"https://example.com/a.png\"&#62;</p>",
        "<p>a &lt; b &amp;&amp; c &gt; d</p>",
        "<p><img src=\"/gateway/emodel/api/ecos/webapp/content?ref=attachment%40abc&amp;att=content&amp;v=2\" alt=\"img\"></p>",
        "<p><span data-mention=\"admin\">@admin</span> &lt;span data-mention=\"fake\"&gt;@fake&lt;/span&gt;</p>",
        "<p><a type=\"lexical-file-node\" href=\"/v2/dashboard?recordRef=emodel/attachment@abc\" data-file-size=\"10\" data-file-record-id=\"emodel/attachment@abc\" data-file-name=\"clip.mp4\">clip.mp4</a></p>"
    })
    public void shouldBeIdempotentOnRepeatedSanitization(String input) {
        String once = CommentValidator.removeVulnerabilities(input);
        String twice = CommentValidator.removeVulnerabilities(once);

        assertThat(twice).isEqualTo(once);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<a href=\"javascript:alert(1)\">click</a>",
        "<a href=\"&#106;avascript:alert(1)\">click</a>",
        "<a href=\"&#x6A;avascript:alert(1)\">click</a>",
        "<a href=\"javascript&#58;alert(1)\">click</a>",
        "<a href=\"&#9;javascript:alert(1)\">click</a>",
        "<a href=\"vbscript:msgbox(1)\">click</a>",
        "<a href=\"data:text/html,&lt;script&gt;alert(1)&lt;/script&gt;\">click</a>"
    })
    public void shouldStripForbiddenProtocolsFromAnchorHrefIncludingEntityEncodedSchemes(String input) {
        String result = CommentValidator.removeVulnerabilities(input);
        Document doc = Jsoup.parseBodyFragment(result);

        assertThat(doc.select("a[href]")).isEmpty();
        assertThat(result.toLowerCase()).doesNotContain("javascript:");
        assertThat(result.toLowerCase()).doesNotContain("vbscript:");
        assertThat(result.toLowerCase()).doesNotContain("data:text/html");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<img src=\"javascript:alert(1)\" alt=\"x\">",
        "<img src=\"&#106;avascript:alert(1)\" alt=\"x\">",
        "<img src=\"&#x6A;avascript:alert(1)\" alt=\"x\">",
        "<img src=\"data:image/svg+xml,&lt;svg onload=alert(1)&gt;\" alt=\"x\">",
        "<img src=\"https://example.com/a.png\" onerror=\"alert(1)\" onload=\"alert(2)\" alt=\"x\">"
    })
    public void shouldStripForbiddenProtocolsAndEventHandlersFromImages(String input) {
        String result = CommentValidator.removeVulnerabilities(input);
        Document doc = Jsoup.parseBodyFragment(result);

        assertThat(doc.select("img[onerror], img[onload]")).isEmpty();
        assertThat(doc.select("img[src^=javascript], img[src^=data:]")).isEmpty();
        assertThat(result.toLowerCase()).doesNotContain("javascript:");
        assertThat(result.toLowerCase()).doesNotContain("onerror");
        assertThat(result.toLowerCase()).doesNotContain("onload");
    }

    @Test
    public void shouldPreserveGatewayUrlsWithMultipleQueryParamsWithoutDoubleEscaping() {
        String src = "<p><img src=\"/gateway/emodel/api/ecos/webapp/content?ref=attachment%40abc&amp;att=content&amp;preview=true\" alt=\"pic\">" +
            "<a href=\"/gateway/emodel/api/ecos/webapp/content?ref=attachment%40abc&amp;att=content&amp;download=true\">download</a></p>";

        String result = CommentValidator.removeVulnerabilities(src);
        Document doc = Jsoup.parseBodyFragment(result);

        assertThat(result).isEqualTo(src);
        assertThat(result).doesNotContain("&amp;amp;");
        assertThat(doc.selectFirst("img").attr("src"))
            .isEqualTo("/gateway/emodel/api/ecos/webapp/content?ref=attachment%40abc&att=content&preview=true");
        assertThat(doc.selectFirst("a").attr("href"))
            .isEqualTo("/gateway/emodel/api/ecos/webapp/content?ref=attachment%40abc&att=content&download=true");
    }

    @Test
    public void shouldPreserveAllowedInlineStylesAndStripUrlStyles() {
        String src = "<p><span style=\"color: rgb(10, 20, 30); background-color: yellow; position: fixed\">ok</span>" +
            "<span style=\"background-image: url(https://evil.example/bg.png); color: red\">bad</span></p>";

        String result = CommentValidator.removeVulnerabilities(src);
        Document doc = Jsoup.parseBodyFragment(result);

        assertThat(doc.select("span").get(0).attr("style")).isEqualTo("color: rgb(10, 20, 30); background-color: yellow");
        assertThat(doc.select("span").get(1).attr("style")).doesNotContain("url");
    }
}
