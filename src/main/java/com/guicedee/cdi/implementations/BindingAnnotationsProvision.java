// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.implementations;

import com.google.inject.BindingAnnotation;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.google.inject.gee.BindingAnnotationProvider;
import com.google.inject.internal.MoreTypes;
import com.google.inject.spi.Dependency;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.enterprise.event.Event;
import jakarta.inject.Qualifier;

import java.lang.annotation.Annotation;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Executable;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.Set;

/**
 * Supplies CDI qualifier annotations to Guice's binding annotation registry.
 */
public class BindingAnnotationsProvision implements BindingAnnotationProvider {
    private static final TypeLiteral<Event<?>> OPEN_EVENT = new TypeLiteral<>() {};

    /**
     * Returns the annotation types treated as binding annotations.
     *
     * @return The list of binding annotation marker types
     */
    @Override
    public List<Class<? extends Annotation>> getBindingAnnotations() {
        return List.of(Qualifier.class);
    }

    @Override
    public Annotation bindingAtInjectionPoint(TypeLiteral<?> owner, TypeLiteral<?> type, AnnotatedElement point,
            List<Annotation> qualifiers) {
        if (type.getRawType() != Event.class || qualifiers.stream()
                .anyMatch(qualifier -> !qualifier.annotationType().isAnnotationPresent(Qualifier.class))) return null;
        return eventSite(owner.getRawType(), point);
    }

    @Override
    public Key<?> keyAtInjectionPoint(TypeLiteral<?> owner, TypeLiteral<?> type, AnnotatedElement point,
            List<Annotation> qualifiers) {
        var binding = bindingAtInjectionPoint(owner, type, point, qualifiers);
        if (binding != null) return Key.get(eventBindingType(type), binding);
        if (!cdiPoint(point) || qualifiers.stream().anyMatch(a -> !a.annotationType().isAnnotationPresent(Qualifier.class)))
            return null;
        if (type.getType() instanceof TypeVariable<?>)
            throw new DefinitionException("A type variable cannot be an injection point: " + point);
        return qualifiers.size() > 1 || qualifiers(point).size() > 1 || !MoreTypes.isFullySpecified(type.getType())
                ? dependencyKey(owner, type, point) : null;
    }

    @Override
    public Annotation atInjectionPoint(Annotation qualifier, AnnotatedElement point) {
        if (qualifier instanceof Named named && named.value().isEmpty() && cdiPoint(point)) {
            if (point instanceof Field field) return NamedLiteral.of(field.getName());
            throw new DefinitionException("@Named requires a value at " + point);
        }
        return qualifier;
    }

    public static Set<Annotation> qualifiers(AnnotatedElement point) {
        var result = new LinkedHashSet<Annotation>();
        for (var annotation : point.getAnnotations()) {
            var type = annotation.annotationType();
            if (type.isAnnotationPresent(Qualifier.class)) result.add(annotation);
            for (var member : type.getDeclaredMethods()) {
                var component = member.getReturnType().getComponentType();
                if (!member.getName().equals("value") || component == null || !component.isAnnotationPresent(Qualifier.class))
                    continue;
                var repeatable = component.getAnnotation(Repeatable.class);
                if (repeatable != null && repeatable.value() == type)
                    Collections.addAll(result, point.getAnnotationsByType(component.asSubclass(Annotation.class)));
            }
        }
        return Set.copyOf(result);
    }

    private static boolean cdiPoint(AnnotatedElement point) {
        return point instanceof Field field ? field.isAnnotationPresent(Inject.class)
                : ((Parameter) point).getDeclaringExecutable().isAnnotationPresent(Inject.class);
    }

    @Override
    public Key<?> fallbackKeyAtInjectionPoint(Dependency<?> dependency) {
        var injection = dependency.getInjectionPoint();
        var owner = injection.getOwnerType();
        var member = injection.getMember();
        if (!(member instanceof AnnotatedElement element) || !element.isAnnotationPresent(Inject.class)) return null;
        var declared = injection.getDeclaringType();
        var index = dependency.getParameterIndex();
        var site = member instanceof Field field ? field : ((Executable) member).getParameters()[index];
        var type = member instanceof Field field ? declared.getFieldType(field) : declared.getParameterTypes(member).get(index);
        return dependencyKey(owner, type, site);
    }

    public static Key<?> dependencyKey(TypeLiteral<?> owner, TypeLiteral<?> type, AnnotatedElement point) {
        return Key.get(MoreTypes.isFullySpecified(type.getType()) ? type.getType() : type.getRawType(),
                new DependencySiteKey(site(owner.getRawType(), point)));
    }

    @BindingAnnotation
    @Retention(RetentionPolicy.RUNTIME)
    private @interface DependencySite {
        EventSite value();
    }

    private record DependencySiteKey(EventSite value) implements DependencySite {
        @Override public Class<? extends Annotation> annotationType() { return DependencySite.class; }
        @Override public boolean equals(Object other) { return other instanceof DependencySite site && value.equals(site.value()); }
        @Override public int hashCode() { return ((127 * "value".hashCode()) ^ value.hashCode()); }
    }

    @Override
    public boolean allowsNull(Key<?> key, AnnotatedElement point) {
        return key.getTypeLiteral().getRawType() == jakarta.enterprise.inject.spi.InjectionPoint.class
                && (key.getAnnotationType() == null || key.getAnnotationType() == jakarta.enterprise.inject.Default.class);
    }

    public static Key<Event<?>> eventKey(TypeLiteral<?> type, Class<?> owner, AnnotatedElement point) {
        return Key.get(eventBindingType(type), eventSite(owner, point));
    }

    @SuppressWarnings("unchecked")
    private static TypeLiteral<Event<?>> eventBindingType(TypeLiteral<?> type) {
        // Keep the resolved key when possible. An open declaration keeps its own site qualifier.
        return MoreTypes.isFullySpecified(type.getType()) ? (TypeLiteral<Event<?>>) type : OPEN_EVENT;
    }

    public static Annotation eventSite(Class<?> owner, AnnotatedElement point) { return site(owner, point); }

    private static EventSite site(Class<?> owner, AnnotatedElement point) {
        if (point instanceof Field field)
            return new EventSiteKey(owner, field.toString(), -1);
        var parameter = (Parameter) point;
        var executable = parameter.getDeclaringExecutable();
        int index = Arrays.asList(executable.getParameters()).indexOf(parameter);
        return new EventSiteKey(owner, executable.toString(), index);
    }

    @BindingAnnotation
    @Retention(RetentionPolicy.RUNTIME)
    private @interface EventSite {
        Class<?> owner();
        String member();
        int index();
    }

    private record EventSiteKey(Class<?> owner, String member, int index) implements EventSite {
        @Override public Class<? extends Annotation> annotationType() { return EventSite.class; }

        @Override public boolean equals(Object other) {
            return other instanceof EventSite site && owner.equals(site.owner())
                    && member.equals(site.member()) && index == site.index();
        }

        @Override public int hashCode() {
            return ((127 * "owner".hashCode()) ^ owner.hashCode())
                    + ((127 * "member".hashCode()) ^ member.hashCode())
                    + ((127 * "index".hashCode()) ^ index);
        }
    }
}
