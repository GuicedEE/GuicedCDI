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
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.Vetoed;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.inject.Inject;
import jakarta.inject.Qualifier;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/** Contributes the exact parameterized CDI built-in keys used by Guiced injection sites. */
final class BuiltinBindings {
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
                if (owner.getTypeParameters().length != 0)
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
                        bind(field, type.getFieldType(field));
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
            if ((field.getTypeDescriptorString().equals(Instance.class.descriptorString())
                    || field.getTypeDescriptorString().equals(Event.class.descriptorString())) &&
                    (field.hasAnnotation(Inject.class) || field.hasAnnotation(com.google.inject.Inject.class))) return true;
        for (var method : info.getDeclaredMethodAndConstructorInfo()) {
            var descriptor = method.getTypeDescriptorString();
            if (descriptor.contains(Instance.class.descriptorString()) || descriptor.contains(Event.class.descriptorString())) {
                for (var parameter : method.getParameterInfo())
                    if (isBuiltinName(parameter.getTypeDescriptor().toString())) return true;
            }
        }
        return false;
    }

    private static boolean isBuiltin(Class<?> type) {
        return type == Instance.class || type == Event.class;
    }

    private static boolean isBuiltinName(String name) {
        return name.equals(Instance.class.getName()) || name.equals(Event.class.getName());
    }

    private static boolean isCdiMethod(Method method) {
        return method.isAnnotationPresent(Produces.class) || Arrays.stream(method.getParameters())
                .anyMatch(p -> p.isAnnotationPresent(Disposes.class) || p.isAnnotationPresent(Observes.class)
                        || p.isAnnotationPresent(ObservesAsync.class));
    }

    private void registerParameters(TypeLiteral<?> owner, Executable executable) {
        var parameters = executable.getParameters();
        for (int i = 0; i < parameters.length; i++) {
            var parameter = parameters[i];
            if (isBuiltin(parameter.getType()) && !parameter.isAnnotationPresent(Disposes.class)
                    && !parameter.isAnnotationPresent(Observes.class) && !parameter.isAnnotationPresent(ObservesAsync.class))
                bind(parameter, owner.getParameterTypes(executable).get(i));
        }
    }

    private void bind(AnnotatedElement point, TypeLiteral<?> requested) {
        if (!(requested.getType() instanceof ParameterizedType parameterized))
            throw new DefinitionException("An injected " + requested.getRawType().getSimpleName()
                    + " requires a type argument at " + point);
        Type argument = parameterized.getActualTypeArguments()[0];
        // An open generic owner has no Guice key until a concrete subtype supplies its type arguments.
        if (GuiceCDIBeanManager.hasTypeVariable(argument)) return;
        var qualifiers = Arrays.stream(point.getAnnotations())
                .filter(a -> a.annotationType().isAnnotationPresent(Qualifier.class)).toList();
        if (requested.getRawType() == Event.class) {
            @SuppressWarnings("unchecked")
            var literal = (TypeLiteral<Event<?>>) requested;
            var key = qualifiers.size() > 1 ? Key.get(literal, BindingAnnotationsProvision.eventSite(point))
                    : key(literal, qualifiers);
            var selection = Set.copyOf(qualifiers);
            if (bound.add(key)) binder.bind(key).toProvider(() -> new CdiEvent<>(manager.get(), argument, selection));
        } else if (qualifiers.size() <= 1) {
            @SuppressWarnings("unchecked")
            var literal = (TypeLiteral<Instance<?>>) requested;
            var key = key(literal, qualifiers);
            Set<Annotation> required = qualifiers.isEmpty() ? Set.of(Default.Literal.INSTANCE) : Set.copyOf(qualifiers);
            if (bound.add(key)) binder.bind(key).toProvider(() -> CdiInstance.injected(manager.get(), argument, required, lifecycle.get()));
        }
    }

    private static <T> Key<T> key(TypeLiteral<T> literal, List<Annotation> qualifiers) {
        return qualifiers.isEmpty() ? Key.get(literal) : Key.get(literal, qualifiers.getFirst());
    }
}
