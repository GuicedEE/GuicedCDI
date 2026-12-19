// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.context.spi.CreationalContext;
import java.util.IdentityHashMap;

/** A bean created directly owns its injected children. A dependent reference obtained here is itself owned. */
final class CdiCreationalContext<T> implements CreationalContext<T> {
    private final CdiLifecycle lifecycle;
    private final IdentityHashMap<Object, Boolean> targets = new IdentityHashMap<>();

    CdiCreationalContext(CdiLifecycle lifecycle) { this.lifecycle = lifecycle; }

    @Override public void push(T incomplete) { /* Guice manages circular construction. */ }

    <U> U create(jakarta.enterprise.inject.spi.Bean<?> bean, java.util.function.Supplier<U> factory, boolean include) {
        return lifecycle == null ? factory.get() : lifecycle.create(CdiNormalContext.key(bean), this, factory, include);
    }

    synchronized void track(Object target, boolean includeTarget) {
        if (lifecycle != null && lifecycle.tracks(target)) targets.merge(target, includeTarget, Boolean::logicalOr);
    }

    synchronized CdiLifecycle.Product product(jakarta.enterprise.inject.spi.Bean<?> bean, Object value) {
        var key = CdiNormalContext.key(bean);
        for (Object target : targets.keySet())
            if (target instanceof CdiLifecycle.Product product && product.key().equals(key) && product.value() == value)
                return product;
        return null;
    }

    void dispose(CdiLifecycle.Product product) { lifecycle.destroy(product); }

    @Override public void release() {
        IdentityHashMap<Object, Boolean> pending;
        synchronized (this) {
            pending = new IdentityHashMap<>(targets);
            targets.clear();
        }
        RuntimeException failures = null;
        for (var entry : pending.entrySet()) {
            try {
                if (entry.getValue()) lifecycle.destroy(entry.getKey());
                else lifecycle.releaseChildren(entry.getKey());
            } catch (RuntimeException | Error failure) {
                if (failures == null) failures = new IllegalStateException("Could not release dependent instances");
                failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }
}
