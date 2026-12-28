package com.lagradost.cloudstream4.desktop.web

import android.webkit.JavascriptInterface
import com.lagradost.cloudstream3.mvvm.logError
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** The methods of [target] an extension lets pages call, only those marked for it, and if they return something */
internal fun exposedMethods(target: Any): Map<String, Boolean> =
    methods(target).associate { it.name to (it.returnType != Void.TYPE && it.returnType != Unit::class.java) }

private fun methods(target: Any): List<Method> = target.javaClass.methods.filter { it.isAnnotationPresent(JavascriptInterface::class.java) }

/** Calls one of them with what the page gave, null if there is none that takes it */
internal fun callMethod(target: Any, name: String, arguments: List<Any?>): Any? {
    val method = methods(target).firstOrNull { it.name == name && it.parameterCount == arguments.size } ?: return null
    return try {
        method.isAccessible = true
        val result = method.invoke(target, *Array(arguments.size) { convert(arguments[it], method.parameterTypes[it]) })
        // Only what a page can be given, like on Android
        result as? String ?: result as? Number ?: result as? Boolean ?: (result as? Char)?.toString()
    } catch (e: InvocationTargetException) {
        logError(e.targetException)
        null
    } catch (e: Exception) {
        logError(e)
        null
    }
}

/** A value of JavaScript as the type the method takes, like Android does it */
private fun convert(value: Any?, type: Class<*>): Any? = when (type) {
    String::class.java, CharSequence::class.java -> when (value) {
        null, is String -> value
        // JavaScript has no whole numbers, 5 is not 5.0
        is Double -> if (value % 1.0 == 0.0 && value < 1e15 && value > -1e15) value.toLong().toString() else value.toString()
        is Number, is Boolean -> value.toString()
        else -> "undefined"
    }

    Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> value == true
    Int::class.javaPrimitiveType, Int::class.javaObjectType -> (value as? Number)?.toDouble()?.toInt() ?: 0
    Long::class.javaPrimitiveType, Long::class.javaObjectType -> (value as? Number)?.toLong() ?: 0L
    Double::class.javaPrimitiveType, Double::class.javaObjectType -> (value as? Number)?.toDouble() ?: 0.0
    Float::class.javaPrimitiveType, Float::class.javaObjectType -> (value as? Number)?.toFloat() ?: 0f
    else -> null
}
