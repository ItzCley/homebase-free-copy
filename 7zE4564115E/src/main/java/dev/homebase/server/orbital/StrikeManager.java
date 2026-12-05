package dev.homebase.server.orbital;

import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.TntEntity;
import net.minecraft.entity.projectile.WitherSkullEntity;
import net.minecraft.entity.Entity;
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
    private static final int NUKE_LAYERS = 10, NUKE_RADIUS = 5;

    private record Pending(ServerWorld world, Vec3d pos, RodType type, int[] left) {}
    private static final List<Pending> PENDING = new ArrayList<>();

    private StrikeManager() {}

    public static void schedule(ServerWorld w, Vec3d pos, RodType type, int delay) {
        PENDING.add(new Pending(w, pos, type, new int[]{delay}));
        w.playSound(null, BlockPos.ofFloored(pos), SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.HOSTILE, 4f, 0.6f);
        beam(w, pos);
    }

    public static void tick() {
        Iterator<Pending> it = PENDING.iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            if (--p.left()[0] > 0) continue;
            it.remove();
            switch (p.type()) {
                case NUKE -> nuke(p.world(), p.pos());
                case STAB -> stab(p.world(), p.pos());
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

    private static void nuke(ServerWorld w, Vec3d c) {
        for (int layer = 0; layer < NUKE_LAYERS; layer++)
            for (int dx = -NUKE_RADIUS; dx <= NUKE_RADIUS; dx++)
                for (int dz = -NUKE_RADIUS; dz <= NUKE_RADIUS; dz++)
                    if (dx * dx + dz * dz <= NUKE_RADIUS * NUKE_RADIUS)
                        tnt(w, c.x + dx, c.y + 1 + layer, c.z + dz, 1);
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
