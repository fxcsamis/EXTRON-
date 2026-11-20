package com.jarvis.assistant.shizuku.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin BoringSSL-compatible implementation of SPAKE2 on Ed25519 (`spake25519`),
 * plus RFC 5869 HKDF-SHA256 used by Android 11+ Wireless ADB Pairing (`adbd`).
 *
 * Implements the exact points M & N, cofactor-clearing `left_shift_3` / `kOrder`
 * adjustment, little-endian 32-byte point compression, and SHA-512 length-prefixed
 * transcript from BoringSSL `spake25519.cc`.
 */
object Spake25519 {

    enum class Role { ALICE, BOB }

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow(
        P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)),
        P
    )
    private val EXP_P_MINUS_5_OVER_8: BigInteger = P.subtract(BigInteger.valueOf(5))
        .divide(BigInteger.valueOf(8))

    private data class Point(val x: BigInteger, val y: BigInteger)

    // Edwards25519 base point B (RFC 8032 Section 5.1)
    private val BASE = Point(
        x = BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202"),
        y = BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960")
    )

    // BoringSSL SPAKE2 M point ("edwards25519 point generation seed (M)")
    private val M = Point(
        x = BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
        y = BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114")
    )

    // BoringSSL SPAKE2 N point ("edwards25519 point generation seed (N)")
    private val N = Point(
        x = BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
        y = BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000")
    )

    private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE)

    private fun pointAdd(p: Point, q: Point): Point {
        val x1 = p.x
        val y1 = p.y
        val x2 = q.x
        val y2 = q.y
        val x1x2 = x1.multiply(x2).mod(P)
        val y1y2 = y1.multiply(y2).mod(P)
        val dTerm = D.multiply(x1x2).multiply(y1y2).mod(P)

        val x3Num = x1.multiply(y2).add(x2.multiply(y1)).mod(P)
        val x3Den = BigInteger.ONE.add(dTerm).mod(P)
        val y3Num = y1y2.add(x1x2).mod(P)
        val y3Den = BigInteger.ONE.subtract(dTerm).mod(P)

        return Point(
            x = x3Num.multiply(x3Den.modInverse(P)).mod(P),
            y = y3Num.multiply(y3Den.modInverse(P)).mod(P)
        )
    }

    private fun pointNegate(p: Point): Point = Point(P.subtract(p.x).mod(P), p.y)

    private fun scalarMult(scalarUnsigned: BigInteger, point: Point): Point {
        var res = IDENTITY
        var acc = point
        val bitLen = scalarUnsigned.bitLength()
        for (i in 0 until bitLen) {
            if (scalarUnsigned.testBit(i)) {
                res = pointAdd(res, acc)
            }
            if (i + 1 < bitLen) {
                acc = pointAdd(acc, acc)
            }
        }
        return res
    }

    private fun encodePoint(p: Point): ByteArray {
        val yBytes = bigIntToLittleEndian32(p.y.mod(P))
        if (p.x.mod(P).testBit(0)) {
            yBytes[31] = (yBytes[31].toInt() or 0x80).toByte()
        }
        return yBytes
    }

    private fun decodePoint(encoded: ByteArray): Point? {
        if (encoded.size != 32) return null
        val sign = (encoded[31].toInt() and 0x80) != 0
        val copy = encoded.copyOf()
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = littleEndianToBigInt(copy)
        if (y >= P) return null

        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        if (v == BigInteger.ZERO) return null
        val vInv = v.modInverse(P)
        val x2 = u.multiply(vInv).mod(P)

        var x = if (x2 == BigInteger.ZERO) {
            if (sign) return null
            BigInteger.ZERO
        } else {
            var cand = x2.modPow(P.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(8)), P)
            // RFC 8032 fast check: cand = (u * v^3) * (u * v^7)^((p-5)/8), or simpler:
            // Here we check cand^2 mod P == x2; if not, try cand * sqrt(-1).
            val check = cand.multiply(cand).mod(P)
            if (check != x2) {
                cand = cand.multiply(SQRT_M1).mod(P)
                if (cand.multiply(cand).mod(P) != x2) {
                    // Fallback exact RFC formula if needed
                    val v3 = v.pow(3).mod(P)
                    val v7 = v.pow(7).mod(P)
                    val uv7 = u.multiply(v7).mod(P)
                    var c2 = u.multiply(v3).multiply(uv7.modPow(EXP_P_MINUS_5_OVER_8, P)).mod(P)
                    val vx2 = v.multiply(c2.multiply(c2).mod(P)).mod(P)
                    if (vx2 != u) {
                        c2 = c2.multiply(SQRT_M1).mod(P)
                        if (v.multiply(c2.multiply(c2).mod(P)).mod(P) != u) return null
                    }
                    c2
                } else {
                    cand
                }
            } else {
                cand
            }
        }

        if (x == BigInteger.ZERO && sign) return null
        if (x.testBit(0) != sign) {
            x = P.subtract(x).mod(P)
        }
        return Point(x, y)
    }

    private fun littleEndianToBigInt(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) {
            be[bytes.size - 1 - i] = bytes[i]
        }
        return BigInteger(1, be)
    }

    private fun bigIntToLittleEndian32(v: BigInteger): ByteArray {
        val out = ByteArray(32)
        val be = v.toByteArray()
        var idx = 0
        for (i in be.indices.reversed()) {
            if (idx >= 32) break
            out[idx++] = be[i]
        }
        return out
    }

    private fun scReduceModL(bytes64: ByteArray): BigInteger {
        return littleEndianToBigInt(bytes64).mod(L)
    }

    /**
     * Applies BoringSSL's exact cofactor clearing to `w = scReduceModL(SHA512(password))`:
     * iteratively clears bits 0, 1, 2 by conditionally adding L, 2L, 4L sequentially.
     */
    private fun cofactorClearPasswordScalar(w: BigInteger): BigInteger {
        var scalar = w
        var order = L
        if (scalar.testBit(0)) scalar = scalar.add(order)
        order = order.shiftLeft(1)
        if (scalar.testBit(1)) scalar = scalar.add(order)
        order = order.shiftLeft(1)
        if (scalar.testBit(2)) scalar = scalar.add(order)
        return scalar
    }

    private fun updateWithLengthPrefix(sha: MessageDigest, data: ByteArray) {
        val len = data.size.toLong()
        val lenLe = ByteArray(8) { i -> ((len ushr (8 * i)) and 0xFFL).toByte() }
        sha.update(lenLe)
        sha.update(data)
    }

    class Context(
        val role: Role,
        private val myName: ByteArray,
        private val theirName: ByteArray,
        password: ByteArray,
        randomSeed64: ByteArray? = null
    ) {
        private val privateScalar: BigInteger
        private val passwordHash: ByteArray
        private val passwordScalar: BigInteger
        val myMsg: ByteArray

        init {
            val rand = randomSeed64 ?: ByteArray(64).also { SecureRandom().nextBytes(it) }
            val reducedRand = scReduceModL(rand)
            privateScalar = reducedRand.shiftLeft(3) // left_shift_3

            val p = scalarMult(privateScalar, BASE)
            passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
            passwordScalar = cofactorClearPasswordScalar(scReduceModL(passwordHash))

            val generator = if (role == Role.ALICE) M else N
            val mask = scalarMult(passwordScalar, generator)
            myMsg = encodePoint(pointAdd(p, mask))
        }

        /**
         * Processes peer's 32-byte SPAKE2 message and returns the 64-byte raw shared key material,
         * or null if their point is invalid / off-curve.
         */
        fun processMsg(theirMsg: ByteArray): ByteArray? {
            if (theirMsg.size != 32) return null
            val qStar = decodePoint(theirMsg) ?: return null
            val peerGen = if (role == Role.ALICE) N else M
            val peerMask = scalarMult(passwordScalar, peerGen)
            val q = pointAdd(qStar, pointNegate(peerMask))
            val dhShared = scalarMult(privateScalar, q)
            val dhEncoded = encodePoint(dhShared)

            val sha = MessageDigest.getInstance("SHA-512")
            if (role == Role.ALICE) {
                updateWithLengthPrefix(sha, myName)
                updateWithLengthPrefix(sha, theirName)
                updateWithLengthPrefix(sha, myMsg)
                updateWithLengthPrefix(sha, theirMsg)
            } else {
                updateWithLengthPrefix(sha, theirName)
                updateWithLengthPrefix(sha, myName)
                updateWithLengthPrefix(sha, theirMsg)
                updateWithLengthPrefix(sha, myMsg)
            }
            updateWithLengthPrefix(sha, dhEncoded)
            updateWithLengthPrefix(sha, passwordHash)
            return sha.digest()
        }
    }

    /**
     * RFC 5869 HKDF with HMAC-SHA256 (null salt per BoringSSL `HKDF(..., nullptr, 0, ...)`).
     */
    fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val zerosSalt = ByteArray(32)
        mac.init(SecretKeySpec(zerosSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.reset()
            if (t.isNotEmpty()) mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            t.copyInto(out, offset, 0, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }
}
