package com.zxhhyj.starmusic.billing

/**
 * 轻量级无符号大整数（16 位 limb 小端序），用于纯 Kotlin P-256 ECDSA 与 RSA 验签。
 * 不引入 JVM BigInteger 或原生 OpenSSL 头依赖，确保 jvm / linuxX64 / mingwX64 行为一致。
 */
internal class BigInt private constructor(
    /** 小端序 limb 数组，每个元素范围为 0..0xFFFF，无前导 0 limb。 */
    private val limbs: IntArray,
) : Comparable<BigInt> {

    val isZero: Boolean get() = limbs.isEmpty()
    val isOne: Boolean get() = limbs.size == 1 && limbs[0] == 1
    val isOdd: Boolean get() = limbs.isNotEmpty() && (limbs[0] and 1) == 1

    val bitLength: Int
        get() {
            if (limbs.isEmpty()) return 0
            val top = limbs.last()
            return (limbs.size - 1) * 16 + (32 - top.countLeadingZeroBits())
        }

    fun testBit(index: Int): Boolean {
        if (index < 0) return false
        val limbIndex = index ushr 4
        if (limbIndex >= limbs.size) return false
        return ((limbs[limbIndex] ushr (index and 15)) and 1) != 0
    }

    override fun compareTo(other: BigInt): Int {
        if (limbs.size != other.limbs.size) return limbs.size.compareTo(other.limbs.size)
        for (i in limbs.indices.reversed()) {
            if (limbs[i] != other.limbs[i]) return limbs[i].compareTo(other.limbs[i])
        }
        return 0
    }

    override fun equals(other: Any?): Boolean = other is BigInt && compareTo(other) == 0
    override fun hashCode(): Int = limbs.contentHashCode()

    operator fun plus(other: BigInt): BigInt {
        val maxLen = maxOf(limbs.size, other.limbs.size)
        val out = IntArray(maxLen + 1)
        var carry = 0L
        for (i in 0 until maxLen) {
            val a = if (i < limbs.size) limbs[i].toLong() else 0L
            val b = if (i < other.limbs.size) other.limbs[i].toLong() else 0L
            val sum = a + b + carry
            out[i] = (sum and LIMB_MASK).toInt()
            carry = sum ushr 16
        }
        out[maxLen] = carry.toInt()
        return fromLimbs(out)
    }

    operator fun minus(other: BigInt): BigInt {
        require(this >= other) { "BigInt subtraction underflow" }
        val out = IntArray(limbs.size)
        var borrow = 0L
        for (i in limbs.indices) {
            val a = limbs[i].toLong()
            val b = if (i < other.limbs.size) other.limbs[i].toLong() else 0L
            var diff = a - b - borrow
            if (diff < 0) {
                diff += LIMB_BASE
                borrow = 1L
            } else {
                borrow = 0L
            }
            out[i] = diff.toInt()
        }
        return fromLimbs(out)
    }

    operator fun times(other: BigInt): BigInt {
        if (isZero || other.isZero) return ZERO
        val out = IntArray(limbs.size + other.limbs.size)
        for (i in limbs.indices) {
            val a = limbs[i].toLong()
            var carry = 0L
            for (j in other.limbs.indices) {
                val prod = a * other.limbs[j].toLong() + out[i + j].toLong() + carry
                out[i + j] = (prod and LIMB_MASK).toInt()
                carry = prod ushr 16
            }
            out[i + other.limbs.size] += carry.toInt()
        }
        return fromLimbs(out)
    }

    fun shiftLeft(bits: Int): BigInt {
        if (isZero || bits <= 0) return this
        val wordShift = bits ushr 4
        val bitShift = bits and 15
        val extra = if (bitShift == 0) 0 else 1
        val out = IntArray(limbs.size + wordShift + extra)
        if (bitShift == 0) {
            limbs.copyInto(out, wordShift)
        } else {
            var carry = 0
            for (i in limbs.indices) {
                val v = (limbs[i] shl bitShift) or carry
                out[i + wordShift] = v and 0xFFFF
                carry = v ushr 16
            }
            out[limbs.size + wordShift] = carry
        }
        return fromLimbs(out)
    }

    fun shiftRight(bits: Int): BigInt {
        if (isZero || bits <= 0) return this
        val wordShift = bits ushr 4
        if (wordShift >= limbs.size) return ZERO
        val bitShift = bits and 15
        val newLen = limbs.size - wordShift
        val out = IntArray(newLen)
        if (bitShift == 0) {
            limbs.copyInto(out, 0, wordShift, limbs.size)
        } else {
            val invShift = 16 - bitShift
            for (i in 0 until newLen) {
                val low = limbs[i + wordShift] ushr bitShift
                val high = if (i + wordShift + 1 < limbs.size) (limbs[i + wordShift + 1] shl invShift) and 0xFFFF else 0
                out[i] = low or high
            }
        }
        return fromLimbs(out)
    }

    fun divRem(divisor: BigInt): Pair<BigInt, BigInt> {
        require(!divisor.isZero) { "Division by zero" }
        val cmp = compareTo(divisor)
        if (cmp < 0) return ZERO to this
        if (cmp == 0) return ONE to ZERO

        val qLimbs = IntArray(limbs.size)
        var rem = ZERO
        for (bit in (bitLength - 1) downTo 0) {
            rem = rem.shiftLeft(1)
            if (testBit(bit)) {
                rem = if (rem.isZero) ONE else IntArray(rem.limbs.size).also {
                    rem.limbs.copyInto(it)
                    it[0] = it[0] or 1
                }.let(::fromLimbs)
            }
            if (rem >= divisor) {
                rem -= divisor
                qLimbs[bit ushr 4] = qLimbs[bit ushr 4] or (1 shl (bit and 15))
            }
        }
        return fromLimbs(qLimbs) to rem
    }

    infix fun mod(modulus: BigInt): BigInt = divRem(modulus).second

    fun modAdd(other: BigInt, modulus: BigInt): BigInt {
        val a = if (this >= modulus) this mod modulus else this
        val b = if (other >= modulus) other mod modulus else other
        val sum = a + b
        return if (sum >= modulus) sum - modulus else sum
    }

    fun modSub(other: BigInt, modulus: BigInt): BigInt {
        val a = if (this >= modulus) this mod modulus else this
        val b = if (other >= modulus) other mod modulus else other
        return if (a >= b) a - b else (modulus - b) + a
    }

    fun modMul(other: BigInt, modulus: BigInt): BigInt = (this * other) mod modulus

    fun modPow(exponent: BigInt, modulus: BigInt): BigInt {
        require(!modulus.isZero)
        if (modulus.isOne) return ZERO
        var result = ONE
        var base = this mod modulus
        for (i in 0 until exponent.bitLength) {
            if (exponent.testBit(i)) {
                result = result.modMul(base, modulus)
            }
            base = base.modMul(base, modulus)
        }
        return result
    }

    fun modInverse(modulus: BigInt): BigInt {
        require(!modulus.isZero)
        var t = ZERO
        var tNeg = false
        var newT = ONE
        var newTNeg = false
        var r = modulus
        var newR = this mod modulus
        if (newR.isZero) throw ArithmeticException("BigInt not invertible")

        while (!newR.isZero) {
            val (q, rem) = r.divRem(newR)
            val qt = q * newT
            // (t, tNeg) - q * (newT, newTNeg)
            val (nextT, nextTNeg) = signedSub(t, tNeg, qt, newTNeg)
            t = newT
            tNeg = newTNeg
            newT = nextT
            newTNeg = nextTNeg
            r = newR
            newR = rem
        }
        if (!r.isOne) throw ArithmeticException("BigInt not invertible")
        return if (tNeg) modulus - (t mod modulus) else t mod modulus
    }

    fun toByteArray(): ByteArray {
        if (limbs.isEmpty()) return byteArrayOf(0)
        val raw = ByteArray(limbs.size * 2)
        for (i in limbs.indices) {
            val v = limbs[i]
            val pos = raw.size - 1 - i * 2
            raw[pos] = (v and 0xFF).toByte()
            raw[pos - 1] = ((v ushr 8) and 0xFF).toByte()
        }
        var firstNonZero = 0
        while (firstNonZero < raw.size - 1 && raw[firstNonZero] == 0.toByte()) {
            firstNonZero++
        }
        return raw.copyOfRange(firstNonZero, raw.size)
    }

    fun toFixedBytes(size: Int): ByteArray {
        val raw = toByteArray()
        if (raw.size == size) return raw
        require(raw.size < size) { "Value exceeds $size bytes" }
        val out = ByteArray(size)
        raw.copyInto(out, size - raw.size)
        return out
    }

    companion object {
        private const val LIMB_BASE = 1L shl 16
        private const val LIMB_MASK = 0xFFFFL

        val ZERO = BigInt(IntArray(0))
        val ONE = BigInt(intArrayOf(1))
        val TWO = BigInt(intArrayOf(2))
        val THREE = BigInt(intArrayOf(3))

        private fun fromLimbs(limbs: IntArray): BigInt {
            var end = limbs.size
            while (end > 0 && limbs[end - 1] == 0) end--
            return if (end == 0) ZERO else BigInt(if (end == limbs.size) limbs else limbs.copyOf(end))
        }

        fun fromBytes(bytes: ByteArray): BigInt {
            var start = 0
            while (start < bytes.size && bytes[start] == 0.toByte()) start++
            if (start == bytes.size) return ZERO
            val len = bytes.size - start
            val limbCount = (len + 1) / 2
            val limbs = IntArray(limbCount)
            for (i in 0 until len) {
                val b = bytes[bytes.size - 1 - i].toInt() and 0xFF
                val idx = i ushr 1
                limbs[idx] = if ((i and 1) == 0) b else limbs[idx] or (b shl 8)
            }
            return fromLimbs(limbs)
        }

        fun fromHex(hex: String): BigInt {
            val clean = hex.trim().lowercase().removePrefix("0x")
            if (clean.isEmpty()) return ZERO
            val padded = if (clean.length % 2 == 1) "0$clean" else clean
            val bytes = ByteArray(padded.length / 2) { i ->
                ((hexVal(padded[i * 2]) shl 4) or hexVal(padded[i * 2 + 1])).toByte()
            }
            return fromBytes(bytes)
        }

        private fun hexVal(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            else -> throw IllegalArgumentException("Invalid hex char: $c")
        }

        private fun signedSub(
            a: BigInt,
            aNeg: Boolean,
            b: BigInt,
            bNeg: Boolean,
        ): Pair<BigInt, Boolean> {
            // a - b = a + (-b)
            val effBNeg = !b.isZero && !bNeg
            if (a.isZero) return b to effBNeg
            if (b.isZero) return a to aNeg
            return if (aNeg == effBNeg) {
                (a + b) to aNeg
            } else {
                if (a >= b) {
                    val diff = a - b
                    diff to (if (diff.isZero) false else aNeg)
                } else {
                    val diff = b - a
                    diff to effBNeg
                }
            }
        }
    }
}
