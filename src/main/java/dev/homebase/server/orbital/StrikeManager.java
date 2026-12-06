package dev.homebase.server.orbital;

import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.TntEntity;
import net.minecraft.entity.projectile.WitherSkullEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.projectile.PersistentProjectileEntity;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Orbital strikes as in Unstable SMP: the rod is cast, reeled in with a second click (rod breaks),
 * and the strike lands a short delay later at the hook. Nuke = layered disc of TNT, Stab = TNT column to bedrock.
 */
public final class StrikeManager {
    public static final int DELAY_TICKS = 10; // 0.5 s as documented for the real cannon
    private static final int NUKE_LAYERS = 6, NUKE_RADIUS = 5, NUKE_FUSE = 15; // ~480 TNT, all lit on the same tick

    private record Pending(ServerWorld world, Vec3d pos, RodType type, int[] left) {}
    private static final List<Pending> PENDING = new ArrayList<>();

    // ripple pattern: concentric rings of dots, dropped one ring after another from the centre outwards
    private static final int RINGS = 8, RING_GAP = 3, DROP_HEIGHT = 28;
    private static final class Ripple {
        final ServerWorld world; final Vec3d at; final boolean pearls; int age;
        Ripple(ServerWorld world, Vec3d at, boolean pearls) { this.world = world; this.at = at; this.pearls = pearls; }
    }
    private static final List<Ripple> RIPPLES = new ArrayList<>();

    private StrikeManager() {}

    public static void schedule(ServerWorld w, Vec3d pos, RodType type, int delay) {
        PENDING.add(new Pending(w, pos, type, new int[]{delay}));
        w.playSound(null, BlockPos.ofFloored(pos), SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.HOSTILE, 4f, 0.6f);
        beam(w, pos);
    }

    public static void tick() {
        RIPPLES.removeIf(StrikeManager::tickRipple);
        Iterator<Pending> it = PENDING.iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            if (--p.left()[0] > 0) continue;
            it.remove();
            switch (p.type()) {
                case NUKE -> nuke(p.world(), p.pos());
                case NULL_PEARL_CANNON -> RIPPLES.add(new Ripple(p.world(), p.pos(), true));
                case STAB -> stab(p.world(), p.pos());
                case RAILGUN -> railgun(p.world(), p.pos());
                case WITHER -> wither(p.world(), p.pos());
                default -> {}
            }
        }
    }

    private static void beam(ServerWorld w, Vec3d pos) {
        for (int h = 0; h < 120; h += 2)
            w.spawnParticles(ParticleTypes.END_ROD, pos.x, pos.y + h, pos.z, 2, 0.08, 0, 0.08, 0.0);
    }

    private static void tnt(ServerWorld w, double x, double y, double z, int fuse) {
        TntEntity t = new TntEntity(w, x, y, z, null);
        t.setFuse(fuse);
        w.spawnEntity(t);
    }

    /** One ring every few ticks. TNT for the Nuke, ender pearls for the Null Ender Pearl Cannon. */
    private static boolean tickRipple(Ripple r) {
        if (r.age % RING_GAP == 0) {
            int ring = r.age / RING_GAP;
            if (ring >= RINGS) return true;
            double rad = 3.0 * (ring + 1);
            int n = (int) (rad * 2);
            double offset = ring * 0.37; // each ring is turned a little, like the picture
            for (int i = 0; i < n; i++) {
                double a = offset + Math.PI * 2 * i / n;
                double x = r.at.x + Math.cos(a) * rad, z = r.at.z + Math.sin(a) * rad;
                r.world.spawnParticles(ParticleTypes.END_ROD, x, r.at.y + 0.3, z, 1, 0, 0, 0, 0);
                if (r.pearls) pearl(r.world, x, r.at.y + DROP_HEIGHT, z);
                else tnt(r.world, x, r.at.y + DROP_HEIGHT, z, 45);
            }
        }
        r.age++;
        return false;
    }

    /** One arrow from far above the hook, extremely fast and with huge damage. */
    private static void railgun(ServerWorld w, Vec3d c) {
        Entity e = EntityType.ARROW.create(w, SpawnReason.TRIGGERED);
        if (!(e instanceof PersistentProjectileEntity arrow)) return;
        arrow.refreshPositionAndAngles(c.x, c.y + 70, c.z, 0, 90);
        arrow.setVelocity(0, -7.0, 0);
        arrow.setDamage(1000);
        arrow.setCritical(true);
        arrow.pickupType = PersistentProjectileEntity.PickupPermission.DISALLOWED;
        w.spawnEntity(arrow);
        w.playSound(null, BlockPos.ofFloored(c), SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.HOSTILE, 4f, 1.6f);
    }

    private static void pearl(ServerWorld w, double x, double y, double z) {
        Entity e = EntityType.ENDER_PEARL.create(w, SpawnReason.TRIGGERED);
        if (e == null) return;
        e.refreshPositionAndAngles(x, y, z, 0, 0);
        e.setVelocity(0, -1.5, 0);
        w.spawnEntity(e); // no owner, so it teleports nobody
    }

    /**
     * Every TNT is spawned on the same tick with the same fuse, so the whole stack goes off in one blast
     * (a solid disc, NUKE_LAYERS high, centred on the hook).
     */
    private static void nuke(ServerWorld w, Vec3d c) {
        for (int layer = 0; layer < NUKE_LAYERS; layer++)
            for (int dx = -NUKE_RADIUS; dx <= NUKE_RADIUS; dx++)
                for (int dz = -NUKE_RADIUS; dz <= NUKE_RADIUS; dz++)
                    if (dx * dx + dz * dz <= NUKE_RADIUS * NUKE_RADIUS)
                        tnt(w, c.x + dx, c.y + 1 + layer, c.z + dz, NUKE_FUSE);
        w.playSound(null, BlockPos.ofFloored(c), SoundEvents.ENTITY_TNT_PRIMED, SoundCategory.HOSTILE, 4f, 0.6f);
    }

    private static void stab(ServerWorld w, Vec3d c) {
        int top = (int) c.y + 2, bottom = w.getBottomY() + 1;
        for (int y = top; y >= bottom; y--)
            tnt(w, c.x, y, c.z, 1 + (top - y) / 12); // cascades downward
    }

    private static void wither(ServerWorld w, Vec3d c) {
        for (int i = 0; i < 40; i++) {
            double a = w.random.nextDouble() * Math.PI * 2, r = Math.sqrt(w.random.nextDouble()) * 8;
            Entity e = EntityType.WITHER_SKULL.create(w, SpawnReason.TRIGGERED);
            if (e == null) continue;
            e.refreshPositionAndAngles(c.x + Math.cos(a) * r, c.y + 45 + w.random.nextInt(10), c.z + Math.sin(a) * r, 0, 0);
            e.setVelocity(0, -2.0, 0);
            if (e instanceof WitherSkullEntity s) s.setCharged(true);
            w.spawnEntity(e);
        }
    }
}
