package com.guicedee.cdi;

import com.google.inject.TypeLiteral;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.spi.Annotated;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.InjectionPoint;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Set;

record CdiInjectionPoint(Bean<?> getBean, TypeLiteral<?> owner, AnnotatedElement site, Type getType,
                         Set<Annotation> getQualifiers) implements InjectionPoint {
    CdiInjectionPoint(Bean<?> bean, TypeLiteral<?> owner, AnnotatedElement site, Type type) {
        this(bean, owner, site, type, requiredQualifiers(site));
    }

    private static Set<Annotation> requiredQualifiers(AnnotatedElement site) {
        var qualifiers = CdiCallbackMethod.qualifiers(site);
        return qualifiers.isEmpty() ? Set.of(Default.Literal.INSTANCE) : qualifiers;
    }

    @Override public Member getMember() {
        return site instanceof Field field ? field : ((Parameter) site).getDeclaringExecutable();
    }

    @Override public Annotated getAnnotated() { return CdiAnnotated.injectionSite(owner, site, getType); }
    @Override public boolean isDelegate() { return false; }
    @Override public boolean isTransient() {
        return site instanceof Field field && Modifier.isTransient(field.getModifiers());
    }
}
