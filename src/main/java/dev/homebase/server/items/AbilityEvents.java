package dev.homebase.server.items;

import dev.homebase.server.HomebaseServer;
import dev.homebase.server.strength.StrengthManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;

import java.util.*;

/** Right-click abilities. Strength items require the "strength_smp" feature, Null Horn requires "unstable_smp". */
public final class AbilityEvents {
    private AbilityEvents() {}

    private static final class Ward { int tick; double x, z; Ward(double x, double z) { this.x = x; this.z = z; } }
    private static final Map<UUID, Ward> WARDS = new HashMap<>();
    private static final Map<EndermanEntity, Integer> NULLS = new HashMap<>();
    private static final int CHARGE_TICKS = 60;

    private static double cfg(String key, double def) { return HomebaseServer.CONFIG.getSetting("strength_smp", key, def); }
    private static boolean on(String feature) { return HomebaseServer.CONFIG.isFeatureEnabled(feature); }

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(AbilityEvents::tick);

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClient() || !(player instanceof ServerPlayerEntity sp) || !(world instanceof ServerWorld sw)) return ActionResult.PASS;
            ItemStack stack = player.getStackInHand(hand);
            AbilityItem item = AbilityItem.of(stack);
            if (item == null) return ActionResult.PASS;
            boolean unstable = item == AbilityItem.NULL_HORN;
            if (!on(unstable ? "unstable_smp" : "strength_smp")) return ActionResult.PASS;
            if (sp.getItemCooldownManager().isCoolingDown(stack)) return ActionResult.FAIL;

            switch (item) {
                case WARD_SWORD -> {
                    if (WARDS.containsKey(sp.getUuid())) return ActionResult.FAIL;
                    sp.requestTeleport(sp.getX(), sp.getY() + cfg("ward_blocks_up", 5.5), sp.getZ());
                    sp.setNoGravity(true);
                    WARDS.put(sp.getUuid(), new Ward(sp.getX(), sp.getZ()));
                    sp.sendMessage(Text.literal("Charging..."), true);
                }
                case BEAM_BOW -> {
                    Beams.fire(sp, 0, 80, 8f, ParticleTypes.END_ROD, false);
                    sp.getItemCooldownManager().set(stack, 30);
                }
                case PHANTOM_DAGGERS -> {
                    for (float off : new float[]{-8f, 0f, 8f}) Beams.fire(sp, off, 30, 3f, ParticleTypes.PORTAL, false);
                    sp.getItemCooldownManager().set(stack, 160);
                }
                case WILD_SWORD -> {
                    sp.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, 160, 8));
                    sp.getItemCooldownManager().set(stack, 600);
                }
                case HEART -> {
                    if (!StrengthManager.addHeart(sp)) { sp.sendMessage(Text.literal("You already have the maximum extra hearts"), true); return ActionResult.FAIL; }
                    stack.decrement(1);
                }
                case NULL_HORN -> {
                    summonNull(sw, sp);
                    sp.getItemCooldownManager().set(stack, 1200);
                }
            }
            return ActionResult.SUCCESS;
        });
    }

    private static void summonNull(ServerWorld w, ServerPlayerEntity owner) {
        LivingEntity target = null; double best = 24 * 24;
        for (ServerPlayerEntity p : w.getPlayers()) {
            if (p == owner || p.isSpectator()) continue;
            double d = p.squaredDistanceTo(owner);
            if (d < best) { best = d; target = p; }
        }
        for (int i = 0; i < 6; i++) {
            double a = i * Math.PI / 3;
            double x = owner.getX() + Math.cos(a) * 3, z = owner.getZ() + Math.sin(a) * 3;
            w.spawnParticles(ParticleTypes.REVERSE_PORTAL, x, owner.getY() + 1, z, 30, 0.3, 0.8, 0.3, 0.05);
            EndermanEntity e = EntityType.ENDERMAN.create(w, SpawnReason.TRIGGERED);
            if (e == null) continue;
            e.refreshPositionAndAngles(x, owner.getY(), z, 0, 0);
            e.setCustomName(Text.literal("The Null"));
            if (target != null) e.setTarget(target);
            w.spawnEntity(e);
            NULLS.put(e, 600);
        }
    }

    private static void tick(net.minecraft.server.MinecraftServer s) {
        Iterator<Map.Entry<EndermanEntity, Integer>> ni = NULLS.entrySet().iterator();
        while (ni.hasNext()) {
            Map.Entry<EndermanEntity, Integer> e = ni.next();
            if (!e.getKey().isAlive()) { ni.remove(); continue; }
            if (e.setValue(e.getValue() - 1) <= 1) { e.getKey().discard(); ni.remove(); }
        }

        Iterator<Map.Entry<UUID, Ward>> it = WARDS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Ward> e = it.next();
            ServerPlayerEntity sp = s.getPlayerManager().getPlayer(e.getKey());
            Ward w = e.getValue();
            int total = (int) (cfg("ward_air_time", 10) * 20);
            if (sp == null || !sp.isAlive() || ++w.tick > Math.max(total, CHARGE_TICKS + 20)) {
                if (sp != null) {
                    sp.setNoGravity(false);
                    sp.getItemCooldownManager().set(AbilityItem.WARD_SWORD.create(), (int) (cfg("ward_cooldown", 120) * 20));
                }
                it.remove();
                continue;
            }
            sp.setVelocity(0, 0, 0);
            sp.velocityModified = true;
            sp.fallDistance = 0;
            if (w.tick > CHARGE_TICKS && w.tick % 4 == 0)
                Beams.fire(sp, 0, cfg("ward_beam_length", 50), (float) cfg("ward_damage", 4), ParticleTypes.SONIC_BOOM, cfg("ward_fire", 0) >= 1);
        }
    }
}
