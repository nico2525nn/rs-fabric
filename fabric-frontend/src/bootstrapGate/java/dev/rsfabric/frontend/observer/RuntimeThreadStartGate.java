package dev.rsfabric.frontend.observer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.StackWalker;
import java.lang.StackWalker.StackFrame;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;

/** Bootstrap-visible call sites injected into JDK methods guarded before user code can run. */
public final class RuntimeThreadStartGate {
    private static volatile MethodHandle threadStartHandler;
    private static volatile MethodHandle hiddenClassHandler;
    private static volatile MethodHandle classDefinitionAuthorizer;
    private static volatile MethodHandle classDefinitionCanceler;
    private static final ThreadLocal<Boolean> OBSERVER_CALLBACK_ACTIVE = new ThreadLocal<>();
    private static final Class<?> LAMBDA_FORM_CLASS = bootstrapClass("java.lang.invoke.LambdaForm");
    private static final Class<?> LAMBDA_FORM_NAMED_FUNCTION_CLASS =
            bootstrapClass("java.lang.invoke.LambdaForm$NamedFunction");
    private static final Class<?> INVOKER_BYTECODE_GENERATOR_CLASS =
            bootstrapClass("java.lang.invoke.InvokerBytecodeGenerator");
    private static final Class<?> CLASS_DEFINER_CLASS =
            bootstrapClass("java.lang.invoke.MethodHandles$Lookup$ClassDefiner");
    private static final Class<?> INNER_CLASS_LAMBDA_METAFACTORY_CLASS =
            bootstrapClass("java.lang.invoke.InnerClassLambdaMetafactory");
    private static final Class<?> LAMBDA_METAFACTORY_CLASS = bootstrapClass("java.lang.invoke.LambdaMetafactory");
    private static final Class<?> BOOTSTRAP_METHOD_INVOKER_CLASS =
            bootstrapClass("java.lang.invoke.BootstrapMethodInvoker");
    private static final Class<?> CALL_SITE_CLASS = bootstrapClass("java.lang.invoke.CallSite");
    private static final Class<?> METHOD_HANDLE_NATIVES_CLASS = bootstrapClass("java.lang.invoke.MethodHandleNatives");
    private static final Class<?> BIND_CALLER_CLASS =
            bootstrapClass("java.lang.invoke.MethodHandleImpl$BindCaller");
    private static final Class<?> BIND_CALLER_CACHE_CLASS =
            bootstrapClass("java.lang.invoke.MethodHandleImpl$BindCaller$1");
    private static final Class<?> JFR_EVENT_HANDLER_CLASS =
            bootstrapClass("jdk.jfr.internal.handlers.EventHandler");
    private static final Class<?> JFR_SECURITY_SUPPORT_ACTION_CLASS =
            bootstrapClass("jdk.jfr.internal.SecuritySupport$6");
    private static final Class<?> ACCESS_CONTROLLER_CLASS = bootstrapClass("java.security.AccessController");
    private static final Class<?> JFR_SECURITY_SUPPORT_CLASS = bootstrapClass("jdk.jfr.internal.SecuritySupport");
    private static final Class<?> JFR_EVENT_HANDLER_CREATOR_CLASS =
            bootstrapClass("jdk.jfr.internal.EventHandlerCreator");
    private static final StackWalker CALLER_WALKER = StackWalker.getInstance(Set.of(
            StackWalker.Option.RETAIN_CLASS_REFERENCE,
            StackWalker.Option.SHOW_HIDDEN_FRAMES,
            StackWalker.Option.SHOW_REFLECT_FRAMES));
    private static final Function<Stream<StackFrame>, List<StackFrame>> CAPTURE_FRAMES = Stream::toList;
    private static final AtomicBoolean NESTED_LAMBDA_FORM_ALLOWED_REPORTED = new AtomicBoolean();
    // JDK 17 MethodHandleNatives.Constants.HIDDEN_CLASS; the runtime is version-pinned.
    private static final int HIDDEN_CLASS_FLAG = 2;
    private static final String CLASS_DEFINER_DEFINE_DESCRIPTOR = "(ZLjava/lang/Object;)Ljava/lang/Class;";
    private static final String CLASS_DEFINER_SIMPLE_DEFINE_DESCRIPTOR = "(Z)Ljava/lang/Class;";
    private static final String BIND_CALLER_INVOKER_DESCRIPTOR =
            "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;";
    private static final String LOOKUP_DEFINE_CLASS_DESCRIPTOR = "([B)Ljava/lang/Class;";
    private static final String JFR_ACTION_RUN_CLASS_DESCRIPTOR = "()Ljava/lang/Class;";
    private static final String JFR_ACTION_RUN_OBJECT_DESCRIPTOR = "()Ljava/lang/Object;";
    private static final String ACCESS_CONTROLLER_EXECUTE_PRIVILEGED_DESCRIPTOR =
            "(Ljava/security/PrivilegedAction;Ljava/security/AccessControlContext;Ljava/lang/Class;)"
                    + "Ljava/lang/Object;";
    private static final String ACCESS_CONTROLLER_DO_PRIVILEGED_DESCRIPTOR =
            "(Ljava/security/PrivilegedAction;)Ljava/lang/Object;";
    private static final String JFR_SECURITY_SUPPORT_DEFINE_CLASS_DESCRIPTOR =
            "(Ljava/lang/Class;[B)Ljava/lang/Class;";
    private static final String JFR_EVENT_HANDLER_CREATE_DESCRIPTOR = "()Ljava/lang/Class;";
    private static final String CLASS_DEFINER_AS_LOOKUP_DESCRIPTOR = "(Z)Ljava/lang/invoke/MethodHandles$Lookup;";
    private static final String CLASS_DEFINER_AS_LOOKUP_WITH_DATA_DESCRIPTOR =
            "(ZLjava/lang/Object;)Ljava/lang/invoke/MethodHandles$Lookup;";
    private static final String INVOKER_LOAD_METHOD_DESCRIPTOR = "([B)Ljava/lang/invoke/MemberName;";
    private static final String GENERATE_CUSTOMIZED_CODE_DESCRIPTOR =
            "(Ljava/lang/invoke/LambdaForm;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MemberName;";
    private static final String GENERATE_LAMBDA_FORM_INTERPRETER_ENTRY_POINT_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MemberName;";
    private static final String GENERATE_NAMED_FUNCTION_INVOKER_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodTypeForm;)Ljava/lang/invoke/MemberName;";
    private static final String LAMBDA_FORM_PREPARE_DESCRIPTOR = "()V";
    private static final String LAMBDA_FORM_COMPILE_TO_BYTECODE_DESCRIPTOR = "()V";
    private static final String NAMED_FUNCTION_COMPUTE_INVOKER_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodTypeForm;)Ljava/lang/invoke/MethodHandle;";
    private static final String HIDDEN_CLASS_WITH_DATA_DESCRIPTOR =
            "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)"
                    + "Ljava/lang/invoke/MethodHandles$Lookup;";
    private static final String HIDDEN_CLASS_DESCRIPTOR =
            "([BZ[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)"
                    + "Ljava/lang/invoke/MethodHandles$Lookup;";

    private static final String LAMBDA_METAFACTORY_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/CallSite;";
    private static final String LAMBDA_ALT_METAFACTORY_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)"
                    + "Ljava/lang/invoke/CallSite;";
    private static final String BOOTSTRAP_INVOKE_DESCRIPTOR =
            "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;";
    private static final String DIRECT_METHOD_HANDLE_HOLDER_INVOKE_STATIC_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String DIRECT_METHOD_HANDLE_HOLDER_INVOKE_STATIC_FIVE_OBJECTS_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
                    + "Ljava/lang/Object;";
    private static final String DELEGATING_METHOD_HANDLE_HOLDER_DELEGATE_FIVE_OBJECTS_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
                    + "Ljava/lang/Object;";
    private static final String INVOKERS_HOLDER_INVOKE_EXACT_MT_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String LAMBDA_FORM_DMH_INVOKE_STATIC_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String LAMBDA_FORM_MH_INVOKE_EXACT_MT_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String LAMBDA_FORM_MH_INVOKE_EXACT_MT_SIX_OBJECTS_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String CALL_SITE_MAKE_SITE_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/Object;"
                    + "Ljava/lang/Class;)Ljava/lang/invoke/CallSite;";
    private static final String LINK_CALL_SITE_IMPL_DESCRIPTOR =
            "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/invoke/MemberName;";
    private static final String LINK_CALL_SITE_DESCRIPTOR =
            "(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                    + "[Ljava/lang/Object;)Ljava/lang/invoke/MemberName;";

    private RuntimeThreadStartGate() {}

    /** Authenticates the Runnable snapshot captured by the instrumented Thread.run body. */
    public static native void beforeThreadRun(Thread thread, Runnable target);

    public static void install(
            MethodHandle threadStart,
            MethodHandle hiddenClass,
            MethodHandle classDefinitionAuthorization,
            MethodHandle classDefinitionCancellation) {
        if (threadStart == null || hiddenClass == null
                || classDefinitionAuthorization == null || classDefinitionCancellation == null
                || threadStartHandler != null || hiddenClassHandler != null
                || classDefinitionAuthorizer != null || classDefinitionCanceler != null) {
            throw new IllegalStateException("runtime bootstrap gates were missing or installed twice");
        }
        MethodHandle noOpThreadStart = MethodHandles.empty(
                MethodType.methodType(void.class, Thread.class, Runnable.class));
        MethodHandle noOpHiddenClass = MethodHandles.empty(
                MethodType.methodType(
                        void.class,
                        MethodHandles.Lookup.class,
                        byte[].class,
                        String.class,
                        int.class,
                        boolean.class,
                        boolean.class,
                        Class.class,
                        boolean.class,
                        boolean.class,
                        boolean.class));
        MethodHandle noOpClassDefinitionAuthorization = MethodHandles.empty(MethodType.methodType(
                void.class,
                Object.class,
                MethodHandles.Lookup.class,
                byte[].class,
                String.class,
                int.class,
                boolean.class,
                Object.class,
                boolean.class,
                boolean.class,
                boolean.class,
                boolean.class,
                boolean.class));
        MethodHandle noOpClassDefinitionCancellation = MethodHandles.empty(
                MethodType.methodType(void.class, Object.class));
        threadStartHandler = noOpThreadStart;
        hiddenClassHandler = noOpHiddenClass;
        classDefinitionAuthorizer = noOpClassDefinitionAuthorization;
        classDefinitionCanceler = noOpClassDefinitionCancellation;
        beforeThreadStart(Thread.currentThread(), null);
        beforeHiddenClassDefinition(MethodHandles.lookup(), new byte[0]);
        beforeClassDefinition(
                new Object(), MethodHandles.lookup(), new byte[0], "", 0, false, null);
        afterClassDefinition(new Object());
        threadStartHandler = threadStart;
        hiddenClassHandler = hiddenClass;
        classDefinitionAuthorizer = classDefinitionAuthorization;
        classDefinitionCanceler = classDefinitionCancellation;
    }

    public static void beforeThreadStart(Thread thread, Runnable target) {
        MethodHandle current = threadStartHandler;
        if (current == null) {
            return;
        }
        if (OBSERVER_CALLBACK_ACTIVE.get() == Boolean.TRUE) {
            throw new IllegalStateException("reentrant Thread.start was rejected by the runtime guard");
        }
        OBSERVER_CALLBACK_ACTIVE.set(Boolean.TRUE);
        try {
            current.invokeExact(thread, target);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("runtime thread-start observer failed", failure);
        } finally {
            OBSERVER_CALLBACK_ACTIVE.remove();
        }
    }

    public static void beforeHiddenClassDefinition(MethodHandles.Lookup lookup, byte[] classBytes) {
        beforeHiddenClassDefinition(lookup, classBytes, HIDDEN_CLASS_FLAG);
    }

    public static void beforeHiddenClassDefinition(
            MethodHandles.Lookup lookup, byte[] classBytes, int classFlags) {
        gateHiddenClassDefinition(lookup, classBytes, classFlags, null);
    }

    private static int gateHiddenClassDefinition(
            MethodHandles.Lookup lookup, byte[] classBytes, int classFlags, String className) {
        boolean hiddenClass = (classFlags & HIDDEN_CLASS_FLAG) != 0;
        MethodHandle current = hiddenClassHandler;
        List<StackFrame> frames = currentClassDefinerFrames(CALLER_WALKER.walk(CAPTURE_FRAMES));
        boolean directJdkLambdaForm = isDirectJdkLambdaFormDefinition(lookup, frames);
        Class<?>[] directCallerResult = new Class<?>[1];
        boolean directJdkLambdaMetafactory = isJdkLambdaMetafactoryDefinition(lookup, frames, directCallerResult);
        Class<?> directLambdaMetafactoryCaller = directCallerResult[0];
        boolean directJdkBindCaller = className != null
                && isDirectJdkBindCallerDefinition(lookup, className, frames);
        boolean directJdkJfrEventHandler = className != null
                && isDirectJdkJfrEventHandlerDefinition(lookup, className, classFlags, frames);
        boolean directMixinExtrasLocalRef = className != null
                && isDirectMixinExtrasLocalRefDefinition(lookup, className, classFlags, frames);
        int jdkDefinitionExceptions = (directJdkBindCaller ? 1 : 0)
                | (directJdkJfrEventHandler ? 2 : 0)
                | (directMixinExtrasLocalRef ? 4 : 0)
                | (directJdkLambdaForm ? 8 : 0)
                | (directJdkLambdaMetafactory ? 16 : 0);
        if (current == null) {
            return jdkDefinitionExceptions;
        }
        if (OBSERVER_CALLBACK_ACTIVE.get() == Boolean.TRUE) {
            if (directJdkLambdaForm) {
                if (NESTED_LAMBDA_FORM_ALLOWED_REPORTED.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_PHASE8_REENTRANT_JDK_LAMBDA_FORM_ALLOWED");
                }
                return jdkDefinitionExceptions;
            }
            if (directJdkBindCaller) {
                return jdkDefinitionExceptions;
            }
            if (directJdkJfrEventHandler) {
                return jdkDefinitionExceptions;
            }
            throw new IllegalStateException("reentrant hidden-class definition was rejected by the runtime guard");
        }
        OBSERVER_CALLBACK_ACTIVE.set(Boolean.TRUE);
        try {
            current.invokeExact(
                    lookup,
                    classBytes,
                    className,
                    classFlags,
                    directJdkLambdaForm,
                    directJdkLambdaMetafactory,
                    directLambdaMetafactoryCaller,
                    directJdkBindCaller,
                    directJdkJfrEventHandler,
                    directMixinExtrasLocalRef);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("runtime hidden-class observer failed", failure);
        } finally {
            OBSERVER_CALLBACK_ACTIVE.remove();
        }
        return jdkDefinitionExceptions;
    }

    /** Called from the transformed ClassDefiner entry before any definition work begins. */
    public static void beforeClassDefinition(
            Object definer,
            MethodHandles.Lookup lookup,
            byte[] classBytes,
            String name,
            int classFlags,
            boolean initialize,
            Object classData) {
        int jdkDefinitionExceptions = gateHiddenClassDefinition(lookup, classBytes, classFlags, name);
        MethodHandle authorizer = classDefinitionAuthorizer;
        if (authorizer == null) {
            throw new IllegalStateException("native class-definition authorization is unavailable");
        }
        try {
            authorizer.invokeExact(
                    definer,
                    lookup,
                    classBytes,
                    name,
                    classFlags,
                    initialize,
                    classData,
                    (jdkDefinitionExceptions & 1) != 0,
                    (jdkDefinitionExceptions & 2) != 0,
                    (jdkDefinitionExceptions & 4) != 0,
                    (jdkDefinitionExceptions & 8) != 0,
                    (jdkDefinitionExceptions & 16) != 0);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("native class-definition authorization failed", failure);
        }
    }

    /**
     * ClassDefiner can be nested while one JDK generator creates another hidden class.
     * Only the innermost sink belongs to the currently executing gate. Using an outer
     * generator frame here can combine two unrelated JDK exceptions and authorize a
     * definition that neither generator produced.
     */
    private static List<StackFrame> currentClassDefinerFrames(List<StackFrame> frames) {
        int index = currentClassDefinerFrameIndex(frames);
        if (index < 0) {
            return List.of();
        }
        int end = index + 1;
        while (end < frames.size()
                && !isFrame(
                        frames.get(end),
                        CLASS_DEFINER_CLASS,
                        "defineClass",
                        CLASS_DEFINER_DEFINE_DESCRIPTOR)) {
            ++end;
        }
        return frames.subList(index, end);
    }

    private static int currentClassDefinerFrameIndex(List<StackFrame> frames) {
        if (CLASS_DEFINER_CLASS != null) {
            for (int index = 0; index < frames.size(); ++index) {
                if (isFrame(
                        frames.get(index),
                        CLASS_DEFINER_CLASS,
                        "defineClass",
                        CLASS_DEFINER_DEFINE_DESCRIPTOR)) {
                    return index;
                }
            }
        }
        return -1;
    }

    /** Cancels a ticket if the ClassDefiner exits before the native sink consumes it. */
    public static void afterClassDefinition(Object definer) {
        MethodHandle canceler = classDefinitionCanceler;
        if (canceler == null) {
            throw new IllegalStateException("native class-definition cancellation is unavailable");
        }
        try {
            canceler.invokeExact(definer);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("native class-definition cancellation failed", failure);
        }
    }

    private static boolean isDirectJdkLambdaFormDefinition(
            MethodHandles.Lookup lookup, List<StackFrame> frames) {
        if (lookup.lookupClass() != LAMBDA_FORM_CLASS
                || CLASS_DEFINER_CLASS == null
                || INVOKER_BYTECODE_GENERATOR_CLASS == null
                || frames.size() < 4) {
            return false;
        }
        for (int start = 0; start + 3 < frames.size(); ++start) {
            if (isFrame(
                            frames.get(start),
                            CLASS_DEFINER_CLASS,
                            "defineClass",
                            CLASS_DEFINER_DEFINE_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 1),
                            INVOKER_BYTECODE_GENERATOR_CLASS,
                            "loadMethod",
                            INVOKER_LOAD_METHOD_DESCRIPTOR)
                    && isTrustedLambdaFormGenerator(frames.get(start + 2), frames.get(start + 3))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDirectMixinExtrasLocalRefDefinition(
            MethodHandles.Lookup lookup, String className, int classFlags, List<StackFrame> frames) {
        Class<?> lookupClass = lookup.lookupClass();
        ClassLoader loader = lookupClass.getClassLoader();
        if (loader == null
                || (classFlags & HIDDEN_CLASS_FLAG) != 0
                || !"com.llamalad7.mixinextras.sugar.impl.ref.generated.GeneratedImplDummy"
                        .equals(lookupClass.getName())
                || !isMixinExtrasGeneratedLocalRefName(className)) {
            return false;
        }

        int cursor = findMixinExtrasFrame(
                frames, 0, loader, "java.lang.invoke.MethodHandles$Lookup$ClassDefiner", "defineClass",
                CLASS_DEFINER_DEFINE_DESCRIPTOR);
        if (cursor < 0) {
            return false;
        }
        int next = cursor + 1;
        if (next < frames.size()
                && isMixinExtrasFrame(
                        frames.get(next), loader, "java.lang.invoke.MethodHandles$Lookup$ClassDefiner",
                        "defineClass", CLASS_DEFINER_SIMPLE_DEFINE_DESCRIPTOR)) {
            ++next;
        }
        String[][] jdkReflectionChain = {
            {"java.lang.invoke.MethodHandles$Lookup", "defineClass", LOOKUP_DEFINE_CLASS_DESCRIPTOR},
            {"jdk.internal.reflect.NativeMethodAccessorImpl", "invoke0",
                "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
            {"jdk.internal.reflect.NativeMethodAccessorImpl", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
            {"jdk.internal.reflect.DelegatingMethodAccessorImpl", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
            {"java.lang.reflect.Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
        };
        for (String[] expected : jdkReflectionChain) {
            if (next >= frames.size()
                    || !isMixinExtrasFrame(frames.get(next), loader, expected[0], expected[1], expected[2])) {
                return false;
            }
            ++next;
        }

        String[][] mixinExtrasChain = {
            {"com.llamalad7.mixinextras.utils.ClassGenUtils", "lambda$static$1",
                "(Ljava/lang/reflect/Method;Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V"},
            {"com.llamalad7.mixinextras.utils.ClassGenUtils", "defineClass",
                "(Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/invoke/MethodHandles$Lookup;)V"},
            {"com.llamalad7.mixinextras.sugar.impl.ref.LocalRefClassGenerator", "getForType",
                "(Lorg/objectweb/asm/Type;)Ljava/lang/String;"},
            {"com.llamalad7.mixinextras.sugar.impl.LocalSugarApplicator", "initAndLoadLocalRef",
                "(Lorg/spongepowered/asm/mixin/injection/struct/Target;"
                    + "Lorg/spongepowered/asm/mixin/injection/struct/InjectionNodes$InjectionNode;"
                    + "ILcom/llamalad7/mixinextras/injector/StackExtension;)V"},
            {"com.llamalad7.mixinextras.sugar.impl.LocalSugarApplicator", "inject",
                "(Lorg/spongepowered/asm/mixin/injection/struct/Target;"
                    + "Lorg/spongepowered/asm/mixin/injection/struct/InjectionNodes$InjectionNode;"
                    + "Lcom/llamalad7/mixinextras/injector/StackExtension;)V"},
            {"com.llamalad7.mixinextras.sugar.impl.SugarInjector", "transformHandlerCalls",
                "(Ljava/util/Map;)V"},
            {"com.llamalad7.mixinextras.sugar.impl.SugarWrapperImpl", "granularInject",
                "(Lcom/llamalad7/mixinextras/wrapper/InjectorWrapperImpl$HandlerCallCallback;)V"},
            {"com.llamalad7.mixinextras.wrapper.InjectorWrapperImpl", "doInject", "()V"},
            {"com.llamalad7.mixinextras.wrapper.WrapperInjectionInfo", "lateInject", "()V"},
            {"com.llamalad7.mixinextras.injector.LateInjectionApplicatorExtension", "postApply",
                "(Lorg/spongepowered/asm/mixin/transformer/ext/ITargetClassContext;)V"},
        };
        for (String[] expected : mixinExtrasChain) {
            if ("com.llamalad7.mixinextras.utils.ClassGenUtils".equals(expected[0])
                    && "defineClass".equals(expected[1])) {
                if (next >= frames.size()
                        || !isExactMixinExtrasLambdaFrame(
                                frames.get(next),
                                loader,
                                "com.llamalad7.mixinextras.utils.ClassGenUtils",
                                "define",
                                "(Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V")) {
                    return false;
                }
                ++next;
            } else if ("com.llamalad7.mixinextras.injector.LateInjectionApplicatorExtension".equals(expected[0])
                    && "postApply".equals(expected[1])) {
                if (next >= frames.size()
                        || !isExactMixinExtrasLambdaFrame(
                                frames.get(next),
                                loader,
                                "com.llamalad7.mixinextras.injector.LateInjectionApplicatorExtension",
                                "run",
                                "()V")) {
                    return false;
                }
                ++next;
            }
            if (next >= frames.size()
                    || !isMixinExtrasFrame(frames.get(next), loader, expected[0], expected[1], expected[2])) {
                return false;
            }
            ++next;
        }
        return true;
    }

    private static boolean isExactMixinExtrasLambdaFrame(
            StackFrame frame, ClassLoader loader, String nestHostName, String methodName, String descriptor) {
        Class<?> declaringClass = frame.getDeclaringClass();
        if (declaringClass.getClassLoader() != loader
                || !declaringClass.isHidden()
                || !declaringClass.getName().startsWith(nestHostName + "$$Lambda$")
                || !frame.getMethodName().equals(methodName)
                || !frame.getDescriptor().equals(descriptor)) {
            return false;
        }
        Class<?> nestHost = declaringClass.getNestHost();
        return nestHost.getClassLoader() == loader && nestHost.getName().equals(nestHostName);
    }

    private static boolean isMixinExtrasGeneratedLocalRefName(String internalName) {
        if (internalName == null) {
            return false;
        }
        String[] allowedBinaryNames = {
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalBooleanRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalByteRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalCharRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalDoubleRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalFloatRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalIntRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalLongRefImpl",
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.LocalShortRefImpl",
        };
        for (String candidate : allowedBinaryNames) {
            if (candidate.equals(internalName)) {
                return true;
            }
        }
        return false;
    }

    private static int findMixinExtrasFrame(
            List<StackFrame> frames,
            int start,
            ClassLoader loader,
            String className,
            String methodName,
            String descriptor) {
        for (int index = start; index < frames.size(); ++index) {
            if (isMixinExtrasFrame(frames.get(index), loader, className, methodName, descriptor)) {
                return index;
            }
        }
        return -1;
    }

    private static boolean isMixinExtrasFrame(
            StackFrame frame, ClassLoader loader, String className, String methodName, String descriptor) {
        Class<?> declaringClass = frame.getDeclaringClass();
        ClassLoader expectedLoader = className.startsWith("com.llamalad7.mixinextras.") ? loader : null;
        return declaringClass.getName().equals(className)
                && declaringClass.getClassLoader() == expectedLoader
                && frame.getMethodName().equals(methodName)
                && frame.getDescriptor().equals(descriptor);
    }

    private static boolean isTrustedLambdaFormGenerator(StackFrame generator, StackFrame caller) {
        return isFrame(
                        generator,
                        INVOKER_BYTECODE_GENERATOR_CLASS,
                        "generateCustomizedCode",
                        GENERATE_CUSTOMIZED_CODE_DESCRIPTOR)
                && isFrame(
                        caller,
                        LAMBDA_FORM_CLASS,
                        "compileToBytecode",
                        LAMBDA_FORM_COMPILE_TO_BYTECODE_DESCRIPTOR)
                || isFrame(
                        generator,
                        INVOKER_BYTECODE_GENERATOR_CLASS,
                        "generateLambdaFormInterpreterEntryPoint",
                        GENERATE_LAMBDA_FORM_INTERPRETER_ENTRY_POINT_DESCRIPTOR)
                && isFrame(
                        caller,
                        LAMBDA_FORM_CLASS,
                        "prepare",
                        LAMBDA_FORM_PREPARE_DESCRIPTOR)
                || isFrame(
                        generator,
                        INVOKER_BYTECODE_GENERATOR_CLASS,
                        "generateNamedFunctionInvoker",
                        GENERATE_NAMED_FUNCTION_INVOKER_DESCRIPTOR)
                && isFrame(
                        caller,
                        LAMBDA_FORM_NAMED_FUNCTION_CLASS,
                        "computeInvoker",
                        NAMED_FUNCTION_COMPUTE_INVOKER_DESCRIPTOR);
    }

    private static boolean isJdkLambdaMetafactoryDefinition(
            MethodHandles.Lookup lookup, List<StackFrame> frames, Class<?>[] directCallerResult) {
        if (lookup == null
                || CLASS_DEFINER_CLASS == null
                || INNER_CLASS_LAMBDA_METAFACTORY_CLASS == null
                || LAMBDA_METAFACTORY_CLASS == null
                || BOOTSTRAP_METHOD_INVOKER_CLASS == null
                || CALL_SITE_CLASS == null
                || METHOD_HANDLE_NATIVES_CLASS == null
                || frames.size() < 8) {
            return false;
        }
        for (int start = 0; start + 7 < frames.size(); ++start) {
            if (isFrame(
                            frames.get(start),
                            CLASS_DEFINER_CLASS,
                            "defineClass",
                            CLASS_DEFINER_DEFINE_DESCRIPTOR)
                    && (isFrame(
                                    frames.get(start + 1),
                                    CLASS_DEFINER_CLASS,
                                    "defineClassAsLookup",
                                    CLASS_DEFINER_AS_LOOKUP_WITH_DATA_DESCRIPTOR)
                            || isFrame(
                                    frames.get(start + 1),
                                    CLASS_DEFINER_CLASS,
                                    "defineClassAsLookup",
                                    CLASS_DEFINER_AS_LOOKUP_DESCRIPTOR))
                    && (isFrame(
                                    frames.get(start + 2),
                                    MethodHandles.Lookup.class,
                                    "defineHiddenClass",
                                    HIDDEN_CLASS_DESCRIPTOR)
                            || isFrame(
                                    frames.get(start + 2),
                                    MethodHandles.Lookup.class,
                                    "defineHiddenClassWithClassData",
                                    HIDDEN_CLASS_WITH_DATA_DESCRIPTOR))
                    && isFrame(
                            frames.get(start + 3),
                            INNER_CLASS_LAMBDA_METAFACTORY_CLASS,
                            "generateInnerClass",
                            "()Ljava/lang/Class;")
                    && isFrame(
                            frames.get(start + 4),
                            INNER_CLASS_LAMBDA_METAFACTORY_CLASS,
                            "spinInnerClass",
                            "()Ljava/lang/Class;")
                    && isFrame(
                            frames.get(start + 5),
                            INNER_CLASS_LAMBDA_METAFACTORY_CLASS,
                            "buildCallSite",
                            "()Ljava/lang/invoke/CallSite;")
                    && (isFrame(
                                    frames.get(start + 6),
                                    LAMBDA_METAFACTORY_CLASS,
                                    "metafactory",
                                    LAMBDA_METAFACTORY_DESCRIPTOR)
                            || isFrame(
                                    frames.get(start + 6),
                                    LAMBDA_METAFACTORY_CLASS,
                                    "altMetafactory",
                                    LAMBDA_ALT_METAFACTORY_DESCRIPTOR))
                    ) {
                int bootstrapIndex = start + 7;
                Class<?> directCaller = directLambdaMetafactoryCaller(lookup, frames.get(bootstrapIndex));
                if (directCaller != null) {
                    if (directCallerResult != null && directCallerResult.length > 0) {
                        directCallerResult[0] = directCaller;
                    }
                    return true;
                }
                if (!isFrame(
                        frames.get(bootstrapIndex),
                        BOOTSTRAP_METHOD_INVOKER_CLASS,
                        "invoke",
                        BOOTSTRAP_INVOKE_DESCRIPTOR)) {
                    boolean delegatedLambdaFormAdapters = start + 10 < frames.size()
                            && isBootstrapFrame(
                                    frames.get(start + 7),
                                    "java.lang.invoke.DirectMethodHandle$Holder",
                                    "invokeStatic",
                                    DIRECT_METHOD_HANDLE_HOLDER_INVOKE_STATIC_FIVE_OBJECTS_DESCRIPTOR)
                            && isBootstrapFrame(
                                    frames.get(start + 8),
                                    "java.lang.invoke.DelegatingMethodHandle$Holder",
                                    "delegate",
                                    DELEGATING_METHOD_HANDLE_HOLDER_DELEGATE_FIVE_OBJECTS_DESCRIPTOR)
                            && isJdkLambdaFormAdapterFrame(
                                    frames.get(start + 9),
                                    "java.lang.invoke.LambdaForm$MH",
                                    "invokeExact_MT",
                                    LAMBDA_FORM_MH_INVOKE_EXACT_MT_SIX_OBJECTS_DESCRIPTOR)
                            && isFrame(
                                    frames.get(start + 10),
                                    BOOTSTRAP_METHOD_INVOKER_CLASS,
                                    "invoke",
                                    BOOTSTRAP_INVOKE_DESCRIPTOR);
                    if (delegatedLambdaFormAdapters) {
                        bootstrapIndex += 3;
                    } else {
                        if (start + 9 >= frames.size()) {
                            continue;
                        }
                        boolean invokersHolder = isBootstrapFrame(
                                frames.get(start + 8),
                                "java.lang.invoke.Invokers$Holder",
                                "invokeExact_MT",
                                INVOKERS_HOLDER_INVOKE_EXACT_MT_DESCRIPTOR);
                        boolean holderAdapters = isBootstrapFrame(
                                        frames.get(start + 7),
                                        "java.lang.invoke.DirectMethodHandle$Holder",
                                        "invokeStatic",
                                        DIRECT_METHOD_HANDLE_HOLDER_INVOKE_STATIC_DESCRIPTOR)
                                && invokersHolder;
                        boolean lambdaFormDirectHandle = isJdkLambdaFormAdapterFrame(
                                        frames.get(start + 7),
                                        "java.lang.invoke.LambdaForm$DMH",
                                        "invokeStatic",
                                        LAMBDA_FORM_DMH_INVOKE_STATIC_DESCRIPTOR);
                        boolean lambdaFormExactInvoker = isJdkLambdaFormAdapterFrame(
                                        frames.get(start + 8),
                                        "java.lang.invoke.LambdaForm$MH",
                                        "invokeExact_MT",
                                        LAMBDA_FORM_MH_INVOKE_EXACT_MT_DESCRIPTOR);
                        boolean lambdaFormAdapters = lambdaFormDirectHandle
                                && (invokersHolder || lambdaFormExactInvoker);
                        if ((!holderAdapters && !lambdaFormAdapters)
                                || !isFrame(
                                        frames.get(start + 9),
                                        BOOTSTRAP_METHOD_INVOKER_CLASS,
                                        "invoke",
                                        BOOTSTRAP_INVOKE_DESCRIPTOR)) {
                            continue;
                        }
                        bootstrapIndex += 2;
                    }
                }
                if (bootstrapIndex + 4 >= frames.size()) {
                    continue;
                }
                if (isFrame(
                                frames.get(bootstrapIndex + 1),
                                CALL_SITE_CLASS,
                                "makeSite",
                                CALL_SITE_MAKE_SITE_DESCRIPTOR)
                        && isFrame(
                                frames.get(bootstrapIndex + 2),
                                METHOD_HANDLE_NATIVES_CLASS,
                                "linkCallSiteImpl",
                                LINK_CALL_SITE_IMPL_DESCRIPTOR)
                        && isFrame(
                                frames.get(bootstrapIndex + 3),
                                METHOD_HANDLE_NATIVES_CLASS,
                                "linkCallSite",
                                LINK_CALL_SITE_DESCRIPTOR)
                        && frames.get(bootstrapIndex + 4).getDeclaringClass() == lookup.lookupClass()) {
                    // On the ordinary invokedynamic path the verified caller is the
                    // callsite owner after BootstrapMethodInvoker, not frame +7 itself.
                    // Preserve that exact identity for the artifact seed check below.
                    if (directCallerResult != null && directCallerResult.length > 0) {
                        directCallerResult[0] = lookup.lookupClass();
                    }
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isDirectJdkLambdaMetafactoryDefinition(
            MethodHandles.Lookup lookup, List<StackFrame> frames) {
        return isJdkLambdaMetafactoryDefinition(lookup, frames, null);
    }

    private static Class<?> directLambdaMetafactoryCaller(MethodHandles.Lookup lookup, StackFrame frame) {
        Class<?> caller = frame.getDeclaringClass();
        Class<?> lookupClass = lookup.lookupClass();
        if (caller == lookupClass) {
            return caller;
        }
        // BootstrapMethodInvoker is the ordinary invokedynamic route. Any distinct
        // direct caller is passed through for artifact authorization by the frozen
        // origin index; loader, module, and artifact checks do not belong here.
        return caller == null
                        || caller.isHidden()
                        || caller.getModule() == Object.class.getModule()
                        || frame.getDeclaringClass() == BOOTSTRAP_METHOD_INVOKER_CLASS
                ? null
                : caller;
    }

    private static boolean isDirectLambdaMetafactoryCaller(MethodHandles.Lookup lookup, StackFrame frame) {
        return directLambdaMetafactoryCaller(lookup, frame) != null;
    }

    private static boolean isJdkLambdaFormAdapterFrame(
            StackFrame frame, String hostName, String methodName, String descriptor) {
        Class<?> adapter = frame.getDeclaringClass();
        String runtimeName = adapter.getName();
        String dynamicPrefix = hostName + "/0x";
        Class<?> nestHost = adapter.getNestHost();
        if (!adapter.isHidden()
                || adapter.getClassLoader() != null
                || adapter.getModule() != Object.class.getModule()
                || nestHost != adapter && nestHost != LAMBDA_FORM_CLASS
                || !runtimeName.startsWith(dynamicPrefix)
                || !frame.getClassName().equals(runtimeName)
                || !frame.getMethodName().equals(methodName)
                || !frame.getDescriptor().equals(descriptor)) {
            return false;
        }
        String identity = runtimeName.substring(dynamicPrefix.length());
        if (identity.length() != 16) {
            return false;
        }
        for (int index = 0; index < identity.length(); ++index) {
            char character = identity.charAt(index);
            if (character < '0' || character > '9') {
                if (character < 'a' || character > 'f') {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isBootstrapFrame(
            StackFrame frame, String className, String methodName, String descriptor) {
        return frame.getDeclaringClass().getClassLoader() == null
                && frame.getClassName().equals(className)
                && frame.getMethodName().equals(methodName)
                && frame.getDescriptor().equals(descriptor);
    }

    private static boolean isDirectJdkBindCallerDefinition(
            MethodHandles.Lookup lookup, String className, List<StackFrame> frames) {
        if (lookup.lookupClass().getClassLoader() == null
                || CLASS_DEFINER_CLASS == null
                || BIND_CALLER_CLASS == null
                || BIND_CALLER_CACHE_CLASS == null
                || !bindCallerTemplateName(lookup.lookupClass(), className)
                || frames.size() < 4) {
            return false;
        }
        for (int start = 0; start + 3 < frames.size(); ++start) {
            if (isFrame(
                            frames.get(start),
                            CLASS_DEFINER_CLASS,
                            "defineClass",
                            CLASS_DEFINER_DEFINE_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 1),
                            CLASS_DEFINER_CLASS,
                            "defineClass",
                            CLASS_DEFINER_SIMPLE_DEFINE_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 2),
                            BIND_CALLER_CLASS,
                            "makeInjectedInvoker",
                            BIND_CALLER_INVOKER_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 3),
                            BIND_CALLER_CACHE_CLASS,
                            "computeValue",
                            BIND_CALLER_INVOKER_DESCRIPTOR)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDirectJdkJfrEventHandlerDefinition(
            MethodHandles.Lookup lookup, String className, int classFlags, List<StackFrame> frames) {
        if (classFlags != 4
                || lookup.lookupClass() != JFR_EVENT_HANDLER_CLASS
                || lookup.lookupClass().getClassLoader() != null
                || JFR_EVENT_HANDLER_CLASS == null
                || CLASS_DEFINER_CLASS == null
                || JFR_SECURITY_SUPPORT_ACTION_CLASS == null
                || ACCESS_CONTROLLER_CLASS == null
                || JFR_SECURITY_SUPPORT_CLASS == null
                || JFR_EVENT_HANDLER_CREATOR_CLASS == null
                || !isJfrEventHandlerName(className)
                || frames.size() < 11) {
            return false;
        }
        for (int start = 0; start + 8 < frames.size(); ++start) {
            if (isFrame(
                            frames.get(start),
                            CLASS_DEFINER_CLASS,
                            "defineClass",
                            CLASS_DEFINER_DEFINE_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 1),
                            CLASS_DEFINER_CLASS,
                            "defineClass",
                            CLASS_DEFINER_SIMPLE_DEFINE_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 2),
                            MethodHandles.Lookup.class,
                            "defineClass",
                            LOOKUP_DEFINE_CLASS_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 3),
                            JFR_SECURITY_SUPPORT_ACTION_CLASS,
                            "run",
                            JFR_ACTION_RUN_CLASS_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 4),
                            JFR_SECURITY_SUPPORT_ACTION_CLASS,
                            "run",
                            JFR_ACTION_RUN_OBJECT_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 5),
                            ACCESS_CONTROLLER_CLASS,
                            "executePrivileged",
                            ACCESS_CONTROLLER_EXECUTE_PRIVILEGED_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 6),
                            ACCESS_CONTROLLER_CLASS,
                            "doPrivileged",
                            ACCESS_CONTROLLER_DO_PRIVILEGED_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 7),
                            JFR_SECURITY_SUPPORT_CLASS,
                            "defineClass",
                            JFR_SECURITY_SUPPORT_DEFINE_CLASS_DESCRIPTOR)
                    && isFrame(
                            frames.get(start + 8),
                            JFR_EVENT_HANDLER_CREATOR_CLASS,
                            "makeEventHandlerClass",
                            JFR_EVENT_HANDLER_CREATE_DESCRIPTOR)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJfrEventHandlerName(String className) {
        String prefix = "jdk.jfr.internal.handlers.EventHandler";
        if (!className.startsWith(prefix)) {
            return false;
        }
        int suffixStart = prefix.length();
        int separator = className.indexOf('_', suffixStart);
        int processSeparator = separator < 0 ? -1 : className.indexOf('-', separator + 1);
        return hasDigits(className, suffixStart, separator)
                && hasDigits(className, separator + 1, processSeparator)
                && hasDigits(className, processSeparator + 1, className.length());
    }

    private static boolean hasDigits(String value, int start, int end) {
        if (start < 0 || end <= start) {
            return false;
        }
        for (int index = start; index < end; ++index) {
            char digit = value.charAt(index);
            if (digit < '0' || digit > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean bindCallerTemplateName(Class<?> hostClass, String className) {
        String hostName = hostClass.getName();
        if (hostClass.isHidden()) {
            hostName = hostName.replace('/', '_');
        }
        return className.equals(hostName + "$$InjectedInvoker");
    }

    private static boolean isFrame(StackFrame frame, Class<?> owner, String name, String descriptor) {
        return frame.getDeclaringClass() == owner
                && frame.getMethodName().equals(name)
                && frame.getDescriptor().equals(descriptor);
    }

    private static Class<?> bootstrapClass(String name) {
        try {
            return Class.forName(name, false, null);
        } catch (ClassNotFoundException unavailable) {
            return null;
        }
    }
}
