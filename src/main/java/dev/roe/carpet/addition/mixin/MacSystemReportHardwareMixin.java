package dev.roe.carpet.addition.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.roe.carpet.addition.report.MacSystemReportHardware;
import java.util.List;
import net.minecraft.SystemReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import oshi.hardware.GlobalMemory;
import oshi.hardware.GraphicsCard;
import oshi.hardware.HardwareAbstractionLayer;
import oshi.hardware.PhysicalMemory;

@Mixin(SystemReport.class)
public abstract class MacSystemReportHardwareMixin {
    @Unique
    private MacSystemReportHardware.Snapshot roe$hardwareSnapshot;

    @Inject(method = "putHardware", at = @At("HEAD"))
    private void roe$selectHardwareSnapshot(CallbackInfo callback) {
        roe$hardwareSnapshot = MacSystemReportHardware.current();
    }

    @WrapOperation(method = "lambda$putHardware$1", at = @At(value = "INVOKE", remap = false,
            target = "Loshi/hardware/HardwareAbstractionLayer;getGraphicsCards()Ljava/util/List;"))
    private List<GraphicsCard> roe$graphics(HardwareAbstractionLayer hardware, Operation<List<GraphicsCard>> original) {
        return roe$hardwareSnapshot == null ? original.call(hardware) : roe$hardwareSnapshot.graphics();
    }

    @WrapOperation(method = "lambda$putMemory$0", at = @At(value = "INVOKE", remap = false,
            target = "Loshi/hardware/GlobalMemory;getPhysicalMemory()Ljava/util/List;"))
    private List<PhysicalMemory> roe$memory(GlobalMemory memory, Operation<List<PhysicalMemory>> original) {
        return roe$hardwareSnapshot == null ? original.call(memory) : roe$hardwareSnapshot.memory();
    }
}
