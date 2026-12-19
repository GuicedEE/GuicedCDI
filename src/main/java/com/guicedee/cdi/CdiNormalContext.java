// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binding;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.Scope;
import jakarta.enterprise.context.spi.AlterableContext;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.inject.UnproxyableResolutionException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** One set of typed client references per normal context and injector. */
abstract class CdiNormalContext implements AlterableContext, Scope {
    private record View(Object bean, Class<?> type) {}
    private final Map<View, Object> references = new ConcurrentHashMap<>();
    final Provider<Injector> injector;

    CdiNormalContext(Provider<Injector> injector) { this.injector = injector; }

    final Object reference(Object key, Class<?> view, Supplier<?> resolve) {
        return references.computeIfAbsent(new View(key, view), unused -> CdiClientProxy.create(view, resolve));
    }

    Object reference(Contextual<?> bean, Class<?> view, Supplier<?> resolve) {
        Object key = key(bean);
        if (key instanceof Key<?> binding) {
            Class<?> implementation = binding.getTypeLiteral().getRawType();
            if (view != implementation && view.isAssignableFrom(implementation)) {
                try {
                    return reference(key, implementation, resolve);
                } catch (UnproxyableResolutionException unproxyableImplementation) {
                    // The requested interface or base type may still be proxyable.
                }
            }
        }
        return reference(key, view, resolve);
    }

    boolean owns(Contextual<?> bean, Object reference) {
        var key = key(bean);
        return references.entrySet().stream().anyMatch(e -> e.getKey().bean.equals(key) && e.getValue() == reference);
    }

    static Object key(Contextual<?> bean) {
        Objects.requireNonNull(bean);
        if (bean instanceof ManagedBean<?> managed) return Key.get(managed.getBeanClass());
        if (bean instanceof ProducerBean<?> producer) return producer.key;
        if (bean instanceof BceSynthesis.SyntheticBean<?> synthetic) return synthetic.key;
        if (bean instanceof ProvidedBean<?> provided && provided.identity() instanceof Binding<?> binding)
            return binding.getKey();
        return bean;
    }

    abstract <T> T target(Key<T> key);
    abstract void forget(Contextual<?> owner, Object value);
}
