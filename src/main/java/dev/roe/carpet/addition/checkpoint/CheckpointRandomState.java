package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.mixin.CheckpointRandomAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;

final class CheckpointRandomState {
    private CheckpointRandomState() {}

    static void checkCanCapture(RandomSource source, String location) {
        gaussian(source, location);
    }

    static CompoundTag capture(RandomSource source, String location) {
        CheckpointRandomAccess.Gaussian gaussian = gaussian(source, location);
        long seed = source instanceof CheckpointRandomAccess legacy ? legacy.roe$seed().get()
                : ((CheckpointRandomAccess.SingleThreaded) source).roe$singleThreadedSeed();
        CompoundTag saved = new CompoundTag();
        saved.putLong("seed", seed);
        saved.putBoolean("has_gaussian", gaussian != null && gaussian.roe$hasNextGaussian());
        saved.putDouble("gaussian", gaussian == null ? 0 : gaussian.roe$nextGaussian());
        return saved;
    }

    static Runnable prepare(RandomSource source, CompoundTag saved, String location) {
        gaussian(source, location);
        long seed = saved.getLong("seed").orElseThrow();
        boolean hasGaussian = saved.getBoolean("has_gaussian").orElseThrow();
        double nextGaussian = saved.getDouble("gaussian").orElseThrow();
        return () -> {
            CheckpointRandomAccess.Gaussian gaussian = gaussian(source, location);
            if (source instanceof CheckpointRandomAccess legacy) {
                legacy.roe$seed().set(seed);
            } else {
                CheckpointRandomAccess.SingleThreaded singleThreaded = (CheckpointRandomAccess.SingleThreaded) source;
                singleThreaded.roe$setSingleThreadedSeed(seed);
                if (gaussian == null && hasGaussian) {
                    MarsagliaPolarGaussian cache = new MarsagliaPolarGaussian(source);
                    singleThreaded.roe$setSingleThreadedGaussianSource(cache);
                    gaussian = (CheckpointRandomAccess.Gaussian) cache;
                }
            }
            if (gaussian != null) {
                gaussian.roe$setHasNextGaussian(hasGaussian);
                gaussian.roe$setNextGaussian(nextGaussian);
            }
        };
    }

    private static CheckpointRandomAccess.Gaussian gaussian(RandomSource source, String location) {
        if (source instanceof CheckpointRandomAccess legacy) {
            return (CheckpointRandomAccess.Gaussian) legacy.roe$gaussianSource();
        }
        if (source instanceof CheckpointRandomAccess.SingleThreaded singleThreaded) {
            return (CheckpointRandomAccess.Gaussian) singleThreaded.roe$singleThreadedGaussianSource();
        }
        throw new CheckpointBlocker("Unsupported checkpoint random source " + source.getClass().getName()
                + " for " + location + ". Check whether a mod replaces the native random source.",
                location + " 使用了无法续跑的随机数实现。请检查是否有模组替换了原版实现。");
    }
}
