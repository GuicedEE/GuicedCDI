// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.guicedee.cdi.implementations.BindingAnnotationsProvision;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.AmbiguousResolutionException;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.UnsatisfiedResolutionException;
import jakarta.inject.Inject;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Named;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.literal.NamedLiteral;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** A CDI method with one caller-supplied parameter. Guice supplies the remaining parameters. */
final class CdiCallbackMethod {
    final Class<?> owner;
    final Method method;
    final int position;
    final Type payloadType;
    final Set<Annotation> qualifiers;
    private final Key<?>[] arguments;
    private final List<TypeLiteral<?>> types;
    private final boolean observer;

    static CdiCallbackMethod find(Class<?> owner, Method method, Class<? extends Annotation> marker) {
        var parameters = method.getParameters();
        int position = -1;
        int marked = 0;
        for (int i = 0; i < parameters.length; i++) {
            for (var kind : java.util.List.of(Observes.class, ObservesAsync.class, Disposes.class))
                if (BceDeployment.has(parameters[i], kind)) marked++;
            if (BceDeployment.has(parameters[i], marker)) position = i;
        }
        if (position < 0) return null;
        if (marked != 1 || method.isAnnotationPresent(Produces.class) || method.isAnnotationPresent(Inject.class))
            throw new DefinitionException("Conflicting CDI callback annotations on " + method);
        return new CdiCallbackMethod(owner, method, position, marker != Disposes.class);
    }

    static boolean matchesQualifiers(Set<Annotation> qualifiers, Set<Annotation> required) {
        return required.stream().allMatch(q ->
                q instanceof Any || qualifiers.stream().anyMatch(a -> CdiAroundInvoke.equivalent(q, a)));
    }

    private CdiCallbackMethod(Class<?> owner, Method method, int position, boolean observer) {
        this.owner = owner;
        this.method = method;
        this.position = position;
        this.observer = observer;
        types = TypeLiteral.get(owner).getParameterTypes(method);
        var parameters = method.getParameters();
        payloadType = types.get(position).getType();
        qualifiers = qualifiers(parameters[position]);
        if (!method.trySetAccessible()) throw new DefinitionException("Inaccessible CDI callback " + method);
        arguments = new Key<?>[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            if (i == position) continue;
            BuiltinBindings.validateBeanMetadata(types.get(i), parameters[i], null, false);
            if (observer && types.get(i).getType() instanceof TypeVariable<?>)
                throw new DefinitionException("A type variable cannot be an observer injection point: " + parameters[i]);
            if (types.get(i).getRawType() == Event.class) {
                arguments[i] = BindingAnnotationsProvision.eventKey(types.get(i), owner, parameters[i]);
                continue;
            }
            if (observer && GuiceCDIBeanManager.hasTypeVariable(types.get(i).getType())) continue;
            var bindings = qualifiers(parameters[i]);
            if (bindings.stream().anyMatch(a -> a instanceof Named named && named.value().isEmpty()))
                throw new DefinitionException("@Named requires a value at " + parameters[i]);
            if (!observer && types.get(i).getRawType() == jakarta.enterprise.inject.spi.InjectionPoint.class
                    && (bindings.isEmpty() || bindings.equals(Set.of(Default.Literal.INSTANCE))))
                throw new DefinitionException("InjectionPoint metadata is unavailable in a disposer: " + method);
            if (bindings.size() > 1) continue; // Resolve compound qualifiers through CDI at invocation.
            arguments[i] = bindings.isEmpty() ? Key.get(types.get(i)) : Key.get(types.get(i), bindings.iterator().next());
        }
    }

    static Set<Annotation> qualifiers(AnnotatedElement site) {
        if (!BceDeployment.inUse()) return BindingAnnotationsProvision.qualifiers(site);
        var qualifiers = new LinkedHashSet<Annotation>();
        for (var annotation : BceDeployment.annotations(site)) {
            var type = annotation.annotationType();
            if (BceDeployment.has(type, jakarta.inject.Qualifier.class)) qualifiers.add(annotation);
            for (var member : type.getDeclaredMethods()) {
                var component = member.getReturnType().getComponentType();
                if (!member.getName().equals("value") || component == null
                        || !BceDeployment.has(component, jakarta.inject.Qualifier.class)) continue;
                var repeatable = component.getAnnotation(java.lang.annotation.Repeatable.class);
                if (repeatable != null && repeatable.value() == type)
                    java.util.Collections.addAll(qualifiers, (Annotation[]) BceAnnotations.value(member, annotation));
            }
        }
        return Set.copyOf(qualifiers);
    }

    static Set<Annotation> requiredQualifiers(AnnotatedElement site) {
        var qualifiers = qualifiers(site);
        if (qualifiers.isEmpty()) return Set.of(Default.Literal.INSTANCE);
        if (site instanceof Field field) {
            var annotation = BceDeployment.annotation(field, Named.class);
            if (annotation != null && annotation.value().isEmpty()) {
                var named = new LinkedHashSet<>(qualifiers);
                named.remove(annotation);
                named.add(NamedLiteral.of(field.getName()));
                return Set.copyOf(named);
            }
        }
        return qualifiers;
    }

    void validateObserverArguments(Injector injector) {
        var parameters = method.getParameters();
        for (int i = 0; i < arguments.length; i++) {
            if (i == position) continue;
            try {
                observerArgument(injector, i);
            } catch (UnsatisfiedResolutionException | AmbiguousResolutionException failure) {
                throw new DeploymentException("Cannot resolve observer injection point " + parameters[i] + " on " + method, failure);
            }
        }
    }

    void validateDisposerArguments(Injector injector) {
        for (int i = 0; i < arguments.length; i++) {
            if (i == position) continue;
            try {
                disposerArgument(injector, i);
            } catch (UnsatisfiedResolutionException | AmbiguousResolutionException | com.google.inject.ConfigurationException failure) {
                throw new DeploymentException("Cannot resolve disposer injection point " + method.getParameters()[i], failure);
            }
        }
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
        return (observer ? observerArgument(injector, index) : disposerArgument(injector, index)).get();
    }

    private Supplier<?> disposerArgument(Injector injector, int index) {
        var key = arguments[index];
        if (key != null && injector.getBindings().containsKey(key))
            return injector.getBinding(key).getProvider()::get;
        var manager = injector.getInstance(GuiceCDIBeanManagerAdapterImpl.class);
        var required = qualifiers(method.getParameters()[index]).toArray(Annotation[]::new);
        var type = types.get(index).getType();
        var bean = manager.resolve(manager.getBeans(type, required));
        if (bean == null) {
            if (key != null) return injector.getBinding(key).getProvider()::get;
            throw new UnsatisfiedResolutionException("No bean for " + method.getParameters()[index]);
        }
        return () -> manager.getReference(bean, type, manager.createCreationalContext(bean));
    }

    private Supplier<?> observerArgument(Injector injector, int index) {
        var literal = types.get(index);
        var key = arguments[index];
        // These providers retain the actual Event site or the injected Instance's dependent lifetime.
        if (key != null && (literal.getRawType() == Event.class || literal.getRawType() == Instance.class)) {
            var binding = injector.getExistingBinding(key);
            if (binding != null) return binding.getProvider()::get;
        }
        var manager = injector.getInstance(GuiceCDIBeanManagerAdapterImpl.class);
        var parameter = method.getParameters()[index];
        var required = qualifiers(parameter).toArray(Annotation[]::new);
        var type = literal.getType();
        var bean = manager.resolve(manager.getBeans(type, required));
        if (bean == null) throw new UnsatisfiedResolutionException("No bean for " + parameter);
        return () -> manager.getReference(bean, type, manager.createCreationalContext(bean));
    }
}
