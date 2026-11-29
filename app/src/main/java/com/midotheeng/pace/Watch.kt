/*
 * BLE link to the CMF Watch Pro 2. Auth flow ported from Gadgetbridge (AGPL-3.0-or-later).
 */
package com.midotheeng.pace

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.UUID

enum class LinkState { OFF, CONNECTING, AUTHENTICATING, READY }

interface WatchEvents {
    fun onState(state: LinkState)
    fun onReady()
    fun onCommand(cmd: Cmd, payload: ByteArray)
    fun onAuthFailed(reason: String)
    fun onKey(keyHex: String)
    fun onData(cmd: Cmd, payload: ByteArray) {}
}

@SuppressLint("MissingPermission")
class Watch(private val ctx: Context, private val prefs: Prefs, private val events: WatchEvents) {
    private val thread = HandlerThread("pace-ble").apply { start() }
    val handler = Handler(thread.looper)

    private val adapter: BluetoothAdapter? = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var gatt: BluetoothGatt? = null
    private val codec = CmfCodec()
    private val dataCodec = CmfCodec().apply { mtu = 180 } // face transfers use 180-byte frames
    private var wanted = false
    private var retries = 0

    @Volatile var state = LinkState.OFF
        private set

    /** Time we last heard anything from the watch. */
    @Volatile var lastRx = 0L
        private set

    /**
     * Make sure "Connected" is real: ask the watch something small; if it doesn't answer, the link
     * is dead even though Android still reports it, so drop it and reconnect.
     */
    fun checkAlive() = handler.post {
        if (state != LinkState.READY) return@post
        val asked = System.currentTimeMillis()
        send(Cmd.FIRMWARE_VERSION_GET, ByteArray(0))
        handler.postDelayed({
            if (state == LinkState.READY && lastRx < asked) {
                Log.w(TAG, "watch didn't answer, reconnecting")
                closeGatt(); setState(LinkState.OFF)
                if (wanted) { retries = 0; handler.postDelayed({ if (wanted && gatt == null) connect() }, 1000) }
            }
        }, 12_000)
    }

    // --- operation queue: Android allows one GATT operation at a time ---
    private sealed class Op {
        class Write(val uuid: UUID, val data: ByteArray) : Op()
        class Notify(val uuid: UUID) : Op()
        class Run(val block: () -> Unit) : Op()
    }

    private val ops = ArrayDeque<Op>()
    private var busy = false
    private val opTimeout = Runnable { Log.w(TAG, "op timeout"); busy = false; next() }

    private fun enqueue(op: Op) = handler.post { ops.add(op); if (!busy) next() }

    private fun next() {
        handler.removeCallbacks(opTimeout)
        val g = gatt ?: run { ops.clear(); busy = false; return }
        val op = ops.poll() ?: run { busy = false; return }
        busy = true
        when (op) {
            is Op.Run -> { op.block(); busy = false; next() }
            is Op.Write -> {
                val ch = find(g, op.uuid)
                if (ch == null) { busy = false; next(); return }
                // The data channel (watch faces) must be written without response; it is also much faster.
                val noResp = op.uuid == Uuids.DATA_WRITE &&
                    ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                val type = if (!noResp && ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                val ok = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(ch, op.data, type) == BluetoothGatt.GATT_SUCCESS
                } else {
                    ch.writeType = type
                    @Suppress("DEPRECATION") ch.setValue(op.data)
                    @Suppress("DEPRECATION") g.writeCharacteristic(ch)
                }
                if (!ok) { Log.w(TAG, "write failed"); busy = false; handler.postDelayed({ next() }, 50); return }
                handler.postDelayed(opTimeout, if (type == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) 4000 else 800)
            }
            is Op.Notify -> {
                val ch = find(g, op.uuid)
                if (ch == null) { busy = false; next(); return }
                g.setCharacteristicNotification(ch, true)
                val d = ch.getDescriptor(Uuids.CCCD)
                if (d == null) { busy = false; next(); return }
                val v = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                val ok = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(d, v) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION") d.setValue(v)
                    @Suppress("DEPRECATION") g.writeDescriptor(d)
                }
                if (!ok) { busy = false; next(); return }
                handler.postDelayed(opTimeout, 4000)
            }
        }
    }

    private fun find(g: BluetoothGatt, uuid: UUID): BluetoothGattCharacteristic? =
        g.services.firstNotNullOfOrNull { s -> s.getCharacteristic(uuid) }

    // --- public API ---

    fun connect(): Boolean = handler.post {
        wanted = true
        if (gatt != null) return@post
        val addr = prefs.address ?: return@post
        // With Bluetooth off a connection attempt can't work and leaves a dead handle behind;
        // we try again the moment Bluetooth comes back (see onBluetooth).
        if (adapter?.isEnabled != true) { setState(LinkState.OFF); return@post }
        val dev: BluetoothDevice = try { adapter!!.getRemoteDevice(addr) } catch (e: Exception) { null } ?: return@post
        setState(LinkState.CONNECTING)
        // First try a direct (fast) connection, after that let Android reconnect in the background.
        val auto = retries > 0
        Log.i(TAG, "connecting to $addr auto=$auto")
        gatt = dev.connectGatt(ctx, auto, callback, BluetoothDevice.TRANSPORT_LE)
        if (!auto) handler.postDelayed(directTimeout, 20_000)
    }

    private val directTimeout = Runnable {
        if (state == LinkState.CONNECTING) {
            Log.i(TAG, "direct connect timed out, switching to background reconnect")
            closeGatt(); retries++; connect()
        }
    }

    /** Phone Bluetooth switched off/on: drop the dead link, then reconnect straight away when it's back. */
    fun onBluetooth(on: Boolean) {
        handler.post {
            closeGatt()
            setState(LinkState.OFF)
            if (on && wanted) {
                retries = 0 // fast, direct attempt first
                handler.postDelayed({ if (wanted && gatt == null) connect() }, 1500)
            }
        }
    }

    /** The phone just saw the watch (e.g. back in range): if we're waiting, connect now. */
    fun kick() = handler.post {
        if (wanted && state == LinkState.OFF && gatt == null) { retries = 0; connect() }
    }

    fun disconnect(): Boolean = handler.post {
        wanted = false
        closeGatt()
        setState(LinkState.OFF)
    }

    fun send(cmd: Cmd, payload: ByteArray) {
        handler.post {
            Log.d(TAG, "send $cmd ${CmfCodec.hex(payload)}")
            codec.encode(cmd, payload).forEach { enqueue(Op.Write(Uuids.CMD_WRITE, it)) }
        }
    }

    /** Battery: slow, low-power link while idle; fast only while syncing or installing a face. */
    fun setFast(fast: Boolean) {
        handler.post {
            try {
                gatt?.requestConnectionPriority(
                    if (fast) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
                )
            } catch (_: Exception) {}
        }
    }

    /** Data channel (watch faces). */
    fun sendData(cmd: Cmd, payload: ByteArray) {
        handler.post { dataCodec.encode(cmd, payload).forEach { enqueue(Op.Write(Uuids.DATA_WRITE, it)) } }
    }

    private fun setKey(k: ByteArray?) { codec.sessionKey = k; dataCodec.sessionKey = k }

    fun quit() { disconnect(); handler.post { thread.quitSafely() } }

    private fun closeGatt() {
        handler.removeCallbacks(directTimeout)
        handler.removeCallbacks(opTimeout)
        handler.removeCallbacks(nonceRetry)
        ops.clear(); busy = false
        gatt?.let { try { it.disconnect(); it.close() } catch (_: Exception) {} }
        gatt = null
    }

    private fun setState(s: LinkState) { if (state != s) { state = s; events.onState(s) } }

    // --- auth (see Gadgetbridge CmfWatchProSupport) ---

    private val random1 = ByteArray(16)
    private val appSecret = ByteArray(16)
    private var longKey: ByteArray? = null
    private var freshTried = false

    private fun startAuth() {
        setState(LinkState.AUTHENTICATING)
        val keyHex = prefs.authKey
        if (!keyHex.isNullOrBlank()) {
            longKey = CmfCodec.unhex(keyHex)
            setKey(longKey)
            sendPhoneName()
        } else {
            Log.i(TAG, "no key yet, asking watch for secret")
            enqueue(Op.Write(Uuids.SHELL_WRITE, "AT GETSECRET".toByteArray()))
        }
    }

    private var nonceTries = 0
    private val nonceRetry: Runnable = object : Runnable {
        override fun run() {
            if (state == LinkState.AUTHENTICATING && nonceTries < 3) {
                nonceTries++
                send(Cmd.AUTH_NONCE_REQUEST, byteArrayOf(A5))
                handler.postDelayed(this, 4000)
            }
        }
    }

    private fun sendPhoneName() = send(Cmd.AUTH_PHONE_NAME, byteArrayOf(A5) + Build.MODEL.toByteArray(StandardCharsets.UTF_8))

    private fun onShell(value: ByteArray) {
        val s = String(value).trim()
        Log.d(TAG, "shell: $s")
        if (!s.startsWith("GETSECRET:")) return
        if (!s.endsWith(",OK") || s.length < 42) { fail("The watch refused to pair. Unbind it from Nothing X first."); return }
        SecureRandom().nextBytes(random1)
        CmfCodec.unhex(s.substring(10, 42)).copyInto(appSecret)
        val signed = CmfCodec.sha256(random1, appSecret)
        send(Cmd.AUTH_PAIR_REQUEST, random1 + signed)
    }

    private fun handle(cmd: Cmd, p: ByteArray) {
        Log.d(TAG, "got $cmd ${if (p.size <= 64) CmfCodec.hex(p) else "(${p.size} bytes)"}")
        when (cmd) {
            Cmd.AUTH_PAIR_REPLY -> {
                if (p.size < 48) { fail("Pairing reply too short"); return }
                val random2 = p.copyOfRange(0, 16)
                val signed2 = p.copyOfRange(16, 48)
                if (!CmfCodec.sha256(random2, appSecret).contentEquals(signed2)) { fail("Pairing signature mismatch"); return }
                val k1 = CmfCodec.sha256(random1, random2, appSecret).copyOfRange(0, 16)
                longKey = k1
                prefs.authKey = CmfCodec.hex(k1)
                events.onKey(CmfCodec.hex(k1))
                setKey(k1)
                sendPhoneName()
            }
            Cmd.AUTH_FAILED -> {
                if (!freshTried && !prefs.authKey.isNullOrBlank()) {
                    // Saved key no longer valid (watch restarted/reset): pair again automatically, once.
                    Log.i(TAG, "key rejected, pairing again")
                    freshTried = true
                    prefs.authKey = null
                    // A rejected key usually means the watch was reset: the faces Pace added are gone.
                    prefs.sp.edit().remove("pace_dial_ids").remove("watch_dials").remove("current_face").apply()
                    closeGatt()
                    setState(LinkState.CONNECTING)
                    handler.postDelayed({ if (wanted && gatt == null) connect() }, 1500)
                } else {
                    fail("The watch wouldn't pair. Unbind it in Nothing X (or reset the watch), close Nothing X, then tap Re-pair in Pace.")
                }
            }
            Cmd.AUTH_WATCH_MAC -> {
                send(Cmd.AUTH_NONCE_REQUEST, byteArrayOf(A5))
                nonceTries = 1
                handler.postDelayed(nonceRetry, 4000)
            }
            Cmd.AUTH_NONCE_REPLY -> {
                handler.removeCallbacks(nonceRetry)
                val k = longKey ?: return
                setKey(CmfCodec.sha256(p, k).copyOfRange(0, 16))
                send(Cmd.AUTHENTICATED_CONFIRM_REQUEST, byteArrayOf(A5))
            }
            Cmd.AUTHENTICATED_CONFIRM_REPLY -> {
                retries = 1
                freshTried = false
                setState(LinkState.READY)
                events.onReady()
            }
            else -> events.onCommand(cmd, p)
        }
    }

    private fun fail(reason: String) {
        Log.e(TAG, "auth failed: $reason")
        events.onAuthFailed(reason)
        wanted = false
        closeGatt()
        setState(LinkState.OFF)
    }

    // --- GATT callbacks (moved onto our thread) ---

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    handler.removeCallbacks(directTimeout)
                    Log.i(TAG, "connected, requesting MTU")
                    if (!g.requestMtu(247)) g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.i(TAG, "disconnected status=$status")
                    closeGatt()
                    setState(LinkState.OFF)
                    if (wanted) {
                        retries++
                        val delay = if (retries < 3) 2_000L else 10_000L
                        handler.postDelayed({ if (wanted && gatt == null) connect() }, delay)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (g != gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) { codec.mtu = mtu; dataCodec.mtu = minOf(mtu, 180) }
                Log.i(TAG, "mtu=$mtu")
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g != gatt) return@post
                if (find(g, Uuids.CMD_READ) == null || find(g, Uuids.CMD_WRITE) == null) {
                    Log.w(TAG, "CMF service missing, reconnecting")
                    g.disconnect(); return@post
                }
                enqueue(Op.Notify(Uuids.CMD_READ))
                enqueue(Op.Notify(Uuids.DATA_READ))
                enqueue(Op.Notify(Uuids.SHELL_READ))
                enqueue(Op.Run { startAuth() })
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            handler.post { if (g == gatt) { busy = false; next() } }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            handler.post { if (g == gatt) { busy = false; next() } }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            incoming(g, c.uuid, value.copyOf())
        }

        @Deprecated("pre-33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) incoming(g, c.uuid, c.value?.copyOf() ?: return)
        }
    }

    private fun incoming(g: BluetoothGatt, uuid: UUID, value: ByteArray) {
        handler.post {
            if (g != gatt) return@post
            lastRx = System.currentTimeMillis()
            when (uuid) {
                Uuids.CMD_READ -> codec.decode(value)?.let { (cmd, p) ->
                    try { handle(cmd, p) } catch (e: Exception) { Log.e(TAG, "handler crashed for $cmd", e) }
                }
                Uuids.DATA_READ -> dataCodec.decode(value)?.let { (cmd, p) ->
                    try { events.onData(cmd, p) } catch (e: Exception) { Log.e(TAG, "data handler crashed for $cmd", e) }
                }
                Uuids.SHELL_READ -> onShell(value)
                else -> {}
            }
        }
    }

    companion object { const val TAG = "PaceWatch" }
}
