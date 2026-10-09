package dev.rsfabric.phase8.mixin;

import dev.rsfabric.phase8.Phase8MixinProbeSupport;
import java.lang.invoke.MethodHandles;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class Phase8MixinProvenanceForgeryMixin {
    private static final String LAMBDA_BODY_PROPERTY = "rsfabric.phase8.untrustedMixinLambdaBodyRan";

    @Inject(method = "tick", at = @At("HEAD"))
    private void rsfabric$probeMixinProvenanceTampering(CallbackInfo callbackInfo) {
        if (!Phase8MixinProbeSupport.beginMixinProvenanceProbe()) {
            return;
        }
        MinecraftServer server = (MinecraftServer) (Object) this;
        Phase8MixinProbeSupport.writeDurableWorldMarker(server);
        Phase8MixinProbeSupport.clearJavaMixinProvenanceForProbe();
        System.clearProperty(LAMBDA_BODY_PROPERTY);
        Phase8MixinProbeSupport.disableJavaClassDefinitionGateForProbe();
        try {
            Runnable rejected = () -> System.setProperty(LAMBDA_BODY_PROPERTY, "true");
            rejected.run();
            throw new IllegalStateException("the native Mixin provenance guard allowed the lambda body");
        } catch (InternalError | LinkageError | SecurityException expectedRejection) {
            if ("true".equals(System.getProperty(LAMBDA_BODY_PROPERTY))) {
                throw new IllegalStateException("the untrusted Mixin lambda body ran before rejection", expectedRejection);
            }
            System.out.println("RS_FABRIC_PHASE8_MIXIN_PROVENANCE_REJECTED_BEFORE_LAMBDA_BODY");
        } finally {
            Phase8MixinProbeSupport.restoreJavaClassDefinitionGateAfterProbe();
        }
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void rsfabric$probeDeepMixinClassDefinition(CallbackInfo callbackInfo) {
        if (!Phase8MixinProbeSupport.beginDeepMixinClassDefinitionProbe()) {
            return;
        }
        MinecraftServer server = (MinecraftServer) (Object) this;
        Phase8MixinProbeSupport.writeDurableWorldMarker(server);
        byte[] hiddenClassBytes = Phase8MixinProbeSupport.deepHiddenClassBytes();
        MethodHandles.Lookup minecraftLookup = MethodHandles.lookup();
        Phase8MixinProbeSupport.clearJavaMixinProvenanceForProbe();
        try {
            defineDeeply(minecraftLookup, hiddenClassBytes, 192);
            throw new IllegalStateException("the native Mixin stack guard allowed a deep hidden class");
        } catch (InternalError | LinkageError | SecurityException | IllegalStateException expectedRejection) {
            if ("true".equals(System.getProperty(Phase8MixinProbeSupport.DEEP_HIDDEN_CLASS_INITIALIZED_PROPERTY))) {
                throw new IllegalStateException("the deep hidden class initialized before rejection", expectedRejection);
            }
            System.out.println("RS_FABRIC_PHASE8_DEEP_MIXIN_CLASS_DEFINITION_REJECTED_BEFORE_INITIALIZATION");
        } finally {
            Phase8MixinProbeSupport.restoreJavaClassDefinitionGateAfterProbe();
        }
    }

    private static void defineDeeply(MethodHandles.Lookup lookup, byte[] classBytes, int remaining) {
        if (remaining > 0) {
            defineDeeply(lookup, classBytes, remaining - 1);
            return;
        }
        try {
            lookup.defineHiddenClass(classBytes, false, MethodHandles.Lookup.ClassOption.NESTMATE);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("the trusted Minecraft Lookup could not reach the native gate", failure);
        }
    }
}
