package com.nekiplay.neopathfinder.pathing.world.store

import com.lambda.Lambda.LOG
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

/** One migration notice per installation, shared by all servers and Realms. */
internal class LegacyCacheNotice(private val root: Path) {
	private var handled = false

	fun check(dimension: Path, chat: (String) -> Unit) {
		if (handled) return
		if (!Files.isDirectory(dimension.resolve("chunks")) && !Files.isRegularFile(dimension.resolve("navigation.bin"))) return
		handled = true
		try {
			Files.createFile(root.resolve(".spawn-cache-notified"))
		} catch (_: FileAlreadyExistsException) {
			return
		} catch (error: IOException) {
			// A read-only installation can still suppress repeats for this session.
			LOG.warn("Could not save the terrain cache notice in $root", error)
		}
		chat("[NeoPathfinder] Old multiplayer caches are no longer used. Each lobby rebuilds its cache as you explore.")
	}
}
