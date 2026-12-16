package com.studentmanagement.studentmanagementserver.eqao;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

@Component
public class EqaoBank {
    static final String VERSION = "mth1w-mock01-v1";
    final Map<String, Item> items = new LinkedHashMap<>();

    public EqaoBank() throws IOException {
        try (BufferedReader source = new BufferedReader(new InputStreamReader(
                Objects.requireNonNull(getClass().getResourceAsStream("/eqao-mth1w-v1.txt")),
                StandardCharsets.UTF_8))) {
            for (String line; (line = source.readLine()) != null;) {
                Item item = new Item(line.split(" \\| ", -1));
                if (items.putIfAbsent(item.id, item) != null) {
                    throw new IllegalStateException("Duplicate EQAO question " + item.id);
                }
            }
        }
        Map<String, Long> counts = items.values().stream().filter(item -> !item.experimental)
                .collect(Collectors.groupingBy(item -> item.expectation.substring(0, 1), Collectors.counting()));
        if (items.size() != 54 || !counts.equals(map("B",10L,"C",18L,"D",8L,"E",8L,"F",6L))) {
            throw new IllegalStateException("Invalid EQAO fixed form blueprint");
        }
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    static class Item {
        final String id, expectation, skill, kind, stem, explanation;
        final int stage;
        final boolean experimental;
        final Map<String, String> choices = new LinkedHashMap<>();
        final Map<String, Map<String, String>> slots = new LinkedHashMap<>();
        final List<String> tiles = new ArrayList<>();
        final Object key;

        Item(String[] parts) {
            id = parts[0];
            int number = Integer.parseInt(id.substring(1));
            stage = (id.startsWith("A") ? 1 : 3) + (number > 14 ? 1 : 0);
            experimental = parts[1].startsWith("X ");
            expectation = experimental ? parts[1].substring(2) : parts[1];
            skill = parts[2];
            kind = parts[3];
            stem = parts[4].split(" (?:Render|Draw a labelled) ", 2)[0];
            explanation = parts[7];
            String options = parts[5];
            String answer = parts[6];
            switch (kind) {
                case "SC":
                case "MS":
                    for (String choice : options.split("; ")) {
                        choices.put(optionId(choice.substring(0, 1)), choice.substring(2));
                    }
                    List<String> expected = Arrays.stream(answer.split(",")).map(String::trim)
                            .map(Item::optionId).collect(Collectors.toList());
                    if (!choices.keySet().containsAll(expected)) {
                        throw new IllegalStateException("Invalid EQAO answer options " + id);
                    }
                    key = kind.equals("SC") ? expected.get(0) : expected;
                    break;
                case "DD":
                    if (!options.contains(":")) {
                        slots.put("Output", optionMap(options.split(";")));
                    } else {
                        for (String part : options.split(";")) {
                            String[] field = part.trim().split(":", 2);
                            slots.put(field[0], optionMap(field[1].split(",")));
                        }
                    }
                    key = matchKey(answer.split(","));
                    break;
                case "DR":
                    if (id.equals("A16")) {
                        Collections.addAll(tiles, "10x", "2x−10", "x²+4x", "2x−5", "x²+4");
                        for (String slot : Arrays.asList("3x+7x", "2(x−5)", "x(x+4)")) {
                            slots.put(slot, optionMap(tiles.toArray(new String[0])));
                        }
                        key = matchKey(answer.split(";"));
                    } else if (id.equals("B01")) {
                        Collections.addAll(tiles, "−5/6", "√13", "0.04", "π");
                        for (String tile : tiles) slots.put(tile, optionMap(new String[]{"rational", "irrational"}));
                        key = matchKey(new String[]{"rational", "irrational", "rational", "irrational"});
                    } else {
                        throw new IllegalStateException("Unknown EQAO matching format " + id);
                    }
                    break;
                case "KE":
                    new BigDecimal(answer);
                    key = answer;
                    break;
                default:
                    throw new IllegalStateException("Unknown EQAO format " + kind);
            }
        }

        private static String optionId(String letter) {
            return "option-" + (letter.charAt(0) - 'A' + 1);
        }

        private static Map<String, String> optionMap(String[] values) {
            Map<String, String> options = new LinkedHashMap<>();
            for (String value : values) options.put("value-" + (options.size() + 1), value.trim());
            return options;
        }

        private Map<String, String> matchKey(String[] answers) {
            if (answers.length != slots.size()) throw new IllegalStateException("Invalid slot count " + id);
            Map<String, String> result = new LinkedHashMap<>();
            int index = 0;
            for (Map.Entry<String, Map<String, String>> slot : slots.entrySet()) {
                String label = answers[index++].trim();
                String value = slot.getValue().entrySet().stream().filter(entry -> entry.getValue().equals(label))
                        .map(Map.Entry::getKey).findFirst()
                        .orElseThrow(() -> new IllegalStateException("Invalid slot value " + id));
                result.put(slot.getKey(), value);
            }
            return result;
        }

        Map<String, Object> studentView() {
            return map("id", id, "format", kind, "stem", stem, "choices", choices, "slots", slots, "tiles", tiles);
        }

        Object normalize(JsonNode node) {
            if (node == null || node.isNull()) throw new IllegalArgumentException("Answer is required.");
            switch (kind) {
                case "SC":
                    if (node.isTextual() && choices.containsKey(node.asText())) return node.asText();
                    break;
                case "MS":
                    if (!node.isArray() || node.size() == 0 || node.size() > choices.size()) break;
                    Set<String> selected = new TreeSet<>();
                    for (JsonNode choice : node) {
                        if (!choice.isTextual() || !choices.containsKey(choice.asText()) || !selected.add(choice.asText())) {
                            throw new IllegalArgumentException("Invalid multiple choice answer.");
                        }
                    }
                    return new ArrayList<>(selected);
                case "KE":
                    if (node.isTextual() && numeric(node.asText()) != null) return node.asText();
                    break;
                default:
                    if (!node.isObject() || node.size() != slots.size()) break;
                    Map<String, String> result = new LinkedHashMap<>();
                    for (Map.Entry<String, Map<String, String>> field : slots.entrySet()) {
                        JsonNode value = node.path(field.getKey());
                        if (!value.isTextual() || !field.getValue().containsKey(value.asText())) {
                            throw new IllegalArgumentException("Complete every answer field.");
                        }
                        result.put(field.getKey(), value.asText());
                    }
                    if (id.equals("A16") && new HashSet<>(result.values()).size() != result.size()) {
                        throw new IllegalArgumentException("Use each tile at most once.");
                    }
                    return result;
            }
            throw new IllegalArgumentException("Invalid answer.");
        }

        boolean correct(Object answer) {
            if (kind.equals("KE")) {
                BigDecimal[] value = numeric((String) answer);
                return value[0].compareTo(new BigDecimal((String) key).multiply(value[1])) == 0;
            }
            return key.equals(answer);
        }

        private static BigDecimal[] numeric(String input) {
            if (input.length() > 80) return null;
            String plain = input.replace('−', '-').trim();
            if (!plain.matches("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:\\s*/\\s*[+-]?\\d+)?")) return null;
            String[] pieces = plain.split("/");
            BigDecimal numerator = new BigDecimal(pieces[0].trim());
            BigDecimal denominator = pieces.length == 2 ? new BigDecimal(pieces[1].trim()) : BigDecimal.ONE;
            return denominator.signum() == 0 ? null : new BigDecimal[]{numerator, denominator};
        }

        Map<String, Object> teacherView() {
            Map<String, Object> result = studentView();
            result.putAll(map("stage", stage, "version", VERSION, "expectation", expectation, "skill", skill,
                    "experimental", experimental, "correctAnswer", key, "explanation", explanation));
            return result;
        }
    }
}
