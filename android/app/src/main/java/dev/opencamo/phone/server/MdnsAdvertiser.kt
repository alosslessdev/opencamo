package dev.opencamo.phone.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/**
 * Advertises `_opencamo._tcp` over mDNS/DNS-SD so desktop clients can find the phone without
 * typing an IP. TXT records: `ver=1`, `name=<device model>`.
 */
class MdnsAdvertiser(context: Context, private val deviceName: String) {

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.RegistrationListener? = null
    private var started = false

    fun start(port: Int) {
        if (started) return
        val info = NsdServiceInfo().apply {
            serviceName = "opencamo-$deviceName"
            serviceType = SERVICE_TYPE
            setAttribute("ver", "1")
            setAttribute("name", deviceName)
        }
        info.port = port
        Log.i(TAG, "registering $SERVICE_TYPE as '${info.serviceName}' port=$port")
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered ${info.serviceName} on ${info.port}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
                started = false
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS unregistration failed: $errorCode")
            }
        }
        listener = registration
        started = true
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS register threw: ${e.message}")
            listener = null
            started = false
        }
    }

    fun stop() {
        val registration = listener ?: return
        listener = null
        started = false
        runCatching { nsdManager.unregisterService(registration) }
    }

    private companion object {
        const val TAG = "MdnsAdvertiser"
        const val SERVICE_TYPE = "_opencamo._tcp"
    }
}
