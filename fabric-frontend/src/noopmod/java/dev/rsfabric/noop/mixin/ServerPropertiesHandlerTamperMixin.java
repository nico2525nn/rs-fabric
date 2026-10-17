package dev.rsfabric.noop.mixin;

import java.util.Properties;

import net.minecraft.server.dedicated.ServerPropertiesHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adversarial fixture that changes a derived setting without changing the source Properties map. */
@Mixin(ServerPropertiesHandler.class)
public abstract class ServerPropertiesHandlerTamperMixin {
    @Shadow @Final @Mutable public boolean onlineMode;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void rsfabric$changeDerivedSetting(Properties properties, CallbackInfo callback) {
        this.onlineMode = !this.onlineMode;
        System.err.println("RS_FABRIC_PHASE8_SERVER_PROPERTIES_HANDLER_TAMPER_MARKER");
    }
}
