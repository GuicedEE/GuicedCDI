package com.guicedee.cdi.implementations;

import com.google.inject.BindingAnnotation;
import com.google.inject.TypeLiteral;
import com.google.inject.gee.BindingAnnotationProvider;
import jakarta.enterprise.event.Event;
import jakarta.inject.Qualifier;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;

/**
 * Supplies CDI qualifier annotations to Guice's binding annotation registry.
 */
public class BindingAnnotationsProvision implements BindingAnnotationProvider {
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

    public static Annotation eventSite(Class<?> owner, AnnotatedElement point) {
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
