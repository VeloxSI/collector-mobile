package com.example.csicollector

import java.nio.charset.StandardCharsets

/** The SD API uses canonical absolute paths. Keep archive entries relative and contained. */
internal object SdPaths {
    private val forbidden = "\"*/:<>?\\|"

    fun nameError(name: String): String? = when {
        name.isEmpty() -> "Enter a name."
        name == "." || name == ".." -> "Choose a different name."
        name.any { it.code < 32 || it.code == 127 || forbidden.contains(it) } ->
            "Names cannot contain /, \\, :, *, ?, quotes, <, > or |."
        name.last() == '.' || name.last() == ' ' -> "Names cannot end with a dot or space."
        name.toByteArray(StandardCharsets.UTF_8).size > 255 -> "Use a shorter name."
        else -> null
    }

    fun canonical(path: String): String {
        require(path.startsWith('/') && path.toByteArray(StandardCharsets.UTF_8).size <= 512) {
            "Invalid SD path."
        }
        if (path == "/") return path
        require(!path.endsWith('/') && path.drop(1).split('/').all { nameError(it) == null }) {
            "Invalid SD path."
        }
        return path
    }

    fun child(parent: String, name: String): String {
        canonical(parent)
        require(nameError(name) == null) { nameError(name) ?: "Invalid name." }
        return canonical(if (parent == "/") "/$name" else "$parent/$name")
    }

    fun parent(path: String): String {
        canonical(path)
        return path.substringBeforeLast('/', "").ifEmpty { "/" }
    }

    fun name(path: String): String = canonical(path).substringAfterLast('/').ifEmpty { "sd-card" }

    fun isDirectChild(parent: String, child: String): Boolean =
        runCatching { canonical(child); this.parent(child) == canonical(parent) && child != "/" }.getOrDefault(false)

    fun archivePath(root: String, path: String): String {
        canonical(root)
        canonical(path)
        require(path != "/" && (root == "/" || path == root || path.startsWith("$root/"))) {
            "The collector returned a file outside this folder."
        }
        return if (root == "/") path.drop(1)
            else name(root) + path.removePrefix(root)
    }
}
