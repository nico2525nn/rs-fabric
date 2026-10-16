package dev.rsfabric.frontend.observer;

/** Pinned JDK 17 hidden-class generation routes authenticated by the native stack observer. */
public enum RuntimeDefinitionRoute {
    NONE(0),
    LAMBDA_METAFAC(1),
    LAMBDA_FORM_DIRECT_HANDLE(2),
    LAMBDA_FORM_CALLSITE(3),
    LAMBDA_FORM_INDY_BOOTSTRAP(4),
    LAMBDA_FORM_STRING_CONCAT(5),
    LAMBDA_FORM_METHOD_HANDLE_LINKER(6),
    JDK_DYNAMIC_PROXY(7),
    LAMBDA_FORM_INDY_TARGET_METHOD(8),
    LAMBDA_FORM_RECORD_OBJECT_METHODS_EQUALS(9),
    LAMBDA_FORM_BOOTSTRAP_VARARGS_ADAPTER(10),
    LAMBDA_FORM_INDY_BOOTSTRAP_ADAPTER(11),
    LAMBDA_FORM_METHOD_HANDLE_CONSTANT_LINK(12),
    LAMBDA_FORM_INDY_CUSTOMIZE(13),
    LAMBDA_FORM_METHOD_HANDLE_PROXIES_ADAPTER(14);

    private final int nativeCode;

    RuntimeDefinitionRoute(int nativeCode) {
        this.nativeCode = nativeCode;
    }

    int nativeCode() {
        return nativeCode;
    }

    boolean isLambdaFormCodegen() {
        return this == LAMBDA_FORM_DIRECT_HANDLE
                || this == LAMBDA_FORM_CALLSITE
                || this == LAMBDA_FORM_INDY_BOOTSTRAP
                || this == LAMBDA_FORM_STRING_CONCAT
                || this == LAMBDA_FORM_METHOD_HANDLE_LINKER
                || this == LAMBDA_FORM_INDY_TARGET_METHOD
                || this == LAMBDA_FORM_RECORD_OBJECT_METHODS_EQUALS
                || this == LAMBDA_FORM_BOOTSTRAP_VARARGS_ADAPTER
                || this == LAMBDA_FORM_INDY_BOOTSTRAP_ADAPTER
                || this == LAMBDA_FORM_METHOD_HANDLE_CONSTANT_LINK
                || this == LAMBDA_FORM_INDY_CUSTOMIZE
                || this == LAMBDA_FORM_METHOD_HANDLE_PROXIES_ADAPTER;
    }

    boolean admitsHiddenClass() {
        return this == LAMBDA_METAFAC || isLambdaFormCodegen();
    }

    static RuntimeDefinitionRoute fromNativeCode(int nativeCode) {
        return switch (nativeCode) {
            case 0 -> NONE;
            case 1 -> LAMBDA_METAFAC;
            case 2 -> LAMBDA_FORM_DIRECT_HANDLE;
            case 3 -> LAMBDA_FORM_CALLSITE;
            case 4 -> LAMBDA_FORM_INDY_BOOTSTRAP;
            case 5 -> LAMBDA_FORM_STRING_CONCAT;
            case 6 -> LAMBDA_FORM_METHOD_HANDLE_LINKER;
            case 7 -> JDK_DYNAMIC_PROXY;
            case 8 -> LAMBDA_FORM_INDY_TARGET_METHOD;
            case 9 -> LAMBDA_FORM_RECORD_OBJECT_METHODS_EQUALS;
            case 10 -> LAMBDA_FORM_BOOTSTRAP_VARARGS_ADAPTER;
            case 11 -> LAMBDA_FORM_INDY_BOOTSTRAP_ADAPTER;
            case 12 -> LAMBDA_FORM_METHOD_HANDLE_CONSTANT_LINK;
            case 13 -> LAMBDA_FORM_INDY_CUSTOMIZE;
            case 14 -> LAMBDA_FORM_METHOD_HANDLE_PROXIES_ADAPTER;
            default -> throw new SecurityException("native definition agent returned an unknown JDK route");
        };
    }
}
