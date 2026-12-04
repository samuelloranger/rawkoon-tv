package cloud.rawkoon.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** The panel's arrow arithmetic: a grid of two columns, its short last row, and a one-column list. */
class NextIndexTest {
    @Test
    fun rightAndLeftStayOnTheirRow() {
        // 5 tiles, 2 columns: rows [0 1] [2 3] [4]
        assertEquals(1, nextIndex(0, 5, 2, Move.RIGHT))
        assertEquals(1, nextIndex(1, 5, 2, Move.RIGHT))
        assertEquals(3, nextIndex(2, 5, 2, Move.RIGHT))
        assertEquals(3, nextIndex(3, 5, 2, Move.RIGHT))
        assertEquals(4, nextIndex(4, 5, 2, Move.RIGHT))
        assertEquals(0, nextIndex(0, 5, 2, Move.LEFT))
        assertEquals(0, nextIndex(1, 5, 2, Move.LEFT))
        assertEquals(2, nextIndex(3, 5, 2, Move.LEFT))
        assertEquals(4, nextIndex(4, 5, 2, Move.LEFT))
    }

    @Test
    fun downFallsIntoTheShortLastRow() {
        assertEquals(2, nextIndex(0, 5, 2, Move.DOWN))
        assertEquals(3, nextIndex(1, 5, 2, Move.DOWN))
        assertEquals(4, nextIndex(2, 5, 2, Move.DOWN))
        // Under tile 3 there is no tile of its own: the last row's only tile is the step down
        assertEquals(4, nextIndex(3, 5, 2, Move.DOWN))
        assertEquals(4, nextIndex(4, 5, 2, Move.DOWN))
        // A full last row keeps the column, and the grid's bottom holds
        assertEquals(4, nextIndex(4, 6, 2, Move.DOWN))
        assertEquals(3, nextIndex(1, 6, 2, Move.DOWN))
    }

    @Test
    fun upClimbsTheColumn() {
        assertEquals(2, nextIndex(4, 5, 2, Move.UP))
        assertEquals(1, nextIndex(3, 5, 2, Move.UP))
        assertEquals(0, nextIndex(2, 5, 2, Move.UP))
        assertEquals(0, nextIndex(0, 5, 2, Move.UP))
        assertEquals(3, nextIndex(5, 6, 2, Move.UP))
    }

    @Test
    fun aSingleColumnOnlyMovesUpAndDown() {
        assertEquals(1, nextIndex(0, 3, 1, Move.DOWN))
        assertEquals(2, nextIndex(1, 3, 1, Move.DOWN))
        assertEquals(2, nextIndex(2, 3, 1, Move.DOWN))
        assertEquals(1, nextIndex(2, 3, 1, Move.UP))
        assertEquals(0, nextIndex(0, 3, 1, Move.LEFT))
        assertEquals(0, nextIndex(0, 3, 1, Move.RIGHT))
    }

    @Test
    fun oneTileNeverMoves() {
        for (move in Move.entries) assertEquals(0, nextIndex(0, 1, 2, move))
    }
}
