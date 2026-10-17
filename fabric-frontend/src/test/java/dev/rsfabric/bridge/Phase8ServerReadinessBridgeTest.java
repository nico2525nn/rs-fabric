package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.util.Properties;
import org.junit.jupiter.api.Test;

final class Phase8ServerReadinessBridgeTest {
    @Test
    void virtualDispatchReceiverMustHaveTheExactClassAndLoaderIdentity() {
        FixtureNetworkIo receiver = new FixtureNetworkIo();
        ClassLoader loader = FixtureNetworkIo.class.getClassLoader();

        assertTrue(Phase8ServerReadinessBridge.isExactClassFromLoader(
                receiver, FixtureNetworkIo.class.getName(), loader));
        assertFalse(Phase8ServerReadinessBridge.isExactClassFromLoader(
                receiver, "dev.rsfabric.bridge.OtherNetworkIo", loader));
        assertFalse(Phase8ServerReadinessBridge.isExactClassFromLoader(
                receiver, FixtureNetworkIo.class.getName(), null));
    }

    @Test
    void configuredHostnameUsesMinecraftResolvedAddressWithoutASecondDnsLookup() throws Exception {
        InetAddress minecraftResolvedAddress = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});

        assertTrue(Phase8ServerReadinessBridge.configuredBindAddressMatches(
                "phase8-unresolvable.invalid", minecraftResolvedAddress));
        assertFalse(Phase8ServerReadinessBridge.configuredBindAddressMatches(
                "phase8-unresolvable.invalid", null));
    }

    @Test
    void configuredNumericAddressMustMatchMinecraftBindArgumentWithoutDns() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        InetAddress anotherAddress = InetAddress.getByAddress(new byte[] {127, 0, 0, 2});
        InetAddress ipv6Loopback = InetAddress.getByName("::1");

        assertTrue(Phase8ServerReadinessBridge.configuredBindAddressMatches("127.0.0.1", loopback));
        assertTrue(Phase8ServerReadinessBridge.configuredBindAddressMatches("127.1", loopback));
        assertTrue(Phase8ServerReadinessBridge.configuredBindAddressMatches("::1", ipv6Loopback));
        assertFalse(Phase8ServerReadinessBridge.configuredBindAddressMatches("127.0.0.1", anotherAddress));
        assertFalse(Phase8ServerReadinessBridge.configuredBindAddressMatches("127.0.0.999", loopback));
        assertTrue(Phase8ServerReadinessBridge.configuredBindAddressMatches("", null));
        assertFalse(Phase8ServerReadinessBridge.configuredBindAddressMatches("", loopback));
    }

    @Test
    void canonicalPropertiesDigestIsOrderIndependentAndCoversUtf16Values() {
        Properties first = new Properties();
        first.setProperty("z", "last");
        first.setProperty("a", "phase8雪");
        Properties reordered = new Properties();
        reordered.setProperty("a", "phase8雪");
        reordered.setProperty("z", "last");
        Properties changed = new Properties();
        changed.setProperty("a", "phase8雪");
        changed.setProperty("z", "changed");

        assertEquals(
                "669ab53f2bb7fe7242cef19f8a97b86ca529a6c9aa416f130aa42c900f50196a",
                Phase8ServerReadinessBridge.canonicalDigest(first, null, ""));
        assertEquals(
                Phase8ServerReadinessBridge.canonicalDigest(first, null, ""),
                Phase8ServerReadinessBridge.canonicalDigest(reordered, null, ""));
        assertNotEquals(
                Phase8ServerReadinessBridge.canonicalDigest(first, null, ""),
                Phase8ServerReadinessBridge.canonicalDigest(changed, null, ""));
    }

    @Test
    void loadedPropertiesDigestMatchesRustReceiptContract() {
        Properties properties = new Properties();
        properties.setProperty("z", "last");
        properties.setProperty("a", "phase8雪");

        assertEquals(
                "7a0cb4489b788158a15039a9fe739d5449537158bf3dcca93b0a2680f0b70841",
                Phase8ServerReadinessBridge.canonicalDigest(properties, false, "abc"));
    }

    @Test
    void effectiveDigestIncludesDeprecatedAchievementAndResourcePackSemantics() {
        Properties properties = new Properties();
        properties.setProperty("resource-pack", "https://example.test/pack.zip");

        String unspecified = Phase8ServerReadinessBridge.canonicalDigest(properties, null, "");
        String disabled = Phase8ServerReadinessBridge.canonicalDigest(properties, false, "");
        String enabled = Phase8ServerReadinessBridge.canonicalDigest(properties, true, "");
        assertNotEquals(unspecified, disabled);
        assertNotEquals(disabled, enabled);
        assertNotEquals(disabled, Phase8ServerReadinessBridge.canonicalDigest(properties, false, "legacy-hash"));
        assertNotEquals(
                Phase8ServerReadinessBridge.canonicalDigest(properties, false, "", "onlineMode=true"),
                Phase8ServerReadinessBridge.canonicalDigest(properties, false, "", "onlineMode=false"));
    }

    @Test
    void minecraftSeedParserDistinguishesRandomDefaultsFromConfiguredSeeds() {
        Properties properties = new Properties();
        ClassLoader loader = getClass().getClassLoader();
        assertFalse(Phase8ServerReadinessBridge.generatorSeedWasConfigured(properties, loader));

        properties.setProperty("level-seed", " \t");
        assertFalse(Phase8ServerReadinessBridge.generatorSeedWasConfigured(properties, loader));

        properties.setProperty("level-seed", "0");
        assertTrue(Phase8ServerReadinessBridge.generatorSeedWasConfigured(properties, loader));

        properties.setProperty("level-seed", "phase8-seed");
        assertTrue(Phase8ServerReadinessBridge.generatorSeedWasConfigured(properties, loader));
    }

    @Test
    void worldPathRejectionDiagnosticCannotPreventTheHaltWhenStderrIsMissingOrThrows() {
        PrintStream throwingStream = new PrintStream(OutputStream.nullOutputStream()) {
            @Override
            public void println(String value) {
                throw new IllegalStateException("test PrintStream failure");
            }
        };

        assertDoesNotThrow(() -> Phase8ServerReadinessBridge.writeWorldPathRejectionDiagnostic("test", null));
        assertDoesNotThrow(() ->
                Phase8ServerReadinessBridge.writeWorldPathRejectionDiagnostic("test", throwingStream));
        throwingStream.close();
    }

    @Test
    void worldPathRejectionCallbackRejectsUnauthenticatedCallers() {
        assertThrows(SecurityException.class, () ->
                Phase8ServerReadinessBridge.abortWorldPathSession("test", getClass()));
    }

    @Test
    void postLoadReadinessReporterRejectsUnauthenticatedCallers() {
        assertThrows(SecurityException.class, () ->
                Phase8ServerReadinessBridge.reportServerDoneAndStopOnFailure());
        assertThrows(SecurityException.class, Phase8ServerReadinessBridge::clearServerStartupState);
    }

    @Test
    void startupRejectionDiagnosticCannotPreventTheRejectionReturn() {
        PrintStream throwingPrint = new PrintStream(OutputStream.nullOutputStream()) {
            @Override
            public void println(String value) {
                throw new IllegalStateException("test println failure");
            }
        };
        PrintStream throwingFlush = new PrintStream(OutputStream.nullOutputStream()) {
            @Override
            public void flush() {
                throw new IllegalStateException("test flush failure");
            }

            @Override
            public void close() {
                // The fixture represents a stream whose writes/flushes fail independently of close.
            }
        };

        assertDoesNotThrow(() -> Phase8ServerReadinessBridge.writeBestEffortDiagnostic("test", null));
        assertDoesNotThrow(() ->
                Phase8ServerReadinessBridge.writeBestEffortDiagnostic("test", throwingPrint));
        assertDoesNotThrow(() ->
                Phase8ServerReadinessBridge.writeBestEffortDiagnostic("test", throwingFlush));
        throwingPrint.close();
        throwingFlush.close();
    }

    private static final class FixtureNetworkIo {}
}
