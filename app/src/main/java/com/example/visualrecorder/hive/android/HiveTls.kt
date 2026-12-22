package com.example.visualrecorder.hive.android

import com.example.visualrecorder.hive.core.HiveCrypto
import com.example.visualrecorder.hive.core.TrustStore
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

data class HiveTlsSupport(val supported: Boolean, val message: String?)

/** TLS 1.3 底座：只允许 TLSv1.3，双向主端口 + 单向配对端口 + SPKI 固定。 */
object HiveTls {
    private const val PROTOCOL = "TLSv1.3"

    fun checkSupport(): HiveTlsSupport {
        return try {
            val ctx = try {
                SSLContext.getInstance(PROTOCOL)
            } catch (_: Exception) {
                SSLContext.getInstance("TLS")
            }
            ctx.init(null, null, null)
            val supported = ctx.supportedSSLParameters.protocols?.contains(PROTOCOL) == true
            if (supported) HiveTlsSupport(true, null)
            else HiveTlsSupport(false, "本机 TLS 提供方不支持 TLS 1.3，蜂群开关已禁用")
        } catch (e: Exception) {
            HiveTlsSupport(false, "本机 TLS 初始化失败（${e.javaClass.simpleName}），蜂群开关已禁用")
        }
    }

    private fun newContext(): SSLContext {
        val ctx = try {
            SSLContext.getInstance(PROTOCOL)
        } catch (_: Exception) {
            SSLContext.getInstance("TLS")
        }
        return ctx
    }

    private fun identityKeyManager(identity: HiveIdentityData): X509ExtendedKeyManager =
        object : X509ExtendedKeyManager() {
            private val alias = "hive-identity"
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == null || keyType.contains("EC", ignoreCase = true)) arrayOf(alias) else null

            override fun chooseClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String = alias

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == null || keyType.contains("EC", ignoreCase = true)) arrayOf(alias) else null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String = alias

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? = arrayOf(identity.certificate)

            override fun getPrivateKey(alias: String?): PrivateKey? = identity.privateKey
        }

    /** 主端口服务端：客户端证书 SPKI 指纹必须在信任表（每次握手实时查）。 */
    private class TrustStoreClientTrustManager(private val trustStore: TrustStore) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) throw CertificateException("缺少客户端证书")
            val fp = try {
                HiveCrypto.spkiFingerprint(chain[0].publicKey.encoded)
            } catch (e: Exception) {
                throw CertificateException("无法计算客户端证书指纹")
            }
            if (trustStore.findTrustedByFingerprint(fp) == null) {
                throw CertificateException("客户端证书未受信任")
            }
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            // 服务端不走此路径
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** 客户端：固定服务端 SPKI 指纹，不校 hostname。 */
    private class PinnedServerTrustManager(private val expectedFingerprint: String?) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (expectedFingerprint.isNullOrBlank()) return
            if (chain.isNullOrEmpty()) throw CertificateException("服务端未提交证书")
            val fp = HiveCrypto.spkiFingerprint(chain[0].publicKey.encoded)
            if (fp != expectedFingerprint) throw CertificateException("服务端证书 SPKI 指纹与信任记录不符")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** 配对端口单向 TLS（不要求客户端证书；服务端不校客户端，客户端握手后由上层 SPKI 固定）。 */
    private class PermissiveTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    fun mainServerContext(identity: HiveIdentityData, trustStore: TrustStore): SSLContext {
        val ctx = newContext()
        ctx.init(arrayOf(identityKeyManager(identity)), arrayOf(TrustStoreClientTrustManager(trustStore)), null)
        return ctx
    }

    fun mainClientContext(identity: HiveIdentityData, expectedServerFingerprint: String?): SSLContext {
        val ctx = newContext()
        ctx.init(arrayOf(identityKeyManager(identity)), arrayOf(PinnedServerTrustManager(expectedServerFingerprint)), null)
        return ctx
    }

    fun pairServerContext(identity: HiveIdentityData): SSLContext {
        val ctx = newContext()
        ctx.init(arrayOf(identityKeyManager(identity)), arrayOf(PermissiveTrustManager()), null)
        return ctx
    }

    fun pairClientContext(): SSLContext {
        val ctx = newContext()
        ctx.init(null, arrayOf(PermissiveTrustManager()), null)
        return ctx
    }

    fun wrapServer(raw: Socket, ctx: SSLContext, needClientAuth: Boolean, handshakeTimeoutMs: Int = 5000): SSLSocket {
        val host = raw.inetAddress?.hostAddress ?: "0.0.0.0"
        val ssl = ctx.socketFactory.createSocket(raw, host, raw.port, true) as SSLSocket
        ssl.useClientMode = false
        ssl.needClientAuth = needClientAuth
        ssl.enabledProtocols = arrayOf(PROTOCOL)
        ssl.soTimeout = handshakeTimeoutMs
        try {
            ssl.startHandshake()
            if (ssl.session.protocol != PROTOCOL) throw SSLException("拒绝非 TLSv1.3 连接")
            return ssl
        } catch (e: Exception) {
            runCatching { ssl.close() }
            throw e
        }
    }

    fun wrapClient(raw: Socket, ctx: SSLContext, handshakeTimeoutMs: Int): SSLSocket {
        val host = raw.inetAddress?.hostAddress ?: "127.0.0.1"
        val ssl = ctx.socketFactory.createSocket(raw, host, raw.port, true) as SSLSocket
        ssl.useClientMode = true
        ssl.enabledProtocols = arrayOf(PROTOCOL)
        ssl.soTimeout = handshakeTimeoutMs
        try {
            ssl.startHandshake()
            if (ssl.session.protocol != PROTOCOL) throw SSLException("对端未协商 TLSv1.3")
            return ssl
        } catch (e: Exception) {
            runCatching { ssl.close() }
            throw e
        }
    }

    fun peerCertificate(ssl: SSLSocket): X509Certificate? {
        return runCatching {
            val certs = ssl.session.peerCertificates
            certs.firstOrNull() as? X509Certificate
        }.getOrNull()
    }

    fun peerCertSpkiFingerprint(ssl: SSLSocket): String? {
        val cert = peerCertificate(ssl) ?: return null
        return runCatching { HiveCrypto.spkiFingerprint(cert.publicKey.encoded) }.getOrNull()
    }

    fun peerCertPem(ssl: SSLSocket): String? {
        val cert = peerCertificate(ssl) ?: return null
        return runCatching { HiveCrypto.certPemFromDer(cert.encoded) }.getOrNull()
    }
}