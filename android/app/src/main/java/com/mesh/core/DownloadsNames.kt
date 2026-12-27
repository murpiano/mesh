package com.mesh.core

/** Android 11 rewrites leading-dot MediaStore names. Keep logical names reversible. */
internal object DownloadsNames {
    private const val PREFIX = "mesh-encoded-"
    fun encode(name: String): String {
        TreeStorePath.name(name)
        if (!name.startsWith('.') && !name.startsWith(PREFIX)) return name
        return PREFIX + name.toByteArray(Charsets.UTF_8).joinToString("") {
            "%02x".format(it.toInt() and 255)
        } + ".bin"
    }
    fun decode(name: String): String {
        if (!name.startsWith(PREFIX) || !name.endsWith(".bin")) return name
        val hex = name.removePrefix(PREFIX).removeSuffix(".bin")
        if (hex.isEmpty() || hex.length % 2 != 0 || hex.any { it !in "0123456789abcdef" }) return name
        val decoded = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_8)
        return if (runCatching { encode(decoded) }.getOrNull() == name) decoded else name
    }
    fun encodePath(path: String) = path.trimEnd('/').split('/').joinToString("/", postfix = "/", transform = ::encode)
    fun decodePath(path: String) = path.trimEnd('/').split('/').joinToString("/", postfix = "/", transform = ::decode)
}
