// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.TypeLiteral;
import com.guicedee.client.utils.Discovery;
import com.guicedee.client.utils.ClassLoading;
import com.guicedee.cdi.implementations.BindingAnnotationsProvision;
import io.github.classgraph.ClassInfo;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Intercepted;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.Vetoed;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.inject.Inject;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/** Contributes the exact parameterized CDI built-in keys used by Guiced injection sites. */
final class BuiltinBindings {
    static void validateBeanMetadata(TypeLiteral<?> type, AnnotatedElement point, Type declaringType,
                                     boolean interceptor) {
        var raw = type.getRawType();
        var interceptorMetadata = raw == jakarta.enterprise.inject.spi.Interceptor.class;
        if (raw != jakarta.enterprise.inject.spi.Bean.class && !interceptorMetadata) return;
        var qualifiers = CdiCallbackMethod.requiredQualifiers(point);
        boolean defaultMetadata = qualifiers.equals(Set.of(Default.Literal.INSTANCE));
        boolean interceptedMetadata = !interceptorMetadata && qualifiers.size() == 1
                && qualifiers.iterator().next().annotationType() == Intercepted.class;
        if (!defaultMetadata && !interceptedMetadata) return;
        if ((!interceptor && (interceptorMetadata || interceptedMetadata)) || declaringType == null
                || !(type.getType() instanceof ParameterizedType parameterized))
            throw new DefinitionException("Illegal CDI bean metadata injection point: " + point);
        var argument = parameterized.getActualTypeArguments()[0];
        if (interceptedMetadata && argument instanceof java.lang.reflect.WildcardType wildcard
                && wildcard.getLowerBounds().length == 0 && Arrays.equals(wildcard.getUpperBounds(), new Type[]{Object.class}))
            return;
        if (!interceptedMetadata && argument.equals(declaringType)) return;
        throw new DefinitionException("Invalid CDI bean metadata type " + type + " at " + point);
    }

    private final Binder binder;
    private final Provider<GuiceCDIBeanManagerAdapterImpl> manager;
    private final Provider<CdiLifecycle> lifecycle;
    private final Set<Key<?>> bound = new HashSet<>();

    BuiltinBindings(Binder binder) {
        this.binder = binder;
        lifecycle = binder.getProvider(CdiLifecycle.class);
        manager = binder.getProvider(GuiceCDIBeanManagerAdapterImpl.class);
    }

    void configure() {
        var owners = new LinkedHashSet<>(Discovery.registeredClasses());
        var scan = Discovery.scanResult();
        if (scan != null) {
            for (ClassInfo info : scan.getAllClasses()) {
                if (!declaresBuiltinPoint(info)) continue;
                var owner = ClassLoading.loadClass(info);
                owners.add(owner);
                for (var subtype : info.getAllSubclasses()) owners.add(ClassLoading.loadClass(subtype));
            }
        }
        for (Class<?> owner : owners) {
            if (owner.isAnnotationPresent(Vetoed.class) || owner.getPackage().isAnnotationPresent(Vetoed.class)) continue;
            TypeLiteral<?> type = TypeLiteral.get(owner);
            for (Constructor<?> constructor : owner.getDeclaredConstructors())
                if (injectable(constructor)) registerParameters(type, constructor);
            for (Class<?> declaring = owner; declaring != null && declaring != Object.class; declaring = declaring.getSuperclass()) {
                for (Field field : declaring.getDeclaredFields()) {
                    if (isBuiltin(field.getType()) && injectable(field))
                        bind(type, field, type.getFieldType(field), false);
                }
                for (Method method : declaring.getDeclaredMethods()) {
                    if (injectable(method) || isCdiMethod(method))
                        registerParameters(type, method);
                }
            }
        }
    }

    private static boolean injectable(AnnotatedElement point) {
        return point.isAnnotationPresent(Inject.class) || point.isAnnotationPresent(com.google.inject.Inject.class);
    }

    // Inspect metadata before loading a class. A deployment may include optional client-only classes.
    private static boolean declaresBuiltinPoint(ClassInfo info) {
        for (var field : info.getDeclaredFieldInfo())
            if (builtinDescriptor(field.getTypeDescriptorString()) &&
                    (field.hasAnnotation(Inject.class) || field.hasAnnotation(com.google.inject.Inject.class))) return true;
        for (var method : info.getDeclaredMethodAndConstructorInfo()) {
            var descriptor = method.getTypeDescriptorString();
            if (builtinDescriptor(descriptor)) {
                for (var parameter : method.getParameterInfo())
                    if (isBuiltinName(parameter.getTypeDescriptor().toString())) return true;
            }
        }
        return false;
    }

    private static boolean builtinDescriptor(String descriptor) {
        return descriptor.contains(Instance.class.descriptorString()) || descriptor.contains(Event.class.descriptorString())
                || descriptor.contains(EventMetadata.class.descriptorString());
    }

    private static boolean isBuiltin(Class<?> type) {
        return type == Instance.class || type == Event.class || type == EventMetadata.class;
    }

    private static boolean isBuiltinName(String name) {
        return name.equals(Instance.class.getName()) || name.equals(Event.class.getName()) || name.equals(EventMetadata.class.getName());
    }

    private static boolean isCdiMethod(Method method) {
        return method.isAnnotationPresent(Produces.class) || Arrays.stream(method.getParameters())
                .anyMatch(p -> p.isAnnotationPresent(Disposes.class) || p.isAnnotationPresent(Observes.class)
                        || p.isAnnotationPresent(ObservesAsync.class));
    }

    private void registerParameters(TypeLiteral<?> owner, Executable executable) {
        var parameters = executable.getParameters();
        boolean observer = executable instanceof Method method && !injectable(method) && !method.isAnnotationPresent(Produces.class)
                && Arrays.stream(parameters).anyMatch(p -> p.isAnnotationPresent(Observes.class) || p.isAnnotationPresent(ObservesAsync.class));
        for (int i = 0; i < parameters.length; i++) {
            var parameter = parameters[i];
            if (isBuiltin(parameter.getType()) && !parameter.isAnnotationPresent(Disposes.class)
                    && !parameter.isAnnotationPresent(Observes.class) && !parameter.isAnnotationPresent(ObservesAsync.class))
                bind(owner, parameter, owner.getParameterTypes(executable).get(i), observer);
        }
    }

    private void bind(TypeLiteral<?> owner, AnnotatedElement point, TypeLiteral<?> requested, boolean observer) {
        var qualifiers = List.copyOf(CdiCallbackMethod.qualifiers(point));
        if (requested.getRawType() == EventMetadata.class) {
            if (!observer && (qualifiers.isEmpty() || qualifiers.size() == 1 && qualifiers.getFirst() instanceof Default))
                throw new DefinitionException("EventMetadata may only be injected into an observer method: " + point);
            return;
        }
        if (!(requested.getType() instanceof ParameterizedType parameterized))
            throw new DefinitionException("An injected " + requested.getRawType().getSimpleName()
                    + " requires a type argument at " + point);
        Type argument = parameterized.getActualTypeArguments()[0];
        boolean open = GuiceCDIBeanManager.hasTypeVariable(argument);
        if (requested.getRawType() == Event.class) {
            var key = BindingAnnotationsProvision.eventKey(requested, owner.getRawType(), point);
            var selection = Set.copyOf(qualifiers);
            if (bound.add(key)) binder.bind(key).toProvider(() -> {
                var container = manager.get();
                var site = container.withExtensions(() ->
                        new CdiInjectionPoint(container.managedBean(owner.getRawType()), owner, point, requested.getType()));
                return new CdiEvent<>(container, argument, selection, site);
            });
            if (!open && qualifiers.size() <= 1) {
                var lookup = key(key.getTypeLiteral(), qualifiers);
                if (bound.add(lookup)) binder.bind(lookup).toProvider(() -> new CdiEvent<>(manager.get(), argument, selection));
            }
        } else if (!open) {
            @SuppressWarnings("unchecked") // The selected key keeps the Instance<T> type.
            var key = qualifiers.size() > 1 || BceDeployment.changed(point)
                    ? (Key<Instance<?>>) BindingAnnotationsProvision.dependencyKey(owner, requested, point)
                    : key((TypeLiteral<Instance<?>>) requested, qualifiers);
            Set<Annotation> required = qualifiers.isEmpty() ? Set.of(Default.Literal.INSTANCE) : Set.copyOf(qualifiers);
            if (bound.add(key)) binder.bind(key).toProvider(() -> CdiInstance.injected(manager.get(), argument, required, lifecycle.get(),
                    CdiInjectionPoint.from(manager.get(), lifecycle.get().currentDependency())));
        }
    }

    private static <T> Key<T> key(TypeLiteral<T> literal, List<Annotation> qualifiers) {
        return qualifiers.isEmpty() ? Key.get(literal) : Key.get(literal, qualifiers.getFirst());
    }
}
