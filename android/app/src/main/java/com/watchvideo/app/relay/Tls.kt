package com.watchvideo.app.relay

import okhttp3.OkHttpClient
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * 중계 서버용 암호화(TLS).
 * - 서버(S21): 처음 실행할 때 자체 인증서를 만들어 파일로 저장하고 계속 사용
 * - 클라이언트: 처음 등록할 때 본 인증서 지문(SHA-256)을 기억하고, 이후엔 그 인증서만 신뢰 (가짜 서버 차단)
 */
object Tls {
    private val PASS = "watchvideo".toCharArray()

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** 사람이 비교하기 쉬운 짧은 지문: "AB12 CD34 EF56 7890" */
    fun shortFp(fp: String) = fp.take(16).uppercase().chunked(4).joinToString(" ")

    class ServerCert(val keyStore: KeyStore, val fingerprint: String)

    /** dir 안의 relay.key / relay.crt 를 읽거나, 없으면 새로 만듦 */
    fun loadOrCreate(dir: File): ServerCert {
        dir.mkdirs()
        val keyFile = File(dir, "relay.key")
        val crtFile = File(dir, "relay.crt")
        if (!keyFile.exists() || !crtFile.exists()) {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(256)
            val kp = kpg.generateKeyPair()
            val now = System.currentTimeMillis()
            val name = X500Name("CN=WatchVideo Relay")
            val builder = JcaX509v3CertificateBuilder(
                name, BigInteger(63, SecureRandom()), Date(now - 86_400_000L),
                Date(now + 20L * 365 * 86_400_000L), name, kp.public
            )
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)
            val der = builder.build(signer).encoded
            keyFile.writeBytes(kp.private.encoded)
            crtFile.writeBytes(der)
        }
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(crtFile.readBytes())) as X509Certificate
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, PASS)
        ks.setKeyEntry("relay", key, PASS, arrayOf(cert))
        return ServerCert(ks, sha256Hex(cert.encoded))
    }

    fun serverSocketFactory(cert: ServerCert): SSLServerSocketFactory {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(cert.keyStore, PASS)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, null)
        return ctx.serverSocketFactory
    }

    /** 지문이 pin 과 같은 인증서만 신뢰. pin == null 이면 처음 등록(지문을 기록만 함) */
    class PinTrust(private val pin: String?) : X509TrustManager {
        @Volatile var seen: String? = null

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
            if (chain.isEmpty()) throw CertificateException("no certificate")
            val fp = sha256Hex(chain[0].encoded)
            seen = fp
            if (pin != null && !MessageDigest.isEqual(fp.toByteArray(), pin.toByteArray())) {
                throw CertificateException("중계 서버 인증서가 등록할 때와 달라요")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?) {
            throw CertificateException("client auth not supported")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    private val clients = ConcurrentHashMap<String, OkHttpClient>()

    fun client(trust: PinTrust): OkHttpClient {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trust), SecureRandom())
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }   // 자체 인증서라 이름 대신 지문으로 확인
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** 지문별로 재사용하는 클라이언트 */
    fun pinnedClient(pin: String): OkHttpClient = clients.getOrPut(pin) { client(PinTrust(pin)) }
}
