// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.inject.spi.InterceptionType;
import jakarta.enterprise.inject.spi.Interceptor;
import jakarta.interceptor.InvocationContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The CDI view of a priority-enabled interceptor registered with the Guice type listener. */
final class CdiInterceptorBean<T> extends ManagedBean<T> implements Interceptor<T> {
    private final CdiInterceptors.InterceptorType descriptor;

    CdiInterceptorBean(Class<T> type, CdiInterceptors.InterceptorType descriptor, GuiceCDIBeanManager manager) {
        super(type, manager);
        this.descriptor = descriptor;
    }

    @Override public Set<Annotation> getInterceptorBindings() { return Set.copyOf(descriptor.required()); }

    @Override public boolean intercepts(InterceptionType type) {
        return descriptor.callbacks().containsKey(CdiInterceptors.phase(type));
    }

    @Override public Object intercept(InterceptionType type, T instance, InvocationContext context) throws Exception {
        var methods = descriptor.callbacks().get(CdiInterceptors.phase(type));
        if (methods == null) throw new IllegalArgumentException("Unsupported interception type " + type);
        var callbacks = methods.stream().map(m -> new CdiInterceptors.Callback(instance, m)).toList();
        return new SuppliedContext(callbacks, type, context).proceed();
    }

    private static final class SuppliedContext extends CdiInterceptors.CallbackChain {
        private final InvocationContext invocation;

        SuppliedContext(List<CdiInterceptors.Callback> callbacks, InterceptionType type, InvocationContext invocation) {
            super(callbacks, List.of(), type == InterceptionType.AROUND_INVOKE);
            this.invocation = invocation;
        }

        @Override Object invokeTarget() throws Exception { return invocation.proceed(); }
        @Override public Object getTarget() { return invocation.getTarget(); }
        @Override public Object getTimer() { return invocation.getTimer(); }
        @Override public Method getMethod() { return invocation.getMethod(); }
        @Override public Constructor<?> getConstructor() { return invocation.getConstructor(); }
        @Override public Object[] getParameters() { return invocation.getParameters(); }
        @Override public void setParameters(Object[] parameters) { invocation.setParameters(parameters); }
        @Override public Map<String, Object> getContextData() { return invocation.getContextData(); }
        @Override public Set<Annotation> getInterceptorBindings() { return invocation.getInterceptorBindings(); }
    }
}
