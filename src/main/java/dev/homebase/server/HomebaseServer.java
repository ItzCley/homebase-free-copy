package dev.homebase.server;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.homebase.net.Payloads;
import dev.homebase.server.auth.OwnerAuth;
import dev.homebase.server.bot.BotManager;
import dev.homebase.server.items.AbilityEvents;
import dev.homebase.server.items.AbilityItem;
import dev.homebase.server.strength.StrengthManager;
import net.minecraft.item.ItemStack;
import java.util.ArrayList;
import java.util.List;
import dev.homebase.server.config.ConfigStore;
import dev.homebase.server.net.AdminChannel;
import dev.homebase.server.orbital.OrbitalEvents;
import dev.homebase.server.orbital.RodType;
import dev.homebase.server.orbital.Rods;
import dev.homebase.server.orbital.StrikeManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.command.argument.Vec3ArgumentType;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HomebaseServer implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("homebase");
    public static ConfigStore CONFIG;
    public static OwnerAuth AUTH;
    /** Current server (needed to look up registries, e.g. enchantments, when items are created). */
    public static volatile net.minecraft.server.MinecraftServer SERVER;

    private static boolean ownerOrConsole(ServerCommandSource src) {
        return src.getEntity() == null || (src.getPlayer() != null && AUTH.isOwner(src.getPlayer()));
    }

    @Override
    public void onInitialize() {
        CONFIG = new ConfigStore();
        CONFIG.load();
        AUTH = new OwnerAuth(CONFIG);
        Payloads.register();
        AdminChannel.register(CONFIG, AUTH);
        OrbitalEvents.register();
        BotManager.register();
        AbilityEvents.register();
        dev.homebase.server.items.NullTotem.register();
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTING.register(srv -> SERVER = srv);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(srv -> SERVER = null);
        StrengthManager.register();
        dev.homebase.server.features.ServerFeatures.register();

        // Singleplayer / LAN: the first player to join the integrated server is the host, so they become owner.
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.getPlayer();
            if (!server.isDedicated() && CONFIG.owners().isEmpty()) {
                CONFIG.addOwner(p.getUuid());
                LOG.info("Integrated server: {} registered as owner", p.getUuid());
            }
            if (AUTH.isOwner(p) && ServerPlayNetworking.canSend(p, Payloads.HandshakeS2C.ID)) {
                ServerPlayNetworking.send(p, new Payloads.HandshakeS2C(true, "ok"));
                ServerPlayNetworking.send(p, new Payloads.ConfigSnapshotS2C(CONFIG.snapshotJson()));
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> {
            LiteralArgumentBuilder<ServerCommandSource> root = CommandManager.literal("homebase").requires(HomebaseServer::ownerOrConsole);

            // /homebase owner add|remove <player>: console only, so nobody can self-promote
            root.then(CommandManager.literal("owner").requires(src -> src.getEntity() == null)
                .then(CommandManager.literal("add").then(CommandManager.argument("player", StringArgumentType.word()).executes(c -> {
                    ServerPlayerEntity t = c.getSource().getServer().getPlayerManager().getPlayer(StringArgumentType.getString(c, "player"));
                    if (t == null) { c.getSource().sendFeedback(() -> BotManager.msg("Player must be online."), false); return 0; }
                    boolean added = CONFIG.addOwner(t.getUuid());
                    c.getSource().sendFeedback(() -> BotManager.msg(added ? "Owner added." : "Already an owner."), true);
                    return 1; })))
                .then(CommandManager.literal("remove").then(CommandManager.argument("player", StringArgumentType.word()).executes(c -> {
                    ServerPlayerEntity t = c.getSource().getServer().getPlayerManager().getPlayer(StringArgumentType.getString(c, "player"));
                    if (t == null) { c.getSource().sendFeedback(() -> BotManager.msg("Player must be online."), false); return 0; }
                    boolean removed = CONFIG.removeOwner(t.getUuid());
                    c.getSource().sendFeedback(() -> BotManager.msg(removed ? "Owner removed." : "Not an owner."), true);
                    return 1; }))));

            // /homebase give <item|all> [player]
            LiteralArgumentBuilder<ServerCommandSource> give = CommandManager.literal("give");
            for (RodType t : RodType.values()) give.then(giveNode(t.id, () -> List.of(Rods.create(t))));
            for (AbilityItem a : AbilityItem.values()) give.then(giveNode(a.id, () -> List.of(a.create())));
            give.then(giveNode("all", () -> {
                List<ItemStack> all = new ArrayList<>();
                for (RodType t : RodType.values()) all.add(Rods.create(t));
                for (AbilityItem a : AbilityItem.values()) all.add(a.create());
                return all;
            }));
            root.then(give);

            // /homebase strength set <player> <0-5>
            root.then(CommandManager.literal("strength").then(CommandManager.literal("set")
                .then(CommandManager.argument("target", EntityArgumentType.player())
                    .then(CommandManager.argument("level", IntegerArgumentType.integer(0, StrengthManager.MAX)).executes(c -> {
                        ServerPlayerEntity t = EntityArgumentType.getPlayer(c, "target");
                        StrengthManager.set(t, IntegerArgumentType.getInteger(c, "level"));
                        return 1; })))));

            // /homebase heart remove <player> [amount] | reset <player>: takes extra (Heart item) hearts away again
            root.then(CommandManager.literal("heart")
                .then(CommandManager.literal("remove").then(CommandManager.argument("target", EntityArgumentType.player())
                    .executes(c -> removeHearts(c.getSource(), EntityArgumentType.getPlayer(c, "target"), 1))
                    .then(CommandManager.argument("amount", IntegerArgumentType.integer(1, StrengthManager.MAX_EXTRA_HEARTS))
                        .executes(c -> removeHearts(c.getSource(), EntityArgumentType.getPlayer(c, "target"), IntegerArgumentType.getInteger(c, "amount"))))))
                .then(CommandManager.literal("reset").then(CommandManager.argument("target", EntityArgumentType.player())
                    .executes(c -> removeHearts(c.getSource(), EntityArgumentType.getPlayer(c, "target"), StrengthManager.MAX_EXTRA_HEARTS)))));

            // /homebase tp farlands: coordinates of the original Far Lands (needs a Far Lands mod, see README)
            root.then(CommandManager.literal("tp").then(CommandManager.literal("farlands").executes(c -> {
                ServerPlayerEntity p = c.getSource().getPlayerOrThrow();
                p.requestTeleport(12550821, 320, 0);
                p.addStatusEffect(new net.minecraft.entity.effect.StatusEffectInstance(net.minecraft.entity.effect.StatusEffects.SLOW_FALLING, 600, 0));
                return 1; })));

            // /homebase strike <nuke|stab|wither> [x y z]
            LiteralArgumentBuilder<ServerCommandSource> strike = CommandManager.literal("strike");
            for (RodType t : RodType.values()) {
                if (!t.isStrike()) continue;
                strike.then(CommandManager.literal(t.id)
                    .executes(c -> strikeAt(c.getSource(), t, new Vec3d(c.getSource().getPlayerOrThrow().getX(), c.getSource().getPlayerOrThrow().getY(), c.getSource().getPlayerOrThrow().getZ())))
                    .then(CommandManager.argument("pos", Vec3ArgumentType.vec3())
                        .executes(c -> strikeAt(c.getSource(), t, Vec3ArgumentType.getVec3(c, "pos")))));
            }
            root.then(strike);

            dispatcher.register(root);
            BotManager.registerCommands(dispatcher, HomebaseServer::ownerOrConsole);
        });
        LOG.info("Homebase loaded");
    }

    private static ArgumentBuilder<ServerCommandSource, ?> giveNode(String name, java.util.function.Supplier<List<ItemStack>> items) {
        return CommandManager.literal(name)
            .executes(c -> give(c.getSource(), c.getSource().getPlayerOrThrow(), items.get()))
            .then(CommandManager.argument("target", EntityArgumentType.player())
                .executes(c -> give(c.getSource(), EntityArgumentType.getPlayer(c, "target"), items.get())));
    }

    private static int give(ServerCommandSource src, ServerPlayerEntity target, List<ItemStack> stacks) {
        // read the name first: giving a stack empties it, and an empty stack is called "Air"
        String what = stacks.size() == 1 ? "a " + stacks.get(0).getName().getString() : stacks.size() + " items";
        for (ItemStack st : stacks) target.giveItemStack(st);
        src.sendFeedback(() -> BotManager.msg("Gave " + target.getNameForScoreboard() + " " + what + "."), true);
        return stacks.size();
    }

    private static int removeHearts(ServerCommandSource src, ServerPlayerEntity target, int n) {
        int r = StrengthManager.removeHearts(target, n);
        target.sendMessage(Text.literal(r == 0 ? "You have no extra hearts." : "You lost " + r + " extra heart(s)."), true);
        src.sendFeedback(() -> BotManager.msg("Removed " + r + " extra heart(s) from " + target.getNameForScoreboard() + " (" + StrengthManager.hearts(target) + " left)."), true);
        return r;
    }

    private static int strikeAt(ServerCommandSource src, RodType t, Vec3d pos) {
        StrikeManager.schedule(src.getWorld(), pos, t, StrikeManager.DELAY_TICKS, src.getEntity() instanceof ServerPlayerEntity sp ? sp.getNameForScoreboard() : null);
        src.sendFeedback(() -> BotManager.msg("Orbital " + t.id + " strike incoming."), true);
        return 1;
    }
}
