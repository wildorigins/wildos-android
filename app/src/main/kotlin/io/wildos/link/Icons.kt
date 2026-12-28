package io.wildos.link

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Wild OS line icons: a 24 grid and a 1.8 stroke. */
object Icons {
    val pc = line("M3 5h18v11H3zM8 20h8M12 16v4")
    val folder = line("M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
    val clipboard = line("M9 4h6v3H9zM7 5H5v16h14V5h-2")
    val bell = line("M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9M10.3 21a1.9 1.9 0 0 0 3.4 0")
    val message = line("M4 5h16v11H8l-4 4z")
    val bubble = line("M21 12a8 8 0 0 1-11.6 7.1L4 20l1-4.6A8 8 0 1 1 21 12z")
    val call = line("M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a2 2 0 0 1-2 2A16 16 0 0 1 3 6a2 2 0 0 1 2-2")
    val download = line("M12 4v11M7 10l5 5 5-5M5 20h14")
    val grid = line("M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z")
    val photo = line("M3 5h18v14H3zM3 16l5-5 4 4 3-3 6 6M15.5 9.5h.01")
    val play = line("M8 5v14l11-7z")
    val pause = line("M8 5v14M16 5v14")
    val previous = line("M19 5v14L9 12zM5 5v14")
    val next = line("M5 5v14l10-7zM19 5v14")
    val find = line("M12 3a6 6 0 0 1 6 6c0 4.5-6 11-6 11S6 13.5 6 9a6 6 0 0 1 6-6zM12 9h.01")
    val phone = line("M7 3h10v18H7zM11 18h2")
    val fingerprint = line("M12 11v3a8 8 0 0 1-1.5 4.7M8 9.5a4 4 0 0 1 8 0V12M5 12V9.5a7 7 0 0 1 12.7-4M19 9.5V13a12 12 0 0 1-.6 3.8M15.5 16a14 14 0 0 1-1 3.5M8.3 15a9 9 0 0 1-1.6 3.6")
    val shield = line("M12 3l7 3v5c0 5-3.5 8.5-7 10-3.5-1.5-7-5-7-10V6z")
    val battery = line("M3 8h15v8H3zM21 11v2M6 11v2")
    val plus = line("M12 5v14M5 12h14")
    val unlink = line("M9 7H7a5 5 0 0 0 0 10h2M15 7h2a5 5 0 0 1 4.6 7M8 12h3M3 3l18 18")
    val info = line("M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18zM12 11v5M12 8h.01")
    val again = line("M4 12a8 8 0 0 1 14-5.3M20 4v4h-4M20 12a8 8 0 0 1-14 5.3M4 20v-4h4")
    val bug = line("M8 8h8v9a4 4 0 0 1-8 0zM9 4l1.5 2M15 4l-1.5 2M4 12h4M16 12h4M4 18l4-2M20 18l-4-2")

    private fun line(path: String) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(addPathNodes(path), stroke = SolidColor(Color.White), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        .build()
}
