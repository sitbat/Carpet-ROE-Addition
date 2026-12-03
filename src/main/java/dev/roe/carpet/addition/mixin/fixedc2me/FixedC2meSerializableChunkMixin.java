package dev.roe.carpet.addition.mixin.fixedc2me;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meTerrain;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(SerializableChunkData.class)
abstract class FixedC2meSerializableChunkMixin implements FixedC2meTerrain.BoundSnapshot {
    @Unique private FixedC2meTerrain.Version roe$terrainVersion;

    @Override
    public FixedC2meTerrain.Version roe$getTerrainVersion() {
        return roe$terrainVersion;
    }

    @Override
    public void roe$setTerrainVersion(FixedC2meTerrain.Version version) {
        roe$terrainVersion = version;
    }
}
