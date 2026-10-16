package dev.rsfabric.frontend.observer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Canonical fingerprints for readiness-sensitive, post-Mixin Minecraft 1.20.1 methods. */
final class PinnedMinecraft1201Methods {
    static final String DEDICATED_SERVER = "net/minecraft/server/dedicated/MinecraftDedicatedServer";
    static final String MINECRAFT_SERVER = "net/minecraft/server/MinecraftServer";
    static final String SERVER_NETWORK_IO = "net/minecraft/server/ServerNetworkIo";
    static final String ABSTRACT_PROPERTIES_HANDLER =
            "net/minecraft/server/dedicated/AbstractPropertiesHandler";
    static final String SERVER_PROPERTIES_HANDLER = "net/minecraft/server/dedicated/ServerPropertiesHandler";
    static final String SERVER_PROPERTIES_LOADER = "net/minecraft/server/dedicated/ServerPropertiesLoader";
    static final String SERVER_WORLD_GEN_PROPERTIES =
            "net/minecraft/server/dedicated/ServerPropertiesHandler$WorldGenProperties";
    static final String SERVER_PROPERTY_ACCESSOR =
            "net/minecraft/server/dedicated/AbstractPropertiesHandler$PropertyAccessor";
    static final String SERVER_RESOURCE_PACK_PROPERTIES =
            "net/minecraft/server/MinecraftServer$ServerResourcePackProperties";
    static final String DATA_PACK_SETTINGS = "net/minecraft/resource/DataPackSettings";
    static final String GENERATOR_OPTIONS = "net/minecraft/world/gen/GeneratorOptions";
    static final String LEVEL_STORAGE = "net/minecraft/world/level/storage/LevelStorage";
    static final String LEVEL_STORAGE_SESSION = "net/minecraft/world/level/storage/LevelStorage$Session";
    static final String LEVEL_STORAGE_LEVEL_SAVE = "net/minecraft/world/level/storage/LevelStorage$LevelSave";
    static final String SESSION_LOCK = "net/minecraft/world/level/storage/SessionLock";
    static final String SERVER_MAIN = "net/minecraft/server/Main";
    static final String SERVER_SHUTDOWN_HOOK = "net/minecraft/server/Main$1";
    static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/util/ApiServices;"
                    + "Lnet/minecraft/server/WorldGenerationProgressListenerFactory;)V";
    static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    static final String LEVEL_STORAGE_SESSION_CONSTRUCTOR_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V";
    static final String LEVEL_STORAGE_SESSION_DIRECTORY_ACCESSOR_DESCRIPTOR =
            "()Lnet/minecraft/world/level/storage/LevelStorage$LevelSave;";
    static final String LEVEL_STORAGE_LEVEL_SAVE_CONSTRUCTOR_DESCRIPTOR = "(Ljava/nio/file/Path;)V";
    static final String PATH_DESCRIPTOR = "()Ljava/nio/file/Path;";
    static final String SESSION_LOCK_CREATE_DESCRIPTOR =
            "(Ljava/nio/file/Path;)Lnet/minecraft/world/level/storage/SessionLock;";
    static final String SERVER_MAIN_DESCRIPTOR = "([Ljava/lang/String;)V";
    static final String SHUTDOWN_HOOK_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/String;Lnet/minecraft/server/dedicated/MinecraftDedicatedServer;)V";
    static final String START_SERVER_DESCRIPTOR =
            "(Ljava/util/function/Function;)Lnet/minecraft/server/MinecraftServer;";
    static final String MAIN_FACTORY_METHOD_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lnet/minecraft/util/ApiServices;"
                    + "Ljoptsimple/OptionSet;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;"
                    + "Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljava/lang/Thread;)"
                    + "Lnet/minecraft/server/dedicated/MinecraftDedicatedServer;";

    private static final Map<String, String> PINNED_FINGERPRINTS = Map.ofEntries(
            Map.entry(
                    key(DEDICATED_SERVER, "<init>", SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR),
                    "55f57b91d66f199003eaddafe4397b5f646d75f247260e76c93852dafcd670d7"),
            Map.entry(key(DEDICATED_SERVER, "setupServer", "()Z"),
                    "79e28f9bba88e44e25b7b4158ad46c1943865ea2eafb10f77a47ae7ac3c58856"),
            Map.entry(key(DEDICATED_SERVER, "shutdown", "()V"),
                    "d8bead9317bde895afdc2cd4601671530e178adc15d1fe3099cf93d41fc02118"),
            Map.entry("net/minecraft/server/MinecraftServer#startServer(Ljava/util/function/Function;)Lnet/minecraft/server/MinecraftServer;", "6b9786e3593ab69251424ee31a74cc41d5fab519b11198d61f671dfdba17ba6d"),
            Map.entry("net/minecraft/server/MinecraftServer#setupServer()Z", "097bd635d462a48f34d92cd60f9d0c7b5a95ef80efe0a9ed19918150694e1b9f"),
            Map.entry("net/minecraft/server/MinecraftServer#save(ZZZ)Z", "77ba9d8d4b99c88200aadc03a42395d2995de94540514d46c2090bcee883c5a5"),
            Map.entry("net/minecraft/server/MinecraftServer#saveAll(ZZZ)Z", "91a5de66c7bcb19342acc45a76c66502164e51353f05ce656467f6b6b8d11c8a"),
            Map.entry("net/minecraft/server/MinecraftServer#shutdown()V", "16d4aa673df977e0a0649b38e1438e04e23568b5af475a9e300bc718519f467a"),
            Map.entry("net/minecraft/server/MinecraftServer#stop(Z)V", "3a834d1a9d7e94cf513abef2a875ce98e61cd27a7ad6808c9249b535ec4e10f3"),
            Map.entry("net/minecraft/server/MinecraftServer#runServer()V", "ccf87f66a7577d8e557ce633c64a3b954fcdc3a20cce7aafb3b874d5627daad8"),
            Map.entry("net/minecraft/server/MinecraftServer#createCrashReport(Ljava/lang/Throwable;)Lnet/minecraft/util/crash/CrashReport;", "5cd392103b305126b983e748a0787a9b03af19a2db7fa52325db860da0484de3"),
            Map.entry("net/minecraft/server/MinecraftServer#shouldKeepTicking()Z", "cda74ab4779c5861b5e560fc35228979755af83a39e7c9229f759b4fd33aac43"),
            Map.entry("net/minecraft/server/MinecraftServer#runTasksTillTickEnd()V", "bf86a1e6fe67a390495f884a2a0b2bfeba636f48a1100cfa1612bb207a504cd5"),
            Map.entry("net/minecraft/server/MinecraftServer#loadFavicon()Ljava/util/Optional;", "85d31acba6e71d7107881096ec221ae516e02d6d2f6a612a9fae8ed19ef0bacb"),
            Map.entry("net/minecraft/server/MinecraftServer#getRunDirectory()Ljava/io/File;", "52391eb90260c57ac794806831ef8a0af702a32861ac9fdddd73aa80865b44ac"),
            Map.entry("net/minecraft/server/MinecraftServer#setCrashReport(Lnet/minecraft/util/crash/CrashReport;)V", "dc9ad9e89165444fdba86f5875a3c3404f43b40dc37db6ce32d0dd13200dd9c0"),
            Map.entry("net/minecraft/server/MinecraftServer#exit()V", "25cf91558a8e1133a3e691cec10215b62ac8c30c84fd26ebb4ed88739eceb92a"),
            Map.entry("net/minecraft/server/MinecraftServer#tick(Ljava/util/function/BooleanSupplier;)V", "6ee6f8fcdc13b7f7ffb7ee5a691e49097a49130e3702cb3a937dc2cb5f13151f"),
            Map.entry("net/minecraft/server/MinecraftServer#createMetadata()Lnet/minecraft/server/ServerMetadata;", "743a7bddefb6fd973926ae24c766657295d0d42a610eab1f793098bb34bb3fb2"),
            Map.entry("net/minecraft/server/MinecraftServer#createMetadataPlayers()Lnet/minecraft/server/ServerMetadata$Players;", "373f94f1874935408b316a0e4b5c1e0e8a096a1389af145cbb2d26ed9bcf01fb"),
            Map.entry("net/minecraft/server/MinecraftServer#tickWorlds(Ljava/util/function/BooleanSupplier;)V", "3c01b1c1f336ba408d7649899745c622a093494777c38a929a4fd4c6e14a56bb"),
            Map.entry("net/minecraft/server/MinecraftServer#sendTimeUpdatePackets(Lnet/minecraft/server/world/ServerWorld;)V", "5e04feb8dda40ca689883d69f7b010870304017bc536295c183f1411a5ac3300"),
            Map.entry("net/minecraft/server/MinecraftServer#getFile(Ljava/lang/String;)Ljava/io/File;", "549a936f01c67b77da59f5048ec47395d7c222e582fb1e1a29893a9827a6b544"),
            Map.entry("net/minecraft/server/MinecraftServer#getOverworld()Lnet/minecraft/server/world/ServerWorld;", "2803e3ba662084792391a750453317fab64ffcac709f3ecab2104c3c637f6017"),
            Map.entry("net/minecraft/server/MinecraftServer#getWorlds()Ljava/lang/Iterable;", "499379cbafe59210d44016f5a40c3074c799444a4ec7425453c019e29cf1b260"),
            Map.entry("net/minecraft/server/MinecraftServer#getMaxPlayerCount()I", "f45687201c53adadd5c641719cbc53c36c39d4e769e3e8d48ad91e5aeff01b09"),
            Map.entry("net/minecraft/server/MinecraftServer#addSystemDetails(Lnet/minecraft/util/SystemDetails;)Lnet/minecraft/util/SystemDetails;", "3ba99a5f5d0529020f460587a7971197d594adba202e098e261b2067630ba678"),
            Map.entry("net/minecraft/server/MinecraftServer#addExtraSystemDetails(Lnet/minecraft/util/SystemDetails;)Lnet/minecraft/util/SystemDetails;", "04331a68a5310fe4121b8c83f7fdc11a6a3605e9d18b9938ab8c569cbc4f70c7"),
            Map.entry("net/minecraft/server/MinecraftServer#isDedicated()Z", "a59860365fff33939dbcc172798c1f379390796ea43a4e19ea0e306c4964041b"),
            Map.entry("net/minecraft/server/MinecraftServer#getPlayerManager()Lnet/minecraft/server/PlayerManager;", "647eae8b08cffd33f5e7beec7ec95e8f4cf69544f39632c4451d0e457cf97d11"),
            Map.entry("net/minecraft/server/MinecraftServer#getNetworkIo()Lnet/minecraft/server/ServerNetworkIo;", "c956cd8ed16c335a0783299a0bd7431f3c3dae4cf21e2aa3b6408aeef36b67f9"),
            Map.entry("net/minecraft/server/MinecraftServer#hideOnlinePlayers()Z", "53439fcd54d5dcbb66acf9081ce2342ecbb4a025268389ce5b723c380080895b"),
            Map.entry("net/minecraft/server/MinecraftServer#shouldEnforceSecureProfile()Z", "5062b8247ac0f5a3f6c42818e8360015d7fc8786957a169c6e8524a9d78f2c05"),
            Map.entry("net/minecraft/server/MinecraftServer#getCommandFunctionManager()Lnet/minecraft/server/function/CommandFunctionManager;", "364d73efb1c3c3916eb975f4bd2e8fb6f6e16328b1d73a2b0fde747ad7045290"),
            Map.entry("net/minecraft/server/MinecraftServer#getGameRules()Lnet/minecraft/world/GameRules;", "be175b5602156d414e5f79d719d33f41addd5c7c8b14b56e24ea590e273fa0c1"),
            Map.entry("net/minecraft/server/MinecraftServer#getBossBarManager()Lnet/minecraft/entity/boss/BossBarManager;", "5f1244e9b8b74fe4a38503f6b1ad3d77cdf7c9840e4dd194007914e427e6ce71"),
            Map.entry("net/minecraft/server/MinecraftServer#getTickTime()F", "f79ddf05d2387de77a8c164c1cfb0dbf77c286e86e1f277ea6ee87f8488e0119"),
            Map.entry("net/minecraft/server/MinecraftServer#dumpProperties(Ljava/nio/file/Path;)V", "de9e788d677caa8bebaca83a3fe7ff8a6f18f58f66d51ac556bc3dd94c619108"),
            Map.entry("net/minecraft/server/MinecraftServer#dump(Ljava/nio/file/Path;)V", "eba2cae1f7c2729b1ed8ae97c83c58183487cf2b7859a50a2b1b1230db0e2da6"),
            Map.entry("net/minecraft/server/MinecraftServer#dumpStats(Ljava/nio/file/Path;)V", "fe27bb07f13ee768e6200c28d6c51755cfb06345db999247a43248ef385fa1bc"),
            Map.entry("net/minecraft/server/MinecraftServer#dumpGamerules(Ljava/nio/file/Path;)V", "50b6af1a8577071d0dba3de5b081a55326337c59cb7741a2235c8174e6ba87b7"),
            Map.entry("net/minecraft/server/MinecraftServer#dumpClasspath(Ljava/nio/file/Path;)V", "b2014264e6ed1bb65838fd2dfc3a6a60dffdbd5c8123631592f8c51212a5f010"),
            Map.entry("net/minecraft/server/MinecraftServer#dumpThreads(Ljava/nio/file/Path;)V", "f186e1f8763921d2ea8778327a64d55bc7ee362622553cf392b118e4adea28b0"),
            Map.entry("net/minecraft/server/MinecraftServer#dumpNativeModules(Ljava/nio/file/Path;)V", "0e258ab0d3ce1970ea5731e63f18c9aa86b4e6645378965540051358ef377c12"),
            Map.entry("net/minecraft/server/MinecraftServer#startTickMetrics()V", "6cc954a4d8fb79b4faefe16b2337828515580c0dd69a9406ad7c6a9d4c01ec78"),
            Map.entry("net/minecraft/server/MinecraftServer#endTickMetrics()V", "a4eda6d186dbe3b45411f4ee7bdd000e8e3612c416482caa8307e5c04dee1775"),
            Map.entry("net/minecraft/server/MinecraftServer#forceStopRecorder()V", "ec12a81a7f6fcabf29b99a8cc7de98571d42c987ce77ffcab3417639ea5d182b"),
            Map.entry("net/minecraft/server/MinecraftServer#getRegistryManager()Lnet/minecraft/registry/DynamicRegistryManager$Immutable;", "acb8ccac8d32f80eb76e46713bddff3e3eb94eb6086771805ed7659fc9c2abf6"),
            Map.entry("net/minecraft/server/MinecraftServer#method_37370(Ljava/nio/file/Path;)V", "617b0b57770a6089682c8d5c2b9a1c7870f7f7d84d49880672fa5b09208ee2ac"),
            Map.entry("net/minecraft/server/MinecraftServer#method_37328(Ljava/nio/file/Path;)V", "61b8af84f59fa59e14ce5a2430ac687f79fcd8907e05b97f2e66c84f1fa072b1"),
            Map.entry("net/minecraft/server/MinecraftServer#method_38580(Lnet/minecraft/util/WinNativeModuleUtil$NativeModule;)Ljava/lang/String;", "e4c3c673fd416694991f4a716b694725cd5bc84d3efc909949a50ff838ba50da"),
            Map.entry("net/minecraft/server/MinecraftServer#method_37325()Ljava/lang/String;", "e76b60b53bd5ddb1200a528f867e12fb5a57fa8375e3770a59f381c768083842"),
            Map.entry("net/minecraft/server/MinecraftServer#method_41237()Ljava/lang/String;", "69616e745e3aec6eed96b0aaafb976e0c53982a293065ea135040ddf668c8e50"),
            Map.entry("net/minecraft/server/MinecraftServer#method_46222()Ljava/lang/String;", "e4c8f89a20c4865961e5629a63213d725414427e6f6acf3e96dbcbe49cc17f5e"),
            Map.entry("net/minecraft/server/MinecraftServer#method_46223()Ljava/lang/String;", "7e486fbfccaffb4596e41947d83f2dd1366cdf301d1b645aa09b96bdee0734ec"),
            Map.entry("net/minecraft/server/MinecraftServer#method_46220(Lnet/minecraft/resource/ResourcePackProfile;)Ljava/lang/String;", "9a09c179fdbc1fd5e886721cd2290d47915e3c8c044666a42454b21f9fc1c635"),
            Map.entry("net/minecraft/server/MinecraftServer#method_37327()Ljava/lang/String;", "a38979fda81aa78d4a377aa573337100d1c24e7d62fedfaf6ae1128edf604985"),
            Map.entry("net/minecraft/server/MinecraftServer#method_39965()Ljava/lang/String;", "c50cf42061e4cc8005754fa469e638102392f8b2fcb755f7e2d5e5ba5130df5a"),
            Map.entry("net/minecraft/server/MinecraftServer#method_3733(Lnet/minecraft/server/world/ServerWorld;)Ljava/lang/String;", "44aa8d9c7bf57a2718d5db10e2ba3375b070df4f1de93dfe4138cddc62e5cf34"),
            Map.entry("net/minecraft/server/MinecraftServer#method_49387(Ljava/nio/file/Path;)Ljava/util/Optional;", "b6f233041d2411eb66ac71d04157a83d66d535de73b220b0dd9886fa440665ce"),
            Map.entry("net/minecraft/server/MinecraftServer#method_49383()Ljava/util/Optional;", "d1f0f1582efa6841353ba00a0c97ab0fb9c77793bd6d64eddb7eb19c98c4c9bf"),
            Map.entry("net/minecraft/server/MinecraftServer#method_49388(Ljava/nio/file/Path;)Z", "dcf2c533f5a155b174c13ab4c0294c7cddd69bb7bd40ff7f15504452dbc20d3d"),
            Map.entry("net/minecraft/server/MinecraftServer#method_49389(Ljava/nio/file/Path;)Z", "4fc81d7e5a5da8ae287cb096169615d299ce4494df590fb90fc67877385ce46e"),
            Map.entry("net/minecraft/server/MinecraftServer#isMainThread()Z", "ef67f0f152bcaaa674fd8b4c96ed01b6d1eab86aba70cbc19d81147a3fd77bea"),
            Map.entry("net/minecraft/server/MinecraftServer#method_40055()Z", "00aa39e62b2e6a15646af0cee63c83873c319bb2349eec4fd1ca95d75f1d740d"),
            Map.entry("net/minecraft/server/MinecraftServer#method_40056(Lnet/minecraft/server/world/ServerWorld;)Z", "039223f7ec00ee26998c14688ca7a9149ae6f33d78f8c3609731bc55f8759a1d"),
            Map.entry("net/minecraft/server/MinecraftServer#method_3854(Ljava/lang/Thread;Ljava/lang/Throwable;)V", "b171ac6a64c82bb70e001ebb614af3b57b40f50aad549f1257b78e6a35106f8c"),
            Map.entry("net/minecraft/server/MinecraftServer#method_29739(Ljava/util/concurrent/atomic/AtomicReference;)V", "a162965c6d16c545e69e2642a3c3c162d0b80586bde8ca0a054baa8b84b764a7"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-gametest-api-v1$tickWorlds(Ljava/util/function/BooleanSupplier;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "8e09ba5c5b31403f0c7c989f3855301821983501c9ac297185dc23803a752b89"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$beforeSetupServer(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "a57ca1b4549718c009667fded52a13b9a17daee474084cde36573aab31717369"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$afterSetupServer(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "62cafe37146652aa00eb7f191c0ee5636ff4b704ae505dc3069f5e277fc68c5f"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$beforeShutdownServer(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "0f7c02dd017d2693869a537b1557c0f383e07f79892f9f2692bab4783307fd01"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$afterShutdownServer(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "93575e6abd791bc059472fe3d6585f7e3d7a01504092ba77645b833533239cdf"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$onStartTick(Ljava/util/function/BooleanSupplier;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "72f28e75740e7e5bf3b02d8b40b24ca4b3b975ee11579080bbfef2e924c884f3"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$onEndTick(Ljava/util/function/BooleanSupplier;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "a7b6114df7a694d990f10abdab84f7baf6f644838f8f5b91451d2c50cf4c808a"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-lifecycle-events-v1$onUnloadWorldAtShutdown(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;Ljava/util/Iterator;Lnet/minecraft/server/world/ServerWorld;)V", "33cd1886ff595c6e1b4962680766995b1c22b62ba1a2a531cb9ba1f4dcaa73b2"),
            Map.entry("net/minecraft/server/MinecraftServer#handler$<mixin>$fabric-registry-sync-v0$beforeSetupServer(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", "f46b2cf9a2f8105ec15f2db2389ef2206a2f4d94efb3eb43cc2c0faea415cc2d"),
            Map.entry(key(LEVEL_STORAGE, "createSession", CREATE_SESSION_DESCRIPTOR),
                    "5d894d88ff62ea0e683dd465dc0ea1cc3d00f335367691f0d43efccbce7241bc"),
            Map.entry(key(SERVER_SHUTDOWN_HOOK, "<init>", SHUTDOWN_HOOK_CONSTRUCTOR_DESCRIPTOR),
                    "652007c3d374e691cedc10ca538be07bc49be7f921cdcc9f23811a77833c870c"),
            Map.entry(key(SERVER_SHUTDOWN_HOOK, "run", "()V"),
                    "476206db896808b04baf0d3402976f5335cc61266f741ee2382a7389d000b88a"),
            Map.entry(key(SERVER_MAIN, "main", SERVER_MAIN_DESCRIPTOR),
                    "d3bfc49ff4d261de308df5979e5ceed84e080bdf24e5ce391749b3e11fce2479"),
            Map.entry(key(SERVER_MAIN, "method_29734", MAIN_FACTORY_METHOD_DESCRIPTOR),
                    "180051c3975af185ada506968381daa46f255e13acabf8729fbfe4e61ff5939a"),
            Map.entry(key(SERVER_MAIN, "method_28126", "()Z"),
                    "3b71e88cd804091ca58c602567207a5122cf1566ab1f718fbaecdbb506687fe9"),
            Map.entry(key(SERVER_MAIN,
                            "method_43612",
                            "(Lnet/minecraft/server/SaveLoading$ServerConfig;"
                                    + "Lnet/minecraft/world/level/storage/LevelStorage$Session;Ljoptsimple/OptionSet;"
                                    + "Ljoptsimple/OptionSpec;Lnet/minecraft/server/dedicated/ServerPropertiesLoader;"
                                    + "Ljoptsimple/OptionSpec;Ljava/util/concurrent/Executor;)"
                                    + "Ljava/util/concurrent/CompletableFuture;"),
                    "fc512cd5b12a59b2ecffdfd7d1c6820203444f15c734d97dd1144dc4974fb357"),
            Map.entry(key(SERVER_MAIN,
                            "method_43613",
                            "(Lnet/minecraft/world/level/storage/LevelStorage$Session;Ljoptsimple/OptionSet;"
                                    + "Ljoptsimple/OptionSpec;Lnet/minecraft/server/dedicated/ServerPropertiesLoader;"
                                    + "Ljoptsimple/OptionSpec;Lnet/minecraft/server/SaveLoading$LoadContextSupplierContext;)"
                                    + "Lnet/minecraft/server/SaveLoading$LoadContext;"),
                    "507569372176feb131832538335f7bdfa56a3ada29ceb8343b265f740d4591df"),
            Map.entry(key(SERVER_MAIN, "writePidFile", "(Ljava/nio/file/Path;)V"),
                    "09ce6ef8b26edd0545b88d1cf082389bb164df17d85a325e5e98973b11f44c13"),
            Map.entry(key(SERVER_MAIN,
                            "createServerConfig",
                            "(Lnet/minecraft/server/dedicated/ServerPropertiesHandler;"
                                    + "Lnet/minecraft/world/level/storage/LevelStorage$Session;Z"
                                    + "Lnet/minecraft/resource/ResourcePackManager;)"
                                    + "Lnet/minecraft/server/SaveLoading$ServerConfig;"),
                    "75cd939caf25c6fe1f609707e020a2397b4e8cc06e0ca16e8149dce643f42313"),
            Map.entry(key(SERVER_MAIN,
                            "forceUpgradeWorld",
                            "(Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                                    + "Lcom/mojang/datafixers/DataFixer;ZLjava/util/function/BooleanSupplier;"
                                    + "Lnet/minecraft/registry/Registry;)V"),
                    "b0ca827ca865b862e4aabc5a2e51056f58bcdffa158cca397d84eba66a0b4d47"),
            Map.entry(key(SERVER_MAIN,
                            "handler$<mixin>$fabric-data-generation-api-v1$main",
                            "([Ljava/lang/String;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"),
                    "76606d7990f731b9e0c319759fcb4490c8205a58d41424d31afdbe1301aa7e5a"),
            Map.entry(key(SERVER_MAIN,
                            "redirect$<mixin>$fabric-gametest-api-v1$isEulaAgreedTo",
                            "(Lnet/minecraft/server/dedicated/EulaReader;)Z"),
                    "71e33d86fc194e5690e66e32314f24fc24b8e74610a01089177b2e3be8a90bf7"),
            Map.entry(key(SERVER_MAIN,
                            "handler$<mixin>$fabric-gametest-api-v1$main",
                            "([Ljava/lang/String;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;"
                                    + "Ljoptsimple/OptionParser;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;"
                                    + "Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;"
                                    + "Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;"
                                    + "Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;"
                                    + "Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;"
                                    + "Ljoptsimple/OptionSpec;Ljoptsimple/OptionSpec;Ljoptsimple/OptionSet;"
                                    + "Ljava/nio/file/Path;Lnet/minecraft/server/dedicated/ServerPropertiesLoader;"
                                    + "Ljava/nio/file/Path;Lnet/minecraft/server/dedicated/EulaReader;Ljava/io/File;"
                                    + "Lnet/minecraft/util/ApiServices;Ljava/lang/String;"
                                    + "Lnet/minecraft/world/level/storage/LevelStorage;"
                                    + "Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                                    + "Lnet/minecraft/world/level/storage/LevelSummary;Z"
                                    + "Lnet/minecraft/resource/ResourcePackManager;)V"),
                    "d37ee5713e34766474ccdd616e4476e5840b7e4ede66e6f41001f74cf0e5b174"),
            Map.entry(key(SERVER_MAIN,
                            "handler$<mixin>$fabric-gametest-api-v1$exitOnError",
                            "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V"),
                    "f15ec47d59dabc72c4852d710b903f4fc35de57238c18d2245bd9b850d68fbc2"));
    // These are final Knot post-Mixin fingerprints for the supported Minecraft 1.20.1 / Fabric profile.
    // Fabric access widening and its resource-loader Mixin intentionally make these classes differ
    // from the raw Loom game-JAR resources used by unit tests.
    private static final Map<String, String> PINNED_FULL_CLASS_FINGERPRINTS = Map.ofEntries(
            Map.entry(ABSTRACT_PROPERTIES_HANDLER, "f0786d51e6ae6c40cf9123edb52393b26b3a520d84aa6aeaf6bcbbc151fe2dbe"),
            Map.entry(SERVER_PROPERTIES_HANDLER, "89c03bed8e76fe883a5f3fc9427d5ee536165b0d4807aba51f45987c12c6d4f3"),
            Map.entry(SERVER_PROPERTIES_LOADER, "643e47034e9276266e900c4d1d26bc86abb74b4813509125e864b5b3a28e83fb"),
            Map.entry(SERVER_WORLD_GEN_PROPERTIES, "4b6e269acff28050f0fa3c308c0685dca7d9a5e78f43210116d38b64f3647c8f"),
            Map.entry(SERVER_PROPERTY_ACCESSOR, "01be3c3035b7355f5f1342eb174247aa08746c29b9ea6a6189f1206a93d358a1"),
            Map.entry(SERVER_RESOURCE_PACK_PROPERTIES, "353eb4718bf51132b0b47c985407b51716ba4662315fcea0f50e9c6758853071"),
            Map.entry(DATA_PACK_SETTINGS, "7e5cf1d1beed16eaf23fab9aa8f80693cf783145f3d043e08e156420bc90fd2f"),
            Map.entry(GENERATOR_OPTIONS, "a6355e84c6e46406eac2f4f5829d4a0baf0e22abc00776cc2f6ecc6569ecbcb5"),
            Map.entry(LEVEL_STORAGE_SESSION, "ad68e7f0b3085f9a744597d5f932c62194d203e977784d115a2dc07b8b947c07"),
            Map.entry(LEVEL_STORAGE_LEVEL_SAVE, "6c073a03cd1ddb5e1ca7cbd831f07c4cf5d4f306af395b7d0f3eecf33526c8db"),
            Map.entry(SESSION_LOCK, "bc86a1d8a7e2901d9e2a751c3aa3511da4647a49c64aae70aebd5b48ba39a96f"));
    private static final Map<String, List<String>> PINNED_READINESS_METHOD_CLOSURE_ROOTS = Map.of(
            MINECRAFT_SERVER, List.of(key(MINECRAFT_SERVER, "loadWorld", "()V")),
            SERVER_NETWORK_IO, List.of(key(SERVER_NETWORK_IO, "bind", "(Ljava/net/InetAddress;I)V")));
    // These hashes cover each root and every same-class method reachable from it after Mixin.
    // Updating the pinned Minecraft/loader profile requires reviewing the resulting closure.
    private static final Map<String, String> PINNED_READINESS_METHOD_CLOSURE_FINGERPRINTS = Map.of(
            MINECRAFT_SERVER, "8f1c94a1c29e2a6b6d6d76bdebeeea16d275dd7e74ce9a651d72a84d5fee7fd2",
            SERVER_NETWORK_IO, "b6f7ae1ffbb6c17e7a45ac2d5c6c31f1a8271d7c6b640f974e69b96e7522dee2");
    private static final Map<String, List<String>> PINNED_CALL_GRAPH_ROOTS = Map.of(
            MINECRAFT_SERVER,
            List.of(
                    key(MINECRAFT_SERVER, "stop", "(Z)V"),
                    key(MINECRAFT_SERVER, "runServer", "()V"),
                    key(MINECRAFT_SERVER, "shutdown", "()V"),
                    key(MINECRAFT_SERVER, "save", "(ZZZ)Z"),
                    key(MINECRAFT_SERVER, "startServer", START_SERVER_DESCRIPTOR)),
            SERVER_MAIN,
            List.of(key(SERVER_MAIN, "main", SERVER_MAIN_DESCRIPTOR)));

    private PinnedMinecraft1201Methods() {}

    static boolean isReadinessClass(String className) {
        return LEVEL_STORAGE.equals(className)
                || LEVEL_STORAGE_SESSION.equals(className)
                || LEVEL_STORAGE_LEVEL_SAVE.equals(className)
                || SESSION_LOCK.equals(className)
                || MINECRAFT_SERVER.equals(className)
                || SERVER_NETWORK_IO.equals(className)
                || ABSTRACT_PROPERTIES_HANDLER.equals(className)
                || SERVER_PROPERTIES_HANDLER.equals(className)
                || SERVER_PROPERTIES_LOADER.equals(className)
                || SERVER_WORLD_GEN_PROPERTIES.equals(className)
                || SERVER_PROPERTY_ACCESSOR.equals(className)
                || SERVER_RESOURCE_PACK_PROPERTIES.equals(className)
                || DATA_PACK_SETTINGS.equals(className)
                || GENERATOR_OPTIONS.equals(className)
                || DEDICATED_SERVER.equals(className)
                || SERVER_MAIN.equals(className)
                || SERVER_SHUTDOWN_HOOK.equals(className);
    }

    static boolean matchesPinnedReadinessMethods(String className, byte[] classBytes) {
        if (SERVER_MAIN.equals(className)) {
            // Main is pinned after the fixed Fabric Mixin set has transformed it.
            // Those trusted callbacks add early-exit control-flow edges, so checking
            // the vanilla CFG here would reject the exact post-Mixin class we pin.
            // The complete Main closure (including those callbacks and factory
            // targets) is compared byte-for-byte through canonical fingerprints.
            return matchesPinnedClassFingerprints(className, classBytes);
        }
        return matchesPinnedClassFingerprints(className, classBytes);
    }

    private static boolean matchesPinnedClassFingerprints(String className, byte[] classBytes) {
        Map<String, String> expected = expectedFingerprintsForClass(className);
        try {
            return fingerprintsForClass(className, classBytes).equals(expected);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    static Map<String, String> expectedFingerprintsForClass(String className) {
        String pinnedFullClassFingerprint = PINNED_FULL_CLASS_FINGERPRINTS.get(className);
        if (pinnedFullClassFingerprint != null) {
            return Map.of(fullClassKey(className), pinnedFullClassFingerprint);
        }
        Map<String, String> expected = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : PINNED_FINGERPRINTS.entrySet()) {
            if (entry.getKey().startsWith(className + "#")) {
                expected.put(entry.getKey(), entry.getValue());
            }
        }
        String closureFingerprint = PINNED_READINESS_METHOD_CLOSURE_FINGERPRINTS.get(className);
        if (closureFingerprint != null) {
            expected.put(readinessClosureKey(className), closureFingerprint);
        }
        return expected;
    }

    static boolean matchesPinnedReadinessMethods(
            String className, byte[] classBytes, Map<String, String> expectedFingerprints) {
        if (expectedFingerprints == null || expectedFingerprints.isEmpty()) return false;
        if (DEDICATED_SERVER.equals(className)
                && declaresMethod(classBytes, DEDICATED_SERVER, "loadWorld", "()V")) {
            return false;
        }
        try {
            return fingerprintsForClass(className, classBytes).equals(expectedFingerprints);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    static boolean declaresMethod(byte[] classBytes, String expectedClassName, String methodName, String descriptor) {
        if (classBytes == null || classBytes.length == 0) return false;
        ClassNode type = new ClassNode(Opcodes.ASM9);
        try {
            new ClassReader(classBytes).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        if (!expectedClassName.equals(type.name)) return false;
        return type.methods.stream().anyMatch(method -> methodName.equals(method.name) && descriptor.equals(method.desc));
    }

    static boolean hasShutdownHookRegistration(byte[] classBytes) {
        if (classBytes == null || classBytes.length == 0) return false;
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(classBytes).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!SERVER_MAIN.equals(type.name)) return false;
        List<MethodNode> mains = type.methods.stream()
                .filter(method -> "main".equals(method.name) && SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .toList();
        if (mains.size() != 1 || (mains.get(0).access & Opcodes.ACC_STATIC) == 0) return false;

        List<AbstractInsnNode> instructions = new ArrayList<>();
        Map<LabelNode, Integer> labelTargets = new IdentityHashMap<>();
        int instructionIndex = 0;
        for (AbstractInsnNode instruction = mains.get(0).instructions.getFirst();
                instruction != null;
                instruction = instruction.getNext()) {
            if (instruction instanceof LabelNode label) {
                labelTargets.put(label, instructionIndex);
            }
            if (instruction.getOpcode() >= 0) instructions.add(instruction);
            if (instruction.getOpcode() >= 0) instructionIndex++;
        }
        int hookAllocations = 0;
        int hookConstructors = 0;
        int serverStartCalls = 0;
        int runtimeLookups = 0;
        int hookRegistrations = 0;
        int hookStoreIndex = -1;
        int hookLocal = -1;
        int serverStartIndex = -1;
        int registrationIndex = -1;
        int serverStoreIndex = -1;
        int serverLocal = -1;
        for (int index = 0; index < instructions.size(); index++) {
            AbstractInsnNode instruction = instructions.get(index);
            if (isMethodCall(
                    instruction,
                    Opcodes.INVOKESTATIC,
                    "net/minecraft/server/MinecraftServer",
                    "startServer",
                    START_SERVER_DESCRIPTOR)) {
                serverStartCalls++;
                serverStartIndex = index;
                if (index + 2 >= instructions.size()
                        || !(instructions.get(index + 1) instanceof TypeInsnNode dedicatedCast)
                        || dedicatedCast.getOpcode() != Opcodes.CHECKCAST
                        || !DEDICATED_SERVER.equals(dedicatedCast.desc)
                        || !(instructions.get(index + 2) instanceof VarInsnNode serverStore)
                        || serverStore.getOpcode() != Opcodes.ASTORE) {
                    return false;
                }
                serverStoreIndex = index + 2;
                serverLocal = serverStore.var;
            }
            if (instruction instanceof TypeInsnNode typeInstruction
                    && typeInstruction.getOpcode() == Opcodes.NEW
                    && SERVER_SHUTDOWN_HOOK.equals(typeInstruction.desc)) {
                hookAllocations++;
                if (index + 5 >= instructions.size()
                        || !isInstruction(instructions.get(index + 1), Opcodes.DUP)
                        || !(instructions.get(index + 2) instanceof LdcInsnNode nameConstant)
                        || !(nameConstant.cst instanceof String threadName)
                        || !"Server Shutdown Thread".equals(threadName)
                        || !(instructions.get(index + 3) instanceof VarInsnNode serverLoad)
                        || serverLoad.getOpcode() != Opcodes.ALOAD
                        || serverStartCalls != 1
                        || serverStoreIndex < 0
                        || serverStoreIndex >= index
                        || serverLoad.var != serverLocal
                        || !isMethodCall(
                                instructions.get(index + 4),
                                Opcodes.INVOKESPECIAL,
                                SERVER_SHUTDOWN_HOOK,
                                "<init>",
                                SHUTDOWN_HOOK_CONSTRUCTOR_DESCRIPTOR)
                        || !(instructions.get(index + 5) instanceof VarInsnNode hookStore)
                        || hookStore.getOpcode() != Opcodes.ASTORE) {
                    return false;
                }
                hookConstructors++;
                hookStoreIndex = index + 5;
                hookLocal = hookStore.var;
                for (int between = serverStoreIndex + 1; between < index; between++) {
                    AbstractInsnNode candidate = instructions.get(between);
                    int opcode = candidate.getOpcode();
                    if ((candidate instanceof VarInsnNode localStore
                                    && localStore.getOpcode() == Opcodes.ASTORE
                                    && localStore.var == serverLocal)
                            || candidate instanceof org.objectweb.asm.tree.JumpInsnNode
                            || candidate instanceof org.objectweb.asm.tree.TableSwitchInsnNode
                            || candidate instanceof org.objectweb.asm.tree.LookupSwitchInsnNode
                            || opcode == Opcodes.ATHROW
                            || opcode == Opcodes.RETURN) {
                        return false;
                    }
                }
            }
            if (isMethodCall(
                    instruction,
                    Opcodes.INVOKESTATIC,
                    "java/lang/Runtime",
                    "getRuntime",
                    "()Ljava/lang/Runtime;")) {
                if (registrationIndex < 0) runtimeLookups++;
            }
            if (isMethodCall(
                    instruction,
                    Opcodes.INVOKEVIRTUAL,
                    "java/lang/Runtime",
                    "addShutdownHook",
                    "(Ljava/lang/Thread;)V")) {
                hookRegistrations++;
                registrationIndex = index;
                if (index < 2
                        || !(instructions.get(index - 1) instanceof VarInsnNode hookLoad)
                        || hookLoad.getOpcode() != Opcodes.ALOAD
                        || hookLoad.var != hookLocal
                        || !isMethodCall(
                                instructions.get(index - 2),
                                Opcodes.INVOKESTATIC,
                                "java/lang/Runtime",
                                "getRuntime",
                                "()Ljava/lang/Runtime;")
                        || hookStoreIndex < 0
                        || hookStoreIndex >= index) {
                    return false;
                }
                for (int between = hookStoreIndex + 1; between < index - 2; between++) {
                    AbstractInsnNode candidate = instructions.get(between);
                    int opcode = instructions.get(between).getOpcode();
                    if ((candidate instanceof VarInsnNode localStore
                                    && localStore.getOpcode() == Opcodes.ASTORE
                                    && localStore.var == hookLocal)
                            || candidate instanceof JumpInsnNode
                            || candidate instanceof TableSwitchInsnNode
                            || candidate instanceof LookupSwitchInsnNode
                            || opcode == Opcodes.ATHROW
                            || opcode == Opcodes.RETURN) {
                        return false;
                    }
                }
            }
        }
        if (serverStartIndex < 0 || registrationIndex <= serverStartIndex) return false;
        if (!allSuccessfulStartupPathsRegisterHook(
                instructions, labelTargets, serverStartIndex, registrationIndex)) return false;
        int overlappingStartupHandlers = 0;
        for (org.objectweb.asm.tree.TryCatchBlockNode handler : mains.get(0).tryCatchBlocks) {
            Integer protectedStart = labelTargets.get(handler.start);
            Integer protectedEnd = labelTargets.get(handler.end);
            Integer target = labelTargets.get(handler.handler);
            if (protectedStart == null || protectedEnd == null || target == null
                    || (target >= serverStartIndex && target <= registrationIndex)) {
                return false;
            }
            if (protectedStart <= registrationIndex && protectedEnd > serverStartIndex) {
                // Vanilla 1.20.1 has one broad Exception handler around startServer and
                // addShutdownHook. Admit only its exact fatal-log-and-return handler;
                // transformServerMainStartup narrows this edge and adds server cleanup.
                if (++overlappingStartupHandlers != 1
                        || protectedStart >= serverStartIndex
                        || protectedEnd <= registrationIndex
                        || target <= registrationIndex
                        || !"java/lang/Exception".equals(handler.type)
                        || !isPinnedMainStartupFailureHandler(instructions, target)) {
                    return false;
                }
            }
        }
        return serverStartCalls == 1
                && hookAllocations == 1
                && hookConstructors == 1
                && runtimeLookups == 1
                && hookRegistrations == 1;
    }

    private static boolean isPinnedMainStartupFailureHandler(
            List<AbstractInsnNode> instructions, int target) {
        if (target < 0 || target + 6 >= instructions.size()
                || !(instructions.get(target) instanceof VarInsnNode exceptionStore)
                || exceptionStore.getOpcode() != Opcodes.ASTORE
                || !(instructions.get(target + 1) instanceof FieldInsnNode logger)
                || logger.getOpcode() != Opcodes.GETSTATIC
                || !SERVER_MAIN.equals(logger.owner)
                || !"LOGGER".equals(logger.name)
                || !"Lorg/slf4j/Logger;".equals(logger.desc)
                || !(instructions.get(target + 2) instanceof FieldInsnNode marker)
                || marker.getOpcode() != Opcodes.GETSTATIC
                || !"com/mojang/logging/LogUtils".equals(marker.owner)
                || !"FATAL_MARKER".equals(marker.name)
                || !"Lorg/slf4j/Marker;".equals(marker.desc)
                || !(instructions.get(target + 3) instanceof LdcInsnNode message)
                || !"Failed to start the minecraft server".equals(message.cst)
                || !(instructions.get(target + 4) instanceof VarInsnNode exceptionLoad)
                || exceptionLoad.getOpcode() != Opcodes.ALOAD
                || exceptionLoad.var != exceptionStore.var
                || !isMethodCall(
                        instructions.get(target + 5),
                        Opcodes.INVOKEINTERFACE,
                        "org/slf4j/Logger",
                        "error",
                        "(Lorg/slf4j/Marker;Ljava/lang/String;Ljava/lang/Throwable;)V")
                || !(instructions.get(target + 6) instanceof InsnNode returnInstruction)) {
            return false;
        }
        return returnInstruction.getOpcode() == Opcodes.RETURN;
    }

    private static boolean allSuccessfulStartupPathsRegisterHook(
            List<AbstractInsnNode> instructions,
            Map<LabelNode, Integer> labelTargets,
            int serverStartIndex,
            int registrationIndex) {
        ArrayDeque<MainFlowState> pending = new ArrayDeque<>();
        Set<MainFlowState> visited = new LinkedHashSet<>();
        Map<MainFlowState, Set<MainFlowState>> edges = new LinkedHashMap<>();
        pending.add(new MainFlowState(0, false));
        while (!pending.isEmpty()) {
            MainFlowState input = pending.removeFirst();
            boolean serverStarted = input.serverStarted() || input.instructionIndex() == serverStartIndex;
            MainFlowState state = new MainFlowState(input.instructionIndex(), serverStarted);
            if (!visited.add(state)) continue;
            int index = state.instructionIndex();
            if (index == registrationIndex) {
                if (!serverStarted) return false;
                edges.put(state, Set.of());
                continue;
            }
            if (index < 0 || index >= instructions.size()) {
                if (serverStarted) return false;
                edges.put(state, Set.of());
                continue;
            }
            AbstractInsnNode instruction = instructions.get(index);
            int opcode = instruction.getOpcode();
            if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                if (serverStarted) return false;
                edges.put(state, Set.of());
                continue;
            }
            if (opcode == Opcodes.ATHROW) {
                // A failed startup cannot become ready. Caught startup exceptions
                // are separately restricted to Main's pinned fatal-error handler.
                edges.put(state, Set.of());
                continue;
            }
            if (opcode == Opcodes.RET || opcode == Opcodes.JSR) return false;

            Set<Integer> successors = new LinkedHashSet<>();
            if (instruction instanceof JumpInsnNode jump) {
                Integer target = labelTargets.get(jump.label);
                if (target == null) return false;
                successors.add(target);
                if (opcode != Opcodes.GOTO) successors.add(index + 1);
            } else if (instruction instanceof TableSwitchInsnNode tableSwitch) {
                Integer defaultTarget = labelTargets.get(tableSwitch.dflt);
                if (defaultTarget == null) return false;
                successors.add(defaultTarget);
                for (LabelNode targetLabel : tableSwitch.labels) {
                    Integer target = labelTargets.get(targetLabel);
                    if (target == null) return false;
                    successors.add(target);
                }
            } else if (instruction instanceof LookupSwitchInsnNode lookupSwitch) {
                Integer defaultTarget = labelTargets.get(lookupSwitch.dflt);
                if (defaultTarget == null) return false;
                successors.add(defaultTarget);
                for (LabelNode targetLabel : lookupSwitch.labels) {
                    Integer target = labelTargets.get(targetLabel);
                    if (target == null) return false;
                    successors.add(target);
                }
            } else {
                successors.add(index + 1);
            }

            Set<MainFlowState> outgoing = new LinkedHashSet<>();
            for (int successor : successors) {
                MainFlowState next = new MainFlowState(successor, serverStarted);
                outgoing.add(next);
                pending.addLast(next);
            }
            edges.put(state, outgoing);
        }

        Map<MainFlowState, Integer> inDegree = new LinkedHashMap<>();
        for (MainFlowState state : edges.keySet()) {
            if (state.serverStarted() && state.instructionIndex() != registrationIndex) {
                inDegree.put(state, 0);
            }
        }
        for (Map.Entry<MainFlowState, Set<MainFlowState>> edge : edges.entrySet()) {
            if (!inDegree.containsKey(edge.getKey())) continue;
            for (MainFlowState target : edge.getValue()) {
                if (inDegree.containsKey(target)) inDegree.compute(target, (ignored, degree) -> degree + 1);
            }
        }
        ArrayDeque<MainFlowState> acyclic = new ArrayDeque<>();
        inDegree.forEach((state, degree) -> {
            if (degree == 0) acyclic.addLast(state);
        });
        int removed = 0;
        while (!acyclic.isEmpty()) {
            MainFlowState state = acyclic.removeFirst();
            removed++;
            for (MainFlowState target : edges.getOrDefault(state, Set.of())) {
                Integer degree = inDegree.get(target);
                if (degree == null) continue;
                int nextDegree = degree - 1;
                inDegree.put(target, nextDegree);
                if (nextDegree == 0) acyclic.addLast(target);
            }
        }
        return removed == inDegree.size();
    }

    private record MainFlowState(int instructionIndex, boolean serverStarted) {}

    private static boolean isInstruction(AbstractInsnNode instruction, int opcode) {
        return instruction instanceof InsnNode && instruction.getOpcode() == opcode;
    }

    private static boolean isMethodCall(
            AbstractInsnNode instruction, int opcode, String owner, String name, String descriptor) {
        return instruction instanceof MethodInsnNode method
                && method.getOpcode() == opcode
                && owner.equals(method.owner)
                && name.equals(method.name)
                && descriptor.equals(method.desc);
    }

    static Map<String, String> fingerprintsForClass(String className, byte[] classBytes) {
        if (PINNED_FULL_CLASS_FINGERPRINTS.containsKey(className)) {
            return Map.of(fullClassKey(className), fingerprintWholeClass(className, classBytes));
        }
        List<String> methods = PINNED_FINGERPRINTS.keySet().stream()
                .filter(key -> key.startsWith(className + "#"))
                .toList();
        if (methods.isEmpty()
                && !PINNED_READINESS_METHOD_CLOSURE_ROOTS.containsKey(className)) {
            throw new IllegalArgumentException("no pinned readiness methods for " + className);
        }
        List<String> roots = PINNED_CALL_GRAPH_ROOTS.get(className);
        if (roots != null) methods = includeMixinHelpersCalledBy(classBytes, className, roots);
        Map<String, String> fingerprints = new LinkedHashMap<>(fingerprintMethods(classBytes, methods));
        List<String> readinessRoots = PINNED_READINESS_METHOD_CLOSURE_ROOTS.get(className);
        if (readinessRoots != null) {
            List<String> readinessMethods = includeMixinHelpersCalledBy(classBytes, className, readinessRoots);
            fingerprints.put(readinessClosureKey(className), fingerprintMethodClosure(classBytes, readinessMethods));
        }
        return fingerprints;
    }

    private static String readinessClosureKey(String className) {
        return className + "#<readiness-closure>()V";
    }

    private static String fingerprintMethodClosure(byte[] classBytes, List<String> methods) {
        Map<String, String> fingerprints = fingerprintMethods(classBytes, methods);
        StringBuilder canonical = new StringBuilder();
        fingerprints.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            appendCanonicalPart(canonical, entry.getKey());
            appendCanonicalPart(canonical, entry.getValue());
        });
        return digest(canonical.toString());
    }

    private static String fingerprintWholeClass(String expectedClassName, byte[] classBytes) {
        if (classBytes == null || classBytes.length == 0) {
            throw new IllegalArgumentException("class bytes are empty");
        }
        ClassReader reader = new ClassReader(classBytes);
        ClassNode type = new ClassNode(Opcodes.ASM9);
        reader.accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!expectedClassName.equals(type.name)) {
            throw new IllegalArgumentException("pinned Minecraft class name does not match its bytes");
        }

        List<String> methodKeys = new ArrayList<>(type.methods.size());
        Set<String> uniqueMethodKeys = new HashSet<>();
        for (MethodNode method : type.methods) {
            String methodKey = key(expectedClassName, normalizeMixinMethodName(method.name), method.desc);
            if (!uniqueMethodKeys.add(methodKey)) {
                throw new IllegalArgumentException("Mixin method-name normalization is ambiguous: " + methodKey);
            }
            methodKeys.add(methodKey);
        }
        if (methodKeys.isEmpty()) {
            throw new IllegalArgumentException("world path class has no methods");
        }

        List<String> canonicalFields = type.fields.stream()
                .map(PinnedMinecraft1201Methods::canonicalField)
                .sorted()
                .toList();
        Map<String, String> methodFingerprints = fingerprintMethods(classBytes, methodKeys);
        List<String> canonicalMethods = methodFingerprints.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .sorted()
                .toList();

        StringBuilder canonical = new StringBuilder();
        appendCanonicalPart(canonical, "version=" + reader.readInt(4));
        appendCanonicalPart(canonical, "access=" + type.access);
        appendCanonicalPart(canonical, "name=" + type.name);
        appendCanonicalPart(canonical, "signature=" + String.valueOf(type.signature));
        appendCanonicalPart(canonical, "super=" + String.valueOf(type.superName));
        appendCanonicalPart(canonical, "interfaces=" + String.join(",", type.interfaces));
        for (String field : canonicalFields) appendCanonicalPart(canonical, "field=" + field);
        for (String method : canonicalMethods) appendCanonicalPart(canonical, "method=" + method);
        return digest(canonical.toString());
    }

    private static String canonicalField(FieldNode field) {
        StringBuilder canonical = new StringBuilder();
        appendCanonicalPart(canonical, Integer.toString(field.access));
        appendCanonicalPart(canonical, field.name);
        appendCanonicalPart(canonical, field.desc);
        appendCanonicalPart(canonical, String.valueOf(field.signature));
        appendCanonicalPart(canonical, canonicalFieldValue(field.value));
        return canonical.toString();
    }

    private static String canonicalFieldValue(Object value) {
        if (value == null) return "null";
        return value.getClass().getName() + ":" + value;
    }

    private static String fullClassKey(String className) {
        return className + "#<full-class>()V";
    }

    private static void appendCanonicalPart(StringBuilder canonical, String value) {
        canonical.append(value.length()).append(':').append(value);
    }

    private static List<String> includeMixinHelpersCalledBy(
            byte[] classBytes, String className, List<String> pinnedMethods) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(classBytes).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!className.equals(type.name)) {
            throw new IllegalArgumentException("server class name does not match its bytes");
        }
        Map<String, MethodNode> methodsByKey = new LinkedHashMap<>();
        for (MethodNode method : type.methods) {
            String methodKey = key(className, normalizeMixinMethodName(method.name), method.desc);
            if (methodsByKey.put(methodKey, method) != null) {
                throw new IllegalArgumentException("Mixin method-name normalization is ambiguous: " + methodKey);
            }
        }
        Set<String> included = new LinkedHashSet<>(pinnedMethods);
        ArrayDeque<MethodReference> pending = new ArrayDeque<>();
        Set<String> expanded = new HashSet<>();
        for (String methodKey : pinnedMethods) {
            pending.addLast(new MethodReference(methodKey, true));
        }
        while (!pending.isEmpty()) {
            MethodReference reference = pending.removeFirst();
            String methodKey = reference.methodKey();
            if (!expanded.add(methodKey + "#" + reference.expandAllSameClassCalls())) continue;
            MethodNode method = methodsByKey.get(methodKey);
            if (method == null) continue;
            for (AbstractInsnNode instruction = method.instructions.getFirst();
                    instruction != null;
                    instruction = instruction.getNext()) {
                if (instruction instanceof MethodInsnNode call && className.equals(call.owner)) {
                    MethodNode target = methodsByKey.get(key(className, normalizeMixinMethodName(call.name), call.desc));
                    boolean expandTarget = reference.expandAllSameClassCalls()
                            || (target != null && isMixinGeneratedMethodName(target.name));
                    if (expandTarget && target != null) {
                        includeReferencedMethod(
                                className, call.name, call.desc, true, included, pending);
                    }
                } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                    includeMixinHandle(
                            className, dynamic.bsm, reference.expandAllSameClassCalls(), included, pending);
                    for (Object argument : dynamic.bsmArgs) {
                        includeMixinConstant(
                                className, argument, reference.expandAllSameClassCalls(), included, pending);
                    }
                } else if (instruction instanceof LdcInsnNode constant) {
                    includeMixinConstant(
                            className, constant.cst, reference.expandAllSameClassCalls(), included, pending);
                }
            }
        }
        return List.copyOf(included);
    }

    private static void includeMixinConstant(
            String className,
            Object constant,
            boolean expandAllSameClassCalls,
            Set<String> included,
            ArrayDeque<MethodReference> pending) {
        if (constant instanceof Handle handle) {
            includeMixinHandle(className, handle, expandAllSameClassCalls, included, pending);
        } else if (constant instanceof ConstantDynamic dynamic) {
            includeMixinHandle(
                    className, dynamic.getBootstrapMethod(), expandAllSameClassCalls, included, pending);
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                includeMixinConstant(
                        className,
                        dynamic.getBootstrapMethodArgument(index),
                        expandAllSameClassCalls,
                        included,
                        pending);
            }
        }
    }

    private static void includeMixinHandle(
            String className,
            Handle handle,
            boolean expandAllSameClassCalls,
            Set<String> included,
            ArrayDeque<MethodReference> pending) {
        if (className.equals(handle.getOwner())) {
            includeReferencedMethod(
                    className,
                    handle.getName(),
                    handle.getDesc(),
                    expandAllSameClassCalls || SERVER_MAIN.equals(className)
                            || isMixinGeneratedMethodName(handle.getName()),
                    included,
                    pending);
        }
    }

    private static void includeReferencedMethod(
            String className,
            String methodName,
            String descriptor,
            boolean expandAllSameClassCalls,
            Set<String> included,
            ArrayDeque<MethodReference> pending) {
        String methodKey = key(className, normalizeMixinMethodName(methodName), descriptor);
        included.add(methodKey);
        pending.addLast(new MethodReference(methodKey, expandAllSameClassCalls));
    }

    private record MethodReference(String methodKey, boolean expandAllSameClassCalls) {}

    static Map<String, String> fingerprintMethods(byte[] classBytes, Iterable<String> requestedMethods) {
        if (classBytes == null || classBytes.length == 0) {
            throw new IllegalArgumentException("class bytes are empty");
        }
        Map<String, Integer> matches = new LinkedHashMap<>();
        Map<String, String> fingerprints = new LinkedHashMap<>();
        for (String key : requestedMethods) {
            matches.put(key, 0);
        }
        ClassReader reader = new ClassReader(classBytes);
        String className = reader.getClassName();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                String methodKey = key(className, normalizeMixinMethodName(name), descriptor);
                if (!matches.containsKey(methodKey)) {
                    return null;
                }
                matches.compute(methodKey, (ignored, count) -> count + 1);
                return new CanonicalMethod(className, access, name, descriptor, signature, exceptions, value ->
                        fingerprints.put(methodKey, digest(value)));
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (Map.Entry<String, Integer> match : matches.entrySet()) {
            if (match.getValue() != 1 || !fingerprints.containsKey(match.getKey())) {
                throw new IllegalArgumentException(
                        "pinned method must be unique and concrete: " + match.getKey());
            }
        }
        return fingerprints;
    }

    static int maxLocals(byte[] classBytes, String className, String methodName, String descriptor) {
        int[] maximum = {-1};
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String methodDescriptor, String signature, String[] exceptions) {
                if (!methodName.equals(name) || !descriptor.equals(methodDescriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        maximum[0] = maxLocals;
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (maximum[0] < 0) {
            throw new IllegalArgumentException(
                    "pinned method has no code: " + className + "#" + methodName + descriptor);
        }
        return maximum[0];
    }

    private static String key(String className, String methodName, String descriptor) {
        return className + "#" + methodName + descriptor;
    }

    private static boolean isMixinGeneratedMethodName(String methodName) {
        return methodName.startsWith("handler$")
                || methodName.startsWith("redirect$")
                || isMixinLambdaMethodName(methodName);
    }

    private static String normalizeMixinMethodName(String methodName) {
        if (methodName.startsWith("handler$") || methodName.startsWith("redirect$")) {
            int identifierEnd = methodName.indexOf('$', methodName.indexOf('$') + 1);
            if (identifierEnd > 0) {
                return methodName.substring(0, methodName.indexOf('$') + 1)
                        + "<mixin>$"
                        + methodName.substring(identifierEnd + 1);
            }
        }
        if (isMixinLambdaMethodName(methodName)) {
            int identifierEnd = methodName.indexOf('$');
            // Mixin IDs vary between transformations, but lambda ordinals identify
            // distinct generated methods. Keep the ordinal: dropping it makes two
            // same-stem lambdas collide and causes a valid class to fail closed.
            return "md<mixin>$" + methodName.substring(identifierEnd + 1);
        }
        return methodName;
    }

    private static String normalizeMethodReference(String owner, String methodName, String className) {
        return className.equals(owner) ? normalizeMixinMethodName(methodName) : methodName;
    }

    private static boolean isMixinLambdaMethodName(String methodName) {
        if (!methodName.startsWith("md")) return false;
        int identifierEnd = methodName.indexOf('$');
        if (identifierEnd < 8) return false;
        for (int index = 2; index < identifierEnd; index++) {
            char value = methodName.charAt(index);
            if (!(value >= '0' && value <= '9') && !(value >= 'a' && value <= 'f')) return false;
        }
        return true;
    }

    private static String digest(String canonical) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                encoded.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                encoded.append(Character.forDigit(value & 0x0f, 16));
            }
            return encoded.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JDK does not provide SHA-256", impossible);
        }
    }

    private static final class CanonicalMethod extends MethodVisitor {
        private final String className;
        private final StringBuilder canonical = new StringBuilder();
        private final IdentityHashMap<Label, Integer> labels = new IdentityHashMap<>();
        private final Map<Integer, Integer> localAliases = new LinkedHashMap<>();
        private final boolean canonicalizeTemporaryLocals;
        private final boolean canonicalizeBeforeSetupHandlerOrder;
        private final int parameterLocalSlots;
        private final java.util.function.Consumer<String> finished;

        CanonicalMethod(
                String className,
                int access,
                String name,
                String descriptor,
                String signature,
                String[] exceptions,
                java.util.function.Consumer<String> finished) {
            super(Opcodes.ASM9);
            this.className = className;
            this.finished = finished;
            this.canonicalizeTemporaryLocals = SERVER_MAIN.equals(className)
                    && "main".equals(name)
                    && SERVER_MAIN_DESCRIPTOR.equals(descriptor);
            this.canonicalizeBeforeSetupHandlerOrder = MINECRAFT_SERVER.equals(className)
                    && "runServer".equals(name)
                    && "()V".equals(descriptor);
            int localSlots = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            for (Type argument : Type.getArgumentTypes(descriptor)) localSlots += argument.getSize();
            this.parameterLocalSlots = localSlots;
            add("METHOD", Integer.toString(access), normalizeMixinMethodName(name), descriptor,
                    signature == null ? "" : signature);
            add("EXCEPTIONS", Integer.toString(exceptions == null ? 0 : exceptions.length));
            if (exceptions != null) {
                for (String exception : exceptions) add("EXCEPTION", exception);
            }
        }

        @Override public void visitCode() { add("CODE"); }
        @Override public void visitInsn(int opcode) { add("INSN", Integer.toString(opcode)); }
        @Override public void visitIntInsn(int opcode, int operand) {
            add("INT", Integer.toString(opcode), Integer.toString(operand));
        }
        @Override public void visitVarInsn(int opcode, int variable) {
            add("VAR", Integer.toString(opcode), Integer.toString(canonicalLocal(variable)));
        }
        @Override public void visitTypeInsn(int opcode, String type) { add("TYPE", Integer.toString(opcode), type); }
        @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            add("FIELD", Integer.toString(opcode), owner, name, descriptor);
        }
        @Override public void visitMethodInsn(
                int opcode, String owner, String name, String descriptor, boolean isInterface) {
            String canonicalName = normalizeMethodReference(owner, name, className);
            if (canonicalizeBeforeSetupHandlerOrder
                    && MINECRAFT_SERVER.equals(owner)
                    && name.startsWith("handler$")
                    && name.endsWith("$beforeSetupServer")
                    && "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V".equals(descriptor)) {
                // Fabric lifecycle and registry-sync Mixins both call their
                // beforeSetupServer handlers at the same point. Their application
                // order varies, while both handler bodies remain separately pinned.
                canonicalName = "handler$<mixin>$beforeSetupServer";
            }
            add("CALL", Integer.toString(opcode), owner, canonicalName, descriptor, Boolean.toString(isInterface));
        }
        @Override public void visitInvokeDynamicInsn(
                String name, String descriptor, Handle bootstrapMethodHandle, Object... bootstrapMethodArguments) {
            List<String> fields = new ArrayList<>();
            fields.add(name);
            fields.add(descriptor);
            fields.add(constant(bootstrapMethodHandle));
            fields.add(Integer.toString(bootstrapMethodArguments.length));
            for (Object argument : bootstrapMethodArguments) fields.add(constant(argument));
            add("INDY", fields.toArray(String[]::new));
        }
        @Override public void visitJumpInsn(int opcode, Label label) {
            add("JUMP", Integer.toString(opcode), label(label));
        }
        @Override public void visitLabel(Label label) { add("LABEL", label(label)); }
        @Override public void visitLdcInsn(Object value) { add("LDC", constant(value)); }
        @Override public void visitIincInsn(int variable, int increment) {
            add("IINC", Integer.toString(canonicalLocal(variable)), Integer.toString(increment));
        }
        @Override public void visitTableSwitchInsn(int min, int max, Label defaultLabel, Label... switchLabels) {
            List<String> fields = new ArrayList<>();
            fields.add(Integer.toString(min));
            fields.add(Integer.toString(max));
            fields.add(label(defaultLabel));
            for (Label switchLabel : switchLabels) fields.add(label(switchLabel));
            add("TABLESWITCH", fields.toArray(String[]::new));
        }
        @Override public void visitLookupSwitchInsn(Label defaultLabel, int[] keys, Label[] switchLabels) {
            List<String> fields = new ArrayList<>();
            fields.add(label(defaultLabel));
            fields.add(Integer.toString(keys.length));
            for (int index = 0; index < keys.length; index++) {
                fields.add(Integer.toString(keys[index]));
                fields.add(label(switchLabels[index]));
            }
            add("LOOKUPSWITCH", fields.toArray(String[]::new));
        }
        @Override public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
            add("MULTIANEWARRAY", descriptor, Integer.toString(dimensions));
        }
        @Override public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            add("TRY", label(start), label(end), label(handler), type == null ? "" : type);
        }
        @Override public void visitMaxs(int maxStack, int maxLocals) { add("END"); }
        @Override public void visitEnd() { finished.accept(canonical.toString()); }

        private String label(Label label) {
            return Integer.toString(labels.computeIfAbsent(label, ignored -> labels.size()));
        }

        private int canonicalLocal(int variable) {
            if (!canonicalizeTemporaryLocals || variable < parameterLocalSlots) return variable;
            return parameterLocalSlots + localAliases.computeIfAbsent(variable, ignored -> localAliases.size());
        }

        private String constant(Object value) {
            if (value instanceof String string) return "S:" + string;
            if (value instanceof Integer integer) return "I:" + integer;
            if (value instanceof Long longValue) return "J:" + longValue;
            if (value instanceof Float floatValue) return "F:" + Integer.toHexString(Float.floatToRawIntBits(floatValue));
            if (value instanceof Double doubleValue) return "D:" + Long.toHexString(Double.doubleToRawLongBits(doubleValue));
            if (value instanceof Type type) return "T:" + type.getDescriptor();
            if (value instanceof Handle handle) {
                return "H:" + handle.getTag() + ":" + handle.getOwner() + ":"
                        + normalizeMethodReference(handle.getOwner(), handle.getName(), className) + ":"
                        + handle.getDesc() + ":" + handle.isInterface();
            }
            if (value instanceof ConstantDynamic dynamic) {
                StringBuilder encoded = new StringBuilder("CD:")
                        .append(dynamic.getName()).append(':').append(dynamic.getDescriptor()).append(':')
                        .append(constant(dynamic.getBootstrapMethod())).append(':')
                        .append(dynamic.getBootstrapMethodArgumentCount());
                for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                    encoded.append(':').append(constant(dynamic.getBootstrapMethodArgument(index)));
                }
                return encoded.toString();
            }
            throw new IllegalArgumentException("unsupported bytecode constant: " + value);
        }

        private void add(String event, String... fields) {
            appendField(event);
            for (String field : fields) appendField(field == null ? "" : field);
            canonical.append('\n');
        }

        private void appendField(String field) {
            canonical.append(field.length()).append(':').append(field).append(';');
        }
    }
}
