package com.nekiplay.neopathfinder.mixin.client;

import com.nekiplay.neopathfinder.pathing.world.store.ChunkRecorder;
import net.minecraft.client.multiplayer.ClientLevel;
import com.lambda.event.EventFlow;
import com.lambda.event.events.WorldEvent;
import com.nekiplay.neopathfinder.util.PacketGate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Posts WorldEvent.BlockUpdate.Client after vanilla applies a block state change.
 *
 * Mirrors lambda's WorldMixin (Yarn World.onBlockStateChanged -> official
 * Level.updatePOIOnBlockStateChange). This runs on the thread that applies the
 * change — the render thread for the client world — unlike packet-listener
 * injections, which run on the netty thread before the main-thread reschedule
 * and tripped PathingSession's client-thread assertion.
 *
 * Fires for both sides; the engine listener filters on world.isClientSide.
 */
@Mixin(Level.class)
public abstract class MixinLevel {

    @Inject(method = "updatePOIOnBlockStateChange", at = @At("TAIL"))
    private void neopathfinder$blockChanged(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        if (oldState != newState && (Object) this instanceof ClientLevel world) {
            ChunkRecorder.changed(world, pos);
        }
        if (!PacketGate.worldEvents) return;
        if (oldState != newState) {
            EventFlow.INSTANCE.post(new WorldEvent.BlockUpdate.Client((Level) (Object) this, pos, oldState, newState));
        }
    }
}