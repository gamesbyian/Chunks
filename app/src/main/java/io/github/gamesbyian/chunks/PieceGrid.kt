package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.testTag

internal data class PieceCell(val first: Int, val count: Int, val shares: List<Pair<Color, Int>>)

@Composable
internal fun PieceGrid(transfer: String, cells: List<PieceCell>, background: Color) {
    if (cells.isEmpty()) return
    val count = cells.size
    val drawnCells by rememberUpdatedState(cells)
    val drawing = remember(transfer, count, background) {
        Modifier.drawWithCache {
            val grid = MouldedShapes.Grid(count, size.width, density)
            val tiles = grid.tiles(transfer)
            onDrawBehind {
                drawnCells.forEachIndexed { index, cell ->
                    drawPieceCell(cell, grid.at(index), background, tiles)
                }
            }
        }
    }
    val room = with(MouldedShapes) { Modifier.fillMaxWidth().gridRoom(count) }
    Spacer(room.testTag("whole-transfer-piece-grid").then(drawing))
}

private fun DrawScope.drawPieceCell(cell: PieceCell, at: Offset, background: Color, tiles: MouldedShapes.Tiles) =
    translate(at.x, at.y) {
        val shape = tiles.shape(cell.first)
        val solid = cell.shares.firstOrNull { it.second >= cell.count }
        drawPath(shape, solid?.first ?: background)
        if (solid == null && cell.shares.any { it.second > 0 }) clipPath(shape) {
            var left = 0f
            for ((color, count) in cell.shares) {
                if (count == 0) continue
                val width = tiles.size.width * (count.toFloat() / cell.count)
                if (count > 0) drawRect(color, Offset(left, 0f), Size(width, tiles.size.height))
                left += width
            }
        }
    }
