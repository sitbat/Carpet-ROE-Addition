package dev.roe.carpet.addition.verify;

import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DetectorRailBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.RailShape;

final class TntDupeFixture {
    private TntDupeFixture() {
    }

    /**
     * Adapts JUXMC's tested 26.3 carpet-and-detector-rail design.
     * Relative to the origin, the footprint spans X -4 through 5,
     * Y -5 through 6, and Z 2 through 9.
     *
     * @see <a href="https://juxmc.ru/wiki/redstone/tnt-duper/">JUXMC TNT duper</a>
     */
    static void prepare(ServerLevel level, BlockPos origin) {
        fill(level, origin, -4, -5, 2, 5, 0, 9, Blocks.STONE);
        fill(level, origin, -4, 1, 2, 5, 6, 9, Blocks.AIR);
        fill(level, origin, 0, 0, 5, 1, 0, 7, Blocks.OBSIDIAN);
        fill(level, origin, 0, 3, 5, 1, 3, 5, Blocks.OBSIDIAN);
        place(level, origin.offset(2, 0, 7), Blocks.OBSIDIAN.defaultBlockState());

        // Water at the bottom of the enclosed landing pit protects the machine.
        fill(level, origin, 2, -3, 4, 3, 0, 5, Blocks.AIR);
        fill(level, origin, 2, -4, 4, 3, -4, 5, Blocks.WATER);
        fill(level, origin, 2, 1, 3, 4, 3, 3, Blocks.STONE);
        place(level, origin.offset(3, 1, 6), Blocks.STONE.defaultBlockState());
        fill(level, origin, 4, 1, 4, 4, 3, 5, Blocks.STONE);

        fill(level, origin, -1, 2, 5, 1, 2, 5, Blocks.SLIME_BLOCK);
        fill(level, origin, -1, 4, 5, -1, 5, 5, Blocks.SLIME_BLOCK);
        fill(level, origin, 0, 5, 5, 1, 5, 5, Blocks.SLIME_BLOCK);
        fill(level, origin, 1, 1, 5, 1, 1, 7, Blocks.SLIME_BLOCK);
        place(level, origin.offset(1, 4, 5), Blocks.SLIME_BLOCK.defaultBlockState());
        fill(level, origin, 2, 1, 7, 2, 2, 7, Blocks.SLIME_BLOCK);

        place(level, origin.offset(-1, 3, 5), Blocks.REDSTONE_BLOCK.defaultBlockState());
        place(level, tntPosition(origin), Blocks.TNT.defaultBlockState());
        place(level, origin.offset(2, 2, 6), Blocks.CARPET.red().defaultBlockState());
        BlockPos rail = origin.offset(0, 4, 5);
        place(level, rail, Blocks.DETECTOR_RAIL.defaultBlockState().setValue(DetectorRailBlock.SHAPE, RailShape.EAST_WEST));
        place(level, origin.offset(-2, 4, 5), Blocks.STICKY_PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.EAST));
        place(level, origin.offset(2, 1, 6), Blocks.STICKY_PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.WEST));
        place(level, buttonPosition(origin), Blocks.STONE_BUTTON.defaultBlockState()
                .setValue(ButtonBlock.FACE, AttachFace.WALL).setValue(ButtonBlock.FACING, Direction.EAST));

        var minecart = Objects.requireNonNull(EntityTypes.MINECART.create(level, EntitySpawnReason.COMMAND));
        minecart.snapTo(rail.getX() + 0.5, rail.getY(), rail.getZ() + 0.5);
        if (!level.addFreshEntity(minecart)) {
            throw new IllegalStateException("Could not add TNT duplication fixture minecart");
        }
    }

    static void press(ServerLevel level, BlockPos origin) {
        BlockPos position = buttonPosition(origin);
        BlockState state = level.getBlockState(position);
        if (!state.is(Blocks.STONE_BUTTON) || state.getValue(ButtonBlock.POWERED)) {
            throw new IllegalStateException("TNT duplication fixture button is not ready at " + position);
        }
        ((ButtonBlock) state.getBlock()).press(state, level, position, null);
    }

    static boolean retainedTnt(ServerLevel level, BlockPos origin) {
        return level.getBlockState(tntPosition(origin)).is(Blocks.TNT);
    }

    private static BlockPos tntPosition(BlockPos origin) {
        return origin.offset(2, 2, 5);
    }

    private static BlockPos buttonPosition(BlockPos origin) {
        return origin.offset(4, 1, 6);
    }

    private static void fill(ServerLevel level, BlockPos origin, int minX, int minY, int minZ,
                             int maxX, int maxY, int maxZ, Block block) {
        BlockState state = block.defaultBlockState();
        for (BlockPos position : BlockPos.betweenClosed(origin.offset(minX, minY, minZ), origin.offset(maxX, maxY, maxZ))) {
            place(level, position, state);
        }
    }

    private static void place(ServerLevel level, BlockPos position, BlockState state) {
        level.setBlock(position, state, Block.UPDATE_ALL);
    }
}
