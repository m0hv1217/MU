package com.example.visualrecorder.hive.android

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.visualrecorder.data.NodeIdentityStore
import com.example.visualrecorder.hive.core.HiveCrypto
import com.example.visualrecorder.hive.core.HiveJson
import com.example.visualrecorder.hive.core.HiveStore
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.KeyFactory
import java.security.cert.X509Certificate
import java.util.Base64

data class HiveIdentityData(
    val nodeId: String,
    val bootId: String,
    val name: String,
    val keyVersion: Int,
    val createdAt: Long,
    val keyStorage: String,
    val identityPublicKeyB64: String,
    val keyFingerprint: String,
    val privateKey: PrivateKey,
    val publicKey: ECPublicKey,
    val certificate: X509Certificate,
    val certDer: ByteArray,
    val certPem: String,
    val legacyId: String?
)

/** 只从 identity.json 读出的公开身份摘要（不含私钥/证书，用于蜂群关闭时展示）。 */
data class HiveIdentityPreview(
    val nodeId: String,
    val name: String,
    val keyVersion: Int,
    val createdAt: Long,
    val keyStorage: String,
    val identityPublicKeyB64: String,
    val keyFingerprint: String,
    val legacyId: String?
)

/**
 * 蜂群身份（与旧 16 位 MU id 隔离）：
 * - 私钥优先 AndroidKeyStore，任一步失败退软件密钥文件并如实记录 key_storage；
 * - 自签 X.509 v3 证书字节落盘到 files/hive/identity_cert.pem，启动只读复用，不重签；
 * - identity.json 只含公开字段，绝不含私钥；
 * - boot_id 每次进程启动随机生成、不落盘。
 */
object HiveIdentityManager {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "mu_hive_identity_v1"
    private const val CERT_FILE = "identity_cert.pem"
    private const val KEY_FILE = "identity.key"
    private const val JSON_FILE = "identity.json"

    fun loadOrCreate(
        context: Context,
        dataDir: File,
        nameOverride: String? = null,
        log: (String, Throwable?) -> Unit = { _, _ -> }
    ): HiveIdentityData {
        runCatching { dataDir.mkdirs() }
        val bootId = HiveCrypto.randomBytes(16).let { HiveCrypto.hexLower(it) }
        val legacyId = readLegacyId(context)
        val jsonFile = File(dataDir, JSON_FILE)

        val existing = readIdentityJson(jsonFile)
        if (existing != null) {
            val loaded = runCatching { loadExisting(dataDir, existing, bootId, log) }.getOrNull()
            if (loaded != null) {
                if (nameOverride != null && nameOverride.isNotBlank()) {
                    val cleaned = nameOverride.trim().take(32)
                    if (cleaned != loaded.name) return rename(dataDir, loaded, cleaned, log)
                }
                return loaded
            }
            log("身份文件无法复用，将生成新身份", null)
        }
        return createNew(context, dataDir, bootId, legacyId, nameOverride, log)
    }

    /**
     * 只读 identity.json 的公开元数据；不创建身份、不读写私钥。
     * 用于蜂群关闭（含冷启动后未开启）时在「本机身份」区域展示磁盘上已有身份。
     */
    fun peekPublic(dataDir: File): HiveIdentityPreview? {
        val jsonFile = File(dataDir, JSON_FILE)
        if (!jsonFile.isFile) return null
        val obj = readIdentityJson(jsonFile) ?: return null
        return runCatching {
            val name = ((obj["name"] as? String)?.trim()?.take(32)).orEmpty().ifBlank { defaultHiveName() }
            HiveIdentityPreview(
                nodeId = obj["node_id"] as String,
                name = name,
                keyVersion = HiveJson.asInt(obj["key_version"])?.coerceAtLeast(1) ?: 1,
                createdAt = HiveJson.asLong(obj["created_at"]) ?: 0L,
                keyStorage = obj["key_storage"] as String,
                identityPublicKeyB64 = obj["identity_public_key"] as String,
                keyFingerprint = obj["key_fingerprint"] as String,
                legacyId = obj["legacy_id"] as? String
            )
        }.getOrNull()
    }

    /** 蜂群关闭时改名：只更新 identity.json 的公开 name 字段，不触碰密钥/证书。 */
    fun renameStored(dataDir: File, newName: String): HiveIdentityPreview? {
        val jsonFile = File(dataDir, JSON_FILE)
        if (!jsonFile.isFile) return null
        val obj = readIdentityJson(jsonFile) ?: return null
        val cleaned = newName.trim().take(32)
        if (cleaned.isBlank()) return null
        obj["name"] = cleaned
        HiveStore.atomicWriteBytes(jsonFile, HiveJson.toBytes(obj))
        return peekPublic(dataDir)
    }

    private fun readIdentityJson(file: File): LinkedHashMap<String, Any?>? {
        val obj = HiveStore.readJsonObjectOrNull(file) ?: return null
        val nodeId = obj["node_id"] as? String ?: return null
        if (!HiveCrypto.validateUuid4(nodeId)) return null
        val pub = obj["identity_public_key"] as? String ?: return null
        val fp = obj["key_fingerprint"] as? String ?: return null
        val storage = obj["key_storage"] as? String ?: return null
        if (!HiveCrypto.isFingerprint(fp)) return null
        return obj
    }

    private fun loadExisting(
        dataDir: File,
        meta: LinkedHashMap<String, Any?>,
        bootId: String,
        log: (String, Throwable?) -> Unit
    ): HiveIdentityData? {
        val nodeId = meta["node_id"] as String
        val pubB64 = meta["identity_public_key"] as String
        val fp = meta["key_fingerprint"] as String
        val keyStorage = meta["key_storage"] as String
        val parsed = runCatching { HiveCrypto.parsePublicKeyB64(pubB64) }.getOrNull() ?: return null
        if (parsed.fingerprint != fp) return null
        val publicKey = parsed.key

        val privateKey: PrivateKey = if (keyStorage.startsWith("keystore")) {
            loadKeystoreKey() ?: return null
        } else {
            val keyFile = File(dataDir, KEY_FILE)
            if (!keyFile.isFile) return null
            val raw = runCatching { Base64.getDecoder().decode(keyFile.readText().trim()) }.getOrNull() ?: return null
            runCatching {
                KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(raw)) as PrivateKey
            }.getOrNull() ?: return null
        }

        // 公私钥配对自检：签名一个挑战并用 identity_public_key 验签
        val challenge = "hive-identity-check".toByteArray(Charsets.UTF_8)
        val sig = runCatching { HiveCrypto.signBytes(privateKey, challenge) }.getOrNull() ?: return null
        if (!HiveCrypto.verifyBytes(publicKey, sig, challenge)) return null

        val certPemFile = File(dataDir, CERT_FILE)
        var cert: X509Certificate? = null
        var certDer: ByteArray? = null
        if (certPemFile.isFile) {
            val pemText = runCatching { certPemFile.readText(Charsets.UTF_8) }.getOrNull()
            if (pemText != null) {
                val cand = runCatching { HiveCrypto.certFromPem(pemText) }.getOrNull()
                if (cand != null && validateCertificate(cand, nodeId, publicKey)) {
                    cert = cand
                    certDer = cand.encoded
                }
            }
        }
        if (cert == null || certDer == null) {
            // 证书缺失/损坏时，用同一把密钥补建（正常情况下永远不会走到这里）
            val der = HiveCrypto.buildSelfSignedCertificateDer(
                privateKey, publicKey.encoded, HiveCrypto.defaultCertSpec(nodeId, System.currentTimeMillis())
            )
            val parsedCert = HiveCrypto.certFromDer(der)
            val pem = HiveCrypto.certPemFromDer(der)
            HiveStore.atomicWriteText(certPemFile, pem)
            cert = parsedCert
            certDer = der
            log("身份证书缺失或损坏，已用同一密钥补建", null)
        }

        val name = ((meta["name"] as? String)?.trim()?.take(32)).orEmpty().ifBlank { defaultHiveName() }
        val createdAt = HiveJson.asLong(meta["created_at"]) ?: System.currentTimeMillis()
        val keyVersion = HiveJson.asInt(meta["key_version"])?.coerceAtLeast(1) ?: 1
        val legacyId = meta["legacy_id"] as? String

        // 公开文件补齐/校正（不写 boot_id、不写私钥）
        writePublicJson(dataDir, nodeId, name, keyVersion, createdAt, pubB64, fp, keyStorage, legacyId)

        return HiveIdentityData(
            nodeId = nodeId,
            bootId = bootId,
            name = name,
            keyVersion = keyVersion,
            createdAt = createdAt,
            keyStorage = keyStorage,
            identityPublicKeyB64 = pubB64,
            keyFingerprint = fp,
            privateKey = privateKey,
            publicKey = publicKey,
            certificate = cert,
            certDer = certDer,
            certPem = HiveCrypto.certPemFromDer(certDer),
            legacyId = legacyId
        )
    }

    private fun createNew(
        context: Context,
        dataDir: File,
        bootId: String,
        legacyId: String?,
        nameOverride: String?,
        log: (String, Throwable?) -> Unit
    ): HiveIdentityData {
        val nodeId = HiveCrypto.generateUuid4Lower()
        val now = System.currentTimeMillis()
        val name = (nameOverride?.trim()?.take(32)).orEmpty().ifBlank { defaultHiveName() }
        val certFile = File(dataDir, CERT_FILE)
        val keyFile = File(dataDir, KEY_FILE)

        // 清理旧证书/密钥，避免身份混合
        runCatching { certFile.delete() }
        runCatching { keyFile.delete() }

        var privateKey: PrivateKey? = null
        var publicKey: ECPublicKey? = null
        var certDer: ByteArray? = null
        var keyStorage: String? = null

        // 1) 先试 AndroidKeyStore（P-256；自签证书由纯 Kotlin DER 构建 + Keystore 私钥签名）
        val keystoreResult = runCatching {
            deleteKeystoreAlias()
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512,
                    KeyProperties.DIGEST_NONE
                )
                .setUserAuthenticationRequired(false)
                .build()
            generator.initialize(spec)
            val kp = generator.generateKeyPair()
            val priv = kp.private as PrivateKey
            val pub = kp.public as ECPublicKey
            val der = HiveCrypto.buildSelfSignedCertificateDer(
                priv, pub.encoded, HiveCrypto.defaultCertSpec(nodeId, now)
            )
            val parsedCert = HiveCrypto.certFromDer(der)
            if (!validateCertificate(parsedCert, nodeId, pub)) error("Keystore 证书自检失败")
            HiveStore.atomicWriteText(certFile, HiveCrypto.certPemFromDer(der))
            val info = runCatching {
                KeyFactory.getInstance("EC", "AndroidKeyStore")
                    .getKeySpec(priv, android.security.keystore.KeyInfo::class.java)
            }.getOrNull()
            @Suppress("DEPRECATION")
            val inside = info?.isInsideSecureHardware == true
            Triple(priv, pub, if (inside) "keystore_hardware" else "keystore_software").also {
                certDer = der
            }
        }
        if (keystoreResult.isSuccess) {
            val (priv, pub, storage) = keystoreResult.getOrThrow()
            privateKey = priv
            publicKey = pub
            keyStorage = storage
        } else {
            log("AndroidKeyStore 身份不可用，退回软件密钥文件", keystoreResult.exceptionOrNull())
            deleteKeystoreAlias()
            runCatching { certFile.delete() }
            // 2) 软件密钥文件
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"))
            val kp = gen.generateKeyPair()
            val priv = kp.private as PrivateKey
            val pub = kp.public as ECPublicKey
            val der = HiveCrypto.buildSelfSignedCertificateDer(
                priv, pub.encoded, HiveCrypto.defaultCertSpec(nodeId, now)
            )
            val parsedCert = HiveCrypto.certFromDer(der)
            if (!validateCertificate(parsedCert, nodeId, pub)) error("软件密钥证书自检失败")
            val keyB64 = Base64.getEncoder().encodeToString(priv.encoded)
            HiveStore.atomicWriteText(keyFile, keyB64)
            HiveStore.atomicWriteText(certFile, HiveCrypto.certPemFromDer(der))
            privateKey = priv
            publicKey = pub
            certDer = der
            keyStorage = "software_file"
        }

        val priv = privateKey ?: error("身份私钥生成失败")
        val pub = publicKey ?: error("身份公钥生成失败")
        val der = certDer ?: error("身份证书生成失败")
        val pubB64 = HiveCrypto.b64e(pub.encoded)
        val fp = HiveCrypto.spkiFingerprint(pub.encoded)
        val cert = HiveCrypto.certFromDer(der)
        writePublicJson(dataDir, nodeId, name, 1, now, pubB64, fp, keyStorage!!, legacyId)

        return HiveIdentityData(
            nodeId = nodeId,
            bootId = bootId,
            name = name,
            keyVersion = 1,
            createdAt = now,
            keyStorage = keyStorage!!,
            identityPublicKeyB64 = pubB64,
            keyFingerprint = fp,
            privateKey = priv,
            publicKey = pub,
            certificate = cert,
            certDer = der,
            certPem = HiveCrypto.certPemFromDer(der),
            legacyId = legacyId
        )
    }
    fun rename(dataDir: File, current: HiveIdentityData, newName: String, log: (String, Throwable?) -> Unit = { _, _ -> }): HiveIdentityData {
        val cleaned = newName.trim().take(32).ifBlank { current.name }
        writePublicJson(
            dataDir, current.nodeId, cleaned, current.keyVersion, current.createdAt,
            current.identityPublicKeyB64, current.keyFingerprint, current.keyStorage, current.legacyId
        )
        return current.copy(name = cleaned)
    }

    /** 重置身份前清理：keystore 别名 + 身份三件套（trust/counter/caps/port 由引擎一并清理）。 */
    fun deleteIdentityFiles(context: Context, dataDir: File) {
        deleteKeystoreAlias()
        runCatching { File(dataDir, JSON_FILE).delete() }
        runCatching { File(dataDir, CERT_FILE).delete() }
        runCatching { File(dataDir, KEY_FILE).delete() }
    }

    private fun writePublicJson(
        dataDir: File,
        nodeId: String,
        name: String,
        keyVersion: Int,
        createdAt: Long,
        pubB64: String,
        fp: String,
        keyStorage: String,
        legacyId: String?
    ) {
        val obj = linkedMapOf<String, Any?>(
            "node_id" to nodeId,
            "proto" to HiveCrypto.PROTO,
            "name" to name,
            "key_version" to keyVersion,
            "created_at" to createdAt,
            "identity_public_key" to pubB64,
            "key_fingerprint" to fp,
            "key_storage" to keyStorage,
            "legacy_id" to legacyId
        )
        HiveStore.atomicWriteBytes(File(dataDir, JSON_FILE), HiveJson.toBytes(obj))
    }

    private fun validateCertificate(cert: X509Certificate, nodeId: String, publicKey: ECPublicKey): Boolean {
        return runCatching {
            if (!cert.subjectX500Principal.name.contains("CN=$nodeId")) return@runCatching false
            val certPub = cert.publicKey as? ECPublicKey ?: return@runCatching false
            if (!certPub.encoded.contentEquals(publicKey.encoded)) return@runCatching false
            cert.verify(publicKey)
            if (cert.basicConstraints != -1) return@runCatching false
            val ku = cert.keyUsage
            if (ku == null || ku.isEmpty() || !ku[0]) return@runCatching false
            val eku = cert.extendedKeyUsage
            if (eku == null || !eku.contains("1.3.6.1.5.5.7.3.1") || !eku.contains("1.3.6.1.5.5.7.3.2")) {
                return@runCatching false
            }
            val now = System.currentTimeMillis()
            if (now < cert.notBefore.time || now > cert.notAfter.time) return@runCatching false
            true
        }.getOrDefault(false)
    }

    private fun loadKeystoreKey(): PrivateKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
        ks.load(null)
        if (!ks.containsAlias(KEY_ALIAS)) return@runCatching null
        ks.getKey(KEY_ALIAS, null) as? PrivateKey
    }.getOrNull()

    private fun deleteKeystoreAlias() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        }
    }

    private fun readLegacyId(context: Context): String? = runCatching {
        runBlocking {
            val name = runCatching { Build.MODEL?.trim().orEmpty() }.getOrDefault("").ifBlank { "目-MU 节点" }
            NodeIdentityStore(context.applicationContext).getOrCreate(name).id
        }
    }.getOrNull()

    private fun defaultHiveName(): String {
        val model = runCatching { Build.MODEL?.trim().orEmpty() }.getOrDefault("")
        return model.take(32).ifBlank { "目-MU 手机" }
    }
}