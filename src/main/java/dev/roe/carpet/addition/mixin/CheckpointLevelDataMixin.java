package dev.roe.carpet.addition.mixin;

import com.mojang.serialization.Dynamic;
import com.mojang.serialization.Lifecycle;
import dev.roe.carpet.addition.checkpoint.CheckpointRestart;
import dev.roe.carpet.addition.checkpoint.CheckpointSaveBatch;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.level.storage.WorldData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PrimaryLevelData.class)
abstract class CheckpointLevelDataMixin implements CheckpointSaveBatch.LoadedLevelData {
    @Unique
    private String roe$loadedSaveBatch;

    @Inject(method = "parse", at = @At("RETURN"))
    private static <T> void roe$readCheckpointSaveBatch(Dynamic<T> input, LevelSettings settings,
                                                        PrimaryLevelData.SpecialWorldProperty property,
                                                        Lifecycle lifecycle, CallbackInfoReturnable<PrimaryLevelData> cir) {
        var data = (CheckpointLevelDataMixin) (Object) cir.getReturnValue();
        var batch = input.get(CheckpointSaveBatch.LEVEL_TAG);
        data.roe$loadedSaveBatch = batch.asString().result().orElse(batch.result().isPresent() ? "" : null);
    }

    @Inject(method = "createTag", at = @At("RETURN"))
    private void roe$writeCheckpointSaveBatch(UUID singleplayer, CallbackInfoReturnable<CompoundTag> cir) {
        CheckpointRestart.writeSaveBatch((WorldData) (Object) this, cir.getReturnValue());
    }

    @Override
    public String roe$loadedCheckpointSaveBatch() {
        return roe$loadedSaveBatch;
    }
}
