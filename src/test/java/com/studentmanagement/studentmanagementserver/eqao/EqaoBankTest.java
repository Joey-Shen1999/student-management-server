package com.studentmanagement.studentmanagementserver.eqao;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class EqaoBankTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void fixedFormHasFourStagesAndValidAnswerKeys() throws Exception {
        EqaoBank bank = new EqaoBank();
        int[] stages = new int[4];
        int[] experimental = new int[4];
        for (EqaoBank.Item item : bank.items.values()) {
            stages[item.stage - 1]++;
            if (item.experimental) experimental[item.stage - 1]++;
            assertTrue(item.correct(item.normalize(json.valueToTree(item.key))), item.id);
            assertFalse(item.studentView().containsKey("correctAnswer"), item.id);
            assertFalse(item.studentView().containsKey("explanation"), item.id);
        }
        assertArrayEquals(new int[]{14, 13, 14, 13}, stages);
        assertArrayEquals(new int[]{1, 1, 1, 1}, experimental);
    }

    @Test
    void exactFractionsAndUnorderedChoicesCanBeScoredWithoutAlteringTheAnswerKey() throws Exception {
        EqaoBank bank = new EqaoBank();
        EqaoBank.Item fraction = bank.items.get("B06");
        assertTrue(fraction.correct(fraction.normalize(json.valueToTree("1/16"))));
        assertFalse(fraction.correct(fraction.normalize(json.valueToTree("0.063"))));
        assertThrows(IllegalArgumentException.class, () -> fraction.normalize(json.valueToTree("1/0")));
        EqaoBank.Item selections = bank.items.get("A01");
        assertTrue(selections.correct(selections.normalize(json.valueToTree(Arrays.asList("option-4", "option-1")))));
    }
}
