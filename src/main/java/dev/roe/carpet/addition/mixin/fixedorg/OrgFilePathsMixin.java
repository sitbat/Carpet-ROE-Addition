package dev.roe.carpet.addition.mixin.fixedorg;

import carpet.patches.EntityPlayerMPFake;
import com.google.gson.JsonObject;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.brigadier.context.CommandContext;
import dev.roe.carpet.addition.checkpoint.storage.OrgWorldFiles;
import java.io.File;
import java.nio.file.CopyOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

public final class OrgFilePathsMixin {
    private OrgFilePathsMixin() {}

    @Mixin(targets = "boat.carpetorgaddition.wheel.WorldFormat", remap = false)
    public abstract static class Migration {
        @Inject(method = "<init>(Lnet/minecraft/server/MinecraftServer;Ljava/lang/String;[Ljava/lang/String;)V",
                at = @At("HEAD"))
        private static void roe$attachBeforeMigration(MinecraftServer server, String folder, String[] subdirectories,
                CallbackInfo callback) {
            OrgWorldFiles.attach(server);
        }

        @WrapOperation(method = "moveServerConfigFile",
                at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;move(Ljava/nio/file/Path;"
                        + "Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;"))
        private Path roe$invalidatesLegacyBaseline(Path source, Path destination, CopyOption[] options,
                Operation<Path> original, MinecraftServer server) {
            OrgWorldFiles.legacyMigration(server);
            return original.call(source, destination, options);
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.command.LocationsCommand", remap = false)
    public abstract static class Waypoint {
        @WrapOperation(method = "deleteWayPoint", at = @At(value = "INVOKE", target = "Ljava/io/File;delete()Z"))
        private boolean roe$waypointDeleted(File file, Operation<Boolean> original) {
            try (var operation = OrgWorldFiles.begin(file.toPath(), "delete waypoint")) {
                boolean removed = original.call(file);
                if (removed) {
                    operation.deleted();
                }
                return removed;
            }
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.command.SpectatorCommand", remap = false)
    public abstract static class Spectator {
        @WrapOperation(method = "loadAndTeleportPlayer", at = @At(value = "INVOKE",
                target = "Ljava/nio/file/Files;deleteIfExists(Ljava/nio/file/Path;)Z"))
        private boolean roe$spectatorReturnCleared(Path file, Operation<Boolean> original) {
            try (var operation = OrgWorldFiles.begin(file, "delete spectator return")) {
                boolean removed = original.call(file);
                operation.deleted();
                return removed;
            }
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.command.PlayerManagerCommand", remap = false)
    public abstract static class SafeAfk {
        @WrapMethod(method = "saveSafeAfkThreshold")
        private void roe$observeProperties(CommandContext<CommandSourceStack> context, float threshold,
                EntityPlayerMPFake player, Operation<Void> original) {
            try (var operation = OrgWorldFiles.beginWorldPath(context.getSource().getServer(),
                    OrgWorldFiles.ROOT.resolve("safeafk.properties"), "save persisted safe AFK")) {
                original.call(context, threshold, player);
                operation.succeeded();
            }
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.rule.CustomRuleValueManager", remap = false)
    public abstract static class PersonalRules {
        @Shadow @Final private HashMap<String, HashSet<String>> rules;
        @Shadow
        private JsonObject createRuleSelfJson() {
            throw new AssertionError();
        }

        @Inject(method = "<init>", at = @At("TAIL"))
        private void roe$observeRuleself(MinecraftServer server, CallbackInfo callback) {
            OrgWorldFiles.bindPerPlayerRules(server, () -> {
                if (rules.size() > 256 || rules.values().stream().mapToInt(HashSet::size).sum() > 1024) {
                    throw new IllegalStateException("Too many personal rules");
                }
                return createRuleSelfJson();
            });
        }
    }

    @Mixin(targets = "boat.carpetorgaddition.periodic.task.search.AbstractOfflinePlayerSearchTask", remap = false)
    public abstract static class OfflineSearch {
        @Shadow @Final protected MinecraftServer server;

        @Inject(method = "start", at = @At("HEAD"))
        private void roe$rejectUnreviewedOfflineWork(CallbackInfo callback) {
            OrgWorldFiles.offlineSearchStarted(server);
        }
    }
}
