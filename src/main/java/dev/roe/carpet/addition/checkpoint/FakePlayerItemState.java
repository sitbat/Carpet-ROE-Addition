package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.mixin.CheckpointItemStateAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraft.world.item.ItemStack;

final class FakePlayerItemState {
    private static final int USING_ITEM_FLAG = 1;
    private static final int OFF_HAND_FLAG = 2;

    private FakePlayerItemState() {}

    static CompoundTag capture(ServerPlayer player) {
        CompoundTag state = new CompoundTag();
        CheckpointItemStateAccess access = (CheckpointItemStateAccess) player.getCooldowns();
        state.putInt("clock", access.roe$cooldownTick());
        ListTag cooldowns = new ListTag();
        access.roe$cooldowns().forEach((group, value) -> {
            CheckpointItemStateAccess.Cooldown cooldown = (CheckpointItemStateAccess.Cooldown) value;
            CompoundTag entry = new CompoundTag();
            entry.putString("group", group.toString());
            entry.putInt("start", cooldown.roe$startTime());
            entry.putInt("end", cooldown.roe$endTime());
            cooldowns.add(entry);
        });
        state.put("cooldowns", cooldowns);
        if (player.isUsingItem()) {
            CompoundTag use = new CompoundTag();
            use.putString("hand", player.getUsedItemHand().name());
            use.putInt("remaining", player.getUseItemRemainingTicks());
            use.store("stack", ItemStack.OPTIONAL_CODEC,
                    player.registryAccess().createSerializationContext(NbtOps.INSTANCE), player.getUseItem());
            state.put("use", use);
        }
        return state;
    }

    static Runnable prepare(ServerPlayer player, CompoundTag state) {
        int clock = state.getInt("clock").orElseThrow();
        // The plain implementation builds vanilla cooldown records without sending player packets.
        ItemCooldowns rebuilt = new ItemCooldowns();
        CheckpointItemStateAccess staged = (CheckpointItemStateAccess) rebuilt;
        for (Tag tag : state.getList("cooldowns").orElseThrow()) {
            CompoundTag saved = (CompoundTag) tag;
            Identifier group = Identifier.parse(saved.getString("group").orElseThrow());
            int start = saved.getInt("start").orElseThrow();
            int duration = saved.getInt("end").orElseThrow() - start;
            if (staged.roe$cooldowns().containsKey(group)) {
                throw new IllegalArgumentException("Duplicate checkpoint cooldown " + group);
            }
            staged.roe$setCooldownTick(start);
            rebuilt.addCooldown(group, duration);
        }
        Runnable restoreUse = state.getCompound("use").map(use -> prepareUse(player, use)).orElse(() -> {});
        return () -> {
            CheckpointItemStateAccess live = (CheckpointItemStateAccess) player.getCooldowns();
            live.roe$setCooldownTick(clock);
            live.roe$cooldowns().clear();
            live.roe$cooldowns().putAll(staged.roe$cooldowns());
            restoreUse.run();
        };
    }

    private static Runnable prepareUse(ServerPlayer player, CompoundTag use) {
        InteractionHand hand = InteractionHand.valueOf(use.getString("hand").orElseThrow());
        int remaining = use.getInt("remaining").orElseThrow();
        ItemStack stack = use.read("stack", ItemStack.OPTIONAL_CODEC,
                player.registryAccess().createSerializationContext(NbtOps.INSTANCE)).orElseThrow();
        return () -> {
            CheckpointItemStateAccess.Use fields = (CheckpointItemStateAccess.Use) player;
            ItemStack held = player.getItemInHand(hand);
            fields.roe$setUseItem(ItemStack.matches(stack, held) ? held : stack.copy());
            fields.roe$setUseItemRemaining(remaining);
            // Starting use through the normal API would replay its vibration and on-use effects.
            fields.roe$setLivingEntityFlag(OFF_HAND_FLAG, hand == InteractionHand.OFF_HAND);
            fields.roe$setLivingEntityFlag(USING_ITEM_FLAG, true);
        };
    }
}
