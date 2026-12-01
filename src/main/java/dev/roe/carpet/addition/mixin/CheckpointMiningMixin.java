package dev.roe.carpet.addition.mixin;

import dev.roe.carpet.addition.checkpoint.FakePlayerCheckpoint;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ServerPlayerGameMode.class)
abstract class CheckpointMiningMixin implements FakePlayerCheckpoint.MiningState {
    @Shadow protected ServerLevel level;
    @Shadow private boolean isDestroyingBlock;
    @Shadow private int destroyProgressStart;
    @Shadow private BlockPos destroyPos;
    @Shadow private Direction destroyDirection;
    @Shadow private int gameTicks;
    @Shadow private boolean hasDelayedDestroy;
    @Shadow private BlockPos delayedDestroyPos;
    @Shadow private int delayedTickStart;
    @Shadow private int lastSentState;

    @Override
    public CompoundTag roe$captureMining() {
        CompoundTag state = new CompoundTag();
        state.putInt("clock", gameTicks);
        state.putInt("progress_stage", lastSentState);
        state.putBoolean("breaking", isDestroyingBlock);
        state.putBoolean("delayed", hasDelayedDestroy);
        state.putInt("break_start", destroyProgressStart);
        state.putInt("delayed_start", delayedTickStart);
        state.storeNullable("break_pos", BlockPos.CODEC, destroyPos);
        state.storeNullable("delayed_pos", BlockPos.CODEC, delayedDestroyPos);
        state.storeNullable("break_direction", Direction.CODEC, destroyDirection);
        if (isDestroyingBlock) {
            state.put("break_block", NbtUtils.writeBlockState(level.getBlockState(destroyPos)));
        }
        if (hasDelayedDestroy) {
            state.put("delayed_block", NbtUtils.writeBlockState(level.getBlockState(delayedDestroyPos)));
        }
        return state;
    }

    @Override
    public Runnable roe$prepareMining(CompoundTag state) {
        int clock = state.getInt("clock").orElseThrow();
        int stage = state.getInt("progress_stage").orElseThrow();
        boolean breaking = state.getBoolean("breaking").orElseThrow();
        boolean pending = state.getBoolean("delayed").orElseThrow();
        int breakStart = state.getInt("break_start").orElseThrow();
        int pendingStart = state.getInt("delayed_start").orElseThrow();
        BlockPos target = state.read("break_pos", BlockPos.CODEC).orElse(null);
        BlockPos pendingTarget = state.read("delayed_pos", BlockPos.CODEC).orElse(null);
        Direction direction = state.read("break_direction", Direction.CODEC).orElse(null);
        if (breaking) {
            FakePlayerCheckpoint.validateMiningTarget(level, target, state.getCompound("break_block").orElseThrow());
        }
        if (pending) {
            FakePlayerCheckpoint.validateMiningTarget(level, pendingTarget, state.getCompound("delayed_block").orElseThrow());
        }
        return () -> {
            gameTicks = clock;
            lastSentState = stage;
            isDestroyingBlock = breaking;
            destroyProgressStart = breakStart;
            destroyPos = target;
            destroyDirection = direction;
            hasDelayedDestroy = pending;
            delayedDestroyPos = pendingTarget;
            delayedTickStart = pendingStart;
        };
    }
}
