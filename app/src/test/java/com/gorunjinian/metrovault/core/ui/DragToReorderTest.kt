package com.gorunjinian.metrovault.core.ui

import androidx.compose.foundation.lazy.LazyListItemInfo
import com.gorunjinian.metrovault.core.ui.components.crossedNeighbour
import com.gorunjinian.metrovault.core.ui.components.edgeScrollSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The two decisions of a drag: when cards trade places, and how fast the list scrolls. */
class DragToReorderTest {

    private data class Item(
        override val index: Int,
        override val key: Any,
        override val offset: Int,
        override val size: Int
    ) : LazyListItemInfo

    private fun layOut(cards: List<Pair<String, Int>>, spacing: Int = 10): List<Item> {
        var offset = 0
        return cards.mapIndexed { index, (key, size) ->
            Item(index, key, offset, size).also { offset += size + spacing }
        }
    }

    private val even = layOut(listOf("a" to 100, "b" to 100, "c" to 100))

    @Test
    fun aCardMovesOnceItReachesItsNeighboursMiddle() {
        val b = even[1] // drawn at 110 when at rest; the middles are 50 and 270
        assertNull(crossedNeighbour(b, 110f, even))
        assertNull(crossedNeighbour(b, 50f, even))
        assertEquals("a", crossedNeighbour(b, 49f, even)?.key)
        assertNull(crossedNeighbour(b, 170f, even))
        assertEquals("c", crossedNeighbour(b, 171f, even)?.key)
    }

    @Test
    fun theFirstAndLastCardHaveNowhereFurtherToGo() {
        assertNull(crossedNeighbour(even[0], -500f, even))
        assertNull(crossedNeighbour(even[2], 5000f, even))
    }

    /** What the list does with a still finger at [top]: trade places until nothing is crossed. */
    private fun drop(cards: List<Pair<String, Int>>, key: String, top: Float): List<String> {
        val order = cards.toMutableList()
        repeat(20) {
            val items = layOut(order)
            val slot = items.first { it.key == key }
            val neighbour = crossedNeighbour(slot, top, items) ?: return order.map { it.first }
            order[slot.index] = order[neighbour.index].also { order[neighbour.index] = order[slot.index] }
        }
        throw AssertionError("still moving: ${order.map { it.first }}")
    }

    @Test
    fun aFastDragInsertsTheCardAndKeepsTheOthersInOrder() {
        val cards = listOf("a", "b", "c", "d", "e").map { it to 100 }
        assertEquals(listOf("b", "c", "d", "e", "a"), drop(cards, "a", 5000f))
        assertEquals(listOf("e", "a", "b", "c", "d"), drop(cards, "e", -5000f))
        assertEquals(listOf("b", "c", "a", "d", "e"), drop(cards, "a", 220f))
    }

    @Test
    fun cardsOfDifferentHeightsSettleWhereverTheFingerStops() {
        val cards = listOf("a" to 60, "b" to 300, "c" to 40, "d" to 500, "e" to 90)
        for ((key, _) in cards) for (top in -200..1300) drop(cards, key, top.toFloat())
    }

    @Test
    fun theListScrollsOnlyNearItsEdgesAndFasterCloserToThem() {
        fun speed(position: Float) = edgeScrollSpeed(position, areaEnd = 1000f, zone = 100f, maxSpeed = 2000f)
        assertEquals(0f, speed(500f), 0f)
        assertEquals(0f, speed(100f), 0f)
        assertEquals(0f, speed(900f), 0f)
        assertEquals(-1000f, speed(50f), 0.01f)
        assertEquals(1000f, speed(950f), 0.01f)
        assertEquals(-2000f, speed(-300f), 0f)
        assertEquals(2000f, speed(1300f), 0f)
    }
}
