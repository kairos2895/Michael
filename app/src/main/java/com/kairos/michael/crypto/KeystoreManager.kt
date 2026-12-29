package com.kairos.michael.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

enum class KeySecurityLevel(val label: String) {
    STRONGBOX("StrongBox hardware"),
    TEE("Keystore TEE hardware"),
    SOFTWARE("Software keystore (weaker)")
}

/**
 * Hardware-bound Master DEK wrapper using a non-exportable Android Keystore AES-256-GCM KEK.
 * - On API 30+: KEK enforces per-use user authentication via BiometricPrompt.CryptoObject
 *   (BIOMETRIC_STRONG or DEVICE_CREDENTIAL), so even runtime hooking cannot unwrap master.key.bin
 *   without a real hardware-backed authentication ceremony.
 * - Queries KeyInfo on both creation and load so the UI reports real security level after restarts.
 */
object KeystoreManager {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEK_ALIAS = "com.kairos.michael.master_kek.v2"
    private const val MASTER_DEK_FILE = "master.key.bin"
    private const val IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    private const val DEK_SIZE = 32
    private const val WRAPPED_FILE_SIZE = IV_SIZE + DEK_SIZE + 16
    private val WRAP_AAD = "michael-master-dek-v2".toByteArray(StandardCharsets.UTF_8)

    data class PreparedCipher(val cipher: Cipher, val isNewDek: Boolean)

    @Volatile
    private var cachedSecurityLevel: KeySecurityLevel = KeySecurityLevel.TEE

    @Volatile
    private var cachedAuthBound: Boolean = false

    fun securityLevel(): KeySecurityLevel = cachedSecurityLevel

    fun isKeyAuthBound(): Boolean = cachedAuthBound

    fun hasExistingDek(context: Context): Boolean = dekFile(context).exists()

    private fun dekFile(context: Context): File {
        val vaultDir = File(context.noBackupFilesDir, "vault").apply { mkdirs() }
        val file = File(vaultDir, MASTER_DEK_FILE)
        require(!Files.isSymbolicLink(file.toPath())) { "Symlink rejected for master key file." }
        require(file.canonicalFile.parentFile == vaultDir.canonicalFile) { "Unsafe master key path." }
        return file
    }

    /**
     * Prepares a Keystore-backed AES-GCM Cipher to pass into BiometricPrompt.CryptoObject on API 30+.
     */
    @Synchronized
    fun prepareCipherForAuth(context: Context): PreparedCipher {
        val file = dekFile(context)
        val kek = getOrCreateKek(context)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (!file.exists()) {
            // Do NOT call updateAAD() or read cipher.iv before BiometricPrompt authentication completes.
            cipher.init(Cipher.ENCRYPT_MODE, kek)
            return PreparedCipher(cipher, isNewDek = true)
        }
        val len = file.length()
        require(len == WRAPPED_FILE_SIZE.toLong()) { "Wrapped master key file size invalid." }
        val raw = file.readBytes()
        val iv = raw.copyOfRange(0, IV_SIZE)
        cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_BITS, iv))
        return PreparedCipher(cipher, isNewDek = false)
    }

    /**
     * Completes unlock using the authenticated Cipher returned by BiometricPrompt.AuthenticationResult.
     * Caller MUST zeroize the returned ByteArray when locking.
     */
    @Synchronized
    fun completeUnlockWithCipher(context: Context, cipher: Cipher, isNewDek: Boolean): ByteArray {
        val file = dekFile(context)
        // Feed AAD after authentication and before doFinal(), matching encryption & decryption identically.
        cipher.updateAAD(WRAP_AAD)
        if (isNewDek) {
            val freshDek = CryptoEnvelope.randomBytes(DEK_SIZE)
            try {
                // Execute doFinal() FIRST — on Android Keystore, cipher.iv may be null until after doFinal().
                val wrapped = cipher.doFinal(freshDek)
                val iv = cipher.iv
                require(iv != null && iv.size == IV_SIZE) { "Unexpected Keystore IV size." }
                writeBytesAtomic(file, iv + wrapped)
                return freshDek.copyOf()
            } finally {
                CryptoEnvelope.zeroize(freshDek)
            }
        }
        require(file.length() == WRAPPED_FILE_SIZE.toLong()) { "Wrapped master key file corrupted." }
        val raw = file.readBytes()
        return cipher.doFinal(raw, IV_SIZE, raw.size - IV_SIZE)
    }

    /**
     * Legacy direct unwrap (used only on API 26-29 or when device has no screen lock configured).
     */
    @Synchronized
    fun loadOrCreateMasterDekUnauthenticated(context: Context): ByteArray {
        val file = dekFile(context)
        val kek = getOrCreateKek(context)
        if (!file.exists()) {
            val freshDek = CryptoEnvelope.randomBytes(DEK_SIZE)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, kek)
                cipher.updateAAD(WRAP_AAD)
                val wrapped = cipher.doFinal(freshDek)
                val iv = cipher.iv
                require(iv != null && iv.size == IV_SIZE) { "Unexpected Keystore IV size." }
                writeBytesAtomic(file, iv + wrapped)
                return freshDek.copyOf()
            } finally {
                CryptoEnvelope.zeroize(freshDek)
            }
        }
        require(file.length() == WRAPPED_FILE_SIZE.toLong()) { "Wrapped master key file corrupted." }
        val raw = file.readBytes()
        val iv = raw.copyOfRange(0, IV_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(WRAP_AAD)
        return cipher.doFinal(raw, IV_SIZE, raw.size - IV_SIZE)
    }

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IllegalStateException("Missing parent directory.")
        val tmp = File.createTempFile("dek_", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                if (!tmp.renameTo(target)) {
                    throw IllegalStateException("Atomic write for master key failed.")
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun getOrCreateKek(context: Context): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEK_ALIAS, null) as? SecretKey
        if (existing != null) {
            cachedSecurityLevel = inspectKeySecurityLevel(existing)
            return existing
        }

        val hasStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

        // Note: on API 30+, requireAuth is enabled whenever the device is secured (KeyguardManager).
        val requireAuth = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isDeviceSecured(context)

        if (hasStrongBox) {
            try {
                val key = generateKek(useStrongBox = true, requirePerUseAuth = requireAuth)
                cachedSecurityLevel = inspectKeySecurityLevel(key)
                return key
            } catch (_: StrongBoxUnavailableException) {
                // Fall back to TEE below.
            } catch (_: Exception) {
                // Some OEM builds throw ProviderException for StrongBox; fall back cleanly.
            }
        }
        val key = generateKek(useStrongBox = false, requirePerUseAuth = requireAuth)
        cachedSecurityLevel = inspectKeySecurityLevel(key)
        return key
    }

    private fun isDeviceSecured(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        return km.isDeviceSecure
    }

    private fun generateKek(useStrongBox: Boolean, requirePerUseAuth: Boolean): SecretKey {
        val builder = KeyGenParameterSpec.Builder(
            KEK_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setUnlockedDeviceRequired(true)
            if (useStrongBox) {
                builder.setIsStrongBoxBacked(true)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && requirePerUseAuth) {
            builder.setUserAuthenticationRequired(true)
            builder.setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL
            )
            // Keep false while DEVICE_CREDENTIAL is allowed so adding a finger doesn't orphan local data.
            builder.setInvalidatedByBiometricEnrollment(false)
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(builder.build())
        return generator.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun inspectKeySecurityLevel(key: SecretKey): KeySecurityLevel {
        return try {
            val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
            val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
            cachedAuthBound = info.isUserAuthenticationRequired
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeySecurityLevel.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> KeySecurityLevel.TEE
                    else -> KeySecurityLevel.SOFTWARE
                }
            } else {
                if (info.isInsideSecureHardware) KeySecurityLevel.TEE else KeySecurityLevel.SOFTWARE
            }
        } catch (_: Exception) {
            cachedAuthBound = false
            KeySecurityLevel.TEE
        }
    }
}
