package dev.roe.carpet.addition.checkpoint;

import carpet.CarpetServer;
import carpet.api.settings.CarpetRule;
import carpet.api.settings.SettingsManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

public final class GcaResidencyCheckpoint {
    private static final String RULE = "fakePlayerResident";
    private static final Path RESIDENTS = Path.of("serverconfig", "guglecarpetaddition", "residents.json");
    private static final double POSITION_TOLERANCE_SQUARED = 1.0E-10;

    private GcaResidencyCheckpoint() {}

    public static void requireEnabled() {
        SettingsManager settings = CarpetServer.settingsManager;
        CarpetRule<?> rule = settings.getCarpetRule(RULE);
        if (!FabricLoader.getInstance().isModLoaded("gca") || rule == null) {
            throw new IllegalStateException("Install compatible GCA and persist fakePlayerResident, or log out the "
                    + "online fake players before checkpointing.");
        }
        if (!Boolean.TRUE.equals(rule.value())) {
            throw new IllegalStateException("Enable GCA fakePlayerResident with /carpet setDefault fakePlayerResident true "
                    + "before checkpointing online fake players.");
        }
        Object saved;
        try {
            saved = readStartupRules(settings).get(RULE);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            throw new IllegalStateException("Could not verify the persisted GCA fakePlayerResident rule. "
                    + "Check the world's Carpet configuration.", exception);
        }
        boolean enabledAtStartup = switch (saved) {
            case String value when value.equals("true") -> true;
            case String value when value.equals("false") -> false;
            case null, default -> Boolean.TRUE.equals(rule.defaultValue());
        };
        if (!enabledAtStartup) {
            throw new IllegalStateException("Persist GCA fakePlayerResident with /carpet setDefault fakePlayerResident true "
                    + "before checkpointing online fake players.");
        }
    }

    static void verifySavedResidents(MinecraftServer server, ListTag actors) throws IOException {
        if (actors.isEmpty()) {
            return;
        }
        // GCA's native save logs some I/O errors without failing Minecraft's saveEverything call.
        JsonObject residents;
        Path path = server.getWorldPath(LevelResource.ROOT).resolve(RESIDENTS);
        try (var reader = Files.newBufferedReader(path)) {
            residents = JsonParser.parseReader(reader).getAsJsonObject();
        } catch (IOException | RuntimeException exception) {
            throw new IOException("Could not verify the saved GCA resident list", exception);
        }
        for (Tag entry : actors) {
            CompoundTag actor = (CompoundTag) entry;
            String name = actor.getString("name").orElseThrow();
            try {
                JsonObject resident = residents.getAsJsonObject(name);
                if (resident != null && name.equals(resident.get("name").getAsString())
                        && actor.getString("dimension").orElseThrow().equals(resident.get("dimension").getAsString())
                        && actor.getString("game_mode").orElseThrow().toLowerCase(Locale.ROOT).equals(resident.get("mode").getAsString())
                        && matchesPosition(actor, resident.getAsJsonArray("pos"))) {
                    continue;
                }
            } catch (RuntimeException exception) {
                throw new IOException("Could not verify the saved GCA resident " + name, exception);
            }
            throw new IOException("Saved GCA resident does not match the checkpoint: " + name);
        }
    }

    private static boolean matchesPosition(CompoundTag actor, JsonArray position) {
        if (position == null || position.size() != 3) {
            return false;
        }
        double dx = position.get(0).getAsDouble() - actor.getDouble("x").orElseThrow();
        double dy = position.get(1).getAsDouble() - actor.getDouble("y").orElseThrow();
        double dz = position.get(2).getAsDouble() - actor.getDouble("z").orElseThrow();
        return dx * dx + dy * dy + dz * dz < POSITION_TOLERANCE_SQUARED;
    }

    private static Map<?, ?> readStartupRules(SettingsManager settings) throws ReflectiveOperationException {
        // Reuse Carpet's world path, comment handling, and duplicate precedence without reloading live rules.
        Method path = SettingsManager.class.getDeclaredMethod("getFile");
        Method read = SettingsManager.class.getDeclaredMethod("readSettingsFromConf", Path.class);
        Method rules = read.getReturnType().getDeclaredMethod("ruleMap");
        path.setAccessible(true);
        read.setAccessible(true);
        rules.setAccessible(true);
        return (Map<?, ?>) rules.invoke(read.invoke(settings, path.invoke(settings)));
    }
}
