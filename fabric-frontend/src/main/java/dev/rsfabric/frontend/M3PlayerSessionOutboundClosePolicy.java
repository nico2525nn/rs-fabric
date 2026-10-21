package dev.rsfabric.frontend;

/** Classifies outbound publication rejection at the asynchronous session-close boundary. */
final class M3PlayerSessionOutboundClosePolicy {
    private M3PlayerSessionOutboundClosePolicy() {}

    static boolean isExpectedRejection(String mailboxFailure, boolean closeRequested) {
        return mailboxFailure == null && closeRequested;
    }
}
