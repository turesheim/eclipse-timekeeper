package net.resheim.timekeeper.server;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MailMarkdownTest {
    @Test void richTextIncludesTheSameReadableAlternativeAsPlainText() {
        String markdown = "**Hei**\nNeste linje\n\n- [Agenda](https://example.org/agenda)";
        var plain = MailMarkdown.render(markdown, false);
        var rich = MailMarkdown.render(markdown, true);

        assertNull(plain.html());
        assertEquals(plain.plainText(), rich.plainText());
        assertTrue(plain.plainText().contains("Hei\nNeste linje"));
        assertTrue(plain.plainText().contains("https://example.org/agenda"));
        assertFalse(plain.plainText().contains("**"));
        assertTrue(rich.html().contains("<strong>Hei</strong>"));
        assertTrue(rich.html().contains("<ul>"));
        assertTrue(rich.html().contains("href=\"https://example.org/agenda\""));
    }

    @Test void authoredHtmlAndScriptLinksCannotBecomeActiveContent() {
        var rich = MailMarkdown.render("<script>alert(1)</script>\n\n[Open](javascript:alert%281%29)", true);

        assertFalse(rich.html().contains("<script>"));
        assertFalse(rich.html().contains("href=\"javascript:"));
        assertFalse(rich.toString().contains("alert"));
    }
}
