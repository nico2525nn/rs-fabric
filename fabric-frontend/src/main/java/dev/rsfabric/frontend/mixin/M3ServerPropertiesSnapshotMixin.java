package dev.rsfabric.frontend.mixin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Properties;
import net.minecraft.server.dedicated.ServerPropertiesHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Makes Minecraft parse the Rust-authorized properties bytes before any server listener is bound. */
@Mixin(ServerPropertiesHandler.class)
abstract class M3ServerPropertiesSnapshotMixin {
    @Inject(method = "load", at = @At("HEAD"), cancellable = true)
    private static void rsfabric$loadAuthorizedServerProperties(
            Path path, CallbackInfoReturnable<ServerPropertiesHandler> callback) throws IOException {
        Properties snapshot = M3ServerPropertiesBridge.loadAuthorizedServerPropertiesSnapshot(path);
        if (snapshot != null) {
            callback.setReturnValue(new ServerPropertiesHandler(snapshot));
        }
    }
}
