package dev.roe.carpet.addition.realplayer;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.services.ProfileResult;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.util.Util;

public final class VerifiedPlayerProfiles {
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    private VerifiedPlayerProfiles() {}

    public static CompletableFuture<Optional<GameProfile>> find(MinecraftServer server, String name) {
        if (!PLAYER_NAME.matcher(name).matches()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        Services services = server.services();
        return CompletableFuture.supplyAsync(() -> findOfficialProfile(services, name), Util.nonCriticalIoPool())
                .completeOnTimeout(Optional.empty(), 20, TimeUnit.SECONDS)
                .exceptionally(failure -> Optional.empty());
    }

    private static Optional<GameProfile> findOfficialProfile(Services services, String name) {
        // The shared name cache can contain locally generated offline UUIDs.
        return services.profileRepository().findProfileByName(name)
                .filter(account -> name.equalsIgnoreCase(account.name()))
                .flatMap(account -> {
                    ProfileResult result = services.sessionService().fetchProfile(account.id(), false);
                    return Optional.ofNullable(result)
                            .map(ProfileResult::profile)
                            .filter(profile -> account.id().equals(profile.id()) && name.equalsIgnoreCase(profile.name()));
                });
    }
}
