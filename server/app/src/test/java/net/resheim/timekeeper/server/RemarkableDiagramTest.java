package net.resheim.timekeeper.server;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

class RemarkableDiagramTest {
    private static final String UML = "~~~plantuml\n@startuml\nparticipant \"Team Øst\" as A\nA -> B: Hent\nB --> A: Svar\n@enduml\n~~~";
    private static final String CLASS = "~~~plantuml\n@startuml\nclass Person\nclass Address\nPerson --> Address\n@enduml\n~~~";
    private static final String FLOW = "~~~mermaid\nflowchart TD\nA[Start] --> B[Plan]\nA --> C[Bygg]\nB -.-> D[Stopp]\nC --> D\n~~~";

    @Test void eachSupportedDiagramDecodesAndIsIndependentOfThePositionOfItsFence() throws Exception {
        for (String block : List.of(UML, CLASS, FLOW, FLOW.replace("TD", "RL"))) {
            var picture = RemarkableDiagram.render(block).getFirst();
            var decoded = ImageIO.read(new ByteArrayInputStream(picture.png()));
            assertEquals(picture.width(), decoded.getWidth());
            assertEquals(picture.height(), decoded.getHeight());
            assertEquals(0xffffffff, decoded.getRGB(0, 0));
            assertArrayEquals(picture.png(), RemarkableDiagram.render("\n\n" + block).getFirst().png());
        }
    }

    @Test void noPartialGraphicOrUnboundedWorkForUnsupportedSyntax() throws Exception {
        for (String source : List.of(UML.replace("@enduml", ""), UML.replace("Hent", "<img:https://example.invalid/>"),
                UML.replace("Hent", "x".repeat(4097)), UML.replace("Hent", "!include x.txt"),
                UML.replace("A -> B: Hent", "!includeurl https://example.invalid/"),
                FLOW.replace("A --> C", "click A callback\nA --> C"), FLOW.replace("Plan", "<b>Plan</b>"),
                FLOW.replace("A --> C", "A[Else] --> C"), FLOW.replace("C --> D", "D --> A"),
                FLOW.replace("A --> C", "A --> D\nA --> C"), FLOW.replace("~~~mermaid", "~~~text"))) {
            assertTrue(RemarkableDiagram.render(source).isEmpty(), source);
        }
        var block = RemarkableDiagram.blocks(FLOW).getFirst();
        assertThrows(IOException.class, () -> RemarkableDrawing.render(block, System.nanoTime() - 1));
        assertEquals(1, RemarkableDiagram.render(UML).size());
    }
}
