package com.ragworkbench.storage.cache;

import java.util.function.Supplier;

public interface DistributedLock {
    <T> T runWithLock(String key, Supplier<T> work);

    default void runWithLock(String key, Runnable work) {
        runWithLock(key, () -> {
            work.run();
            return null;
        });
    }
}
