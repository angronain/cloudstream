package com.lagradost.cloudstream4.desktop.notify

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.SecretStores
import com.sun.jna.Callback
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Notifications through UNUserNotificationCenter. An Objective-C exception ends the whole app, so it is only used
 * when [isAvailable], and nothing nil is ever passed to it.
 */
internal class MacNotifications : NotificationSystem {
    /** The code of a block taking its arguments after the block itself. BOOL is one byte */
    private fun interface PermissionBlock : Callback {
        fun invoke(block: Pointer?, granted: Byte, error: Pointer?)
    }

    private fun interface ErrorBlock : Callback {
        fun invoke(block: Pointer?, error: Pointer?)
    }

    /** A method of the delegate: the notification center, a notification or response, and a block to call when done */
    private fun interface DelegateMethod : Callback {
        fun invoke(self: Pointer?, cmd: Pointer?, center: Pointer?, about: Pointer?, done: Pointer?)
    }

    private val center: Pointer
    private val delegate: Pointer
    private val waiting = ConcurrentLinkedQueue<AppNotification>()

    // Fields, so the JVM does not free what Objective-C calls
    private val onPermission = PermissionBlock { _, granted, error ->
        guarded {
            pool {
                error?.let { AppLog.log("Notifications: not allowed, ${describe(it)}") }
                Notifier.onPermission(granted.toInt() != 0)
                while (true) {
                    val next = waiting.poll() ?: break
                    if (granted.toInt() != 0) add(next)
                }
            }
        }
    }
    private val onAdded = ErrorBlock { _, error ->
        guarded { error?.let { AppLog.log("Notifications: not shown, ${describe(it)}") } }
    }
    private val willPresent = DelegateMethod { _, _, _, _, done ->
        // Also shown while the app is in front, macOS leaves them out otherwise. Banner (16) and list (8)
        guarded { callBlock(done, 24L) }
    }
    private val didReceive = DelegateMethod { _, _, _, response, done ->
        guarded {
            val request = send(send(response, "notification"), "request")
            val content = send(request, "content")
            Notifier.onClick(
                AppNotification(
                    text(send(request, "identifier")).orEmpty(), text(send(content, "title")).orEmpty(), text(send(content, "body")).orEmpty(),
                    text(send(send(content, "userInfo"), "objectForKey:", string(URL_KEY))),
                )
            )
        }
        guarded { callBlock(done) }
    }
    private val permissionBlock = block(onPermission, "v@?B@")
    private val addedBlock = block(onAdded, "v@?@")

    init {
        NativeLibrary.getInstance("/System/Library/Frameworks/UserNotifications.framework/UserNotifications")
        val delegateClass = objc.getFunction("objc_allocateClassPair").invokePointer(arrayOf(cls("NSObject"), "CloudStreamNotificationDelegate", 0L))
            ?: error("No notification delegate class")
        fun method(name: String, code: DelegateMethod) {
            objc.getFunction("class_addMethod").invokeInt(arrayOf(delegateClass, sel(name), code, "v@:@@@?"))
        }
        method("userNotificationCenter:willPresentNotification:withCompletionHandler:", willPresent)
        method("userNotificationCenter:didReceiveNotificationResponse:withCompletionHandler:", didReceive)
        objc.getFunction("objc_registerClassPair").invokeVoid(arrayOf(delegateClass))
        delegate = send(send(delegateClass, "alloc"), "init") ?: error("No notification delegate")
        center = pool { send(cls("UNUserNotificationCenter"), "currentNotificationCenter") } ?: error("No notification center")
        // The center does not keep its delegate, this object does by never releasing it
        send(center, "setDelegate:", delegate)
    }

    /** Asks the first time, after that macOS answers with what the user chose. Only alerts (4), no sounds or badges */
    override fun requestPermission() {
        pool { send(center, "requestAuthorizationWithOptions:completionHandler:", 4L, permissionBlock) }
    }

    override fun show(notification: AppNotification) {
        waiting += notification
        requestPermission()
    }

    private fun add(notification: AppNotification) {
        send(center, "addNotificationRequest:withCompletionHandler:", request(notification), addedBlock)
    }

    /** An autoreleased UNNotificationRequest shown right away */
    internal fun request(notification: AppNotification): Pointer {
        val content = send(send(send(cls("UNMutableNotificationContent"), "alloc"), "init"), "autorelease") ?: error("No notification content")
        send(content, "setTitle:", string(notification.title))
        send(content, "setBody:", string(notification.body))
        notification.url?.let {
            send(content, "setUserInfo:", send(cls("NSDictionary"), "dictionaryWithObject:forKey:", string(it), string(URL_KEY)))
        }
        return send(cls("UNNotificationRequest"), "requestWithIdentifier:content:trigger:", string(notification.id), content, null)
            ?: error("No notification request")
    }

    internal companion object {
        private const val URL_KEY = "url"
        private val objc = NativeLibrary.getInstance("objc")
        private val msgSend = objc.getFunction("objc_msgSend")

        /**
         * Without an app bundle, as when Gradle runs the app or the tests, UNUserNotificationCenter throws an exception
         * nothing can catch.
         */
        fun isAvailable(): Boolean = SecretStores.isInstalledApp && pool {
            val bundle = send(cls("NSBundle"), "mainBundle")
            !text(send(bundle, "bundleIdentifier")).isNullOrBlank() && text(send(bundle, "bundlePath"))?.endsWith(".app") == true
        }

        fun cls(name: String): Pointer = objc.getFunction("objc_getClass").invokePointer(arrayOf(name)) ?: error("No class $name")
        fun sel(name: String): Pointer = objc.getFunction("sel_registerName").invokePointer(arrayOf(name))

        /** Not called as a function with variable arguments, Apple Silicon passes those differently */
        fun send(receiver: Pointer?, selector: String, vararg arguments: Any?): Pointer? =
            msgSend.invokePointer(arrayOf(receiver, sel(selector), *arguments))

        /** As bytes, the default encoding of a Mac app is not always UTF-8 */
        fun string(value: String): Pointer =
            send(cls("NSString"), "stringWithUTF8String:", value.replace("\u0000", "").toByteArray() + 0) ?: error("No string")

        fun text(string: Pointer?): String? = string?.let { send(it, "UTF8String") }?.getString(0, "UTF-8")

        private fun describe(error: Pointer): String = text(send(error, "localizedDescription")) ?: "unknown error"

        inline fun <T> pool(block: () -> T): T {
            val pool = send(send(cls("NSAutoreleasePool"), "alloc"), "init")
            try {
                return block()
            } finally {
                send(pool, "drain")
            }
        }

        private inline fun guarded(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                logError(t)
            }
        }

        /**
         * An Objective-C block running [code]. It is a global one, which is never copied or freed, so it and [code]
         * have to be kept for as long as the app runs.
         */
        private fun block(code: Callback, signature: String): Memory {
            val types = Memory(signature.length + 1L).apply { setString(0, signature, "US-ASCII") }
            // Reserved, the size of the block, the types of its arguments
            val descriptor = Memory(24).apply {
                setLong(0, 0)
                setLong(8, 32)
                setPointer(16, types)
            }
            kept += types
            kept += descriptor
            return Memory(32).apply {
                setPointer(0, NativeLibrary.getInstance("System").getGlobalVariableAddress("_NSConcreteGlobalBlock"))
                // BLOCK_IS_GLOBAL and BLOCK_HAS_SIGNATURE
                setInt(8, (1 shl 28) or (1 shl 30))
                setInt(12, 0)
                setPointer(16, com.sun.jna.CallbackReference.getFunctionPointer(code))
                setPointer(24, descriptor)
            }
        }

        private val kept = mutableListOf<Memory>()

        /** Calls a block macOS gave, its code is the third field */
        private fun callBlock(block: Pointer?, vararg arguments: Any?) {
            block ?: return
            Function.getFunction(block.getPointer(16)).invokeVoid(arrayOf(block, *arguments))
        }
    }
}
