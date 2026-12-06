package dev.roe.carpet.addition.checkpoint;

import dev.roe.carpet.addition.checkpoint.storage.FixedC2meActiveTerrain;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meBaseline;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meDistribution;
import dev.roe.carpet.addition.checkpoint.storage.FixedC2meNativeCut;
import dev.roe.carpet.addition.checkpoint.storage.FixedCheckpointAux;
import dev.roe.carpet.addition.checkpoint.storage.FixedExternalModSources;
import dev.roe.carpet.addition.checkpoint.storage.FixedIgnyWorldFiles;
import dev.roe.carpet.addition.checkpoint.storage.FixedReplayWorldScope;
import dev.roe.carpet.addition.checkpoint.storage.FixedSyncmatica;
import dev.roe.carpet.addition.checkpoint.storage.NativeBackupManifest;
import dev.roe.carpet.addition.checkpoint.storage.NativeBackupTransport;
import dev.roe.carpet.addition.checkpoint.storage.NativeCutDeadline;
import dev.roe.carpet.addition.checkpoint.storage.NativeModFiles;
import dev.roe.carpet.addition.checkpoint.storage.SealedWorldBaseline;
import dev.roe.carpet.addition.checkpoint.storage.xaero.XaeroMapProperties;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;

final class NativeBackupHost {
    private NativeBackupHost() {}

    static NativeBackupTransport create(MinecraftServer server) {
        if (!FixedC2meBaseline.enabled() || !FixedC2meDistribution.enabled()
                || !server.isDedicatedServer()) {
            return null;
        }
        // Match Prime Backup's maximum reply interval. Its discard command can cancel an earlier timeout.
        return new NativeBackupTransport(server, NativeBackupHost::preflight, Duration.ofMinutes(5));
    }

    private static NativeBackupTransport.OwnershipLease preflight(MinecraftServer server,
            NativeBackupTransport.Mode mode, String worldName, long deadline) throws IOException {
        NativeCutDeadline.require(deadline, "native preflight");
        requireMode(server, mode);
        FixedCheckpointAux.requireHealthy(server);
        var externalMods = FixedExternalModSources.plan(server);
        NativeModFiles.requireSupported(server, deadline, externalMods);
        NativeCutDeadline.require(deadline, "native source ownership");
        boolean installedXaero = XaeroMapProperties.installed();
        return new Lease(server, mode, FixedC2meBaseline.open(server), installedXaero, FixedSyncmatica.installed(),
                externalMods);
    }

    private static void requireMode(MinecraftServer server, NativeBackupTransport.Mode mode) throws IOException {
        if (CheckpointRestart.isRecovering(server)) {
            throw new IOException("Online backup capture is unavailable during checkpoint recovery");
        }
        if (mode == NativeBackupTransport.Mode.CHECKPOINT && !CheckpointRestart.checkpointBackupEnabled()) {
            throw new IOException("Enable checkpointBackup and checkpointRestart to create a checkpoint backup");
        }
    }

    private static final class Lease implements NativeBackupTransport.OwnershipLease {
        private final MinecraftServer server;
        private final NativeBackupTransport.Mode mode;
        private final FixedC2meBaseline.Lease source;
        private final boolean installedXaero;
        private final boolean installedSyncmatica;
        private final boolean installedReplay;
        private final FixedExternalModSources.Plan externalMods;
        private XaeroMapProperties.Lease xaero;
        private FixedSyncmatica.Prepared syncmatica;
        private FixedReplayWorldScope.Prepared replay;
        private FixedExternalModSources.Prepared externalProof;
        private FixedIgnyWorldFiles.Prepared igny;

        private Lease(MinecraftServer server, NativeBackupTransport.Mode mode, FixedC2meBaseline.Lease source,
                      boolean installedXaero, boolean installedSyncmatica, FixedExternalModSources.Plan externalMods) {
            this.server = server;
            this.mode = mode;
            this.source = source;
            this.installedXaero = installedXaero;
            this.installedSyncmatica = installedSyncmatica;
            this.installedReplay = FixedReplayWorldScope.installed();
            this.externalMods = externalMods;
        }

        @Override
        public SealedWorldBaseline baseline() {
            return source.baseline();
        }

        @Override
        public boolean needsPreparation() {
            return installedXaero || installedSyncmatica || installedReplay
                    || externalMods.needsPreparation() || FixedIgnyWorldFiles.available();
        }

        @Override
        public void prepare(long deadline, BooleanSupplier eligible) throws IOException {
            if (!eligible.getAsBoolean()) {
                throw new InterruptedIOException("Native backup preparation was cancelled");
            }
            if (externalMods.needsPreparation()) {
                externalProof = externalMods.prepare(deadline, eligible);
            }
            if (installedXaero) {
                xaero = XaeroMapProperties.prepare(server);
            }
            if (installedSyncmatica) {
                syncmatica = FixedSyncmatica.prepare(server, deadline, eligible);
            }
            if (installedReplay) {
                replay = FixedReplayWorldScope.prepare(server, deadline, eligible);
            }
            if (FixedIgnyWorldFiles.available()) {
                igny = FixedIgnyWorldFiles.prepare(server, deadline, eligible);
            }
        }

        @Override
        public NativeBackupTransport.Captured capture(UUID batch, long deadline) throws IOException {
            requireMode(server, mode);
            externalMods.requirePrepared(externalProof);
            if (needsPreparation()) {
                NativeModFiles.requireSupported(server, deadline, externalMods);
            }
            if (installedXaero && xaero == null) {
                throw new IOException("The Xaero owner is not prepared");
            }
            long chunkEpoch = FixedC2meActiveTerrain.checkpointChunkEpoch();
            long started = System.nanoTime();
            if (installedReplay) {
                FixedReplayWorldScope.atCut(server, replay);
            }
            var mapProperties = xaero == null ? null : XaeroMapProperties.atCut(server, xaero);
            if (installedSyncmatica) {
                FixedSyncmatica.atCut(server, syncmatica, deadline);
            }
            var inputs = CheckpointRestart.captureNativeBackup(server, batch, deadline);
            long checkpointNanos = System.nanoTime() - started;
            var mods = NativeModFiles.capture(server, inputs.checkpointActors(), batch != null, igny, deadline);
            var selected = FixedC2meNativeCut.select(server, batch, inputs.checkpointActors(), chunkEpoch, deadline);
            if (igny != null) {
                try {
                    FixedIgnyWorldFiles.requireCurrent(server, igny);
                } catch (IOException failure) {
                    selected.close();
                    throw failure;
                }
            }
            return new NativeBackupTransport.Captured(selected, (world, archiveDeadline, eligible) -> {
                mods.apply(world, archiveDeadline, eligible);
                if (mapProperties != null) {
                    mapProperties.materialize(world);
                }
                if (syncmatica != null) {
                    syncmatica.write(world, archiveDeadline, eligible);
                }
                if (batch != null) {
                    inputs.writeSidecar(world.resolve(NativeBackupManifest.SIDECAR), batch);
                }
            }, checkpointNanos);
        }

        @Override
        public void validateBeforePublish(long deadline, BooleanSupplier eligible) throws IOException {
            NativeModFiles.validateLightweightRoots(server, deadline, eligible);
            NativeModFiles.validateArchivedDatapacks(server, baseline(), deadline, eligible);
            if (externalProof != null) {
                externalProof.validateBeforePublish(deadline, eligible);
            }
            if (xaero != null) {
                XaeroMapProperties.validate(xaero);
            }
            if (replay != null) {
                FixedReplayWorldScope.validate(replay, deadline, eligible);
            }
        }

        @Override
        public boolean isCurrent() {
            if (!server.isRunning() || replay != null && !FixedReplayWorldScope.isCurrent(replay)) {
                return false;
            }
            try {
                FixedCheckpointAux.requireHealthy(server);
                NativeModFiles.requireHealthy(server);
                return true;
            } catch (IOException failure) {
                return false;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                if (syncmatica != null) {
                    syncmatica.close();
                }
            } finally {
                source.close();
            }
        }
    }
}
