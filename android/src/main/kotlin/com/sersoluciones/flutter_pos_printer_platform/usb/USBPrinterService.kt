package com.sersoluciones.flutter_pos_printer_platform.usb

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.*
import android.os.Handler
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.sersoluciones.flutter_pos_printer_platform.R
import java.nio.charset.Charset
import java.util.*

class USBPrinterService private constructor(private var mHandler: Handler?) {
    private var mContext: Context? = null
    private var mUSBManager: UsbManager? = null
    private var mPermissionIndent: PendingIntent? = null
    private var mUsbDevice: UsbDevice? = null
    private var mUsbDeviceConnection: UsbDeviceConnection? = null
    private var mUsbInterface: UsbInterface? = null
    private var mEndPoint: UsbEndpoint? = null
    private var pendingBytes: ArrayList<Int>? = null
    var state: Int = STATE_USB_NONE

    fun setHandler(handler: Handler?) {
        mHandler = handler
    }

    private val mUsbDeviceReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (ACTION_USB_PERMISSION == action) {
                synchronized(this) {
                    val usbDevice: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        Log.i(LOG_TAG, "USB permission granted for device ${usbDevice?.deviceName}")
                        mUsbDevice = usbDevice
                        state = STATE_USB_CONNECTED
                        mHandler?.obtainMessage(STATE_USB_CONNECTED)?.sendToTarget()

                        pendingBytes?.let {
                            Log.v(LOG_TAG, "Executing pending print job")
                            val pending = ArrayList(it)
                            pendingBytes = null
                            printBytes(pending)
                        }
                    } else {
                        Log.e(LOG_TAG, "USB permission denied")
                        Toast.makeText(
                            context,
                            mContext?.getString(R.string.user_refuse_perm) + ": ${usbDevice?.deviceName}",
                            Toast.LENGTH_LONG
                        ).show()
                        state = STATE_USB_NONE
                        mHandler?.obtainMessage(STATE_USB_NONE)?.sendToTarget()
                    }
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED == action) {
                Log.v(LOG_TAG, "USB device detached")

                closeConnectionIfExists()
                state = STATE_USB_NONE
                mHandler?.obtainMessage(STATE_USB_NONE)?.sendToTarget()
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED == action) {
                Log.v(LOG_TAG, "USB device attached")
            }
        }
    }

    fun init(reactContext: Context?) {
        mContext = reactContext
        mUSBManager = mContext!!.getSystemService(Context.USB_SERVICE) as UsbManager
        mPermissionIndent = PendingIntent.getBroadcast(
            mContext,
            0,
            Intent(ACTION_USB_PERMISSION),
            PendingIntent.FLAG_IMMUTABLE
        )
        val filter = IntentFilter()
        filter.addAction(ACTION_USB_PERMISSION)
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        ContextCompat.registerReceiver(
            mContext!!,
            mUsbDeviceReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        Log.v(LOG_TAG, "ESC/POS Printer initialized")
    }

    fun closeConnectionIfExists() {
        try {
            mUsbInterface?.let {
                mUsbDeviceConnection?.releaseInterface(it)
            }

            mUsbDeviceConnection?.close()
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Error closing USB connection", e)
        } finally {
            mUsbInterface = null
            mEndPoint = null
            mUsbDevice = null
            mUsbDeviceConnection = null
        }
    }

    val deviceList: List<UsbDevice>
        get() {
            if (mUSBManager == null) {
                Toast.makeText(
                    mContext,
                    mContext?.getString(R.string.not_usb_manager),
                    Toast.LENGTH_LONG
                ).show()
                return emptyList()
            }
            return ArrayList(mUSBManager!!.deviceList.values)
        }

    fun selectDevice(vendorId: Int, productId: Int): Boolean {
        synchronized(printLock) {
            val usbDevices = deviceList

            for (usbDevice in usbDevices) {
                if (usbDevice.vendorId == vendorId && usbDevice.productId == productId) {
                    Log.v(LOG_TAG, "Selecting device vendorId=$vendorId productId=$productId")
                    mUsbDevice = usbDevice
                    if (!requestPermissionIfNeeded(usbDevice)) {
                        return true
                    }
                    state = STATE_USB_CONNECTED
                    mHandler?.obtainMessage(STATE_USB_CONNECTED)?.sendToTarget()
                    return true
                }
            }
            Log.e(LOG_TAG, "Printer device not found")
            return false
        }
    }

    private fun requestPermissionIfNeeded(device: UsbDevice): Boolean {
        if (mUSBManager == null) {
            return false
        }

        return if (!mUSBManager!!.hasPermission(device)) {
            Log.v(LOG_TAG, "Requesting USB permission")

            state = STATE_USB_CONNECTING
            mHandler?.obtainMessage(STATE_USB_CONNECTING)?.sendToTarget()

            mUSBManager!!.requestPermission(device, mPermissionIndent)

            false
        } else {
            true
        }
    }

    private fun openConnection(): Boolean {
        if (mUsbDevice == null) {
            Log.e(LOG_TAG, "USB Device is null")
            return false
        }

        if (mUSBManager == null) {
            Log.e(LOG_TAG, "USB Manager is null")
            return false
        }

        if (!mUSBManager!!.hasPermission(mUsbDevice)) {
            Log.e(LOG_TAG, "USB permission missing")
            return false
        }

        if (mUsbDeviceConnection != null) {
            Log.i(LOG_TAG, "USB already connected")
            return true
        }

        val usbInterface = mUsbDevice!!.getInterface(0)

        for (i in 0 until usbInterface.endpointCount) {
            val ep = usbInterface.getEndpoint(i)

            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) {
                val usbDeviceConnection = mUSBManager!!.openDevice(mUsbDevice)

                if (usbDeviceConnection == null) {
                    Log.e(LOG_TAG, "Failed opening USB connection")
                    return false
                }

                val claimed = usbDeviceConnection.claimInterface(usbInterface, true)

                if (!claimed) {
                    Log.e(LOG_TAG, "Failed claiming USB interface")

                    usbDeviceConnection.close()

                    return false
                }

                mUsbInterface = usbInterface
                mEndPoint = ep
                mUsbDeviceConnection = usbDeviceConnection

                Log.i(LOG_TAG, "USB connection established")

                return true
            }
        }

        Log.e(LOG_TAG, "No valid USB endpoint found")

        return false
    }

    fun printText(text: String): Boolean {
        val bytes = ArrayList<Int>()

        text.toByteArray(Charset.forName("UTF-8")).forEach {
            bytes.add(it.toInt())
        }

        return printBytes(bytes)
    }

    fun printRawData(data: String): Boolean {
        val rawBytes = Base64.decode(data, Base64.DEFAULT)
        val bytes = ArrayList<Int>()

        rawBytes.forEach {
            bytes.add(it.toInt())
        }

        return printBytes(bytes)
    }

    fun printBytes(bytes: ArrayList<Int>): Boolean {
        Log.v(LOG_TAG, "printBytes called")

        if (mUsbDevice == null) {
            Log.e(LOG_TAG, "USB device not selected")
            return false
        }

        if (!mUSBManager!!.hasPermission(mUsbDevice)) {
            Log.v(LOG_TAG, "Permission missing, saving pending print job")

            pendingBytes = ArrayList(bytes)

            requestPermissionIfNeeded(mUsbDevice!!)

            return true
        }

        val isConnected = openConnection()

        if (!isConnected) {
            Log.e(LOG_TAG, "Failed opening connection")
            return false
        }

        val endpoint = mEndPoint ?: return false
        val connection = mUsbDeviceConnection ?: return false
        val chunkSize = endpoint.maxPacketSize

        Thread {
            synchronized(printLock) {
                try {
                    val vectorData = Vector<Byte>()

                    for (value in bytes) {
                        vectorData.add(value.toByte())
                    }

                    val temp: Array<Any> = vectorData.toTypedArray()
                    val byteData = ByteArray(temp.size)

                    for (i in temp.indices) {
                        byteData[i] = temp[i] as Byte
                    }

                    var result = 0

                    if (byteData.size > chunkSize) {
                        var chunks = byteData.size / chunkSize

                        if (byteData.size % chunkSize > 0) {
                            chunks++
                        }

                        for (i in 0 until chunks) {
                            val start = i * chunkSize
                            val end = minOf(byteData.size, start + chunkSize)

                            val buffer = Arrays.copyOfRange(byteData, start, end)

                            result = connection.bulkTransfer(
                                endpoint,
                                buffer,
                                buffer.size,
                                100000
                            )

                            Log.v(LOG_TAG, "Chunk $i result=$result")
                        }
                    } else {
                        result = connection.bulkTransfer(
                            endpoint,
                            byteData,
                            byteData.size,
                            100000
                        )
                    }

                    Log.i(LOG_TAG, "Print result=$result")
                } catch (e: Exception) {
                    Log.e(LOG_TAG, "Print error", e)
                }
            }
        }.start()

        return true
    }

    companion object {

        @SuppressLint("StaticFieldLeak")
        private var mInstance: USBPrinterService? = null

        private const val LOG_TAG = "ESC POS Printer"
        private const val ACTION_USB_PERMISSION = "com.flutter_pos_printer.USB_PERMISSION"

        const val STATE_USB_NONE = 0
        const val STATE_USB_CONNECTING = 2
        const val STATE_USB_CONNECTED = 3

        private val printLock = Any()

        fun getInstance(handler: Handler): USBPrinterService {
            if (mInstance == null) {
                mInstance = USBPrinterService(handler)
            }

            return mInstance!!
        }
    }
}