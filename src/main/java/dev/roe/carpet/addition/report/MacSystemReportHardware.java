package dev.roe.carpet.addition.report;

import com.mojang.logging.LogUtils;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import oshi.SystemInfo;
import oshi.hardware.GraphicsCard;
import oshi.hardware.PhysicalMemory;

public final class MacSystemReportHardware {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean MAC_OS = System.getProperty("os.name", "").startsWith("Mac");

    private static volatile boolean enabled;
    private static volatile Snapshot snapshot;
    private static boolean warming;

    private MacSystemReportHardware() {}

    public static synchronized void update(MinecraftServer server, boolean enabled) {
        if (!MAC_OS || !server.isDedicatedServer()) {
            return;
        }
        MacSystemReportHardware.enabled = enabled;
        if (!enabled || snapshot != null || warming) {
            return;
        }

        warming = true;
        try {
            Thread.ofPlatform().daemon().name("Carpet ROE macOS report hardware").start(MacSystemReportHardware::warm);
        } catch (RuntimeException unavailable) {
            warming = false;
            LOGGER.warn("Could not start the macOS report hardware probe", unavailable);
        }
    }

    public static Snapshot current() {
        return enabled ? snapshot : null;
    }

    private static void warm() {
        try {
            var hardware = new SystemInfo().getHardware();
            List<GraphicsCard> graphics = hardware.getGraphicsCards().stream()
                    .<GraphicsCard>map(GraphicsDetails::new)
                    .toList();
            List<PhysicalMemory> memory = hardware.getMemory().getPhysicalMemory().stream()
                    .map(module -> new PhysicalMemory(module.getBankLabel(), module.getCapacity(), module.getClockSpeed(),
                            module.getManufacturer(), module.getMemoryType(), module.getPartNumber(),
                            module.getSerialNumber()))
                    .toList();
            // OSHI can return an empty graphics list when its external command fails.
            // Keep the live path until there is data to reuse.
            if (graphics.isEmpty()) {
                LOGGER.warn("The macOS report hardware probe returned no graphics devices");
                return;
            }

            snapshot = new Snapshot(graphics, memory);
            LOGGER.info("Cached macOS SystemReport hardware details");
        } catch (RuntimeException | LinkageError unavailable) {
            LOGGER.warn("Could not collect macOS SystemReport hardware details", unavailable);
        } finally {
            synchronized (MacSystemReportHardware.class) {
                warming = false;
            }
        }
    }

    public record Snapshot(List<GraphicsCard> graphics, List<PhysicalMemory> memory) {}

    private record GraphicsDetails(String name, String deviceId, String vendor, String version, long vram)
            implements GraphicsCard {
        private GraphicsDetails(GraphicsCard card) {
            this(card.getName(), card.getDeviceId(), card.getVendor(), card.getVersionInfo(), card.getVRam());
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getDeviceId() {
            return deviceId;
        }

        @Override
        public String getVendor() {
            return vendor;
        }

        @Override
        public String getVersionInfo() {
            return version;
        }

        @Override
        public long getVRam() {
            return vram;
        }
    }
}
