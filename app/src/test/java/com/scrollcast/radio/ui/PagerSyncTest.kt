package com.scrollcast.radio.ui

import com.scrollcast.radio.ui.PagerSync.Move
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PagerSyncTest {
    private val sync = PagerSync(page = 1, index = 1)

    @Test fun `a swipe moves the player, once`() {
        assertEquals(Move.Player(2), sync.atRest(2, 1))
        assertNull("the player hasn't answered yet", sync.atRest(2, 1))
        assertNull(sync.atRest(2, 2))
    }

    @Test fun `the pager follows the player`() {
        assertEquals(Move.Pager(4), sync.atRest(1, 4))
        assertNull(sync.atRest(4, 4))
    }

    @Test fun `a player that moves again during the scroll is followed, not sent back`() {
        assertEquals(Move.Pager(4), sync.atRest(1, 4))
        assertEquals(Move.Pager(1), sync.atRest(4, 1))
        assertNull(sync.atRest(1, 1))
    }

    @Test fun `a finger that takes over the scroll wins`() {
        assertEquals(Move.Pager(4), sync.atRest(1, 4))
        assertEquals(Move.Player(2), sync.atRest(2, 4))
        assertNull(sync.atRest(2, 2))
    }

    @Test fun `a swipe that returns to its page lets the player's move through`() {
        assertEquals(Move.Pager(3), sync.atRest(1, 3))
    }
}
