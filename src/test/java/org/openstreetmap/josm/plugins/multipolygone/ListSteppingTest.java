package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Going through the Simplify list with one key (issue #32). */
class ListSteppingTest {

    @ParameterizedTest(name = "{5}")
    @CsvSource({
        "0, -1, false, 1, -1, empty list",
        "3, -1, false, 1, 0, start at the first",
        "3, -1, false, -1, 2, start at the last when going back",
        "3, 0, true, 1, 1, next",
        "3, 1, true, -1, 0, previous",
        "3, 2, true, 1, 0, wrap at the end",
        "3, 0, true, -1, 2, wrap at the start",
        "3, 1, false, 1, 1, after a fix the next one has moved up",
        "3, 1, false, -1, 0, back after a fix",
        "3, 3, false, 1, 0, the last one was fixed",
        "2, 7, false, 1, 0, many were fixed",
    })
    void stepping(int size, int last, boolean stillListed, int direction, int expected, String name) {
        assertEquals(expected, MultipolyGoneDialog.stepIndex(size, last, stillListed, direction), name);
    }
}
