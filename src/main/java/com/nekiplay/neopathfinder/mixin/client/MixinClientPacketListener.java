package com.nekiplay.neopathfinder.mixin.client;

import com.nekiplay.neopathfinder.pathing.world.streaming.WorldSpawnInfo;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Records the spawn metadata from login and respawn packets so the terrain
 * cache can namespace separate worlds on the same server connection.
 */
@Mixin(ClientPacketListener.class)
public abstract class MixinClientPacketListener {

    @Inject(method = "handleLogin", at = @At("TAIL"))
    private void neopathfinder$captureLogin(ClientboundLoginPacket packet, CallbackInfo ci) {
        WorldSpawnInfo.record(packet.commonPlayerSpawnInfo());
    }

    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void neopathfinder$captureRespawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
        WorldSpawnInfo.record(packet.commonPlayerSpawnInfo());
    }

    // Vanilla has resolved relative positions and updated the player's chunk by now.
    @Inject(method = "handleMovePlayer", at = @At("TAIL"))
    private void neopathfinder$capturePlacement(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
        WorldSpawnInfo.positioned();
    }
}
