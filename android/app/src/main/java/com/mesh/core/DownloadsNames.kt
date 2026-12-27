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

    /** Accept only Android's collision suffix, never an arbitrary provider rewrite. */
    fun isCollisionName(logical: String, physical: String): Boolean {
        val expected = encode(logical)
        if (physical == expected) return true
        val dot = expected.lastIndexOf('.')
        val stem = if (dot > 0) expected.substring(0, dot) else expected
        val extension = if (dot > 0) expected.substring(dot) else ""
        return Regex(Regex.escape(stem) + " \\([1-9][0-9]*\\)" + Regex.escape(extension)).matches(physical)
    }

    fun alias(path: String, physical: String, logical: String): String {
        TreeStorePath.name(logical)
        require(isCollisionName(logical, physical)) { "Unexpected download name." }
        require('\n' !in path && '\n' !in physical)
        return "$path\n$physical\n$logical"
    }

    /** Bind aliases to both the row's path and physical name, not just a reusable row ID. */
    fun resolve(path: String, physical: String, alias: String?): String {
        val parts = alias?.split('\n')
        if (parts?.size == 3 && parts[0] == path && parts[1] == physical &&
            runCatching { isCollisionName(parts[2], physical) }.getOrDefault(false)) return parts[2]
        return decode(physical)
    }
}
