package dev.roe.carpet.addition.mixin;

import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(CommandSourceStack.class)
public interface RoeCommandSourceAccess {
    @Accessor("source")
    CommandSource roe$feedbackSource();

    @Invoker("broadcastToAdmins")
    void roe$broadcastToAdmins(Component message);
}
