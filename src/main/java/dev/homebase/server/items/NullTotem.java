package dev.homebase.server.items;

import dev.homebase.server.HomebaseServer;
import dev.homebase.server.bot.BotManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.stat.Stats;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The Totem Of Null. While a player carries it, the Nulls guard that player (see BotManager). When it pops,
 * every Null on the server is thrown into the void.
 *
 * A pop is detected from the vanilla "times used: totem of undying" statistic, which goes up the moment a
 * totem saves a player. The hand that held the Totem Of Null on the previous tick tells us which totem it was
 * (vanilla uses the main hand first, then the off hand).
 */
public final class NullTotem {
    private NullTotem() {}

    private static final class Seen { boolean init, mainTotem, mainNull, offNull; int used; }
    private static final Map<UUID, Seen> SEEN = new HashMap<>();

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(NullTotem::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> SEEN.clear());
    }

    /** True if the player carries a Totem Of Null anywhere in their inventory. */
    public static boolean has(ServerPlayerEntity p) {
        if (isNullTotem(p.getOffHandStack())) return true;
        for (int i = 0; i < p.getInventory().size(); i++)
            if (isNullTotem(p.getInventory().getStack(i))) return true;
        return false;
    }

    private static boolean isNullTotem(ItemStack s) { return AbilityItem.of(s) == AbilityItem.TOTEM_OF_NULL; }

    private static void tick(MinecraftServer s) {
        boolean on = HomebaseServer.CONFIG.isFeatureEnabled("unstable_smp");
        for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
            Seen seen = SEEN.computeIfAbsent(p.getUuid(), k -> new Seen());
            int used = p.getStatHandler().getStat(Stats.USED, Items.TOTEM_OF_UNDYING);
            boolean popped = seen.init && used > seen.used && (seen.mainTotem ? seen.mainNull : seen.offNull);
            if (popped && on) onPop(s, p);

            seen.used = used;
            seen.init = true;
            ItemStack main = p.getMainHandStack(), off = p.getOffHandStack();
            seen.mainTotem = main.isOf(Items.TOTEM_OF_UNDYING);
            seen.mainNull = isNullTotem(main);
            seen.offNull = isNullTotem(off);
        }
    }

    private static void onPop(MinecraftServer s, ServerPlayerEntity p) {
        int n = BotManager.voidNulls(s);
        p.sendMessage(BotManager.msg("The Totem Of Null shattered. " + n + " Null(s) were sent to the void."), false);
    }
}
