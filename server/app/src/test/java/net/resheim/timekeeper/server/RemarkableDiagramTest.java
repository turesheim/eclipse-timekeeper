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

    @Test void closedRoutesKeepTheLastArrowAndEveryInputWithoutDroppingOtherComponents() throws Exception {
        String prefix = "~~~mermaid\nflowchart LR\n";
        String finish = "\n~~~";
        String route = "A --> B --> C --> A";
        for (int size = 3; size <= 10; size++) {
            var steps = java.util.stream.IntStream.range(0, size).mapToObj(i -> "N" + i).toList();
            String loop = String.join(" --> ", steps) + " --> N0";
            var source = prefix.replace("LR", List.of("LR", "RL", "BT", "TD").get(size % 4))
                    + "Weather -.-> N0\nWeather -.-> N1\n" + loop + finish;
            var picture = RemarkableDiagram.render(source).getFirst();
            var solid = RemarkableDiagram.render(source.replace("-.->", "-->")).getFirst();
            assertFalse(java.util.Arrays.equals(picture.png(), solid.png()));
        }
        assertEquals(1, RemarkableDiagram.render(prefix + route + finish).size());
        for (String extra : List.of("A --> C", "C --> D", "D --> E --> F --> D", "D --> A\nE --> B")) {
            assertTrue(RemarkableDiagram.render(prefix + route + "\n" + extra + finish).isEmpty());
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
