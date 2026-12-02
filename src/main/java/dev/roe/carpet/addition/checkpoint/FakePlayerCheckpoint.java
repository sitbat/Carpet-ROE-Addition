package dev.roe.carpet.addition.checkpoint;

import carpet.fakes.ServerPlayerInterface;
import carpet.patches.EntityPlayerMPFake;
import dev.roe.carpet.addition.realplayer.RealPlayerSessions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

public final class FakePlayerCheckpoint {
    private FakePlayerCheckpoint() {}

    public interface ActionPackState {
        CompoundTag roe$captureActions();

        Runnable roe$prepareActions(CompoundTag snapshot);
    }

    public interface MiningState {
        CompoundTag roe$captureMining();

        Runnable roe$prepareMining(CompoundTag snapshot);
    }

    public static void checkCanCapture(MinecraftServer server) {
        captureBlockers(server, blocker -> {
            throw blocker;
        });
    }

    static void captureBlockers(MinecraftServer server, Consumer<IllegalStateException> report) {
        List<EntityPlayerMPFake> players = checkpointPlayers(server);
        if (players.isEmpty()) {
            return;
        }
        try {
            GcaResidencyCheckpoint.requireEnabled();
        } catch (IllegalStateException blocker) {
            var names = players.stream().map(ServerPlayer::getPlainTextName).toList();
            report.accept(new IllegalStateException(blocker.getMessage() + " Online fake players: "
                    + String.join(", ", names) + ".", blocker));
        }
        for (EntityPlayerMPFake player : players) {
            if (player.isSleeping()) {
                report.accept(unsupported(player, "sleeping", "Wake the fake player."));
            }
            if (player.containerMenu != player.inventoryMenu) {
                report.accept(unsupported(player, "viewing a container", "Close the fake player's container."));
            }
            if (player.fishing != null) {
                report.accept(unsupported(player, "a fishing hook is cast", "Reel in the fishing hook."));
            }
            try {
                OrgFakePlayerCheckpoint.checkCanCapture(player);
            } catch (IllegalStateException blocker) {
                report.accept(blocker);
            }
            Entity vehicle = player.getVehicle();
            if (player.isVehicle() || (vehicle != null && (!(vehicle instanceof AbstractMinecart)
                    || vehicle.isPassenger() || vehicle.getPassengers().size() != 1))) {
                report.accept(unsupported(player, "riding or carrying an unsupported passenger arrangement",
                        "Dismount and remove other passengers. A fake player can ride alone in a minecart."));
            }
            try {
                CheckpointRandomState.checkCanCapture(player.getRandom(), player.getPlainTextName());
            } catch (IllegalStateException blocker) {
                report.accept(blocker);
            }
        }
    }

    public static ListTag capture(MinecraftServer server) {
        checkCanCapture(server);
        ListTag result = new ListTag();
        for (EntityPlayerMPFake player : checkpointPlayers(server)) {
            CompoundTag snapshot = captureMotion(player);
            snapshot.store("uuid", UUIDUtil.CODEC, player.getUUID());
            snapshot.putString("name", player.getPlainTextName());
            snapshot.putString("dimension", player.level().dimension().identifier().toString());
            snapshot.store("pose", Pose.CODEC, player.getPose());
            snapshot.putInt("selected_slot", player.getInventory().getSelectedSlot());
            snapshot.putString("game_mode", player.gameMode.getGameModeForPlayer().name());
            var ops = player.registryAccess().createSerializationContext(NbtOps.INSTANCE);
            snapshot.store("main_hand", ItemStack.OPTIONAL_CODEC, ops, player.getMainHandItem());
            snapshot.store("off_hand", ItemStack.OPTIONAL_CODEC, ops, player.getOffhandItem());
            snapshot.putFloat("head_yaw", player.getYHeadRot());
            snapshot.putFloat("body_yaw", player.yBodyRot);
            snapshot.put("actions", actionPack(player).roe$captureActions());
            snapshot.put("item_state", FakePlayerItemState.capture(player));
            snapshot.put("mining", ((MiningState) player.gameMode).roe$captureMining());
            snapshot.put("actor_random", CheckpointRandomState.capture(player.getRandom(), player.getPlainTextName()));
            GcaFakePlayerCheckpoint.capture(player, snapshot);
            OrgFakePlayerCheckpoint.capture(player, snapshot);
            Entity vehicle = player.getVehicle();
            if (vehicle != null) {
                CompoundTag mount = captureMotion(vehicle);
                mount.store("uuid", UUIDUtil.CODEC, vehicle.getUUID());
                mount.putString("type", BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString());
                snapshot.put("vehicle", mount);
            }
            result.add(snapshot);
        }
        return result;
    }

    public static List<String> restore(MinecraftServer server, ListTag snapshot) {
        List<String> unresolved = new ArrayList<>();
        List<Runnable> updates = new ArrayList<>();
        HashSet<UUID> seen = new HashSet<>();
        for (Tag tag : snapshot) {
            if (!(tag instanceof CompoundTag entry)) {
                unresolved.add("invalid fake player entry");
                continue;
            }
            String name = entry.getStringOr("name", "unknown fake player");
            try {
                UUID id = entry.read("uuid", UUIDUtil.CODEC).orElseThrow();
                if (!seen.add(id)) {
                    throw new IllegalArgumentException("duplicate player UUID");
                }
                updates.add(preparePlayer(server, id, entry));
            } catch (RuntimeException exception) {
                unresolved.add(name + ": " + exception.getMessage());
            }
        }
        if (unresolved.isEmpty()) {
            for (Runnable update : updates) {
                try {
                    update.run();
                } catch (IllegalStateException exception) {
                    unresolved.add(exception.getMessage());
                }
            }
        }
        return unresolved;
    }

    private static Runnable preparePlayer(MinecraftServer server, UUID id, CompoundTag entry) {
        if (!(server.getPlayerList().getPlayer(id) instanceof EntityPlayerMPFake player)
                || RealPlayerSessions.isManaged(player)
                || !player.getPlainTextName().equals(entry.getStringOr("name", ""))) {
            throw new IllegalStateException("matching resident fake player is not ready");
        }
        if (!player.level().dimension().identifier().toString().equals(entry.getStringOr("dimension", ""))
                || !player.level().areEntitiesActuallyLoadedAndTicking(player.chunkPosition())) {
            throw new IllegalStateException("resident fake player's dimension or entity-ticking chunk is not ready");
        }
        Motion playerMotion = Motion.read(entry);
        if (!playerMotion.matchesPosition(player)) {
            throw new IllegalStateException("resident fake player is not at the checkpoint position");
        }
        Pose pose = entry.read("pose", Pose.CODEC).orElseThrow();
        int selectedSlot = entry.getInt("selected_slot").orElseThrow();
        if (selectedSlot < 0 || selectedSlot > 8) {
            throw new IllegalArgumentException("invalid selected hotbar slot");
        }
        var ops = player.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        ItemStack mainHand = entry.read("main_hand", ItemStack.OPTIONAL_CODEC, ops).orElseThrow();
        ItemStack offHand = entry.read("off_hand", ItemStack.OPTIONAL_CODEC, ops).orElseThrow();
        if (!player.gameMode.getGameModeForPlayer().name().equals(entry.getStringOr("game_mode", ""))
                || !ItemStack.matches(mainHand, player.getInventory().getItem(selectedSlot))
                || !ItemStack.matches(offHand, player.getOffhandItem())) {
            throw new IllegalStateException("resident fake player's held items or game mode differ from the checkpoint");
        }
        float headYaw = entry.getFloat("head_yaw").orElseThrow();
        float bodyYaw = entry.getFloat("body_yaw").orElseThrow();
        Runnable restoreActions = actionPack(player).roe$prepareActions(entry.getCompound("actions").orElseThrow());
        Runnable restoreVehicle = prepareVehicle(player, entry);
        Runnable restoreItems = entry.getCompound("item_state").map(state -> FakePlayerItemState.prepare(player, state)).orElse(() -> {});
        Runnable restoreMining = entry.getCompound("mining").map(((MiningState) player.gameMode)::roe$prepareMining).orElse(() -> {});
        Runnable restoreRandom = entry.getCompound("actor_random")
                .map(state -> CheckpointRandomState.prepare(player.getRandom(), state, player.getPlainTextName())).orElse(() -> {});
        Runnable restoreGca = GcaFakePlayerCheckpoint.prepare(player, entry);
        Runnable restoreOrg = OrgFakePlayerCheckpoint.prepare(player, entry);
        return () -> {
            restoreVehicle.run();
            player.setPose(pose);
            player.getInventory().setSelectedSlot(selectedSlot);
            playerMotion.apply(player);
            player.setYHeadRot(headYaw);
            player.setYBodyRot(bodyYaw);
            restoreItems.run();
            restoreMining.run();
            restoreActions.run();
            restoreGca.run();
            restoreOrg.run();
            restoreRandom.run();
        };
    }

    private static Runnable prepareVehicle(EntityPlayerMPFake player, CompoundTag entry) {
        if (!entry.contains("vehicle")) {
            if (player.isPassenger()) {
                throw new IllegalStateException("resident fake player has an unexpected vehicle");
            }
            return () -> {};
        }
        CompoundTag saved = entry.getCompound("vehicle").orElseThrow();
        UUID id = saved.read("uuid", UUIDUtil.CODEC).orElseThrow();
        if (!(player.level().getEntity(id) instanceof AbstractMinecart vehicle)
                || !BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString().equals(saved.getStringOr("type", ""))
                || !player.level().areEntitiesActuallyLoadedAndTicking(vehicle.chunkPosition())) {
            throw new IllegalStateException("checkpoint minecart " + id + " is not ready");
        }
        Motion motion = Motion.read(saved);
        if (!motion.matchesPosition(vehicle) || vehicle.isPassenger()
                || (player.getVehicle() != null && player.getVehicle() != vehicle)
                || vehicle.getPassengers().stream().anyMatch(passenger -> passenger != player)) {
            throw new IllegalStateException("checkpoint minecart is at a different position or occupied");
        }
        return () -> {
            if (player.getVehicle() != vehicle && !player.startRiding(vehicle, true, false)) {
                throw new IllegalStateException("Could not reattach " + player.getPlainTextName() + " to the checkpoint minecart.");
            }
            motion.apply(vehicle);
        };
    }

    private static CompoundTag captureMotion(Entity entity) {
        CompoundTag tag = new CompoundTag();
        tag.putDouble("x", entity.getX());
        tag.putDouble("y", entity.getY());
        tag.putDouble("z", entity.getZ());
        Vec3 velocity = entity.getDeltaMovement();
        tag.putDouble("vx", velocity.x);
        tag.putDouble("vy", velocity.y);
        tag.putDouble("vz", velocity.z);
        tag.putFloat("yaw", entity.getYRot());
        tag.putFloat("pitch", entity.getXRot());
        tag.putBoolean("on_ground", entity.onGround());
        return tag;
    }

    private static IllegalStateException unsupported(ServerPlayer player, String reason, String remedy) {
        return new IllegalStateException("Cannot checkpoint " + player.getPlainTextName() + " while " + reason + ". " + remedy);
    }

    public static void validateMiningTarget(ServerLevel level, BlockPos pos, CompoundTag block) {
        if (pos == null) {
            throw new IllegalStateException("Checkpoint has no position for an active mining target");
        }
        ChunkPos chunk = ChunkPos.unpack(ChunkPos.pack(pos));
        if (level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null) {
            throw new IllegalStateException("Mining target chunk is not ready at " + pos.toShortString());
        }
        if (!block.equals(NbtUtils.writeBlockState(level.getBlockState(pos)))) {
            throw new IllegalStateException("Mining target block differs at " + pos.toShortString());
        }
    }

    private static List<EntityPlayerMPFake> checkpointPlayers(MinecraftServer server) {
        List<EntityPlayerMPFake> players = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof EntityPlayerMPFake fake && !RealPlayerSessions.isManaged(fake)) {
                players.add(fake);
            }
        }
        return players;
    }

    private static ActionPackState actionPack(EntityPlayerMPFake player) {
        return (ActionPackState) ((ServerPlayerInterface) player).getActionPack();
    }

    private record Motion(Vec3 position, Vec3 velocity, float yaw, float pitch, boolean onGround) {
        private static Motion read(CompoundTag tag) {
            return new Motion(new Vec3(tag.getDouble("x").orElseThrow(), tag.getDouble("y").orElseThrow(),
                    tag.getDouble("z").orElseThrow()), new Vec3(tag.getDouble("vx").orElseThrow(),
                    tag.getDouble("vy").orElseThrow(), tag.getDouble("vz").orElseThrow()),
                    tag.getFloat("yaw").orElseThrow(), tag.getFloat("pitch").orElseThrow(), tag.getBooleanOr("on_ground", false));
        }

        private boolean matchesPosition(Entity entity) {
            return entity.position().distanceToSqr(position) < 1.0E-10;
        }

        private void apply(Entity entity) {
            entity.setYRot(yaw);
            entity.setXRot(pitch);
            entity.setDeltaMovement(velocity);
            entity.setOnGround(onGround);
        }
    }
}
