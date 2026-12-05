package dev.homebase.server.orbital;

import dev.homebase.server.HomebaseServer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.entity.projectile.FishingBobberEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.Vec3d;

/** Click 1 casts (vanilla). Click 2 reels in: strike rods break and fire at the hook, the grapple pulls you to it. */
public final class OrbitalEvents {
    private OrbitalEvents() {}

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(s -> StrikeManager.tick());

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClient()) return ActionResult.PASS;
            ItemStack stack = player.getStackInHand(hand);
            RodType type = Rods.typeOf(stack);
            if (type == null || !HomebaseServer.CONFIG.isFeatureEnabled("unstable_smp")) return ActionResult.PASS;
            FishingBobberEntity hook = player.fishHook;
            if (hook == null) return ActionResult.PASS; // first click: normal cast
            if (!(player instanceof ServerPlayerEntity sp) || !(world instanceof ServerWorld sw)) return ActionResult.PASS;

            Vec3d at = new Vec3d(hook.getX(), hook.getY(), hook.getZ());
            if (type == RodType.GRAPPLE) {
                Vec3d d = at.subtract(sp.getX(), sp.getY(), sp.getZ());
                double len = d.length();
                if (len < 1.0) { hook.discard(); return ActionResult.SUCCESS; }
                sp.setVelocity(d.normalize().multiply(Math.min(2.4, 0.7 + len * 0.09)).add(0, 0.25, 0));
                sp.velocityModified = true;
                sp.fallDistance = 0;
                sp.networkHandler.sendPacket(new EntityVelocityUpdateS2CPacket(sp));
                sw.playSound(null, sp.getBlockPos(), SoundEvents.ENTITY_FISHING_BOBBER_RETRIEVE, SoundCategory.PLAYERS, 1f, 1.2f);
                hook.discard();
                return ActionResult.SUCCESS;
            }
            hook.discard();
            stack.decrement(1); // single-use rod breaks
            sw.playSound(null, sp.getBlockPos(), SoundEvents.ENTITY_ITEM_BREAK.value(), SoundCategory.PLAYERS, 1f, 1f);
            StrikeManager.schedule(sw, at, type, StrikeManager.DELAY_TICKS);
            return ActionResult.SUCCESS;
        });
    }
}
