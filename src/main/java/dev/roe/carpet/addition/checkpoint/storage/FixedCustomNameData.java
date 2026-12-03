package dev.roe.carpet.addition.checkpoint.storage;

import com.mojang.serialization.Codec;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/** The three persistent name maps from the reviewed Eclipse CustomName distribution. */
final class FixedCustomNameData {
    static final String MOD_ID = "eclipsescustomname";
    static final Path LEGACY_FILE = Path.of("data", "eclipsescustomname.dat");
    private static final String DISTRIBUTION = "283589a57fcb32f245384ad80a034cc23cbc5677cdb3caf964762d0e64f01a6d";
    private static final String MANAGER = "xyz.eclipseisoffline.eclipsescustomname.PlayerNameManager";
    private static final int MAX_NAMES = 2048;

    private FixedCustomNameData() {}

    private static final class Distribution {
        static final boolean VERIFIED = FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(mod -> FixedC2meDistribution.verifyJar(mod, DISTRIBUTION)).orElse(false);
    }

    private record NameMap(String id, MethodHandle getter) {}

    private record Access(Class<?> manager, Codec<Object> codec, List<NameMap> fields) {
        @SuppressWarnings("unchecked")
        private static Access resolve() throws Throwable {
            Class<?> manager = Class.forName(MANAGER);
            var lookup = MethodHandles.privateLookupIn(manager, MethodHandles.lookup());
            var codec = (Codec<Object>) lookup.findStaticGetter(manager, "NAME_MAP_CODEC", Codec.class).invokeExact();
            var fields = List.of(
                    new NameMap("prefixes", lookup.findGetter(manager, "playerPrefixes", Map.class)),
                    new NameMap("nicknames", lookup.findGetter(manager, "playerNicknames", Map.class)),
                    new NameMap("suffixes", lookup.findGetter(manager, "playerSuffixes", Map.class)));
            return new Access(manager, codec, fields);
        }
    }

    private static final class Owner {
        static final Access ACCESS = resolve();

        private static Access resolve() {
            try {
                return Access.resolve();
            } catch (VirtualMachineError severe) {
                throw severe;
            } catch (Throwable unavailable) {
                org.slf4j.LoggerFactory.getLogger(FixedCustomNameData.class)
                        .warn("The pinned CustomName persistence owner could not be bound", unavailable);
                return null;
            }
        }
    }

    static boolean available() {
        return Distribution.VERIFIED && Owner.ACCESS != null;
    }

    static boolean owns(SavedDataType<?> type, boolean global) {
        return global && type.id().getNamespace().equals(MOD_ID)
                && type.id().getPath().equals("names") && available();
    }

    static CompoundTag capture(SavedData owner, RegistryOps<Tag> ops) throws IOException {
        var access = Owner.ACCESS;
        if (access == null || owner.getClass() != access.manager()) {
            throw new IOException("CustomName SavedData value does not match the reviewed owner");
        }
        var names = new CompoundTag();
        int remaining = MAX_NAMES;
        try {
            for (var field : access.fields()) {
                Object value = field.getter().invoke(owner);
                if (!(value instanceof Map<?, ?> entries) || entries.size() > remaining) {
                    throw new IOException("CustomName saved name count exceeds the capture capacity");
                }
                remaining -= entries.size();
                names.put(field.id(), access.codec().encodeStart(ops, value)
                        .getOrThrow(error -> new IOException("Could not encode CustomName " + field.id() + ": " + error)));
            }
        } catch (IOException failure) {
            throw failure;
        } catch (VirtualMachineError severe) {
            throw severe;
        } catch (Throwable failure) {
            throw new IOException("Could not access the reviewed CustomName maps", failure);
        }
        var file = NbtUtils.addCurrentDataVersion(new CompoundTag());
        file.put("data", names);
        return file;
    }
}
