package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeClassPathExpansionPlanTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void authorizesOnlyTheCapturedProviderPathOperationSequenceAndUrl() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("library.jar"), new byte[] {1, 2, 3});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(library, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));

        plan.open();
        plan.requireKnotAddToClassPath(library, new String[0]);
        plan.authorizeDelegateMutation(
                library, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertTrue(plan.authorizeDynamicUrl(library.toUri().toURL()));
        assertTrue(plan.completeDynamicUrl(library.toUri().toURL()));
        assertEquals(0, plan.remainingOperations());
        plan.close();
        assertThrows(SecurityException.class, plan::open);
    }

    @Test
    void rejectsWrongPathOrderPrefixPolicyAndUrl() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("expected.jar"), new byte[] {1});
        Path other = Files.write(temporaryDirectory.resolve("other.jar"), new byte[] {2});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(library, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));

        plan.open();
        assertThrows(SecurityException.class, () -> plan.requireKnotAddToClassPath(other, new String[0]));
        assertThrows(SecurityException.class, () -> plan.requireKnotAddToClassPath(library, new String[] {"probe."}));
        assertThrows(
                SecurityException.class,
                () -> plan.authorizeDelegateMutation(
                        library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                        RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH));
        plan.authorizeDelegateMutation(
                library, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertTrue(plan.authorizeDynamicUrl(library.toUri().toURL()));
        assertTrue(plan.completeDynamicUrl(library.toUri().toURL()));
        plan.close();
    }

    @Test
    void permanentlyRejectsAPlanAfterTheExpectedUrlIsDenied() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("expected-url.jar"), new byte[] {1});
        Path other = Files.write(temporaryDirectory.resolve("unexpected-url.jar"), new byte[] {2});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(library, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));

        plan.open();
        plan.requireKnotAddToClassPath(library, new String[0]);
        plan.authorizeDelegateMutation(
                library, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertFalse(plan.authorizeDynamicUrl(other.toUri().toURL()));
        assertThrows(SecurityException.class, () -> plan.authorizeDynamicUrl(library.toUri().toURL()));
        assertThrows(SecurityException.class, plan::close);
    }

    @Test
    void refusesToAdvanceOrCloseWhileThePlannedUrlIsStillPending() throws Exception {
        Path first = Files.write(temporaryDirectory.resolve("first-pending.jar"), new byte[] {1});
        Path second = Files.write(temporaryDirectory.resolve("second-pending.jar"), new byte[] {2});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(first, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(first, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE),
                operation(second, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(second, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));

        plan.open();
        assertFalse(plan.canCaptureSnapshot());
        plan.authorizeDelegateMutation(
                first, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                first, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertThrows(
                SecurityException.class,
                () -> plan.authorizeDelegateMutation(
                        second, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                        RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH));
        assertThrows(SecurityException.class, plan::close);

        RuntimeClassPathExpansionPlan closeWithPendingUrl = new RuntimeClassPathExpansionPlan(List.of(
                operation(first, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(first, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));
        closeWithPendingUrl.open();
        closeWithPendingUrl.authorizeDelegateMutation(
                first, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        closeWithPendingUrl.authorizeDelegateMutation(
                first, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertThrows(SecurityException.class, closeWithPendingUrl::close);
    }

    @Test
    void exposesUrlOriginOnlyAfterTheExactUrlAdditionReturnsSuccessfully() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("committed.jar"), new byte[] {1});
        URL libraryUrl = library.toUri().toURL();
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(library, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));

        plan.open();
        plan.authorizeDelegateMutation(
                library, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertTrue(plan.authorizeDynamicUrl(libraryUrl));
        assertFalse(plan.isUrlAdded(library));
        assertTrue(plan.completeDynamicUrl(libraryUrl));
        assertTrue(plan.isUrlAdded(library));
        plan.close();
        assertTrue(plan.isUrlAdded(library));
        assertTrue(plan.canCaptureSnapshot());

        RuntimeClassPathExpansionPlan aborted = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(library, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE)));
        aborted.open();
        aborted.authorizeDelegateMutation(
                library, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        aborted.authorizeDelegateMutation(
                library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertTrue(aborted.authorizeDynamicUrl(libraryUrl));
        assertTrue(aborted.completeDynamicUrl(libraryUrl));
        aborted.abort();
        assertFalse(aborted.isUrlAdded(library));
        assertFalse(aborted.canCaptureSnapshot());
    }

    @Test
    void closesPermanentlyWhenProviderOmitsACapturedMutation() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("incomplete.jar"), new byte[] {1});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES)));

        plan.open();
        SecurityException failure = assertThrows(SecurityException.class, plan::close);
        assertTrue(failure.getMessage().contains(
                "next=KNOT_ADD_TO_CLASS_PATH:ALLOWED_PREFIXES@incomplete.jar"));
        assertThrows(SecurityException.class, plan::open);
    }

    @Test
    void abortsPermanentlyAfterProviderFailureWithoutMaskingTheOriginalFailure() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("failed-provider.jar"), new byte[] {1});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES)));

        plan.open();
        plan.abort();
        assertThrows(SecurityException.class, plan::open);
        assertThrows(SecurityException.class, () -> plan.requireKnotAddToClassPath(library, new String[0]));
    }

    @Test
    void recordsExistingCodeSourceAttemptWithoutAuthorizingADuplicateUrl() throws Exception {
        Path library = Files.write(temporaryDirectory.resolve("existing.jar"), new byte[] {1});
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(List.of(
                operation(library, RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES),
                operation(library, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE, false)));

        plan.open();
        plan.requireKnotAddToClassPath(library, new String[0]);
        plan.authorizeDelegateMutation(
                library, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                library, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        assertEquals(0, plan.remainingOperations());
        plan.close();
    }

    private static RuntimeClassPathExpansionPlan.Operation operation(
            Path path, RuntimeClassPathExpansionPlan.Mutation mutation) throws Exception {
        return new RuntimeClassPathExpansionPlan.Operation(
                path.toRealPath(), mutation,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                mutation == RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE);
    }

    private static RuntimeClassPathExpansionPlan.Operation operation(
            Path path, RuntimeClassPathExpansionPlan.Mutation mutation, boolean addsUrl) throws Exception {
        return new RuntimeClassPathExpansionPlan.Operation(
                path.toRealPath(), mutation,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH, addsUrl);
    }
}
