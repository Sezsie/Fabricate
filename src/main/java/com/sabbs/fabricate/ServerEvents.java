package com.sabbs.fabricate;

import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.OnDatapackSyncEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Server-side lifecycle hooks for the planner architecture.
 *
 * <p>{@link ServerStartedEvent} logs that we're alive (the planner builds its
 * graph lazily on first use, so there's no eager work to do at boot).
 * {@link OnDatapackSyncEvent} fires after {@code /reload} and invalidates the
 * cached graph so the next plan rebuilds against the fresh recipe set.
 * {@link PlayerEvent.PlayerLoggedOutEvent} clears the player's opt-out entry.
 *
 * <p>{@link #onServerConfigChanged} is a mod-bus listener (registered by hand
 * in {@link Fabricate}, since this class subscribes to the Forge bus): the
 * server config controls which recipes the graph contains, so the graph is
 * invalidated whenever that config loads or changes.
 */
@Mod.EventBusSubscriber(modid = Fabricate.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public class ServerEvents {

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        Fabricate.LOGGER.info("[FAB-server] ServerStartedEvent (planner is on-demand; no pre-generation)");
    }

    @SubscribeEvent
    public static void onDatapackSync(OnDatapackSyncEvent event) {
        if (event.getPlayer() != null) return; // per-player login - skip
        Fabricate.LOGGER.info("[FAB-server] OnDatapackSyncEvent (post-reload) - invalidating planner graph");
        com.sabbs.fabricate.planner.PlannerService.invalidate();
    }

    /** Mod bus. Rebuild the graph lazily after any server-config load or edit. */
    public static void onServerConfigChanged(net.minecraftforge.fml.event.config.ModConfigEvent event) {
        if (event.getConfig().getSpec() != ModConfig.SERVER_SPEC) return;
        Fabricate.LOGGER.info("[FAB-server] server config {} - invalidating planner graph",
            event instanceof net.minecraftforge.fml.event.config.ModConfigEvent.Reloading ? "reloaded" : "loaded");
        com.sabbs.fabricate.planner.PlannerService.invalidate();
        // The client's plan preview uses the same filters (and receives the synced server
        // config), so rebuild it too. The client class is only touched on the client dist.
        if (net.minecraftforge.fml.loading.FMLEnvironment.dist == net.minecraftforge.api.distmarker.Dist.CLIENT) {
            com.sabbs.fabricate.client.ClientPlanPreview.invalidate();
        }
    }

    @SubscribeEvent
    public static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            OptOutRegistry.forget(player.getUUID());
        }
    }
}
