package dev.homebase.server.bot;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.homebase.server.items.NullTotem;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.*;
import java.util.function.Predicate;

/**
 * Bots are {@link BotPlayer}s: real server-side players with no client (no Carpet needed). This class gives them
 * kits and decides, every tick, which player action each one takes.
 */
public final class BotManager {
    public enum Type { FIGHTER, HARD, MACE, NAKED, NORMAL, NULL, REDSTONER, SLAYER, SPEAR, STACKED, MAFIA, WRAITH;
        public String id() { return name().toLowerCase(Locale.ROOT); } }

    private enum Mode { FOLLOW, ATTACK, SHIELD, JUMP, WALK, RUN, STOP }

    // hotbar slots, numbered 1-9
    private static final int WEAPON = 1, GAPPLE = 2, PEARL = 3, WIND = 4, HEAL = 5, WATER = 6, WEB = 7, MACE = 8, AXE = 9, ROCKET = 9;

    private static final class Bot {
        final String name, owner; final Type type;
        Mode mode = Mode.ATTACK; // hostile by default; /bot follow|stop still override
        boolean joined, moving;
        int age, busy, life = -1, totems, totemDelay;
        String skin;
        java.util.UUID lock; // the player a guarding Null is hunting until they die
        int attackCd, appleCd, pearlCd, windCd, healCd, webCd, ownerPotCd, turtleCd;
        int mendTicks, mendWait, mendCd, selfPotCd, hopCd, glanceCd, dodgeTicks, dodgeCd; // armour mending, self potions, human-like movement
        Vec3d glance;
        // limited supplies, never refilled once they run out
        int heals = 5, buffs = 2, chorus = 6, chorusCd;
        int swapBack, resprint, strafeTime, blockSeen, critWait;
        String strafe = "";
        int carts, cartCd, flyTicks, flyCd = 100;
        float lastHealth = 20;
        Vec3d aim;
        int stun, skinWait;
        boolean herald, guarding;
        int hornWait = 40;
        Vec3d forward;
        int stepOut, leaveWait; // walking out of a portal; ticks until the herald walks back into his
        boolean returning;
        Vec3d wanderTo;         // idle: where the bot is strolling to
        int wanderWait, wanderTime;
        boolean walking;        // strolling (no sprint) instead of running
        String help = "";       // a Null helping its owner: heal, turtle, buff or water
        int helpTime, helpWait, helpCd;
        double orbit;           // a Null's angle around its owner
        Vec3d portal;           // centre of the portal this bot came out of
        int rank = 1, invis = 4, invisCd = 10;
        boolean airGuard;                 // shield up because the target is in the air
        boolean nullLook, spearRun;       // wraith: dressed as a Null / this flight is a spear run
        int fState, fTick, rocketCd, passes, helpReact, mendRounds;
        double minDist;
        BlockPos water; ServerWorld waterWorld; int waterTicks;
        Bot(String name, String owner, Type type) {
            this.name = name; this.owner = owner; this.type = type;
            this.totems = switch (type) { case NAKED -> 0; case STACKED -> 6; case HARD, SLAYER -> 3; case NULL, MAFIA -> 0; default -> 2; };
            this.carts = type == Type.STACKED ? 8 : type == Type.HARD ? 4 : 0;
        }
    }

    private record Task(int[] left, Runnable action) {}
    private static final class Gate {
        final ServerWorld world; final Map<BlockPos, BlockState> placed = new LinkedHashMap<>(); int left; // position -> what was there before
        Gate(ServerWorld world, int left) { this.world = world; this.left = left; }
    }
    /** PvP mace build: Breach IV (cuts armour), Wind Burst III (launches back up for chained smashes). Density can not be combined with Breach. */
    private static final String MACE_ENCHANTS = "{\"minecraft:breach\":4,\"minecraft:wind_burst\":3,\"minecraft:unbreaking\":3,\"minecraft:mending\":1}";
    /** Elytra for the mace bots: Unbreaking III + Mending. */
    private static final String ELYTRA = "minecraft:elytra[enchantments={\"minecraft:unbreaking\":3,\"minecraft:mending\":1}]";
    private static final String HERALD_NAME = "_________";

    private static final Map<String, Bot> BOTS = new LinkedHashMap<>();
    /** Bots that died: their "left the game" message is shown even for Nulls. */
    private static final Set<String> DIED = new HashSet<>();

    static void markDied(String name) { DIED.add(name); }
    private static final List<Task> TASKS = new ArrayList<>();
    private static final List<Gate> GATES = new ArrayList<>();
    private static final Random RANDOM = new Random();
    // gray banner with: masoned, base gradient, gradient, bend, white roundel, indented bordure
    private static final String NULL_SHIELD = "shield[base_color=\"gray\",banner_patterns=["
        + "{pattern:\"minecraft:bricks\",color:\"black\"},"
        + "{pattern:\"minecraft:gradient_up\",color:\"black\"},"
        + "{pattern:\"minecraft:gradient\",color:\"black\"},"
        + "{pattern:\"minecraft:stripe_downright\",color:\"black\"},"
        + "{pattern:\"minecraft:circle\",color:\"white\"},"
        + "{pattern:\"minecraft:curly_border\",color:\"black\"}]]";
    // solid black skin, served from this project's GitHub repo (null.png must be on the main branch)
    private static final String NULL_SKIN = "https://raw.githubusercontent.com/ItzCley/homebase-free-copy/main/null.png";

    private BotManager() {}

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(BotManager::tick);
        // Nulls step out of portals: no "joined the game" / "left the game" in chat for them
        net.fabricmc.fabric.api.message.v1.ServerMessageEvents.ALLOW_GAME_MESSAGE.register((server, message, overlay) -> !isNullJoinOrLeave(message));
        // take the temporary portals down before the world saves
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> closeAllGates());
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> { BOTS.clear(); HELPER.clear(); TASKS.clear(); DIED.clear(); });
    }

    private static boolean isNullJoinOrLeave(Text message) {
        if (!(message.getContent() instanceof net.minecraft.text.TranslatableTextContent t)) return false;
        String key = t.getKey();
        if (!key.startsWith("multiplayer.player.joined") && !key.equals("multiplayer.player.left")) return false;
        if (t.getArgs().length == 0) return false;
        Object a = t.getArgs()[0];
        String name = a instanceof Text tx ? tx.getString() : String.valueOf(a);
        if (key.equals("multiplayer.player.left") && DIED.contains(name)) return false; // a Null that died does leave with a message
        Bot b = BOTS.get(name);
        return b != null && b.type == Type.NULL;
    }

    // ---------- chat style ----------

    public static Text msg(String body) {
        return Text.empty()
            .append(Text.literal("✦ Homebase ").styled(st -> st.withColor(0xFFD2A0).withBold(true)))
            .append(Text.literal("» ").styled(st -> st.withColor(0xAAAAAA)))
            .append(Text.literal(body).styled(st -> st.withColor(0x55E6C8)));
    }

    private static void say(ServerCommandSource src, String body) { src.sendFeedback(() -> msg(body), false); }

    // ---------- commands ----------

    public static void registerCommands(CommandDispatcher<ServerCommandSource> dispatcher, Predicate<ServerCommandSource> allowed) {
        LiteralArgumentBuilder<ServerCommandSource> bot = CommandManager.literal("bot").requires(allowed)
            .executes(c -> {
                say(c.getSource(), "/bot spawn <type|wraith [null]>, /bot follow|attack|shield|jump|walk|run|stop, /bot slayer attack, /bot clear");
                return 1; });

        LiteralArgumentBuilder<ServerCommandSource> spawn = CommandManager.literal("spawn");
        for (Type t : Type.values()) if (t != Type.MAFIA && t != Type.WRAITH) spawn.then(CommandManager.literal(t.id()).executes(c -> {
            ServerCommandSource src = c.getSource();
            if (!carpetPresent(src.getServer())) { say(src, "Bots need the Carpet mod on this server."); return 0; }
            ServerPlayerEntity p = src.getPlayerOrThrow();
            ServerWorld w = (ServerWorld) p.getEntityWorld();
            Vec3d here = new Vec3d(p.getX(), p.getY(), p.getZ());
            if (t == Type.NULL) {
                // the Null always steps out of a nether portal
                Vec3d f = cardinal(p.getYaw());
                emerge(w, here.add(f.multiply(4)), f.multiply(-1), p.getNameForScoreboard(), -1);
            } else spawn(src.getServer(), w, here, p.getNameForScoreboard(), t);
            return 1; }));
        // /bot spawn mafia [1-5]
        LiteralArgumentBuilder<ServerCommandSource> mafia = CommandManager.literal("mafia")
            .executes(c -> spawnMafia(c.getSource(), 1));
        for (int r = 1; r <= 5; r++) {
            int rank = r;
            mafia.then(CommandManager.literal(Integer.toString(r)).executes(c -> spawnMafia(c.getSource(), rank)));
        }
        spawn.then(mafia);
        // /bot spawn wraith [null]: elytra fighter (spear runs and mace dives); "null" dresses it as a Null with green rib trims
        LiteralArgumentBuilder<ServerCommandSource> wraith = CommandManager.literal("wraith").executes(c -> spawnWraith(c.getSource(), false));
        wraith.then(CommandManager.literal("null").executes(c -> spawnWraith(c.getSource(), true)));
        spawn.then(wraith);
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

    private static int spawnWraith(ServerCommandSource src, boolean nullLook) {
        ServerPlayerEntity p = src.getPlayer();
        if (p == null) return 0;
        MinecraftServer srv = src.getServer();
        Bot b = new Bot(newName(srv, nullLook ? Type.NULL : Type.WRAITH), p.getNameForScoreboard(), Type.WRAITH);
        b.nullLook = nullLook;
        BOTS.put(b.name, b);
        summon(srv, (ServerWorld) p.getEntityWorld(), new Vec3d(p.getX(), p.getY(), p.getZ()), b.name);
        return 1;
    }

    private static int spawnMafia(ServerCommandSource src, int rank) {
        if (!carpetPresent(src.getServer())) { say(src, "Bots need the Carpet mod on this server."); return 0; }
        ServerPlayerEntity p = src.getPlayer();
        if (p == null) return 0;
        Bot b = spawn(src.getServer(), (ServerWorld) p.getEntityWorld(), new Vec3d(p.getX(), p.getY(), p.getZ()), p.getNameForScoreboard(), Type.MAFIA);
        b.rank = rank;
        return 1;
    }

    private static int setMode(MinecraftServer s, Mode m, Type only) {
        int n = 0;
        for (Bot b : BOTS.values()) {
            if (b.herald || only != null && b.type != only) continue;
            b.mode = m; b.moving = false; b.busy = 0; b.swapBack = 0; b.resprint = 0; b.critWait = 0; b.strafe = ""; n++;
            if (b.flyTicks > 0) { b.flyTicks = 0; chestplate(s, b); }
            if (!b.joined) continue;
            act(s, b, "stop");
            act(s, b, "hotbar " + WEAPON);
            ServerPlayerEntity p = s.getPlayerManager().getPlayer(b.name);
            if (p == null) continue;
            boolean holdsTotem = p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING);
            if (m == Mode.SHIELD) {
                if (holdsTotem) b.totems++; // put it back in the bag
                offhand(s, b, b.type == Type.NULL ? NULL_SHIELD : "shield");
            } else if (b.type != Type.NULL && p.getOffHandStack().isOf(Items.SHIELD)) offhand(s, b, "air");
            b.guarding = false;
        }
        return n;
    }

    /** Bots no longer need Carpet; kept so older callers still work. */
    public static boolean carpetPresent(MinecraftServer s) { return true; }

    private static void run(MinecraftServer s, String cmd) {
        s.getCommandManager().parseAndExecute(s.getCommandSource().withSilent(), cmd);
    }

    private static void act(MinecraftServer s, Bot b, String action) {
        if (s.getPlayerManager().getPlayer(b.name) instanceof BotPlayer bp) bp.act(action);
    }

    // ---------- spawning ----------

    private static String newName(MinecraftServer s, Type t) {
        String chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789___";
        String name;
        do {
            if (t == Type.NULL) {
                StringBuilder sb = new StringBuilder("_");
                for (int i = 0; i < 11; i++) sb.append(chars.charAt(RANDOM.nextInt(chars.length())));
                name = sb.toString();
            } else name = playerName();
        } while (BOTS.containsKey(name) || s.getPlayerManager().getPlayer(name) != null);
        return name;
    }

    /** Made-up gamer tags (not copied from real accounts). Always within the 16 character limit. */
    private static String playerName() {
        String[] start = {"Vex", "Kyro", "Zeph", "Nyx", "Riven", "Frost", "Lumi", "Drax", "Pixel", "Mako", "Sorin", "Quill", "Astro", "Blaze", "Echo", "Juno"};
        String[] end = {"ify", "zz", "ito", "wave", "fps", "plays", "pvp", "ix", "core", "byte", "ly", "on"};
        String n = pick(start) + pick(end);
        switch (RANDOM.nextInt(6)) {
            case 0 -> n = n.toLowerCase(Locale.ROOT);
            case 1 -> n = n + RANDOM.nextInt(100);
            case 2 -> n = "x" + n + "_";
            case 3 -> n = "its" + n;
            case 4 -> n = n.toLowerCase(Locale.ROOT) + "_" + (RANDOM.nextInt(90) + 10);
            default -> {}
        }
        return n.length() > 16 ? n.substring(0, 16) : n;
    }

    /** Skins (Mojang account names, applied with SkinRestorer). Edit this list to change which skins bots can get. */
    private static final String[] SKINS = {"Notch", "jeb_", "Dinnerbone", "Grumm", "Searge", "Dream", "GeorgeNotFound", "Sapnap",
        "TommyInnit", "Tubbo_", "WilburSoot", "Skeppy", "BadBoyHalo", "Punz", "Quackity", "Ranboo", "Fundy", "Ph1LzA",
        "CaptainSparklez", "DanTDM", "Stampy", "TheDiamondMinecart", "Grian", "MumboJumbo", "Xisuma", "Etho", "Pearlescent_Moon"};

    /** A random skin that no other living bot has, if possible. */
    private static String randomSkin() {
        Set<String> used = new HashSet<>();
        for (Bot o : BOTS.values()) if (o.skin != null) used.add(o.skin);
        List<String> free = new ArrayList<>();
        for (String k : SKINS) if (!used.contains(k)) free.add(k);
        return free.isEmpty() ? pick(SKINS) : free.get(RANDOM.nextInt(free.size()));
    }

    private static String pick(String[] options) { return options[RANDOM.nextInt(options.length)]; }

    private static void summon(MinecraftServer s, ServerWorld w, Vec3d at, String name) {
        BotPlayer.spawn(s, w, name, at);
    }

    private static Bot spawn(MinecraftServer s, ServerWorld w, Vec3d at, String owner, Type t) {
        Bot b = new Bot(newName(s, t), owner, t);
        BOTS.put(b.name, b);
        summon(s, w, at, b.name);
        return b;
    }

    // ---------- the Null Horn sequence ----------

    /**
     * A portal opens behind the player and "_________" steps out and blows a Dream horn. Then portals open
     * further back and the Nulls come out of them. The {@code pos} argument is no longer used.
     */
    public static void nullPortal(ServerWorld w, Vec3d pos, String owner) {
        ServerPlayerEntity p = w.getServer().getPlayerManager().getPlayer(owner);
        if (p == null) return;
        Vec3d f = cardinal(p.getYaw());
        Vec3d at = new Vec3d(p.getX(), p.getY(), p.getZ()).subtract(f.multiply(4));
        Vec3d door = openGate(w, at, f, 300);
        later(30, () -> {
            MinecraftServer s = w.getServer();
            if (BOTS.containsKey(HERALD_NAME) || s.getPlayerManager().getPlayer(HERALD_NAME) != null) return;
            Bot b = new Bot(HERALD_NAME, owner, Type.NULL);
            b.herald = true;
            b.mode = Mode.STOP;
            b.forward = f;
            b.portal = door;
            b.stepOut = 16;
            b.life = 400;
            BOTS.put(b.name, b);
            summon(s, w, door, b.name);
        });
    }

    private static void nullsArrive(ServerWorld w, Vec3d herald, Vec3d f, String owner) {
        Vec3d side = new Vec3d(-f.z, 0, f.x);
        for (int i = -1; i <= 1; i++)
            emerge(w, herald.subtract(f.multiply(6)).add(side.multiply(i * 5)), f, owner, -1); // -1 = never despawn
    }

    /** Opens a portal, then a Null walks out of it. */
    private static void emerge(ServerWorld w, Vec3d at, Vec3d f, String owner, int life) {
        Vec3d door = openGate(w, at, f, 120);
        later(30, () -> {
            Bot b = spawn(w.getServer(), w, door, owner, Type.NULL); // appears in the portal ...
            b.mode = Mode.ATTACK;
            b.life = life;
            b.forward = f;
            b.portal = door;
            b.stepOut = 16;                                           // ... and walks out of it
        });
    }

    private static Vec3d cardinal(float yaw) {
        Vec3d d = Vec3d.fromPolar(0, yaw);
        return Math.abs(d.x) > Math.abs(d.z) ? new Vec3d(Math.signum(d.x), 0, 0) : new Vec3d(0, 0, Math.signum(d.z));
    }

    /**
     * A temporary vanilla-looking nether portal: obsidian frame 4 wide x 5 tall, opening 2 wide x 3 tall, standing on the
     * ground with the bottom row of the frame in the ground. Whatever it replaces (grass, dirt, plants, ...) is put back
     * when it closes. Chests and other block entities, and unbreakable blocks, are never touched.
     */
    private static Vec3d openGate(ServerWorld w, Vec3d at, Vec3d f, int ticks) {
        boolean alongZ = Math.abs(f.x) > 0.5;
        BlockState portal = Blocks.NETHER_PORTAL.getDefaultState()
            .with(NetherPortalBlock.AXIS, alongZ ? Direction.Axis.Z : Direction.Axis.X);
        BlockPos base = BlockPos.ofFloored(at);
        Gate gate = new Gate(w, ticks);
        for (int y = -1; y <= 3; y++) for (int i = -1; i <= 2; i++) {
            BlockPos pos = alongZ ? base.add(0, y, i) : base.add(i, y, 0);
            BlockState old = w.getBlockState(pos);
            if (w.getBlockEntity(pos) != null || old.getHardness(w, pos) < 0) continue;
            boolean frame = y == -1 || y == 3 || i == -1 || i == 2;
            // flags 18: send to players, but no neighbour updates, so the portal does not pop
            w.setBlockState(pos, frame ? Blocks.OBSIDIAN.getDefaultState() : portal, 18);
            gate.placed.put(pos.toImmutable(), old);
        }
        GATES.add(gate);
        w.spawnParticles(ParticleTypes.REVERSE_PORTAL, at.x, at.y + 1.5, at.z, 80, 0.8, 1.2, 0.8, 0.1);
        // the middle of the 2x3 opening, on the floor: this is where the ones stepping out of it appear
        return alongZ ? new Vec3d(base.getX() + 0.5, base.getY(), base.getZ() + 1.0)
                      : new Vec3d(base.getX() + 1.0, base.getY(), base.getZ() + 0.5);
    }

    private static void closeGate(Gate g) {
        for (Map.Entry<BlockPos, BlockState> e : g.placed.entrySet()) {
            BlockState now = g.world.getBlockState(e.getKey());
            if (now.isOf(Blocks.OBSIDIAN) || now.isOf(Blocks.NETHER_PORTAL)) g.world.setBlockState(e.getKey(), e.getValue(), 18);
        }
    }

    private static void closeAllGates() {
        GATES.forEach(BotManager::closeGate);
        GATES.clear();
    }

    private static void later(int ticks, Runnable action) { TASKS.add(new Task(new int[]{ticks}, action)); }

    private static void tickEvents() {
        List<Task> due = new ArrayList<>();
        TASKS.removeIf(t -> --t.left()[0] <= 0 && due.add(t));
        due.forEach(t -> t.action().run());
        GATES.removeIf(g -> {
            if (--g.left > 0) return false;
            closeGate(g);
            return true;
        });
    }

    /** The Totem Of Null popped: every Null (and the herald) falls into the void. Returns how many there were. */
    public static int voidNulls(MinecraftServer s) {
        TASKS.clear(); // Nulls that are still stepping out of a portal never arrive
        int n = 0;
        for (Bot b : new ArrayList<>(BOTS.values())) {
            if (b.type != Type.NULL) continue;
            n++;
            ServerPlayerEntity p = s.getPlayerManager().getPlayer(b.name);
            if (p != null) toVoid(p);
        }
        return n;
    }

    private static final String CONTENTS_BUFF = "custom_color:5635925,custom_effects:[{id:\"minecraft:strength\",amplifier:1,duration:3600},{id:\"minecraft:speed\",amplifier:0,duration:3600},{id:\"minecraft:fire_resistance\",amplifier:0,duration:3600}]";

    /** G / Y keybinds: the nearest Null that is not busy helping comes over to {@code owner} (kind: "buff" or "turtle"). */
    public static boolean requestHelp(MinecraftServer s, ServerPlayerEntity owner, String kind) {
        Bot b = helperFor(s, owner, (ServerWorld) owner.getEntityWorld());
        if (b == null || !b.help.isEmpty()) return false;
        b.help = kind;
        b.helpTime = 0;
        b.helpWait = 20 + RANDOM.nextInt(25); b.helpReact = 10 + RANDOM.nextInt(25);
        return true;
    }

    /** The Null that currently helps this owner: picked at random (not the nearest) and kept until it has helped. */
    private static final Map<String, String> HELPER = new HashMap<>();

    private static Bot helperFor(MinecraftServer s, ServerPlayerEntity owner, ServerWorld w) {
        String key = owner.getNameForScoreboard();
        List<Bot> pool = new ArrayList<>();
        for (Bot b : BOTS.values()) {
            if (b.type != Type.NULL || b.herald || !b.joined || b.stepOut > 0 || !b.owner.equals(key)) continue;
            ServerPlayerEntity p = s.getPlayerManager().getPlayer(b.name);
            if (p == null || !p.isAlive() || p.getEntityWorld() != w || p.squaredDistanceTo(owner) > 64 * 64) continue;
            pool.add(b);
        }
        if (pool.isEmpty()) return null;
        Bot cur = BOTS.get(HELPER.get(key));
        if (cur != null && pool.contains(cur)) return cur;
        Bot pick = pool.get(RANDOM.nextInt(pool.size()));
        HELPER.put(key, pick.name);
        return pick;
    }

    private static Bot nearestNull(MinecraftServer s, ServerPlayerEntity owner, ServerWorld w, boolean notBusy) {
        Bot best = null;
        double bd = 40 * 40;
        for (Bot b : BOTS.values()) {
            if (b.type != Type.NULL || b.herald || !b.joined || b.stepOut > 0 || !b.owner.equals(owner.getNameForScoreboard())) continue;
            if (notBusy && !b.help.isEmpty()) continue;
            ServerPlayerEntity p = s.getPlayerManager().getPlayer(b.name);
            if (p == null || !p.isAlive() || p.getEntityWorld() != w) continue;
            double d = p.squaredDistanceTo(owner);
            if (d < bd) { bd = d; best = b; }
        }
        return best;
    }

    private static boolean inCobweb(ServerWorld w, ServerPlayerEntity p) {
        return w.getBlockState(p.getBlockPos()).isOf(Blocks.COBWEB)
            || w.getBlockState(BlockPos.ofFloored(p.getX(), p.getEyeY(), p.getZ())).isOf(Blocks.COBWEB);
    }

    /** Launch velocity for a thrown potion (speed 0.5, gravity 0.05, drag 0.99) from {@code from} to {@code to}; null if out of reach. */
    private static Vec3d potionVelocity(Vec3d from, Vec3d to) {
        double dx = to.x - from.x, dz = to.z - from.z, dy = to.y - from.y, h = Math.hypot(dx, dz);
        double bestA = Double.NaN, bestErr = 0.6;
        for (double a = -30; a <= 70; a += 0.5) {
            double rad = Math.toRadians(a), x = 0, y = 0, vx = 0.5 * Math.cos(rad), vy = 0.5 * Math.sin(rad);
            for (int t = 0; t < 80; t++) {
                double px = x, py = y;
                x += vx; y += vy;
                vx *= 0.99; vy = vy * 0.99 - 0.05;
                if (y <= dy && vy < 0) {
                    double hit = px + (x - px) * ((py - dy) / (py - y));
                    if (Math.abs(hit - h) < bestErr) { bestErr = Math.abs(hit - h); bestA = a; }
                    break;
                }
            }
        }
        if (Double.isNaN(bestA)) return null;
        double c = 0.5 * Math.cos(Math.toRadians(bestA)), n = h < 0.05 ? 0 : 1 / h;
        return new Vec3d(dx * n * c, 0.5 * Math.sin(Math.toRadians(bestA)), dz * n * c);
    }

    /**
     * A Null helps its owner like a player: the closest Null runs over, turns to the owner, waits a moment (reaction time) and
     * then throws a real arcing potion (healing, Turtle Master, the buffs) or, when the owner is stuck in a cobweb, pours water on it.
     * Returns true while it is busy with that.
     */
    private static boolean helpOwner(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
        if (owner == null || owner.getEntityWorld() != w || !owner.isAlive() || owner.isCreative()) { b.help = ""; return false; }
        if (b.help.isEmpty()) {
            if (b.helpCd > 0 || b.stepOut > 0 || helperFor(s, owner, w) != b) return false; // only one (random) Null helps
            if (inCobweb(w, owner)) b.help = "water";
            else if (owner.getHealth() <= 12 && b.ownerPotCd <= 0) b.help = "heal";
            else if (owner.getHealth() <= 12 && b.turtleCd <= 0) b.help = "turtle";
            else return false;
            b.helpTime = 0;
            b.helpWait = 20 + RANDOM.nextInt(25); b.helpReact = 10 + RANDOM.nextInt(25);
        }
        if (b.helpReact > 0) { b.helpReact--; return true; } // notices a moment later, like a player would
        boolean water = b.help.equals("water");
        if (++b.helpTime > (b.help.equals("mend") ? 400 : 200) || water && !inCobweb(w, owner)) { // took too long, or the owner is free already
            b.help = "";
            HELPER.remove(b.owner);
            b.helpCd = 40;
            chase(s, b, false);
            return false;
        }
        Vec3d aim = new Vec3d(owner.getX(), owner.getY() + (water ? 0.3 : 1.0), owner.getZ());
        double d = Math.sqrt(bot.squaredDistanceTo(owner));
        if (d > (water ? 3.0 : 4.5)) { // run over to the owner
            smoothLook(bot, new Vec3d(owner.getX(), owner.getEyeY(), owner.getZ()), 25f);
            if (b.walking) { b.walking = false; act(s, b, "sprint"); }
            chase(s, b, true);
            hop(s, b, bot, d > 6);
            return true;
        }
        chase(s, b, false);
        smoothLook(bot, aim, 25f);
        if (--b.helpWait > 0) return true; // turning, taking the item out
        if (!water && airborne(owner)) return true; // no potion while the owner is in the air: wait until they land
        Vec3d hand = new Vec3d(bot.getX(), bot.getEyeY() - 0.1, bot.getZ());
        if (b.help.equals("mend")) { // a real experience bottle at the owner's feet, then another a moment later until the armour is mended
            Vec3d feet = new Vec3d(owner.getX(), owner.getY() + 0.1, owner.getZ());
            Vec3d v = feet.subtract(hand).normalize().multiply(0.45).add(0, 0.18, 0);
            run(s, String.format(Locale.ROOT, "execute in %s run summon minecraft:experience_bottle %.2f %.2f %.2f {Motion:[%.4f,%.4f,%.4f]}",
                w.getRegistryKey().getValue(), hand.x, hand.y, hand.z, v.x, v.y, v.z));
            w.playSound(null, bot.getX(), bot.getY(), bot.getZ(), net.minecraft.sound.SoundEvents.ENTITY_EXPERIENCE_BOTTLE_THROW, net.minecraft.sound.SoundCategory.PLAYERS, 0.5f, 0.4f);
            bot.swingHand(net.minecraft.util.Hand.MAIN_HAND);
            b.helpWait = 6;
            if (++b.mendRounds < 10 && armorFraction(owner) < 0.95f) return true;
            b.mendRounds = 0;
            b.help = "";
            HELPER.remove(b.owner);
            b.helpCd = 30;
            return true;
        }
        if (water) {
            act(s, b, "hotbar " + WATER);
            BlockPos feet = owner.getBlockPos();
            List<BlockPos> poured = new ArrayList<>();
            for (BlockPos pos : new BlockPos[]{feet, feet.up()})
                if (w.getBlockState(pos).isOf(Blocks.COBWEB)) { w.setBlockState(pos, Blocks.WATER.getDefaultState()); poured.add(pos.toImmutable()); }
            w.playSound(null, owner.getX(), owner.getY(), owner.getZ(), net.minecraft.sound.SoundEvents.ITEM_BUCKET_EMPTY, net.minecraft.sound.SoundCategory.PLAYERS, 1f, 1f);
            later(25, () -> { // the Null takes the water back
                for (BlockPos pos : poured) if (w.getBlockState(pos).isOf(Blocks.WATER)) w.setBlockState(pos, Blocks.AIR.getDefaultState());
            });
            b.helpCd = 60;
        } else {
            String contents = switch (b.help) {
                case "heal" -> "potion:\"minecraft:strong_healing\"";
                case "buff" -> CONTENTS_BUFF;
                default -> "potion:\"minecraft:strong_turtle_master\"";
            };
            Vec3d v = potionVelocity(hand, aim);
            if (v == null) v = aim.subtract(hand).normalize().multiply(0.5); // should not happen within 4.5 blocks
            v = v.add((RANDOM.nextDouble() - 0.5) * 0.03, (RANDOM.nextDouble() - 0.5) * 0.03, (RANDOM.nextDouble() - 0.5) * 0.03);
            run(s, String.format(Locale.ROOT,
                "execute in %s run summon minecraft:splash_potion %.2f %.2f %.2f {Item:{id:\"minecraft:splash_potion\",count:1,components:{\"minecraft:potion_contents\":{%s}}},Motion:[%.4f,%.4f,%.4f]}",
                w.getRegistryKey().getValue(), hand.x, hand.y, hand.z, contents, v.x, v.y, v.z));
            w.playSound(null, bot.getX(), bot.getY(), bot.getZ(), net.minecraft.sound.SoundEvents.ENTITY_SPLASH_POTION_THROW, net.minecraft.sound.SoundCategory.PLAYERS, 0.5f, 0.4f);
            if (b.help.equals("heal")) b.ownerPotCd = 50;
            if (b.help.equals("turtle")) b.turtleCd = 300;
            b.helpCd = 30;
        }
        bot.swingHand(net.minecraft.util.Hand.MAIN_HAND);
        b.help = "";
        HELPER.remove(b.owner);
        b.busy = 6;
        return true;
    }

    /** H keybind: a random Null comes over and throws experience bottles at the owner's feet. -1 = no free Null, 0 = nothing to mend, else damaged pieces. */
    public static int mendOwner(MinecraftServer s, ServerPlayerEntity owner) {
        ServerWorld w = (ServerWorld) owner.getEntityWorld();
        Bot b = helperFor(s, owner, w);
        if (b == null || !b.help.isEmpty()) return -1;
        int n = 0;
        for (net.minecraft.entity.EquipmentSlot sl : ARMOR) {
            net.minecraft.item.ItemStack st = owner.getEquippedStack(sl);
            if (!st.isEmpty() && st.isDamageable() && !st.isOf(Items.ELYTRA) && st.getDamage() > 0) n++;
        }
        if (n == 0) return 0;
        b.help = "mend";
        b.helpTime = 0;
        b.mendRounds = 0;
        b.helpWait = 20 + RANDOM.nextInt(25);
        b.helpReact = 10 + RANDOM.nextInt(25);
        return n;
    }

    private static final net.minecraft.entity.EquipmentSlot[] ARMOR = {
        net.minecraft.entity.EquipmentSlot.HEAD, net.minecraft.entity.EquipmentSlot.CHEST,
        net.minecraft.entity.EquipmentSlot.LEGS, net.minecraft.entity.EquipmentSlot.FEET };

    /** Fully repairs every damaged armour piece. Returns how many pieces were repaired. */
    private static int repairArmor(ServerPlayerEntity p) {
        int n = 0;
        for (net.minecraft.entity.EquipmentSlot sl : ARMOR) {
            net.minecraft.item.ItemStack st = p.getEquippedStack(sl);
            if (st.isEmpty() || !st.isDamageable() || st.isOf(Items.ELYTRA) || st.getDamage() == 0) continue;
            st.setDamage(0);
            n++;
        }
        return n;
    }

    /** Durability left of the worst armour piece, 0..1 (1 if there is no armour). */
    private static float armorFraction(ServerPlayerEntity p) {
        float min = 1f;
        for (net.minecraft.entity.EquipmentSlot sl : ARMOR) {
            net.minecraft.item.ItemStack st = p.getEquippedStack(sl);
            if (st.isEmpty() || !st.isDamageable() || st.isOf(Items.ELYTRA)) continue;
            min = Math.min(min, 1f - (float) st.getDamage() / st.getMaxDamage());
        }
        return min;
    }

    /** Nearest player this bot would fight (other bots are ignored, like in fight()). */
    private static ServerPlayerEntity nearestEnemy(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        ServerPlayerEntity best = null;
        double bd = Double.MAX_VALUE;
        for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
            String n = p.getNameForScoreboard();
            if (p == bot || p.getEntityWorld() != w || p.isSpectator() || !p.isAlive() || p.isCreative()) continue;
            if (b.type == Type.NULL && n.equals(b.owner)) continue;
            if (BOTS.containsKey(n)) continue;
            double d = bot.squaredDistanceTo(p);
            if (d < bd) { bd = d; best = p; }
        }
        return best;
    }

    /**
     * Low armour: if a player is close, pearl away from them, then stand still and throw experience bottles at the feet
     * (the armour has Mending) until it is fully repaired. If a player shows up while mending, go back to fighting;
     * when the armour is still low after that, pearl away and mend again. Returns true while this bot is busy with it.
     */
    private static boolean mendTick(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        if (b.type == Type.NAKED || b.type == Type.MAFIA || b.flyTicks > 0 || b.mode == Mode.STOP || b.mode == Mode.SHIELD) {
            b.mendTicks = 0; b.mendWait = 0;
            return false;
        }
        ServerPlayerEntity enemy = nearestEnemy(s, b, bot, w);
        double ed = enemy == null ? 999 : Math.sqrt(bot.squaredDistanceTo(enemy));
        if (b.mendTicks > 0 || b.mendWait > 0) {
            if (ed < 8) { // a player is here: fight, the armour check starts again after a short while
                b.mendTicks = 0; b.mendWait = 0; b.mendCd = 100;
                act(s, b, "stop"); act(s, b, "hotbar " + WEAPON);
                b.moving = false;
                return false;
            }
            if (b.mendWait > 0) { // the pearl is in the air
                if (--b.mendWait == 0) b.mendTicks = 50;
                return true;
            }
            if (b.mendTicks % 6 == 2) {
                hotbar(s, b, HEAL, "minecraft:experience_bottle 1");
                act(s, b, "hotbar " + HEAL);
                bot.setPitch(90f);
                act(s, b, "use once");
            }
            if (--b.mendTicks == 0) {
                // nothing is repaired by magic: only the bottles do it, so keep throwing until the armour is mostly repaired
                if (armorFraction(bot) < 0.9f && ++b.mendRounds < 10) b.mendTicks = 50;
                else {
                    b.mendRounds = 0;
                    act(s, b, "hotbar " + WEAPON);
                    b.mendCd = 60;
                }
            }
            return true;
        }
        if (b.mendCd > 0 || armorFraction(bot) > 0.35f) return false;
        act(s, b, "stop");
        b.moving = false;
        b.strafe = "";
        if (enemy != null && ed < 16) {
            Vec3d away = new Vec3d(bot.getX() - enemy.getX(), 0, bot.getZ() - enemy.getZ());
            away = away.lengthSquared() < 0.01 ? new Vec3d(1, 0, 0) : away.normalize();
            hotbar(s, b, PEARL, "minecraft:ender_pearl 1");
            bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, new Vec3d(bot.getX() + away.x * 30, bot.getEyeY() + 9, bot.getZ() + away.z * 30));
            act(s, b, "hotbar " + PEARL);
            act(s, b, "use once");
            b.mendWait = 32;
        } else {
            b.mendTicks = 50;
        }
        return true;
    }

    /** Every bot pots itself: healing when low, Strength II when it has run out. The Null does the same for its owner. */
    private static boolean selfPot(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        if (b.selfPotCd > 0 || b.stun > 0 || b.flyTicks > 0) return false;
        boolean needHeal = bot.getHealth() <= 10 && b.heals > 0;
        net.minecraft.entity.effect.StatusEffectInstance st = bot.getStatusEffect(StatusEffects.STRENGTH);
        boolean needBuff = st == null || st.getAmplifier() < 1 || st.getDuration() < 200;
        if (!needHeal && !needBuff) return false;
        act(s, b, "stop");
        b.moving = false;
        b.strafe = "";
        bot.setPitch(90f);
        throwPotion(s, w, bot.getX(), bot.getY() + 2.0, bot.getZ(), needHeal
            ? "potion:\"minecraft:strong_healing\""
            : "custom_color:11141120,custom_effects:[{id:\"minecraft:strength\",amplifier:1,duration:3600}]");
        bot.swingHand(net.minecraft.util.Hand.MAIN_HAND);
        if (needHeal) { b.heals--; b.selfPotCd = 30; } else b.selfPotCd = 60;
        b.busy = 4;
        return true;
    }

    private static void throwPotion(MinecraftServer s, ServerWorld w, double x, double y, double z, String contents) {
        run(s, String.format(Locale.ROOT,
            "execute in %s run summon minecraft:splash_potion %.2f %.2f %.2f {Item:{id:\"minecraft:splash_potion\",count:1,components:{\"minecraft:potion_contents\":{%s}}},Motion:[0.0,-0.4,0.0]}",
            w.getRegistryKey().getValue(), x, y, z, contents));
    }

    // ---------- human-like looking and moving ----------

    /** Turns the head toward a point by at most {@code maxStep} degrees per tick instead of snapping to it. */
    private static void smoothLook(ServerPlayerEntity bot, Vec3d at, float maxStep) {
        double dx = at.x - bot.getX(), dy = at.y - bot.getEyeY(), dz = at.z - bot.getZ();
        float yaw = (float) (Math.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
        float pitch = (float) (-Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * 180.0 / Math.PI);
        // straight above / below: the yaw to the target is meaningless and flips every tick (the bot spins), so keep it
        boolean overhead = dx * dx + dz * dz < 0.8 * 0.8;
        float ny = overhead ? bot.getYaw()
            : bot.getYaw() + net.minecraft.util.math.MathHelper.clamp(net.minecraft.util.math.MathHelper.wrapDegrees(yaw - bot.getYaw()), -maxStep, maxStep);
        float np = bot.getPitch() + net.minecraft.util.math.MathHelper.clamp(pitch - bot.getPitch(), -maxStep * 0.6f, maxStep * 0.6f);
        bot.setYaw(ny);
        bot.setPitch(net.minecraft.util.math.MathHelper.clamp(np, -90f, 90f));
        bot.setHeadYaw(ny);
    }

    /** A bot with nothing to do looks around now and then. */
    private static void idleLook(ServerPlayerEntity bot, Bot b) {
        if (--b.glanceCd <= 0) {
            b.glance = new Vec3d(bot.getX() + RANDOM.nextInt(15) - 7, bot.getEyeY() + RANDOM.nextInt(5) - 2, bot.getZ() + RANDOM.nextInt(15) - 7);
            b.glanceCd = 30 + RANDOM.nextInt(90);
        }
        if (b.glance != null) smoothLook(bot, b.glance, 6f);
    }

    /** Sprint-jumping while running at someone, like a player does. */
    private static void hop(MinecraftServer s, Bot b, ServerPlayerEntity bot, boolean far) {
        if (!far || !b.moving || !bot.isOnGround()) return;
        if (--b.hopCd <= 0) {
            act(s, b, "jump once");
            b.hopCd = 8 + RANDOM.nextInt(18);
        }
    }

    /** The player who hit this bot within the last 5 seconds (other bots, the Null's owner, creative players and spectators do not count). */
    private static ServerPlayerEntity attackerOf(Bot b, ServerPlayerEntity bot, ServerWorld w) {
        if (!(bot.getAttacker() instanceof ServerPlayerEntity p) || bot.age - bot.getLastAttackedTime() > 100) return null;
        if (p == bot || !p.isAlive() || p.isSpectator() || p.isCreative() || p.getEntityWorld() != w) return null;
        String name = p.getNameForScoreboard();
        if (BOTS.containsKey(name) || b.type == Type.NULL && name.equals(b.owner)) return null;
        return bot.squaredDistanceTo(p) <= 64 * 64 ? p : null;
    }

    /** How many Nulls (not counting the herald) this player has. */
    private static int nullCount(String owner) {
        int n = 0;
        for (Bot b : BOTS.values()) if (b.type == Type.NULL && !b.herald && b.owner.equals(owner)) n++;
        return n;
    }

    /** The Null Ender Pearl Cannon: a Null appears (portal particles, teleport sound) where one of its pearls lands. No limit on how many Nulls. */
    public static void summonFromPearl(ServerWorld w, Vec3d around, String owner, int delay) {
        later(delay, () -> {
            MinecraftServer s = w.getServer();
            if (s.getPlayerManager().getPlayer(owner) == null) return;
            Vec3d at = groundSpot(w, around.x, around.y, around.z);
            if (at == null) at = around;
            w.spawnParticles(ParticleTypes.PORTAL, at.x, at.y + 1, at.z, 60, 0.4, 0.8, 0.4, 0.5);
            w.playSound(null, at.x, at.y, at.z, net.minecraft.sound.SoundEvents.ENTITY_ENDERMAN_TELEPORT, net.minecraft.sound.SoundCategory.HOSTILE, 1f, 1f);
            Bot b = spawn(s, w, at, owner, Type.NULL);
            b.mode = Mode.ATTACK;
            b.life = -1;
        });
    }

    /** A spot to stand near (x, y, z): air at feet and head, solid ground below, no liquid. */
    private static Vec3d groundSpot(ServerWorld w, double x, double y, double z) {
        for (int dy = 4; dy >= -8; dy--) {
            BlockPos pos = BlockPos.ofFloored(x, y + dy, z);
            BlockPos below = pos.down();
            if (w.getBlockState(pos).isAir() && w.getBlockState(pos.up()).isAir() && w.getFluidState(pos).isEmpty()
                    && w.getBlockState(below).isSolidBlock(w, below) && w.getFluidState(below).isEmpty())
                return new Vec3d(x, pos.getY(), z);
        }
        return null;
    }

    /** Nothing to fight: bots stroll around and look about; a Null walks around its owner. */
    private static void idle(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w, ServerPlayerEntity owner) {
        boolean withOwner = b.type == Type.NULL && owner != null && owner.getEntityWorld() == w && owner.isAlive();
        if (withOwner && bot.squaredDistanceTo(owner) > 64) { // far from the owner: run over
            b.wanderTo = null;
            if (b.walking) { b.walking = false; act(s, b, "sprint"); }
            smoothLook(bot, new Vec3d(owner.getX(), owner.getEyeY(), owner.getZ()), 20f);
            chase(s, b, true);
            hop(s, b, bot, true);
            return;
        }
        if (b.wanderTo != null) {
            double dx = b.wanderTo.x - bot.getX(), dz = b.wanderTo.z - bot.getZ();
            if (dx * dx + dz * dz < 1.0 || --b.wanderTime <= 0) {
                b.wanderTo = null;
                b.wanderWait = withOwner ? 10 + RANDOM.nextInt(30) : 40 + RANDOM.nextInt(100);
                b.walking = false;
                chase(s, b, false);
                return;
            }
            smoothLook(bot, new Vec3d(b.wanderTo.x, bot.getEyeY(), b.wanderTo.z), 14f);
            if (!b.walking || !b.moving) { act(s, b, "unsprint"); act(s, b, "move forward"); b.moving = true; b.walking = true; }
            if (bot.horizontalCollision && bot.isOnGround()) act(s, b, "jump once");
            return;
        }
        b.walking = false;
        if (b.wanderWait > 0) { b.wanderWait--; chase(s, b, false); idleLook(bot, b); return; }
        double ang, rad;
        Vec3d base;
        if (withOwner) { // walk around the owner: a few blocks away, always on to the next angle
            if (b.orbit == 0) b.orbit = RANDOM.nextDouble() * Math.PI * 2;
            b.orbit += 0.7 + RANDOM.nextDouble() * 0.9;
            ang = b.orbit;
            rad = 3 + RANDOM.nextDouble() * 3;
            base = new Vec3d(owner.getX(), owner.getY(), owner.getZ());
        } else {
            ang = RANDOM.nextDouble() * Math.PI * 2;
            rad = 4 + RANDOM.nextDouble() * 8;
            base = new Vec3d(bot.getX(), bot.getY(), bot.getZ());
        }
        Vec3d spot = groundSpot(w, base.x + Math.cos(ang) * rad, base.y, base.z + Math.sin(ang) * rad);
        if (spot == null) { b.wanderWait = 15; return; }
        b.wanderTo = spot;
        b.wanderTime = 160;
    }

    /** Players (not bots) this bot would fight within {@code range} blocks. */
    private static int enemiesNear(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w, double range) {
        int n = 0;
        for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
            String name = p.getNameForScoreboard();
            if (p == bot || p.getEntityWorld() != w || p.isSpectator() || !p.isAlive() || p.isCreative()) continue;
            if (b.type == Type.NULL && name.equals(b.owner)) continue;
            if (BOTS.containsKey(name)) continue;
            if (bot.squaredDistanceTo(p) <= range * range) n++;
        }
        return n;
    }

    /** Solid blocks around the bot's feet and head (4 sides each, so 0..8). */
    private static int solidSides(ServerWorld w, ServerPlayerEntity bot) {
        int n = 0;
        net.minecraft.util.math.BlockPos pos = bot.getBlockPos();
        for (int dy = 0; dy <= 1; dy++)
            for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.Type.HORIZONTAL)
                if (w.getBlockState(pos.up(dy).offset(d)).isSolidBlock(w, pos.up(dy).offset(d))) n++;
        return n;
    }

    /**
     * Unescapable situation: eat a chorus fruit to teleport out. Trapped = low health with every other way out used up,
     * outnumbered while hurt, or walled in (5+ of the 8 blocks around feet and head are solid) with a player close by.
     */
    private static boolean chorus(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w, double dist, float health) {
        if (b.chorus <= 0 || b.chorusCd > 0 || dist > 6 || b.mode != Mode.ATTACK) return false;
        boolean noWayOut = health <= 8 && b.heals <= 0 && b.windCd > 0 && b.pearlCd > 0;
        boolean outnumbered = health <= 12 && enemiesNear(s, b, bot, w, 5) >= 2;
        boolean walledIn = solidSides(w, bot) >= 5;
        if (!noWayOut && !outnumbered && !walledIn) return false;
        act(s, b, "stop");
        b.moving = false;
        b.strafe = "";
        hotbar(s, b, HEAL, "minecraft:chorus_fruit 1");
        act(s, b, "hotbar " + HEAL);
        act(s, b, "use continuous");
        b.chorus--;
        b.chorusCd = 200;
        b.busy = 36; // eating takes 1.6 seconds, the teleport happens when it is done
        return true;
    }

    private static void toVoid(ServerPlayerEntity p) {
        ServerWorld w = (ServerWorld) p.getEntityWorld();
        w.spawnParticles(ParticleTypes.REVERSE_PORTAL, p.getX(), p.getY() + 1, p.getZ(), 60, 0.4, 0.8, 0.4, 0.2);
        p.teleport(w, p.getX(), w.getBottomY() - 80, p.getZ(), Set.of(), p.getYaw(), p.getPitch(), true);
    }

    public static int clear(MinecraftServer s) {
        int n = BOTS.size();
        for (Bot b : BOTS.values()) { act(s, b, "kill"); removeWater(b); }
        BOTS.clear();
        TASKS.clear();
        closeAllGates();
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
        { // every bot (Nulls, the herald, everyone else) permanently has Speed I and Fire Resistance I
            run(s, "effect give " + b.name + " minecraft:speed infinite 0 true");
            run(s, "effect give " + b.name + " minecraft:fire_resistance infinite 0 true");
        }
        if (b.herald) {
            // full netherite with flow trim (the chestplate is quartz: only the herald has that), and a Dream horn
            String[][] set = {{"head", "helmet"}, {"chest", "chestplate"}, {"legs", "leggings"}, {"feet", "boots"}};
            for (String[] a : set) slot(s, b, "armor." + a[0], "minecraft:netherite_" + a[1] + "[enchantments=" + armorEnchants(a[0]) + "," + nullTrim(a[0], true) + "]");
            hotbar(s, b, WEAPON, "minecraft:goat_horn[instrument=\"minecraft:dream_goat_horn\"]");
            act(s, b, "hotbar " + WEAPON);
            return;
        }
        if (b.type == Type.MAFIA) {
            run(s, "effect give " + b.name + " minecraft:invisibility 480 0 true"); // 8 minutes
            hotbar(s, b, WIND, "minecraft:wind_charge 16");
            stash(s, b);
            // invisible netherite; rank shows as the colour of the eye trim
            String[][] set = {{"head", "helmet"}, {"legs", "leggings"}, {"feet", "boots"}};
            for (String[] a : set) slot(s, b, "armor." + a[0], "minecraft:netherite_" + a[1] + "[enchantments=" + armorEnchants(a[0]) + "]");
            chestplate(s, b);
            hotbar(s, b, WEAPON, "minecraft:netherite_sword[enchantments=" + weaponEnchants(b) + "]");
            if (b.rank >= 4) hotbar(s, b, GAPPLE, "minecraft:enchanted_golden_apple 4");
            if (b.rank >= 3) hotbar(s, b, ROCKET, ROCKETS);
            if (b.rank == 5) hotbar(s, b, MACE, "minecraft:mace[enchantments=" + MACE_ENCHANTS + "]");
            act(s, b, "hotbar " + WEAPON);
            return;
        }
        stash(s, b);
        String m = switch (b.type) { case HARD, NULL, SLAYER, STACKED, WRAITH -> "netherite"; case NORMAL, REDSTONER -> "iron"; default -> "diamond"; };
        if (b.type != Type.NAKED) {
            String[][] armor = {{"head", "helmet"}, {"chest", "chestplate"}, {"legs", "leggings"}, {"feet", "boots"}};
            for (String[] a : armor) {
                String extra = "[enchantments=" + armorEnchants(a[0], b.type == Type.NULL); // the Null's armour has Curse of Vanishing
                if (b.type == Type.NULL) extra += "," + nullTrim(a[0], false);
                else if (b.type == Type.WRAITH) extra += "," + wraithTrim(b);
                slot(s, b, "armor." + a[0], "minecraft:" + m + "_" + a[1] + extra + "]");
            }
        }
        String weapon = switch (b.type) {
            case SPEAR, WRAITH -> "minecraft:" + m + "_spear[enchantments=" + weaponEnchants(b) + "]";
            default -> "minecraft:" + m + "_sword[enchantments=" + weaponEnchants(b) + "]";
        };
        hotbar(s, b, WEAPON, weapon);
        if (b.type != Type.NAKED) {
            hotbar(s, b, GAPPLE, "minecraft:golden_apple 8");
            hotbar(s, b, PEARL, "minecraft:ender_pearl 6");
            hotbar(s, b, WIND, "minecraft:wind_charge " + (b.type == Type.MACE ? 64 : 16));
            hotbar(s, b, WATER, "minecraft:water_bucket");
            hotbar(s, b, WEB, "minecraft:cobweb 8");
            if (hasMace(b.type)) hotbar(s, b, MACE, "minecraft:mace[enchantments=" + MACE_ENCHANTS + "]");
            if (flier(b)) hotbar(s, b, ROCKET, ROCKETS);
            else hotbar(s, b, AXE, "minecraft:" + m + "_axe[enchantments=" + weaponEnchants(b) + "]");
            if (b.type == Type.NULL) offhand(s, b, NULL_SHIELD); // Nulls carry a shield instead of totems
            else if (b.totems > 0) { offhand(s, b, "totem_of_undying"); b.totems--; }
        }
        act(s, b, "hotbar " + WEAPON);
    }

    /** Flow trim, netherite material. Only the herald (the "_________") gets a quartz chestplate, Nulls are netherite everywhere. */
    /** Spare items in the inventory: chorus fruit for everyone, elytra + extra wind charges for the mace bots. */
    private static void stash(MinecraftServer s, Bot b) {
        slot(s, b, "inventory.2", "minecraft:chorus_fruit 6");
        if (b.type == Type.MACE || b.type == Type.WRAITH || b.type == Type.MAFIA && b.rank >= 3) {
            slot(s, b, "inventory.0", ELYTRA);
            slot(s, b, "inventory.1", "minecraft:wind_charge 64");
        }
    }

    private static final String ROCKETS = "minecraft:firework_rocket[fireworks={flight_duration:3}] 64";

    /** Rib trim: quartz on a normal wraith, emerald (green) on one dressed as a Null. */
    private static String wraithTrim(Bot b) {
        return "trim={pattern:\"minecraft:rib\",material:\"minecraft:" + (b.nullLook ? "emerald" : "quartz") + "\"}";
    }

    private static String nullTrim(String piece, boolean quartzChest) {
        return "trim={pattern:\"minecraft:flow\",material:\"minecraft:" + (quartzChest && piece.equals("chest") ? "quartz" : "netherite") + "\"}";
    }

    /** Sharpness V on every sword, axe and spear; Unbreaking III and Mending too, except for the naked bot. */
    private static String weaponEnchants(Bot b) {
        return b.type == Type.NAKED ? "{\"minecraft:sharpness\":5}"
            : "{\"minecraft:sharpness\":5,\"minecraft:unbreaking\":3,\"minecraft:mending\":1}";
    }

    private static String armorEnchants(String piece) { return armorEnchants(piece, false); }

    private static String armorEnchants(String piece, boolean vanishing) {
        return "{\"minecraft:protection\":4,\"minecraft:unbreaking\":3,\"minecraft:mending\":1" + (vanishing ? ",\"minecraft:vanishing_curse\":1" : "") + (piece.equals("feet") ? ",\"minecraft:feather_falling\":4" : "") + "}";
    }

    /** The chestplate a flying bot puts back on after using its elytra. */
    private static void chestplate(MinecraftServer s, Bot b) {
        String item = "minecraft:" + (b.type == Type.MAFIA || b.type == Type.WRAITH ? "netherite" : "diamond") + "_chestplate[enchantments=" + armorEnchants("chest");
        if (b.type == Type.WRAITH) item += "," + wraithTrim(b);
        if (b.type == Type.MAFIA && b.rank >= 2) {
            String material = switch (b.rank) { case 2 -> "copper"; case 3 -> "iron"; case 4 -> "gold"; default -> "diamond"; };
            item += ",trim={pattern:\"minecraft:eye\",material:\"minecraft:" + material + "\"}";
        }
        slot(s, b, "armor.chest", item + "]");
    }

    private static boolean canMace(Bot b) { return hasMace(b.type) || b.type == Type.MAFIA && b.rank == 5; }

    private static boolean hasMace(Type t) {
        return t == Type.MACE || t == Type.HARD || t == Type.NULL || t == Type.SLAYER || t == Type.STACKED || t == Type.WRAITH;
    }

    // ---------- brain ----------

    private static void tick(MinecraftServer s) {
        BotPlayer.flushLeaving(s);
        tickEvents();
        rebuildFormation();
        Iterator<Bot> it = BOTS.values().iterator();
        while (it.hasNext()) {
            Bot b = it.next();
            b.age++;
            tickWater(b);
            ServerPlayerEntity p = s.getPlayerManager().getPlayer(b.name);
            if (p == null) {
                // still joining, or died / left
                if (b.joined || b.age > 600) { removeWater(b); DIED.remove(b.name); it.remove(); }
                continue;
            }
            if (!b.joined) {
                b.joined = true;
                if (b.stepOut > 0 && b.forward != null) { // come out of the portal facing away from it
                    float yaw = (float) (Math.atan2(-b.forward.x, b.forward.z) * 180.0 / Math.PI);
                    p.setYaw(yaw); p.setHeadYaw(yaw); p.setPitch(0f);
                }
                if (p instanceof BotPlayer bp && b.type == Type.NULL) bp.silent = true;
                equip(s, b);
                b.skinWait = 20; // every bot gets a skin (the Null: black, the rest: a random one)
                ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
                if (owner != null && !b.herald && b.type != Type.NULL) owner.sendMessage(msg(b.name + " (" + b.type.id() + (b.type == Type.NULL ? ", on your side" : ", hostile") + ") is here. /bot follow|attack|shield|jump|walk|run|stop, /bot slayer attack (after everyone), or /bot for the menu."), false);
                continue;
            }
            if (b.life > 0 && --b.life == 0) { act(s, b, "kill"); removeWater(b); it.remove(); continue; }
            // the skin is applied by the SkinRestorer mod, a moment after the Null has joined
            if (b.skinWait > 0 && --b.skinWait == 0) {
                if (s.getCommandManager().getDispatcher().getRoot().getChild("skin") != null) {
                    if (b.type == Type.NULL || b.nullLook) run(s, "skin set web classic \"" + NULL_SKIN + "\" " + b.name);
                    else {
                        b.skin = randomSkin();
                        run(s, "skin set mojang " + b.skin + " " + b.name);
                    }
                } else if (b.type == Type.NULL) {
                    ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
                    if (owner != null) owner.sendMessage(msg("Install the SkinRestorer mod to give the Null its black skin."), false);
                }
            }
            if (b.stepOut > 0) { // walking out of the portal
                act(s, b, "move forward");
                if (--b.stepOut == 0) act(s, b, "stop");
                continue;
            }
            if (b.herald) {
                ServerWorld w = (ServerWorld) p.getEntityWorld();
                Vec3d here = new Vec3d(p.getX(), p.getY(), p.getZ());
                if (b.hornWait > 0) {
                    p.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, here.add(b.forward.multiply(8)).add(0, 1.6, 0));
                    if (--b.hornWait == 0) {
                        act(s, b, "use once");
                        Vec3d f = b.forward;
                        String owner = b.owner;
                        later(40, () -> nullsArrive(w, here, f, owner));
                        b.leaveWait = 110; // the Nulls are out after about 90 ticks, then he goes back into the portal
                    }
                } else if (b.returning && b.portal != null) {
                    double dx = b.portal.x - p.getX(), dz = b.portal.z - p.getZ();
                    if (dx * dx + dz * dz < 0.6 * 0.6) { act(s, b, "kill"); removeWater(b); it.remove(); continue; }
                    float yaw = (float) (Math.atan2(-dx, dz) * 180.0 / Math.PI);
                    p.setYaw(yaw); p.setHeadYaw(yaw); p.setPitch(0f);
                    act(s, b, "move forward");
                } else if (b.leaveWait > 0 && --b.leaveWait == 0) {
                    b.returning = true;
                }
                continue;
            }
            think(s, b, p);
        }
    }

    private static void think(MinecraftServer s, Bot b, ServerPlayerEntity bot) {
        b.cartCd--; b.flyCd--; b.invisCd--;
        b.attackCd--; b.appleCd--; b.pearlCd--; b.windCd--; b.healCd--; b.webCd--; b.ownerPotCd--; b.turtleCd--; b.mendCd--; b.selfPotCd--; b.chorusCd--; b.dodgeCd--; b.helpCd--;
        // after an attribute swap, go back to the sword
        if (b.swapBack > 0 && --b.swapBack == 0 && b.busy <= 0) act(s, b, "hotbar " + WEAPON);
        // sprint reset (w-tap) finishes here
        if (b.resprint > 0 && --b.resprint == 0 && b.moving) { act(s, b, "move forward"); act(s, b, "sprint"); }

        // a new totem takes a moment to move into the offhand, like a real player
        if (b.type != Type.NAKED && b.mode != Mode.SHIELD && b.totems > 0 && bot.getOffHandStack().isEmpty()) {
            if (++b.totemDelay >= 10) { offhand(s, b, "totem_of_undying"); b.totems--; b.totemDelay = 0; }
        }

        if (b.busy > 0) {
            b.guarding = false;
            if (--b.busy == 0) { act(s, b, "stop"); act(s, b, "hotbar " + WEAPON); b.moving = false; b.strafe = ""; }
            return;
        }

        ServerWorld w = (ServerWorld) bot.getEntityWorld();

        // a Null helps its owner like a player would: runs over, turns, throws the potion / pours the water
        if (b.type == Type.NULL && helpOwner(s, b, bot, w)) return;

        // low armour: pearl away and mend; self potions (every bot pots itself)
        if (mendTick(s, b, bot, w)) return;
        if (selfPot(s, b, bot, w)) return;

        // jump reset: jump the moment a hit lands, to take less knockback
        float now = bot.getHealth();
        boolean hit = now < b.lastHealth;
        b.lastHealth = now;
        boolean good = b.type == Type.MAFIA || b.type == Type.HARD || b.type == Type.SLAYER || b.type == Type.NULL || b.type == Type.STACKED;
        if (hit && b.mode == Mode.ATTACK && bot.isOnGround() && RANDOM.nextInt(10) < (good ? 8 : 3)) act(s, b, "jump once");
        // walked into a block: jump over it
        else if (b.moving && bot.horizontalCollision && bot.isOnGround()) act(s, b, "jump once");

        // hit-select: answer a hit straight away if the swing is nearly ready
        if (hit && good && b.attackCd <= 3) b.attackCd = 0;

        // mafia: once the invisibility is gone the identity is leaked, so into the void they go
        if (b.type == Type.MAFIA && b.age > 40 && !bot.hasStatusEffect(StatusEffects.INVISIBILITY)) {
            toVoid(bot);
            return;
        }

        // stuck in a cobweb: pour water on it, pick the water back up shortly after
        if (b.type != Type.NAKED && b.type != Type.MAFIA && b.water == null && w.getBlockState(bot.getBlockPos()).isOf(Blocks.COBWEB)) {
            act(s, b, "hotbar " + WATER);
            act(s, b, "look down");
            b.water = bot.getBlockPos().toImmutable();
            b.waterWorld = w;
            b.waterTicks = 20;
            w.setBlockState(b.water, Blocks.WATER.getDefaultState());
            b.busy = 10;
            return;
        }

        if (b.type == Type.NULL && !b.herald && FORMATION.contains(b.owner) && formation(s, b, bot, w)) return;

        switch (b.mode) {
            case STOP, SHIELD -> { if (b.mode == Mode.SHIELD && b.age % 20 == 0) act(s, b, "use continuous"); }
            case JUMP -> { if (b.age % 12 == 0) act(s, b, "jump once"); }
            case WALK, RUN -> {
                if (!b.moving) { act(s, b, b.mode == Mode.RUN ? "sprint" : "unsprint"); act(s, b, "move forward"); b.moving = true; }
            }
            case FOLLOW -> {
                ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
                if (owner == null || owner.getEntityWorld() != w) return;
                if (bot.squaredDistanceTo(owner) > 9 || b.age % 120 > 30) smoothLook(bot, new Vec3d(owner.getX(), owner.getEyeY(), owner.getZ()), 18f);
                else if (b.age % 120 == 1) bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, new Vec3d(
                    bot.getX() + RANDOM.nextInt(9) - 4, bot.getEyeY() + RANDOM.nextInt(3) - 1, bot.getZ() + RANDOM.nextInt(9) - 4));
                chase(s, b, bot.squaredDistanceTo(owner) > 9);
                hop(s, b, bot, bot.squaredDistanceTo(owner) > 36);
            }
            case ATTACK -> fight(s, b, bot, w);
        }
    }

    private static void fight(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        ServerPlayerEntity target = null;
        double best = 64 * 64; // distance (squared) from this bot to the target
        // A Null guards its owner while the owner carries the Totem Of Null
        ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
        boolean guard = b.type == Type.NULL && owner != null && owner.getEntityWorld() == w && owner.isAlive() && NullTotem.has(owner);
        ServerPlayerEntity attacker = attackerOf(b, bot, w); // whoever hit this bot in the last 5 seconds
        if (guard) {
            // dog mechanic: fight whoever hit the owner, or whoever the owner hit; otherwise stay at the owner's side
            // once it has picked a player it keeps going until that player is dead
            ServerPlayerEntity locked = b.lock == null ? null : s.getPlayerManager().getPlayer(b.lock);
            if (b.lock != null && (locked == null || !locked.isAlive())) { b.lock = null; locked = null; }
            if (locked != null && (locked.getEntityWorld() != w || locked.isSpectator() || locked.isCreative())) locked = null;
            target = attacker != null ? attacker : locked != null ? locked : dogTarget(owner, bot);
            if (target != null) { b.lock = target.getUuid(); best = bot.squaredDistanceTo(target); }
        } else {
            for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
                String n = p.getNameForScoreboard();
                if (p == bot || p.getEntityWorld() != w || p.isSpectator() || !p.isAlive()) continue;
                boolean isOwner = n.equals(b.owner);
                if (isOwner && b.type == Type.NULL) continue; // a Null never fights its owner
                if (p.isCreative() && !isOwner) continue;      // the owner stays a target even in creative
                Bot other = BOTS.get(n);
                if (other != null) {
                    // bots fight the Nulls, and the Nulls fight them
                    boolean enemy = !other.herald && !b.herald && (b.type == Type.NULL) != (other.type == Type.NULL);
                    if (!enemy && (b.type != Type.SLAYER || other.owner.equals(b.owner) && other.type == Type.SLAYER)) continue;
                }
                double d = bot.squaredDistanceTo(p);
                if (d < best) { best = d; target = p; }
            }
            // a Null goes after whoever hit its owner (or whoever the owner is fighting), even without the Totem Of Null
            if (b.type == Type.NULL && owner != null && owner.getEntityWorld() == w && owner.isAlive()) {
                ServerPlayerEntity ot = dogTarget(owner, bot);
                if (ot != null) { target = ot; best = bot.squaredDistanceTo(ot); }
            }
            // a different player hit us: turn on them instead of staying on the nearest one
            if (attacker != null) { target = attacker; best = bot.squaredDistanceTo(attacker); }
        }
        if (target == null) {
            if (b.flyTicks > 0) endFlight(s, b);
            idle(s, b, bot, w, owner); // nothing to do: stroll around (a Null walks around its owner)
            return;
        }
        if (b.walking) { b.walking = false; b.wanderTo = null; act(s, b, "sprint"); } // back to running
        double dist = Math.sqrt(best);
        float health = bot.getHealth();
        boolean skilled = b.type == Type.MAFIA || b.type == Type.HARD || b.type == Type.SLAYER || b.type == Type.NULL || b.type == Type.STACKED;
        double hd = Math.hypot(target.getX() - bot.getX(), target.getZ() - bot.getZ()); // distance on the ground plane
        boolean above = target.getY() - bot.getY() > 2.0;                              // the target is in the air over us

        if (b.flyTicks <= 0 && chorus(s, b, bot, w, dist, health)) return;
        if (b.flyTicks > 0) { fly(s, b, bot, target, dist); return; }
        // the target is in the air: a bot holding a shield keeps it up until the target lands
        boolean tAir = airborne(target);
        if (tAir && dist < 10 && bot.getOffHandStack().isOf(Items.SHIELD)) {
            if (!b.airGuard) { act(s, b, "stop"); act(s, b, "use continuous"); b.airGuard = true; b.guarding = true; b.moving = false; b.strafe = ""; }
            smoothLook(bot, new Vec3d(target.getX(), target.getEyeY(), target.getZ()), 30f);
            return;
        }
        if (b.airGuard) { act(s, b, "stop"); b.airGuard = false; b.guarding = false; b.moving = false; b.strafe = ""; }

        // elytra fighters: take off with a real elytra and firework rockets, then spear run or mace dive
        if (flier(b) && b.flyCd <= 0 && bot.isOnGround() && dist > 7 && dist < 45 && health > 8 && bot.getInventory().getStack(ROCKET - 1).isOf(Items.FIREWORK_ROCKET)) {
            startFlight(s, b);
            return;
        }

        if (b.type == Type.MAFIA && b.windCd <= 0 && bot.isOnGround()) {
            boolean needHeal = health <= 10;                                   // blast away to heal
            boolean cannotReach = target.getY() > bot.getY() + 2.5 && (bot.horizontalCollision || dist < 5); // target is up, no way there
            if (needHeal || cannotReach) {
                use(s, b, WIND, "look down", 4);
                act(s, b, "jump once");
                b.windCd = needHeal ? 200 : 100;
                return;
            }
        }

        if (b.type == Type.MAFIA && b.rank >= 4 && health <= 12 && b.appleCd <= 0) {
            act(s, b, "stop");
            act(s, b, "hotbar " + GAPPLE);
            act(s, b, "use continuous");
            act(s, b, "move backward");
            b.moving = false;
            b.strafe = "";
            b.busy = 34;
            b.appleCd = 600;
            return;
        }
        if (b.type != Type.NAKED && b.type != Type.MAFIA && useSupplies(s, b, bot, w, target, dist, health)) { b.critWait = 0; return; }

        // a mace player is dropping on us: leave the landing spot (his smash misses, then we hit back) instead of standing under him
        if (b.dodgeTicks > 0) {
            if (--b.dodgeTicks == 0) { act(s, b, "stop"); b.moving = false; b.strafe = ""; }
            else { smoothLook(bot, new Vec3d(target.getX(), target.getEyeY(), target.getZ()), 38f); return; }
        }
        if (b.dodgeCd <= 0 && target.getMainHandStack().isOf(Items.MACE) && target.fallDistance > 2.5
                && target.getVelocity().y < -0.3 && target.getY() > bot.getY() + 1.0 && hd < 5.5) {
            b.dodgeTicks = 12;
            b.dodgeCd = 50;
            act(s, b, "unsprint");
            act(s, b, "move backward");
            act(s, b, "move " + (RANDOM.nextBoolean() ? "left" : "right"));
            b.moving = false;
            b.strafe = "";
            return;
        }

        // turn toward the target over a few ticks instead of snapping, with a little error (none when he is overhead)
        double miss = hd < 1.5 ? 0 : skilled ? 0.08 : 0.22;
        Vec3d want = new Vec3d(
            target.getX() + (RANDOM.nextDouble() - 0.5) * miss,
            target.getEyeY() - 0.25 + (RANDOM.nextDouble() - 0.5) * miss,
            target.getZ() + (RANDOM.nextDouble() - 0.5) * miss);
        b.aim = b.aim == null || b.aim.squaredDistanceTo(want) > 64 ? want
            : b.aim.add(want.subtract(b.aim).multiply(skilled ? 0.7 : 0.45));
        smoothLook(bot, b.aim, skilled ? 38f : 24f); // limited turn speed, like a mouse
        // combo spacing: stay at the edge of reach instead of walking into the target
        // target in the air over us: do not run in circles under him, wait for him to come down
        chase(s, b, above ? hd > 2.5 : dist > 2.6);
        strafe(s, b, dist < 5 && !(above && hd < 4), skilled);
        hop(s, b, bot, !above && dist > 4.5);

        double reach = b.type == Type.SPEAR || b.type == Type.WRAITH ? 4.2 : 3.0;
        boolean falling = !bot.isOnGround() && bot.getVelocity().y < -0.1;
        boolean kit = b.type != Type.NAKED;
        b.blockSeen = target.isBlocking() ? b.blockSeen + 1 : 0;
        if (dist > reach) return;

        // Null: hold the shield up between swings, drop it just before the next attack
        if (b.type == Type.NULL) {
            if (b.guarding) {
                if (b.attackCd <= 2 || dist > 4.5) {
                    act(s, b, "stop");
                    b.guarding = false;
                    b.moving = false;
                    b.strafe = "";
                }
                return;
            }
            if (b.attackCd > 7 && dist <= 4) {
                act(s, b, "use continuous");
                b.guarding = true;
                return;
            }
        }
        if (b.stun > 0 && --b.stun == 0) {
            swapHit(s, b, MACE);
            return;
        }
        // shield up: swap to the axe and hit on the same tick (after a short reaction time)
        if (kit && b.type != Type.MAFIA && !flier(b) && b.blockSeen >= (skilled ? 3 : 8)) {
            swapHit(s, b, AXE);
            if (canMace(b) && falling && bot.fallDistance > 2.0) swapHit(s, b, MACE); // stun slam: axe, then the mace on the same tick
            b.blockSeen = 0;
            return;
        }
        // falling: attribute swap from sword to mace for the smash
        if (kit && canMace(b) && falling && bot.fallDistance > 2.0 && b.attackCd <= 3) {
            swapHit(s, b, MACE);
            return;
        }
        if (b.attackCd > 0) return;

        // critical hit: jump, stop sprinting, strike on the way down
        if (b.critWait > 0) {
            if (falling && bot instanceof BotPlayer bp && bp.critReady()) {
                act(s, b, "attack crit");
                b.critWait = 0;
                b.attackCd = cooldown(b.type);
                b.resprint = 2;
            } else if (--b.critWait == 0) b.resprint = 1;
            return;
        }
        if (skilled && bot.isOnGround() && RANDOM.nextInt(3) == 0) {
            act(s, b, "unsprint");
            act(s, b, "jump once");
            b.critWait = 14;
            return;
        }
        act(s, b, "attack once");
        b.attackCd = cooldown(b.type) + RANDOM.nextInt(skilled ? 2 : 5);
        act(s, b, "unsprint"); // sprint reset for extra knockback on the next hit
        if (skilled && dist < 2.4 && RANDOM.nextBoolean()) act(s, b, "move backward"); // s-tap to keep spacing
        b.resprint = 2 + RANDOM.nextInt(2);
    }

    /** The player the owner was last hit by, or last hit, within the last 10 seconds (like a tamed wolf). */
    private static ServerPlayerEntity dogTarget(ServerPlayerEntity owner, ServerPlayerEntity bot) {
        net.minecraft.entity.LivingEntity[] c = {
            owner.age - owner.getLastAttackedTime() < 200 ? owner.getAttacker() : null,
            owner.age - owner.getLastAttackTime() < 200 ? owner.getAttacking() : null };
        for (net.minecraft.entity.LivingEntity e : c) {
            if (!(e instanceof ServerPlayerEntity p) || p == bot || p == owner || !p.isAlive() || p.isSpectator() || p.isCreative()) continue;
            if (p.getEntityWorld() != bot.getEntityWorld() || p.squaredDistanceTo(owner) > 24 * 24) continue;
            Bot other = BOTS.get(p.getNameForScoreboard());
            if (other != null && other.type == Type.NULL) continue;
            return p;
        }
        return null;
    }

    // ---------- Null formation (J key) ----------

    private static final Set<String> FORMATION = new HashSet<>();
    private static final Map<String, Integer> SLOT = new HashMap<>();

    /** J keybind: the owner's Nulls follow in ranks behind the owner, or go back to normal. Returns the message for the action bar. */
    public static String toggleFormation(MinecraftServer s, ServerPlayerEntity owner) {
        String key = owner.getNameForScoreboard();
        int n = nullCount(key);
        if (FORMATION.remove(key)) {
            for (Bot b : BOTS.values()) if (b.type == Type.NULL && !b.herald && b.owner.equals(key)) { act(s, b, "stop"); b.moving = false; }
            return "Formation off: the Nulls are free again.";
        }
        if (n == 0) return "You have no Nulls.";
        FORMATION.add(key);
        return "Formation on: " + n + " Null(s) are following you. Press J again to turn it off.";
    }

    private static void rebuildFormation() {
        SLOT.clear();
        if (FORMATION.isEmpty()) return;
        Map<String, Integer> next = new HashMap<>();
        for (Bot b : BOTS.values()) {
            if (b.type != Type.NULL || b.herald || !FORMATION.contains(b.owner)) continue;
            int k = next.merge(b.owner, 1, Integer::sum) - 1;
            SLOT.put(b.name, k);
        }
    }

    /** Ranks of 8 behind the owner, 1.8 blocks apart sideways and 2 blocks apart front to back; each Null walks to its own spot. */
    private static boolean formation(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w) {
        ServerPlayerEntity owner = s.getPlayerManager().getPlayer(b.owner);
        Integer k = SLOT.get(b.name);
        if (owner == null || k == null || owner.getEntityWorld() != w || !owner.isAlive()) return false;
        if (attackerOf(b, bot, w) != null || dogTarget(owner, bot) != null) return false; // someone attacked: leave the formation and fight
        double yaw = Math.toRadians(owner.getYaw());
        Vec3d fwd = new Vec3d(-Math.sin(yaw), 0, Math.cos(yaw));
        Vec3d right = new Vec3d(-fwd.z, 0, fwd.x);
        int cols = 8, row = k / cols;
        double col = (k % cols) - (cols - 1) / 2.0;
        Vec3d spot = new Vec3d(owner.getX(), 0, owner.getZ()).subtract(fwd.multiply(2.5 + row * 2.0)).add(right.multiply(col * 1.8));
        double d = Math.hypot(spot.x - bot.getX(), spot.z - bot.getZ());
        if (d > 1.0) {
            smoothLook(bot, new Vec3d(spot.x, bot.getEyeY(), spot.z), 25f);
            act(s, b, d > 5 ? "sprint" : "unsprint");
            act(s, b, "move forward");
            b.moving = true;
        } else {
            chase(s, b, false);
            smoothLook(bot, new Vec3d(bot.getX() + fwd.x * 10, bot.getEyeY(), bot.getZ() + fwd.z * 10), 12f);
        }
        return true;
    }

    /** True while the player is off the ground (jumping, falling, gliding), not in water and not on a ladder. */
    private static boolean airborne(ServerPlayerEntity p) {
        return !p.isOnGround() && !p.isTouchingWater() && !p.isClimbing();
    }

    private static boolean flier(Bot b) { return b.type == Type.MACE || b.type == Type.WRAITH || b.type == Type.MAFIA && b.rank >= 3; }

    private static void startFlight(MinecraftServer s, Bot b) {
        act(s, b, "stop");
        b.moving = false;
        b.strafe = "";
        slot(s, b, "armor.chest", ELYTRA);
        b.flyTicks = 1; b.fState = 1; b.fTick = 0; b.rocketCd = 0; b.passes = 0; b.minDist = 999;
        b.spearRun = b.type == Type.WRAITH && RANDOM.nextBoolean();
        b.flyCd = 240 + RANDOM.nextInt(120);
    }

    private static void endFlight(MinecraftServer s, Bot b) {
        b.flyTicks = 0; b.fState = 0;
        chestplate(s, b); // the elytra comes off, the chestplate goes back on
        act(s, b, "stop");
        act(s, b, "hotbar " + WEAPON);
        b.moving = false;
        b.swapBack = 3;
        b.attackCd = 13;
    }

    private static void fireRocket(MinecraftServer s, Bot b) {
        act(s, b, "hotbar " + ROCKET);
        act(s, b, "fire");
    }

    /**
     * Real elytra flight, no scripted velocity: jump, glide, climb with firework rockets by steering the head, then either
     * a spear run (hold the spear while gliding through the target) or a mace dive (steer down, take the elytra off a few blocks
     * out so the fall counts, hit with the mace).
     */
    private static void fly(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerPlayerEntity target, double dist) {
        b.fTick++;
        Vec3d eye = new Vec3d(bot.getX(), bot.getEyeY(), bot.getZ());
        Vec3d tc = new Vec3d(target.getX(), target.getBodyY(0.5), target.getZ());
        boolean down = bot.isOnGround();
        if (b.fTick > 260 || bot.isTouchingWater()) { endFlight(s, b); return; }
        switch (b.fState) {
            case 1 -> { // take off
                if (b.fTick == 3) act(s, b, "jump once");
                if (b.fTick > 6 && !down && !bot.isGliding()) act(s, b, "glide");
                if (bot.isGliding()) { b.fState = 2; b.fTick = 0; }
                else if (b.fTick > 40) endFlight(s, b);
            }
            case 2 -> { // climb with rockets
                double goal = tc.y + (b.spearRun ? 7 : 22);
                if (eye.y >= goal || b.fTick > 90) { b.fState = 3; b.fTick = 0; b.minDist = 999; b.rocketCd = 0; return; }
                if (down) { endFlight(s, b); return; }
                Vec3d flat = new Vec3d(tc.x - eye.x, 0, tc.z - eye.z);
                Vec3d dir = flat.lengthSquared() < 1 ? new Vec3d(0, 0, 1) : flat.normalize();
                smoothLook(bot, eye.add(dir.x * 20, 18, dir.z * 20), 12f);
                if (--b.rocketCd <= 0) { fireRocket(s, b); b.rocketCd = 20 + RANDOM.nextInt(8); }
            }
            case 3 -> { // attack run
                if (down) { endFlight(s, b); return; }
                smoothLook(bot, tc, 14f);
                b.minDist = Math.min(b.minDist, dist);
                if (b.spearRun) {
                    if (dist > 14) {
                        if (--b.rocketCd <= 0 && bot.getVelocity().lengthSquared() < 1.6) { fireRocket(s, b); b.rocketCd = 18; }
                    } else if (!bot.isUsingItem()) { // close: spear out, hold the charge while flying through
                        act(s, b, "hotbar " + WEAPON);
                        act(s, b, "use continuous");
                    }
                    if (b.minDist < 7 && dist > b.minDist + 4) { // flew past: another pass or land
                        act(s, b, "stop");
                        b.passes++;
                        b.minDist = 999;
                        if (b.passes >= 2) { b.fState = 5; b.fTick = 0; }
                        else { b.fState = 2; b.fTick = 0; }
                    }
                } else {
                    if (dist > 22 && --b.rocketCd <= 0 && bot.getVelocity().lengthSquared() < 1.2) { fireRocket(s, b); b.rocketCd = 18; }
                    if (dist <= 10) { // elytra off, mace out: the rest of the fall is the smash
                        chestplate(s, b);
                        act(s, b, "hotbar " + (canMace(b) ? MACE : WEAPON));
                        act(s, b, "move forward");
                        b.fState = 4; b.fTick = 0;
                    }
                }
            }
            case 4 -> { // falling at the target
                smoothLook(bot, tc, 20f);
                if (dist <= 3.4 && (bot.fallDistance > 1.7 || !canMace(b))) {
                    swapHit(s, b, canMace(b) ? MACE : WEAPON);
                    endFlight(s, b);
                } else if (down) endFlight(s, b);
            }
            default -> { // 5: gliding down toward the target, land
                smoothLook(bot, tc, 12f);
                if (down || b.fTick > 120) endFlight(s, b);
            }
        }
    }

    private static int cooldown(Type t) {
        return switch (t) { case SPEAR -> 22; case NORMAL, NAKED, REDSTONER -> 15; default -> 13; };
    }

    private static void swapHit(MinecraftServer s, Bot b, int slot) {
        act(s, b, "hotbar " + slot);
        act(s, b, "attack once");
        b.swapBack = 2;
        b.attackCd = 13;
    }

    private static void strafe(MinecraftServer s, Bot b, boolean close, boolean skilled) {
        if (!close) {
            if (!b.strafe.isEmpty()) { act(s, b, "move straight"); b.strafe = ""; }
            return;
        }
        if (--b.strafeTime > 0) return;
        String prev = b.strafe;
        if (RANDOM.nextInt(10) < 2) { // a short pause, a real player does not strafe non-stop
            b.strafe = "";
            b.strafeTime = 4 + RANDOM.nextInt(8);
            act(s, b, "move straight");
            return;
        }
        // mostly switch side (circle strafing), sometimes keep going the same way
        b.strafe = prev.isEmpty() ? (RANDOM.nextBoolean() ? "left" : "right")
            : RANDOM.nextInt(10) < 7 ? (prev.equals("left") ? "right" : "left") : prev;
        b.strafeTime = (skilled ? 8 : 14) + RANDOM.nextInt(skilled ? 14 : 20);
        act(s, b, "move " + b.strafe);
    }

    /** Healing and utility. Returns true if the bot spent this tick on an item. */
    private static boolean useSupplies(MinecraftServer s, Bot b, ServerPlayerEntity bot, ServerWorld w,
                                       ServerPlayerEntity target, double dist, float health) {
        if (health <= 8 && b.windCd <= 0 && bot.isOnGround() && dist < 6) {
            use(s, b, WIND, "look down", 4);
            act(s, b, "jump once");
            b.windCd = 160;
            return true;
        }
        if (health <= 14 && b.appleCd <= 0) {
            // eat while backing away
            act(s, b, "stop");
            act(s, b, "hotbar " + GAPPLE);
            act(s, b, "use continuous");
            act(s, b, "move backward");
            b.moving = false;
            b.busy = 34;
            b.appleCd = 220;
            return true;
        }
        if (dist > 14 && health > 8 && b.pearlCd <= 0 && !airborne(target)) { // never pearl at someone who is in the air
            bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, new Vec3d(target.getX(), target.getEyeY() + dist * 0.2, target.getZ()));
            act(s, b, "hotbar " + PEARL);
            act(s, b, "use once");
            b.busy = 4;
            b.pearlCd = 200;
            return true;
        }
        // cart PvP: rail at the target's feet, lit TNT minecart on it, back off
        if (b.carts > 0 && b.cartCd <= 0 && dist < 5 && health > 10 && target.isOnGround()) {
            BlockPos feet = target.getBlockPos();
            if (w.getBlockState(feet).isAir() && !w.getBlockState(feet.down()).isAir()) {
                look(bot, target);
                hotbar(s, b, HEAL, "minecraft:tnt_minecart");
                act(s, b, "stop");
                act(s, b, "hotbar " + HEAL);
                w.setBlockState(feet, Blocks.RAIL.getDefaultState());
                run(s, String.format(Locale.ROOT, "execute in %s run summon minecraft:tnt_minecart %.2f %.2f %.2f {fuse:20}",
                    w.getRegistryKey().getValue(), feet.getX() + 0.5, feet.getY() + 0.1, feet.getZ() + 0.5));
                act(s, b, "move backward");
                act(s, b, "jump once");
                b.moving = false;
                b.strafe = "";
                b.busy = 18;
                b.carts--;
                b.cartCd = 200;
                return true;
            }
        }
        if (dist < (b.type == Type.NULL ? 4.5 : 3.5) && b.webCd <= 0 && RANDOM.nextInt(b.type == Type.NULL ? 5 : 20) == 0) {
            BlockPos feet = target.getBlockPos();
            // only on the ground: never a web floating in mid-air
            if (target.isOnGround() && w.getBlockState(feet).isAir() && !w.getBlockState(feet.down()).isAir()) {
                look(bot, target);
                act(s, b, "stop");
                b.moving = false;
                b.strafe = "";
                act(s, b, "hotbar " + WEB);
                w.setBlockState(feet, Blocks.COBWEB.getDefaultState());
                bot.swingHand(net.minecraft.util.Hand.MAIN_HAND);
                b.busy = 5;
                b.webCd = b.type == Type.NULL ? 160 : 240;
                return true;
            }
        }
        if (hasMace(b.type) && b.windCd <= 0 && bot.isOnGround() && dist < (b.type == Type.MACE ? 6 : 4)) {
            // launch up; the mace swap happens on the way down
            hotbar(s, b, WIND, "minecraft:wind_charge 16"); // never runs out
            act(s, b, "hotbar " + WIND);
            act(s, b, "look down");
            act(s, b, "use once");
            act(s, b, "jump once");
            b.busy = 4;
            b.windCd = b.type == Type.MACE ? 70 : 220;
            return true;
        }
        return false;
    }

    private static void use(MinecraftServer s, Bot b, int slot, String look, int busy) {
        if (slot == WIND) hotbar(s, b, WIND, "minecraft:wind_charge 16"); // never runs out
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
