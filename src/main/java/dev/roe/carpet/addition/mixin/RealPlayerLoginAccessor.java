package dev.roe.carpet.addition.mixin;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerLoginPacketListenerImpl.class)
public interface RealPlayerLoginAccessor {
    @Accessor("authenticatedProfile")
    GameProfile roe$authenticatedProfile();
}
