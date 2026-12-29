package com.swupdater.capture

import android.content.Context
import com.swupdater.util.AppLog
import com.swupdater.util.RootCommandUtil
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileWriter
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

object CertificateManager {

    private const val TAG = "CertManager"
    private const val CA_ALIAS = "swupdater-ca"
    private const val CA_COMMON_NAME = "SWUpdater CA"
    private const val CA_ORG = "SWUpdater"
    private const val KEY_ALGORITHM = "RSA"
    private const val KEY_SIZE = 2048
    private const val SIGNATURE_ALGORITHM = "SHA256WithRSAEncryption"
    private const val CA_VALIDITY_YEARS = 10
    private const val LEAF_VALIDITY_YEARS = 1
    private const val SYSTEM_CERT_DIR = "/system/etc/security/cacerts"
    // Android 14+ 系统CA证书迁移到 APEX 模块
    private const val APEX_CERT_DIR = "/apex/com.android.conscrypt/cacerts"

    /**
     * 系统 CA 注入方案支持的 Android API 范围：
     * - Android 7.0 (API 24) 起应用默认不信任用户 CA，必须把 CA 装进系统证书目录；
     * - Android 14 (API 34) 起系统 CA 迁移到 APEX 模块 com.android.conscrypt，
     *   由 Google Play 独立更新且挂载受限，无法可靠注入自签名 CA，因此上限为 Android 13 (API 33)。
     */
    const val MIN_CA_SDK = android.os.Build.VERSION_CODES.N
    const val MAX_CA_SDK = android.os.Build.VERSION_CODES.TIRAMISU

    fun isSupportedCaSdk(sdkInt: Int): Boolean = sdkInt in MIN_CA_SDK..MAX_CA_SDK
    fun supportsSystemCaInstall(): Boolean = isSupportedCaSdk(android.os.Build.VERSION.SDK_INT)

    private val bcProvider = BouncyCastleProvider()

    private var caKeyPair: KeyPair? = null
    private var _caCertificate: X509Certificate? = null
    val caCertificate: X509Certificate? get() = _caCertificate
    private val leafCertCache = ConcurrentHashMap<String, Pair<KeyPair, X509Certificate>>()

    init {
        Security.addProvider(bcProvider)
    }

    fun initialize(context: Context) {
        val certDir = getCertDir(context)
        val caCertFile = File(certDir, "ca-cert.pem")
        val caKeyFile = File(certDir, "ca-key.pem")

        if (caCertFile.exists() && caKeyFile.exists()) {
            loadExistingCa(caCertFile, caKeyFile)
        } else {
            generateRootCA(certDir)
        }
    }

    private fun loadExistingCa(caCertFile: File, caKeyFile: File) {
        try {
            val certHolder = org.bouncycastle.openssl.PEMParser(caCertFile.reader()).use { it.readObject() }
            val keyHolder = org.bouncycastle.openssl.PEMParser(caKeyFile.reader()).use { it.readObject() }

            _caCertificate = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(certHolder as X509CertificateHolder)

            val keyPair = org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter()
                .setProvider(bcProvider)
                .getKeyPair(keyHolder as org.bouncycastle.openssl.PEMKeyPair)
            caKeyPair = keyPair

            AppLog.i(TAG, "CA 证书加载成功")
        } catch (e: Exception) {
            AppLog.e(TAG, "CA 证书加载失败，重新生成", e)
            caCertFile.parentFile?.let { generateRootCA(it) }
        }
    }

    private fun generateRootCA(certDir: File) {
        try {
            certDir.mkdirs()

            val keyPairGenerator = KeyPairGenerator.getInstance(KEY_ALGORITHM, bcProvider)
            keyPairGenerator.initialize(KEY_SIZE, SecureRandom())
            val keyPair = keyPairGenerator.generateKeyPair()

            val subject = X500Name("CN=$CA_COMMON_NAME, O=$CA_ORG")
            val builder = JcaX509v3CertificateBuilder(
                subject,
                BigInteger.valueOf(System.currentTimeMillis()),
                Date(System.currentTimeMillis() - 86400000L),
                Date(System.currentTimeMillis() + CA_VALIDITY_YEARS * 365L * 86400000L),
                subject,
                keyPair.public
            )

            val extUtils = JcaX509ExtensionUtils()
            builder.addExtension(Extension.subjectKeyIdentifier, false, extUtils.createSubjectKeyIdentifier(keyPair.public))
            builder.addExtension(Extension.authorityKeyIdentifier, false, extUtils.createAuthorityKeyIdentifier(keyPair.public))
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))

            val signer = JcaContentSignerBuilder(SIGNATURE_ALGORITHM)
                .setProvider(bcProvider)
                .build(keyPair.private)

            val certHolder = builder.build(signer)
            val cert = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(certHolder)

            caKeyPair = keyPair
            _caCertificate = cert

            savePem(File(certDir, "ca-cert.pem"), cert)
            savePem(File(certDir, "ca-key.pem"), keyPair)

            AppLog.i(TAG, "CA 根证书生成成功")
        } catch (e: Exception) {
            AppLog.e(TAG, "CA 根证书生成失败", e)
            AppLog.e(TAG, "CA 根证书生成失败: ${e.message}")
        }
    }

    private fun savePem(file: File, cert: X509Certificate) {
        JcaPEMWriter(FileWriter(file)).use { writer ->
            writer.writeObject(cert)
        }
    }

    private fun savePem(file: File, keyPair: KeyPair) {
        JcaPEMWriter(FileWriter(file)).use { writer ->
            writer.writeObject(keyPair.private)
        }
    }

    fun getLeafCertificate(hostname: String): LeafCertResult? {
        val kp = caKeyPair ?: return null
        val caCert = caCertificate ?: return null

        leafCertCache[hostname]?.let { (cachedKeyPair, cachedCert) ->
            return LeafCertResult(cachedKeyPair, cachedCert)
        }

        try {
            val keyPairGenerator = KeyPairGenerator.getInstance(KEY_ALGORITHM, bcProvider)
            keyPairGenerator.initialize(KEY_SIZE, SecureRandom())
            val leafKeyPair = keyPairGenerator.generateKeyPair()

            // 必须直接复用 CA 证书 subject 的 DER 编码，不能经 getName() 字符串往返转换：
            // BouncyCastle 解析 RDN 字符串时会改变 RDN 顺序，导致叶子证书 issuer 与 CA subject 不相等，
            // Android 信任锚查找失败（Trust anchor for certification path not found）。
            val issuer = X500Name.getInstance(ASN1Sequence.getInstance(caCert.subjectX500Principal.encoded))
            val subject = X500Name("CN=$hostname")

            val builder = JcaX509v3CertificateBuilder(
                issuer,
                BigInteger.valueOf(SecureRandom().nextLong()).abs(),
                Date(System.currentTimeMillis() - 86400000L),
                Date(System.currentTimeMillis() + LEAF_VALIDITY_YEARS * 365L * 86400000L),
                subject,
                leafKeyPair.public
            )

            val extUtils = JcaX509ExtensionUtils()
            builder.addExtension(Extension.subjectKeyIdentifier, false, extUtils.createSubjectKeyIdentifier(leafKeyPair.public))
            builder.addExtension(Extension.authorityKeyIdentifier, false, extUtils.createAuthorityKeyIdentifier(kp.public))
            builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.dNSName, hostname)))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
            builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))

            val signer = JcaContentSignerBuilder(SIGNATURE_ALGORITHM)
                .setProvider(bcProvider)
                .build(kp.private)

            val certHolder = builder.build(signer)
            val leafCert = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(certHolder)

            leafCertCache[hostname] = leafKeyPair to leafCert

            AppLog.d(TAG, "叶子证书生成: $hostname")
            return LeafCertResult(leafKeyPair, leafCert)
        } catch (e: Exception) {
            AppLog.e(TAG, "叶子证书生成失败: $hostname", e)
            AppLog.e(TAG, "叶子证书生成失败: ${e.message}")
            return null
        }
    }

    fun getCaCertFile(context: Context): File {
        return File(getCertDir(context), "ca-cert.pem")
    }

    /**
     * 计算 Android 系统 CA 证书文件名使用的 subject_hash_old。
     * 规则与 OpenSSL `x509 -subject_hash_old` 一致：
     * 对 subject X500Principal 的 DER 编码做 MD5，取前 4 字节按小端组成 32 位整数并格式化为 8 位小写十六进制。
     * 注意：旧版本误用了 SHA1，这里只保留正确算法；旧文件通过 getLegacyWrongHashOld() 清理。
     */
    fun getCertSubjectHashOld(): String? {
        return computeSubjectHashOld("MD5", "计算证书 hash 失败")
    }

    /**
     * 旧版本错误使用 SHA1 计算出的文件名哈希，仅用于安装/卸载时清理历史遗留的错误命名证书文件。
     */
    private fun getLegacyWrongHashOld(): String? {
        return computeSubjectHashOld("SHA1", "计算旧版证书 hash 失败")
    }

    private fun computeSubjectHashOld(algorithm: String, errorLog: String): String? {
        try {
            val caCert = caCertificate ?: return null
            val encoded = caCert.subjectX500Principal.encoded
            val digest = java.security.MessageDigest.getInstance(algorithm)
            val hash = digest.digest(encoded)
            val hashInt = ((hash[0].toInt() and 0xFF)
                or ((hash[1].toInt() and 0xFF) shl 8)
                or ((hash[2].toInt() and 0xFF) shl 16)
                or ((hash[3].toInt() and 0xFF) shl 24))
            return String.format("%08x", hashInt)
        } catch (e: Exception) {
            AppLog.e(TAG, errorLog, e)
            return null
        }
    }

    /** 生成清理历史错误命名证书文件的命令（不存在的文件会被忽略）。 */
    private fun legacyCleanupCommands(dirs: List<String>? = null): List<String> {
        val legacyHash = getLegacyWrongHashOld() ?: return emptyList()
        val targetDirs = dirs ?: if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            listOf(SYSTEM_CERT_DIR, APEX_CERT_DIR)
        } else {
            listOf(SYSTEM_CERT_DIR)
        }
        return targetDirs.map { "rm -f $it/$legacyHash.0 2>/dev/null || true" }
    }

    fun isCaInstalledInSystem(): Boolean {
        val hash = getCertSubjectHashOld() ?: return false
        // Android 14+ 优先检查 APEX 证书目录
        val certDirs = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            listOf(APEX_CERT_DIR, SYSTEM_CERT_DIR)
        } else {
            listOf(SYSTEM_CERT_DIR)
        }
        for (dir in certDirs) {
            val (success, _) = RootCommandUtil.executeRootCommand("ls $dir/${hash}.0")
            if (success) return true
        }
        return false
    }

    fun installCaToSystem(context: Context): Boolean {
        val caCertFile = getCaCertFile(context)
        if (!caCertFile.exists()) {
            AppLog.e(TAG, "CA 证书文件不存在")
            return false
        }

        val hash = getCertSubjectHashOld() ?: return false

        // Android 14+ 需要处理 APEX 证书目录
        val isAndroid14Plus = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        // 方式1：临时挂载 /system 为可写（传统方式，Android 13-）
        val method1 = listOf(
            "mount -o rw,remount /system",
            "cp '${caCertFile.absolutePath}' $SYSTEM_CERT_DIR/${hash}.0",
            "chmod 644 $SYSTEM_CERT_DIR/${hash}.0",
            "restorecon $SYSTEM_CERT_DIR/${hash}.0 2>/dev/null || true",
            "mount -o ro,remount /system"
        )

        // 方式2：临时挂载根分区（Android 14+系统分区可能不在/system）
        val method2 = listOf(
            "mount -o rw,remount /",
            "cp '${caCertFile.absolutePath}' $SYSTEM_CERT_DIR/${hash}.0",
            "chmod 644 $SYSTEM_CERT_DIR/${hash}.0",
            "mount -o ro,remount /"
        )

        // 方式3：使用 tmpfs bind mount（兼容性最好）
        // 在 /data/local/tmp 创建临时证书目录，然后 bind mount 到系统证书目录
        val tmpDir = "/data/local/tmp/cacerts"
        val certDir = if (isAndroid14Plus) APEX_CERT_DIR else SYSTEM_CERT_DIR
        val legacyTmpCleanup = legacyCleanupCommands(listOf(tmpDir))
        val method3 = listOf(
            "mkdir -p $tmpDir",
            "cp $certDir/* $tmpDir/ 2>/dev/null || true",
            "cp '${caCertFile.absolutePath}' $tmpDir/${hash}.0",
            "chmod 644 $tmpDir/${hash}.0"
        ) + legacyTmpCleanup + listOf(
            "mount -t tmpfs tmpfs $certDir",
            "cp $tmpDir/* $certDir/",
            "chmod 644 $certDir/*",
            "chown root:root $certDir/*",
            "rm -rf $tmpDir"
        )

        // Android 14+ 额外方式：同时 bind mount 到传统路径
        val method4 = if (isAndroid14Plus) listOf(
            "mkdir -p $tmpDir",
            // 先处理 APEX 目录
            "cp $APEX_CERT_DIR/* $tmpDir/ 2>/dev/null || true",
            "cp '${caCertFile.absolutePath}' $tmpDir/${hash}.0",
            "chmod 644 $tmpDir/${hash}.0"
        ) + legacyTmpCleanup + listOf(
            "mount -t tmpfs tmpfs $APEX_CERT_DIR",
            "cp $tmpDir/* $APEX_CERT_DIR/",
            "chmod 644 $APEX_CERT_DIR/*",
            "chown root:root $APEX_CERT_DIR/*",
            // 同时 bind mount 到传统路径（部分应用仍读取此路径）
            "mkdir -p $SYSTEM_CERT_DIR",
            "mount --bind $APEX_CERT_DIR $SYSTEM_CERT_DIR",
            "rm -rf $tmpDir"
        ) else emptyList()

        // Android 7-9 模拟器通常可直接 remount /system，应优先于 tmpfs 覆盖（避免 SELinux 上下文丢失）
        val preferRemount = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q
        val methods = mutableListOf<Pair<String, List<String>>>()
        if (isAndroid14Plus) {
            methods.add("方式4(Android14+ APEX bind mount)" to method4)
        }
        if (preferRemount) {
            methods.add("方式1(remount /system)" to method1)
            methods.add("方式3(tmpfs bind mount)" to method3)
        } else {
            methods.add("方式3(tmpfs bind mount)" to method3)
            methods.add("方式1(remount /system)" to method1)
        }
        methods.add("方式2(remount /)" to method2)

        for ((name, commands) in methods) {
            AppLog.i(TAG, "尝试安装CA证书 - $name")
            // remount 可写后先清理旧版本错误命名的证书文件
            val effectiveCommands = if (commands.firstOrNull()?.startsWith("mount -o rw") == true) {
                listOf(commands.first()) + legacyCleanupCommands() + commands.drop(1)
            } else {
                commands
            }
            val (success, output) = RootCommandUtil.executeRootCommands(effectiveCommands)
            if (success) {
                val verifyResult = isCaInstalledInSystem()
                if (verifyResult) {
                    AppLog.i(TAG, "CA 证书安装成功 ($name)")
                    return true
                } else {
                    AppLog.w(TAG, "$name 命令成功但证书未就位，尝试下一种方式")
                }
            } else {
                AppLog.w(TAG, "$name 失败: $output")
            }
        }

        AppLog.e(TAG, "所有CA证书安装方式均失败")
        return false
    }

    fun uninstallCaFromSystem(): Boolean {
        val hash = getCertSubjectHashOld() ?: return false

        val isAndroid14Plus = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        // 方式1：传统remount
        val method1 = listOf(
            "mount -o rw,remount /system",
            "rm -f $SYSTEM_CERT_DIR/${hash}.0",
            "mount -o ro,remount /system"
        )

        // 方式2：remount根分区
        val method2 = listOf(
            "mount -o rw,remount /",
            "rm -f $SYSTEM_CERT_DIR/${hash}.0",
            "mount -o ro,remount /"
        )

        // 方式3：tmpfs bind mount方式卸载
        val tmpDir = "/data/local/tmp/cacerts"
        val certDir = if (isAndroid14Plus) APEX_CERT_DIR else SYSTEM_CERT_DIR
        val legacyTmpCleanup = legacyCleanupCommands(listOf(tmpDir))
        val method3 = listOf(
            "mkdir -p $tmpDir",
            "cp $certDir/* $tmpDir/ 2>/dev/null || true"
        ) + legacyTmpCleanup + listOf(
            "rm -f $tmpDir/${hash}.0",
            "mount -t tmpfs tmpfs $certDir",
            "cp $tmpDir/* $certDir/ 2>/dev/null || true",
            "chmod 644 $certDir/* 2>/dev/null || true",
            "chown root:root $certDir/* 2>/dev/null || true",
            "rm -rf $tmpDir"
        )

        // Android 14+ 同时处理 APEX 和传统路径
        val method4 = if (isAndroid14Plus) listOf(
            "mkdir -p $tmpDir",
            "cp $APEX_CERT_DIR/* $tmpDir/ 2>/dev/null || true"
        ) + legacyTmpCleanup + listOf(
            "rm -f $tmpDir/${hash}.0",
            "mount -t tmpfs tmpfs $APEX_CERT_DIR",
            "cp $tmpDir/* $APEX_CERT_DIR/ 2>/dev/null || true",
            "chmod 644 $APEX_CERT_DIR/* 2>/dev/null || true",
            "chown root:root $APEX_CERT_DIR/* 2>/dev/null || true",
            "rm -rf $tmpDir"
        ) else emptyList()

        val preferRemount = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q
        val methods = mutableListOf<Pair<String, List<String>>>()
        if (isAndroid14Plus) {
            methods.add("方式4(Android14+ APEX)" to method4)
        }
        if (preferRemount) {
            methods.add("方式1(remount /system)" to method1)
            methods.add("方式3(tmpfs bind mount)" to method3)
        } else {
            methods.add("方式3(tmpfs bind mount)" to method3)
            methods.add("方式1(remount /system)" to method1)
        }
        methods.add("方式2(remount /)" to method2)

        for ((name, commands) in methods) {
            AppLog.i(TAG, "尝试卸载CA证书 - $name")
            val effectiveCommands = if (commands.firstOrNull()?.startsWith("mount -o rw") == true) {
                listOf(commands.first()) + legacyCleanupCommands() + commands.drop(1)
            } else {
                commands
            }
            val (success, output) = RootCommandUtil.executeRootCommands(effectiveCommands)
            if (success) {
                AppLog.i(TAG, "CA 证书卸载成功 ($name)")
                return true
            } else {
                AppLog.w(TAG, "$name 失败: $output")
            }
        }

        AppLog.e(TAG, "所有CA证书卸载方式均失败")
        return false
    }

    private fun getCertDir(context: Context): File {
        return File(context.filesDir, "capture/certs")
    }

    data class LeafCertResult(
        val keyPair: KeyPair,
        val certificate: X509Certificate
    )
}
