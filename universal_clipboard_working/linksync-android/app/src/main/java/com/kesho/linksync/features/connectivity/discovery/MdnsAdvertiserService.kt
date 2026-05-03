package com.kesho.linksync.features.connectivity.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.kesho.linksync.core.security.IdentityManager

/**
 * mDNS (NSD) Advertiser for making the Android device discoverable on the LAN.
 *
 * Broadcasts the LinkSync service type and includes identity metadata in TXT records.
 */
class MdnsAdvertiserService(
    private val context: Context,
    private val identityManager: IdentityManager,
    private val onRegistrationError: ((Int) -> Unit)? = null
) {

    companion object {
        private const val TAG = "MdnsAdvertiser"
        private const val SERVICE_TYPE = "_linksync._tcp"
    }

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun startAdvertising(port: Int) {
        stopAdvertising()

        nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = identityManager.getDeviceName()
            serviceType = SERVICE_TYPE
            setPort(port)
            
            // TXT Records (Identity & Metadata)
            setAttribute("id", identityManager.getDeviceId())
            setAttribute("name", identityManager.getDeviceName())
            setAttribute("os", "android")
            setAttribute("version", "1.0")
            setAttribute("pubkey", identityManager.getPublicKeyHex())
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS Service registered: ${nsdServiceInfo.serviceName}")
            }

            override fun onRegistrationFailed(nsdServiceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS Registration failed: $errorCode")
                onRegistrationError?.invoke(errorCode)
            }

            override fun onServiceUnregistered(nsdServiceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS Service unregistered")
            }

            override fun onUnregistrationFailed(nsdServiceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS Unregistration failed: $errorCode")
            }
        }

        nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
    }

    fun stopAdvertising() {
        try {
            registrationListener?.let {
                nsdManager?.unregisterService(it)
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "NSD service was not registered or already unregistered")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping mDNS advertising: ${e.message}")
        } finally {
            registrationListener = null
            nsdManager = null
        }
    }
}
