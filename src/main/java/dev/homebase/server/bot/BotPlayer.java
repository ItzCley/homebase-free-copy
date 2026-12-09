package dev.homebase.server.bot;

import com.mojang.authlib.GameProfile;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Uuids;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.network.NetworkSide;

import java.util.ArrayDeque;
import java.util.Optional;
import java.util.Set;

/**
 * A real server-side player with no client behind it (no Carpet needed). Everything a human does is done
 * through the same vanilla code paths: ServerPlayerEntity.attack for hits (so criticals and mace smashes are
 * the real thing), the interaction manager for using items and placing blocks, and normal movement physics.
 */
public final class BotPlayer extends ServerPlayerEntity {
    private static final ArrayDeque<BotPlayer> LEAVING = new ArrayDeque<>();

    private float forward, strafe;
    private boolean sneak, sprint, holdUse, holdJump, jumpOnce;
    private boolean leaving;
    /** Set for Nulls: they leave without a chat message. */
    public boolean silent;
    /** Set when the bot died: even a silent one (a Null) then leaves with a "left the game" message. */
    private boolean died;
    /** Knockback is applied by the client in vanilla; a bot has none, so we keep it and apply it ourselves. */
    private Vec3d pendingKnockback;
    /** Edge guard: a bot sneaks and stops at the edge of a drop of 4+ blocks, lava or the void. BotManager turns it off while flying. */
    public volatile boolean edgeSafe = true;

    /** True when the block column at (x, z) is no safe place to step: 3+ blocks of air below, lava, fire, magma, a cactus or the void. */
    private boolean dangerousAt(ServerWorld w, double x, double z) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        int by = (int) Math.floor(getY() - 0.001); // the block we stand on
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int dy = 1; dy <= 2; dy++) { // feet and head level: never walk into lava, fire, cactus, berry bushes or powder snow
            BlockState a = w.getBlockState(pos.set(bx, by + dy, bz));
            if (a.getFluidState().isIn(FluidTags.LAVA) || a.isOf(Blocks.FIRE) || a.isOf(Blocks.SOUL_FIRE) || a.isOf(Blocks.CACTUS)
                || a.isOf(Blocks.SWEET_BERRY_BUSH) || a.isOf(Blocks.POWDER_SNOW) || a.isOf(Blocks.WITHER_ROSE)) return true;
        }
        for (int dy = 0; dy <= 2; dy++) { // careful: only a step down of up to 2 blocks is fine, 3 or more is a real drop
            int y = by - dy;
            if (y < w.getBottomY()) return true;
            BlockState st = w.getBlockState(pos.set(bx, y, bz));
            if (st.getFluidState().isIn(FluidTags.LAVA) || st.isOf(Blocks.MAGMA_BLOCK) || st.isOf(Blocks.CACTUS)
                || st.isOf(Blocks.CAMPFIRE) || st.isOf(Blocks.SOUL_CAMPFIRE) || st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE)) return true;
            if (st.getFluidState().isIn(FluidTags.WATER)) return false; // water breaks the fall
            if (!st.getCollisionShape(w, pos).isEmpty()) return false;  // something to land on
        }
        return true;
    }

    /** 0 = free to walk, 1 = a dangerous drop is close ahead (sneak), 2 = right at the edge (do not step further). */
    private int edgeState(ServerWorld w) {
        if (!edgeSafe || (forward == 0 && strafe == 0) || !isOnGround() || isGliding() || hasVehicle()
            || isTouchingWater() || isClimbing() || getAbilities().flying || isSpectator()) return 0;
        double yaw = Math.toRadians(getYaw());
        double dx = -Math.sin(yaw) * forward + Math.cos(yaw) * strafe;
        double dz = Math.cos(yaw) * forward + Math.sin(yaw) * strafe;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 1.0E-4) return 0;
        dx /= len; dz /= len;
        if (dangerousAt(w, getX() + dx * 0.45, getZ() + dz * 0.45)) return 2;
        return dangerousAt(w, getX() + dx * (isSprinting() ? 1.2 : 0.8), getZ() + dz * (isSprinting() ? 1.2 : 0.8)) ? 1 : 0;
    }

    private BotPlayer(MinecraftServer server, ServerWorld world, GameProfile profile) {
        super(server, world, profile, SyncedClientOptions.createDefault());
    }

    public static BotPlayer spawn(MinecraftServer server, ServerWorld world, String name, Vec3d at) {
        GameProfile profile = new GameProfile(Uuids.getOfflinePlayerUuid(name), name);
        BotPlayer bot = new BotPlayer(server, world, profile);
        server.getPlayerManager().onPlayerConnect(new BotConnection(), bot,
            new ConnectedClientData(profile, 0, SyncedClientOptions.createDefault(), false));
        bot.teleport(world, at.x, at.y, at.z, Set.of(), 0f, 0f, true);
        bot.changeGameMode(GameMode.SURVIVAL);
        bot.setHealth(20f);
        return bot;
    }

    /** Bots that died or were told to leave are removed here, outside of any entity loop. */
    public static void flushLeaving(MinecraftServer server) {
        BotPlayer b;
        while ((b = LEAVING.poll()) != null) {
            if (!b.silent || b.died) server.getPlayerManager().broadcast(Text.translatable("multiplayer.player.left", b.getDisplayName()).formatted(Formatting.YELLOW), false);
            server.getPlayerManager().remove(b);
        }
    }

    public void leave() {
        if (leaving) return;
        leaving = true;
        LEAVING.add(this);
    }

    @Override
    public void takeKnockback(double strength, double x, double z) {
        super.takeKnockback(strength, x, z);
        // the attacker's code puts the old velocity back right after this (the client is supposed to apply the
        // knockback), so remember the new one and apply it at the start of our next tick
        pendingKnockback = getVelocity();
    }

    @Override
    public void onDeath(DamageSource source) {
        super.onDeath(source);
        died = true;
        BotManager.markDied(getNameForScoreboard());
        leave();
    }

    @Override
    public void tick() {
        ServerWorld world = (ServerWorld) getEntityWorld();
        try {
            if (world.getServer().getTicks() % 10 == 0) world.getChunkManager().updatePosition(this);
            if (pendingKnockback != null) {
                setVelocity(pendingKnockback);
                pendingKnockback = null;
            }
            int edge = edgeState(world); // never walk or jump off a real drop: shift at the edge instead
            boolean shift = sneak || edge > 0;
            float v = shift ? 0.3f : 1f;
            forwardSpeed = edge == 2 ? 0f : forward * v;
            sidewaysSpeed = edge == 2 ? 0f : strafe * v;
            setSneaking(shift);
            setSprinting(sprint && !shift);
            setJumping(holdJump && edge == 0);
            if (jumpOnce) {
                if (isOnGround() && edge == 0) jump();
                jumpOnce = false;
            }
            if (holdUse && !isUsingItem()) useItem();
            super.tick();
            playerTick();
            if (world.getServer().getTicks() % 100 == 0) getHungerManager().setFoodLevel(20);
        } catch (NullPointerException ignored) {}
    }

    // ---------- actions (same words as before: "attack once", "jump once", "move forward", ...) ----------

    public void act(String action) {
        String[] p = action.trim().split(" ");
        String arg = p.length > 1 ? p[1] : "";
        switch (p[0]) {
            case "stop" -> {
                forward = 0; strafe = 0; sneak = false; sprint = false; holdUse = false; holdJump = false;
                if (isUsingItem()) stopUsingItem();
            }
            case "hotbar" -> getInventory().setSelectedSlot(Math.max(0, Math.min(8, Integer.parseInt(arg) - 1)));
            case "move" -> {
                switch (arg) {
                    case "forward" -> forward = 1;
                    case "backward" -> forward = -1;
                    case "left" -> strafe = 1;
                    case "right" -> strafe = -1;
                    case "straight" -> strafe = 0; // stop strafing but keep walking forward
                    default -> { forward = 0; strafe = 0; }
                }
            }
            case "sprint" -> { sprint = true; sneak = false; }
            case "unsprint" -> sprint = false;
            case "sneak" -> { sneak = true; sprint = false; }
            case "unsneak" -> sneak = false;
            case "jump" -> { if (arg.equals("continuous")) holdJump = true; else jumpOnce = true; }
            case "use" -> {
                if (arg.equals("continuous")) { holdUse = true; if (!isUsingItem()) useItem(); }
                else useItem();
            }
            case "attack" -> attackOnce(arg.equals("crit"));
            case "glide" -> { if (!isOnGround() && !isGliding()) startGliding(); }
            case "fire" -> useItemOnly();
            case "look" -> setPitch(arg.equals("up") ? -90f : 90f);
            case "dismount" -> stopRiding();
            case "kill" -> leave();
            default -> {}
        }
    }

    /** True when a hit right now would be a real critical hit (falling, not sprinting is handled on swing). */
    public boolean critReady() {
        return fallDistance > 0 && !isOnGround() && !isClimbing() && !isTouchingWater() && !hasVehicle()
            && getAttackCooldownProgress(0.5f) > 0.9f;
    }

    private boolean useItem() {
        ServerWorld world = (ServerWorld) getEntityWorld();
        Hand hand = Hand.MAIN_HAND;
        ItemStack stack = getStackInHand(hand);
        if (stack.isEmpty()) return false;
        HitResult hit = raycast(4.5, 1f, false);
        if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
            ActionResult r = interactionManager.interactBlock(this, world, stack, hand, block);
            if (r.isAccepted()) { swingHand(hand); return true; }
        }
        ActionResult r = interactionManager.interactItem(this, world, stack, hand);
        if (r.isAccepted()) { swingHand(hand); return true; }
        return false;
    }

    /** Uses the held item without touching blocks (a firework rocket while gliding must not be launched off the ground). */
    private void useItemOnly() {
        ItemStack stack = getStackInHand(Hand.MAIN_HAND);
        if (stack.isEmpty()) return;
        if (interactionManager.interactItem(this, (ServerWorld) getEntityWorld(), stack, Hand.MAIN_HAND).isAccepted()) swingHand(Hand.MAIN_HAND);
    }

    private boolean attackOnce(boolean crit) {
        Vec3d eye = getEyePos();
        Vec3d look = getRotationVec(1f);
        double reach = getEntityInteractionRange();
        Vec3d end = eye.add(look.multiply(reach));
        Box area = getBoundingBox().stretch(look.multiply(reach)).expand(1.0);
        Entity best = null;
        double bestDist = reach * reach;
        for (Entity e : getEntityWorld().getOtherEntities(this, area, en -> !en.isSpectator() && en.canHit())) {
            Box box = e.getBoundingBox().expand(e.getTargetingMargin());
            double d;
            if (box.contains(eye)) d = 0;
            else {
                Optional<Vec3d> at = box.raycast(eye, end);
                if (at.isEmpty()) continue;
                d = eye.squaredDistanceTo(at.get());
            }
            if (d <= bestDist) { best = e; bestDist = d; }
        }
        if (best == null) { swingHand(Hand.MAIN_HAND); return false; }
        if (crit) setSprinting(false); // a sprinting hit can never be a critical
        attack(best);
        swingHand(Hand.MAIN_HAND);
        return true;
    }
}
