package com.kesho.linksync.core.security

import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import com.goterl.lazysodium.interfaces.Box
import com.goterl.lazysodium.interfaces.Sign
import java.util.UUID

/**
 * Manages the device's cryptographic identity on Android.
 *
 * This class handles:
 * 1. Building a persistent Device ID (UUID).
 * 2. Generating and storing Ed25519 (Signing) and X25519 (Exchange) keypairs.
 * 3. Secure storage via EncryptedSharedPreferences.
 */
class IdentityManager(private val context: Context) {

    private val sodium = LazySodiumAndroid(SodiumAndroid())
    
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "linksync_identity_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_ED25519_SK = "ed25519_sk"
        private const val KEY_ED25519_PK = "ed25519_pk"
        private const val KEY_X25519_SK = "x25519_sk"
        private const val KEY_X25519_PK = "x25519_pk"
    }

    init {
        ensureIdentity()
    }

    private fun ensureIdentity() {
        synchronized(this) {
            val hasAllKeys = prefs.contains(KEY_DEVICE_ID) &&
                    prefs.contains(KEY_ED25519_SK) &&
                    prefs.contains(KEY_ED25519_PK) &&
                    prefs.contains(KEY_X25519_SK) &&
                    prefs.contains(KEY_X25519_PK)

            if (!hasAllKeys) {
                val deviceId = UUID.randomUUID().toString()
                val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

                // Generate Ed25519 Keypair (Sign)
                val ed25519KeyPair = sodium.cryptoSignKeypair()

                // Generate X25519 Keypair (Box/Diffie-Hellman)
                val x25519KeyPair = sodium.cryptoBoxKeypair()

                val success = prefs.edit()
                    .putString(KEY_DEVICE_ID, deviceId)
                    .putString(KEY_DEVICE_NAME, deviceName)
                    .putString(KEY_ED25519_SK, Base64.encodeToString(ed25519KeyPair.secretKey.asBytes, Base64.NO_WRAP))
                    .putString(KEY_ED25519_PK, Base64.encodeToString(ed25519KeyPair.publicKey.asBytes, Base64.NO_WRAP))
                    .putString(KEY_X25519_SK, Base64.encodeToString(x25519KeyPair.secretKey.asBytes, Base64.NO_WRAP))
                    .putString(KEY_X25519_PK, Base64.encodeToString(x25519KeyPair.publicKey.asBytes, Base64.NO_WRAP))
                    .commit() // Use commit for durability and atomicity

                if (!success) {
                    throw IllegalStateException("Failed to commit identity to EncryptedSharedPreferences")
                }
                
                // Final verification
                if (!prefs.contains(KEY_DEVICE_ID)) {
                    throw IllegalStateException("Identity write verification failed")
                }
            }
        }
    }

    fun getDeviceId(): String = prefs.getString(KEY_DEVICE_ID, null) 
        ?: throw IllegalStateException("Critical data KEY_DEVICE_ID missing")
    
    fun getDeviceName(): String = prefs.getString(KEY_DEVICE_NAME, "Android Device") ?: "Android Device"

    fun getPublicKey(): String = prefs.getString(KEY_ED25519_PK, null)
        ?: throw IllegalStateException("Critical data KEY_ED25519_PK missing")

    fun getXPublicKeyBytes(): ByteArray {
        val secretKey = getXSecretKeyBytes()
        val publicKey = ByteArray(32)
        sodium.cryptoScalarMultBase(publicKey, secretKey)
        return publicKey
    }
    
    /**
     * Derives a 32-byte shared secret using X25519 Diffie-Hellman.
     * @param peerPublicKey 32-byte X25519 public key.
     */
    fun deriveSharedSecret(peerPublicKey: ByteArray): ByteArray {
        val sharedSecret = ByteArray(32)
        val mySecretKey = getXSecretKeyBytes()
        
        val res = sodium.cryptoScalarMult(sharedSecret, mySecretKey, peerPublicKey)
        if (!res) {
            throw IllegalStateException("Failed to derive shared secret: Invalid peer public key?")
        }
        
        val secretHex = sharedSecret.take(4).joinToString("") { "%02x".format(it) }
        android.util.Log.i("IdentityManager", "🔑 Derived shared secret (first 4 bytes): $secretHex")
        
        return sharedSecret
    }

    private fun getXSecretKeyBytes(): ByteArray {
        val b64 = prefs.getString(KEY_X25519_SK, null) ?: throw IllegalStateException("X25519 secret key not found")
        return Base64.decode(b64, Base64.NO_WRAP)
    }
    
    /**
     * Returns the hex-encoded Ed25519 public key for the discovery payload.
     */
    fun getPublicKeyHex(): String {
        val b64 = prefs.getString(KEY_ED25519_PK, null) ?: return ""
        val bytes = Base64.decode(b64, Base64.NO_WRAP)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
