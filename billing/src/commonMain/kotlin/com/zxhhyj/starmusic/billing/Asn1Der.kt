package com.zxhhyj.starmusic.billing

/**
 * 极简 ASN.1 DER 解析器，供 X.509 证书链与 ECDSA DER 签名解码使用。
 */
internal object Asn1Der {

    const val TAG_BOOLEAN = 0x01
    const val TAG_INTEGER = 0x02
    const val TAG_BIT_STRING = 0x03
    const val TAG_OCTET_STRING = 0x04
    const val TAG_OID = 0x06
    const val TAG_UTC_TIME = 0x17
    const val TAG_GENERALIZED_TIME = 0x18
    const val TAG_SEQUENCE = 0x30
    const val TAG_CONTEXT_EXPLICIT_0 = 0xA0
    const val TAG_CONTEXT_EXPLICIT_3 = 0xA3

    data class Element(
        val tag: Int,
        val rawStart: Int,
        val rawEnd: Int,
        val content: ByteArray,
    )

    fun parseSingle(bytes: ByteArray): Element {
        val (element, next) = readAt(bytes, 0, bytes.size)
        require(next == bytes.size) { "Trailing bytes after ASN.1 element" }
        return element
    }

    fun parseSequence(bytes: ByteArray): List<Element> {
        val list = mutableListOf<Element>()
        var offset = 0
        while (offset < bytes.size) {
            val (element, next) = readAt(bytes, offset, bytes.size)
            list += element
            offset = next
        }
        return list
    }

    fun readAt(bytes: ByteArray, start: Int, limit: Int): Pair<Element, Int> {
        require(start < limit) { "Unexpected EOF in ASN.1" }
        val tag = bytes[start].toInt() and 0xFF
        require((tag and 0x1F) != 0x1F) { "Multi-byte ASN.1 tags are not supported" }
        var pos = start + 1
        require(pos < limit) { "Missing ASN.1 length" }
        val lenByte = bytes[pos++].toInt() and 0xFF
        val length = if ((lenByte and 0x80) == 0) {
            lenByte
        } else {
            val count = lenByte and 0x7F
            require(count in 1..4 && pos + count <= limit) { "Invalid ASN.1 length" }
            var acc = 0
            for (i in 0 until count) {
                acc = (acc shl 8) or (bytes[pos++].toInt() and 0xFF)
            }
            acc
        }
        val end = pos + length
        require(length >= 0 && end <= limit) { "ASN.1 element overflows container" }
        return Element(tag, start, end, bytes.copyOfRange(pos, end)) to end
    }

    fun readOid(element: Element): String {
        require(element.tag == TAG_OID && element.content.isNotEmpty()) { "Invalid OID" }
        val data = element.content
        val first = data[0].toInt() and 0xFF
        val sb = StringBuilder()
        sb.append(first / 40).append('.').append(first % 40)
        var value = 0L
        for (i in 1 until data.size) {
            val b = data[i].toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F).toLong()
            if ((b and 0x80) == 0) {
                sb.append('.').append(value)
                value = 0L
            }
        }
        return sb.toString()
    }

    fun readUnsignedInteger(element: Element): BigInt? {
        if (element.tag != TAG_INTEGER || element.content.isEmpty()) return null
        val c = element.content
        if ((c[0].toInt() and 0x80) != 0) return null
        return BigInt.fromBytes(c)
    }

    fun readBitStringBytes(element: Element): ByteArray {
        require(element.tag == TAG_BIT_STRING && element.content.isNotEmpty()) { "Invalid BIT STRING" }
        require(element.content[0] == 0.toByte()) { "Non-zero unused bits in BIT STRING" }
        return element.content.copyOfRange(1, element.content.size)
    }
}
