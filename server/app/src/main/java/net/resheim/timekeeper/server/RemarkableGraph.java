package net.resheim.timekeeper.server;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Literal diagrams only. Parse the complete block before drawing anything. Unknown syntax,
 * directives and includes never reach an interpreter, a path lookup or a URL resolver.
 */
final class RemarkableGraph {
    private static final String ID = "[A-Za-z][A-Za-z0-9_]{0,47}";
    private static final String LABEL = "[\\p{L}\\p{M}\\p{N} .,:;!?()/_&+'#–-]{1,96}";
    private static final Pattern NODE = Pattern.compile("(" + ID + ")(?:\\[(?:\"(" + LABEL + ")\"|(" + LABEL + "))\\])?");
    private static final Pattern FLOW = Pattern.compile("(?:flowchart|graph) +(LR|RL|TD|TB|BT)");
    private static final Pattern EDGE = Pattern.compile("<-->|-->|-\\.->");
    private static final Pattern PARTICIPANT = Pattern.compile("participant +(?:\"(" + LABEL + ")\" +as +)?(" + ID + ")");
    private static final Pattern MESSAGE = Pattern.compile("(" + ID + ") *(--?>|<--?) *(" + ID + ")(?: *: *(" + LABEL + "))?");
    private static final Pattern UML_CLASS = Pattern.compile("class +(" + ID + ")");
    private static final Pattern RELATION = Pattern.compile("(" + ID + ") *(--?>) *(" + ID + ")");

    enum Direction { LR, RL, TB, BT, SEQUENCE }
    record Edge(int from, int to, boolean dashed, boolean both, String label) {
        @Override public String toString() { return "Edge[]"; }
    }
    record Model(Direction direction, List<String> labels, List<Edge> edges) {
        @Override public String toString() { return "Model[" + direction + "]"; }

        /** A single directed loop, optionally fed by one node with no incoming arrows. */
        Loop loop() {
            int size = labels.size();
            var incoming = new boolean[size];
            for (var edge : edges) incoming[edge.to] = true;
            int feed = -1;
            for (int i = 0; i < size; i++) {
                if (incoming[i]) continue;
                if (feed >= 0) return null;
                feed = i;
            }
            var next = new int[size];
            Arrays.fill(next, -1);
            for (var edge : edges) {
                if (edge.from == feed) continue;
                if (next[edge.from] >= 0) return null;
                next[edge.from] = edge.to;
            }
            int length = feed < 0 ? size : size - 1;
            if (length < 3 || length > 10 || edges.size() < size) return null;
            int start = feed == 0 ? 1 : 0;
            var order = new ArrayList<Integer>();
            int node = start;
            while (node >= 0 && !order.contains(node)) {
                order.add(node);
                node = next[node];
            }
            return node == start && order.size() == length ? new Loop(order, feed) : null;
        }
    }
    record Loop(List<Integer> order, int feed) {}

    private final Map<String, Integer> indices = new LinkedHashMap<>();
    private final Map<String, String> titles = new LinkedHashMap<>();
    private final List<Edge> edges = new ArrayList<>();

    static Model parse(RemarkableDiagram.Block block) {
        if (block.body().toLowerCase(java.util.Locale.ROOT).contains("!include")) return null;
        String[] lines = block.body().lines().map(String::strip).filter(line -> !line.isEmpty()).toArray(String[]::new);
        if (lines.length < 2 || lines.length > 32) return null;
        var graph = new RemarkableGraph();
        var direction = block.kind() == RemarkableDiagram.Kind.PLANTUML ? graph.uml(lines) : graph.flow(lines);
        if (direction == null || graph.indices.size() > 16 || graph.edges.isEmpty() || graph.edges.size() > 24) return null;
        var labels = graph.indices.keySet().stream().map(id -> graph.titles.getOrDefault(id, id)).toList();
        return new Model(direction, labels, List.copyOf(graph.edges));
    }

    private int index(String id, String label) {
        if (label != null) {
            var prior = titles.putIfAbsent(id, label.strip());
            if (label.isBlank() || prior != null && !prior.equals(label.strip())) return -1;
        }
        return indices.computeIfAbsent(id, ignored -> indices.size());
    }

    private int node(String input) {
        var node = NODE.matcher(input.strip());
        return node.matches() ? index(node.group(1), node.group(2) != null ? node.group(2) : node.group(3)) : -1;
    }

    private Direction flow(String[] lines) {
        var header = FLOW.matcher(lines[0]);
        if (!header.matches()) return null;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.endsWith(";")) line = line.substring(0, line.length() - 1);
            var connector = EDGE.matcher(line);
            int previous = -1, start = 0;
            String arrow = "";
            while (true) {
                boolean more = connector.find();
                int current = node(line.substring(start, more ? connector.start() : line.length()));
                if (current < 0 || previous == current) return null;
                if (previous >= 0) {
                    var edge = new Edge(previous, current, "-.->".equals(arrow), "<-->".equals(arrow), "");
                    if (edges.stream().anyMatch(e -> e.from == edge.from && e.to == edge.to)) return null;
                    edges.add(edge);
                } else if (!more && !line.contains("[")) return null;
                if (!more) break;
                previous = current;
                arrow = connector.group();
                start = connector.end();
            }
        }
        return "TD".equals(header.group(1)) ? Direction.TB : Direction.valueOf(header.group(1));
    }

    private Direction uml(String[] lines) {
        if (!lines[0].equals("@startuml") || !lines[lines.length - 1].equals("@enduml")) return null;
        boolean classes = UML_CLASS.matcher(lines[1]).matches();
        for (int i = 1; i < lines.length - 1; i++) {
            if (classes) {
                var type = UML_CLASS.matcher(lines[i]);
                if (type.matches()) {
                    index(type.group(1), null);
                    continue;
                }
                var link = RELATION.matcher(lines[i]);
                if (!link.matches() || !indices.containsKey(link.group(1)) || !indices.containsKey(link.group(3))
                        || link.group(1).equals(link.group(3))) return null;
                edges.add(new Edge(indices.get(link.group(1)), indices.get(link.group(3)), false, false, ""));
                continue;
            }
            var participant = PARTICIPANT.matcher(lines[i]);
            if (participant.matches()) {
                if (index(participant.group(2), participant.group(1)) < 0) return null;
                continue;
            }
            var message = MESSAGE.matcher(lines[i]);
            if (!message.matches()) return null;
            int left = index(message.group(1), null), right = index(message.group(3), null);
            if (left == right) return null;
            String arrow = message.group(2);
            boolean reverse = arrow.startsWith("<");
            edges.add(new Edge(reverse ? right : left, reverse ? left : right, arrow.length() == 3, false,
                    message.group(4) == null ? "" : message.group(4).strip()));
        }
        return classes ? Direction.TB : Direction.SEQUENCE;
    }
}
