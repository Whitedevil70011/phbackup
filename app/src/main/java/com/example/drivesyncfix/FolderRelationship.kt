package com.example.drivesyncfix

/**
 * Compares folders by path components or Storage Access Framework document ids.
 * String prefixes are not used, so DCIM does not match DCIM2.
 */
object FolderRelationship {
    enum class Relation {
        SAME,
        LEFT_CONTAINS_RIGHT,
        RIGHT_CONTAINS_LEFT,
        UNRELATED
    }

    fun canonicalPathRelation(leftPath: String, rightPath: String): Relation {
        val left = components(leftPath)
        val right = components(rightPath)
        return componentRelation(left, right, ignoreCase = false)
    }

    /**
     * External-storage document ids look like "primary:DCIM/Camera".
     * Returns null when either id is not in that form.
     */
    fun externalDocumentRelation(leftDocumentId: String, rightDocumentId: String): Relation? {
        val left = parseExternalDocumentId(leftDocumentId) ?: return null
        val right = parseExternalDocumentId(rightDocumentId) ?: return null
        if (!left.volume.equals(right.volume, ignoreCase = true)) return Relation.UNRELATED
        val leftParts = components(left.relativePath)
        val rightParts = components(right.relativePath)
        return componentRelation(leftParts, rightParts, ignoreCase = false)
    }

    fun isBlockedSharedRelativePath(relativePath: String): Boolean {
        val parts = components(relativePath)
        for (index in 0 until parts.size - 1) {
            if (parts[index].equals("Android", ignoreCase = true) &&
                (parts[index + 1].equals("data", ignoreCase = true) || parts[index + 1].equals("obb", ignoreCase = true))
            ) {
                return true
            }
        }
        return false
    }

    private data class ExternalDocument(val volume: String, val relativePath: String)

    private fun parseExternalDocumentId(documentId: String): ExternalDocument? {
        val colon = documentId.indexOf(':')
        if (colon <= 0) return null
        return ExternalDocument(
            volume = documentId.substring(0, colon),
            relativePath = documentId.substring(colon + 1)
        )
    }

    private fun components(path: String): List<String> =
        path.trim().replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }

    private fun componentRelation(left: List<String>, right: List<String>, ignoreCase: Boolean): Relation {
        if (sameComponents(left, right, ignoreCase)) return Relation.SAME
        if (isPrefix(left, right, ignoreCase)) return Relation.LEFT_CONTAINS_RIGHT
        if (isPrefix(right, left, ignoreCase)) return Relation.RIGHT_CONTAINS_LEFT
        return Relation.UNRELATED
    }

    private fun sameComponents(left: List<String>, right: List<String>, ignoreCase: Boolean): Boolean {
        if (left.size != right.size) return false
        return left.indices.all { index -> left[index].equals(right[index], ignoreCase) }
    }

    private fun isPrefix(prefix: List<String>, full: List<String>, ignoreCase: Boolean): Boolean {
        if (prefix.isEmpty()) return full.isNotEmpty()
        if (prefix.size >= full.size) return false
        return prefix.indices.all { index -> prefix[index].equals(full[index], ignoreCase) }
    }
}
