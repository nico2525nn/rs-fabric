package org.apache.logging.log4j.core.util;

/** Bytecode fixture used to prove a borrowed Log4j Lookup cannot define Mod code. */
public final class Phase8BorrowedLookupHiddenClass {
    static {
        System.setProperty("rsfabric.phase8.log4jBorrowedHiddenInitializerRan", "true");
    }

    private Phase8BorrowedLookupHiddenClass() {}
}
