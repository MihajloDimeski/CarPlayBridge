package com.example.carplaybridge

/**
 * Parses USB HID Touch Screen report descriptors (from GET /info hidDevices)
 * and decodes incoming CarPlay hidSendReport binary payloads (e.g. 12-byte 7090P reports)
 * into normalized CarPlayTouchEvent coordinates in 1152x432 display space.
 */
class HidTouchParser {

    companion object {
        private const val LOG_TAG = "HID"
    }

    data class BitField(
        val bitOffset: Int,
        val bitSize: Int,
        val logicalMin: Int,
        val logicalMax: Int
    )

    data class TouchSchema(
        val hasReportId: Boolean,
        val expectedReportId: Int,
        val tipField: BitField?,
        val xField: BitField?,
        val yField: BitField?,
        val totalReportBits: Int
    )

    @Volatile
    var touchDeviceUuid: String = "0"
        private set

    @Volatile
    private var schema: TouchSchema? = null

    private var wasTouching: Boolean = false
    private var lastX: Float = VideoStreamEncoder.VIDEO_WIDTH / 2f
    private var lastY: Float = VideoStreamEncoder.VIDEO_HEIGHT / 2f
    private var loggedReportCount: Int = 0

    fun loadDescriptor(uuid: String, descriptor: ByteArray) {
        touchDeviceUuid = uuid
        val parsed = parseHidDescriptor(descriptor)
        schema = parsed
        BridgeLog.i(
            LOG_TAG,
            "Loaded HID Touch descriptor (uuid=$uuid, ${descriptor.size}B): " +
                "hasReportId=${parsed.hasReportId}(id=${parsed.expectedReportId}) " +
                "tip=${parsed.tipField} x=${parsed.xField} y=${parsed.yField} " +
                "totalBits=${parsed.totalReportBits} (${(parsed.totalReportBits + 7) / 8}B)"
        )
        BridgeLog.d(LOG_TAG, "HID Touch descriptor HEX: ${descriptor.toHexString()}")
    }

    fun parseTouchReport(report: ByteArray): CarPlayTouchEvent? {
        if (report.isEmpty()) return null

        val s = schema
        val tipPressed: Boolean
        val mappedX: Float
        val mappedY: Float
        var rawXDebug = 0
        var rawYDebug = 0

        if (s != null && s.xField != null && s.yField != null &&
            report.size * 8 >= (s.yField.bitOffset + s.yField.bitSize)
        ) {
            if (s.hasReportId && s.expectedReportId != 0) {
                val rid = report[0].toInt() and 0xFF
                if (rid != s.expectedReportId) {
                    if (loggedReportCount < 10) {
                        loggedReportCount++
                        BridgeLog.d(LOG_TAG, "Ignoring HID report with reportId=$rid (expected ${s.expectedReportId}) HEX=${report.toHexString()}")
                    }
                    return null
                }
            }

            val tipVal = s.tipField?.let { readUnsignedBitsLE(report, it.bitOffset, it.bitSize) } ?: 1
            tipPressed = tipVal != 0

            val rawX = readUnsignedBitsLE(report, s.xField.bitOffset, s.xField.bitSize)
            val rawY = readUnsignedBitsLE(report, s.yField.bitOffset, s.yField.bitSize)
            rawXDebug = rawX
            rawYDebug = rawY

            val xMin = s.xField.logicalMin
            val xMax = s.xField.logicalMax.coerceAtLeast(xMin + 1)
            val yMin = s.yField.logicalMin
            val yMax = s.yField.logicalMax.coerceAtLeast(yMin + 1)

            val normX = ((rawX - xMin).toFloat() / (xMax - xMin).toFloat()).coerceIn(0f, 1f)
            val normY = ((rawY - yMin).toFloat() / (yMax - yMin).toFloat()).coerceIn(0f, 1f)
            mappedX = normX * VideoStreamEncoder.VIDEO_WIDTH
            mappedY = normY * VideoStreamEncoder.VIDEO_HEIGHT
        } else {
            // Fallback heuristic if descriptor wasn't parsed:
            // Common 12B CarPlay 2-contact layout: [slot/id][tip][xLo][xHi][yLo][yHi] or [tip][xLo][xHi][yLo][yHi]
            val decoded = decodeFallbackReport(report) ?: return null
            tipPressed = decoded.first
            mappedX = decoded.second
            mappedY = decoded.third
            rawXDebug = mappedX.toInt()
            rawYDebug = mappedY.toInt()
        }

        val action = when {
            tipPressed && !wasTouching -> TouchAction.DOWN
            tipPressed && wasTouching -> TouchAction.MOVE
            !tipPressed && wasTouching -> TouchAction.UP
            else -> {
                if (loggedReportCount < 6) {
                    loggedReportCount++
                    BridgeLog.d(LOG_TAG, "HID RX idle (${report.size}B) HEX=${report.toHexString()} raw=($rawXDebug,$rawYDebug)")
                }
                return null
            }
        }

        wasTouching = tipPressed
        val finalX = if (action == TouchAction.UP && rawXDebug == 0 && rawYDebug == 0) lastX else mappedX
        val finalY = if (action == TouchAction.UP && rawXDebug == 0 && rawYDebug == 0) lastY else mappedY
        lastX = finalX
        lastY = finalY

        if (loggedReportCount < 15 || action == TouchAction.DOWN || action == TouchAction.UP) {
            loggedReportCount++
            BridgeLog.i(
                LOG_TAG,
                "HID TOUCH ${action.name} raw=($rawXDebug,$rawYDebug) -> (${finalX.toInt()},${finalY.toInt()}) HEX=${report.toHexString()}"
            )
        }

        return CarPlayTouchEvent(
            action = action,
            x = finalX,
            y = finalY,
            sourceWidth = VideoStreamEncoder.VIDEO_WIDTH,
            sourceHeight = VideoStreamEncoder.VIDEO_HEIGHT
        )
    }

    private fun decodeFallbackReport(report: ByteArray): Triple<Boolean, Float, Float>? {
        if (report.size < 5) return null
        val (tip, rawX, rawY) = if (report.size == 12) {
            // Try 2-contact 6-byte layout [id][tip][xLo][xHi][yLo][yHi]
            val t = (report[1].toInt() and 0x01) != 0 || (report[0].toInt() and 0x01) != 0
            val x = (report[2].toInt() and 0xFF) or ((report[3].toInt() and 0xFF) shl 8)
            val y = (report[4].toInt() and 0xFF) or ((report[5].toInt() and 0xFF) shl 8)
            Triple(t, x, y)
        } else {
            val off = if (report.size >= 6 && (report[0].toInt() and 0xFF) in 1..4) 1 else 0
            val t = (report[off].toInt() and 0x01) != 0
            val x = (report[off + 1].toInt() and 0xFF) or ((report[off + 2].toInt() and 0xFF) shl 8)
            val y = (report[off + 3].toInt() and 0xFF) or ((report[off + 4].toInt() and 0xFF) shl 8)
            Triple(t, x, y)
        }
        val mx = when {
            rawX <= VideoStreamEncoder.VIDEO_WIDTH -> rawX.toFloat()
            rawX <= 4095 -> (rawX / 4095f) * VideoStreamEncoder.VIDEO_WIDTH
            else -> (rawX / 32767f) * VideoStreamEncoder.VIDEO_WIDTH
        }
        val my = when {
            rawY <= VideoStreamEncoder.VIDEO_HEIGHT -> rawY.toFloat()
            rawY <= 4095 -> (rawY / 4095f) * VideoStreamEncoder.VIDEO_HEIGHT
            else -> (rawY / 32767f) * VideoStreamEncoder.VIDEO_HEIGHT
        }
        return Triple(tip, mx, my)
    }

    /**
     * Parses a standard USB HID Report Descriptor to locate the first Touch Contact's
     * Tip Switch (Page 0x0D, Usage 0x42), X (Page 0x01, Usage 0x30), and Y (Page 0x01, Usage 0x31).
     */
    private fun parseHidDescriptor(desc: ByteArray): TouchSchema {
        var usagePage = 0
        var logicalMin = 0
        var logicalMax = 0
        var reportSize = 0
        var reportCount = 0
        var hasReportId = false
        var activeReportId = 0
        var firstTouchReportId = 0

        var localUsages = ArrayList<Int>()
        var localUsageMin = -1
        var localUsageMax = -1

        var bitPos = 0
        var tipField: BitField? = null
        var inRangeField: BitField? = null
        var xField: BitField? = null
        var yField: BitField? = null

        var i = 0
        while (i < desc.size) {
            val prefix = desc[i].toInt() and 0xFF
            i++
            if (prefix == 0xFE) {
                // Long item
                if (i + 2 > desc.size) break
                val dataLen = desc[i].toInt() and 0xFF
                i += 2 + dataLen
                continue
            }
            val sizeCode = prefix and 0x03
            val dataLen = if (sizeCode == 3) 4 else sizeCode
            val itemType = (prefix ushr 2) and 0x03 // 0=Main, 1=Global, 2=Local
            val itemTag = (prefix ushr 4) and 0x0F

            if (i + dataLen > desc.size) break
            var unsignedVal = 0
            for (b in 0 until dataLen) {
                unsignedVal = unsignedVal or ((desc[i + b].toInt() and 0xFF) shl (8 * b))
            }
            val signedVal = when (dataLen) {
                1 -> desc[i].toInt()
                2 -> (desc[i].toInt() and 0xFF) or (desc[i + 1].toInt() shl 8)
                4 -> unsignedVal
                else -> 0
            }
            i += dataLen

            when (itemType) {
                1 -> { // Global
                    when (itemTag) {
                        0x0 -> usagePage = unsignedVal
                        0x1 -> logicalMin = signedVal
                        0x2 -> logicalMax = unsignedVal // Touch coordinates are unsigned 0..max
                        0x7 -> reportSize = unsignedVal
                        0x8 -> { // Report ID
                            if (!hasReportId) {
                                hasReportId = true
                                firstTouchReportId = unsignedVal
                            }
                            if (activeReportId != unsignedVal) {
                                activeReportId = unsignedVal
                                bitPos = 8 // Report ID occupies byte 0
                            }
                        }
                        0x9 -> reportCount = unsignedVal
                    }
                }
                2 -> { // Local
                    when (itemTag) {
                        0x0 -> localUsages.add(unsignedVal)
                        0x1 -> localUsageMin = unsignedVal
                        0x2 -> localUsageMax = unsignedVal
                    }
                }
                0 -> { // Main
                    when (itemTag) {
                        0x8 -> { // Input
                            val isConstant = (unsignedVal and 0x01) != 0
                            if (!isConstant && (!hasReportId || activeReportId == firstTouchReportId)) {
                                for (idx in 0 until reportCount) {
                                    val usage = when {
                                        idx < localUsages.size -> localUsages[idx]
                                        localUsages.isNotEmpty() -> localUsages.last()
                                        localUsageMin >= 0 && localUsageMax >= localUsageMin ->
                                            (localUsageMin + idx).coerceAtMost(localUsageMax)
                                        else -> -1
                                    }
                                    val fieldBitOffset = bitPos + idx * reportSize
                                    if (usagePage == 0x0D && (usage == 0x42 || usage == 0x33) && tipField == null) {
                                        tipField = BitField(fieldBitOffset, reportSize, logicalMin, logicalMax)
                                    } else if (usagePage == 0x0D && usage == 0x32 && inRangeField == null) {
                                        inRangeField = BitField(fieldBitOffset, reportSize, logicalMin, logicalMax)
                                    } else if (usagePage == 0x01 && usage == 0x30 && xField == null) {
                                        xField = BitField(fieldBitOffset, reportSize, logicalMin, logicalMax)
                                    } else if (usagePage == 0x01 && usage == 0x31 && yField == null) {
                                        yField = BitField(fieldBitOffset, reportSize, logicalMin, logicalMax)
                                    }
                                }
                            }
                            bitPos += reportSize * reportCount
                        }
                        0x9, 0xB, 0xA, 0xC -> {
                            // Output, Feature, Collection, End Collection
                        }
                    }
                    // Clear local items after every Main item per USB HID spec
                    localUsages = ArrayList()
                    localUsageMin = -1
                    localUsageMax = -1
                }
            }
        }

        return TouchSchema(
            hasReportId = hasReportId,
            expectedReportId = firstTouchReportId,
            tipField = tipField ?: inRangeField,
            xField = xField,
            yField = yField,
            totalReportBits = bitPos
        )
    }

    private fun readUnsignedBitsLE(data: ByteArray, bitOffset: Int, bitSize: Int): Int {
        var result = 0
        for (bit in 0 until bitSize) {
            val absBit = bitOffset + bit
            val byteIdx = absBit ushr 3
            val bitInByte = absBit and 7
            if (byteIdx >= data.size) break
            val v = (data[byteIdx].toInt() ushr bitInByte) and 1
            result = result or (v shl bit)
        }
        return result
    }
}
