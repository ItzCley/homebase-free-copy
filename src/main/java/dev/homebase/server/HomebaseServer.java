package dev.homebase.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.homebase.net.Payloads;
import dev.homebase.server.auth.OwnerAuth;
import dev.homebase.server.config.ConfigStore;
import dev.homebase.server.net.AdminChannel;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HomebaseServer implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("homebase");
    public static ConfigStore CONFIG;
    public static OwnerAuth AUTH;

    @Override
    public void onInitialize() {
        CONFIG = new ConfigStore();
        CONFIG.load();
        AUTH = new OwnerAuth(CONFIG);
        Payloads.register();
        AdminChannel.register(CONFIG, AUTH);

        // Singleplayer / LAN: the first player to join the integrated server is the host, so they become owner.
        // Dedicated servers never auto-grant; use the console command instead.
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.getPlayer();
            if (!server.isDedicated() && CONFIG.owners().isEmpty()) {
                CONFIG.addOwner(p.getUuid());
                LOG.info("Integrated server: {} registered as owner", p.getUuid());
            }
            // Push state proactively; avoids a race with the client's own handshake.
            if (AUTH.isOwner(p) && ServerPlayNetworking.canSend(p, Payloads.HandshakeS2C.ID)) {
                ServerPlayNetworking.send(p, new Payloads.HandshakeS2C(true, "ok"));
                ServerPlayNetworking.send(p, new Payloads.ConfigSnapshotS2C(CONFIG.snapshotJson()));
            }
        });

        // /homebase owner add|remove <online player>: CONSOLE ONLY (no entity source), so nobody can self-promote.
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) ->
            dispatcher.register(CommandManager.literal("homebase")
                .requires(src -> src.getEntity() == null)
                .then(CommandManager.literal("owner")
                    .then(CommandManager.literal("add").then(CommandManager.argument("player", StringArgumentType.word()).executes(c -> {
                        ServerPlayerEntity t = c.getSource().getServer().getPlayerManager().getPlayer(StringArgumentType.getString(c, "player"));
                        if (t == null) { c.getSource().sendError(Text.literal("Player must be online")); return 0; }
                        boolean added = CONFIG.addOwner(t.getUuid());
                        c.getSource().sendFeedback(() -> Text.literal(added ? "Owner added" : "Already an owner"), true);
                        return 1; })))
                    .then(CommandManager.literal("remove").then(CommandManager.argument("player", StringArgumentType.word()).executes(c -> {
                        ServerPlayerEntity t = c.getSource().getServer().getPlayerManager().getPlayer(StringArgumentType.getString(c, "player"));
                        if (t == null) { c.getSource().sendError(Text.literal("Player must be online")); return 0; }
                        boolean removed = CONFIG.removeOwner(t.getUuid());
                        c.getSource().sendFeedback(() -> Text.literal(removed ? "Owner removed" : "Not an owner"), true);
                        return 1; }))))));
        LOG.info("Homebase server component loaded");
    }
}
