// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.matcher.Matchers;
import jakarta.enterprise.util.Nonbinding;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import org.aopalliance.intercept.MethodInvocation;

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Explicit Guice module registration for a Jakarta business-method interceptor. */
public final class CdiAroundInvoke {
    private CdiAroundInvoke() {}

    /**
     * Enables a directly declared around-invoke callback for one concrete bean type.
     * Direct class and method bindings are matched, with method bindings taking precedence.
     * The interceptor instance is supplied by its Guice binding.
     * @param binder active application binder
     * @param bean concrete bean to intercept
     * @param interceptor annotated interceptor class
     */
    public static void bind(Binder binder, Class<?> bean, Class<?> interceptor) {
        var bindings = Arrays.stream(interceptor.getAnnotations())
                .filter(annotation -> annotation.annotationType().isAnnotationPresent(InterceptorBinding.class))
                .toList();
        var callbacks = Arrays.stream(interceptor.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(AroundInvoke.class)).toList();
        if (!interceptor.isAnnotationPresent(Interceptor.class) || bindings.isEmpty() || callbacks.size() != 1) {
            throw new IllegalArgumentException("Expected a bound @Interceptor with one @AroundInvoke method on " + interceptor);
        }
        Method callback = callbacks.getFirst();
        if (!Arrays.equals(callback.getParameterTypes(), new Class<?>[]{InvocationContext.class})
                || callback.getReturnType() != Object.class || Modifier.isStatic(callback.getModifiers())
                || !callback.trySetAccessible()) {
            throw new IllegalArgumentException("Invalid or inaccessible @AroundInvoke method " + callback);
        }
        var provider = binder.getProvider(interceptor);
        binder.bindInterceptor(Matchers.only(bean), method -> method.getDeclaringClass() != Object.class
                        && bindings.stream().allMatch(binding -> matches(binding, bean, method)),
                invocation -> {
                    var context = new Context(invocation, bean);
                    try {
                        return callback.invoke(provider.get(), context);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static boolean matches(Annotation required, Class<?> bean, Method method) {
        var type = required.annotationType();
        Annotation actual = method.getAnnotation(type);
        if (actual == null) actual = bean.getAnnotation(type);
        return equivalent(required, actual);
    }

    static boolean equivalent(Annotation required, Annotation actual) {
        var type = required.annotationType();
        if (actual == null || type != actual.annotationType()) return false;
        for (Method member : type.getDeclaredMethods()) {
            if (BceDeployment.has(member, Nonbinding.class)) continue;
            try {
                if (!member.canAccess(required)) member.setAccessible(true);
                if (!Objects.deepEquals(member.invoke(required), member.invoke(actual))) return false;
            } catch (ReflectiveOperationException failure) {
                throw new IllegalArgumentException("Cannot read interceptor binding " + member, failure);
            }
        }
        return true;
    }

    static void replaceParameters(Executable member, Object[] arguments, Object[] parameters) {
        Class<?>[] types = member.getParameterTypes();
        if (parameters == null || parameters.length != types.length) {
            throw new IllegalArgumentException("Wrong parameter count for " + member);
        }
        for (int index = 0; index < types.length; index++) {
            Class<?> type = types[index];
            Class<?> boxed = type.isPrimitive() ? MethodType.methodType(type).wrap().returnType() : type;
            if (parameters[index] == null ? type.isPrimitive() : !boxed.isInstance(parameters[index])) {
                throw new IllegalArgumentException("Invalid parameter " + index + " for " + member);
            }
        }
        System.arraycopy(parameters, 0, arguments, 0, parameters.length);
    }

    private static final class Context implements InvocationContext {
        private final MethodInvocation invocation;
        private final Class<?> bean;
        private final Map<String, Object> data = new HashMap<>();

        Context(MethodInvocation invocation, Class<?> bean) {
            this.invocation = invocation;
            this.bean = bean;
        }

        @Override public Object getTarget() { return invocation.getThis(); }
        @Override public Method getMethod() { return invocation.getMethod(); }
        @Override public Constructor<?> getConstructor() { return null; }
        @Override public Object getTimer() { return null; }
        @Override public Map<String, Object> getContextData() { return data; }
        @Override public Object[] getParameters() { return invocation.getArguments().clone(); }

        @Override
        public Set<Annotation> getInterceptorBindings() {
            var bindings = new LinkedHashSet<Annotation>();
            for (Annotation annotation : bean.getAnnotations()) {
                if (annotation.annotationType().isAnnotationPresent(InterceptorBinding.class)
                        && !getMethod().isAnnotationPresent(annotation.annotationType())) bindings.add(annotation);
            }
            for (Annotation annotation : getMethod().getAnnotations()) {
                if (annotation.annotationType().isAnnotationPresent(InterceptorBinding.class)) bindings.add(annotation);
            }
            return Set.copyOf(bindings);
        }

        @Override
        public void setParameters(Object[] parameters) {
            replaceParameters(getMethod(), invocation.getArguments(), parameters);
        }

        @Override
        public Object proceed() throws Exception {
            try {
                return invocation.proceed();
            } catch (Exception | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }
    }
}
