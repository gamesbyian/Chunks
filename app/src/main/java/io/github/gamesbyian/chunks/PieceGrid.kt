package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag

internal data class PieceCell(val first: Int, val count: Int, val shares: List<Pair<Color, Int>>)

@Composable
internal fun PieceGrid(transfer: String, cells: List<PieceCell>, background: Color) {
    if (cells.isEmpty()) return
    val room = with(MouldedShapes) { Modifier.fillMaxWidth().gridRoom(cells.size) }
    Canvas(room.testTag("whole-transfer-piece-grid").drawWithCache {
        val grid = MouldedShapes.Grid(cells.size, size.width, density)
        val tiles = grid.tiles(transfer)
        val shares = cells.map { cell -> cell.shares.map { (color, count) ->
            color to count.toFloat() / cell.count
        }.toTypedArray() }
        onDrawBehind {
            cells.forEachIndexed { index, cell ->
                with(tiles) { drawTile(cell.first, grid.at(index), background, *shares[index]) }
            }
        }
    }) {}
}
