package com.guicedee.cdi;

import com.google.common.reflect.TypeToken;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.guicedee.cdi.implementations.BindingAnnotationsProvision;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.inject.Qualifier;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Function;

/** A CDI method with one caller-supplied parameter. Guice supplies the remaining parameters. */
final class CdiCallbackMethod {
    final Class<?> owner;
    final Method method;
    final int position;
    final Type payloadType;
    final Set<Annotation> qualifiers;
    private final Key<?>[] arguments;

    static CdiCallbackMethod find(Class<?> owner, Method method, Class<? extends Annotation> marker) {
        var parameters = method.getParameters();
        int position = -1;
        int marked = 0;
        for (int i = 0; i < parameters.length; i++) {
            for (var kind : java.util.List.of(Observes.class, ObservesAsync.class, Disposes.class))
                if (parameters[i].isAnnotationPresent(kind)) marked++;
            if (parameters[i].isAnnotationPresent(marker)) position = i;
        }
        if (position < 0) return null;
        if (marked != 1 || method.isAnnotationPresent(Produces.class) || method.isAnnotationPresent(Inject.class))
            throw new DefinitionException("Conflicting CDI callback annotations on " + method);
        return new CdiCallbackMethod(owner, method, position);
    }

    static boolean matches(Type type, Set<Annotation> qualifiers, Type requiredType, Set<Annotation> required) {
        return TypeToken.of(requiredType).wrap().isSupertypeOf(TypeToken.of(type).wrap()) && matchesQualifiers(qualifiers, required);
    }

    static boolean matchesQualifiers(Set<Annotation> qualifiers, Set<Annotation> required) {
        return required.stream().allMatch(q ->
                q instanceof Any || qualifiers.stream().anyMatch(a -> CdiAroundInvoke.equivalent(q, a)));
    }

    private CdiCallbackMethod(Class<?> owner, Method method, int position) {
        this.owner = owner;
        this.method = method;
        this.position = position;
        var types = TypeLiteral.get(owner).getParameterTypes(method);
        var parameters = method.getParameters();
        payloadType = types.get(position).getType();
        qualifiers = qualifiers(parameters[position]);
        if (!method.trySetAccessible()) throw new DefinitionException("Inaccessible CDI callback " + method);
        arguments = new Key<?>[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            if (i == position) continue;
            if (types.get(i).getRawType() == Event.class) {
                arguments[i] = Key.get(types.get(i), BindingAnnotationsProvision.eventSite(owner, parameters[i]));
                continue;
            }
            var bindings = qualifiers(parameters[i]);
            if (bindings.size() > 1) continue; // Resolve compound qualifiers through CDI at invocation.
            arguments[i] = bindings.isEmpty() ? Key.get(types.get(i)) : Key.get(types.get(i), bindings.iterator().next());
        }
    }

    static Set<Annotation> qualifiers(AnnotatedElement site) {
        var result = new LinkedHashSet<Annotation>();
        for (var annotation : site.getAnnotations())
            if (annotation.annotationType().isAnnotationPresent(Qualifier.class)) result.add(annotation);
        return Set.copyOf(result);
    }

    void invoke(Injector injector, Object payload, Object existingReceiver,
                Function<Throwable, ? extends RuntimeException> checkedFailure) {
        var lifecycle = injector.getInstance(CdiLifecycle.class);
        try (var call = lifecycle.invocation()) {
            Object receiver = existingReceiver;
            if (receiver == null && !Modifier.isStatic(method.getModifiers()))
                receiver = call.obtain(Key.get(owner), () -> ProducerMethods.receiver(injector, owner));
            Object[] values = new Object[arguments.length];
            for (int i = 0; i < values.length; i++) {
                int index = i;
                values[i] = i == position ? payload : call.obtain(arguments[index], () -> argument(injector, index));
            }
            invoke(receiver, values, checkedFailure);
        }
    }

    private void invoke(Object receiver, Object[] values, Function<Throwable, ? extends RuntimeException> checkedFailure) {
        try {
            method.invoke(receiver, values);
        } catch (InvocationTargetException failure) {
            var cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw checkedFailure.apply(cause);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Cannot invoke " + method, failure);
        }
    }

    private Object argument(Injector injector, int index) {
        var key = arguments[index];
        if (key != null && (injector.getExistingBinding(key) != null
                || key.getAnnotationType() == null && !Modifier.isAbstract(key.getTypeLiteral().getRawType().getModifiers())))
            return injector.getInstance(key);
        var manager = injector.getInstance(GuiceCDIBeanManagerAdapterImpl.class);
        var required = qualifiers(method.getParameters()[index]).toArray(Annotation[]::new);
        var type = TypeLiteral.get(owner).getParameterTypes(method).get(index).getType();
        var bean = manager.resolve(manager.getBeans(type, required));
        if (bean == null) {
            if (key != null) return injector.getInstance(key);
            throw new jakarta.enterprise.inject.UnsatisfiedResolutionException("No bean for " + method.getParameters()[index]);
        }
        return manager.getReference(bean, type, manager.createCreationalContext(bean));
    }
}
