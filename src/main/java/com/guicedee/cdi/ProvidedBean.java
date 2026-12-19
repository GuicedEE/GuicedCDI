// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.InjectionPoint;

import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;

/** One container-provided bean, whose contextual reference can depend on the requested type. */
record ProvidedBean<T>(Object identity, Class<?> getBeanClass, Class<? extends Annotation> getScope,
                       Set<Type> getTypes, Set<Annotation> getQualifiers,
                      BiFunction<Type, Set<Annotation>, T> factory, BiConsumer<Bean<?>, T> destroyer) implements Bean<T> {
    ProvidedBean<T> withQualifiers(Set<Annotation> qualifiers) {
        return new ProvidedBean<>(identity, getBeanClass, getScope, getTypes, qualifiers, factory, destroyer);
    }

    T reference(Type type) { return factory.apply(type, getQualifiers); }

    // All injection points refer to the same built-in bean in this container.
    @Override public boolean equals(Object other) {
        return other instanceof ProvidedBean<?> bean && identity == bean.identity;
    }
    @Override public int hashCode() { return System.identityHashCode(identity); }

    @Override public String getName() { return null; }
    @Override public Set<Class<? extends Annotation>> getStereotypes() { return Set.of(); }
    @Override public boolean isAlternative() { return false; }
    @Override public Set<InjectionPoint> getInjectionPoints() { return Set.of(); }
    @Override public T create(CreationalContext<T> ctx) {
        if (ctx instanceof CdiCreationalContext<?> creation && getScope == jakarta.enterprise.context.Dependent.class)
            return creation.create(this, () -> reference(Object.class), false);
        T value = reference(Object.class);
        if (ctx instanceof CdiCreationalContext<?> creation) creation.track(value, false);
        return value;
    }
    @Override public void destroy(T instance, CreationalContext<T> ctx) {
        CdiLifecycle.destroyContextual(() -> {
            var creation = ctx instanceof CdiCreationalContext<?> owned ? owned : null;
            var product = creation == null ? null : creation.product(this, instance);
            if (getScope == jakarta.enterprise.context.Dependent.class && product != null) creation.dispose(product);
            else destroyer.accept(this, instance);
        }, ctx);
    }
}
