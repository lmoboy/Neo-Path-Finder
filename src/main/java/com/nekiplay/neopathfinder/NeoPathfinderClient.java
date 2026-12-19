package com.nekiplay.neopathfinder;

import com.nekiplay.neopathfinder.pathing.world.store.ChunkRecorder;
import com.lambda.event.EventFlow;
import com.lambda.event.events.ConnectionEvent;
import com.lambda.event.events.TickEvent;
import com.lambda.event.events.WorldEvent;
import com.nekiplay.neopathfinder.command.PathCommand;
import com.nekiplay.neopathfinder.pathing.world.store.TerrainDiskCache;
import com.nekiplay.neopathfinder.util.Logger;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;

/**
 * Pathfinder-only client entry point.
 */
public class NeoPathfinderClient implements ClientModInitializer {

    public static final String MOD_ID = NeoPathfinder.MOD_ID;
    public static NeoPathfinderClient instance;

    public static Minecraft mc() {
        return Minecraft.getInstance();
    }

    @Override
    public void onInitializeClient() {
        instance = this;
        Logger.sendLog("Initializing NeoPathfinder (pathfinder-only)...");
        com.nekiplay.neopathfinder.pathing.coarse.MoveLibraryPrewarm.startDefault();

        // Ported engine event bus: tick / chunk / disconnect hooks.
        ClientTickEvents.START_CLIENT_TICK.register(client -> EventFlow.INSTANCE.post(TickEvent.Pre.INSTANCE));
        ClientTickEvents.END_CLIENT_TICK.register(client -> EventFlow.INSTANCE.post(TickEvent.Post.INSTANCE));
        ClientTickEvents.END_CLIENT_TICK.register(client -> ChunkRecorder.tick());
        ClientChunkEvents.CHUNK_LOAD.register(ChunkRecorder::loaded);
        ClientChunkEvents.CHUNK_UNLOAD.register(ChunkRecorder::unloaded);
        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> EventFlow.INSTANCE.post(new WorldEvent.ChunkEvent.Load(chunk)));
        ClientChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> EventFlow.INSTANCE.post(new WorldEvent.ChunkEvent.Unload(chunk)));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            EventFlow.INSTANCE.post(new ConnectionEvent.Disconnect(null));
            ChunkRecorder.finishWorld();
            com.nekiplay.neopathfinder.pathing.world.streaming.WorldSpawnInfo.reset();
            TerrainDiskCache.closeAll();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            ChunkRecorder.finishWorld();
            TerrainDiskCache.shutdown();
        });
        // World render: path visualization.
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null || mc.player == null) {
                return;
            }
            com.nekiplay.neopathfinder.pathing.render.PathingRenderer.renderInWorld(context);
        });

        // Commands.
        ClientCommandRegistrationCallback.EVENT.register(
                (dispatcher, registryAccess) -> PathCommand.register(dispatcher));

        Logger.sendLog("NeoPathfinder initialized!");
    }

}
