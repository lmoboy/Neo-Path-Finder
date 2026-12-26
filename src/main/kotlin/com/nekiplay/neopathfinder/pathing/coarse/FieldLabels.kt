package com.nekiplay.neopathfinder.pathing.coarse

import com.nekiplay.neopathfinder.pathing.core.Stance
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap

class FieldLabels internal constructor(private val labels: Long2DoubleOpenHashMap) {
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
