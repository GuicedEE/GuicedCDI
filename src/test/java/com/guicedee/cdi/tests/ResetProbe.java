// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.tests;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Process-wide observations for the same-JVM reset fixtures. Each child JVM starts empty. */
public final class ResetProbe {
    private ResetProbe() {}

    /** The configuration generation the next injector reads: "A", "B" or null for a dormant extension. */
    public static volatile String generation;
    /** Build-compatible extension instances, one per deployment attempt. */
    public static final AtomicInteger extensions = new AtomicInteger();
    /** Extension callbacks that ran, tagged with their generation. */
    public static final List<String> phases = new CopyOnWriteArrayList<>();
    /** Observer deliveries and disposals in order. */
    public static final List<String> events = new CopyOnWriteArrayList<>();
    public static final Map<String, AtomicInteger> created = new ConcurrentHashMap<>();
    public static final Map<String, AtomicInteger> disposed = new ConcurrentHashMap<>();

    public static int count(Map<String, AtomicInteger> counters, String name) {
        var counter = counters.get(name);
        return counter == null ? 0 : counter.get();
    }

    public static void bump(Map<String, AtomicInteger> counters, String name) {
        counters.computeIfAbsent(name, unused -> new AtomicInteger()).incrementAndGet();
    }

    public static void reset() {
        extensions.set(0);
        phases.clear();
        events.clear();
        created.clear();
        disposed.clear();
    }

    /** A synthetic application-scoped bean contributed by the generated extension. */
    public interface ResetMarker {
        String generation();
    }

    public interface ResetService { String name(); }
    public static final class ServiceA implements ResetService { @Override public String name() { return "A"; } }
    public static final class ServiceB implements ResetService { @Override public String name() { return "B"; } }
}
