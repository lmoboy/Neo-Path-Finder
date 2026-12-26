package com.nekiplay.neopathfinder.pathing.world.store

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class LegacyCacheNoticeTest {
	@get:Rule val folder = TemporaryFolder()

	@Test
	fun warnsOnceAcrossWorldsAndRestartsWithoutDeletingFiles() {
		val root = folder.root.toPath()
		val server = root.resolve("servers/lobby")
		val realm = root.resolve("realms/world")
		val messages = mutableListOf<String>()
		val first = LegacyCacheNotice(root)
		Files.createDirectories(server.resolve("spawn-x0-z0-a/chunks"))
		first.check(server, messages::add)
		assertTrue(messages.isEmpty())

		val old = Files.createDirectories(server.resolve("chunks")).resolve("r.0.0.bin")
		Files.writeString(old, "old")
		Files.createDirectories(realm)
		Files.createFile(realm.resolve("navigation.bin"))
		first.check(server, messages::add)
		first.check(realm, messages::add)
		LegacyCacheNotice(root).check(realm, messages::add)
		assertEquals(1, messages.size)
		assertEquals("old", Files.readString(old))
	}

	@Test
	fun savedNavigationAloneCanTriggerTheNotice() {
		val root = folder.root.toPath()
		val messages = mutableListOf<String>()
		Files.createFile(root.resolve("navigation.bin"))
		LegacyCacheNotice(root).check(root, messages::add)
		assertEquals(1, messages.size)
	}
}
