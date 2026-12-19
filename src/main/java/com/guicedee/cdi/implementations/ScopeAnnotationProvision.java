// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.implementations;

import com.google.inject.gee.ScopeAnnotationProvider;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.NormalScope;
import jakarta.inject.Scope;

import java.lang.annotation.Annotation;
import java.util.List;

/**
 * Registers Jakarta CDI scope meta-annotations with Guice's scope annotation checker.
 * This allows Guice to recognize {@code @jakarta.inject.Scope} and
 * {@code @jakarta.enterprise.context.NormalScope} as valid scope markers,
 * enabling {@code bindScope()} for annotations like {@code @Singleton}
 * and {@code @ApplicationScoped}.
 */
public class ScopeAnnotationProvision implements ScopeAnnotationProvider {
    @Override
    public boolean allowsAbstractType(Class<? extends Annotation> scope) {
        return scope == Dependent.class || scope.isAnnotationPresent(NormalScope.class);
    }

    @Override
    public boolean inheritsScope(Class<?> implementation, Class<? extends Annotation> scope) {
        if (!isCdiScope(scope)) return true;
        for (var type = implementation; type != null; type = type.getSuperclass()) {
            if (type.getDeclaredAnnotation(scope) != null) return true;
            for (var annotation : type.getDeclaredAnnotations()) {
                if (isCdiScope(annotation.annotationType())) return false;
            }
        }
        return true;
    }

    private static boolean isCdiScope(Class<? extends Annotation> type) {
        return type.isAnnotationPresent(Scope.class) || type.isAnnotationPresent(NormalScope.class);
    }

    /**
     * Returns the Jakarta CDI scope meta-annotation types.
     *
     * @return The list of scope annotation marker types
     */
    @Override
    public List<Class<? extends Annotation>> getScopeAnnotations() {
        return List.of(Scope.class, NormalScope.class);
    }
}
