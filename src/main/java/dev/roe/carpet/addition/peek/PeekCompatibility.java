package dev.roe.carpet.addition.peek;

import carpet.api.settings.CarpetRule;
import carpet.api.settings.Validator;
import dev.roe.carpet.addition.CarpetRoeSettings;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;

public final class PeekCompatibility {
    private static final boolean PROVIDED_BY_PEEK = FabricLoader.getInstance().isModLoaded("peek");
    private static long revision;

    private PeekCompatibility() {}

    public static boolean enabled() {
        return CarpetRoeSettings.peekCompatibility && !PROVIDED_BY_PEEK;
    }

    public static long revision() {
        return revision;
    }

    public static void notifyContainerChanged(Object blockEntity) {
        if (enabled() && blockEntity instanceof ContainerUpdates container) {
            container.roe$syncPeek();
        }
    }

    public interface ContainerUpdates {
        void roe$syncPeek();
    }

    public static final class RuleChange extends Validator<Boolean> {
        @Override
        public Boolean validate(CommandSourceStack source, CarpetRule<Boolean> rule, Boolean value, String input) {
            if (!value.equals(rule.value())) {
                revision++;
            }
            return value;
        }
    }
}
