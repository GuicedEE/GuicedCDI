// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.common.reflect.TypeToken;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.NotificationOptions;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.enterprise.util.TypeLiteral;
import java.lang.annotation.Annotation;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

/** An immutable event selection for the BeanContainer of a single deployment. */
final class CdiEvent<T> implements Event<T> {
    private final GuiceCDIBeanManagerAdapter manager;
    private final Type type;
    private final Set<Annotation> qualifiers;
    private final InjectionPoint injectionPoint;

    CdiEvent(GuiceCDIBeanManagerAdapter manager, Type type, Set<Annotation> qualifiers) {
        this(manager, type, qualifiers, null);
    }

    CdiEvent(GuiceCDIBeanManagerAdapter manager, Type type, Set<Annotation> qualifiers, InjectionPoint injectionPoint) {
        this.manager = manager;
        this.type = type;
        this.qualifiers = Set.copyOf(qualifiers);
        this.injectionPoint = injectionPoint;
    }

    static Set<Annotation> eventQualifiers(Set<Annotation> selected) {
        var effective = new LinkedHashSet<>(selected);
        if (effective.isEmpty()) effective.add(Default.Literal.INSTANCE);
        effective.add(Any.Literal.INSTANCE);
        return effective;
    }

    @Override public void fire(T event) {
        var selected = selectedQualifiers();
        manager.observers().notifySync(event, metadata(event, selected), eventQualifiers(selected));
    }

    private Set<Annotation> selectedQualifiers() {
        if (injectionPoint == null || !injectionPoint.getQualifiers().contains(Default.Literal.INSTANCE))
            return qualifiers;
        var selected = new LinkedHashSet<>(qualifiers);
        selected.add(Default.Literal.INSTANCE);
        return selected;
    }

    private CdiEventMetadata metadata(T event, Set<Annotation> selected) {
        var runtime = eventType(type, Objects.requireNonNull(event).getClass());
        var fired = new LinkedHashSet<>(selected);
        fired.add(Any.Literal.INSTANCE);
        return new CdiEventMetadata(runtime, fired, injectionPoint);
    }

    static Type eventType(Type selection, Class<?> eventClass) {
        Type runtime = resolveEventType(selection, eventClass);
        if (GuiceCDIBeanManager.hasTypeVariable(runtime)
                || runtime instanceof Class<?> raw && raw.getTypeParameters().length > 0)
            throw new IllegalArgumentException("Unresolvable event type " + runtime.getTypeName());
        return runtime;
    }

    private static Type resolveEventType(Type selection, Class<?> eventClass) {
        if (selection instanceof TypeVariable<?> variable) {
            var runtime = resolveEventType(variable.getBounds()[0], eventClass);
            if (!matchesObservedType(runtime, variable))
                throw new IllegalArgumentException("Event type " + runtime.getTypeName() + " is outside the bounds of " + variable.getName());
            return runtime;
        }
        if (GuiceCDIBeanManager.hasTypeVariable(selection) && eventClass.getTypeParameters().length == 0
                && matchesObservedType(eventClass, selection)) return eventClass;
        return TypeToken.of(selection).getSubtype(eventClass).getType();
    }

    static boolean matchesObservedType(Type event, Type observed) {
        return matchesObservedType(event, observed, new HashSet<>());
    }

    private static boolean matchesObservedType(Type event, Type observed, Set<VariableMatch> resolving) {
        var candidate = TypeToken.of(event).wrap();
        if (TypeToken.of(observed).wrap().isSupertypeOf(candidate)) return true;
        if (observed instanceof TypeVariable<?> variable) return matchesBounds(event, variable, resolving);
        if (observed instanceof GenericArrayType array) {
            var component = candidate.getComponentType();
            if (component == null) return false;
            var observedComponent = array.getGenericComponentType();
            if (component.isPrimitive() || observedComponent instanceof Class<?> raw && raw.isPrimitive())
                return component.getType().equals(observedComponent);
            return matchesObservedType(component.getType(), observedComponent, resolving);
        }
        if (!(observed instanceof ParameterizedType parameterized)) return false;
        return candidate.getTypes().stream().anyMatch(view -> matchesParameterizedType(view.getType(), parameterized, resolving));
    }

    // CDI applies observer assignability recursively to nested type arguments with the same raw type.
    private static boolean matchesParameterizedType(Type event, ParameterizedType observed, Set<VariableMatch> resolving) {
        if (!(event instanceof ParameterizedType actual) || !actual.getRawType().equals(observed.getRawType())) return false;
        if (!Objects.equals(actual.getOwnerType(), observed.getOwnerType())) return false;
        var arguments = actual.getActualTypeArguments();
        var expected = observed.getActualTypeArguments();
        for (int i = 0; i < arguments.length; i++) {
            var argument = arguments[i];
            if (argument.equals(expected[i])) continue;
            if (expected[i] instanceof WildcardType wildcard
                    && Arrays.stream(wildcard.getUpperBounds()).allMatch(bound -> TypeToken.of(bound).isSupertypeOf(argument))
                    && Arrays.stream(wildcard.getLowerBounds()).allMatch(bound -> TypeToken.of(bound).isSubtypeOf(argument))) continue;
            if (expected[i] instanceof TypeVariable<?> variable && matchesBounds(argument, variable, resolving)) continue;
            if (expected[i] instanceof ParameterizedType nested && matchesParameterizedType(argument, nested, resolving)) continue;
            if (expected[i] instanceof GenericArrayType && matchesObservedType(argument, expected[i], resolving)) continue;
            return false;
        }
        return true;
    }

    private record VariableMatch(Type event, TypeVariable<?> variable) {}

    private static boolean matchesBounds(Type event, TypeVariable<?> variable, Set<VariableMatch> resolving) {
        // A bound can refer back to its own variable, for example T extends Comparable<T>.
        var match = new VariableMatch(event, variable);
        if (!resolving.add(match)) return true;
        try {
            return Arrays.stream(variable.getBounds()).allMatch(bound -> matchesObservedType(event, bound, resolving));
        } finally {
            resolving.remove(match);
        }
    }

    private <U extends T> Event<U> selection(Type subtype, Annotation[] additional) {
        var all = new java.util.ArrayList<>(qualifiers);
        all.addAll(Arrays.asList(additional));
        manager.validateQualifiers(all.toArray(Annotation[]::new));
        if (!TypeToken.of(type).isSupertypeOf(subtype) || GuiceCDIBeanManager.hasTypeVariable(subtype))
            throw new IllegalArgumentException("Invalid event subtype " + subtype);
        return new CdiEvent<>(manager, subtype, Set.copyOf(all), injectionPoint);
    }

    @Override public Event<T> select(Annotation... qualifiers) { return selection(type, qualifiers); }
    @Override public <U extends T> Event<U> select(Class<U> subtype, Annotation... qualifiers) { return selection(subtype, qualifiers); }
    @Override public <U extends T> Event<U> select(TypeLiteral<U> subtype, Annotation... qualifiers) { return selection(subtype.getType(), qualifiers); }

    @Override public <U extends T> CompletionStage<U> fireAsync(U event) {
        return notifyAsync(event, null);
    }

    @Override public <U extends T> CompletionStage<U> fireAsync(U event, NotificationOptions options) {
        return notifyAsync(event, Objects.requireNonNull(options).getExecutor());
    }

    private <U extends T> CompletionStage<U> notifyAsync(U event, Executor executor) {
        var selected = selectedQualifiers();
        return manager.observers().notifyAsync(event, metadata(event, selected), eventQualifiers(selected), executor);
    }
}
