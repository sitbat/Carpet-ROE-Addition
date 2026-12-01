package dev.roe.carpet.addition.mixin;

import carpet.helpers.EntityPlayerActionPack;
import carpet.helpers.EntityPlayerActionPack.Action;
import carpet.helpers.EntityPlayerActionPack.ActionType;
import carpet.patches.EntityPlayerMPFake;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.FakePlayerCheckpoint;
import java.util.EnumMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = EntityPlayerActionPack.class, remap = false, priority = 1300)
public abstract class CheckpointActionPackMixin implements FakePlayerCheckpoint.ActionPackState {
    @Shadow @Final private ServerPlayer player;
    @Shadow @Final private Map<ActionType, Action> actions;
    @Shadow private BlockPos currentBlock;
    @Shadow private int blockHitDelay;
    @Shadow private boolean isHittingBlock;
    @Shadow private float curBlockDamageMP;
    @Shadow private boolean sneaking;
    @Shadow private boolean sprinting;
    @Shadow private float forward;
    @Shadow private float strafing;
    @Shadow private int itemUseCooldown;

    @Inject(method = "onUpdate", at = @At("HEAD"), cancellable = true)
    private void roe$pauseActions(CallbackInfo ci) {
        if (player instanceof EntityPlayerMPFake && CheckpointRestart.isPaused(player.level().getServer())) {
            ci.cancel();
        }
    }

    @Override
    public CompoundTag roe$captureActions() {
        CompoundTag snapshot = new CompoundTag();
        ListTag pending = new ListTag();
        for (Map.Entry<ActionType, Action> entry : actions.entrySet()) {
            Action action = entry.getValue();
            ActionAccess state = (ActionAccess) action;
            CompoundTag encoded = new CompoundTag();
            encoded.putString("action", entry.getKey().name());
            encoded.putInt("limit", action.limit);
            encoded.putInt("interval", action.interval);
            encoded.putInt("offset", action.offset);
            encoded.putBoolean("continuous", state.roe$isContinuous());
            encoded.putInt("count", state.roe$count());
            encoded.putInt("next", state.roe$next());
            encoded.putBoolean("done", action.done);
            pending.add(encoded);
        }
        snapshot.put("pending", pending);
        snapshot.storeNullable("target", BlockPos.CODEC, currentBlock);
        snapshot.putBoolean("hitting", isHittingBlock);
        snapshot.putFloat("block_damage", curBlockDamageMP);
        if (currentBlock != null && (isHittingBlock || curBlockDamageMP != 0)) {
            snapshot.put("target_block", NbtUtils.writeBlockState(player.level().getBlockState(currentBlock)));
        }
        snapshot.putInt("block_hit_delay", blockHitDelay);
        snapshot.putInt("item_use_cooldown", itemUseCooldown);
        snapshot.putBoolean("sneaking", sneaking);
        snapshot.putBoolean("sprinting", sprinting);
        snapshot.putFloat("forward", forward);
        snapshot.putFloat("strafing", strafing);
        return snapshot;
    }

    @Override
    public Runnable roe$prepareActions(CompoundTag snapshot) {
        Map<ActionType, Action> restored = new EnumMap<>(ActionType.class);
        for (Tag tag : snapshot.getList("pending").orElseThrow()) {
            if (!(tag instanceof CompoundTag encoded)) {
                throw new IllegalArgumentException("invalid action entry");
            }
            ActionType type = ActionType.valueOf(encoded.getString("action").orElseThrow());
            int interval = encoded.getInt("interval").orElseThrow();
            if (interval < 1 || restored.containsKey(type)) {
                throw new IllegalArgumentException("invalid or duplicate action interval");
            }
            Action action = ActionAccess.roe$newAction(encoded.getInt("limit").orElseThrow(), interval,
                    encoded.getInt("offset").orElseThrow(), encoded.getBoolean("continuous").orElseThrow());
            ActionAccess state = (ActionAccess) action;
            state.roe$setCount(encoded.getInt("count").orElseThrow());
            state.roe$setNext(encoded.getInt("next").orElseThrow());
            action.done = encoded.getBoolean("done").orElseThrow();
            restored.put(type, action);
        }
        BlockPos target = snapshot.contains("target") ? snapshot.read("target", BlockPos.CODEC).orElseThrow() : null;
        boolean hitting = snapshot.getBooleanOr("hitting", false);
        float blockDamage = snapshot.getFloatOr("block_damage", 0);
        snapshot.getCompound("target_block").ifPresent(block -> FakePlayerCheckpoint.validateMiningTarget(player.level(), target, block));
        int hitDelay = snapshot.getInt("block_hit_delay").orElseThrow();
        int useDelay = snapshot.getInt("item_use_cooldown").orElseThrow();
        boolean sneak = snapshot.getBoolean("sneaking").orElseThrow();
        boolean sprint = snapshot.getBoolean("sprinting").orElseThrow();
        float movementForward = snapshot.getFloat("forward").orElseThrow();
        float movementStrafe = snapshot.getFloat("strafing").orElseThrow();
        return () -> {
            actions.clear();
            actions.putAll(restored);
            currentBlock = target;
            blockHitDelay = hitDelay;
            itemUseCooldown = useDelay;
            isHittingBlock = hitting;
            curBlockDamageMP = blockDamage;
            sneaking = sneak;
            sprinting = sprint;
            forward = movementForward;
            strafing = movementStrafe;
            player.setShiftKeyDown(sneak);
            player.setSprinting(sprint);
        };
    }

    @Mixin(value = Action.class, remap = false)
    public interface ActionAccess {
        @Invoker("<init>")
        static Action roe$newAction(int limit, int interval, int offset, boolean continuous) {
            throw new AssertionError();
        }

        @Accessor("isContinuous") boolean roe$isContinuous();

        @Accessor("count") int roe$count();

        @Accessor("count") void roe$setCount(int value);

        @Accessor("next") int roe$next();

        @Accessor("next") void roe$setNext(int value);
    }

    @Mixin(value = EntityPlayerMPFake.class, remap = false, priority = 1300)
    public static abstract class FakeTickGate {
        @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
        private void roe$pauseFakeTick(CallbackInfo ci) {
            EntityPlayerMPFake player = (EntityPlayerMPFake) (Object) this;
            if (CheckpointRestart.isPaused(player.level().getServer())) {
                ci.cancel();
            }
        }
    }

    @Mixin(value = ServerPlayer.class, priority = 1300)
    public static abstract class PlayerTickGate {
        @Inject(method = "doTick", at = @At("HEAD"), cancellable = true)
        private void roe$pauseFakePlayerDoTick(CallbackInfo ci) {
            ServerPlayer player = (ServerPlayer) (Object) this;
            if (player instanceof EntityPlayerMPFake && CheckpointRestart.isPaused(player.level().getServer())) {
                ci.cancel();
            }
        }
    }

    @Mixin(TickRateManager.class)
    public static abstract class VehicleTickGate {
        @Inject(method = "isEntityFrozen", at = @At("HEAD"), cancellable = true)
        private void roe$pausePassengerVehicles(Entity entity, CallbackInfoReturnable<Boolean> cir) {
            if (entity instanceof AbstractMinecart && entity.level() instanceof ServerLevel level
                    && CheckpointRestart.isPaused(level.getServer())
                    && entity.getPassengers().stream().anyMatch(EntityPlayerMPFake.class::isInstance)) {
                cir.setReturnValue(true);
            }
        }
    }
}
