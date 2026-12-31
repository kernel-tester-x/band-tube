package com.marvis.bandtube.interconnect

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets

class InterconnectBridge(
    private val context: Context,
    private val onStatus: (connected: Boolean, text: String) -> Unit,
    private val onCommand: (cmd: String) -> Unit
) {
    companion object {
        private const val TAG = "BandTubeBridge"
        private const val RETRY_MS = 5000L
    }

    private val main = Handler(Looper.getMainLooper())
    private var nodeApi: Any? = null
    private var authApi: Any? = null
    private var messageApi: Any? = null
    private var nodeId: String? = null
    private var nodeName: String = "Mi Band 10"
    private var running = false
    private var listenerProxy: Any? = null
    private var retryCount = 0

    fun start() {
        running = true
        retryCount = 0
        if (!initSdk()) {
            postStatus(false, "Xiaomi Wearable SDK unavailable")
            return
        }
        postStatus(false, "Searching for Mi Band 10...")
        discoverNode()
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        unregisterMessageListener()
        nodeId = null
    }

    fun isConnected(): Boolean = nodeId != null

    fun send(text: String): Boolean {
        val nid = nodeId ?: return false
        val api = messageApi ?: return false
        return try {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            val m = api.javaClass.methods.firstOrNull {
                it.name == "sendMessage" && it.parameterTypes.size == 2 && it.parameterTypes[1] == ByteArray::class.java
            } ?: return false
            m.invoke(api, nid, bytes)
            true
        } catch (e: Exception) {
            Log.w(TAG, "send failed: ${e.message}")
            false
        }
    }

    private fun initSdk(): Boolean {
        return try {
            val wearable = Class.forName("com.xiaomi.xms.wearable.Wearable")
            nodeApi = callFactory(wearable, "getNodeApi")
            authApi = callFactory(wearable, "getAuthApi")
            messageApi = callFactory(wearable, "getMessageApi")
            nodeApi != null && authApi != null && messageApi != null
        } catch (e: Exception) {
            Log.e(TAG, "SDK init error", e)
            false
        }
    }

    private fun callFactory(cls: Class<*>, name: String): Any? {
        return try {
            cls.getMethod(name, Context::class.java).invoke(null, context.applicationContext)
        } catch (_: Exception) {
            try { cls.getMethod(name).invoke(null) } catch (_: Exception) { null }
        }
    }

    private fun discoverNode() {
        if (!running) return
        val api = nodeApi ?: return
        try {
            val task = api.javaClass.getMethod("getConnectedNodes").invoke(api)
            attachTask(task, onOk = { res ->
                val list = res as? List<*>
                val first = list?.firstOrNull()
                if (first != null) {
                    val id = readProp(first, "getId", "id")?.toString()
                    val name = readProp(first, "getName", "name")?.toString() ?: "Mi Band 10"
                    if (!id.isNullOrEmpty()) {
                        nodeId = id
                        nodeName = name
                        postStatus(false, "Found $name, checking permission...")
                        checkAndRequestPermission(id)
                        return@attachTask
                    }
                }
                scheduleRetry("No band node found (tap Sync in Mi Fitness Mod)")
            }, onErr = { err ->
                scheduleRetry("Node lookup failed: $err")
            })
        } catch (e: Exception) {
            scheduleRetry("Node lookup error: ${e.message}")
        }
    }

    private fun checkAndRequestPermission(nid: String) {
        val api = authApi ?: return
        val perm = getDeviceManagerPerm() ?: run {
            registerMessageListener(nid)
            return
        }
        try {
            val checkM = api.javaClass.methods.firstOrNull { it.name == "checkPermission" && it.parameterTypes.size == 2 }
            if (checkM != null) {
                val task = checkM.invoke(api, nid, perm)
                attachTask(task, onOk = { granted ->
                    if (granted == true) {
                        registerMessageListener(nid)
                    } else {
                        requestPerm(nid, perm)
                    }
                }, onErr = { requestPerm(nid, perm) })
            } else {
                requestPerm(nid, perm)
            }
        } catch (_: Exception) {
            requestPerm(nid, perm)
        }
    }

    private fun requestPerm(nid: String, perm: Any) {
        val api = authApi ?: return
        try {
            val arr = java.lang.reflect.Array.newInstance(perm.javaClass, 1)
            java.lang.reflect.Array.set(arr, 0, perm)
            val reqM = api.javaClass.methods.firstOrNull { it.name == "requestPermission" && it.parameterTypes.size == 2 }
            if (reqM != null) {
                val task = reqM.invoke(api, nid, arr)
                attachTask(task, onOk = {
                    registerMessageListener(nid)
                }, onErr = { err ->
                    postStatus(false, "Permission denied: $err")
                })
            } else {
                registerMessageListener(nid)
            }
        } catch (e: Exception) {
            postStatus(false, "Permission error: ${e.message}")
        }
    }

    private fun registerMessageListener(nid: String) {
        val api = messageApi ?: return
        try {
            val listenerCls = Class.forName("com.xiaomi.xms.wearable.message.OnMessageReceivedListener")
            val proxy = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls)) { _, method, args ->
                if (method.name == "onMessageReceived" && args != null && args.size >= 2) {
                    val bytes = args[1] as? ByteArray
                    if (bytes != null) {
                        val txt = String(bytes, StandardCharsets.UTF_8)
                        main.post { onCommand(txt) }
                    }
                }
                null
            }
            listenerProxy = proxy
            val addM = api.javaClass.methods.firstOrNull { it.name == "addListener" && it.parameterTypes.size == 2 }
            if (addM != null) {
                val task = addM.invoke(api, nid, proxy)
                attachTask(task, onOk = {
                    postStatus(true, "Connected: $nodeName")
                }, onErr = { err ->
                    postStatus(false, "Listener failed: $err")
                })
            } else {
                postStatus(true, "Connected: $nodeName")
            }
        } catch (e: Exception) {
            postStatus(false, "Listener error: ${e.message}")
        }
    }

    private fun unregisterMessageListener() {
        val nid = nodeId ?: return
        val api = messageApi ?: return
        try {
            val remM = api.javaClass.methods.firstOrNull { it.name == "removeListener" && it.parameterTypes.size == 1 }
            remM?.invoke(api, nid)
        } catch (_: Exception) {}
    }

    private fun getDeviceManagerPerm(): Any? {
        return try {
            val cls = Class.forName("com.xiaomi.xms.wearable.auth.Permission")
            cls.getField("DEVICE_MANAGER").get(null)
        } catch (_: Exception) { null }
    }

    private fun readProp(obj: Any, getter: String, field: String): Any? {
        return try { obj.javaClass.getMethod(getter).invoke(obj) } catch (_: Exception) {
            try { obj.javaClass.getField(field).get(obj) } catch (_: Exception) { null }
        }
    }

    private fun attachTask(task: Any?, onOk: (Any?) -> Unit, onErr: (String) -> Unit) {
        if (task == null) { onErr("null task"); return }
        try {
            val okCls = Class.forName("com.xiaomi.xms.wearable.tasks.OnSuccessListener")
            val errCls = Class.forName("com.xiaomi.xms.wearable.tasks.OnFailureListener")
            val okProxy = Proxy.newProxyInstance(okCls.classLoader, arrayOf(okCls)) { _, m, args ->
                if (m.name == "onSuccess") main.post { onOk(args?.firstOrNull()) }
                null
            }
            val errProxy = Proxy.newProxyInstance(errCls.classLoader, arrayOf(errCls)) { _, m, args ->
                if (m.name == "onFailure") {
                    val e = args?.firstOrNull() as? Throwable
                    main.post { onErr(e?.message ?: "unknown") }
                }
                null
            }
            task.javaClass.getMethod("addOnSuccessListener", okCls).invoke(task, okProxy)
            task.javaClass.getMethod("addOnFailureListener", errCls).invoke(task, errProxy)
        } catch (e: Exception) {
            onErr(e.message ?: "task error")
        }
    }

    private fun scheduleRetry(msg: String) {
        if (!running) return
        retryCount++
        postStatus(false, "$msg (#$retryCount)")
        main.postDelayed({ discoverNode() }, RETRY_MS)
    }

    private fun postStatus(ok: Boolean, text: String) {
        main.post { onStatus(ok, text) }
    }
}
