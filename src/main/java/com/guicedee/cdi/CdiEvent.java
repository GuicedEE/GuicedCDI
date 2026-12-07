package com.guicedee.cdi;

import com.google.common.reflect.TypeToken;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.NotificationOptions;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.enterprise.util.TypeLiteral;
import java.lang.annotation.Annotation;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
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
        manager.observers().notifySync(event, metadata(event), eventQualifiers(qualifiers));
    }

    private CdiEventMetadata metadata(T event) {
        var runtime = eventType(type, Objects.requireNonNull(event).getClass());
        var fired = new LinkedHashSet<>(qualifiers);
        fired.add(Any.Literal.INSTANCE);
        return new CdiEventMetadata(runtime, fired, injectionPoint);
    }

    static Type eventType(Type selection, Class<?> eventClass) {
        Type runtime = TypeToken.of(selection).getSubtype(eventClass).getType();
        if (GuiceCDIBeanManager.hasTypeVariable(runtime)
                || runtime instanceof Class<?> raw && raw.getTypeParameters().length > 0)
            throw new IllegalArgumentException("Unresolvable event type " + runtime.getTypeName());
        return runtime;
    }

    static boolean matchesObservedType(Type event, Type observed) {
        var candidate = TypeToken.of(event).wrap();
        if (TypeToken.of(observed).wrap().isSupertypeOf(candidate)) return true;
        if (!(observed instanceof ParameterizedType parameterized)) return false;
        return candidate.getTypes().stream().anyMatch(view -> matchesParameterizedType(view.getType(), parameterized));
    }

    // CDI applies observer assignability recursively to nested type arguments with the same raw type.
    private static boolean matchesParameterizedType(Type event, ParameterizedType observed) {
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
            if (expected[i] instanceof ParameterizedType nested && matchesParameterizedType(argument, nested)) continue;
            return false;
        }
        return true;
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
        return manager.observers().notifyAsync(event, metadata(event), eventQualifiers(qualifiers), executor);
    }
}
