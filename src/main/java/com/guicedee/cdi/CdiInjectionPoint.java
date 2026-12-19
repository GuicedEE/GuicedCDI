// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.TypeLiteral;
import com.google.inject.spi.Dependency;
import jakarta.enterprise.inject.spi.Annotated;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.InjectionPoint;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Array;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Set;

record CdiInjectionPoint(Bean<?> getBean, TypeLiteral<?> owner, AnnotatedElement site, Type getType,
                         Set<Annotation> getQualifiers, BceDeployment extensions) implements InjectionPoint {
    CdiInjectionPoint {
        getType = reflectionType(getType);
    }

    private static Type reflectionType(Type type) {
        if (type instanceof GenericArrayType array
                && reflectionType(array.getGenericComponentType()) instanceof Class<?> component)
            return Array.newInstance(component, 0).getClass();
        return type;
    }

    CdiInjectionPoint(Bean<?> bean, TypeLiteral<?> owner, AnnotatedElement site, Type type) {
        this(bean, owner, site, type, requiredQualifiers(site), BceDeployment.current());
    }

    static CdiInjectionPoint from(GuiceCDIBeanManagerAdapter manager, Dependency<?> dependency) {
        if (dependency == null || dependency.getInjectionPoint() == null) return null;
        return manager.withExtensions(() ->
                from(dependency, manager.managedBean(dependency.getInjectionPoint().getOwnerType().getRawType())));
    }

    static CdiInjectionPoint from(Dependency<?> dependency, Bean<?> bean) {
        var injection = dependency.getInjectionPoint();
        var owner = injection.getDeclaringType();
        var member = injection.getMember();
        var index = dependency.getParameterIndex();
        var site = member instanceof Field field ? field : ((Executable) member).getParameters()[index];
        var required = member instanceof Field field ? owner.getFieldType(field)
                : owner.getParameterTypes(member).get(index);
        return new CdiInjectionPoint(bean, owner, site, required.getType());
    }

    private static Set<Annotation> requiredQualifiers(AnnotatedElement site) {
        return CdiCallbackMethod.requiredQualifiers(site);
    }

    @Override public Member getMember() {
        return site instanceof Field field ? field : ((Parameter) site).getDeclaringExecutable();
    }

    @Override public Annotated getAnnotated() {
        Type declared;
        if (site instanceof Field field) declared = owner.getFieldType(field).getType();
        else {
            var parameter = (Parameter) site;
            var executable = parameter.getDeclaringExecutable();
            int index = java.util.List.of(executable.getParameters()).indexOf(parameter);
            declared = owner.getParameterTypes(executable).get(index).getType();
        }
        Type type = reflectionType(declared);
        return BceDeployment.using(extensions, () -> CdiAnnotated.injectionSite(owner, site, type));
    }
    @Override public boolean isDelegate() { return false; }
    @Override public boolean isTransient() {
        return site instanceof Field field && Modifier.isTransient(field.getModifiers());
    }
}
