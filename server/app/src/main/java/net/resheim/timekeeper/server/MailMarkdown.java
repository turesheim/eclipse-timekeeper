package net.resheim.timekeeper.server;

import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.commonmark.renderer.text.TextContentRenderer;

/** Renders authored Markdown into the two representations used by outgoing mail. */
final class MailMarkdown {
    private static final Parser PARSER = Parser.builder().build();
    private static final HtmlRenderer HTML = HtmlRenderer.builder()
        .escapeHtml(true)
        .sanitizeUrls(true)
        .softbreak("<br>\n")
        .build();
    private static final TextContentRenderer TEXT = TextContentRenderer.builder().build();

    record Body(String plainText, String html) {
        @Override
        public String toString() {
            return "Outgoing mail body";
        }
    }

    static Body render(String markdown, boolean richText) {
        var document = PARSER.parse(markdown);
        return new Body(TEXT.render(document), richText ? HTML.render(document) : null);
    }

    private MailMarkdown() {}
}
