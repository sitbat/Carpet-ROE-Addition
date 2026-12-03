package dev.roe.carpet.addition.checkpoint.storage;

import java.lang.reflect.Field;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Detaches the extra NBT field populated by the reviewed Fabric chunk serializer. */
final class FixedFabricAttachmentCut {
    private static final String ID = "fabric-data-attachment-api-v1";
    private static final String VERSION = "2.2.34+99fb1a765d";
    private static final String FABRIC_API = "fabric-api";
    private static final String FABRIC_SHA256 = "2612a078a5daa06d9a14cabad40fe66de36b8cb22ee8cdf346d5d9894478c392";

    private FixedFabricAttachmentCut() {}

    static boolean verifiedDistribution() {
        var loader = FabricLoader.getInstance();
        var attachment = loader.getModContainer(ID).orElse(null);
        if (attachment == null) {
            return true;
        }
        var origin = attachment.getOrigin();
        return VERSION.equals(attachment.getMetadata().getVersion().getFriendlyString())
                && origin.getKind() == ModOrigin.Kind.NESTED
                && FABRIC_API.equals(origin.getParentModId())
                && ("META-INF/jars/" + ID + "-" + VERSION + ".jar").equals(origin.getParentSubLocation())
                && loader.getModContainer(FABRIC_API)
                .map(mod -> FixedC2meDistribution.verifyJar(mod, FABRIC_SHA256)).orElse(false);
    }

    static void detach(SerializableChunkData snapshot, long deadline) {
        if (!FabricLoader.getInstance().isModLoaded(ID)) {
            return;
        }
        Field field = Access.FIELD;
        if (field == null) {
            throw new IllegalStateException("The attested Fabric chunk attachment field is unavailable");
        }
        try {
            var encoded = (CompoundTag) field.get(snapshot);
            if (encoded != null) {
                NativeCutDeadline.require(deadline, "C2ME detached Fabric chunk attachments");
                field.set(snapshot, encoded.copy());
                NativeCutDeadline.require(deadline, "C2ME detached Fabric chunk attachments");
            }
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Unable to detach Fabric chunk attachments", error);
        }
    }

    private static final class Access {
        private static final Field FIELD = bind();

        private static Field bind() {
            try {
                var field = SerializableChunkData.class.getDeclaredField("attachmentNbtData");
                return field.getType() == CompoundTag.class && field.trySetAccessible() ? field : null;
            } catch (NoSuchFieldException error) {
                return null;
            }
        }
    }
}
