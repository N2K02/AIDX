package com.aidx.app

import org.junit.Assert.*
import org.junit.Test

class ChoiceRulesTest {
    @Test fun searchReturnsOriginalIndicesIncludingDuplicates() {
        val labels = listOf("All", "French TV", "English movies", "French TV", "French movies")
        assertEquals(listOf(1, 3), ChoiceRules.matching(labels, "FRENCH tv"))
        assertEquals(listOf(4), ChoiceRules.matching(labels, " movies  french "))
        assertEquals(labels.indices.toList(), ChoiceRules.matching(labels, " "))
        assertTrue(ChoiceRules.matching(labels, "missing").isEmpty())
        assertTrue(ChoiceRules.matching(emptyList(), "").isEmpty())
    }
    @Test fun unknownSelectionDoesNotSelectFirstOption() {
        assertEquals("Choose", ChoiceRules.selectedLabel(listOf("Off"), -1, "Choose"))
        assertEquals("Choose", ChoiceRules.selectedLabel(emptyList(), 0, "Choose"))
        assertEquals("English", ChoiceRules.selectedLabel(listOf("Off", "English"), 1, "Choose"))
    }
}
