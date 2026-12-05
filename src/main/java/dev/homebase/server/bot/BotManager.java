package dev.homebase.server.bot;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Vec3d;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Fighter bots. Uses Carpet's fake players (install "Carpet" from Modrinth on the server) because
 * correct fake-player networking is large and already solved there. This class equips the bots and drives them.
 */
public final class BotManager {
    private static final Logger LOG = LoggerFactory.getLogger("homebase/bots");
    private static final Map<String, Boolean> BOTS = new LinkedHashMap<>(); // name -> equipped
    private static int counter = 0;
    private static int tick = 0;

    private BotManager() {}

    public static void register() { ServerTickEvents.END_SERVER_TICK.register(BotManager::tick); }

    public static boolean carpetPresent(MinecraftServer s) {
        return s.getCommandManager().getDispatcher().getRoot().getChild("player") != null;
    }

    private static void run(MinecraftServer s, String cmd) {
        s.getCommandManager().executeWithPrefix(s.getCommandSource(), cmd);
    }

    /** Spawns [count] bots at the given player's position. ~30% get netherite, the rest diamond. */
    public static int spawn(MinecraftServer s, ServerPlayerEntity at, int count) {
        String who = at.getNameForScoreboard();
        for (int i = 0; i < count; i++) {
            String name = "HB_Bot" + (++counter);
            BOTS.put(name, false);
            run(s, "execute as " + who + " at @s run player " + name + " spawn");
        }
        LOG.info("Requested {} bots", count);
        return count;
    }

    public static int clear(MinecraftServer s) {
        int n = BOTS.size();
        for (String name : BOTS.keySet()) run(s, "player " + name + " kill");
        BOTS.clear();
        return n;
    }

    private static void equip(MinecraftServer s, String name, boolean hard) {
        String m = hard ? "netherite" : "diamond";
        run(s, "item replace entity " + name + " armor.head with minecraft:" + m + "_helmet");
        run(s, "item replace entity " + name + " armor.chest with minecraft:" + m + "_chestplate");
        run(s, "item replace entity " + name + " armor.legs with minecraft:" + m + "_leggings");
        run(s, "item replace entity " + name + " armor.feet with minecraft:" + m + "_boots");
        run(s, "item replace entity " + name + " weapon.mainhand with minecraft:" + m + "_sword");
        run(s, "item replace entity " + name + " weapon.offhand with minecraft:shield");
    }

    private static void tick(MinecraftServer s) {
        if (BOTS.isEmpty() || ++tick % 10 != 0) return;
        for (Map.Entry<String, Boolean> e : BOTS.entrySet()) {
            ServerPlayerEntity bot = s.getPlayerManager().getPlayer(e.getKey());
            if (bot == null) continue; // still joining
            if (!e.getValue()) { equip(s, e.getKey(), e.getKey().hashCode() % 10 < 3); e.setValue(true); }

            ServerPlayerEntity target = null;
            double best = 40 * 40;
            for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
                if (BOTS.containsKey(p.getNameForScoreboard()) || p.isSpectator()) continue;
                double d = p.squaredDistanceTo(bot);
                if (d < best) { best = d; target = p; }
            }
            if (target == null) { run(s, "player " + e.getKey() + " stop"); continue; }
            bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, new Vec3d(target.getX(), target.getEyeY(), target.getZ()));
            run(s, "player " + e.getKey() + " sprint");
            run(s, "player " + e.getKey() + " move forward");
            if (best < 3.2 * 3.2) run(s, "player " + e.getKey() + " attack once");
        }
    }
}
