package dev.homebase.server.bot;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.Blocks;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.*;
import java.util.function.Predicate;

/**
 * Bots are Carpet fake players (install the "Carpet" mod). This class gives them kits and decides, every tick,
 * which player action each one takes.
 */
public final class BotManager {
    public enum Type { FIGHTER, HARD, MACE, NAKED, NORMAL, NULL, REDSTONER, SLAYER, SPEAR, STACKED;
        public String id() { return name().toLowerCase(Locale.ROOT); } }

    private enum Mode { FOLLOW, ATTACK, SHIELD, JUMP, WALK, RUN, STOP }

    // hotbar slots as Carpet numbers them (1-9)
    private static final int WEAPON = 1, GAPPLE = 2, PEARL = 3, WIND = 4, HEAL = 5, WATER = 6, WEB = 7, BUFF = 8;

    private static final class Bot {
        final String name, owner; final Type type;
        Mode mode = Mode.FOLLOW;
        boolean joined, moving;
        int age, busy, life = -1, totems, totemDelay;
        int attackCd, appleCd, pearlCd, windCd, healCd, webCd;
        BlockPos water; ServerWorld waterWorld; int waterTicks;
        Bot(String name, String owner, Type type) {
            this.name = name; this.owner = owner; this.type = type;
            this.totems = switch (type) { case NAKED -> 0; case STACKED -> 20; case HARD, SLAYER, NULL -> 8; default -> 3; };
        }
    }

    private record Portal(ServerWorld world, Vec3d pos, String owner, int[] left) {}

    private static final Map<String, Bot> BOTS = new LinkedHashMap<>();
    private static final List<Portal> PORTALS = new ArrayList<>();
    private static final Random RANDOM = new Random();

    private BotManager() {}

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(BotManager::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> { BOTS.clear(); PORTALS.clear(); });
    }

    // ---------- chat style ----------

    public static Text msg(String body) {
        return Text.empty()
            .append(Text.literal("✦ Homebase ").formatted(Formatting.GOLD, Formatting.BOLD))
            .append(Text.literal("» ").formatted(Formatting.DARK_GRAY))
            .append(Text.literal(body).formatted(Formatting.AQUA));
    }

    private static void say(ServerCommandSource src, String body) { src.sendFeedback(() -> msg(body), false); }

    // ---------- commands ----------

    public static void registerCommands(CommandDispatcher<ServerCommandSource> dispatcher, Predicate<ServerCommandSource> allowed) {
        LiteralArgumentBuilder<ServerCommandSource> bot = CommandManager.literal("bot").requires(allowed)
            .executes(c -> {
                say(c.getSource(), "/bot spawn <type>, /bot follow|attack|shield|jump|walk|run|stop, /bot slayer attack, /bot clear");
                return 1; });

        LiteralArgumentBuilder<ServerCommandSource> spawn = CommandManager.literal("spawn");
        for (Type t : Type.values()) spawn.then(CommandManager.literal(t.id()).executes(c -> {
            ServerCommandSource src = c.getSource();
            if (!carpetPresent(src.getServer())) { say(src, "Bots need the Carpet mod on this server."); return 0; }
            ServerPlayerEntity p = src.getPlayerOrThrow();
            spawn(src.getServer(), (ServerWorld) p.getEntityWorld(), new Vec3d(p.getX(), p.getY(), p.getZ()), p.getNameForScoreboard(), t);
            return 1; }));
        bot.then(spawn);

        for (Mode m : Mode.values()) bot.then(CommandManager.literal(m.name().toLowerCase(Locale.ROOT)).executes(c -> {
            int n = setMode(c.getSource().getServer(), m, null);
            say(c.getSource(), n + " bot(s): " + m.name().toLowerCase(Locale.ROOT) + ".");
            return n; }));

        bot.then(CommandManager.literal("slayer").then(CommandManager.literal("attack").executes(c -> {
            int n = setMode(c.getSource().getServer(), Mode.ATTACK, Type.SLAYER);
            say(c.getSource(), n + " slayer(s) are going after everyone.");
            return n; })));

        bot.then(CommandManager.literal("clear").executes(c -> {
            say(c.getSource(), "Removed " + clear(c.getSource().getServer()) + " bot(s).");
            return 1; }));

        dispatcher.register(bot);
    }

    private static int setMode(MinecraftServer s, Mode m, Type only) {
        int n = 0;
        for (Bot b : BOTS.values()) {
            if (only != null && b.type != only) continue;
            b.mode = m; b.moving = false; b.busy = 0; n++;
            if (b.joined) { act(s, b, "stop"); offhand(s, b, m == Mode.SHIELD ? "shield" : b.totems > 0 ? "totem_of_undying" : "air"); }
        }
        return n;
    }

    public static boolean carpetPresent(MinecraftServer s) {
        return s.getCommandManager().getDispatcher().getRoot().getChild("player") != null;
    }

    private static void run(MinecraftServer s, String cmd) {
        s.getCommandManager().parseAndExecute(s.getCommandSource().withSilent(), cmd);
    }

    private static void act(MinecraftServer s, Bot b, String action) { run(s, "player " + b.name + " " + action); }

    // ---------- spawning ----------

    private static String newName(MinecraftServer s, Type t) {
        String chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789___";
        String name;
        do {
            if (t == Type.NULL) {
                StringBuilder sb = new StringBuilder("_");
                for (int i = 0; i < 11; i++) sb.append(chars.charAt(RANDOM.nextInt(chars.length())));
                name = sb.toString();
            } else name = "Bot" + (100 + RANDOM.nextInt(900));
        } while (BOTS.containsKey(name) || s.getPlayerManager().getPlayer(name) != null);
        return name;
    }

    private static Bot spawn(MinecraftServer s, ServerWorld w, Vec3d at, String owner, Type t) {
        Bot b = new Bot(newName(s, t), owner, t);
        BOTS.put(b.name, b);
        run(s, String.format(Locale.ROOT, "execute in %s positioned %.2f %.2f %.2f run player %s spawn",
            w.getRegistryKey().getValue(), at.x, at.y, at.z, b.name));
        return b;
    }

    /** Null Horn: a portal opens, then the Null steps out and attacks. It leaves after 60 seconds. */
    public static void nullPortal(ServerWorld w, Vec3d pos, String owner) {
        PORTALS.add(new Portal(w, pos, owner, new int[]{40}));
    }

    private static void tickPortals(MinecraftServer s) {
        Iterator<Portal> it = PORTALS.iterator();
        while (it.hasNext()) {
            Portal p = it.next();
            Vec3d c = p.pos();
            for (double y = 0; y <= 3; y += 0.25) for (double x = -1; x <= 1; x += 0.25) {
                boolean frame = Math.abs(x) == 1 || y == 0 || y == 3;
                if (frame || RANDOM.nextInt(12) == 0)
                    p.world().spawnParticles(ParticleTypes.REVERSE_PORTAL, c.x + x, c.y + y, c.z, 1, 0, 0, 0, 0);
            }
            if (--p.left()[0] > 0) continue;
            it.remove();
            Bot b = spawn(s, p.world(), c, p.owner(), Type.NULL);
            b.mode = Mode.ATTACK;
            b.life = 1200;
        }
    }

    public static int clear(MinecraftServer s) {
        int n = BOTS.size();
        for (Bot b : BOTS.values()) { act(s, b, "kill"); removeWater(b); }
        BOTS.clear();
        PORTALS.clear();
        return n;
    }

    // ---------- kits ----------

    private static void slot(MinecraftServer s, Bot b, String slot, String item) {
        run(s, "item replace entity " + b.name + " " + slot + " with " + item);
    }

    private static void offhand(MinecraftServer s, Bot b, String item) { slot(s, b, "weapon.offhand", "minecraft:" + item); }

    private static void hotbar(MinecraftServer s, Bot b, int n, String item) { slot(s, b, "hotbar." + (n - 1), item); }

    private static void equip(MinecraftServer s, Bot b) {
        run(s, "gamemode survival " + b.name);
        String m = switch (b.type) { case HARD, NULL, SLAYER, STACKED -> "netherite"; case NORMAL, REDSTONER -> "iron"; default -> "diamond"; };
        if (b.type != Type.NAKED) {
            String[][] armor = {{"head", "helmet"}, {"chest", "chestplate"}, {"legs", "leggings"}, {"feet", "boots"}};
            for (String[] a : armor) {
                String extra = "[enchantments={\"minecraft:protection\":4}";
                if (b.type == Type.NULL) extra += ",trim={pattern:\"minecraft:flow\",material:\"minecraft:netherite\"}";
                slot(s, b, "armor." + a[0], "minecraft:" + m + "_" + a[1] + extra + "]");
            }
        }
        String weapon = switch (b.type) {
            case MACE -> "minecraft:mace";
            case SPEAR -> "minecraft:" + m + "_spear";
            default -> "minecraft:" + m + "_sword[enchantments={\"minecraft:sharpness\":" + (m.equals("netherite") ? 5 : 3) + "}]";
        };
        hotbar(s, b, WEAPON, weapon);
        if (b.type != Type.NAKED) {
            hotbar(s, b, GAPPLE, "minecraft:golden_apple 64");
            hotbar(s, b, PEARL, "minecraft:ender_pearl 16");
            hotbar(s, b, WIND, "minecraft:wind_charge 64");
            hotbar(s, b, HEAL, "minecraft:splash_potion[potion_contents={potion:\"minecraft:strong_healing\"}]");
            hotbar(s, b, WATER, "minecraft:water_bucket");
            hotbar(s, b, WEB, "minecraft:cobweb 64");
            hotbar(s, b, BUFF, "minecraft:splash_potion[potion_contents={potion:\"minecraft:strong_strength\"}]");
            if (b.type == Type.REDSTONER) hotbar(s, b, 9, "minecraft:redstone_block 64");
            offhand(s, b, "totem_of_undying");
        }
        act(s, b, "hotbar " + WEAPON);
    }

    // ---------- brain ----------

    private static void tick(MinecraftServer s) {
        tickPortals(s);
        Iterator<Bot> it = BOTS.values().iterator();
        while (it.hasNext()) {
            Bot b = it.next();
            b.age++;
            tickWater(b);
            ServerPlayerEntity p = s.getPlayerManager().getPlayer(b.name);
            if (p == null) {
                // still joining, or died / left
                if (b.joined || b.age > 600) { removeWater(b); it.remove(); }
                continue;
            }
            if (!b.joined) {
                b.joined = true;
                equip(s, b);
                ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
                if (owner != null) owner.sendMessage(msg(b.name + " (" + b.type.id() + ") is here. /bot follow|attack|shield|jump|walk|run|stop, /bot slayer attack (after everyone), or /bot for the menu."), false);
                continue;
            }
            if (b.life > 0 && --b.life == 0) { act(s, b, "kill"); removeWater(b); it.remove(); continue; }
            think(s, b, p);
        }
    }

    private static void think(MinecraftServer s, Bot b, ServerPlayerEntity bot) {
        b.attackCd--; b.appleCd--; b.pearlCd--; b.windCd--; b.healCd--; b.webCd--;

        // a new totem takes a moment to move into the offhand, like a real player
        if (b.type != Type.NAKED && b.mode != Mode.SHIELD && b.totems > 0 && bot.getOffHandStack().isEmpty()) {
            if (++b.totemDelay >= 8) { offhand(s, b, "totem_of_undying"); b.totems--; b.totemDelay = 0; }
        }

        if (b.busy > 0) {
            if (--b.busy == 0) { act(s, b, "stop"); act(s, b, "hotbar " + WEAPON); b.moving = false; }
            return;
        }

        ServerWorld w = (ServerWorld) bot.getEntityWorld();

        // stuck in a cobweb: pour water on it, pick the water back up shortly after
        if (b.type != Type.NAKED && b.water == null && w.getBlockState(bot.getBlockPos()).isOf(Blocks.COBWEB)) {
            act(s, b, "hotbar " + WATER);
            act(s, b, "look down");
            b.water = bot.getBlockPos().toImmutable();
            b.waterWorld = w;
            b.waterTicks = 20;
            w.setBlockState(b.water, Blocks.WATER.getDefaultState());
            b.busy = 10;
            return;
        }

        switch (b.mode) {
            case STOP, SHIELD -> { if (b.mode == Mode.SHIELD && b.age % 20 == 0) act(s, b, "use continuous"); }
            case JUMP -> { if (b.age % 12 == 0) act(s, b, "jump once"); }
            case WALK, RUN -> {
                if (!b.moving) { act(s, b, b.mode == Mode.RUN ? "sprint" : "unsprint"); act(s, b, "move forward"); b.moving = true; }
            }
            case FOLLOW -> {
                ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
                if (owner == null || owner.getEntityWorld() != w) return;
                look(bot, owner);
                chase(s, b, bot.squaredDistanceTo(owner) > 9);
            }
            case ATTACK -> fight(s, b, bot, w);
        }
    }

    private static void fight(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        ServerPlayerEntity target = null;
        double best = 64 * 64;
        for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
            String n = p.getNameForScoreboard();
            if (p == bot || n.equals(b.owner) || p.getEntityWorld() != w || p.isSpectator() || p.isCreative() || !p.isAlive()) continue;
            Bot other = BOTS.get(n);
            if (other != null && (b.type != Type.SLAYER || other.owner.equals(b.owner) && other.type == Type.SLAYER)) continue;
            double d = bot.squaredDistanceTo(p);
            if (d < best) { best = d; target = p; }
        }
        if (target == null) { chase(s, b, false); return; }
        double dist = Math.sqrt(best);
        boolean supplies = b.type != Type.NAKED;
        float health = bot.getHealth();

        if (supplies) {
            if (health <= 8 && b.windCd <= 0 && bot.isOnGround() && dist < 6) {
                // wind charge at the feet to get away before healing
                use(s, b, WIND, "look down", 4);
                act(s, b, "jump once");
                b.windCd = 120;
                return;
            }
            if (health <= 10 && b.healCd <= 0) { hotbar(s, b, HEAL, "minecraft:splash_potion[potion_contents={potion:\"minecraft:strong_healing\"}]"); use(s, b, HEAL, "look down", 4); b.healCd = 80; return; }
            if (health <= 14 && b.appleCd <= 0) {
                act(s, b, "hotbar " + GAPPLE);
                act(s, b, "use continuous");
                b.busy = 36;
                b.appleCd = 200;
                return;
            }
            if (b.age % 1200 == 40) { hotbar(s, b, BUFF, "minecraft:splash_potion[potion_contents={potion:\"minecraft:strong_strength\"}]"); use(s, b, BUFF, "look down", 4); return; }
            if (dist > 14 && b.pearlCd <= 0) {
                bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, new Vec3d(target.getX(), target.getEyeY() + dist * 0.2, target.getZ()));
                act(s, b, "hotbar " + PEARL);
                act(s, b, "use once");
                b.busy = 4;
                b.pearlCd = 160;
                return;
            }
            if (dist < 4.5 && b.webCd <= 0) {
                BlockPos feet = target.getBlockPos();
                if (w.getBlockState(feet).isAir()) {
                    look(bot, target);
                    act(s, b, "hotbar " + WEB);
                    w.setBlockState(feet, Blocks.COBWEB.getDefaultState());
                    b.busy = 6;
                    b.webCd = 160;
                    return;
                }
            }
            if (b.type == Type.MACE && b.windCd <= 0 && bot.isOnGround() && dist < 4) {
                use(s, b, WIND, "look down", 4);
                act(s, b, "jump once");
                b.windCd = 80;
                return;
            }
        }

        look(bot, target);
        chase(s, b, dist > 2.5);
        double reach = b.type == Type.SPEAR ? 4.2 : 3.0;
        boolean smash = b.type == Type.MACE && !bot.isOnGround() && bot.getVelocity().y < -0.2;
        if (dist <= reach && (b.attackCd <= 0 || smash)) {
            act(s, b, "attack once");
            b.attackCd = switch (b.type) { case MACE -> 34; case SPEAR -> 22; case NORMAL, NAKED, REDSTONER -> 16; default -> 12; };
            if ((b.type == Type.HARD || b.type == Type.SLAYER || b.type == Type.NULL) && bot.isOnGround()) act(s, b, "jump once");
        }
    }

    private static void use(MinecraftServer s, Bot b, int slot, String look, int busy) {
        act(s, b, "hotbar " + slot);
        act(s, b, look);
        act(s, b, "use once");
        b.busy = busy;
    }

    private static void look(ServerPlayerEntity bot, ServerPlayerEntity at) {
        bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, new Vec3d(at.getX(), at.getEyeY(), at.getZ()));
    }

    private static void chase(MinecraftServer s, Bot b, boolean go) {
        if (go == b.moving) return;
        if (go) { act(s, b, "sprint"); act(s, b, "move forward"); } else act(s, b, "stop");
        b.moving = go;
    }

    private static void tickWater(Bot b) {
        if (b.water != null && --b.waterTicks <= 0) removeWater(b);
    }

    private static void removeWater(Bot b) {
        if (b.water == null) return;
        if (b.waterWorld.getBlockState(b.water).isOf(Blocks.WATER)) b.waterWorld.setBlockState(b.water, Blocks.AIR.getDefaultState());
        b.water = null;
        b.waterWorld = null;
    }
}
