package dev.roe.carpet.addition.checkpoint;

import carpet.patches.EntityPlayerMPFake;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;

public final class OrgFakePlayerCheckpoint {
    private static final String MOD = "carpet-org-addition";
    private static final String ORG = "boat.carpetorgaddition.periodic.";
    private static final String ACTIONS = ORG + "fakeplayer.action.";
    private static final String SNAPSHOT = "org_action";
    private static final String CATEGORIZE = "categorize";
    private static Bridge bridge;

    private OrgFakePlayerCheckpoint() {}

    public static void checkCanCapture(EntityPlayerMPFake player) {
        if (isInstalled()) {
            try {
                requireSupportedAction(player, bridge());
            } catch (ReflectiveOperationException | IllegalArgumentException | ClassCastException | LinkageError exception) {
                throw inaccessible(player, exception);
            }
        }
    }

    public static void capture(EntityPlayerMPFake player, CompoundTag snapshot) {
        if (!isInstalled()) {
            return;
        }
        try {
            Bridge org = bridge();
            if (!requireSupportedAction(player, org)) {
                return;
            }
            Object original = org.fromPlayer().newInstance(player);
            JsonObject json = org.serialize(original);
            Object decoded = org.decode(json);
            if (!original.equals(decoded)) {
                throw new IllegalStateException("ORG item sorting configuration cannot be restored for "
                        + player.getPlainTextName() + ".");
            }
            snapshot.putString(SNAPSHOT, json.toString());
        } catch (ReflectiveOperationException | LinkageError exception) {
            throw inaccessible(player, exception);
        }
    }

    public static Runnable prepare(EntityPlayerMPFake player, CompoundTag snapshot) {
        if (!snapshot.contains(SNAPSHOT) && !isInstalled()) {
            return () -> {};
        }
        if (!isInstalled()) {
            throw new IllegalStateException("ORG is required to restore the action for " + player.getPlainTextName() + ".");
        }
        try {
            Bridge org = bridge();
            boolean stopped = org.isStopped(org.getAction(player));
            if (!snapshot.contains(SNAPSHOT)) {
                if (!stopped) {
                    throw unexpectedAction(player);
                }
                // A missing field represents ordinary inactive actors and older checkpoint files.
                return () -> {};
            }
            requireVersion(player);
            JsonObject json = JsonParser.parseString(snapshot.getString(SNAPSHOT).orElseThrow()).getAsJsonObject();
            Object decoded = org.decode(json);
            if (!stopped) {
                if (!org.fromPlayer().newInstance(player).equals(decoded)) {
                    throw unexpectedAction(player);
                }
                return () -> {};
            }
            return () -> {
                try {
                    org.startAction().invoke(decoded, player);
                } catch (ReflectiveOperationException | LinkageError exception) {
                    throw inaccessible(player, exception);
                }
            };
        } catch (ReflectiveOperationException | LinkageError exception) {
            throw inaccessible(player, exception);
        }
    }

    private static boolean requireSupportedAction(EntityPlayerMPFake player, Bridge org)
            throws ReflectiveOperationException {
        Object action = org.getAction(player);
        if (org.isStopped(action)) {
            return false;
        }
        if (!action.getClass().getName().equals(ACTIONS + "ItemCategorizeAction")) {
            String name = player.getPlainTextName();
            String actionName = action.getClass().getSimpleName();
            throw new CheckpointBlocker("Cannot checkpoint " + name + " while ORG action " + actionName
                    + " is running. Stop that ORG action.",
                    "假人 " + name + " 的 ORG 动作无法续跑。请先停止该动作。");
        }
        requireVersion(player);
        return true;
    }

    private static void requireVersion(EntityPlayerMPFake player) {
        String version = FabricLoader.getInstance().getModContainer(MOD).orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
        if (!version.equals("1.46.0")) {
            String name = player.getPlainTextName();
            throw new CheckpointBlocker("Cannot checkpoint " + name + " with ORG " + version
                    + " while an ORG action is active. Stop that ORG action.",
                    "ORG " + version + " 无法续跑假人 " + name + " 的动作。请先停止该动作。");
        }
    }

    private static boolean isInstalled() {
        return FabricLoader.getInstance().isModLoaded(MOD);
    }

    private static IllegalStateException unexpectedAction(EntityPlayerMPFake player) {
        return new IllegalStateException("An unexpected ORG action is active for " + player.getPlainTextName() + ".");
    }

    private static IllegalStateException inaccessible(EntityPlayerMPFake player, Throwable cause) {
        String name = player.getPlainTextName();
        return new CheckpointBlocker("Could not access the ORG action for " + name
                + ". Check the installed ORG version or log out the fake player.",
                "无法读取假人 " + name + " 的 ORG 动作。请检查 ORG 版本或让假人下线。", cause);
    }

    private static Bridge bridge() throws ReflectiveOperationException {
        if (bridge == null) {
            Class<?> access = Class.forName(ORG + "PeriodicTaskManagerInterface");
            Class<?> coordinator = Class.forName(ORG + "FakePlayerComponentCoordinator");
            Class<?> manager = Class.forName(ACTIONS + "FakePlayerActionManager");
            Class<?> action = Class.forName(ACTIONS + "AbstractPlayerAction");
            Class<?> serializer = Class.forName(ACTIONS + "FakePlayerActionSerializer");
            bridge = new Bridge(access.getMethod("carpet_Org_Addition$getPlayerPeriodicTaskManager"),
                    coordinator.getMethod("getFakePlayerActionManager"), manager.getMethod("getAction"),
                    action.getMethod("isStop"), serializer.getConstructor(EntityPlayerMPFake.class),
                    serializer.getConstructor(JsonObject.class), serializer.getMethod("toJson"),
                    serializer.getMethod("startAction", EntityPlayerMPFake.class));
        }
        return bridge;
    }

    private record Bridge(Method coordinator, Method manager, Method action, Method stopped,
                          Constructor<?> fromPlayer, Constructor<?> fromJson, Method toJson, Method startAction) {
        private Object getAction(EntityPlayerMPFake player) throws ReflectiveOperationException {
            // ORG's of(player) would initialize the coordinator. Inspect the existing value instead.
            Object existing = coordinator.invoke(player);
            return existing == null ? null : action.invoke(manager.invoke(existing));
        }

        private boolean isStopped(Object current) throws ReflectiveOperationException {
            return current == null || (Boolean) stopped.invoke(current);
        }

        private JsonObject serialize(Object serializer) throws ReflectiveOperationException {
            return (JsonObject) toJson.invoke(serializer);
        }

        private Object decode(JsonObject json) throws ReflectiveOperationException {
            if (json.size() != 1 || !json.has(CATEGORIZE)) {
                throw new IllegalStateException("Unsupported ORG checkpoint action.");
            }
            Object decoded = fromJson.newInstance(json);
            if (!json.equals(serialize(decoded))) {
                throw new IllegalStateException("Invalid ORG item sorting configuration in checkpoint.");
            }
            return decoded;
        }
    }
}
