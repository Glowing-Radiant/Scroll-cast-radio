package com.scrollcast.radio.ui

/**
 * Keeps the feed's page and the player's station together: decides, each time the pager is at
 * rest, which of the two moved and so which has to follow.
 *
 * Both used to report on their own. Then a scroll after the player that was cut short by the
 * player's next move ended on some page, which passed for a swipe and sent the player back,
 * which started the next scroll, and so on without end.
 */
internal class PagerSync(private var page: Int, private var index: Int) {
    sealed interface Move {
        /** The user swiped: the player should play [page]. */
        data class Player(val page: Int) : Move
        /** The player moved (headset, auto-skip, a link): the pager should scroll to [page]. */
        data class Pager(val page: Int) : Move
    }

    /** The pager rests on [settledPage] while the player is on [playerIndex]. */
    fun atRest(settledPage: Int, playerIndex: Int): Move? {
        val swiped = settledPage != page
        val playerMoved = playerIndex != index
        page = settledPage
        index = playerIndex
        return when {
            settledPage == playerIndex -> null
            swiped -> Move.Player(settledPage)
            playerMoved -> Move.Pager(playerIndex).also { page = playerIndex }
            else -> null
        }
    }
}
