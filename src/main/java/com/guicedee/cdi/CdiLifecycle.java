// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binding;
import com.google.inject.Scope;
import com.google.inject.Key;
import com.google.inject.Scopes;
import com.google.inject.spi.DefaultBindingScopingVisitor;
import com.google.inject.spi.ProvisionListener;
import com.google.inject.spi.InjectionArgumentScope;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.spi.CreationalContext;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.Consumer;

/** Destruction callbacks and dependent ownership for one injector. */
final class CdiLifecycle implements ProvisionListener {
    private static final System.Logger LOGGER = System.getLogger(CdiLifecycle.class.getName());
    private static final DefaultBindingScopingVisitor<Boolean> DEPENDENT = new DefaultBindingScopingVisitor<>() {
        @Override public Boolean visitNoScoping() { return true; }
        @Override public Boolean visitScope(Scope scope) { return scope == Scopes.NO_SCOPE; }
        @Override public Boolean visitScopeAnnotation(Class<? extends Annotation> scope) { return scope == Dependent.class; }
        @Override protected Boolean visitOther() { return false; }
    };

    private static final class Entry {
        final Object target;
        Consumer<Object> callback;
        Entry owner;
        boolean shared;
        final List<Entry> children = new ArrayList<>();

        Entry(Object target) { this.target = target; }
    }

    private final com.google.inject.Provider<GuiceCDIBeanManager> manager;

    CdiLifecycle(com.google.inject.Provider<GuiceCDIBeanManager> manager) { this.manager = manager; }

    private final IdentityHashMap<Object, Entry> live = new IdentityHashMap<>();
    // A producer can return one of its own injected arguments, or the same object on successive calls.
    // Each production has its own disposer and owns the arguments of that particular call.
    record Product(Key<?> key, Object value, Consumer<Object> disposer) {
        void dispose() { disposer.accept(value); }
    }
    private final java.util.Map<Key<?>, IdentityHashMap<Object, List<Product>>> products = new java.util.HashMap<>();

    private static final class Frame {
        final List<Entry> children = new ArrayList<>();
        Product product;
        boolean published;
    }
    private record Provision(ProvisionInvocation<?> invocation, Provision parent) {}
    private final ThreadLocal<Provision> provisioning = new ThreadLocal<>();
    private record Lookup(Object binding, CdiInjectionPoint point) {}
    private final ThreadLocal<Lookup> lookup = new ThreadLocal<>();

    <T> T atInjectionPoint(Object binding, CdiInjectionPoint point, java.util.function.Supplier<T> factory) {
        var previous = lookup.get();
        lookup.set(new Lookup(binding, point));
        try { return factory.get(); }
        finally {
            if (previous == null) lookup.remove();
            else lookup.set(previous);
        }
    }

    com.google.inject.spi.Dependency<?> currentDependency() {
        var current = provisioning.get();
        return current == null ? null : current.invocation().getDependency();
    }

    CdiInjectionPoint injectionPoint(GuiceCDIBeanManagerAdapter manager, boolean enclosing) {
        var current = provisioning.get();
        if (enclosing && current != null) current = current.parent();
        if (current == null) return null;
        var dependency = current.invocation().getDependency();
        if (dependency != null && dependency.getInjectionPoint() != null)
            return CdiInjectionPoint.from(manager, dependency);
        var selected = lookup.get();
        return selected != null && current.invocation().getBinding().getKey().equals(selected.binding())
                ? selected.point() : null;
    }

    private final ThreadLocal<Frame> injecting = new ThreadLocal<>();
    private boolean stopped;
    private Thread draining;

    /** Only receiver and argument lookups are captured. Nested notifications have independent lifetimes. */
    final class Invocation implements InjectionArgumentScope {
        private final Frame temporary = new Frame();

        @Override public <T, E extends Exception> T obtain(Key<?> key, Resolution<T, E> provider) throws E {
            var parent = injecting.get();
            // A scoped linked binding can delegate its first provision to an unscoped constructor.
            // Leave that instance with its Guice scope even when the enclosing bean is dependent.
            if (key != null && !manager.get().isDependentArgument(key)) injecting.remove();
            else injecting.set(temporary);
            try { return provider.get(); }
            finally {
                if (parent == null) injecting.remove();
                else injecting.set(parent);
            }
        }

        @Override public void close() { destroyEntries(temporary.children); }
    }

    Invocation invocation() { return new Invocation(); }

    // Capture the occurrence returned to this caller even when concurrent lookups return the same Java object.
    <T> T create(Object key, CdiCreationalContext<?> creation, java.util.function.Supplier<T> factory, boolean include) {
        var parent = injecting.get();
        var frame = new Frame();
        injecting.set(frame);
        try {
            T value = factory.get();
            Object identity = value;
            for (var child : frame.children) {
                if (child.target instanceof Product product && product.key.equals(key) && product.value == value) {
                    identity = product;
                    break;
                }
            }
            creation.track(identity, include);
            return value;
        } finally {
            if (parent == null) injecting.remove();
            else {
                parent.children.addAll(frame.children);
                injecting.set(parent);
            }
        }
    }

    @Override public <T> void onProvision(ProvisionInvocation<T> provision) {
        // Guice brackets constructor arguments, member injection and initialization in one provision.
        var parent = injecting.get();
        var frame = new Frame();
        var children = frame.children;
        injecting.set(frame);
        try {
            T target;
            var previous = provisioning.get();
            provisioning.set(new Provision(provision, previous));
            try {
                target = provision.provision();
            } finally {
                if (previous == null) provisioning.remove();
                else provisioning.set(previous);
                if (parent == null) injecting.remove();
                else injecting.set(parent);
            }
            Object identity = frame.product == null ? target : frame.product;
            if (identity == null) {
                destroyEntries(children);
                return;
            }
            synchronized (this) {
                children.removeIf(child -> child.target == identity || live.get(child.target) != child || child.owner != null);
                if ((frame.product != null || !children.isEmpty()) && stopped && draining != Thread.currentThread())
                    throw new IllegalStateException("CDI lifecycle stopped during injection");
                var entry = live.get(identity);
                if (frame.product != null) {
                    var product = frame.product;
                    entry = new Entry(product);
                    entry.callback = unused -> product.dispose();
                    live.put(product, entry);
                    products.computeIfAbsent(product.key, unused -> new IdentityHashMap<>())
                            .computeIfAbsent(target, unused -> new ArrayList<>()).add(product);
                    frame.published = true;
                }
                if (!children.isEmpty()) {
                    if (entry == null) {
                        entry = new Entry(identity);
                        live.put(identity, entry);
                    }
                    for (var child : children) child.owner = entry;
                    entry.children.addAll(children);
                }
                if (entry != null) {
                    if (!dependent(provision.getBinding())) entry.shared = true;
                    else if (parent != null && !entry.shared) parent.children.add(entry);
                }
            }
        } catch (RuntimeException | Error failure) {
            try {
                if (frame.published) destroy(frame.product);
                else if (frame.product != null) frame.product.dispose();
            } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            try { destroyEntries(children); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static boolean dependent(Binding<?> binding) { return binding.acceptScopingVisitor(DEPENDENT); }

    void produced(Key<?> key, Object value, Consumer<Object> disposer) {
        var frame = injecting.get();
        if (frame == null) throw new IllegalStateException("Producer called outside Guice provisioning");
        frame.product = new Product(key, value, disposer);
    }

    synchronized Object target(Object key, Object value) {
        var values = products.get(key);
        var occurrences = values == null ? null : values.get(value);
        return occurrences == null ? value : occurrences.getLast();
    }

    private void forget(Product product) {
        var values = products.get(product.key);
        var occurrences = values.get(product.value);
        occurrences.removeIf(item -> item == product);
        if (occurrences.isEmpty()) values.remove(product.value);
        if (values.isEmpty()) products.remove(product.key);
    }

    synchronized boolean tracks(Object target) { return live.containsKey(target); }

    synchronized void adopt(Object owner, Object dependent) {
        var parent = live.get(owner);
        if (parent == null) throw new IllegalStateException("The injected Instance has been destroyed");
        var child = live.get(dependent);
        if (child != null && !child.shared && child != parent && child.owner == null) {
            child.owner = parent;
            parent.children.add(child);
        }
    }

    void register(Object target, Consumer<Object> callback) {
        synchronized (this) {
            if (!stopped || draining == Thread.currentThread()) {
                var entry = live.computeIfAbsent(target, Entry::new);
                if (entry.callback == null) entry.callback = callback;
                return;
            }
        }
        callback.accept(target);
        throw new IllegalStateException("CDI lifecycle has already stopped");
    }

    private List<Entry> detachChildren(Entry entry) {
        var children = List.copyOf(entry.children);
        entry.children.clear();
        for (var child : children) child.owner = null;
        return children;
    }

    void releaseChildren(Object owner) {
        List<Entry> children;
        synchronized (this) {
            var entry = live.get(owner);
            if (entry == null) return;
            children = detachChildren(entry);
            if (entry.callback == null) {
                live.remove(owner);
                if (entry.owner != null) entry.owner.children.remove(entry);
            }
        }
        destroyEntries(children);
    }

    void destroy(Object target) {
        Entry entry;
        List<Entry> children;
        synchronized (this) {
            entry = live.remove(target);
            if (entry == null) return;
            if (target instanceof Product product) forget(product);
            if (entry.owner != null) entry.owner.children.remove(entry);
            children = detachChildren(entry);
        }
        try {
            if (entry.callback != null) entry.callback.accept(target);
        } finally {
            destroyEntries(children);
        }
    }

    static void destroyContextual(Runnable destroy, CreationalContext<?> context) {
        try {
            destroy.run();
        } catch (RuntimeException failure) {
            LOGGER.log(System.Logger.Level.WARNING, "CDI contextual destruction failed", failure);
        } finally {
            try {
                context.release();
            } catch (RuntimeException failure) {
                LOGGER.log(System.Logger.Level.WARNING, "CDI creational context release failed", failure);
            }
        }
    }

    private void destroyEntries(List<Entry> entries) {
        RuntimeException failures = null;
        for (var entry : entries.reversed()) {
            try { destroy(entry.target); }
            catch (RuntimeException | Error failure) {
                if (failures == null) failures = new IllegalStateException("CDI pre-destroy callbacks failed");
                failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }

    void destroyAll(Runnable finish) {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            draining = Thread.currentThread();
        }
        try {
            // Keep dependent observer creation available on this thread until @Destroyed has been delivered.
            runShutdownSteps(this::drain, finish, this::drain);
        } finally {
            synchronized (this) { draining = null; }
        }
    }

    private void drain() {
        while (true) {
            List<Entry> roots;
            synchronized (this) {
                roots = live.values().stream().filter(entry -> entry.owner == null).toList();
            }
            if (roots.isEmpty()) return;
            destroyEntries(roots);
        }
    }

    static void runShutdownSteps(Runnable... steps) {
        IllegalStateException failures = null;
        for (var step : steps) {
            try { step.run(); }
            catch (RuntimeException | Error failure) {
                if (failures == null) failures = new IllegalStateException("CDI application shutdown failed");
                failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }
}
