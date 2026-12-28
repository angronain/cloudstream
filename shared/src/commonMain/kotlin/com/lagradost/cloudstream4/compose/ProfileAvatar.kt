package com.lagradost.cloudstream4.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The pictures a profile can have, drawn here, the same on computers, phones and TVs. Saved by their place in the list, new ones only go at its end */
enum class Avatar(
    /** To be translated by whoever shows it */
    val english: String,
    val top: Color, val bottom: Color, val draw: DrawScope.() -> Unit) {
    Cat("Cat", Color(0xFF38C6B4), Color(0xFF0E7C86), { cat() }),
    Owl("Owl", Color(0xFF8E7BF0), Color(0xFF4B2FA8), { owl() }),
    Robot("Robot", Color(0xFF5AA9FF), Color(0xFF1C54B8), { robot() }),
    Ghost("Ghost", Color(0xFF4A4E8C), Color(0xFF1D1F47), { ghost() }),
    Bear("Bear", Color(0xFFFFC75F), Color(0xFFE8862E), { bear() }),
    Frog("Frog", Color(0xFFFF9FB2), Color(0xFFD9486E), { frog() }),
    Fox("Fox", Color(0xFF9BE27A), Color(0xFF3C9A4B), { fox() }),
    Penguin("Penguin", Color(0xFFBFE9FF), Color(0xFF5AAEDC), { penguin() }),
    Rocket("Rocket", Color(0xFF33407A), Color(0xFF10152F), { rocket() }),
    Moon("Moon", Color(0xFF6A5ACD), Color(0xFF241A5E), { moon() }),
    Popcorn("Popcorn", Color(0xFFFF7A6B), Color(0xFFB8232F), { popcorn() }),
    Cactus("Cactus", Color(0xFFFFB38A), Color(0xFFE0607E), { cactus() });

    /** On all of the surface there is */
    fun drawOn(scope: DrawScope) = with(scope) {
        drawRect(Brush.linearGradient(listOf(top, bottom), Offset.Zero, Offset(size.width * 0.4f, size.height)))
        // Everything is drawn on a square of 100
        scale(size.width / 100f, size.height / 100f, Offset.Zero) { draw(this) }
    }

    companion object {
        fun of(index: Int): Avatar = entries[index.mod(entries.size)]
    }
}

/** The picture of a profile. Decoration, the name next to it says who it is */
@Composable
fun ProfileAvatar(avatar: Int, size: Dp, modifier: Modifier = Modifier, corner: Dp = size * 0.22f) {
    val picture = Avatar.of(avatar)
    Canvas(modifier.size(size).clip(RoundedCornerShape(corner))) { picture.drawOn(this) }
}

private val Ink = Color(0xFF1B1D2A)

private fun DrawScope.dot(x: Float, y: Float, radius: Float, color: Color) = drawCircle(color, radius, Offset(x, y))

private fun DrawScope.oval(x: Float, y: Float, width: Float, height: Float, color: Color) =
    drawOval(color, Offset(x - width / 2, y - height / 2), Size(width, height))

private fun DrawScope.box(x: Float, y: Float, width: Float, height: Float, corner: Float, color: Color) =
    drawRoundRect(color, Offset(x, y), Size(width, height), CornerRadius(corner))

private fun DrawScope.shape(color: Color, build: Path.() -> Unit) = drawPath(Path().apply(build).apply { close() }, color)

private fun DrawScope.triangle(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float, color: Color) =
    shape(color) { moveTo(x1, y1); lineTo(x2, y2); lineTo(x3, y3) }

private fun DrawScope.line(color: Color, width: Float, build: Path.() -> Unit) =
    drawPath(Path().apply(build), color, style = Stroke(width, cap = StrokeCap.Round))

/** Two dark eyes with a light in them */
private fun DrawScope.eyes(y: Float, apart: Float, radius: Float = 4.5f, color: Color = Ink) {
    listOf(50 - apart, 50 + apart).forEach { x ->
        dot(x, y, radius, color)
        dot(x + radius * 0.3f, y - radius * 0.35f, radius * 0.3f, Color.White)
    }
}

private fun DrawScope.smile(y: Float, width: Float, color: Color = Ink, stroke: Float = 2.6f) = line(color, stroke) {
    moveTo(50 - width, y)
    quadraticTo(50f, y + width * 0.9f, 50 + width, y)
}

private fun DrawScope.cheeks(y: Float, apart: Float, color: Color) {
    oval(50 - apart, y, 11f, 7f, color)
    oval(50 + apart, y, 11f, 7f, color)
}

private fun DrawScope.cat() {
    val fur = Color(0xFFFFF3E2)
    triangle(20f, 52f, 23f, 17f, 50f, 38f, fur)
    triangle(80f, 52f, 77f, 17f, 50f, 38f, fur)
    triangle(26f, 42f, 28f, 26f, 40f, 36f, Color(0xFFFFB5B5))
    triangle(74f, 42f, 72f, 26f, 60f, 36f, Color(0xFFFFB5B5))
    oval(50f, 60f, 64f, 54f, fur)
    eyes(56f, 14f, 5f)
    triangle(46f, 64f, 54f, 64f, 50f, 69f, Color(0xFFFF8A8A))
    line(Ink, 2.4f) { moveTo(50f, 69f); quadraticTo(46f, 76f, 40f, 72f) }
    line(Ink, 2.4f) { moveTo(50f, 69f); quadraticTo(54f, 76f, 60f, 72f) }
    listOf(-1f, 1f).forEach { side ->
        line(Ink.copy(alpha = 0.45f), 1.6f) { moveTo(50 + side * 24, 65f); lineTo(50 + side * 38, 62f) }
        line(Ink.copy(alpha = 0.45f), 1.6f) { moveTo(50 + side * 24, 70f); lineTo(50 + side * 38, 72f) }
    }
}

private fun DrawScope.owl() {
    val feathers = Color(0xFF3A2475)
    triangle(22f, 40f, 22f, 18f, 46f, 30f, feathers)
    triangle(78f, 40f, 78f, 18f, 54f, 30f, feathers)
    oval(50f, 60f, 62f, 70f, feathers)
    oval(50f, 78f, 40f, 40f, Color(0xFFCDBBFF))
    listOf(36f, 64f).forEach { dot(it, 46f, 15f, Color(0xFFFFE9A8)) }
    listOf(36f, 64f).forEach { dot(it, 46f, 10.5f, Color.White) }
    eyes(46f, 14f, 6f)
    triangle(44f, 54f, 56f, 54f, 50f, 65f, Color(0xFFFFA63D))
}

private fun DrawScope.robot() {
    val metal = Color(0xFFE9F1FB)
    line(metal, 4f) { moveTo(50f, 30f); lineTo(50f, 18f) }
    dot(50f, 16f, 5f, Color(0xFFFFCF4A))
    box(13f, 48f, 10f, 20f, 4f, Color(0xFFB9CCE6))
    box(77f, 48f, 10f, 20f, 4f, Color(0xFFB9CCE6))
    box(20f, 30f, 60f, 54f, 14f, metal)
    box(28f, 40f, 44f, 22f, 11f, Color(0xFF17315F))
    listOf(40f, 60f).forEach { dot(it, 51f, 5f, Color(0xFF6BF0E0)) }
    listOf(38f, 46f, 54f).forEach { box(it, 69f, 6f, 6f, 2f, Color(0xFF7D95B8)) }
}

private fun DrawScope.ghost() {
    dot(18f, 24f, 1.8f, Color(0xFFFFE08A)); dot(82f, 34f, 2.2f, Color(0xFFFFE08A)); dot(74f, 16f, 1.6f, Color(0xFFFFE08A))
    shape(Color(0xFFF4F5FF)) {
        moveTo(24f, 84f); lineTo(24f, 48f)
        cubicTo(24f, 12f, 76f, 12f, 76f, 48f)
        lineTo(76f, 84f)
        quadraticTo(69f, 74f, 63f, 82f); quadraticTo(56f, 90f, 50f, 82f)
        quadraticTo(43f, 74f, 37f, 82f); quadraticTo(30f, 90f, 24f, 84f)
    }
    eyes(48f, 11f, 5f)
    cheeks(57f, 18f, Color(0xFFFFB9D2))
    oval(50f, 61f, 9f, 11f, Ink)
}

private fun DrawScope.bear() {
    val fur = Color(0xFF8A5333)
    listOf(27f, 73f).forEach { dot(it, 33f, 13f, fur); dot(it, 33f, 7f, Color(0xFFD79A6B)) }
    oval(50f, 58f, 62f, 58f, fur)
    oval(50f, 69f, 32f, 26f, Color(0xFFF1CFA6))
    eyes(51f, 14f, 4.6f)
    oval(50f, 63f, 11f, 8f, Ink)
    smile(70f, 7f)
}

private fun DrawScope.frog() {
    val skin = Color(0xFF6CC551)
    listOf(31f, 69f).forEach { dot(it, 36f, 15f, skin) }
    oval(50f, 62f, 70f, 50f, skin)
    listOf(31f, 69f).forEach { dot(it, 36f, 9.5f, Color.White) }
    eyes(37f, 19f, 5.5f)
    cheeks(63f, 25f, Color(0xFFFF9C8F))
    smile(65f, 16f, stroke = 3f)
}

private fun DrawScope.fox() {
    val fur = Color(0xFFF07F34)
    triangle(17f, 52f, 19f, 14f, 46f, 36f, fur)
    triangle(83f, 52f, 81f, 14f, 54f, 36f, fur)
    triangle(24f, 38f, 25f, 24f, 36f, 34f, Color(0xFF5A2E1E))
    triangle(76f, 38f, 75f, 24f, 64f, 34f, Color(0xFF5A2E1E))
    shape(fur) { moveTo(16f, 48f); quadraticTo(50f, 20f, 84f, 48f); quadraticTo(76f, 74f, 50f, 88f); quadraticTo(24f, 74f, 16f, 48f) }
    shape(Color.White) { moveTo(17f, 52f); quadraticTo(40f, 54f, 50f, 72f); lineTo(50f, 88f); quadraticTo(24f, 76f, 17f, 52f) }
    shape(Color.White) { moveTo(83f, 52f); quadraticTo(60f, 54f, 50f, 72f); lineTo(50f, 88f); quadraticTo(76f, 76f, 83f, 52f) }
    eyes(54f, 15f, 4.6f)
    oval(50f, 84f, 10f, 8f, Ink)
}

private fun DrawScope.penguin() {
    oval(50f, 62f, 64f, 82f, Color(0xFF24304F))
    oval(39f, 50f, 28f, 32f, Color.White)
    oval(61f, 50f, 28f, 32f, Color.White)
    oval(50f, 76f, 44f, 44f, Color.White)
    eyes(47f, 11f, 4.6f)
    triangle(42f, 56f, 58f, 56f, 50f, 65f, Color(0xFFFFA63D))
    cheeks(60f, 17f, Color(0xFFFFC2CF))
}

private fun DrawScope.rocket() {
    listOf(Offset(20f, 22f), Offset(80f, 18f), Offset(84f, 58f), Offset(16f, 66f), Offset(30f, 44f)).forEachIndexed { i, at -> drawCircle(Color(0xFFFFE9A8), 1.4f + i % 3 * 0.5f, at) }
    shape(Color(0xFFFFB02E)) { moveTo(41f, 70f); quadraticTo(50f, 104f, 59f, 70f) }
    shape(Color(0xFFFFE27A)) { moveTo(45f, 70f); quadraticTo(50f, 90f, 55f, 70f) }
    triangle(36f, 50f, 22f, 74f, 38f, 70f, Color(0xFFE4475B))
    triangle(64f, 50f, 78f, 74f, 62f, 70f, Color(0xFFE4475B))
    shape(Color(0xFFF1F4FB)) { moveTo(50f, 12f); cubicTo(70f, 28f, 68f, 56f, 62f, 72f); lineTo(38f, 72f); cubicTo(32f, 56f, 30f, 28f, 50f, 12f) }
    shape(Color(0xFFE4475B)) { moveTo(50f, 12f); quadraticTo(60f, 20f, 63f, 30f); lineTo(37f, 30f); quadraticTo(40f, 20f, 50f, 12f) }
    dot(50f, 46f, 10f, Color(0xFF8EA3C8)); dot(50f, 46f, 7.5f, Color(0xFF57D2F2))
}

private fun DrawScope.moon() {
    listOf(Offset(22f, 26f), Offset(80f, 24f), Offset(84f, 70f), Offset(18f, 74f)).forEachIndexed { i, at -> drawCircle(Color.White.copy(alpha = 0.8f), 1.5f + i % 2, at) }
    dot(50f, 51f, 31f, Color(0xFFFFE7A3))
    dot(36f, 36f, 5f, Color(0xFFF0CE7A)); dot(66f, 70f, 6f, Color(0xFFF0CE7A)); dot(70f, 40f, 3.5f, Color(0xFFF0CE7A))
    listOf(39f, 61f).forEach { x -> line(Ink, 2.8f) { moveTo(x - 5, 51f); quadraticTo(x, 56f, x + 5, 51f) } }
    cheeks(60f, 18f, Color(0xFFFFB59A))
    smile(62f, 7f)
}

private fun DrawScope.popcorn() {
    val corn = Color(0xFFFFF1C9)
    listOf(Offset(30f, 38f), Offset(44f, 29f), Offset(60f, 30f), Offset(71f, 39f), Offset(50f, 40f), Offset(38f, 43f), Offset(62f, 43f))
        .forEachIndexed { i, at -> drawCircle(if (i % 2 == 0) corn else Color(0xFFFFE39A), 10.5f, at) }
    shape(Color.White) { moveTo(22f, 46f); lineTo(78f, 46f); lineTo(70f, 90f); lineTo(30f, 90f) }
    shape(Color(0xFFE4475B)) { moveTo(33f, 46f); lineTo(44f, 46f); lineTo(46f, 90f); lineTo(38f, 90f) }
    shape(Color(0xFFE4475B)) { moveTo(56f, 46f); lineTo(67f, 46f); lineTo(62f, 90f); lineTo(54f, 90f) }
    eyes(62f, 10f, 4.4f)
    smile(70f, 7f)
}

private fun DrawScope.cactus() {
    val green = Color(0xFF3FA66B)
    dot(78f, 24f, 9f, Color(0xFFFFE27A))
    line(green, 11f) { moveTo(38f, 60f); lineTo(24f, 60f); lineTo(24f, 44f) }
    line(green, 11f) { moveTo(62f, 54f); lineTo(76f, 54f); lineTo(76f, 42f) }
    box(34f, 20f, 32f, 66f, 16f, green)
    listOf(Offset(42f, 32f), Offset(58f, 34f), Offset(42f, 72f), Offset(58f, 70f)).forEach { drawCircle(Color(0xFFBFF0CC), 1.5f, it) }
    eyes(48f, 8f, 4.2f)
    smile(56f, 6f)
    dot(50f, 19f, 5f, Color(0xFFFF6F91)); dot(45f, 22f, 4f, Color(0xFFFF9CB3)); dot(55f, 22f, 4f, Color(0xFFFF9CB3))
    shape(Color(0xFFB5553C)) { moveTo(28f, 80f); lineTo(72f, 80f); lineTo(68f, 104f); lineTo(32f, 104f) }
}
