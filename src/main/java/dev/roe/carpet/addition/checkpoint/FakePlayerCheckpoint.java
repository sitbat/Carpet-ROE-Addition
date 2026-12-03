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
        Runnable check = () -> {};
        captureBlockers(checkpointPlayers(server, check), report, check, GcaResidencyCheckpoint::requireEnabled);
    }

    private static void captureBlockers(List<EntityPlayerMPFake> players, Consumer<IllegalStateException> report,
                                        Runnable check, Runnable requireResidency) {
        if (players.isEmpty()) {
            return;
        }
        check.run();
        try {
            requireResidency.run();
        } catch (IllegalStateException blocker) {
            check.run();
            List<String> playerNames = new ArrayList<>(players.size());
            for (EntityPlayerMPFake player : players) {
                check.run();
                playerNames.add(player.getPlainTextName());
            }
            String names = String.join(", ", playerNames);
            String diagnostic = blocker.getMessage() + " Online fake players: " + names + ".";
            if (blocker instanceof CheckpointBlocker known) {
                report.accept(new CheckpointBlocker(diagnostic, "假人 " + names + "：" + known.chatMessage(),
                        CheckpointBlocker.forStop(blocker)));
            } else {
                report.accept(new IllegalStateException(diagnostic, blocker));
            }
        }
        for (EntityPlayerMPFake player : players) {
            check.run();
            if (player.isSleeping()) {
                report.accept(unsupported(player, "sleeping", "Wake the fake player.", "正在睡觉。请先唤醒。"));
            }
            if (player.containerMenu != player.inventoryMenu) {
                report.accept(unsupported(player, "viewing a container", "Close the fake player's container.",
                        "打开了容器。请先关闭容器。"));
            }
            if (player.fishing != null) {
                report.accept(unsupported(player, "a fishing hook is cast", "Reel in the fishing hook.",
                        "仍有钓鱼钩在外。请先收竿。"));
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
                        "Dismount and remove other passengers. A fake player can ride alone in a minecart.",
                        "当前乘坐关系无法续跑。请先下车并移开乘客。假人可单独乘坐矿车。"));
            }
            try {
                CheckpointRandomState.checkCanCapture(player.getRandom(), player.getPlainTextName());
            } catch (IllegalStateException blocker) {
                report.accept(blocker);
            }
        }
    }

    public static ListTag capture(MinecraftServer server) {
        return capture(server, () -> {});
    }

    static ListTag capture(MinecraftServer server, Runnable check) {
        return capture(server, check, GcaResidencyCheckpoint::requireEnabled);
    }

    static ListTag captureNative(MinecraftServer server, Runnable check) {
        return capture(server, check, () -> GcaResidencyCheckpoint.requireNativeEnabled(server));
    }

    private static ListTag capture(MinecraftServer server, Runnable check, Runnable requireResidency) {
        check.run();
        List<EntityPlayerMPFake> players = checkpointPlayers(server, check);
        captureBlockers(players, blocker -> {
            throw blocker;
        }, check, requireResidency);
        ListTag result = new ListTag();
        for (EntityPlayerMPFake player : players) {
            check.run();
            CompoundTag snapshot = captureMotion(player);
            snapshot.store("uuid", UUIDUtil.CODEC, player.getUUID());
            snapshot.putString("name", player.getPlainTextName());
            snapshot.putString("dimension", player.level().dimension().identifier().toString());
            snapshot.store("pose", Pose.CODEC, player.getPose());
            snapshot.putInt("selected_slot", player.getInventory().getSelectedSlot());
            snapshot.putString("game_mode", player.gameMode.getGameModeForPlayer().name());
            var ops = player.registryAccess().createSerializationContext(NbtOps.INSTANCE);
            snapshot.store("main_hand", ItemStack.OPTIONAL_CODEC, ops, player.getMainHandItem());
            check.run();
            snapshot.store("off_hand", ItemStack.OPTIONAL_CODEC, ops, player.getOffhandItem());
            check.run();
            snapshot.putFloat("head_yaw", player.getYHeadRot());
            snapshot.putFloat("body_yaw", player.yBodyRot);
            snapshot.put("actions", actionPack(player).roe$captureActions());
            check.run();
            snapshot.put("item_state", FakePlayerItemState.capture(player));
            check.run();
            snapshot.put("mining", ((MiningState) player.gameMode).roe$captureMining());
            snapshot.put("actor_random", CheckpointRandomState.capture(player.getRandom(), player.getPlainTextName()));
            GcaFakePlayerCheckpoint.capture(player, snapshot);
            check.run();
            OrgFakePlayerCheckpoint.capture(player, snapshot);
            check.run();
            Entity vehicle = player.getVehicle();
            if (vehicle != null) {
                CompoundTag mount = captureMotion(vehicle);
                mount.store("uuid", UUIDUtil.CODEC, vehicle.getUUID());
                mount.putString("type", BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString());
                snapshot.put("vehicle", mount);
            }
            result.add(snapshot);
        }
        check.run();
        return result;
    }

    static List<CheckpointWait> restore(MinecraftServer server, ListTag snapshot) {
        List<CheckpointWait> unresolved = new ArrayList<>();
        List<Runnable> updates = new ArrayList<>();
        HashSet<UUID> seen = new HashSet<>();
        for (Tag tag : snapshot) {
            if (!(tag instanceof CompoundTag entry)) {
                unresolved.add(new CheckpointWait("invalid fake player entry", "检查点中的假人记录有误。请查看服务端日志。"));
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
                String detail = CheckpointBlocker.chatMessage(exception);
                unresolved.add(new CheckpointWait(name + ": " + exception.getMessage(),
                        "假人 " + entry.getStringOr("name", "（未知）") + "："
                                + (detail == null ? "暂不能恢复。请查看服务端日志。" : detail)));
            }
        }
        if (unresolved.isEmpty()) {
            for (Runnable update : updates) {
                try {
                    update.run();
                } catch (IllegalStateException exception) {
                    String detail = CheckpointBlocker.chatMessage(exception);
                    unresolved.add(new CheckpointWait(exception.getMessage(),
                            detail == null ? "有假人暂不能恢复。请查看服务端日志。" : detail));
                }
            }
        }
        return unresolved;
    }

    private static Runnable preparePlayer(MinecraftServer server, UUID id, CompoundTag entry) {
        if (!(server.getPlayerList().getPlayer(id) instanceof EntityPlayerMPFake player)
                || RealPlayerSessions.isManaged(player)
                || !player.getPlainTextName().equals(entry.getStringOr("name", ""))) {
            throw new CheckpointBlocker("matching resident fake player is not ready",
                    "对应的驻留假人尚未上线。若持续等待，请检查 GCA 和开服设置 fakePlayerResident。");
        }
        if (!player.level().dimension().identifier().toString().equals(entry.getStringOr("dimension", ""))
                || !player.level().areEntitiesActuallyLoadedAndTicking(player.chunkPosition())) {
            throw new CheckpointBlocker("resident fake player's dimension or entity-ticking chunk is not ready",
                    "维度 " + entry.getStringOr("dimension", "（未知）") + " 或假人所在区块尚未就绪。"
                            + "当前维度 " + player.level().dimension().identifier() + "，区块 " + player.chunkPosition());
        }
        Motion playerMotion = Motion.read(entry);
        if (!playerMotion.matchesPosition(player)) {
            throw new CheckpointBlocker("resident fake player is not at the checkpoint position",
                    "位置与检查点不符。请检查同一次停服的假人驻留存档。");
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
            throw new CheckpointBlocker("resident fake player's held items or game mode differ from the checkpoint",
                    "手持物品或游戏模式与检查点不符。请检查同一次停服的假人存档。");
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
                throw new CheckpointBlocker("resident fake player has an unexpected vehicle",
                        "当前乘坐关系与检查点不符。请检查同一次停服的假人存档。");
            }
            return () -> {};
        }
        CompoundTag saved = entry.getCompound("vehicle").orElseThrow();
        UUID id = saved.read("uuid", UUIDUtil.CODEC).orElseThrow();
        if (!(player.level().getEntity(id) instanceof AbstractMinecart vehicle)
                || !BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString().equals(saved.getStringOr("type", ""))
                || !player.level().areEntitiesActuallyLoadedAndTicking(vehicle.chunkPosition())) {
            throw new CheckpointBlocker("checkpoint minecart " + id + " is not ready",
                    "矿车尚未就绪。UUID " + id);
        }
        Motion motion = Motion.read(saved);
        if (!motion.matchesPosition(vehicle) || vehicle.isPassenger()
                || (player.getVehicle() != null && player.getVehicle() != vehicle)
                || vehicle.getPassengers().stream().anyMatch(passenger -> passenger != player)) {
            throw new CheckpointBlocker("checkpoint minecart is at a different position or occupied",
                    "矿车位置与检查点不符，或矿车已被占用。UUID " + id);
        }
        return () -> {
            if (player.getVehicle() != vehicle && !player.startRiding(vehicle, true, false)) {
                throw new CheckpointBlocker("Could not reattach " + player.getPlainTextName() + " to the checkpoint minecart.",
                        "无法让假人 " + player.getPlainTextName() + " 重新坐上矿车。UUID " + id);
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

    private static CheckpointBlocker unsupported(ServerPlayer player, String reason, String remedy, String chatMessage) {
        String name = player.getPlainTextName();
        return new CheckpointBlocker("Cannot checkpoint " + name + " while " + reason + ". " + remedy,
                "假人 " + name + " " + chatMessage);
    }

    public static void validateMiningTarget(ServerLevel level, BlockPos pos, CompoundTag block) {
        if (pos == null) {
            throw new CheckpointBlocker("Checkpoint has no position for an active mining target",
                    "检查点缺少挖掘目标坐标。请检查保存时的完整世界存档。");
        }
        ChunkPos chunk = ChunkPos.unpack(ChunkPos.pack(pos));
        if (level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null) {
            throw new CheckpointBlocker("Mining target chunk is not ready at " + pos.toShortString(),
                    "维度 " + level.dimension().identifier() + " 的挖掘目标区块 " + chunk + " 尚未就绪。坐标 " + pos.toShortString());
        }
        if (!block.equals(NbtUtils.writeBlockState(level.getBlockState(pos)))) {
            throw new CheckpointBlocker("Mining target block differs at " + pos.toShortString(),
                    "维度 " + level.dimension().identifier() + " 的挖掘目标方块与检查点不符。坐标 " + pos.toShortString());
        }
    }

    private static List<EntityPlayerMPFake> checkpointPlayers(MinecraftServer server, Runnable check) {
        List<EntityPlayerMPFake> players = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            check.run();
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
