package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.core.PathingChunk
import com.nekiplay.neopathfinder.pathing.core.Stance
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap

class FieldLabels internal constructor(
	private val labels: Long2DoubleOpenHashMap,
	walkNodes: List<Stance>? = null,
) {
	internal val walk = walkNodes?.let { WalkIndex(it) }

	// Walk labels have identical costs at both speeds. Index nearby route
	// nodes in reverse order so cheaper continuations are encountered early.
	internal inner class WalkIndex(nodes: List<Stance>) {
		private val buckets = Long2ObjectOpenHashMap<MutableList<Stance>>()

		init {
			for (i in nodes.indices.reversed()) {
				val at = nodes[i]
				val key = PathingChunk.key(at.x shr 3, at.z shr 3)
				buckets.getOrPut(key) { ArrayList() }.add(at)
			}
		}

		inline fun nearby(origin: Stance, reach: Int, visit: (Stance, Double) -> Unit) {
			for (x in ((origin.x - reach) shr 3)..((origin.x + reach) shr 3)) {
				for (z in ((origin.z - reach) shr 3)..((origin.z + reach) shr 3)) {
					val bucket = buckets.get(PathingChunk.key(x, z)) ?: continue
					for (i in bucket.indices) visit(bucket[i], label(bucket[i], SpeedClass.STOPPED))
				}
			}
		}
	}

	fun label(stance: Stance, speed: SpeedClass): Double = labels.get(PackedStance.pack(stance, speed))

	fun maps(stance: Stance): Boolean = label(stance, SpeedClass.STOPPED).isFinite() || label(stance, SpeedClass.MOVING).isFinite()

	internal fun maps(x: Int, y: Int, z: Int): Boolean {
		if (y !in PackedStance.Y_RANGE || x !in PackedStance.XZ_RANGE || z !in PackedStance.XZ_RANGE) return false
		val key = PackedStance.pack(x, y, z, SpeedClass.STOPPED)
		return labels.get(key).isFinite() || labels.get(PackedStance.withSpeed(key, SpeedClass.MOVING)).isFinite()
	}

	companion object {
		fun union(all: List<FieldLabels>): FieldLabels {
			if (all.size == 1) return all.first()
			val merged = Long2DoubleOpenHashMap(all.maxOf { it.labels.size })
			merged.defaultReturnValue(all.first().labels.defaultReturnValue())
			for (frame in all) merged.putAll(frame.labels)
			return FieldLabels(merged)
		}
	}
}
