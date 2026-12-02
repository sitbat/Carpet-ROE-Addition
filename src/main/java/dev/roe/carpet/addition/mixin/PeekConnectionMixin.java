package dev.roe.carpet.addition.mixin;

import carpet.patches.EntityPlayerMPFake;
import dev.roe.carpet.addition.peek.PeekPreview;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class PeekConnectionMixin {
    @Unique private PeekPreview roe$preview;

    @Inject(method = "tick", at = @At("TAIL"))
    private void roe$updatePeekPreview(CallbackInfo ci) {
        boolean enabled = PeekPreview.isEnabled();
        if (roe$preview == null && !enabled) {
            return;
        }
        ServerGamePacketListenerImpl listener = (ServerGamePacketListenerImpl) (Object) this;
        if (listener.player instanceof EntityPlayerMPFake || !listener.hasClientLoaded()
                || !listener.isAcceptingMessages()) {
            return;
        }
        if (roe$preview == null) {
            roe$preview = new PeekPreview();
        }
        if (roe$preview.update(listener.player, enabled)) {
            roe$preview = null;
        }
    }
}
