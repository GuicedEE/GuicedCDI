// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.Scopes;
import com.google.inject.name.Names;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.services.lifecycle.IOnCallScopeExit;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** CDI's request view of the current Guiced call. Guice and CDI use the same scoped values. */
public final class CdiRequestContext extends CdiNormalContext {
    private record Entry(Object value, Runnable destroy) {}
    private static final class Request {
        final Map<Object, Entry> entries = new LinkedHashMap<>();
        boolean active = true;
        boolean destroying;
    }

    private static final CallScoper CALL = new CallScoper();
    private static final AtomicLong GENERATIONS = new AtomicLong();
    // A call can outlive an injector, so each context keeps its requests under a private key of the shared call values.
    private final Key<Request> requestKey = Key.get(Request.class, Names.named("guiced.cdi.request." + GENERATIONS.incrementAndGet()));
    private final Provider<Request> current = CALL.scope(requestKey, Request::new);
    private final Map<Key<?>, Provider<?>> targets = new ConcurrentHashMap<>();

    private CdiRequestContext(Provider<Injector> injector) { super(injector); }

    public static void configure(Binder binder) {
        var context = new CdiRequestContext(binder.getProvider(Injector.class));
        binder.bindScope(RequestScoped.class, context);
        binder.bind(CdiRequestContext.class).toInstance(context);
    }

    @Override public Class<? extends Annotation> getScope() { return RequestScoped.class; }

    @Override public boolean isActive() {
        var values = CALL.getValues();
        if (values == null) return false;
        synchronized (values) {
            var request = (Request) values.get(requestKey);
            return request == null || request.active;
        }
    }

    private static Map<Key<?>, Object> callValues() {
        var values = CALL.getValues();
        if (values == null) throw new ContextNotActiveException("No active Guiced call");
        return values;
    }

    // Callers hold the call's map monitor across lookup, provisioning and callback registration.
    private Request current() {
        var request = current.get();
        if (!request.active) throw new ContextNotActiveException("The request context is inactive");
        return request;
    }

    @Override public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
        Provider<T> target = () -> {
            synchronized (callValues()) {
                var request = current();
                @SuppressWarnings("unchecked")
                var existing = (Entry) request.entries.get(key);
                if (existing != null) return (T) existing.value;
                if (request.destroying) throw new ContextNotActiveException("Request is being destroyed");
                T value = unscoped.get();
                if (value == null) throw new jakarta.enterprise.inject.IllegalProductException("Null request-scoped value for " + key);
                if (!Scopes.isCircularProxy(value)) {
                    request.entries.put(key, new Entry(value, () -> {
                        var binding = injector.get().getExistingBinding(Key.get(CdiLifecycle.class));
                        if (binding != null) {
                            var lifecycle = binding.getProvider().get();
                            lifecycle.destroy(lifecycle.target(key, value));
                        }
                    }));
                }
                return value;
            }
        };
        targets.put(key, target);
        @SuppressWarnings("unchecked")
        Provider<T> reference = () -> (T) reference(key, key.getTypeLiteral().getRawType(), target::get);
        return reference;
    }

    @SuppressWarnings("unchecked")
    <T> T target(Key<T> key) {
        var target = targets.get(key);
        if (target != null) return (T) target.get();
        // Creating a just-in-time binding registers its unscoped-target provider through scope().
        var binding = injector.get().getBinding(key);
        target = targets.get(key);
        return target == null ? binding.getProvider().get() : (T) target.get();
    }

    @Override public <T> T get(Contextual<T> bean) {
        return get(bean, null);
    }

    @Override @SuppressWarnings("unchecked")
    public <T> T get(Contextual<T> bean, CreationalContext<T> creation) {
        synchronized (callValues()) {
            var request = current();
            var key = key(bean);
            var entry = request.entries.get(key);
            if (entry != null) return (T) entry.value;
            if (creation == null) return null;
            if (request.destroying) throw new ContextNotActiveException("Request is being destroyed");
            T value = bean.create(creation);
            if (value != null && !Scopes.isCircularProxy(value))
                request.entries.put(key, new Entry(value, () -> bean.destroy(value, creation)));
            return value;
        }
    }

    // Bean.destroy can also be invoked directly, outside AlterableContext.destroy.
    @Override void forget(Contextual<?> owner, Object value) {
        var values = CALL.getValues();
        if (values == null) return;
        synchronized (values) {
            if (!(values.get(requestKey) instanceof Request request)) return;
            var key = key(owner);
            var entry = request.entries.get(key);
            if (entry != null && entry.value == value) request.entries.remove(key);
        }
    }

    @Override public void destroy(Contextual<?> bean) {
        synchronized (callValues()) { remove(current(), key(bean)); }
    }

    private static void remove(Request request, Object key) {
        var entry = request.entries.remove(key);
        if (entry == null) return;
        entry.destroy.run();
    }

    /** Porting hooks can suspend or resume CDI lookups within an open Guiced call. */
    public void setActive(boolean active) {
        synchronized (callValues()) { current.get().active = active; }
    }

    public void destroyInstances() {
        finishCall();
    }

    private static void finishCall() {
        // Use the same per-call monitor as provisioning and callback registration.
        var values = callValues();
        synchronized (values) {
            RuntimeException failures = null;
            for (var request : new ArrayList<>(values.values())) {
                if (!(request instanceof Request open)) continue;
                try { finish(open); }
                catch (RuntimeException | Error failure) {
                    if (failures == null) failures = new IllegalStateException("Request destruction failed");
                    failures.addSuppressed(failure);
                }
            }
            if (failures != null) throw failures;
        }
    }

    private static void finish(Request request) {
        if (request == null || request.destroying) return;
        request.destroying = true;
        RuntimeException failures = null;
        try {
            var keys = new ArrayList<>(request.entries.keySet());
            for (var key : keys.reversed()) {
                try { remove(request, key); }
                catch (RuntimeException | Error failure) {
                    if (failures == null) failures = new IllegalStateException("Request destruction failed");
                    failures.addSuppressed(failure);
                }
            }
        } finally {
            request.destroying = false;
        }
        if (failures != null) throw failures;
    }

    /** The call-exit SPI runs before CallScoper releases its context-local values. */
    public static final class OnExit implements IOnCallScopeExit<OnExit> {
        @Override public void onScopeExit() { finishCall(); }
    }
}
