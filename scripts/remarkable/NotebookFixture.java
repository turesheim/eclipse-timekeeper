import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Candidate archive layout for local inspection. No device compatibility claim. */
final class NotebookFixture {
    private static final String DOCUMENT = "0a8a9f8a-ecc1-40d3-afa0-295ab7480725";
    private static final String PAGE = "2532306c-dca7-4e88-990f-8206824ffbd7";
    private static final String CONTENT = """
            {"fileType":"notebook","formatVersion":2,"pageCount":1,
             "cPages":{"original":{"timestamp":"1:1","value":0},"uuids":[],
              "pages":[{"id":"%s","idx":{"timestamp":"1:2","value":"ba"},
                        "template":{"timestamp":"1:2","value":"Blank"}}]}}
            """.formatted(PAGE);
    private static final String METADATA = """
            {"visibleName":"Dagsverk 470 synthetic","type":"DocumentType","parent":"",
             "pinned":false,"lastOpenedPage":0,"createdTime":"1797724800000","lastModified":"1797724800000"}
            """;

    static void write(Path file, byte[] scene) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW))) {
            member(zip, DOCUMENT + ".metadata", METADATA.getBytes(StandardCharsets.UTF_8));
            member(zip, DOCUMENT + ".content", CONTENT.getBytes(StandardCharsets.UTF_8));
            member(zip, DOCUMENT + ".pagedata", "Blank\n".getBytes(StandardCharsets.UTF_8));
            member(zip, DOCUMENT + "/" + PAGE + ".rm", scene);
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
