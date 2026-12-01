package dev.roe.carpet.addition.mixin;

import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LegacyRandomSource.class)
public interface CheckpointRandomAccess {
    @Accessor("seed")
    AtomicLong roe$seed();

    @Accessor("gaussianSource")
    MarsagliaPolarGaussian roe$gaussianSource();

    @Mixin(SingleThreadedRandomSource.class)
    interface SingleThreaded {
        @Accessor("seed")
        long roe$singleThreadedSeed();

        @Accessor("seed")
        void roe$setSingleThreadedSeed(long seed);

        @Accessor("gaussianSource")
        MarsagliaPolarGaussian roe$singleThreadedGaussianSource();

        @Accessor("gaussianSource")
        void roe$setSingleThreadedGaussianSource(MarsagliaPolarGaussian source);
    }

    @Mixin(MarsagliaPolarGaussian.class)
    interface Gaussian {
        @Accessor("haveNextNextGaussian")
        boolean roe$hasNextGaussian();

        @Accessor("haveNextNextGaussian")
        void roe$setHasNextGaussian(boolean present);

        @Accessor("nextNextGaussian")
        double roe$nextGaussian();

        @Accessor("nextNextGaussian")
        void roe$setNextGaussian(double value);
    }
}
