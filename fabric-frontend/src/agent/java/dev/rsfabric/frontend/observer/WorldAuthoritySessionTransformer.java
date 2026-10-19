package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.StackWalker;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Redirects only Minecraft's resolved world-session path to its inherited authority descriptor. */
final class WorldAuthoritySessionTransformer implements ClassFileTransformer {
    private static final byte[] REJECTED_CLASSFILE = {0, 0, 0, 0};
    private static final String LEVEL_STORAGE_CLASS = "net/minecraft/world/level/storage/LevelStorage";
    private static final String SESSION_CLASS = "net/minecraft/world/level/storage/LevelStorage$Session";
    private static final String LEVEL_SAVE_CLASS = "net/minecraft/world/level/storage/LevelStorage$LevelSave";
    private static final String DEDICATED_SERVER_CLASS =
            "net/minecraft/server/dedicated/MinecraftDedicatedServer";
    private static final String SERVER_NETWORK_IO_CLASS = "net/minecraft/server/ServerNetworkIo";
    private static final String SERVER_NETWORK_BIND_DESCRIPTOR = "(Ljava/net/InetAddress;I)V";
    private static final String INTERMEDIARY_LEVEL_STORAGE_CLASS = "net/minecraft/class_32";
    private static final String INTERMEDIARY_SESSION_CLASS = "net/minecraft/class_32$class_5143";
    private static final String INTERMEDIARY_LEVEL_SAVE_CLASS = "net/minecraft/class_32$class_7411";
    private static final String INTERMEDIARY_DEDICATED_SERVER_CLASS = "net/minecraft/class_3176";
    private static final String INTERMEDIARY_SERVER_NETWORK_IO_CLASS = "net/minecraft/class_3242";
    private static final String INTERMEDIARY_SERVER_NETWORK_BIND_METHOD = "method_14354";
    private static final String INTERMEDIARY_SERVER_NETWORK_BIND_DESCRIPTOR = SERVER_NETWORK_BIND_DESCRIPTOR;
    private static final String INTERMEDIARY_DEDICATED_SETUP_METHOD = "method_3823";
    private static final String INTERMEDIARY_DEDICATED_SETUP_SERVER_SHA256 =
            "6695a52c85518bf5980f611d9b821a2a56454041649128bb6b0bae37916249f3";
    private static final String INTERMEDIARY_LEVEL_STORAGE_SHA256 =
            "419ee11799f7065097da74ab501d60af00545bab694b372a23dabea2e2c8239c";
    private static final String INTERMEDIARY_SESSION_SHA256 =
            "87321b5d24ea2f512c5375e20aa0d4f9f20b5677dbe77c23c1f248e1e25acb3a";
    private static final String INTERMEDIARY_LEVEL_SAVE_SHA256 =
            "8f653ab92119ffa57ea3ca1e5d35c075217c2aa3c405fed53380bb1a64844646";
    private static final String AUTHENTICATED_BIND_CALLBACK =
            "dev/rsfabric/bridge/AuthenticatedReadinessBridge";
    private static final String EXPECTED_DEDICATED_SETUP_SERVER_FINGERPRINT =
            "a2954896666d0cc289382d94f07e60d1537568e706708ecfbc736dd56627889a";
    private static final String KNOT_CLASS_LOADER_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String CREATE_SESSION_METHOD = "createSession";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String SESSION_DIRECTORY_CLASS =
            "net.minecraft.world.level.storage.LevelStorage$LevelSave";
    record MinecraftSymbols(
            String levelStorageClass,
            String sessionClass,
            String levelSaveClass,
            String createSessionMethod,
            String createSessionDescriptor,
            String sessionConstructorDescriptor,
            String sessionDirectoryField,
            String levelSavePathMethod,
            String sessionGetDirectoryMethod,
            String worldSavePathClass,
            String levelSaveGetPathMethod,
            String sessionGetWorldDirectoryMethod,
            String registryKeyClass,
            String sessionGetIconFileMethod,
            String worldClass,
            String overworldField,
            String netherField,
            String endField,
            String dedicatedServerClass,
            String dedicatedSetupMethod,
            String serverNetworkIoClass,
            String serverNetworkBindMethod,
            String serverNetworkBindDescriptor) {}

    private record PinnedFieldShape(int access, String signature, Object constantValue) {}

    static final MinecraftSymbols NAMED_SYMBOLS = new MinecraftSymbols(
            LEVEL_STORAGE_CLASS,
            SESSION_CLASS,
            LEVEL_SAVE_CLASS,
            "createSession",
            CREATE_SESSION_DESCRIPTOR,
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V",
            "directory",
            "path",
            "getDirectory",
            "net/minecraft/util/WorldSavePath",
            "getPath",
            "getWorldDirectory",
            "net/minecraft/registry/RegistryKey",
            "getIconFile",
            "net/minecraft/world/World",
            "OVERWORLD",
            "NETHER",
            "END",
            DEDICATED_SERVER_CLASS,
            "setupServer",
            SERVER_NETWORK_IO_CLASS,
            "bind",
            SERVER_NETWORK_BIND_DESCRIPTOR);
    static final MinecraftSymbols INTERMEDIARY_SYMBOLS = new MinecraftSymbols(
            INTERMEDIARY_LEVEL_STORAGE_CLASS,
            INTERMEDIARY_SESSION_CLASS,
            INTERMEDIARY_LEVEL_SAVE_CLASS,
            "method_52236",
            "(Ljava/lang/String;)Lnet/minecraft/class_32$class_5143;",
            "(Lnet/minecraft/class_32;Ljava/lang/String;Ljava/nio/file/Path;)V",
            "field_23768",
            "comp_732",
            "method_27010",
            "net/minecraft/class_5218",
            "method_43423",
            "method_27424",
            "net/minecraft/class_5321",
            "method_27014",
            "net/minecraft/class_1937",
            "field_25179",
            "field_25180",
            "field_25181",
            INTERMEDIARY_DEDICATED_SERVER_CLASS,
            INTERMEDIARY_DEDICATED_SETUP_METHOD,
            INTERMEDIARY_SERVER_NETWORK_IO_CLASS,
            INTERMEDIARY_SERVER_NETWORK_BIND_METHOD,
            INTERMEDIARY_SERVER_NETWORK_BIND_DESCRIPTOR);
    // Yarn 1.20.1 build.10 baseline; Fabric API 0.92.12's registry-sync mixin has
    // the three explicit post-Mixin variants below for constructor/read/save hooks.
    private static final Map<String, String> EXPECTED_SESSION_METHOD_FINGERPRINTS = Map.ofEntries(
            Map.entry("<init>\t(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V",
                    "252ffef66ed43eeea04115d1ca80e0f2f6694402c8b65bbb14c49d5a1f9ccfdb"),
            Map.entry("getDirectoryName\t()Ljava/lang/String;",
                    "d1988b00f7fedcec81dbe7fa16a36fce4142837a4c3a18300007286532453a98"),
            Map.entry("getDirectory\t(Lnet/minecraft/util/WorldSavePath;)Ljava/nio/file/Path;",
                    "4d050ce1e54ab95c1463ee39ab86ba6126e0587adfa3d45970eb7a672b8db2bd"),
            Map.entry("getWorldDirectory\t(Lnet/minecraft/registry/RegistryKey;)Ljava/nio/file/Path;",
                    "6943c47a90474d2ffb198d14ff1a56a1c6fed03132089070a82c90b54abdc10c"),
            Map.entry("checkValid\t()V",
                    "027c8c03181ca85717779fc320b716bbe5e54e86315568737dcb2ce18fe0429c"),
            Map.entry("createSaveHandler\t()Lnet/minecraft/world/WorldSaveHandler;",
                    "195247c2d005300742ae62fb1bfbc322ffd9920ec696d8ff87844433f799c505"),
            Map.entry("getLevelSummary\t()Lnet/minecraft/world/level/storage/LevelSummary;",
                    "324d41fb80def90d517d30cba1667f609a14d312898c56c6ce9d97a4e4293e61"),
            Map.entry("readLevelProperties\t(Lcom/mojang/serialization/DynamicOps;Lnet/minecraft/resource/DataConfiguration;Lnet/minecraft/registry/Registry;Lcom/mojang/serialization/Lifecycle;)Lcom/mojang/datafixers/util/Pair;",
                    "d68c61633da6127842b4e9a58c0a9d2f584b078573207985f27fc79170c24796"),
            Map.entry("getDataPackSettings\t()Lnet/minecraft/resource/DataConfiguration;",
                    "af48b70c106712fc97c3459baf903592a9a3ab4671debe27d99a3a5d1caa7dc4"),
            Map.entry("backupLevelDataFile\t(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;)V",
                    "278f134c2b02de63eb874dca11f0d3982cc0e997a5094d8aacf750b668bca537"),
            Map.entry("backupLevelDataFile\t(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;)V",
                    "8640bd58359128a37392573d973c09c009dd396fdac97d6d7b0b12883cf0a00d"),
            Map.entry("getIconFile\t()Ljava/util/Optional;",
                    "e985b1d4ade9964f54a0313fb800f0d9a6ecc8bb7e1287abe64efedfc55d00d3"),
            Map.entry("deleteSessionLock\t()V",
                    "b9fae39db9dba55dc42d6c0e79e90964dc995aea9a32ecc1a82a2f52814c060d"),
            Map.entry("save\t(Ljava/lang/String;)V",
                    "5b69d674720ef7e45cd53bc4b47393f226a7cb4d9121f614fe96e07ae3cba007"),
            Map.entry("createBackup\t()J",
                    "3e7b95ca5f10dec798bc999ea09c6e1b59395aa93078b90a8d23b1ac8c54b8a8"),
            Map.entry("close\t()V",
                    "2276ec32bbf4aec8e56738b16c0dbf043f2f63058ded402c9b3e85213bb47837"));
    private static final Map<String, String> EXPECTED_FABRIC_SESSION_METHOD_FINGERPRINTS = Map.of(
            "<init>\t(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V",
            "26eaa1a85da91c2ed36791beb27095c77b4c03532b992444b78b55c0c88e7cfd",
            "readLevelProperties\t(Lcom/mojang/serialization/DynamicOps;Lnet/minecraft/resource/DataConfiguration;Lnet/minecraft/registry/Registry;Lcom/mojang/serialization/Lifecycle;)Lcom/mojang/datafixers/util/Pair;",
            "533b9409094c8bf4dd9cd59fcf8a45a0b8959e4bf09d7c38bd3612ec8b848924",
            "backupLevelDataFile\t(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;)V",
            "4e10df4c4897123c717191b155784f0132c574db347db90f1943cef2c57985c1");
    private static final Map<String, String> EXPECTED_FABRIC_SESSION_EXTENSION_FINGERPRINTS = Map.ofEntries(
            Map.entry("fabric_readIdMapFile\t(Ljava/io/File;)Z",
                    "1cc7c5d3ac2acd459558ac2c454faa73495e0f14532da1a8ca8111c6df8aaf34"),
            Map.entry("fabric_getWorldIdMapFile\t(I)Ljava/io/File;",
                    "f85fa3be73aaae93e5af84df39520a70d226a8c9946eb4b4825c3cbef7c894f2"),
            Map.entry("fabric_saveRegistryData\t()V",
                    "6afa24a6cf72797d3e57ef99f21a36a3df95d19e774120a81aae9cbd8a3b87a6"),
            Map.entry("handler$<fabric-registry-sync-v0>$saveWorld\t(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                    "c1af6841d05d1990fd40e9ad735dd5df19e2a2df7a647b587482ce12b0bac487"),
            Map.entry("handler$<fabric-registry-sync-v0>$readWorldProperties\t(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V",
                    "56482a4ec4befd474686c60bdbc973c27068da3145d826b95a769961e8de874e"));
    // The same Fabric API registry-sync Mixin after the pinned server bundle has been remapped to Yarn's
    // intermediary names by the normal Fabric Installer launch path. Every untouched method remains
    // pinned to the raw 1.20.1 intermediary class; only the three Mixin-ed methods and five exact helper
    // methods below differ. The generated Mixin ordinal is normalized by normalizeMixinMethodName.
    private static final Map<String, String> EXPECTED_INTERMEDIARY_FABRIC_SESSION_METHOD_FINGERPRINTS =
            Map.ofEntries(
                    Map.entry("<init>\t(Lnet/minecraft/class_32;Ljava/lang/String;Ljava/nio/file/Path;)V",
                            "ccc1646165bb4584bd03c0bbe30ac2df5a686deeb9ea7d834d0d4cf977fed6ba"),
                    Map.entry("method_27005\t()Ljava/lang/String;",
                            "fe4ef22ef9a2511b158bbcb2de465ac011cccea1f2af286bb2852b33b7045d39"),
                    Map.entry("method_27010\t(Lnet/minecraft/class_5218;)Ljava/nio/file/Path;",
                            "22d76b3c0247f785ed2c28db0f128da0b3f93fcbb5b05967bf1aa5d35a415437"),
                    Map.entry("method_27424\t(Lnet/minecraft/class_5321;)Ljava/nio/file/Path;",
                            "c06f871909c390c04d4cd2e7d94917300d66f26922d691db6366775b598180fe"),
                    Map.entry("method_27017\t()V",
                            "34af810bbf495a4ee2ab30f353a2599d400e063772432860368127c487603c08"),
                    Map.entry("method_27427\t()Lnet/minecraft/class_29;",
                            "ab9c7ced068f27b129ee1ebd855dad1b88550e4f65bb435d397554b6d52fd5dd"),
                    Map.entry("method_29584\t()Lnet/minecraft/class_34;",
                            "90ce20ee2126afa853e5507fb95e43e38f1c19ce773ef52b143cfbc0fe95ad1c"),
                    Map.entry("method_27013\t(Lcom/mojang/serialization/DynamicOps;Lnet/minecraft/class_7712;Lnet/minecraft/class_2378;Lcom/mojang/serialization/Lifecycle;)Lcom/mojang/datafixers/util/Pair;",
                            "cbea51abd0dc23751d70392df064b63a565cb7508000811cca21f1dc706dc405"),
                    Map.entry("method_29585\t()Lnet/minecraft/class_7712;",
                            "9828a00e1b3e46d3e6bd0dcc12966acb5e136073b7db5cccfaccfcbc02281738"),
                    Map.entry("method_27425\t(Lnet/minecraft/class_5455;Lnet/minecraft/class_5219;)V",
                            "b8f22cbe949d6aec63382f7ef4b9efbc725fe00a7b6dc5094b8b2404c8307723"),
                    Map.entry("method_27426\t(Lnet/minecraft/class_5455;Lnet/minecraft/class_5219;Lnet/minecraft/class_2487;)V",
                            "f1821133da5516681072a09f184c6e5f83ca212ec1b997dd548f295386afe3b7"),
                    Map.entry("method_27014\t()Ljava/util/Optional;",
                            "470508fab4a0fa239d11a130630e695c02eeb8092c9b48df83a42c2c26fcf72c"),
                    Map.entry("method_27015\t()V",
                            "5928233a734a0b318aa0b8927275691386f8da27c775c338457d62eaedaa0804"),
                    Map.entry("method_27008\t(Ljava/lang/String;)V",
                            "118f0e82094470bdef8183a6b2f513437904f426d8a303151f319470dd851a04"),
                    Map.entry("method_27016\t()J",
                            "cf169d5ac7ac74b25635e01328bc605cd0a84f9329094b4a2cc6cb0f257e44b8"),
                    Map.entry("close\t()V",
                            "9ddd722ef206e984bfc9f548227f4b79ce3570eebfc0026220906b9e17604e4a"),
                    Map.entry("fabric_readIdMapFile\t(Ljava/io/File;)Z",
                            "98130058f9b63410fb5db01679b1a2034325a8744a4b725eee0551f73d7a04b9"),
                    Map.entry("fabric_getWorldIdMapFile\t(I)Ljava/io/File;",
                            "83cb0a07688d312aa8a4802218bdcddf74c4649145206c23db4148a35fdf2744"),
                    Map.entry("fabric_saveRegistryData\t()V",
                            "39afedcd288f1097f39d2800cc2ecd658fdad3c7211b8c2e61128378597c0d54"),
                    Map.entry("handler$<fabric-registry-sync-v0>$saveWorld\t(Lnet/minecraft/class_5455;Lnet/minecraft/class_5219;Lnet/minecraft/class_2487;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                            "431ae108b386015ada8ffc57cf28604101a7368b4e6437badc48f74fed51c1a3"),
                    Map.entry("handler$<fabric-registry-sync-v0>$readWorldProperties\t(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V",
                            "6c70352e4fda35ee6b6ceb3e6fe9cdae1e50a896309371255114d3cacc89ee62"),
                    Map.entry("<clinit>\t()V",
                            "4d57d0a2d17a783c4d81aa0656566a4fdc8040149cee4514a04f5a05a33feda1"));
    private static final Map<String, PinnedFieldShape> EXPECTED_INTERMEDIARY_FABRIC_SESSION_FIELDS = Map.ofEntries(
            Map.entry("field_23767\tLnet/minecraft/class_5125;", new PinnedFieldShape(16, null, null)),
            Map.entry("field_23768\tLnet/minecraft/class_32$class_7411;", new PinnedFieldShape(16, null, null)),
            Map.entry("field_23769\tLjava/lang/String;", new PinnedFieldShape(18, null, null)),
            Map.entry("field_24190\tLjava/util/Map;", new PinnedFieldShape(18,
                    "Ljava/util/Map<Lnet/minecraft/class_5218;Ljava/nio/file/Path;>;", null)),
            Map.entry("field_23766\tLnet/minecraft/class_32;", new PinnedFieldShape(4112, null, null)),
            Map.entry("FABRIC_ID_REGISTRY_BACKUPS\tI", new PinnedFieldShape(26, null, 3)),
            Map.entry("FABRIC_LOGGER\tLorg/slf4j/Logger;", new PinnedFieldShape(26, null, null)),
            Map.entry("fabric_lastSavedRegistryMap\tLjava/util/Map;", new PinnedFieldShape(2, null, null)),
            Map.entry("fabric_activeRegistryMap\tLjava/util/Map;", new PinnedFieldShape(2, null, null)));
    private static final Map<String, Integer> EXPECTED_INTERMEDIARY_FABRIC_SESSION_METHOD_ACCESS = Map.ofEntries(
            Map.entry("<init>\t(Lnet/minecraft/class_32;Ljava/lang/String;Ljava/nio/file/Path;)V", 0),
            Map.entry("method_27005\t()Ljava/lang/String;", 1),
            Map.entry("method_27010\t(Lnet/minecraft/class_5218;)Ljava/nio/file/Path;", 1),
            Map.entry("method_27424\t(Lnet/minecraft/class_5321;)Ljava/nio/file/Path;", 1),
            Map.entry("method_27017\t()V", 2),
            Map.entry("method_27427\t()Lnet/minecraft/class_29;", 1),
            Map.entry("method_29584\t()Lnet/minecraft/class_34;", 1),
            Map.entry("method_27013\t(Lcom/mojang/serialization/DynamicOps;Lnet/minecraft/class_7712;Lnet/minecraft/class_2378;Lcom/mojang/serialization/Lifecycle;)Lcom/mojang/datafixers/util/Pair;", 1),
            Map.entry("method_29585\t()Lnet/minecraft/class_7712;", 1),
            Map.entry("method_27425\t(Lnet/minecraft/class_5455;Lnet/minecraft/class_5219;)V", 1),
            Map.entry("method_27426\t(Lnet/minecraft/class_5455;Lnet/minecraft/class_5219;Lnet/minecraft/class_2487;)V", 1),
            Map.entry("method_27014\t()Ljava/util/Optional;", 1),
            Map.entry("method_27015\t()V", 1),
            Map.entry("method_27008\t(Ljava/lang/String;)V", 1),
            Map.entry("method_27016\t()J", 1),
            Map.entry("close\t()V", 1),
            Map.entry("fabric_readIdMapFile\t(Ljava/io/File;)Z", 2),
            Map.entry("fabric_getWorldIdMapFile\t(I)Ljava/io/File;", 2),
            Map.entry("fabric_saveRegistryData\t()V", 2),
            Map.entry("handler$<fabric-registry-sync-v0>$saveWorld\t(Lnet/minecraft/class_5455;Lnet/minecraft/class_5219;Lnet/minecraft/class_2487;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", 1),
            Map.entry("handler$<fabric-registry-sync-v0>$readWorldProperties\t(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", 1),
            Map.entry("<clinit>\t()V", 8));
    private static final Map<String, String> EXPECTED_LEVEL_SAVE_METHOD_FINGERPRINTS = Map.ofEntries(
            Map.entry("<init>\t(Ljava/nio/file/Path;)V",
                    "1a7e395e1ecb2695f913951c7cb2932b05ad39c0adc2b1c6f83ef21aa6e9e000"),
            Map.entry("getRootPath\t()Ljava/lang/String;",
                    "568126daa66b0a51f7ac078233e131a77e57b35e2a09fe2663590934b0ca4472"),
            Map.entry("getLevelDatPath\t()Ljava/nio/file/Path;",
                    "1f97fb9a3813711149ff00d71e7a0dc28c5184ba273c70419ed71747e4920181"),
            Map.entry("getLevelDatOldPath\t()Ljava/nio/file/Path;",
                    "e00337e5c3cfdad6a2b6d610bd04bff14c6ba122831140a81bb9ddf0ed6f766a"),
            Map.entry("getCorruptedLevelDatPath\t(Ljava/time/LocalDateTime;)Ljava/nio/file/Path;",
                    "7e912eff478349c78c0623d40141240ebaaafa975253afb0caaceeb061c81352"),
            Map.entry("getIconPath\t()Ljava/nio/file/Path;",
                    "b4be468e7698192ef285c28924f29d80c36ab05da5f833b293323e61d54484f7"),
            Map.entry("getSessionLockPath\t()Ljava/nio/file/Path;",
                    "9a120b9c2725afb3986816d777a06ea5fa713b57dcaaeda7cd27188339c62dce"),
            Map.entry("getPath\t(Lnet/minecraft/util/WorldSavePath;)Ljava/nio/file/Path;",
                    "4653194271f220ad9e2e0c847b1c2f9703f749692ee527fab7569d82ee805ca4"),
            Map.entry("toString\t()Ljava/lang/String;",
                    "4793479085bc0fdca86e8f3f15d0c4facbf98eda8b9eff302c5dc69d0572c2d6"),
            Map.entry("hashCode\t()I",
                    "0afede2dcd3fe7a292cc11241a26bf1d3557163057b63b20ef18c7c52aa66c3b"),
            Map.entry("equals\t(Ljava/lang/Object;)Z",
                    "dc13a7f0f4c3d161959efec360f8c84d37809b8918ef06bfe40c1fea61b206c0"),
            Map.entry("path\t()Ljava/nio/file/Path;",
                    "164c585a73f555b6a3d5dbfcf8a8b6b3e92bef2828e2c0aa3e9d2ad035e6a5ca"));
    private static final String EXPECTED_CREATE_SESSION_FINGERPRINT =
            "9a8cd0efeb7eca62e34dfbfa287b87ddbabfeebac488514bc99efea75b6aa938";
    private static final StackWalker EVIDENCE_ORIGIN_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String SESSION_CONSTRUCTOR_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V";
    private static final String REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";
    private static final String REDIRECT_HELPER_DESCRIPTOR =
            "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;";
    private static final String SESSION_PATH_VERIFIER = "$rsfabric$verifyConstructedSessionPath$8_3";
    private static final String SESSION_PATH_VERIFIER_DESCRIPTOR =
            "(Ljava/lang/Object;ILjava/lang/Class;Z)V";
    private final int worldDirectoryFd;
    private final boolean authenticatedBindEnabled;

    WorldAuthoritySessionTransformer(int worldDirectoryFd) {
        this(worldDirectoryFd, true, false);
    }

    WorldAuthoritySessionTransformer(int worldDirectoryFd, boolean validateDescriptor) {
        this(worldDirectoryFd, validateDescriptor, false);
    }

    WorldAuthoritySessionTransformer(
            int worldDirectoryFd, boolean validateDescriptor, boolean authenticatedBindEnabled) {
        this.worldDirectoryFd = worldDirectoryFd;
        this.authenticatedBindEnabled = authenticatedBindEnabled;
        Path descriptorPath = Path.of("/proc/self/fd", Integer.toString(worldDirectoryFd));
        if (validateDescriptor && (worldDirectoryFd < 3 || !Files.isDirectory(descriptorPath))) {
            throw new IllegalStateException(
                    "inherited world authority descriptor does not identify an open directory: fd="
                            + worldDirectoryFd);
        }
    }

    private static MinecraftSymbols symbolsForClassName(String className) {
        if (LEVEL_STORAGE_CLASS.equals(className)
                || SESSION_CLASS.equals(className)
                || LEVEL_SAVE_CLASS.equals(className)
                || DEDICATED_SERVER_CLASS.equals(className)) {
            return NAMED_SYMBOLS;
        }
        if (INTERMEDIARY_LEVEL_STORAGE_CLASS.equals(className)
                || INTERMEDIARY_SESSION_CLASS.equals(className)
                || INTERMEDIARY_LEVEL_SAVE_CLASS.equals(className)
                || INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(className)) {
            return INTERMEDIARY_SYMBOLS;
        }
        throw new IllegalArgumentException("unrecognized pinned Minecraft class name: " + className);
    }

    private static String expectedIntermediaryWorldPathSha256(String className) {
        return switch (className) {
            case INTERMEDIARY_LEVEL_STORAGE_CLASS -> INTERMEDIARY_LEVEL_STORAGE_SHA256;
            case INTERMEDIARY_SESSION_CLASS -> INTERMEDIARY_SESSION_SHA256;
            case INTERMEDIARY_LEVEL_SAVE_CLASS -> INTERMEDIARY_LEVEL_SAVE_SHA256;
            default -> throw new IllegalArgumentException("not a pinned intermediary world-path class");
        };
    }

    private static String sha256Hex(byte[] bytes) throws IllegalClassFormatException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(value & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            IllegalClassFormatException unavailable = new IllegalClassFormatException(
                    "the JVM does not provide SHA-256 for the pinned Minecraft class profile");
            unavailable.initCause(impossible);
            throw unavailable;
        }
    }

    private static void verifyIntermediaryClassSha256(String className, byte[] bytes, String expectedSha256)
            throws IllegalClassFormatException {
        String actual = sha256Hex(bytes);
        if (!expectedSha256.equals(actual)) {
            throw new IllegalClassFormatException(
                    "intermediary Minecraft class differs from the captured 1.20.1 / Fabric Loader 0.19.5 profile"
                            + " (class=" + className + ", sha256=" + actual + ")");
        }
    }

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        boolean dedicatedServer = DEDICATED_SERVER_CLASS.equals(className)
                || INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(className);
        if (!LEVEL_STORAGE_CLASS.equals(className)
                && !SESSION_CLASS.equals(className)
                && !LEVEL_SAVE_CLASS.equals(className)
                && !INTERMEDIARY_LEVEL_STORAGE_CLASS.equals(className)
                && !INTERMEDIARY_SESSION_CLASS.equals(className)
                && !INTERMEDIARY_LEVEL_SAVE_CLASS.equals(className)
                && !(dedicatedServer && authenticatedBindEnabled)) {
            return null;
        }
        try {
            if (loader == null) {
                return failClosed("Minecraft authority class was presented by the bootstrap class loader");
            }
            if (classBeingRedefined != null) {
                return failClosed("Minecraft authority class was redefined after initial definition");
            }

            if (dedicatedServer) {
                if (!isTrustedKnotLoader(loader)) {
                    return failClosed(
                            "Minecraft dedicated server was not presented by the verified Fabric Knot loader");
                }
                byte[] transformed = transformDedicatedServerReadiness(classfileBuffer);
                System.err.println("RS_FABRIC_AUTHENTICATED_V2_SETUP_HOOK_INSTALLED");
                return transformed;
            }

            if (SESSION_CLASS.equals(className)
                    || LEVEL_SAVE_CLASS.equals(className)
                    || INTERMEDIARY_SESSION_CLASS.equals(className)
                    || INTERMEDIARY_LEVEL_SAVE_CLASS.equals(className)) {
                verifyPinnedWorldPathClass(className, classfileBuffer);
                return null;
            }

            // Every LevelStorage definition is transformed so an alternate
            // defining loader cannot silently bypass the path guard. Only a
            // definition whose loader is the system-resolved Fabric Knot class
            // counts as the expected Minecraft/Fabric execution path.
            boolean trustedKnotLoader = isTrustedKnotLoader(loader);
            if (trustedKnotLoader) {
                verifyGuardedLevelStorage(classfileBuffer);
                return null;
            }
            byte[] transformed = transformLevelStorage(classfileBuffer, worldDirectoryFd, trustedKnotLoader);
            System.err.printf(
                    "RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=%d loader=%s loader_identity=%s%n",
                    worldDirectoryFd,
                    loader.getClass().getName(),
                    trustedKnotLoader ? "verified_knot" : "other");
            return transformed;
        } catch (Throwable error) {
            return failClosed(dedicatedServer
                    ? "Minecraft dedicated-server readiness could not be safely transformed"
                    : "Minecraft world-session authority could not be safely transformed");
        }
    }

    /** Verifies the world-path and persistence methods after Mixins, before class definition. */
    static void verifyPinnedWorldPathClass(String className, byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (INTERMEDIARY_SESSION_CLASS.equals(className)) {
            if (!className.equals(new ClassReader(classfileBuffer).getClassName())) {
                throw new IllegalClassFormatException("class bytes do not match the requested intermediary class");
            }
            if (INTERMEDIARY_SESSION_SHA256.equals(sha256Hex(classfileBuffer))) return;
            verifyPinnedIntermediaryFabricSession(classfileBuffer);
            return;
        }
        if (INTERMEDIARY_LEVEL_SAVE_CLASS.equals(className)) {
            if (!className.equals(new ClassReader(classfileBuffer).getClassName())) {
                throw new IllegalClassFormatException("class bytes do not match the requested intermediary class");
            }
            verifyIntermediaryClassSha256(
                    className, classfileBuffer, expectedIntermediaryWorldPathSha256(className));
            return;
        }
        Map<String, String> expectedMethods;
        if (SESSION_CLASS.equals(className)) {
            expectedMethods = EXPECTED_SESSION_METHOD_FINGERPRINTS;
        } else if (LEVEL_SAVE_CLASS.equals(className)) {
            expectedMethods = EXPECTED_LEVEL_SAVE_METHOD_FINGERPRINTS;
        } else {
            throw new IllegalClassFormatException("unexpected Minecraft world-path class name");
        }
        boolean fabricRegistrySyncVariant = false;
        for (Map.Entry<String, String> expectedMethod : expectedMethods.entrySet()) {
            String[] signature = expectedMethod.getKey().split("\\t", 2);
            String actualFingerprint = fingerprintMethodCode(
                    classfileBuffer, className, signature[0], signature[1]);
            String fabricSessionFingerprint = SESSION_CLASS.equals(className)
                    ? EXPECTED_FABRIC_SESSION_METHOD_FINGERPRINTS.get(expectedMethod.getKey())
                    : null;
            if (!expectedMethod.getValue().equals(actualFingerprint)
                    && !actualFingerprint.equals(fabricSessionFingerprint)) {
                throw new IllegalClassFormatException(
                        "post-Mixin Minecraft " + simpleClassName(className) + "."
                                + signature[0] + signature[1]
                                + " differs from the pinned Yarn 1.20.1 world-path contract"
                                + " (fingerprint=" + actualFingerprint + ")");
            }
            if (actualFingerprint.equals(fabricSessionFingerprint)) fabricRegistrySyncVariant = true;
        }
        if (SESSION_CLASS.equals(className)) {
            verifyPinnedFabricSessionExtensions(classfileBuffer, fabricRegistrySyncVariant);
        }
    }

    private static void verifyPinnedIntermediaryFabricSession(byte[] classfileBuffer)
            throws IllegalClassFormatException {
        String className = INTERMEDIARY_SESSION_CLASS;
        Set<String> actualMethods = methodSignatures(classfileBuffer, className);
        if (!EXPECTED_INTERMEDIARY_FABRIC_SESSION_METHOD_FINGERPRINTS.keySet().equals(actualMethods)) {
            throw new IllegalClassFormatException(
                    "intermediary Minecraft Session method table differs from the pinned Fabric API registry-sync variant");
        }
        Map<String, Integer> actualMethodAccess = methodAccessFlags(classfileBuffer, className);
        if (!EXPECTED_INTERMEDIARY_FABRIC_SESSION_METHOD_ACCESS.equals(actualMethodAccess)) {
            throw new IllegalClassFormatException(
                    "intermediary Minecraft Session method access differs from the pinned Fabric API registry-sync variant");
        }
        Map<String, PinnedFieldShape> actualFieldShapes = fieldShapes(classfileBuffer, className);
        if (!EXPECTED_INTERMEDIARY_FABRIC_SESSION_FIELDS.equals(actualFieldShapes)) {
            throw new IllegalClassFormatException(
                    "intermediary Minecraft Session fields differ from the pinned Fabric API registry-sync variant");
        }
        for (Map.Entry<String, String> expectedMethod
                : EXPECTED_INTERMEDIARY_FABRIC_SESSION_METHOD_FINGERPRINTS.entrySet()) {
            String[] signature = expectedMethod.getKey().split("\\t", 2);
            String actualFingerprint = fingerprintMethodCode(
                    classfileBuffer, className, signature[0], signature[1]);
            if (!expectedMethod.getValue().equals(actualFingerprint)) {
                throw new IllegalClassFormatException(
                        "post-Mixin intermediary Minecraft Session." + signature[0] + signature[1]
                                + " differs from the pinned Fabric API registry-sync contract"
                                + " (fingerprint=" + actualFingerprint + ")");
            }
        }
    }

    private static Map<String, Integer> methodAccessFlags(byte[] classfileBuffer, String expectedClassName)
            throws IllegalClassFormatException {
        Map<String, Integer> methods = new HashMap<>();
        String[] className = {null};
        try {
            new ClassReader(classfileBuffer).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superName,
                        String[] interfaces) {
                    className[0] = name;
                }

                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    String key = normalizeMixinMethodName(name) + "\t" + descriptor;
                    if (methods.putIfAbsent(key, access) != null) {
                        throw new IllegalStateException("duplicate intermediary Minecraft Session method: " + key);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "intermediary Minecraft Session method access could not be inspected");
            malformed.initCause(error);
            throw malformed;
        }
        if (!expectedClassName.equals(className[0])) {
            throw new IllegalClassFormatException("class bytes do not match the expected Minecraft world-path class");
        }
        return methods;
    }

    private static Map<String, PinnedFieldShape> fieldShapes(byte[] classfileBuffer, String expectedClassName)
            throws IllegalClassFormatException {
        Map<String, PinnedFieldShape> fields = new HashMap<>();
        String[] className = {null};
        try {
            new ClassReader(classfileBuffer).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superName,
                        String[] interfaces) {
                    className[0] = name;
                }

                @Override
                public org.objectweb.asm.FieldVisitor visitField(
                        int access, String name, String descriptor, String signature, Object value) {
                    String key = name + "\t" + descriptor;
                    if (fields.putIfAbsent(key, new PinnedFieldShape(access, signature, value)) != null) {
                        throw new IllegalStateException("duplicate intermediary Minecraft Session field: " + key);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "intermediary Minecraft Session fields could not be inspected");
            malformed.initCause(error);
            throw malformed;
        }
        if (!expectedClassName.equals(className[0])) {
            throw new IllegalClassFormatException("class bytes do not match the expected Minecraft world-path class");
        }
        return fields;
    }

    private static void verifyPinnedFabricSessionExtensions(
            byte[] classfileBuffer, boolean fabricRegistrySyncVariant) throws IllegalClassFormatException {
        Set<String> actualMethods = methodSignatures(classfileBuffer, SESSION_CLASS);
        boolean hasRegisteredExtension = EXPECTED_FABRIC_SESSION_EXTENSION_FINGERPRINTS.keySet().stream()
                .anyMatch(actualMethods::contains);
        if (!fabricRegistrySyncVariant && !hasRegisteredExtension) return;
        for (Map.Entry<String, String> expectedMethod : EXPECTED_FABRIC_SESSION_EXTENSION_FINGERPRINTS.entrySet()) {
            String[] signature = expectedMethod.getKey().split("\\t", 2);
            String actualFingerprint = fingerprintMethodCode(
                    classfileBuffer, SESSION_CLASS, signature[0], signature[1]);
            if (!expectedMethod.getValue().equals(actualFingerprint)) {
                throw new IllegalClassFormatException(
                        "post-Mixin Minecraft Session." + signature[0] + signature[1]
                                + " differs from the pinned Fabric API registry-sync persistence contract"
                                + " (fingerprint=" + actualFingerprint + ")");
            }
        }
    }

    private static Set<String> methodSignatures(byte[] classfileBuffer, String expectedClassName)
            throws IllegalClassFormatException {
        Set<String> methods = new HashSet<>();
        String[] className = {null};
        try {
            new ClassReader(classfileBuffer).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superName,
                        String[] interfaces) {
                    className[0] = name;
                }

                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    methods.add(normalizeMixinMethodName(name) + "\t" + descriptor);
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "Minecraft world-path class method table could not be inspected safely");
            malformed.initCause(error);
            throw malformed;
        }
        if (!expectedClassName.equals(className[0])) {
            throw new IllegalClassFormatException("class bytes do not match the expected Minecraft world-path class");
        }
        return methods;
    }

    static void verifyPinnedCreateSessionMethod(byte[] classfileBuffer) throws IllegalClassFormatException {
        String className;
        try {
            className = new ClassReader(classfileBuffer).getClassName();
        } catch (RuntimeException | LinkageError malformed) {
            IllegalClassFormatException error = new IllegalClassFormatException(
                    "post-Mixin Minecraft LevelStorage class could not be inspected");
            error.initCause(malformed);
            throw error;
        }
        if (INTERMEDIARY_LEVEL_STORAGE_CLASS.equals(className)) {
            verifyIntermediaryClassSha256(
                    className, classfileBuffer, INTERMEDIARY_LEVEL_STORAGE_SHA256);
            return;
        }
        if (!LEVEL_STORAGE_CLASS.equals(className)) {
            throw new IllegalClassFormatException("post-Mixin bytes are not a pinned Minecraft LevelStorage class");
        }
        String actualFingerprint = fingerprintMethodCode(
                classfileBuffer, LEVEL_STORAGE_CLASS, CREATE_SESSION_METHOD, CREATE_SESSION_DESCRIPTOR);
        if (!EXPECTED_CREATE_SESSION_FINGERPRINT.equals(actualFingerprint)) {
            throw new IllegalClassFormatException(
                    "post-Mixin Minecraft LevelStorage.createSession code differs from the pinned Yarn 1.20.1"
                            + " authority-path contract (fingerprint=" + actualFingerprint + ")");
        }
    }

    /** Adds B after Minecraft's exact bind and D/S at every return of the pinned setupServer method. */
    static byte[] transformDedicatedServerReadiness(byte[] classfileBuffer) throws IllegalClassFormatException {
        String className;
        try {
            className = new ClassReader(classfileBuffer).getClassName();
        } catch (RuntimeException | LinkageError malformed) {
            IllegalClassFormatException error = new IllegalClassFormatException(
                    "post-Mixin Minecraft dedicated-server class could not be inspected");
            error.initCause(malformed);
            throw error;
        }
        MinecraftSymbols symbols = symbolsForClassName(className);
        if (INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(className)) {
            verifyIntermediaryClassSha256(
                    className, classfileBuffer, INTERMEDIARY_DEDICATED_SETUP_SERVER_SHA256);
        } else if (DEDICATED_SERVER_CLASS.equals(className)) {
            String setupFingerprint = fingerprintMethodCode(
                    classfileBuffer, DEDICATED_SERVER_CLASS, symbols.dedicatedSetupMethod, "()Z");
            if (!EXPECTED_DEDICATED_SETUP_SERVER_FINGERPRINT.equals(setupFingerprint)) {
                throw new IllegalClassFormatException(
                        "post-Mixin MinecraftDedicatedServer.setupServer differs from the pinned 1.20.1 body"
                                + " (fingerprint=" + setupFingerprint + ")");
            }
        } else {
            throw new IllegalClassFormatException("bytes are not a pinned MinecraftDedicatedServer class");
        }
        return rewriteDedicatedServerReadiness(classfileBuffer, symbols);
    }

    static byte[] rewriteDedicatedServerReadiness(byte[] classfileBuffer, MinecraftSymbols symbols)
            throws IllegalClassFormatException {
        String className = symbols.dedicatedServerClass;
        String methodName = symbols.dedicatedSetupMethod;
        int baseLocal = maxLocalsForMethod(classfileBuffer, className, methodName, "()Z");
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!className.equals(reader.getClassName())) {
            throw new IllegalClassFormatException("Minecraft dedicated-server bytes use the wrong symbol profile");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] setupCount = {0};
        int[] bindCount = {0};
        int[] setupReturnCount = {0};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!methodName.equals(name) || !"()Z".equals(descriptor)) return method;
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || setupCount[0]++ != 0) {
                    throw new IllegalStateException("MinecraftDedicatedServer setup method is not unique and concrete");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.IRETURN) {
                            setupReturnCount[0]++;
                            int resultLocal = baseLocal;
                            visitVarInsn(Opcodes.ISTORE, resultLocal);
                            visitVarInsn(Opcodes.ILOAD, resultLocal);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    AUTHENTICATED_BIND_CALLBACK,
                                    "reportVerifiedServerSetup",
                                    "(Z)V",
                                    false);
                            visitVarInsn(Opcodes.ILOAD, resultLocal);
                        }
                        super.visitInsn(opcode);
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor, boolean isInterface) {
                        boolean minecraftBind = opcode == Opcodes.INVOKEVIRTUAL
                                && symbols.serverNetworkIoClass.equals(owner)
                                && symbols.serverNetworkBindMethod.equals(calledName)
                                && symbols.serverNetworkBindDescriptor.equals(calledDescriptor)
                                && !isInterface;
                        if (!minecraftBind) {
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                            return;
                        }
                        if (bindCount[0]++ != 0) {
                            throw new IllegalStateException("Minecraft setupServer contains multiple server bind calls");
                        }
                        int networkIoLocal = baseLocal;
                        int addressLocal = baseLocal + 1;
                        int portLocal = baseLocal + 2;
                        visitVarInsn(Opcodes.ISTORE, portLocal);
                        visitVarInsn(Opcodes.ASTORE, addressLocal);
                        visitVarInsn(Opcodes.ASTORE, networkIoLocal);
                        visitVarInsn(Opcodes.ALOAD, networkIoLocal);
                        visitVarInsn(Opcodes.ALOAD, addressLocal);
                        visitVarInsn(Opcodes.ILOAD, portLocal);
                        super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);

                        visitVarInsn(Opcodes.ALOAD, 0);
                        visitVarInsn(Opcodes.ALOAD, networkIoLocal);
                        visitVarInsn(Opcodes.ALOAD, addressLocal);
                        visitVarInsn(Opcodes.ILOAD, portLocal);
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                AUTHENTICATED_BIND_CALLBACK,
                                "reportVerifiedAuthenticatedBind",
                                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/net/InetAddress;I)V",
                                false);
                    }
                };
            }
        }, ClassReader.EXPAND_FRAMES);
        if (setupCount[0] != 1 || bindCount[0] != 1 || setupReturnCount[0] == 0) {
            throw new IllegalClassFormatException(
                    "pinned Minecraft setupServer must contain one exact bind and at least one return"
                            + " (setup=" + setupCount[0] + ", bind=" + bindCount[0]
                            + ", returns=" + setupReturnCount[0] + ")");
        }
        return writer.toByteArray();
    }

    private static int maxLocalsForMethod(
            byte[] classfileBuffer, String expectedClassName, String expectedMethodName, String expectedDescriptor)
            throws IllegalClassFormatException {
        int[] locals = {-1};
        int[] classMatches = {0};
        try {
            new ClassReader(classfileBuffer).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superName,
                        String[] interfaces) {
                    if (expectedClassName.equals(name)) classMatches[0]++;
                }

                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    if (!expectedMethodName.equals(name) || !expectedDescriptor.equals(descriptor)) return null;
                    if (locals[0] != -1) {
                        throw new IllegalStateException("pinned Minecraft method is duplicated");
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMaxs(int maxStack, int maxLocals) {
                            locals[0] = maxLocals;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "pinned Minecraft setupServer local-variable table could not be inspected");
            malformed.initCause(error);
            throw malformed;
        }
        if (classMatches[0] != 1 || locals[0] < 1) {
            throw new IllegalClassFormatException("pinned Minecraft setupServer locals are absent or ambiguous");
        }
        return locals[0];
    }

    /** Stable SHA-256 over one method, ignoring debug metadata and class-level generic signatures. */
    static String fingerprintMethodCode(
            byte[] classfileBuffer, String expectedClassName, String methodName, String methodDescriptor)
            throws IllegalClassFormatException {
        return fingerprintMethodCode(
                classfileBuffer,
                expectedClassName,
                methodName,
                methodDescriptor,
                (owner, name) -> normalizeMixinMethodName(name));
    }

    static String fingerprintMethodCode(
            byte[] classfileBuffer,
            String expectedClassName,
            String methodName,
            String methodDescriptor,
            UnaryOperator<String> methodNameNormalizer)
            throws IllegalClassFormatException {
        if (methodNameNormalizer == null) {
            throw new IllegalArgumentException("method fingerprint requires a method-name normalizer");
        }
        return fingerprintMethodCode(
                classfileBuffer,
                expectedClassName,
                methodName,
                methodDescriptor,
                (owner, name) -> expectedClassName.equals(owner) ? methodNameNormalizer.apply(name) : name);
    }

    private static String fingerprintMethodCode(
            byte[] classfileBuffer,
            String expectedClassName,
            String methodName,
            String methodDescriptor,
            BiFunction<String, String, String> methodNameNormalizer)
            throws IllegalClassFormatException {
        if (methodName == null || methodDescriptor == null) {
            throw new IllegalArgumentException("method fingerprint requires an exact method name and descriptor");
        }
        if (methodNameNormalizer == null) {
            throw new IllegalArgumentException("method fingerprint requires a method-name normalizer");
        }
        return fingerprintMethodCodeUnchecked(
                classfileBuffer, expectedClassName, methodName, methodDescriptor, methodNameNormalizer);
    }

    private static String fingerprintMethodCodeUnchecked(
            byte[] classfileBuffer,
            String expectedClassName,
            String methodName,
            String methodDescriptor,
            BiFunction<String, String, String> methodNameNormalizer)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Minecraft world-path class bytes are empty");
        }
        StringBuilder trace = new StringBuilder(8192);
        String[] observedClassName = {null};
        int[] observedMethodCount = {0};
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                        int version,
                        int access,
                        String name,
                        String signature,
                        String superName,
                        String[] interfaces) {
                    observedClassName[0] = name;
                    appendTrace(trace, "class", name, Integer.toString(version),
                            Integer.toString(access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)),
                            superName, String.join(",", interfaces));
                }

                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    String normalizedName = methodNameNormalizer.apply(expectedClassName, name);
                    if (!methodName.equals(normalizedName) || !methodDescriptor.equals(descriptor)) {
                        return null;
                    }
                    observedMethodCount[0]++;
                    appendTrace(trace, "method", normalizedName, descriptor, signature,
                            Integer.toString(access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)),
                            exceptions == null ? "" : String.join(",", exceptions));
                    Map<org.objectweb.asm.Label, Integer> labels = new IdentityHashMap<>();
                    return new MethodVisitor(Opcodes.ASM9) {
                        private int labelId(org.objectweb.asm.Label label) {
                            return labels.computeIfAbsent(label, ignored -> labels.size());
                        }

                        @Override public void visitInsn(int opcode) {
                            appendTrace(trace, "insn", Integer.toString(opcode));
                        }

                        @Override public void visitIntInsn(int opcode, int operand) {
                            appendTrace(trace, "int", Integer.toString(opcode), Integer.toString(operand));
                        }

                        @Override public void visitVarInsn(int opcode, int variable) {
                            appendTrace(trace, "var", Integer.toString(opcode), Integer.toString(variable));
                        }

                        @Override public void visitTypeInsn(int opcode, String type) {
                            appendTrace(trace, "type", Integer.toString(opcode), type);
                        }

                        @Override public void visitFieldInsn(int opcode, String owner, String field, String desc) {
                            appendTrace(trace, "fieldInsn", Integer.toString(opcode), owner, field, desc);
                        }

                        @Override public void visitMethodInsn(
                                int opcode, String owner, String calledName, String desc, boolean isInterface) {
                            appendTrace(trace, "methodInsn", Integer.toString(opcode), owner,
                                    methodNameNormalizer.apply(owner, calledName), desc, Boolean.toString(isInterface));
                        }

                        @Override public void visitInvokeDynamicInsn(
                                String invokedName, String desc, org.objectweb.asm.Handle bootstrap, Object... args) {
                            String[] tracedArgs = new String[args.length];
                            for (int index = 0; index < args.length; index++) {
                                tracedArgs[index] = traceConstant(args[index], methodNameNormalizer);
                            }
                            appendTrace(trace, "invokeDynamic", invokedName, desc,
                                    traceConstant(bootstrap, methodNameNormalizer), String.join(";", tracedArgs));
                        }

                        @Override public void visitJumpInsn(int opcode, org.objectweb.asm.Label target) {
                            appendTrace(trace, "jump", Integer.toString(opcode), Integer.toString(labelId(target)));
                        }

                        @Override public void visitLabel(org.objectweb.asm.Label label) {
                            appendTrace(trace, "label", Integer.toString(labelId(label)));
                        }

                        @Override public void visitLdcInsn(Object value) {
                            appendTrace(trace, "ldc", traceConstant(value, methodNameNormalizer));
                        }

                        @Override public void visitIincInsn(int variable, int increment) {
                            appendTrace(trace, "iinc", Integer.toString(variable), Integer.toString(increment));
                        }

                        @Override public void visitTableSwitchInsn(
                                int min, int max, org.objectweb.asm.Label defaultTarget,
                                org.objectweb.asm.Label... targets) {
                            String[] ids = new String[targets.length];
                            for (int index = 0; index < targets.length; index++) {
                                ids[index] = Integer.toString(labelId(targets[index]));
                            }
                            appendTrace(trace, "tableSwitch", Integer.toString(min), Integer.toString(max),
                                    Integer.toString(labelId(defaultTarget)), String.join(",", ids));
                        }

                        @Override public void visitLookupSwitchInsn(
                                org.objectweb.asm.Label defaultTarget, int[] keys, org.objectweb.asm.Label[] targets) {
                            String[] ids = new String[targets.length];
                            for (int index = 0; index < targets.length; index++) {
                                ids[index] = Integer.toString(labelId(targets[index]));
                            }
                            appendTrace(trace, "lookupSwitch", Integer.toString(labelId(defaultTarget)),
                                    java.util.Arrays.toString(keys), String.join(",", ids));
                        }

                        @Override public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
                            appendTrace(trace, "multiArray", descriptor, Integer.toString(dimensions));
                        }

                        @Override public void visitTryCatchBlock(
                                org.objectweb.asm.Label start,
                                org.objectweb.asm.Label end,
                                org.objectweb.asm.Label handler,
                                String type) {
                            appendTrace(trace, "tryCatch", Integer.toString(labelId(start)),
                                    Integer.toString(labelId(end)), Integer.toString(labelId(handler)), type);
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "Minecraft world-path class code could not be inspected safely");
            malformed.initCause(error);
            throw malformed;
        }
        if (!expectedClassName.equals(observedClassName[0])) {
            throw new IllegalClassFormatException("class bytes do not match the expected Minecraft world-path class");
        }
        if (observedMethodCount[0] != 1) {
            throw new IllegalClassFormatException(
                    "pinned Minecraft method is missing or duplicated: " + methodName + methodDescriptor);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(trace.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("JDK has no SHA-256 implementation", impossible);
        }
    }

    private static String traceConstant(
            Object value, BiFunction<String, String, String> methodNameNormalizer) {
        if (value == null) return "null";
        if (value instanceof org.objectweb.asm.Handle handle) {
            return "handle:" + handle.getTag() + ":" + handle.getOwner() + ":"
                    + methodNameNormalizer.apply(handle.getOwner(), handle.getName())
                    + ":" + handle.getDesc() + ":" + handle.isInterface();
        }
        if (value instanceof org.objectweb.asm.Type type) return "type:" + type.getDescriptor();
        if (value instanceof org.objectweb.asm.ConstantDynamic dynamic) {
            StringBuilder traced = new StringBuilder("constantDynamic:")
                    .append(dynamic.getName()).append(':').append(dynamic.getDescriptor()).append(':')
                    .append(traceConstant(dynamic.getBootstrapMethod(), methodNameNormalizer));
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                traced.append(':').append(traceConstant(
                        dynamic.getBootstrapMethodArgument(index), methodNameNormalizer));
            }
            return traced.toString();
        }
        return value.getClass().getName() + ":" + value;
    }

    static String normalizeMixinMethodName(String methodName) {
        String handlerPrefix = "handler$";
        if (!methodName.startsWith(handlerPrefix)) return methodName;
        int generatedPrefixEnd = methodName.indexOf('$', handlerPrefix.length());
        if (generatedPrefixEnd < 0) return methodName;
        String mixinMethod = methodName.substring(generatedPrefixEnd + 1);
        String registrySyncPrefix = "fabric-registry-sync-v0$";
        if (!mixinMethod.startsWith(registrySyncPrefix)) return methodName;
        return "handler$<fabric-registry-sync-v0>$" + mixinMethod.substring(registrySyncPrefix.length());
    }

    private static void appendTrace(StringBuilder trace, String event, String... values) {
        trace.append(event.length()).append(':').append(event);
        for (String value : values) {
            String safe = value == null ? "<null>" : value;
            trace.append(safe.length()).append(':').append(safe);
        }
        trace.append('\n');
    }

    private static String simpleClassName(String internalName) {
        int separator = internalName.lastIndexOf('$');
        return separator < 0 ? internalName : internalName.substring(separator + 1);
    }

    static boolean isTrustedKnotLoader(ClassLoader loader) throws ClassNotFoundException {
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
        return knotClass.getClassLoader() == systemLoader && loader.getClass() == knotClass;
    }

    static byte[] transformLevelStorage(byte[] classfileBuffer, int worldDirectoryFd)
            throws IllegalClassFormatException {
        return transformLevelStorage(classfileBuffer, worldDirectoryFd, false);
    }

    static byte[] transformLevelStorage(
            byte[] classfileBuffer, int worldDirectoryFd, boolean verifiedKnotLoader)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Minecraft LevelStorage classfile is empty");
        }
        String className;
        try {
            className = new ClassReader(classfileBuffer).getClassName();
        } catch (RuntimeException | LinkageError malformed) {
            IllegalClassFormatException error = new IllegalClassFormatException(
                    "Minecraft LevelStorage class could not be inspected");
            error.initCause(malformed);
            throw error;
        }
        MinecraftSymbols symbols = symbolsForClassName(className);
        verifyPinnedCreateSessionMethod(classfileBuffer);
        return rewriteLevelStorageClass(classfileBuffer, worldDirectoryFd, verifiedKnotLoader, symbols);
    }

    static byte[] rewriteLevelStorageClass(
            byte[] classfileBuffer, int worldDirectoryFd, boolean verifiedKnotLoader, MinecraftSymbols symbols)
            throws IllegalClassFormatException {
        try {
            int[] methodMatches = {0};
            int[] constructorMatches = {0};
            int[] helperMatches = {0};
            int[] sessionPathVerifierCalls = {0};
            int[] sessionPathVerifierMatches = {0};
            int[] sessionReturns = {0};
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!symbols.levelStorageClass.equals(reader.getClassName())) {
                throw new IllegalClassFormatException("class bytes are not Minecraft LevelStorage");
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (REDIRECT_HELPER.equals(name) && REDIRECT_HELPER_DESCRIPTOR.equals(descriptor)) {
                        helperMatches[0]++;
                    }
                    if (SESSION_PATH_VERIFIER.equals(name)
                            && SESSION_PATH_VERIFIER_DESCRIPTOR.equals(descriptor)) {
                        sessionPathVerifierMatches[0]++;
                    }
                    if (!symbols.createSessionMethod.equals(name)
                            || !symbols.createSessionDescriptor.equals(descriptor)) {
                        return method;
                    }
                    methodMatches[0]++;
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                sessionReturns[0]++;
                                super.visitInsn(Opcodes.DUP);
                                super.visitLdcInsn(worldDirectoryFd);
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(
                                        Opcodes.INVOKEVIRTUAL,
                                        "java/lang/Object",
                                        "getClass",
                                        "()Ljava/lang/Class;",
                                        false);
                                super.visitInsn(verifiedKnotLoader ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                super.visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        symbols.levelStorageClass,
                                        SESSION_PATH_VERIFIER,
                                        SESSION_PATH_VERIFIER_DESCRIPTOR,
                                        false);
                                sessionPathVerifierCalls[0]++;
                            }
                            super.visitInsn(opcode);
                        }

                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            if (opcode == Opcodes.INVOKESPECIAL
                                    && symbols.sessionClass.equals(owner)
                                    && "<init>".equals(calledName)
                                    && symbols.sessionConstructorDescriptor.equals(calledDescriptor)) {
                                constructorMatches[0]++;
                                super.visitLdcInsn(worldDirectoryFd);
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(
                                        Opcodes.INVOKEVIRTUAL,
                                        "java/lang/Object",
                                        "getClass",
                                        "()Ljava/lang/Class;",
                                        false);
                                super.visitInsn(verifiedKnotLoader ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                super.visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        symbols.levelStorageClass,
                                        REDIRECT_HELPER,
                                        REDIRECT_HELPER_DESCRIPTOR,
                                        false);
                            }
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if (helperMatches[0] == 0) {
                        MethodVisitor helper = super.visitMethod(
                                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                                REDIRECT_HELPER,
                                REDIRECT_HELPER_DESCRIPTOR,
                                null,
                                null);
                        addRedirectHelper(helper, verifiedKnotLoader);
                    }
                    if (sessionPathVerifierMatches[0] == 0) {
                        MethodVisitor verifier = super.visitMethod(
                                Opcodes.ACC_PRIVATE
                                        | Opcodes.ACC_STATIC
                                        | Opcodes.ACC_NATIVE
                                        | Opcodes.ACC_SYNTHETIC,
                                SESSION_PATH_VERIFIER,
                                SESSION_PATH_VERIFIER_DESCRIPTOR,
                                null,
                                null);
                        verifier.visitEnd();
                    }
                    super.visitEnd();
                }
            };

            reader.accept(visitor, 0);
            if (methodMatches[0] != 1 || constructorMatches[0] != 1 || helperMatches[0] != 0
                    || sessionPathVerifierMatches[0] != 0 || sessionReturns[0] != 1
                    || sessionPathVerifierCalls[0] != 1) {
                throw new IllegalClassFormatException(
                        "Minecraft LevelStorage session factory did not match the pinned 1.20.1 shape"
                                + " (method matches=" + methodMatches[0]
                                + ", session constructor matches=" + constructorMatches[0]
                                + ", redirect helper collisions=" + helperMatches[0]
                                + ", session returns=" + sessionReturns[0]
                                + ", verifier collisions=" + sessionPathVerifierMatches[0]
                                + ", session verifications=" + sessionPathVerifierCalls[0] + ")");
            }
            return writer.toByteArray();
        } catch (IllegalClassFormatException error) {
            throw error;
        } catch (RuntimeException | LinkageError | StackOverflowError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "Minecraft LevelStorage classfile could not be safely transformed");
            malformed.initCause(error);
            throw malformed;
        }
    }

    static void verifyGuardedLevelStorage(byte[] classfileBuffer) throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("post-Mixin LevelStorage bytes are empty");
        }
        ClassReader reader;
        MinecraftSymbols symbols;
        try {
            reader = new ClassReader(classfileBuffer);
            symbols = symbolsForClassName(reader.getClassName());
        } catch (RuntimeException | LinkageError malformed) {
            IllegalClassFormatException error = new IllegalClassFormatException(
                    "post-Mixin LevelStorage profile could not be inspected");
            error.initCause(malformed);
            throw error;
        }
        int[] sessionMethods = {0};
        int[] redirectCalls = {0};
        int[] verifierCalls = {0};
        int[] sessionConstructors = {0};
        int[] sessionReturns = {0};
        int[] verifierDeclarations = {0};
        int[] redirectHelpers = {0};
        int[] directoryChecks = {0};
        int[] sameFileChecks = {0};
        try {
            if (!symbols.levelStorageClass.equals(reader.getClassName())) {
                throw new IllegalClassFormatException("post-Mixin bytes are not Minecraft LevelStorage");
            }
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    if (SESSION_PATH_VERIFIER.equals(name)
                            && SESSION_PATH_VERIFIER_DESCRIPTOR.equals(descriptor)
                            && (access & (Opcodes.ACC_PRIVATE
                                            | Opcodes.ACC_STATIC
                                            | Opcodes.ACC_NATIVE
                                            | Opcodes.ACC_SYNTHETIC))
                                    == (Opcodes.ACC_PRIVATE
                                            | Opcodes.ACC_STATIC
                                            | Opcodes.ACC_NATIVE
                                            | Opcodes.ACC_SYNTHETIC)) {
                        verifierDeclarations[0]++;
                    }
                    if (REDIRECT_HELPER.equals(name) && REDIRECT_HELPER_DESCRIPTOR.equals(descriptor)) {
                        redirectHelpers[0]++;
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(
                                    int opcode,
                                    String owner,
                                    String calledName,
                                    String calledDescriptor,
                                    boolean isInterface) {
                                if (opcode == Opcodes.INVOKESTATIC
                                        && "java/nio/file/Files".equals(owner)
                                        && "isDirectory".equals(calledName)) {
                                    directoryChecks[0]++;
                                }
                                if (opcode == Opcodes.INVOKESTATIC
                                        && "java/nio/file/Files".equals(owner)
                                        && "isSameFile".equals(calledName)) {
                                    sameFileChecks[0]++;
                                }
                            }
                        };
                    }
                    if (!symbols.createSessionMethod.equals(name)
                            || !symbols.createSessionDescriptor.equals(descriptor)) {
                        return null;
                    }
                    sessionMethods[0]++;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                sessionReturns[0]++;
                            }
                        }

                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            if (opcode == Opcodes.INVOKESPECIAL
                                    && symbols.sessionClass.equals(owner)
                                    && "<init>".equals(calledName)
                                    && symbols.sessionConstructorDescriptor.equals(calledDescriptor)) {
                                sessionConstructors[0]++;
                            }
                            if (opcode == Opcodes.INVOKESTATIC
                                    && symbols.levelStorageClass.equals(owner)
                                    && REDIRECT_HELPER.equals(calledName)
                                    && REDIRECT_HELPER_DESCRIPTOR.equals(calledDescriptor)) {
                                redirectCalls[0]++;
                            }
                            if (opcode == Opcodes.INVOKESTATIC
                                    && symbols.levelStorageClass.equals(owner)
                                    && SESSION_PATH_VERIFIER.equals(calledName)
                                    && SESSION_PATH_VERIFIER_DESCRIPTOR.equals(calledDescriptor)) {
                                verifierCalls[0]++;
                            }
                        }
                    };
                }
            }, 0);
        } catch (IllegalClassFormatException error) {
            throw error;
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "post-Mixin LevelStorage bytes could not be inspected safely");
            malformed.initCause(error);
            throw malformed;
        }
        if (sessionMethods[0] != 1 || sessionConstructors[0] != 1 || sessionReturns[0] != 1
                || redirectCalls[0] != 1 || verifierCalls[0] != 1 || verifierDeclarations[0] != 1
                || redirectHelpers[0] != 1
                || directoryChecks[0] != 1 || sameFileChecks[0] != 1) {
            throw new IllegalClassFormatException(
                    "post-Mixin LevelStorage no longer contains exactly one guarded Session construction"
                            + " (methods=" + sessionMethods[0]
                            + ", constructors=" + sessionConstructors[0]
                            + ", returns=" + sessionReturns[0]
                            + ", redirect calls=" + redirectCalls[0]
                            + ", path verifiers=" + verifierCalls[0]
                            + ", native verifier declarations=" + verifierDeclarations[0]
                            + ", helpers=" + redirectHelpers[0]
                            + ", directory checks=" + directoryChecks[0]
                            + ", inode checks=" + sameFileChecks[0] + ")");
        }
    }

    static void verifyConstructedSessionPath(
            Object session, int worldDirectoryFd, Class<?> levelStorageClass, boolean verifiedKnotLoader) {
        StackWalker.StackFrame caller = EVIDENCE_ORIGIN_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || caller.getDeclaringClass() != PostMixinObserverAgent.class
                || !"verifyAndReportConstructedSessionPath".equals(caller.getMethodName())
                || !"(Ljava/lang/Object;ILjava/lang/Class;)V".equals(caller.getDescriptor())) {
            throw new SecurityException("constructed Session verification was called outside the authenticated callback");
        }
        if (session == null || levelStorageClass == null) {
            throw new IllegalStateException("Minecraft returned an empty world Session or LevelStorage class");
        }
        MinecraftSymbols symbols;
        try {
            symbols = symbolsForClassName(levelStorageClass.getName().replace('.', '/'));
        } catch (IllegalArgumentException unrecognized) {
            throw new IllegalStateException("Minecraft returned an unrecognized LevelStorage class", unrecognized);
        }
        if (!symbols.levelStorageClass.replace('/', '.').equals(levelStorageClass.getName())
                || !symbols.sessionClass.replace('/', '.').equals(session.getClass().getName())) {
            throw new IllegalStateException("Minecraft returned an unexpected world Session object");
        }
        try {
            if (verifiedKnotLoader
                    && (session.getClass().getClassLoader() != levelStorageClass.getClassLoader()
                            || !isTrustedKnotLoader(levelStorageClass.getClassLoader()))) {
                throw new IllegalStateException("world Session was not constructed by the verified Knot loader");
            }
            Path authorityDirectory = Path.of("/proc/self/fd", Integer.toString(worldDirectoryFd));
            if (worldDirectoryFd < 3) {
                throw new IllegalStateException("world authority descriptor is invalid");
            }
            verifySessionPathMatchesAuthority(session, authorityDirectory, symbols);
            verifySessionPathResolvers(session, authorityDirectory, symbols);
            if (verifiedKnotLoader) {
                PostMixinObserverAgent.reportVerifiedSessionPath();
            }
        } catch (ReflectiveOperationException | java.io.IOException error) {
            throw new IllegalStateException("cannot verify the constructed Minecraft world Session path", error);
        }
    }

    static void verifySessionPathMatchesAuthority(Object session, Path authorityDirectory) {
        if (session == null) {
            throw new IllegalArgumentException("constructed Session and authority directory are required");
        }
        MinecraftSymbols symbols = symbolsForClassName(session.getClass().getName().replace('.', '/'));
        verifySessionPathMatchesAuthority(session, authorityDirectory, symbols);
    }

    static void verifySessionPathMatchesAuthority(
            Object session, Path authorityDirectory, MinecraftSymbols symbols) {
        if (session == null || authorityDirectory == null) {
            throw new IllegalArgumentException("constructed Session and authority directory are required");
        }
        try {
            var directoryField = session.getClass().getDeclaredField(symbols.sessionDirectoryField);
            if (java.lang.reflect.Modifier.isStatic(directoryField.getModifiers())
                    || (!directoryField.canAccess(session) && !directoryField.trySetAccessible())) {
                throw new IllegalStateException("Minecraft world Session directory field is not safely readable");
            }
            Object value = directoryField.get(session);
            Path sessionDirectory;
            if (value instanceof Path path) {
                sessionDirectory = path;
            } else if (value != null
                    && symbols.levelSaveClass.replace('/', '.').equals(value.getClass().getName())
                    && value.getClass().getClassLoader() == session.getClass().getClassLoader()) {
                var pathAccessor = value.getClass().getMethod(symbols.levelSavePathMethod);
                if (pathAccessor.getReturnType() != Path.class) {
                    throw new IllegalStateException("Minecraft LevelSave path accessor has an unexpected type");
                }
                Object path = pathAccessor.invoke(value);
                if (!(path instanceof Path typedPath)) {
                    throw new IllegalStateException("Minecraft LevelSave path accessor returned an unexpected value");
                }
                sessionDirectory = typedPath;
            } else {
                throw new IllegalStateException("Minecraft world Session directory has an unexpected type");
            }
            if (!Files.isDirectory(authorityDirectory)
                    || !Files.isSameFile(sessionDirectory, authorityDirectory)) {
                throw new IllegalStateException(
                        "constructed Minecraft Session does not retain the inherited world authority inode");
            }
        } catch (ReflectiveOperationException | java.io.IOException error) {
            throw new IllegalStateException("cannot verify the constructed Minecraft world Session path", error);
        }
    }

    private static void verifySessionPathResolvers(
            Object session, Path authorityDirectory, MinecraftSymbols symbols)
            throws ReflectiveOperationException, java.io.IOException {
        if (!symbols.sessionClass.replace('/', '.').equals(session.getClass().getName())) {
            return;
        }
        ClassLoader loader = session.getClass().getClassLoader();
        Class<?> worldSavePathClass = Class.forName(symbols.worldSavePathClass.replace('/', '.'), false, loader);
        Class<?> levelSaveClass = Class.forName(symbols.levelSaveClass.replace('/', '.'), false, loader);
        Class<?> registryKeyClass = Class.forName(symbols.registryKeyClass.replace('/', '.'), false, loader);
        var directoryField = session.getClass().getDeclaredField(symbols.sessionDirectoryField);
        if (java.lang.reflect.Modifier.isStatic(directoryField.getModifiers())
                || (!directoryField.canAccess(session) && !directoryField.trySetAccessible())) {
            throw new IllegalStateException("Minecraft world Session directory field is not safely readable");
        }
        Object levelSave = directoryField.get(session);
        if (levelSave == null || levelSave.getClass() != levelSaveClass
                || levelSave.getClass().getClassLoader() != loader) {
            throw new IllegalStateException("Minecraft world Session has an unexpected LevelSave instance");
        }

        var sessionDirectory = session.getClass().getMethod(symbols.sessionGetDirectoryMethod, worldSavePathClass);
        var levelSavePath = levelSaveClass.getMethod(symbols.levelSaveGetPathMethod, worldSavePathClass);
        if (sessionDirectory.getReturnType() != Path.class || levelSavePath.getReturnType() != Path.class) {
            throw new IllegalStateException("Minecraft world path resolver has an unexpected return type");
        }
        int worldSavePathConstants = 0;
        for (var field : worldSavePathClass.getFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())
                    || field.getType() != worldSavePathClass) {
                continue;
            }
            Object key = field.get(null);
            Path sessionPath = requirePath(sessionDirectory.invoke(session, key), "Session.getDirectory");
            Path levelPath = requirePath(levelSavePath.invoke(levelSave, key), "LevelSave.getPath");
            if (!sessionPath.toAbsolutePath().normalize().equals(levelPath.toAbsolutePath().normalize())) {
                throw new IllegalStateException(
                        "Minecraft Session directory differs from the pinned LevelSave path for " + field.getName());
            }
            verifyPathRemainsWithinAuthority(sessionPath, authorityDirectory);
            worldSavePathConstants++;
        }
        if (worldSavePathConstants == 0) {
            throw new IllegalStateException("Minecraft WorldSavePath constants could not be enumerated");
        }

        var sessionWorldDirectory = session.getClass().getMethod(
                symbols.sessionGetWorldDirectoryMethod, registryKeyClass);
        if (sessionWorldDirectory.getReturnType() != Path.class) {
            throw new IllegalStateException("Minecraft world-dimension path resolver has an unexpected return type");
        }
        Class<?> worldClass = Class.forName(symbols.worldClass.replace('/', '.'), false, loader);
        for (String fieldName : new String[] {
                symbols.overworldField, symbols.netherField, symbols.endField
        }) {
            Object worldKey = worldClass.getField(fieldName).get(null);
            Path worldPath = requirePath(
                    sessionWorldDirectory.invoke(session, worldKey), "Session world-directory resolver(" + fieldName + ")");
            verifyPathRemainsWithinAuthority(worldPath, authorityDirectory);
        }

        var iconFile = session.getClass().getMethod(symbols.sessionGetIconFileMethod);
        Object iconValue = iconFile.invoke(session);
        if (!(iconValue instanceof java.util.Optional<?> icon)) {
            throw new IllegalStateException("Minecraft Session icon path accessor returned an unexpected value");
        }
        if (icon.isPresent()) {
            verifyPathRemainsWithinAuthority(requirePath(icon.get(), "Session.getIconFile"), authorityDirectory);
        }
    }

    private static Path requirePath(Object value, String source) {
        if (!(value instanceof Path path)) {
            throw new IllegalStateException(source + " did not return a filesystem path");
        }
        return path;
    }

    static void verifyPathRemainsWithinAuthority(Path candidate, Path authorityDirectory)
            throws java.io.IOException {
        Path authority = authorityDirectory.toAbsolutePath().normalize();
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(authority)) {
            throw new IllegalStateException("Minecraft world path escapes the inherited authority directory");
        }
        Path realAuthority = authorityDirectory.toRealPath();
        Path current = authority;
        for (Path segment : authority.relativize(normalized)) {
            current = current.resolve(segment);
            if (Files.exists(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !current.toRealPath().startsWith(realAuthority)) {
                throw new IllegalStateException("Minecraft world path traverses a symlink outside its authority");
            }
        }
    }

    private static void addRedirectHelper(MethodVisitor method, boolean verifiedKnotLoader) {
        method.visitCode();
        org.objectweb.asm.Label directoryOpen = new org.objectweb.asm.Label();
        org.objectweb.asm.Label sameDirectory = new org.objectweb.asm.Label();

        method.visitTypeInsn(Opcodes.NEW, "java/io/File");
        method.visitInsn(Opcodes.DUP);
        method.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn("/proc/self/fd/");
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/lang/StringBuilder",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ILOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "toString",
                "(I)Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "toString",
                "()Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/io/File",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/io/File",
                "toPath",
                "()Ljava/nio/file/Path;",
                false);
        method.visitVarInsn(Opcodes.ASTORE, 4);

        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/nio/file/LinkOption");
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/nio/file/Files",
                "isDirectory",
                "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z",
                false);
        method.visitJumpInsn(Opcodes.IFNE, directoryOpen);
        throwIllegalState(method, "inherited world authority descriptor is no longer a directory");

        method.visitLabel(directoryOpen);
        method.visitFrame(Opcodes.F_APPEND, 1, new Object[] {"java/nio/file/Path"}, 0, null);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/nio/file/Files",
                "isSameFile",
                "(Ljava/nio/file/Path;Ljava/nio/file/Path;)Z",
                false);
        method.visitJumpInsn(Opcodes.IFNE, sameDirectory);
        throwIllegalState(method, "resolved Minecraft world path does not match inherited authority inode");

        method.visitLabel(sameDirectory);
        method.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                "java/lang/System",
                "err",
                "Ljava/io/PrintStream;");
        method.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn("RS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=");
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/lang/StringBuilder",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ILOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "toString",
                "(I)Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitLdcInsn(" loader=");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getClassLoader",
                "()Ljava/lang/ClassLoader;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Object",
                "getClass",
                "()Ljava/lang/Class;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getName",
                "()Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitLdcInsn(" loader_verified=");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitVarInsn(Opcodes.ILOAD, 3);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Boolean",
                "toString",
                "(Z)Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitLdcInsn(" world=");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(
                Opcodes.INVOKEINTERFACE,
                "java/nio/file/Path",
                "toString",
                "()Ljava/lang/String;",
                true);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "toString",
                "()Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/io/PrintStream",
                "println",
                "(Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private static void throwIllegalState(MethodVisitor method, String message) {
        method.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn(message);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/lang/IllegalStateException",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitInsn(Opcodes.ATHROW);
    }

    private static byte[] failClosed(String reason) {
        try {
            System.err.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_FAILED detail=" + reason);
        } catch (Throwable ignored) {
            // Diagnostics must never turn a rejection into a swallowed transformer exception.
        }
        try {
            Runtime.getRuntime().halt(86);
        } catch (Throwable ignored) {
            // Instrumentation treats a transformer exception as an unchanged class. Returning
            // invalid class bytes keeps the JVM from defining an unguarded LevelStorage even
            // when a SecurityManager denies exitVM or another failure blocks halt.
        }
        return REJECTED_CLASSFILE;
    }
}
