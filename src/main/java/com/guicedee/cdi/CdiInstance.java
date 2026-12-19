// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.spi.AlterableContext;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.UnsatisfiedResolutionException;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.util.TypeLiteral;

import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.*;

/** A lazy, qualified selection in one Guiced injector. */
final class CdiInstance<T> implements Instance<T> {
    private final GuiceCDIBeanManagerAdapter manager;
    private final Type type;
    private final Set<Annotation> qualifiers;
    private final Map<Object, Handle<?>> references;
    private final CdiInstance<?> owner;
    private final CdiLifecycle lifecycle;
    private final CdiInjectionPoint site;

    CdiInstance(GuiceCDIBeanManagerAdapter manager, Type type, Set<Annotation> qualifiers) {
        this(manager, type, qualifiers, Collections.synchronizedMap(new IdentityHashMap<>()), null, null, null);
    }

    static CdiInstance<?> injected(GuiceCDIBeanManagerAdapter manager, Type type, Set<Annotation> qualifiers,
                                   CdiLifecycle lifecycle, CdiInjectionPoint site) {
        var instance = new CdiInstance<>(manager, type, qualifiers, Collections.synchronizedMap(new IdentityHashMap<>()),
                null, lifecycle, site);
        lifecycle.register(instance, unused -> instance.references.clear());
        return instance;
    }

    private CdiInstance(GuiceCDIBeanManagerAdapter manager, Type type, Set<Annotation> qualifiers,
                        Map<Object, Handle<?>> references, CdiInstance<?> owner, CdiLifecycle lifecycle, CdiInjectionPoint site) {
        this.manager = manager;
        this.type = type;
        this.qualifiers = Set.copyOf(qualifiers);
        this.references = references;
        this.owner = owner == null ? this : owner;
        this.lifecycle = lifecycle;
        this.site = site;
    }

    private <U extends T> Instance<U> selection(Type required, Annotation[] additional) {
        manager.validateQualifiers(additional);
        Set<Annotation> combined = new LinkedHashSet<>(qualifiers);
        combined.addAll(Arrays.asList(additional));
        manager.validateQualifiers(combined.toArray(Annotation[]::new));
        return new CdiInstance<>(manager, required, combined, references, owner, lifecycle, site);
    }

    @Override public Instance<T> select(Annotation... additional) { return selection(type, additional); }
    @Override public <U extends T> Instance<U> select(Class<U> subtype, Annotation... additional) {
        return selection(subtype, additional);
    }
    @Override public <U extends T> Instance<U> select(TypeLiteral<U> subtype, Annotation... additional) {
        return selection(subtype.getType(), additional);
    }

    @SuppressWarnings("unchecked") // BeanContainer has already checked each candidate against the selected type.
    private Set<Bean<T>> candidates() {
        return (Set<Bean<T>>) (Set<?>) GuiceCDIBeanManagerAdapter.eligibleBeans(manager.getBeans(type, qualifiers.toArray(Annotation[]::new)));
    }

    @Override public boolean isUnsatisfied() { return candidates().isEmpty(); }
    @Override public boolean isAmbiguous() { return candidates().size() > 1; }
    @Override public T get() { return getHandle().get(); }
    @Override public Handle<T> getHandle() {
        var beans = candidates();
        if (beans.isEmpty()) throw new UnsatisfiedResolutionException("No bean matches " + type + " " + qualifiers);
        if (beans.size() > 1) throw new jakarta.enterprise.inject.AmbiguousResolutionException("Multiple beans match " + type + " " + qualifiers);
        return new Reference(beans.iterator().next());
    }
    @Override public Iterator<T> iterator() { return handlesStream().map(Handle::get).iterator(); }
    @Override public Iterable<Handle<T>> handles() {
        return () -> candidates().stream().<Handle<T>>map(Reference::new).iterator();
    }
    @Override public void destroy(T instance) {
        Objects.requireNonNull(instance, "instance");
        var handle = references.get(instance);
        if (handle != null) {
            handle.destroy();
            return;
        }
        for (var bean : candidates()) {
            if (bean.getScope() == RequestScoped.class || bean.getScope() == ApplicationScoped.class) {
                var context = (CdiNormalContext) manager.getContext(bean.getScope());
                if (context.owns(bean, instance)) {
                    context.destroy(bean);
                    return;
                }
            }
        }
        throw new IllegalArgumentException("Unknown contextual reference");
    }

    private final class Reference implements Handle<T> {
        private final Bean<T> bean;
        private CreationalContext<T> context;
        private T value;
        private boolean destroyed;

        Reference(Bean<T> bean) { this.bean = bean; }
        @Override public Bean<T> getBean() { return bean; }

        @Override @SuppressWarnings("unchecked")
        public synchronized T get() {
            if (destroyed) throw new IllegalStateException("Contextual reference has been destroyed");
            if (context == null) {
                var creation = manager.createCreationalContext(bean);
                var selected = site == null ? null : new CdiInjectionPoint(site.getBean(), site.owner(), site.site(), type, qualifiers, site.extensions());
                value = (T) manager.getReference(bean, type, creation, selected);
                if (lifecycle != null && bean.getScope() == Dependent.class) {
                    try {
                        var product = creation instanceof CdiCreationalContext<?> owned ? owned.product(bean, value) : null;
                        lifecycle.adopt(owner, product == null ? value : product);
                    }
                    catch (IllegalStateException failure) {
                        bean.destroy(value, creation);
                        throw failure;
                    }
                }
                context = creation;
                references.put(value, this);
            }
            return value;
        }

        @Override public synchronized void destroy() {
            if (context == null || destroyed) return;
            if (bean.getScope() == Dependent.class) {
                var target = value;
                var creation = context;
                clear();
                bean.destroy(target, creation);
            } else if (manager.getContext(bean.getScope()) instanceof AlterableContext active) {
                active.destroy(bean);
                clear();
            } else throw new UnsupportedOperationException("Context cannot destroy " + bean.getScope());
        }

        private void clear() {
            references.remove(value, this);
            context = null;
            value = null;
            destroyed = true;
        }
        @Override public void close() { destroy(); }
    }
}
