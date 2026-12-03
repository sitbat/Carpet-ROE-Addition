package dev.roe.carpet.addition.mixin.nativegcaams;

import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.checkpoint.storage.GcaAmsOwners;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.LevelResource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "carpetamsaddition.config.rule.welcomeMessage.CustomWelcomeMessageConfig", remap = false)
abstract class AmsWelcomeOwnerMixin {
    @Unique private static final ThreadLocal<JsonElement> roe$readTree = new ThreadLocal<>();

    @WrapMethod(method = "handleMessage")
    private static void roe$observeNativeJoin(Player player, MinecraftServer server, Operation<Void> original) {
        var file = server.getWorldPath(LevelResource.ROOT).resolve(Path.of("carpetamsaddition", GcaAmsOwners.AMS_WELCOME));
        var operation = GcaAmsOwners.beginAms(file);
        if (operation == null) {
            original.call(player, server);
            return;
        }
        roe$readTree.remove();
        boolean returned = false;
        try {
            original.call(player, server);
            returned = true;
        } finally {
            var tree = roe$readTree.get();
            roe$readTree.remove();
            if (returned && tree != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                operation.confirmAmsWelcome(tree.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                operation.fail();
            }
        }
    }

    @WrapOperation(method = "handleMessage", at = @At(value = "INVOKE",
            target = "Lcom/google/gson/JsonParser;parseReader(Ljava/io/Reader;)Lcom/google/gson/JsonElement;"))
    private static JsonElement roe$read(Reader reader, Operation<JsonElement> original) {
        var tree = original.call(reader);
        roe$readTree.set(tree);
        return tree;
    }

    @WrapOperation(method = "handleMessage", at = @At(value = "INVOKE",
            target = "Lorg/apache/logging/log4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V"))
    private static void roe$nativeFailure(org.apache.logging.log4j.Logger logger, String message, Throwable error,
                                          Operation<Void> original) {
        roe$readTree.remove();
        original.call(logger, message, error);
    }
}
