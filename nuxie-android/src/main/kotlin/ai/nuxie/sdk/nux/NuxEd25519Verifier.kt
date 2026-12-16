package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NuxMachineNativeCrypto
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Strict RFC 8032 Ed25519 signature verifier (verify-only, zero external crypto
 * dependencies, compatible with Android API 21+ and plain JVM unit tests).
 *
 * Enforces strict validation matching `ed25519_dalek::VerifyingKey::verify_strict`:
 * - Rejects non-32-byte public keys and non-64-byte signatures.
 * - Rejects non-canonical `y >= p` and non-canonical `(x == 0, signBit == 1)`.
 * - Rejects all 8 small-order Curve25519 torsion points (`[8]P == IDENTITY`) on
 *   both the public key `A` and the signature point `R`.
 * - Rejects malleable scalars `S >= L`.
 */
internal object NuxEd25519Verifier {
    // BigInteger.TWO is Java 9+; older Android libcore builds omit it.
    private val TWO = BigInteger.valueOf(2)

    private val P = TWO.pow(255).subtract(BigInteger.valueOf(19))
    private val L = TWO.pow(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D = BigInteger("-121665")
        .multiply(BigInteger.valueOf(121_666).modInverse(P))
        .mod(P)
    private val I = TWO.modPow(P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), P)

    private val BY = BigInteger.valueOf(4)
        .multiply(BigInteger.valueOf(5).modInverse(P))
        .mod(P)
    private val BX = recoverX(BY, 0)
        ?: error("Ed25519 base point recovery failed")
    private val B = Point(BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P))
    private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private class Point(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    )

    fun isCanonicalNonSmallOrderPoint(encoded: ByteArray): Boolean {
        if (encoded.size != 32) return false
        val point = decodePoint(encoded) ?: return false
        return !isSmallOrder(point)
    }

    fun isCanonicalSignatureEncoding(signature: ByteArray): Boolean {
        if (signature.size != 64) return false
        if (!isCanonicalNonSmallOrderPoint(signature.copyOfRange(0, 32))) return false
        return decodeScalar(signature.copyOfRange(32, 64)) < L
    }

    fun verifyStrict(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        NuxMachineNativeCrypto.verifyEd25519StrictOrNull(message, signature, publicKey)?.let { return it }
        return verifyStrictPortable(publicKey, message, signature)
    }

    fun verifyStrictPortable(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val a = decodePoint(publicKey) ?: return false
        if (isSmallOrder(a)) return false
        val r = decodePoint(signature.copyOfRange(0, 32)) ?: return false
        if (isSmallOrder(r)) return false
        val s = decodeScalar(signature.copyOfRange(32, 64))
        if (s >= L) return false

        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(signature, 0, 32)
        digest.update(publicKey)
        digest.update(message)
        val h = decodeScalar(digest.digest()).mod(L)

        // [S]B == R + [h]A
        val left = scalarMultiply(B, s)
        val right = add(r, scalarMultiply(a, h))
        return pointEquals(left, right)
    }

    private fun isSmallOrder(point: Point): Boolean {
        val p2 = add(point, point)
        val p4 = add(p2, p2)
        val p8 = add(p4, p4)
        return pointEquals(p8, IDENTITY)
    }

    private fun add(p: Point, q: Point): Point {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
        val c = p.t.multiply(TWO).multiply(D).multiply(q.t).mod(P)
        val dd = p.z.multiply(TWO).multiply(q.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = dd.subtract(c).mod(P)
        val g = dd.add(c).mod(P)
        val hh = b.add(a).mod(P)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(hh).mod(P),
            f.multiply(g).mod(P),
            e.multiply(hh).mod(P),
        )
    }

    private fun scalarMultiply(point: Point, scalar: BigInteger): Point {
        var result = IDENTITY
        var addend = point
        var remaining = scalar
        while (remaining.signum() > 0) {
            if (remaining.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            remaining = remaining.shiftRight(1)
        }
        return result
    }

    private fun pointEquals(p: Point, q: Point): Boolean {
        val x = p.x.multiply(q.z).subtract(q.x.multiply(p.z)).mod(P)
        val y = p.y.multiply(q.z).subtract(q.y.multiply(p.z)).mod(P)
        return x.signum() == 0 && y.signum() == 0
    }

    private fun decodePoint(encoded: ByteArray): Point? {
        val yBytes = encoded.copyOf()
        val signBit = (yBytes[31].toInt() ushr 7) and 1
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = decodeScalar(yBytes)
        if (y >= P) return null
        val x = recoverX(y, signBit) ?: return null
        if (x.signum() == 0 && signBit == 1) return null
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun recoverX(y: BigInteger, signBit: Int): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
        val candidateBase = u.multiply(v3).mod(P)
            .multiply(
                u.multiply(v3.multiply(v3).mod(P).multiply(v).mod(P)).mod(P)
                    .modPow(P.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8)), P),
            ).mod(P)
        var x = candidateBase
        val check = x.multiply(x).mod(P).multiply(v).mod(P)
        x = when (check) {
            u -> x
            u.negate().mod(P) -> x.multiply(I).mod(P)
            else -> return null
        }
        if (x.testBit(0) != (signBit == 1)) {
            x = x.negate().mod(P)
        }
        return x
    }

    private fun decodeScalar(littleEndian: ByteArray): BigInteger {
        val bigEndian = ByteArray(littleEndian.size)
        for (index in littleEndian.indices) {
            bigEndian[index] = littleEndian[littleEndian.size - 1 - index]
        }
        return BigInteger(1, bigEndian)
    }
}
