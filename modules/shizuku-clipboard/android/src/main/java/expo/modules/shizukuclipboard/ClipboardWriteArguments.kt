package expo.modules.shizukuclipboard

import android.content.ClipData

/** Android changes the attribution and device arguments between API levels. */
internal object ClipboardWriteArguments {
    fun build(types: Array<Class<*>>, clip: ClipData, packageName: String): Array<Any?>? {
        // Never synthesize a signature without both the clip and caller package.
        if (types.count { it == ClipData::class.java } != 1 ||
            types.count { it == String::class.java } !in 1..2) return null
        var strings = 0
        return types.map { type ->
            when (type) {
                ClipData::class.java -> clip
                String::class.java -> if (strings++ == 0) packageName else null
                Int::class.javaPrimitiveType -> 0 // owner Android user and default device
                Boolean::class.javaPrimitiveType -> false
                else -> return null
            }
        }.toTypedArray()
    }
}
