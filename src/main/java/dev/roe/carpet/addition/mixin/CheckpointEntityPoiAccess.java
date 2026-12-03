package dev.roe.carpet.addition.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Optional;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

public interface CheckpointEntityPoiAccess {
    @Mixin(ServerLevel.class)
    interface Level {
        @Accessor("entityManager")
        PersistentEntitySectionManager<Entity> roe$entityManager();
    }

    @Mixin(PersistentEntitySectionManager.class)
    interface Manager<T extends EntityAccess> {
        @Accessor("sectionStorage")
        EntitySectionStorage<T> roe$sections();

        @Accessor("chunkLoadStatuses")
        Long2ObjectMap<?> roe$entityLoadStatuses();

        @Invoker("getAllChunksToSave")
        LongSet roe$allEntitySaveKeys();
    }

    @Mixin(SectionStorage.class)
    interface Poi {
        @Accessor("loadedChunks")
        LongSet roe$loadedChunks();

        @Accessor("dirtyChunks")
        LongLinkedOpenHashSet roe$dirtyChunks();

        @Accessor("storage")
        Long2ObjectMap<Optional<PoiSection>> roe$poiSections();
    }
}
