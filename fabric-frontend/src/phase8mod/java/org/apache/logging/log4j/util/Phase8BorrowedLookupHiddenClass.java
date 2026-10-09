package org.apache.logging.log4j.util;

/** Bytecode fixture for a same-artifact borrowed Lookup definition attempt. */
public final class Phase8BorrowedLookupHiddenClass {
    static {
        System.setProperty("rsfabric.phase8.log4jBorrowedHiddenInitializerRan", "true");
    }

    private Phase8BorrowedLookupHiddenClass() {}
}
