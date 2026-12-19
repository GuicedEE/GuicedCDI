// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.common.collect.MapMaker;
import com.google.inject.internal.InternalFlags;
import com.google.inject.internal.aop.ClassBuilding;
import jakarta.enterprise.inject.UnproxyableResolutionException;
import jakarta.enterprise.inject.spi.DeploymentException;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.BitSet;
import java.util.Map;
import java.util.function.Supplier;

/** Client references dispatch virtually on the scoped target, including its Guice AOP callbacks. */
public final class CdiClientProxy {
    private static final Map<Object, Boolean> PROXIES = new MapMaker().weakKeys().makeMap();

    private CdiClientProxy() {}

    public static boolean isProxy(Object reference) {
        return reference != null && PROXIES.containsKey(reference);
    }

    static Object create(Class<?> type, Supplier<?> target) {
        if (type.isSealed()) throw unproxyable(type, "sealed type");
        Object proxy = type.isInterface()
                ? Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                        (self, method, args) -> invoke(self, method, args, target))
                : subclass(type, target);
        PROXIES.put(proxy, Boolean.TRUE);
        return proxy;
    }

    static void validateInjectionType(Class<?> type, AnnotatedElement point) {
        try {
            if (type.isSealed()) throw unproxyable(type, "sealed type");
            if (!type.isInterface()) proxyConstructor(type);
        } catch (UnproxyableResolutionException failure) {
            throw new DeploymentException("Unproxyable CDI injection point " + point, failure);
        }
    }

    private static Constructor<?> proxyConstructor(Class<?> type) {
        if (!InternalFlags.isBytecodeGenEnabled()) throw unproxyable(type, "Guice bytecode generation is disabled");
        if (Modifier.isFinal(type.getModifiers()) || type.isArray() || type.isPrimitive())
            throw unproxyable(type, "cannot subclass this type");
        Constructor<?> constructor;
        try {
            constructor = type.getDeclaredConstructor();
        } catch (NoSuchMethodException missing) {
            throw unproxyable(type, "no zero-argument constructor");
        }
        if (!ClassBuilding.canEnhance(constructor)) throw unproxyable(type, "inaccessible constructor");
        for (Class<?> owner = type; owner != Object.class; owner = owner.getSuperclass()) {
            for (Method method : owner.getDeclaredMethods()) {
                int modifiers = method.getModifiers();
                if (Modifier.isFinal(modifiers) && !Modifier.isPrivate(modifiers) && !Modifier.isStatic(modifiers))
                    throw unproxyable(type, "final method " + method);
            }
        }
        return constructor;
    }

    private static Object subclass(Class<?> type, Supplier<?> target) {
        var constructor = proxyConstructor(type);
        var builder = ClassBuilding.buildEnhancerBuilder(type);
        var methods = builder.getEnhanceableMethods();
        var selected = new BitSet(methods.length);
        for (int i = 0; i < methods.length; i++) {
            if (methods[i].getDeclaringClass() != Object.class || Modifier.isPublic(methods[i].getModifiers()))
                selected.set(i);
        }
        var enhancer = builder.buildEnhancer(selected);
        var handlers = new InvocationHandler[selected.cardinality()];
        int index = 0;
        for (int i = selected.nextSetBit(0); i >= 0; i = selected.nextSetBit(i + 1)) {
            Method method = methods[i];
            // An overridable call in the proxy's own constructor is still part of constructing the shell.
            var original = enhancer.apply(ClassBuilding.signature(method));
            handlers[index++] = (self, unused, args) -> isProxy(self)
                    ? invoke(self, method, args, target) : original.apply(self, args);
        }
        return enhancer.apply(ClassBuilding.signature(constructor)).apply(handlers, new Object[0]);
    }

    private static Object invoke(Object self, Method method, Object[] args, Supplier<?> target) throws Throwable {
        if (method.getName().equals("hashCode") && method.getParameterCount() == 0)
            return System.identityHashCode(self);
        if (method.getName().equals("equals") && method.getParameterCount() == 1 && method.getParameterTypes()[0] == Object.class)
            return self == args[0];
        Object receiver;
        try {
            receiver = target.get();
        } catch (com.google.inject.ProvisionException failure) {
            if (failure.getCause() instanceof jakarta.enterprise.inject.IllegalProductException product) throw product;
            throw failure;
        }
        if (!method.canAccess(receiver) && !method.trySetAccessible())
            throw new IllegalAccessException("Open " + method.getDeclaringClass().getPackageName() + " to com.guicedee.cdi for " + method);
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static UnproxyableResolutionException unproxyable(Class<?> type, String reason) {
        return new UnproxyableResolutionException("Cannot create a CDI client proxy for " + type.getName() + ": " + reason);
    }
}
