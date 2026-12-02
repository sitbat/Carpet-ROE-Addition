package dev.roe.carpet.addition.peek;

import dev.roe.carpet.addition.CarpetRoeSettings;
import dev.roe.carpet.addition.mixin.PeekShulkerBoxAccess;
import dev.roe.carpet.addition.mixin.PeekShulkerInventoryAccess;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

public final class PeekPreview {
    private static final boolean PEEK_INSTALLED = FabricLoader.getInstance().isModLoaded("peek");
    private static final int UPDATE_INTERVAL = 5;

    private BlockEntity lastTarget;
    private CompoundTag lastTag;

    public static boolean isEnabled() {
        return CarpetRoeSettings.peekCompatibility && !PEEK_INSTALLED;
    }

    // Return true when the connection can release its preview state.
    public boolean update(ServerPlayer player, boolean enabled) {
        // Peek can use the client-side box as the backing inventory of an open menu.
        if (player.containerMenu != player.inventoryMenu) {
            return false;
        }
        if (!enabled) {
            clearTarget(player);
            return true;
        }
        if (player.tickCount % UPDATE_INTERVAL != 0) {
            return false;
        }

        BlockEntity target = findTarget(player);
        if (target != lastTarget) {
            clearTarget(player);
        }
        if (target != null) {
            CompoundTag tag = previewTag(target, player.level());
            if (!tag.equals(lastTag)) {
                send(player, target, tag);
                lastTarget = target;
                lastTag = tag;
            }
        }
        return false;
    }

    private static BlockEntity findTarget(ServerPlayer player) {
        if (!player.isAlive() || player.isSpectator() || player.isSleeping()) {
            return null;
        }
        TrackedBlocks blocks = new TrackedBlocks(player);
        Vec3 eyes = player.getEyePosition();
        Vec3 end = eyes.add(player.getViewVector(1.0F).scale(player.blockInteractionRange()));
        BlockHitResult hit = blocks.clip(new ClipContext(eyes, end,
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        BlockPos pos = hit.getBlockPos();
        if (hit.getType() != HitResult.Type.BLOCK || !player.isWithinBlockInteractionRange(pos, 0.0)) {
            return null;
        }
        BlockEntity target = blocks.getBlockEntity(pos);
        if (!(target instanceof ShulkerBoxBlockEntity || target instanceof DecoratedPotBlockEntity)
                || target.isRemoved() || !player.mayInteract(player.level(), pos)
                || !ServuxPreviewPermission.allows(player)) {
            return null;
        }
        BlockState state = target.getBlockState();
        if (target instanceof ShulkerBoxBlockEntity shulker) {
            if (shulker.getClass() == ShulkerBoxBlockEntity.class && state.getBlock().getClass() == ShulkerBoxBlock.class
                    && shulker.getLootTable() == null && shulker.canOpen(player) && shulker.getUpdatePacket() == null
                    && collisionChunksLoaded(player.level().getChunkSource(), pos)
                    && PeekShulkerBoxAccess.roe$canOpen(state, player.level(), pos, shulker)) {
                return shulker;
            }
        } else if (target instanceof DecoratedPotBlockEntity pot && pot.getClass() == DecoratedPotBlockEntity.class
                && state.is(Blocks.DECORATED_POT) && pot.getLootTable() == null) {
            GameType mode = player.gameMode.getGameModeForPlayer();
            // These modes can retrieve a pot's contents by breaking the block.
            if (mode == GameType.SURVIVAL || mode == GameType.CREATIVE) {
                return pot;
            }
        }
        return null;
    }

    private static boolean collisionChunksLoaded(ServerChunkCache chunks, BlockPos pos) {
        // Vanilla opening checks the lid's swept volume and the surrounding collision padding.
        int minX = SectionPos.blockToSectionCoord(pos.getX() - 2);
        int maxX = SectionPos.blockToSectionCoord(pos.getX() + 2);
        int minZ = SectionPos.blockToSectionCoord(pos.getZ() - 2);
        int maxZ = SectionPos.blockToSectionCoord(pos.getZ() + 2);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (chunks.getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static CompoundTag previewTag(BlockEntity target, ServerLevel level) {
        if (target instanceof ShulkerBoxBlockEntity shulker) {
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            ContainerHelper.saveAllItems(output, ((PeekShulkerInventoryAccess) shulker).roe$getPreviewItems());
            Component customName = shulker.getCustomName();
            if (customName != null) {
                output.store("CustomName", ComponentSerialization.CODEC, customName);
            }
            return output.buildResult();
        }
        CompoundTag vanilla = target.getUpdateTag(level.registryAccess());
        CompoundTag preview = new CompoundTag();
        copyTag(vanilla, preview, DecoratedPotBlockEntity.TAG_ITEM);
        // The normal receiver also replaces the pot's decorations when it loads the tag.
        copyTag(vanilla, preview, DecoratedPotBlockEntity.TAG_SHERDS);
        return preview;
    }

    private static void copyTag(CompoundTag source, CompoundTag destination, String key) {
        Tag value = source.get(key);
        if (value != null) {
            destination.put(key, value);
        }
    }

    private void clearTarget(ServerPlayer player) {
        if (lastTarget instanceof ShulkerBoxBlockEntity shulker && shulker.getLevel() == player.level()
                && new TrackedBlocks(player).getBlockEntity(shulker.getBlockPos()) == shulker
                && shulker.getUpdatePacket() == null) {
            send(player, shulker, new CompoundTag());
        }
        lastTarget = null;
        lastTag = null;
    }

    private static void send(ServerPlayer player, BlockEntity target, CompoundTag tag) {
        player.connection.send(ClientboundBlockEntityDataPacket.create(target, (entity, registries) -> tag));
    }

    private record TrackedBlocks(ServerPlayer player) implements BlockGetter {
        private LevelChunk chunk(BlockPos pos) {
            ServerChunkCache chunks = player.level().getChunkSource();
            int x = SectionPos.blockToSectionCoord(pos.getX());
            int z = SectionPos.blockToSectionCoord(pos.getZ());
            return chunks.chunkMap.isChunkTracked(player, x, z) ? chunks.getChunkNow(x, z) : null;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            LevelChunk chunk = chunk(pos);
            return chunk == null ? null : chunk.getBlockEntities().get(pos);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            LevelChunk chunk = chunk(pos);
            // Treat untracked or unavailable chunks as opaque during the ray trace.
            return chunk == null ? Blocks.BEDROCK.defaultBlockState() : chunk.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return player.level().getHeight();
        }

        @Override
        public int getMinY() {
            return player.level().getMinY();
        }
    }
}
