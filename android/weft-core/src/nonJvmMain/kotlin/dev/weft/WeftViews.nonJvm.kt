package dev.weft

/**
 * Zero-allocation little-endian view over a pre-allocated slot ByteArray.
 * One instance per slot is created at channel init — 0 B allocated per frame.
 */
public actual class WeftByteView internal constructor(
    internal val bytes: ByteArray,
) {
    public actual fun get(index: Int): Byte = bytes[index]

    public actual fun put(index: Int, value: Byte): WeftByteView {
        bytes[index] = value
        return this
    }

    public actual fun getInt(index: Int): Int {
        return (bytes[index].toInt() and 0xFF) or
            ((bytes[index + 1].toInt() and 0xFF) shl 8) or
            ((bytes[index + 2].toInt() and 0xFF) shl 16) or
            ((bytes[index + 3].toInt() and 0xFF) shl 24)
    }

    public actual fun putInt(index: Int, value: Int): WeftByteView {
        bytes[index] = (value and 0xFF).toByte()
        bytes[index + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[index + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[index + 3] = ((value ushr 24) and 0xFF).toByte()
        return this
    }

    public actual fun getLong(index: Int): Long {
        var r = 0L
        for (i in 0 until 8) {
            r = r or ((bytes[index + i].toLong() and 0xFFL) shl (i * 8))
        }
        return r
    }

    public actual fun putLong(index: Int, value: Long): WeftByteView {
        for (i in 0 until 8) {
            bytes[index + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
        return this
    }

    public actual fun getFloat(index: Int): Float = Float.fromBits(getInt(index))

    public actual fun putFloat(index: Int, value: Float): WeftByteView =
        putInt(index, value.toRawBits())

    public actual fun capacity(): Int = bytes.size
}

public actual class WeftIntView internal constructor(
    private val byteView: WeftByteView,
) {
    public actual fun get(index: Int): Int = byteView.getInt(index shl 2)

    public actual fun put(index: Int, value: Int): WeftIntView {
        byteView.putInt(index shl 2, value)
        return this
    }

    public actual fun capacity(): Int = byteView.capacity() ushr 2
}

private val EMPTY_BYTE_VIEW = WeftByteView(ByteArray(4))
private val EMPTY_FLOAT_VIEW = WeftFloatView(EMPTY_BYTE_VIEW)
private val EMPTY_INT_VIEW = WeftIntView(EMPTY_BYTE_VIEW)

public actual fun emptyWeftByteView(): WeftByteView = EMPTY_BYTE_VIEW
public actual fun emptyWeftFloatView(): WeftFloatView = EMPTY_FLOAT_VIEW
public actual fun emptyWeftIntView(): WeftIntView = EMPTY_INT_VIEW

public actual class WeftFloatView internal constructor(
    private val byteView: WeftByteView,
) {
    public actual fun get(index: Int): Float = byteView.getFloat(index shl 2)

    public actual fun put(index: Int, value: Float): WeftFloatView {
        byteView.putFloat(index shl 2, value)
        return this
    }

    public actual fun capacity(): Int = byteView.capacity() ushr 2
}

private val EMPTY_BYTE_VIEW = WeftByteView(ByteArray(4))
private val EMPTY_FLOAT_VIEW = WeftFloatView(EMPTY_BYTE_VIEW)
private val EMPTY_INT_VIEW = WeftIntView(EMPTY_BYTE_VIEW)

public actual fun emptyWeftByteView(): WeftByteView = EMPTY_BYTE_VIEW
public actual fun emptyWeftFloatView(): WeftFloatView = EMPTY_FLOAT_VIEW
public actual fun emptyWeftIntView(): WeftIntView = EMPTY_INT_VIEW
