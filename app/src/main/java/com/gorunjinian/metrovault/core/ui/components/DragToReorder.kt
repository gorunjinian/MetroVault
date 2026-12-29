/*
 * Drag-to-reorder for a vertical LazyColumn, holding only what the wallet list needs.
 *
 * Adapted from Reorderable 3.1.0 (https://github.com/Calvin-LL/Reorderable),
 * Copyright 2023 Calvin Liang, licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). Rewritten for this app: vertical lists only, one
 * neighbour at a time, and the card's position kept in list coordinates.
 */
package com.gorunjinian.metrovault.core.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** How close to the visible area's top or bottom a dragged card starts scrolling the list. */
private val EDGE_SCROLL_ZONE = 48.dp

/** Scroll speed with a card held right at the edge, in list heights per second. */
private const val EDGE_SCROLL_MAX_SPEED = 2.5f

/** Longest frame the scroll makes up for, so a hitch can't jump the list past the dragged card. */
private const val MAX_FRAME_SECONDS = 0.05f

/**
 * State for dragging the cards of [listState] into a new order. Its content padding is taken as
 * covered (by a floating bar, say), so a card dragged that far scrolls the list.
 *
 * @param onMove moves the item with the first key to the place of the second, always its
 * neighbour, before returning. False when that is no place for it; nothing may change then.
 * @param onDrop the card was let go, or its drag was cut short, after at least one move.
 */
@Composable
fun rememberDragToReorderState(
    listState: LazyListState,
    onMove: (key: Any, neighbourKey: Any) -> Boolean,
    onDrop: () -> Unit
): DragToReorderState {
    val scope = rememberCoroutineScope()
    val edgeZone = with(LocalDensity.current) { EDGE_SCROLL_ZONE.toPx() }
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnDrop by rememberUpdatedState(onDrop)
    return remember(listState, scope, edgeZone) {
        DragToReorderState(
            listState = listState,
            scope = scope,
            edgeZone = edgeZone,
            onMove = { key, neighbourKey -> currentOnMove(key, neighbourKey) },
            onDrop = { currentOnDrop() }
        )
    }
}

@Stable
class DragToReorderState internal constructor(
    private val listState: LazyListState,
    private val scope: CoroutineScope,
    private val edgeZone: Float,
    private val onMove: (key: Any, neighbourKey: Any) -> Boolean,
    private val onDrop: () -> Unit
) {
    internal var draggedKey by mutableStateOf<Any?>(null)
        private set

    /** Where the dragged card is drawn, in the list's coordinates. Its slot moves on its own. */
    private var draggedTop by mutableFloatStateOf(0f)

    /** The card gliding into its slot after being let go, and how far from it it still is. */
    internal var settlingKey by mutableStateOf<Any?>(null)
        private set
    private var settlingOffset by mutableFloatStateOf(0f)

    private var dragJob: Job? = null
    private var settleJob: Job? = null
    private var moved = false

    /** The dragged card's index before a move the list hasn't laid out yet. */
    private var indexBeforeMove: Int? = null

    private fun slotOf(key: Any?): LazyListItemInfo? =
        listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    /** How far from its slot the card with [key] is drawn. */
    internal fun offsetOf(key: Any): Float = when (key) {
        draggedKey -> slotOf(key)?.let { draggedTop - it.offset } ?: 0f
        settlingKey -> settlingOffset
        else -> 0f
    }

    internal fun start(key: Any) {
        if (draggedKey != null) return // a second finger on another card
        val slot = slotOf(key) ?: return
        draggedTop = slot.offset + offsetOf(key)
        if (settlingKey == key) {
            settleJob?.cancel()
            settlingKey = null
        }
        moved = false
        indexBeforeMove = null
        draggedKey = key
        dragJob = scope.launch {
            // On every layout as well as every drag: the list may have scrolled under a still
            // finger, or the finger may have crossed more than one card at once
            launch { snapshotFlow { draggedTop to listState.layoutInfo }.collect { moveIfCrossed() } }
            launch { snapshotFlow { edgeSpeed() != 0f }.collectLatest { if (it) scrollAtEdge() } }
        }
    }

    internal fun dragBy(key: Any, distance: Float) {
        if (key == draggedKey) draggedTop += distance
    }

    internal fun stop(key: Any) {
        if (key != draggedKey) return
        dragJob?.cancel()
        settleJob?.cancel()
        settlingOffset = offsetOf(key)
        settlingKey = key
        draggedKey = null
        settleJob = scope.launch {
            animate(settlingOffset, 0f, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { value, _ ->
                settlingOffset = value
            }
            settlingKey = null
        }
        if (moved) onDrop()
    }

    private fun moveIfCrossed() {
        val key = draggedKey ?: return
        val slot = slotOf(key) ?: return
        if (slot.index == indexBeforeMove) return
        indexBeforeMove = null

        val neighbour = crossedNeighbour(slot, draggedTop, listState.layoutInfo.visibleItemsInfo) ?: return
        val firstIndex = listState.firstVisibleItemIndex
        val firstOffset = listState.firstVisibleItemScrollOffset
        if (!onMove(key, neighbour.key)) return
        moved = true
        indexBeforeMove = slot.index
        if (slot.index == firstIndex || neighbour.index == firstIndex) {
            // The list would otherwise follow the first card to its new place and scroll away
            listState.requestScrollToItem(firstIndex, firstOffset)
        }
    }

    private fun edgeSpeed(): Float {
        val slot = slotOf(draggedKey) ?: return 0f
        val info = listState.layoutInfo
        val speed = edgeScrollSpeed(
            position = draggedTop + slot.size / 2f,
            areaEnd = (info.viewportEndOffset - info.afterContentPadding).toFloat(),
            zone = edgeZone,
            maxSpeed = info.viewportSize.height * EDGE_SCROLL_MAX_SPEED
        )
        val canScroll = if (speed < 0) listState.canScrollBackward else listState.canScrollForward
        return if (canScroll) speed else 0f
    }

    private suspend fun scrollAtEdge() {
        var last = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                val seconds = ((now - last) / 1e9f).coerceAtMost(MAX_FRAME_SECONDS)
                last = now
                val slot = slotOf(draggedKey) ?: return@withFrameNanos
                // The slot has to stay in view: once it is off screen the card, and with it the
                // finger's gesture, leaves the composition
                val maxBackward = (listState.layoutInfo.viewportEndOffset - slot.offset - 1f).coerceAtLeast(0f)
                val maxForward = (slot.offset + slot.size - 1f).coerceAtLeast(0f)
                // Raw, so that a second finger on the list can't end the scroll for good
                listState.dispatchRawDelta((edgeSpeed() * seconds).coerceIn(-maxBackward, maxForward))
            }
        }
    }
}

/**
 * The neighbour whose middle the dragged card has reached, drawn with its top edge at [top], or
 * null. After trading places the same position is well short of the way back, so cards of any
 * heights can't flip back and forth under a still finger.
 */
internal fun crossedNeighbour(slot: LazyListItemInfo, top: Float, visible: List<LazyListItemInfo>): LazyListItemInfo? {
    fun middle(item: LazyListItemInfo) = item.offset + item.size / 2f
    return visible.firstOrNull { it.index == slot.index - 1 && top < middle(it) }
        ?: visible.firstOrNull { it.index == slot.index + 1 && top + slot.size > middle(it) }
}

/**
 * Pixels per second to scroll while a card's middle is at [position] in an area from 0 to
 * [areaEnd]: 0 outside the [zone] at either end, rising to [maxSpeed] at the edge and past it.
 * Negative scrolls back towards the first card.
 */
internal fun edgeScrollSpeed(position: Float, areaEnd: Float, zone: Float, maxSpeed: Float): Float {
    val fromStart = position.coerceAtLeast(0f)
    val fromEnd = (areaEnd - position).coerceAtLeast(0f)
    return when {
        fromStart < zone -> -maxSpeed * (1 - fromStart / zone)
        fromEnd < zone -> maxSpeed * (1 - fromEnd / zone)
        else -> 0f
    }
}

/** An item of the list that can be dragged by its [dragHandle]. [key] is its key in the list. */
@Composable
fun LazyItemScope.DragToReorderItem(
    state: DragToReorderState,
    key: Any,
    content: @Composable (isDragging: Boolean) -> Unit
) {
    val isDragging = key == state.draggedKey
    val modifier = if (isDragging || key == state.settlingKey) {
        Modifier.zIndex(1f).graphicsLayer { translationY = state.offsetOf(key) }
    } else {
        Modifier.animateItem()
    }
    Box(modifier) { content(isDragging) }
}

/** Makes this part of a [DragToReorderItem] the place it is dragged by. */
fun Modifier.dragHandle(state: DragToReorderState, key: Any): Modifier = pointerInput(state, key) {
    try {
        detectDragGestures(
            onDragStart = { state.start(key) },
            onDragEnd = { state.stop(key) },
            onDragCancel = { state.stop(key) },
            onDrag = { change, amount ->
                change.consume()
                state.dragBy(key, amount.y)
            }
        )
    } finally {
        // The handle left the screen mid-drag, which ends the gesture with no callback
        state.stop(key)
    }
}
