package dev.roe.carpet.addition.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = EntityPlayerMPFake.class, remap = false)
public interface FakePlayerFactory {
    @Invoker("<init>")
    static EntityPlayerMPFake create(MinecraftServer server, ServerLevel level, GameProfile profile,
                                     ClientInformation clientInformation, boolean shadow) {
        throw new AssertionError();
    }
}
