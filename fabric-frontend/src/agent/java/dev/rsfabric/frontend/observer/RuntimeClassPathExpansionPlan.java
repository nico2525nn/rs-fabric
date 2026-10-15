package dev.rsfabric.frontend.observer;

import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;

/** One-shot receipt for the exact classpath mutations requested by MinecraftGameProvider.unlockClassPath. */
final class RuntimeClassPathExpansionPlan {
    enum Mutation {
        ALLOWED_PREFIXES,
        CODE_SOURCE
    }

    enum Invocation {
        KNOT_ADD_TO_CLASS_PATH,
        DIRECT_PROVIDER_PREFIX
    }

    record Operation(Path origin, Mutation mutation, Invocation invocation, boolean addsUrl) {
        Operation {
            if (origin == null || mutation == null || invocation == null
                    || mutation == Mutation.CODE_SOURCE && invocation != Invocation.KNOT_ADD_TO_CLASS_PATH
                    || invocation == Invocation.DIRECT_PROVIDER_PREFIX && mutation != Mutation.ALLOWED_PREFIXES
                    || addsUrl && mutation != Mutation.CODE_SOURCE) {
                throw new IllegalArgumentException("runtime classpath operation is incomplete");
            }
        }
    }

    private final List<Operation> operations;
    private int nextOperation;
    private boolean opened;
    private boolean closed;
    private Path pendingUrlOrigin;

    RuntimeClassPathExpansionPlan(List<Operation> operations) {
        if (operations == null || operations.size() > RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumTargetClassPathEntries() * 2) {
            throw new IllegalArgumentException("runtime classpath expansion plan is missing or exceeded its bound");
        }
        this.operations = List.copyOf(operations);
        for (Operation operation : this.operations) {
            if (operation == null) throw new IllegalArgumentException("runtime classpath operation is missing");
        }
    }

    static RuntimeClassPathExpansionPlan empty() {
        return new RuntimeClassPathExpansionPlan(List.of());
    }

    synchronized void open() {
        if (opened || closed) {
            throw new SecurityException("Minecraft runtime classpath expansion is one-shot");
        }
        opened = true;
    }

    synchronized void requireKnotAddToClassPath(Path path, String[] prefixes) {
        requireActive();
        Path normalized = normalize(path);
        if (prefixes == null || prefixes.length != 0
                || !isNext(normalized, Mutation.ALLOWED_PREFIXES, Invocation.KNOT_ADD_TO_CLASS_PATH)) {
            throw new SecurityException("Knot requested a classpath addition outside the provider snapshot");
        }
    }

    synchronized void authorizeDelegateMutation(
            Path path, String[] prefixes, Mutation mutation, Invocation invocation) {
        requireActive();
        Path normalized = normalize(path);
        pendingUrlOrigin = null;
        if (mutation == Mutation.ALLOWED_PREFIXES && (prefixes == null || prefixes.length != 0)) {
            throw new SecurityException("Minecraft provider changed the captured classpath prefix policy");
        }
        if (mutation != Mutation.ALLOWED_PREFIXES && prefixes != null) {
            throw new SecurityException("unexpected prefix data for a runtime classpath mutation");
        }
        if (!isNext(normalized, mutation, invocation)) {
            String expected = nextOperation < operations.size() ? describe(operations.get(nextOperation)) : "<complete>";
            throw new SecurityException("Knot classpath mutation did not match the provider snapshot: expected="
                    + expected + " actual=" + describe(normalized, mutation, invocation));
        }
        nextOperation++;
        if (mutation == Mutation.CODE_SOURCE && operations.get(nextOperation - 1).addsUrl()) {
            pendingUrlOrigin = normalized;
        }
    }

    synchronized boolean authorizeDynamicUrl(URL url) {
        requireActive();
        if (pendingUrlOrigin == null || url == null || !"file".equalsIgnoreCase(url.getProtocol())) return false;
        try {
            URI uri = url.toURI();
            if (uri.getAuthority() != null || uri.getQuery() != null || uri.getFragment() != null) return false;
            Path actual = normalize(Path.of(uri));
            if (!pendingUrlOrigin.equals(actual)) return false;
            pendingUrlOrigin = null;
            return true;
        } catch (Exception invalidUrl) {
            return false;
        }
    }

    synchronized void close() {
        requireActive();
        closed = true;
        pendingUrlOrigin = null;
        if (nextOperation != operations.size()) {
            Operation expected = operations.get(nextOperation);
            String originName = expected.origin().getFileName() == null
                    ? "<root>" : expected.origin().getFileName().toString();
            throw new SecurityException(
                    "MinecraftGameProvider classpath expansion ended after " + nextOperation + "/"
                            + operations.size() + " operations; next=" + expected.invocation() + ":"
                            + expected.mutation() + "@" + originName);
        }
    }

    synchronized void abort() {
        requireActive();
        closed = true;
        pendingUrlOrigin = null;
    }

    synchronized int remainingOperations() {
        return operations.size() - nextOperation;
    }

    private boolean isNext(Path origin, Mutation mutation, Invocation invocation) {
        return isAt(nextOperation, origin, mutation, invocation);
    }

    private boolean isAt(int index, Path origin, Mutation mutation, Invocation invocation) {
        return index >= 0 && index < operations.size()
                && operations.get(index).origin().equals(origin)
                && operations.get(index).mutation() == mutation
                && operations.get(index).invocation() == invocation;
    }

    private static String describe(Operation operation) {
        return describe(operation.origin(), operation.mutation(), operation.invocation())
                + (operation.mutation() == Mutation.CODE_SOURCE && !operation.addsUrl() ? "(existing)" : "");
    }

    private static String describe(Path origin, Mutation mutation, Invocation invocation) {
        Path fileName = origin.getFileName();
        return invocation + ":" + mutation + "@" + (fileName == null ? "<root>" : fileName);
    }

    private void requireActive() {
        if (!opened || closed) throw new SecurityException("Minecraft runtime classpath expansion is not active");
    }

    private static Path normalize(Path path) {
        return RuntimeClassOriginSnapshot.normalizeOrigin(path);
    }
}
