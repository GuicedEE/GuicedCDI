package com.guicedee.cdi;

import com.google.common.reflect.TypeToken;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.NotificationOptions;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.util.TypeLiteral;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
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

    CdiEvent(GuiceCDIBeanManagerAdapter manager, Type type, Set<Annotation> qualifiers) {
        this.manager = manager;
        this.type = type;
        this.qualifiers = Set.copyOf(qualifiers);
    }

    static Set<Annotation> eventQualifiers(Set<Annotation> selected) {
        var effective = new LinkedHashSet<>(selected);
        if (effective.isEmpty()) effective.add(Default.Literal.INSTANCE);
        effective.add(Any.Literal.INSTANCE);
        return effective;
    }

    @Override public void fire(T event) {
        Objects.requireNonNull(event);
        Type runtime = eventType(type, event.getClass());
        manager.observers().notifySync(event, runtime, eventQualifiers(qualifiers));
    }

    static Type eventType(Type selection, Class<?> eventClass) {
        Type runtime = TypeToken.of(selection).getSubtype(eventClass).getType();
        if (GuiceCDIBeanManager.hasTypeVariable(runtime)
                || runtime instanceof Class<?> raw && raw.getTypeParameters().length > 0)
            throw new IllegalArgumentException("Unresolvable event type " + runtime.getTypeName());
        return runtime;
    }

    private <U extends T> Event<U> selection(Type subtype, Annotation[] additional) {
        var all = new java.util.ArrayList<>(qualifiers);
        all.addAll(Arrays.asList(additional));
        manager.validateQualifiers(all.toArray(Annotation[]::new));
        if (!TypeToken.of(type).isSupertypeOf(subtype) || GuiceCDIBeanManager.hasTypeVariable(subtype))
            throw new IllegalArgumentException("Invalid event subtype " + subtype);
        return new CdiEvent<>(manager, subtype, Set.copyOf(all));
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
        Objects.requireNonNull(event);
        Type runtime = eventType(type, event.getClass());
        return manager.observers().notifyAsync(event, runtime, eventQualifiers(qualifiers), executor);
    }
}
