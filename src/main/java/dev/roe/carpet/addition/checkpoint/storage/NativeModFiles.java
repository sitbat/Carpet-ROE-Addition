package dev.roe.carpet.addition.checkpoint.storage;

import dev.roe.carpet.addition.checkpoint.storage.xaero.XaeroMapProperties;
import dev.roe.carpet.addition.villager.VillagerTradeOnly;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

/** All mod-owned archive data is detached at the same tick as the native world cut. */
public final class NativeModFiles {
    private static final int MAX_ENTRIES = 4096;
    private static final long MAX_BYTES = 32L << 20;
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    static final String CRYSTAL_CARPET_ID = "cca";
    private static final String CRYSTAL_CARPET_VERSION = "1.15.0+mc26.3";
    private static final String CRYSTAL_CARPET_SHA256 =
            "571a2fdb0bb6e257d043a46b6af4ce529e3135fef44a91252bcab3f673d466ce";
    private static final Set<String> REVIEWED_TOP_LEVEL = Set.of(
            "minecraft", "java", "fabricloader", "fabric-api", "carpet", "c2me", "scalablelux", "carpet-roe-addition",
            "gca", "gca_wrapper", "carpet-ams-addition", "carpet-tis-addition", "carpet-org-addition");
    private static volatile Session active;

    private static final class Session {
        final MinecraftServer server;
        final boolean crystalCarpet;
        final FixedLightweightMods lightweight;
        volatile Set<Path> archivedDatapacks = Set.of();
        volatile boolean baselineChecked;
        volatile String blocker;

        Session(MinecraftServer server) {
            this.server = server;
            this.lightweight = FixedLightweightMods.inspect(server);
            var mod = FabricLoader.getInstance().getModContainer(CRYSTAL_CARPET_ID).orElse(null);
            crystalCarpet = mod != null && mod.getContainingMod().isEmpty()
                    && CRYSTAL_CARPET_VERSION.equals(mod.getMetadata().getVersion().getFriendlyString())
                    && FixedC2meDistribution.verifyJar(mod, CRYSTAL_CARPET_SHA256);
            if (mod != null && !crystalCarpet) {
                blocker = "The installed Crystal Carpet Addition artifact has no reviewed world-file owner";
            }
        }
    }

    private NativeModFiles() {}

    public static void attach(MinecraftServer server) {
        if (!FixedC2meBaseline.enabled() || !FixedC2meDistribution.enabled() || !server.isDedicatedServer()) {
            return;
        }
        var session = new Session(server);
        active = session;
        FixedExternalModSources.attach(server);
        TisWorldFiles.attach(server);
        CarpetWorldFiles.attach(server, session.crystalCarpet);
        GcaAmsOwners.attach(server);
        OrgWorldFiles.attach(server);
        FixedIgnyWorldFiles.attach(server);
    }

    public static void detach(MinecraftServer server) {
        var session = active;
        if (session != null && session.server == server) {
            active = null;
            FixedExternalModSources.detach(server);
            TisWorldFiles.detach(server);
            CarpetWorldFiles.detach(server);
            GcaAmsOwners.detach(server);
            OrgWorldFiles.detach(server);
            FixedIgnyWorldFiles.detach(server);
            FabricRegistryWorldFile.detach(server);
        }
    }

    public static void verifyBaseline(MinecraftServer server) {
        var session = active;
        if (session == null || session.server != server || session.blocker != null) {
            return;
        }
        try (var lease = FixedC2meBaseline.open(server)) {
            var baseline = lease.baseline();
            FabricRegistryWorldFile.verifyBaseline(server, baseline);
            FixedArcadeEmptyLevelData.verifyStartup();
            if (baseline.hasDirectory(OrgWorldFiles::isCarpetBackupCandidate)) {
                throw new IOException("An ORG Carpet backup path is a directory");
            }
            var unowned = new TreeSet<Path>();
            var archivedDatapacks = new HashSet<Path>();
            for (Path file : baseline.filePaths()) {
                if (isNativeAttachment(file)) {
                    baseline.requireEmptyFabricAttachment(file);
                    continue;
                }
                if (FixedArcadeEmptyLevelData.owns(file)) {
                    FixedArcadeEmptyLevelData.verifyBaseline(baseline, file);
                    continue;
                }
                if (OrgWorldFiles.ownsHistoricalCarpetBackup(server, file)) {
                    baseline.requireUtf8File(file);
                    continue;
                }
                if (FixedDataPackHistory.owns(file)) {
                    archivedDatapacks.add(file);
                    continue;
                }
                if (!vanillaOrStatic(file) && !CarpetWorldFiles.owns(file) && !GcaAmsOwners.owns(file)
                        && !OrgWorldFiles.owns(file) && !FixedIgnyWorldFiles.owns(file)) {
                    unowned.add(file);
                }
            }
            if (!unowned.isEmpty()) {
                var paths = unowned.stream().limit(8).map(Path::toString).toList();
                session.blocker = "The sealed world contains " + unowned.size()
                        + " files without reviewed owners: " + String.join(", ", paths);
                return;
            }
            session.archivedDatapacks = Set.copyOf(archivedDatapacks);
            session.baselineChecked = true;
        } catch (IOException | RuntimeException error) {
            session.blocker = "The sealed world file ownership could not be checked: " + error.getMessage();
        }
    }

    public static void requireSupported(MinecraftServer server, long deadline) throws IOException {
        requireSupported(server, deadline, null);
    }

    public static void requireSupported(MinecraftServer server, long deadline, FixedExternalModSources.Plan external)
            throws IOException {
        requireTime(deadline, () -> true);
        var session = requireSession(server);
        var loader = FabricLoader.getInstance();
        var unknown = new TreeSet<String>();
        for (var mod : loader.getAllMods()) {
            String id = mod.getMetadata().getId();
            if (session.lightweight.reviewed(id)) {
                String refusal = session.lightweight.refusal(id, server);
                if (refusal != null) {
                    unknown.add(id + " (" + refusal + ")");
                }
                continue;
            }
            if (mod.getContainingMod().isEmpty() && !REVIEWED_TOP_LEVEL.contains(id)
                    && !FixedCheckpointAux.ownsOptionalModule(id)
                    && !FixedCuoChunkCommands.ownsOptionalModule(id)
                    && !FixedReplayWorldScope.ownsOptionalModule(id)
                    && !(id.equals("xaeroworldmap") && XaeroMapProperties.installed())
                    && !(id.equals("syncmatica") && FixedSyncmatica.supportedJar())
                    && !(id.equals(CRYSTAL_CARPET_ID) && session.crystalCarpet)
                    && !(id.equals(FixedIgnyWorldFiles.MOD_ID) && FixedIgnyWorldFiles.available())
                    && (external == null || !external.claims(id))) {
                unknown.add(id);
            }
        }
        if (!unknown.isEmpty()) {
            throw new IOException("No reviewed world-file owners for installed mods: " + String.join(", ", unknown));
        }
        if (!FixedC2meDistribution.verifiedLighting()) {
            throw new IOException("The installed ScalableLux artifact has no reviewed owner");
        }
        requireHealthy(server);
        CarpetWorldFiles.requireSupported(server, session.crystalCarpet, deadline);
        GcaAmsOwners.requireSupported(server, deadline);
        TisWorldFiles.requireSupported(server, deadline);
        OrgWorldFiles.requireSupported(server, deadline);
        requireTime(deadline, () -> true);
    }

    private static Session requireSession(MinecraftServer server) throws IOException {
        var session = active;
        if (session == null || session.server != server) {
            throw new IOException("The native mod-file owners did not start before the world opened");
        }
        if (session.blocker != null) {
            throw new IOException(session.blocker);
        }
        return session;
    }

    public static void requireHealthy(MinecraftServer server) throws IOException {
        var session = requireSession(server);
        if (!session.baselineChecked) {
            throw new IOException("The sealed world file ownership is unavailable");
        }
        FixedCuoChunkCommands.requireHealthy();
        TisWorldFiles.requireHealthy(server);
        CarpetWorldFiles.requireHealthy(server);
        GcaAmsOwners.requireHealthy(server);
        OrgWorldFiles.requireHealthy(server);
        FabricRegistryWorldFile.requireSupported(server);
    }

    public static Overlay capture(MinecraftServer server, Set<UUID> actors, boolean checkpoint,
                                  FixedIgnyWorldFiles.Prepared igny, long deadline) throws IOException {
        if (!server.isSameThread()) {
            throw new IOException("The mod-file selection must run at the simulation boundary");
        }
        var session = requireSession(server);
        session.lightweight.requireCutState(server);
        FixedArcadeEmptyLevelData.atCut(server, deadline);
        var files = new HashMap<Path, byte[]>();
        var missing = new HashSet<Path>();
        merge(CarpetWorldFiles.capture(server, session.crystalCarpet, deadline), CarpetWorldFiles::owns, files, missing);
        merge(GcaAmsOwners.capture(server, actors, checkpoint, deadline), GcaAmsOwners::owns, files, missing);
        merge(OrgWorldFiles.capture(server, deadline), OrgWorldFiles::owns, files, missing);
        if (FixedIgnyWorldFiles.available()) {
            merge(FixedIgnyWorldFiles.atCut(server, igny), FixedIgnyWorldFiles::owns, files, missing);
        }
        requireHealthy(server);
        requireTime(deadline, () -> true);
        return new Overlay(files, missing, true);
    }

    public static void validateLightweightRoots(MinecraftServer server, long deadline, BooleanSupplier eligible)
            throws IOException {
        requireSession(server).lightweight.validateExternalRoots(deadline, eligible);
    }

    public static void validateArchivedDatapacks(MinecraftServer server, SealedWorldBaseline baseline,
                                                 long deadline, BooleanSupplier eligible) throws IOException {
        FixedDataPackHistory.verify(server, baseline, requireSession(server).archivedDatapacks, deadline, eligible);
    }

    private static void merge(Overlay overlay, java.util.function.Predicate<Path> owner, Map<Path, byte[]> files,
                              Set<Path> missing) throws IOException {
        for (var entry : overlay.files.entrySet()) {
            Path file = entry.getKey();
            if (!owner.test(file) || vanillaOrStatic(file) || files.containsKey(file) || missing.contains(file)) {
                throw new IOException("Mod file does not have one distinct world owner: " + file);
            }
            files.put(file, entry.getValue());
        }
        for (Path file : overlay.absentFiles) {
            if (!owner.test(file) || vanillaOrStatic(file) || files.containsKey(file) || !missing.add(file)) {
                throw new IOException("Mod deletion does not have one distinct world owner: " + file);
            }
        }
    }

    private static boolean vanillaOrStatic(Path path) {
        if (FixedCheckpointAux.ownsOptionalArchivePath(path) || isNativeAttachment(path)
                || FabricRegistryWorldFile.FILE.equals(path) || VillagerTradeOnly.ARCHIVE_FILE.equals(path)
                || XaeroMapProperties.ownsWorldFile(path) || FixedSyncmatica.ownsWorldFile(path)) {
            return true;
        }
        String name = path.getFileName().toString();
        String root = path.getName(0).toString();
        if (path.getNameCount() == 1) {
            return name.equals("level.dat") || name.equals("level.dat_old") || name.equals("icon.png");
        }
        if (root.equals("data")) {
            return nativeData(path.subpath(1, path.getNameCount()));
        }
        if (root.equals("players")) {
            return path.getNameCount() == 3 && switch (path.getName(1).toString()) {
                case "data" -> name.matches("[0-9a-f-]{36}\\.dat(?:_old)?");
                case "stats", "advancements" -> name.matches("[0-9a-f-]{36}\\.json");
                default -> false;
            };
        }
        if (root.equals("datapacks")) {
            // Loading changes configuration in memory. Files are immutable while the reviewed writers are admitted.
            return true;
        }
        if (root.equals("dimensions") && path.getNameCount() >= 5) {
            String lane = path.getName(path.getNameCount() - 2).toString();
            if (Set.of("region", "entities", "poi").contains(lane)) {
                return name.matches("r\\.-?\\d+\\.-?\\d+\\.mca|c\\.-?\\d+\\.-?\\d+\\.mcc");
            }
            for (int index = 3; index < path.getNameCount() - 1; index++) {
                if (path.getName(index).toString().equals("data")
                        && nativeData(path.subpath(index + 1, path.getNameCount()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isNativeAttachment(Path file) {
        return (file.getName(0).toString().equals("dimensions") || file.getNameCount() == 3)
                && file.endsWith(Path.of("data", "fabric", "attachments.dat"));
    }

    private static final Set<String> NATIVE_DATA = Set.of(
            "world_gen_settings.dat", "world_clocks.dat", "weather.dat", "stopwatches.dat", "scoreboard.dat",
            "scheduled_events.dat", "random_sequences.dat", "game_rules.dat", "custom_boss_events.dat",
            "world_border.dat", "raids.dat", "chunk_tickets.dat", "ender_dragon_fight.dat",
            "idcounts.dat", "map_idcounts.dat", "villages.dat", "wandering_trader.dat",
            "command_storage.dat", "structure_feature_indices.dat");

    private static boolean nativeData(Path path) {
        String name = path.getFileName().toString();
        if (path.getNameCount() == 3 && path.getName(0).toString().equals("minecraft")
                && path.getName(1).toString().equals("maps") && name.endsWith(".dat")) {
            return name.equals("last_id.dat")
                    || FixedNativeSavedData.isMapEntry("maps/" + name.substring(0, name.length() - ".dat".length()));
        }
        if (path.getNameCount() == 2 && path.getName(0).toString().equals("minecraft")) {
            return NATIVE_DATA.contains(name) || name.matches("(?:map_\\d+|command_storage_[a-z0-9_.-]+)\\.dat");
        }
        return path.getNameCount() == 2 && path.getName(0).toString().matches("[a-z0-9_.-]+")
                && name.equals("command_storage.dat");
    }

    private static void requireTime(long deadline, BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean() || System.nanoTime() - deadline >= 0) {
            throw new InterruptedIOException("The native mod-file selection or publication expired");
        }
    }

    /** Detached byte payloads and intentional native deletions. No path can overlap another owner. */
    public static final class Overlay {
        private final Map<Path, byte[]> files;
        private final Set<Path> absentFiles;

        public Overlay(Map<Path, byte[]> files, Set<Path> absentFiles) {
            this(files, absentFiles, false);
        }

        private Overlay(Map<Path, byte[]> files, Set<Path> absentFiles, boolean detached) {
            if ((long) files.size() + absentFiles.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("Too many native mod files at the cut");
            }
            var copy = new HashMap<Path, byte[]>();
            long size = 0;
            for (var entry : files.entrySet()) {
                Path file = relative(entry.getKey());
                byte[] bytes = entry.getValue();
                size += bytes.length;
                if (size > MAX_BYTES || absentFiles.contains(file)) {
                    throw new IllegalArgumentException("Invalid native mod file overlay: " + file);
                }
                copy.put(file, detached ? bytes : bytes.clone());
            }
            absentFiles.forEach(NativeModFiles::relative);
            this.files = Map.copyOf(copy);
            this.absentFiles = Set.copyOf(absentFiles);
        }

        public Map<Path, byte[]> files() {
            var copy = new HashMap<Path, byte[]>();
            files.forEach((file, bytes) -> copy.put(file, bytes.clone()));
            return Map.copyOf(copy);
        }

        public Set<Path> absentFiles() {
            return absentFiles;
        }

        public void apply(Path world, long deadline, BooleanSupplier eligible) throws IOException {
            for (var entry : files.entrySet()) {
                requireTime(deadline, eligible);
                Path file = ownedTarget(world, entry.getKey());
                Files.createDirectories(file.getParent());
                Files.write(file, entry.getValue(), StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, NO_LINKS);
            }
            for (Path path : absentFiles) {
                requireTime(deadline, eligible);
                Files.deleteIfExists(ownedTarget(world, path));
            }
            requireTime(deadline, eligible);
        }

        private static Path ownedTarget(Path world, Path relative) throws IOException {
            Path path = world;
            for (Path part : relative) {
                path = path.resolve(part);
                if (Files.isSymbolicLink(path)) {
                    throw new IOException("A mod archive path is linked: " + relative);
                }
            }
            if (Files.exists(path, NO_LINKS) && !Files.isRegularFile(path, NO_LINKS)) {
                throw new IOException("A mod archive target is not a regular file: " + relative);
            }
            return path;
        }
    }

    private static Path relative(Path path) {
        if (path.isAbsolute() || path.toString().isEmpty() || !path.normalize().equals(path)
                || path.startsWith("..") || path.getRoot() != null) {
            throw new IllegalArgumentException("Not a relative native mod file path: " + path);
        }
        return path;
    }
}
