import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Candidate archive layout for local inspection. No device compatibility claim. */
record NotebookFixture(UUID document, UUID page) {
    static final NotebookFixture CLOUD = new NotebookFixture(UUID.fromString("0a8a9f8a-ecc1-40d3-afa0-295ab7480725"),
            UUID.fromString("2532306c-dca7-4e88-990f-8206824ffbd7"));
    private static final String CONTENT = """
            {"fileType":"notebook","formatVersion":2,"pageCount":1,
             "cPages":{"original":{"timestamp":"1:1","value":0},"uuids":[],
              "pages":[{"id":"%s","idx":{"timestamp":"1:2","value":"ba"},
                        "template":{"timestamp":"1:2","value":"Blank"}}]}}
            """;
    private static final String METADATA = """
            {"visibleName":"Dagsverk 470 synthetic","type":"DocumentType","parent":"",
             "pinned":false,"lastOpenedPage":0,"createdTime":"1797724800000","lastModified":"1797724800000"}
            """;

    // Rasterize just the fixed source table in probe.py, not arbitrary Markdown.
    private static byte[] table() throws IOException {
        var image = new BufferedImage(320, 120, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 320, 120);
            g.setColor(Color.BLACK);
            g.drawRect(0, 0, 319, 119);
            g.drawLine(160, 0, 160, 119);
            g.drawLine(0, 60, 319, 60);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 26));
            g.drawString("Dag", 16, 40);
            g.drawString("Antall", 216, 40);
            g.drawString("Søn", 16, 100);
            g.drawString("2", 274, 100);
        } finally {
            g.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    void write(Path file, byte[] scene, boolean images) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW))) {
            member(zip, document + ".metadata", METADATA.getBytes(StandardCharsets.UTF_8));
            member(zip, document + ".content", CONTENT.formatted(page).getBytes(StandardCharsets.UTF_8));
            member(zip, document + ".pagedata", "Blank\n".getBytes(StandardCharsets.UTF_8));
            String stem = document + "/" + page;
            member(zip, stem + ".rm", scene);
            if (images) {
                member(zip, stem + "/table.png", table());
                member(zip, stem + "/foto.png", Files.readAllBytes(file.resolveSibling("foto.png")));
            }
        }
    }

    private static void member(ZipOutputStream zip, String name, byte[] data) throws IOException {
        var entry = new ZipEntry(name);
        entry.setTimeLocal(LocalDateTime.of(2026, 12, 20, 0, 0));
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }
}
