package com.nekiplay.neopathfinder.pathing.world.store

import java.security.MessageDigest
import java.util.Locale

internal object TerrainCacheLayout {
	private val SAFE_NAME = Regex("[^a-z0-9._-]")

	fun singleplayerFolder(name: String, seed: Long): String =
		sanitize(name).take(48) + "-" + java.lang.Long.toUnsignedString(seed, 16)

	fun serverFolder(ip: String?, name: String?): String {
		val address = ip?.takeIf { it.isNotBlank() } ?: name.orEmpty().ifBlank { "unknown" }
		val normalized = address.trim().lowercase(Locale.ROOT)
		return sanitize(normalized).take(48) + "-" + digest(normalized)
	}

	fun worldFolder(known: Boolean, seed: Long, flat: Boolean, seaLevel: Int): String {
		if (!known) return "unknown"
		return buildString {
			append("seed-").append(java.lang.Long.toUnsignedString(seed, 16))
			if (flat) append("-flat")
			append("-sea").append(seaLevel)
		}
	}

	fun dimensionFolder(namespace: String, path: String, minY: Int, height: Int): String =
		sanitize(namespace) + "_" + sanitize(path) + "_y" + minY + "_h" + height

	fun sanitize(value: String): String =
		value.lowercase(Locale.ROOT).replace(SAFE_NAME, "_").trim('_').ifEmpty { "unknown" }

	private fun digest(value: String): String {
		val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
		return bytes.take(6).joinToString("") { "%02x".format(it) }
	}
}
