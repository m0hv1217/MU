package com.example.visualrecorder.hive.core

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * HiveLink v0.3 密码学与编码工具（纯 JVM，不依赖 android.*）。
 *
 * 指纹口径固定：`key_fingerprint = "sha256:" + hex(SHA-256(DER SPKI))`，
 * 不是证书整体指纹。
 */
object HiveCrypto {
    const val PROTO = "hive/0.1"
    const val STATEMENT_DOMAIN = "hivelink-node-statement-v0\n"
    const val PAIR_DOMAIN = "hivelink-pair-confirm-v0\n"
    const val SIGNATURE_ALG = "ecdsa-p256-sha256"
    const val STATEMENT_TTL_MS = 300_000L
    const val MAX_HTTP_BODY = 1024 * 1024

    private val UUID4_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    private val HEX32_RE = Regex("^[0-9a-fA-F]{32}$")
    private val FINGERPRINT_RE = Regex("^sha256:[0-9a-f]{64}$")
    private val NONCE_RE = Regex("^[0-9a-fA-F]{32}$")
    private val CODE_RE = Regex("^[0-9]{6}$")
    private val B64_RE = Regex("^[A-Za-z0-9+/]*={0,2}$")
    private val secureRandom = SecureRandom()

    private val P256_P = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val P256_N = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

    fun validateUuid4(value: Any?): Boolean {
        if (value !is String || !UUID4_RE.matches(value)) return false
        return runCatching { UUID.fromString(value).version() == 4 }.getOrDefault(false)
    }

    fun isHex32(value: Any?): Boolean = value is String && HEX32_RE.matches(value)

    fun isNonce(value: Any?): Boolean = value is String && NONCE_RE.matches(value)

    fun isPairCode6(value: Any?): Boolean = value is String && CODE_RE.matches(value)

    fun isFingerprint(value: Any?): Boolean = value is String && FINGERPRINT_RE.matches(value)
    fun isCapsDigest(value: Any?): Boolean = isFingerprint(value)

    fun generateUuid4Lower(): String = UUID.randomUUID().toString().lowercase(Locale.ROOT)

    fun randomNonceHex32(): String = hexLower(randomBytes(16))

    fun randomPairCode6(): String = String.format(Locale.ROOT, "%06d", secureRandom.nextInt(1_000_000))

    fun randomBytes(count: Int): ByteArray {
        val out = ByteArray(count)
        secureRandom.nextBytes(out)
        return out
    }

    fun hexLower(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0xF]
        }
        return String(out)
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex 长度必须是偶数" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "非法 hex" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = hexLower(sha256(data))

    fun b64e(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    /** 标准 base64（带 =、无换行）；拒绝空白与非规范输入。 */
    fun b64d(text: String): ByteArray {
        if (!B64_RE.matches(text)) throw IllegalArgumentException("非法 base64")
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("非法 base64", e)
        }
        if (b64e(bytes) != text) throw IllegalArgumentException("非规范 base64")
        return bytes
    }

    fun spkiFingerprint(spkiDer: ByteArray): String = "sha256:" + sha256Hex(spkiDer)

    fun parsePublicKey(spkiDer: ByteArray): ECPublicKey {
        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiDer))
        } catch (e: Exception) {
            throw IllegalArgumentException("无法解析 EC 公钥", e)
        }
        if (key !is ECPublicKey) throw IllegalArgumentException("不是 EC 公钥")
        val field = key.params.curve.field
        if (field !is ECFieldFp || field.p != P256_P || key.params.order != P256_N) {
            throw IllegalArgumentException("不是 P-256 公钥")
        }
        return key
    }

    data class ParsedPublicKey(val key: ECPublicKey, val spkiDer: ByteArray, val fingerprint: String)

    fun parsePublicKeyB64(text: String): ParsedPublicKey {
        val der = b64d(text)
        val key = parsePublicKey(der)
        val canon = key.encoded
        return ParsedPublicKey(key, canon, spkiFingerprint(canon))
    }

    fun verifyKeyFingerprintConsistency(identityPublicKey: String, keyFingerprint: Any?): ParsedPublicKey {
        val parsed = parsePublicKeyB64(identityPublicKey)
        if (keyFingerprint != null) {
            if (keyFingerprint !is String || keyFingerprint != parsed.fingerprint) {
                throw IllegalArgumentException("key_fingerprint 与 identity_public_key 不自洽")
            }
        }
        return parsed
    }

    fun fingerprintFromCertDer(certDer: ByteArray): String {
        val cert = certFromDer(certDer)
        val der = cert.publicKey.encoded
        parsePublicKey(der)
        return spkiFingerprint(der)
    }

    fun certFromDer(certDer: ByteArray): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    fun certFromPem(pem: String): X509Certificate {
        if (!pem.contains("BEGIN CERTIFICATE")) throw IllegalArgumentException("无效 PEM 证书")
        val cf = CertificateFactory.getInstance("X.509")
        val bytes = pem.toByteArray(Charsets.US_ASCII)
        return cf.generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
    }

    fun certDerFromPem(pem: String): ByteArray = certFromPem(pem).encoded

    fun certPemFromDer(certDer: ByteArray): String {
        val cert = certFromDer(certDer)
        val enc = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
        return "-----BEGIN CERTIFICATE-----\n" + enc.encodeToString(cert.encoded) + "\n-----END CERTIFICATE-----\n"
    }

    fun validateP256PublicKey(publicKey: PublicKey) {
        if (publicKey !is ECPublicKey) throw IllegalArgumentException("不是 EC 公钥")
        val field = publicKey.params.curve.field
        if (field !is ECFieldFp || field.p != P256_P || publicKey.params.order != P256_N) {
            throw IllegalArgumentException("不是 P-256")
        }
    }

    fun signBytes(privateKey: PrivateKey, data: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(data)
        return sig.sign()
    }

    fun verifyBytes(publicKey: PublicKey, signatureDer: ByteArray, data: ByteArray): Boolean {
        return try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(data)
            sig.verify(signatureDer)
        } catch (_: Exception) {
            false
        }
    }

    fun signDomainPayload(privateKey: PrivateKey, domain: String, payload: ByteArray): String {
        val input = domain.toByteArray(Charsets.UTF_8) + payload
        return b64e(signBytes(privateKey, input))
    }

    fun verifyDomainPayloadB64(publicKey: PublicKey, domain: String, payload: ByteArray, signatureB64: String): Boolean {
        val sig = try { b64d(signatureB64) } catch (_: Exception) { return false }
        return verifyBytes(publicKey, sig, domain.toByteArray(Charsets.UTF_8) + payload)
    }

    fun signStatementFields(privateKey: PrivateKey, fields: Map<String, Any?>): String {
        return signDomainPayload(privateKey, STATEMENT_DOMAIN, HiveJcs.dumps(fields))
    }

    fun verifyStatementFieldsB64(publicKey: PublicKey, fields: Map<String, Any?>, signatureB64: String): Boolean {
        val canon = try { HiveJcs.dumps(fields) } catch (_: Exception) { return false }
        return verifyDomainPayloadB64(publicKey, STATEMENT_DOMAIN, canon, signatureB64)
    }

    fun signPairContext(privateKey: PrivateKey, ctx: Map<String, Any?>): String {
        return signDomainPayload(privateKey, PAIR_DOMAIN, HiveJcs.dumps(ctx))
    }

    fun verifyPairContextSignature(publicKey: PublicKey, ctx: Map<String, Any?>, signatureB64: String): Boolean {
        val canon = try { HiveJcs.dumps(ctx) } catch (_: Exception) { return false }
        return verifyDomainPayloadB64(publicKey, PAIR_DOMAIN, canon, signatureB64)
    }

    /** SAS = SHA-256(JCS(ctx)) 前 8 位 hex 大写，4+4 分组。 */
    fun computeSas(ctx: Map<String, Any?>): String {
        val hex = sha256Hex(HiveJcs.dumps(ctx))
        return hex.substring(0, 4).uppercase(Locale.ROOT) + "-" + hex.substring(4, 8).uppercase(Locale.ROOT)
    }

    /** 界面显示：去 sha256: 前缀，前 16 位 hex 大写，4 位一组。 */
    fun displayFingerprint(fingerprint: String?): String {
        if (fingerprint.isNullOrBlank()) return ""
        val body = if (fingerprint.startsWith("sha256:")) fingerprint.substring(7) else fingerprint
        val head = body.take(16).uppercase(Locale.ROOT)
        return head.chunked(4).joinToString("-")
    }

    fun shortNodeId(nodeId: String?): String = nodeId?.takeLast(4) ?: ""

    fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        if (ab.size != bb.size) return false
        var diff = 0
        for (i in ab.indices) diff = diff or (ab[i].toInt() xor bb[i].toInt())
        return diff == 0
    }

    // ---------------- 自签 X.509 v3（纯 Kotlin DER 编码） ----------------

    data class CertSpec(
        val nodeId: String,
        val notBeforeMs: Long,
        val notAfterMs: Long,
        val serial: BigInteger = BigInteger(96, secureRandom).abs().max(BigInteger.ONE)
    )

    fun defaultCertSpec(nodeId: String, nowMs: Long = System.currentTimeMillis()): CertSpec {
        return CertSpec(
            nodeId = nodeId,
            notBeforeMs = nowMs - 60_000L,
            notAfterMs = nowMs + 20L * 365L * 24L * 3600L * 1000L + 60_000L
        )
    }

    /**
     * 生成自签 X.509 v3 DER：
     * CN=node_id, CA=FALSE(critical), KeyUsage=digitalSignature(critical),
     * EKU=serverAuth+clientAuth, 签名算法 ecdsa-with-SHA256。
     */
    fun buildSelfSignedCertificateDer(
        privateKey: PrivateKey,
        publicKeySpkiDer: ByteArray,
        spec: CertSpec
    ): ByteArray {
        val sigAlg = Asn1.seq(Asn1.oid(1, 2, 840, 10045, 4, 3, 2))
        val name = Asn1.seq(
            Asn1.setOf(
                Asn1.seq(Asn1.oid(2, 5, 4, 3), Asn1.utf8(spec.nodeId))
            )
        )
        val validity = Asn1.seq(
            Asn1.time(spec.notBeforeMs),
            Asn1.time(spec.notAfterMs)
        )
        val basicConstraints = Asn1.seq(
            Asn1.oid(2, 5, 29, 19),
            Asn1.bool(true),
            Asn1.octetString(Asn1.seq())
        )
        val keyUsage = Asn1.seq(
            Asn1.oid(2, 5, 29, 15),
            Asn1.bool(true),
            Asn1.octetString(Asn1.bitString(byteArrayOf(0x80.toByte()), unusedBits = 7))
        )
        val eku = Asn1.seq(
            Asn1.oid(2, 5, 29, 37),
            Asn1.octetString(
                Asn1.seq(
                    Asn1.oid(1, 3, 6, 1, 5, 5, 7, 3, 1),
                    Asn1.oid(1, 3, 6, 1, 5, 5, 7, 3, 2)
                )
            )
        )
        val extensions = Asn1.explicit(3, Asn1.seq(basicConstraints, keyUsage, eku))
        val tbs = Asn1.seq(
            Asn1.explicit(0, Asn1.integer(BigInteger.valueOf(2))),
            Asn1.integer(spec.serial),
            sigAlg,
            name,
            validity,
            name,
            publicKeySpkiDer,
            extensions
        )
        val signature = signBytes(privateKey, tbs)
        return Asn1.seq(tbs, sigAlg, Asn1.bitString(signature, 0))
    }

    private object Asn1 {
        fun concat(parts: List<ByteArray>): ByteArray {
            var total = 0
            for (p in parts) total += p.size
            val out = ByteArray(total)
            var off = 0
            for (p in parts) {
                System.arraycopy(p, 0, out, off, p.size)
                off += p.size
            }
            return out
        }

        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val len = derLength(content.size)
            val out = ByteArray(1 + len.size + content.size)
            out[0] = tag.toByte()
            System.arraycopy(len, 0, out, 1, len.size)
            System.arraycopy(content, 0, out, 1 + len.size, content.size)
            return out
        }

        private fun derLength(length: Int): ByteArray {
            if (length < 0x80) return byteArrayOf(length.toByte())
            var n = length
            val bytes = ArrayList<Byte>()
            while (n > 0) {
                bytes.add(0, (n and 0xFF).toByte())
                n = n ushr 8
            }
            val out = ByteArray(bytes.size + 1)
            out[0] = (0x80 or bytes.size).toByte()
            for (i in bytes.indices) out[i + 1] = bytes[i]
            return out
        }

        fun seq(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts.toList()))

        fun setOf(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts.toList()))

        fun integer(value: BigInteger): ByteArray {
            if (value.signum() == 0) return tlv(0x02, byteArrayOf(0))
            var bytes = value.toByteArray()
            // BigInteger.toByteArray 已保证正数最高位为 0（需要时会补 0x00）
            if (bytes.size > 1 && bytes[0] == 0.toByte() && (bytes[1].toInt() and 0x80) == 0) {
                bytes = bytes.copyOfRange(1, bytes.size)
            }
            return tlv(0x02, bytes)
        }

        fun oid(vararg arcs: Int): ByteArray {
            require(arcs.size >= 2)
            val out = ArrayList<Byte>()
            out.add(((arcs[0] * 40) + arcs[1]).toByte())
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                if (v < 0x80) {
                    out.add(v.toByte())
                } else {
                    val tmp = ArrayList<Byte>()
                    tmp.add((v and 0x7F).toByte())
                    v = v ushr 7
                    while (v > 0) {
                        tmp.add(0, ((v and 0x7F) or 0x80).toByte())
                        v = v ushr 7
                    }
                    out.addAll(tmp)
                }
            }
            return tlv(0x06, out.toByteArray())
        }

        fun utf8(text: String): ByteArray = tlv(0x0C, text.toByteArray(Charsets.UTF_8))

        fun bool(value: Boolean): ByteArray = byteArrayOf(0x01, 0x01, if (value) 0xFF.toByte() else 0x00)

        fun octetString(bytes: ByteArray): ByteArray = tlv(0x04, bytes)

        fun bitString(bytes: ByteArray, unusedBits: Int): ByteArray {
            val content = ByteArray(bytes.size + 1)
            content[0] = unusedBits.toByte()
            System.arraycopy(bytes, 0, content, 1, bytes.size)
            return tlv(0x03, content)
        }

        fun explicit(tag: Int, inner: ByteArray): ByteArray = tlv(0xA0 or tag, inner)

        fun time(epochMs: Long): ByteArray {
            val cal = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT)
            cal.timeInMillis = epochMs
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            val minute = cal.get(Calendar.MINUTE)
            val second = cal.get(Calendar.SECOND)
            return if (year in 1950..2049) {
                val s = String.format(
                    Locale.ROOT, "%02d%02d%02d%02d%02d%02dZ",
                    year % 100, month, day, hour, minute, second
                )
                tlv(0x17, s.toByteArray(Charsets.US_ASCII))
            } else {
                val s = String.format(
                    Locale.ROOT, "%04d%02d%02d%02d%02d%02dZ",
                    year, month, day, hour, minute, second
                )
                tlv(0x18, s.toByteArray(Charsets.US_ASCII))
            }
        }
    }
}