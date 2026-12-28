package com.lagradost.cloudstream4.desktop.player

/** How brightness and colour of a video turn into red, green and blue. [red] and [blue] are their share of the brightness. */
internal enum class ColorMatrix(val red: Double, val blue: Double) {
    Bt601(0.299, 0.114), Bt709(0.2126, 0.0722), Bt2020(0.2627, 0.0593)
}

/** What VLC says about the pictures it decodes, see [SourceFormat.read] */
internal data class SourceFormat(
    /** Four letters for how they lie in memory, such as I420 */
    val chroma: String,
    /** With the padding the decoder adds, 1920x1088 or 1920x1152 for 1080p */
    val codedWidth: Int,
    val codedHeight: Int,
    val width: Int,
    val height: Int,
    /** Null if the video does not say it */
    val matrix: ColorMatrix? = null,
    val fullRange: Boolean = false,
    /** Where the colour samples lie, VLC's number for it and 0 if the video does not say it */
    val chromaPlace: Int = 0,
    val light: LightCurve = LightCurve.Usual,
) {
    companion object {
        /** How many numbers [read] looks at, the first one is the chroma */
        const val INTS = 30

        /**
         * LibVLC only tells the size with the padding, but hands out a pointer into its own description of the pictures
         * (video_format_t, the same in every VLC 3.0), which has the rest. Null when that does not look like one.
         */
        fun read(chroma: String, ints: IntArray): SourceFormat? {
            if (ints.size < INTS || chroma.length != 4) return null
            val code = chroma.foldIndexed(0) { i, all, char -> all or ((char.code and 0xff) shl (8 * i)) }
            val (codedWidth, codedHeight) = ints[1] to ints[2]
            val (width, height) = ints[5] to ints[6]
            val isOne = ints[0] == code && ints[3] == 0 && ints[4] == 0 &&
                width in 1..codedWidth && height in 1..codedHeight && codedWidth - width <= MAX_PADDING && codedHeight - height <= MAX_PADDING &&
                ints[24] in 0..7 && ints[25] in 0..6 && ints[26] in 0..8 && ints[27] in 0..3 && ints[29] in 0..6
            if (!isOne) return null
            return SourceFormat(
                chroma, codedWidth, codedHeight, width, height,
                // VLC's AV1 decoder says 709 for HDR videos, their primaries tell that they are not
                matrix = if (ints[25] == PRIMARIES_2020 || ints[27] == 0 && LightCurve.of(ints[26]) != LightCurve.Usual) ColorMatrix.Bt2020 else listOf(null, ColorMatrix.Bt601, ColorMatrix.Bt709, ColorMatrix.Bt2020)[ints[27]],
                // One byte, what follows it is not set
                fullRange = ints[28] and 0xff == 1 || chroma.startsWith("J4"),
                chromaPlace = ints[29],
                light = LightCurve.of(ints[26]),
            )
        }

        private const val MAX_PADDING = 256
        private const val PRIMARIES_2020 = 4
    }
}

/** One of the up to three parts a picture is stored in, brightness and colours apart */
internal data class PlaneSize(val width: Int, val height: Int, val bytesPerPixel: Int) {
    val pitch: Int get() = width * bytesPerPixel
    val bytes: Int get() = pitch * height
}

/** The pictures to ask VLC for */
internal data class PictureFormat(
    val chroma: String,
    val width: Int,
    val height: Int,
    val planes: List<PlaneSize>,
    /** Null for pictures that are red, green and blue already */
    val colors: PlaneColors? = null,
) {
    companion object {
        /** VLC turns every pixel into red, green and blue itself, on the processor */
        fun rgb(width: Int, height: Int) = PictureFormat("RV32", width, height, listOf(PlaneSize(width, height, 4)))

        /** The pictures as they were decoded, for the graphics chip to turn into colours. Null when it cannot take them. */
        fun planes(source: SourceFormat): PictureFormat? {
            val kind = PlaneKind.of(source.chroma) ?: return null
            // Not another name for the same, VLC would turn full range into limited range on the way
            return planes(source, kind, source.chroma, source.width, source.height, source.fullRange)
        }

        /** The same for a picture the video chip decoded, in the size to ask for so VLC draws the subtitles, see [VideoDecoding] */
        fun chipPlanes(source: SourceFormat): PictureFormat? {
            val kind = PlaneKind.ofChip(source.chroma) ?: return null
            val (width, height) = VideoDecoding.frameSize(source.codedWidth, source.codedHeight)
            // The chip is asked for limited range, whatever the video has
            return planes(source, kind, kind.chroma, width, height, fullRange = false)
        }

        private fun planes(source: SourceFormat, kind: PlaneKind, name: String, width: Int, height: Int, fullRange: Boolean): PictureFormat? {
            if (width.toLong() * height > MAX_PIXELS) return null
            // Half a colour sample at the edge of an odd size counts as one
            val chromaWidth = (width + kind.halfWidth) shr kind.halfWidth
            val chromaHeight = (height + kind.halfHeight) shr kind.halfHeight
            val sample = if (kind.bits > 8) 2 else 1
            // What VLC's own windows assume too
            val matrix = source.matrix ?: if (source.height > 576) ColorMatrix.Bt709 else ColorMatrix.Bt601
            // The standard for these has them at the upper left pixel, VLC does not always pass on where they are
            val chromaPlace = if (source.chromaPlace == 0 && matrix == ColorMatrix.Bt2020) TOP_LEFT else source.chromaPlace
            val luma = PlaneSize(width, height, sample)
            val chroma = PlaneSize(chromaWidth, chromaHeight, if (kind.pairs) 2 * sample else sample)
            return PictureFormat(
                name, width, height,
                if (kind.pairs) listOf(luma, chroma) else listOf(luma, chroma, chroma),
                PlaneColors(kind, matrix, fullRange, chromaPlace, source.light),
            )
        }

        /** Above 4K a few pictures in memory are too much, VLC makes them smaller then */
        private const val MAX_PIXELS = 4096L * 2304
        private const val TOP_LEFT = 3
    }
}

/** The ways of storing a picture that the graphics chip can be given */
internal enum class PlaneKind(
    /** VLC's name of it */
    val chroma: String,
    val bits: Int,
    /** 1 if there is one colour sample for two pixels in that direction */
    val halfWidth: Int,
    val halfHeight: Int,
    /** Both colours in one plane */
    val pairs: Boolean = false,
    private val same: Set<String> = emptySet(),
) {
    I420("I420", 8, 1, 1, same = setOf("IYUV", "J420")),
    I422("I422", 8, 1, 0, same = setOf("J422")),
    I444("I444", 8, 0, 0, same = setOf("J444")),
    I420In10("I0AL", 10, 1, 1),
    I422In10("I2AL", 10, 1, 0),
    I444In10("I4AL", 10, 0, 0),
    I420In12("I0CL", 12, 1, 1),
    I422In12("I2CL", 12, 1, 0),
    I444In12("I4CL", 12, 0, 0),
    Nv12("NV12", 8, 1, 1, pairs = true);

    companion object {
        fun of(chroma: String): PlaneKind? = entries.firstOrNull { it.chroma == chroma || chroma in it.same }

        /** What to ask for when the picture is still in the memory of a Mac's video chip */
        fun ofChip(chroma: String): PlaneKind? = when (chroma) {
            "CVPN" -> Nv12
            // Not P010, VLC cannot draw subtitles into that
            "CVPP" -> I420In10
            else -> null
        }
    }
}

/** Everything needed to turn the planes of [kind] into red, green and blue */
internal data class PlaneColors(val kind: PlaneKind, val matrix: ColorMatrix, val fullRange: Boolean, val chromaPlace: Int = 0, val light: LightCurve = LightCurve.Usual) {
    /** The highest number a sample's memory can hold, which the graphics chip reads as 1 */
    private val highest = if (kind.bits > 8) 65535.0 else 255.0
    private val top = (1 shl kind.bits) - 1
    private val step = 1 shl (kind.bits - 8)

    /** Brightness from 0 to 1 is a sample times the first plus the second */
    val luma: Pair<Double, Double> =
        if (fullRange) highest / top to 0.0 else highest / (219 * step) to -16.0 / 219

    /** The same for a colour, from -0.5 to 0.5 */
    val chroma: Pair<Double, Double> =
        if (fullRange) highest / top to -(128.0 * step) / top else highest / (224 * step) to -128.0 / 224

    /** How much of each colour goes to red, green (from blue, then red) and blue */
    val redFromRed: Double = 2 * (1 - matrix.red)
    val blueFromBlue: Double = 2 * (1 - matrix.blue)
    private val green = 1 - matrix.red - matrix.blue
    val greenFromBlue: Double = -blueFromBlue * matrix.blue / green
    val greenFromRed: Double = -redFromRed * matrix.red / green

    /**
     * How far the colour samples lie from the middle of the pixels they are for, in samples. Most videos have them at
     * the left ones, and between the upper and lower ones.
     */
    val chromaShift: Pair<Double, Double>
        get() {
            val left = kind.halfWidth == 1 && chromaPlace in setOf(0, 1, 3, 5)
            val down = if (kind.halfHeight == 0) 0.0 else when (chromaPlace) {
                3, 4 -> 0.25
                5, 6 -> -0.25
                else -> 0.0
            }
            return (if (left) 0.25 else 0.0) to down
        }
}
