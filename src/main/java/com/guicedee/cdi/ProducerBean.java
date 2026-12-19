// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.ProvisionException;
import com.google.inject.gee.InjectionPoint;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.CreationException;
import jakarta.enterprise.inject.spi.Bean;

import java.lang.annotation.Annotation;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.LinkedHashSet;
import java.util.Set;

/** CDI metadata for one producer, with a Guice binding dedicated to its contextual instances. */
final class ProducerBean<T> implements Bean<T> {
    private final Member member;
    private final CdiCallbackMethod disposer;
    final Key<T> key;
    private final Class<? extends Annotation> scope;
    private final Set<Type> types;
    private final Set<Annotation> qualifiers;
    private final Set<Class<? extends Annotation>> stereotypes;
    private final String name;
    private final boolean alternative;
    private final int priority;
    private final Provider<Injector> injector;

    ProducerBean(Member member, Key<T> key, Class<? extends Annotation> scope, Set<Type> types,
                 Set<Annotation> qualifiers, Set<Class<? extends Annotation>> stereotypes, String name,
                 boolean alternative, int priority, Provider<Injector> injector, CdiCallbackMethod disposer) {
        this.member = member;
        this.disposer = disposer;
        this.key = key;
        this.scope = scope;
        this.types = types;
        this.qualifiers = qualifiers;
        this.stereotypes = stereotypes;
        this.name = name;
        this.alternative = alternative;
        this.priority = priority;
        this.injector = injector;
    }

    Member member() { return member; }
    CdiCallbackMethod disposer() { return disposer; }
    int priority() { return priority; }
    @Override public Class<?> getBeanClass() { return member.getDeclaringClass(); }
    @Override public Class<? extends Annotation> getScope() { return scope; }
    @Override public Set<Type> getTypes() { return types; }
    @Override public Set<Annotation> getQualifiers() { return qualifiers; }
    @Override public Set<Class<? extends Annotation>> getStereotypes() { return stereotypes; }
    @Override public String getName() { return name; }
    @Override public boolean isAlternative() { return alternative; }

    @Override public Set<jakarta.enterprise.inject.spi.InjectionPoint> getInjectionPoints() {
        if (!(member instanceof Method method)) return Set.of();
        var result = new LinkedHashSet<jakarta.enterprise.inject.spi.InjectionPoint>();
        var literal = com.google.inject.TypeLiteral.get(getBeanClass());
        for (var dependency : InjectionPoint.forMethod(method, literal).getDependencies())
            result.add(CdiInjectionPoint.from(dependency, this));
        return Set.copyOf(result);
    }

    @Override public T create(CreationalContext<T> context) {
        var active = injector.get();
        var manager = active.getInstance(GuiceCDIBeanManager.class);
        var normal = manager.normalContext(scope);
        java.util.function.Supplier<T> factory = () -> normal == null ? active.getInstance(key) : normal.target(key);
        try {
            return context instanceof CdiCreationalContext<?> creation
                    ? creation.create(this, factory, false) : factory.get();
        } catch (ProvisionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new CreationException("Could not create product of " + member, failure);
        }
    }

    @Override public void destroy(T value, CreationalContext<T> context) {
        CdiLifecycle.destroyContextual(() -> {
            var manager = injector.get().getInstance(GuiceCDIBeanManager.class);
            var product = context instanceof CdiCreationalContext<?> creation ? creation.product(this, value) : null;
            if (product == null) manager.destroyInstance(this, value);
            else manager.lifecycle().destroy(product);
        }, context);
    }

    @Override public String toString() { return member.toString(); }
}
