package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.Scopes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.IllegalProductException;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** An application target uses one Guice singleton provider until its CDI context destroys it. */
public final class CdiApplicationContext extends CdiNormalContext {
    private static final class Entry<T> {
        final Provider<T> singleton;
        final Consumer<T> destroy;
        T value;
        int lookups;
        boolean disposed;

        Entry(Key<T> key, Provider<T> factory, Consumer<T> destroy) {
            // Client proxy calls can start on threads outside a Guice provisioning operation.
            singleton = Scopes.SINGLETON.scope(key, factory::get);
            this.destroy = destroy;
        }

        void destroyValue() { destroy.accept(value); }
    }

    private final Map<Key<?>, Provider<?>> factories = new ConcurrentHashMap<>();
    // The monitor protects entry publication and detachment. Provisioning and callbacks run outside it.
    private final Map<Object, Entry<?>> entries = new HashMap<>();
    private volatile boolean active = true;

    private CdiApplicationContext(Provider<Injector> injector) { super(injector); }

    public static void configure(Binder binder) {
        var context = new CdiApplicationContext(binder.getProvider(Injector.class));
        binder.bindScope(ApplicationScoped.class, context);
        binder.bind(CdiApplicationContext.class).toInstance(context);
    }

    @Override public Class<? extends Annotation> getScope() { return ApplicationScoped.class; }
    @Override public boolean isActive() { return active; }

    private void requireActive() {
        if (!active) throw new ContextNotActiveException("The Guiced application context has stopped");
    }

    @Override @SuppressWarnings("unchecked")
    public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
        factories.put(key, unscoped);
        return Scopes.SINGLETON.scope(key,
                () -> (T) reference(key, key.getTypeLiteral().getRawType(), () -> target(key)));
    }

    @SuppressWarnings("unchecked")
    private <T> Provider<T> factory(Key<T> key) {
        var provider = factories.get(key);
        if (provider != null) return (Provider<T>) provider;
        var binding = injector.get().getBinding(key); // May register a just-in-time application binding.
        return (Provider<T>) factories.getOrDefault(key, binding.getProvider());
    }

    @Override <T> T target(Key<T> key) {
        return resolve(key, key, factory(key), value -> {
            var binding = injector.get().getExistingBinding(Key.get(CdiLifecycle.class));
            if (binding != null) {
                var lifecycle = binding.getProvider().get();
                lifecycle.destroy(lifecycle.target(key, value));
            }
        });
    }

    @Override @SuppressWarnings("unchecked")
    public synchronized <T> T get(Contextual<T> bean) {
        requireActive();
        var entry = entries.get(key(bean));
        return entry == null ? null : (T) entry.value;
    }

    @Override @SuppressWarnings("unchecked")
    public <T> T get(Contextual<T> bean, CreationalContext<T> creation) {
        T existing = get(bean);
        if (existing != null || creation == null) return existing;
        Object identity = key(bean);
        Key<T> key = (Key<T>) (identity instanceof Key<?> binding ? binding : Key.get(Object.class));
        Provider<T> factory = identity instanceof Key<?> ? factory(key) : () -> bean.create(creation);
        return resolve(identity, key, factory, value -> bean.destroy(value, creation));
    }

    @SuppressWarnings("unchecked")
    private <T> T resolve(Object identity, Key<T> key, Provider<T> factory, Consumer<T> destroy) {
        Entry<T> entry;
        synchronized (this) {
            requireActive();
            entry = (Entry<T>) entries.computeIfAbsent(identity, unused -> new Entry<>(key, factory, destroy));
            entry.lookups++;
        }
        T value;
        try {
            value = entry.singleton.get();
            if (value == null) throw new IllegalProductException("Null application-scoped value for " + identity);
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                if (--entry.lookups == 0 && entry.value == null) entries.remove(identity, entry);
            }
            throw failure;
        }
        synchronized (this) {
            entry.lookups--;
            if (active) {
                if (!entry.disposed && !Scopes.isCircularProxy(value)) entry.value = value;
                return value;
            }
            if (entry.disposed || Scopes.isCircularProxy(value)) throw new ContextNotActiveException("Application stopped");
            entry.disposed = true;
        }
        entry.destroy.accept(value);
        throw new ContextNotActiveException("Application stopped during creation");
    }

    @Override synchronized void forget(Contextual<?> owner, Object value) {
        var key = key(owner);
        var entry = entries.get(key);
        if (entry != null && entry.value == value) {
            entry.disposed = true;
            entries.remove(key);
        }
    }

    @Override public void destroy(Contextual<?> bean) {
        Entry<?> entry;
        synchronized (this) {
            requireActive();
            var key = key(bean);
            entry = entries.get(key);
            if (entry == null || entry.value == null) return;
            entries.remove(key);
            entry.disposed = true;
        }
        entry.destroyValue();
    }

    void close() {
        var pending = new ArrayList<Entry<?>>();
        synchronized (this) {
            active = false;
            for (var entry : entries.values()) {
                if (entry.value == null) continue;
                entry.disposed = true;
                pending.add(entry);
            }
            entries.clear();
        }
        RuntimeException failures = null;
        for (var entry : pending) {
            try { entry.destroyValue(); }
            catch (RuntimeException | Error failure) {
                if (failures == null) failures = new IllegalStateException("Application destruction failed");
                failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }
}
