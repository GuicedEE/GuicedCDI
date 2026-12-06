package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Provider;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.*;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.ObserverMethod;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.*;

/** Synchronous observers belonging to this injector's discovered bean archive. */
final class CdiObservers {
    private final List<ObserverMethod<Object>> methods;

    private CdiObservers(List<ObserverMethod<Object>> methods) { this.methods = List.copyOf(methods); }

    static void configure(Binder binder) {
        var declaring = Set.copyOf(Discovery.classesWithParameterAnnotation(Observes.class));
        var methods = new ArrayList<ObserverMethod<Object>>();
        if (!declaring.isEmpty()) {
            var injector = binder.getProvider(Injector.class);
            for (var owner : ManagedBean.discoverClasses()) {
                if (owner.isAnnotationPresent(Alternative.class) && !owner.isAnnotationPresent(Priority.class)) continue;
                for (Class<?> base = owner; base != null; base = base.getSuperclass()) {
                    if (!declaring.contains(base)) continue;
                    for (Method method : base.getDeclaredMethods()) {
                        if (method.isBridge() || method.isSynthetic() || !inherited(owner, method)) continue;
                        var call = CdiCallbackMethod.find(owner, method, Observes.class);
                        if (call == null) continue;
                        var observer = new Observer(call, injector);
                        if (observer.getReception() == Reception.IF_EXISTS && owner.isAnnotationPresent(Dependent.class))
                            throw new DefinitionException("Conditional observer on dependent bean " + owner.getName());
                        methods.add(observer);
                    }
                }
            }
        }
        methods.sort(Comparator.comparingInt(ObserverMethod::getPriority));
        binder.bind(CdiObservers.class).toInstance(new CdiObservers(methods));
    }

    private static boolean inherited(Class<?> owner, Method method) {
        Class<?> base = method.getDeclaringClass();
        if (owner == base) return true;
        int modifiers = method.getModifiers();
        if (Modifier.isPrivate(modifiers) || Modifier.isStatic(modifiers)) return false;
        for (var type = owner; type != base; type = type.getSuperclass()) {
            if (!Modifier.isPublic(modifiers) && !Modifier.isProtected(modifiers)
                    && !type.getPackage().equals(base.getPackage())) return false;
            try {
                type.getDeclaredMethod(method.getName(), method.getParameterTypes());
                return false;
            } catch (NoSuchMethodException inherited) { /* Check the next superclass. */ }
        }
        return true;
    }

    Set<ObserverMethod<? super Object>> resolve(Type eventType, Set<Annotation> qualifiers) {
        var matches = new LinkedHashSet<ObserverMethod<? super Object>>();
        for (var method : methods) {
            if (CdiCallbackMethod.matches(eventType, qualifiers, method.getObservedType(), method.getObservedQualifiers())) matches.add(method);
        }
        return Collections.unmodifiableSet(matches);
    }

    private record Observer(CdiCallbackMethod call, Provider<Injector> injector) implements ObserverMethod<Object> {
        private Observes annotation() { return call.method.getParameters()[call.position].getAnnotation(Observes.class); }
        @Override public Class<?> getBeanClass() { return call.owner; }
        @Override public jakarta.enterprise.inject.spi.Bean<?> getDeclaringBean() {
            return injector.get().getInstance(GuiceCDIBeanManagerAdapterImpl.class).declaringBean(call.owner);
        }
        @Override public Type getObservedType() { return call.payloadType; }
        @Override public Set<Annotation> getObservedQualifiers() { return call.qualifiers; }
        @Override public Reception getReception() { return annotation().notifyObserver(); }
        @Override public TransactionPhase getTransactionPhase() { return annotation().during(); }
        @Override public int getPriority() {
            var priority = call.method.getParameters()[call.position].getAnnotation(Priority.class);
            return priority == null ? DEFAULT_PRIORITY : priority.value();
        }
        @Override public void notify(Object event) {
            var active = injector.get();
            Object receiver = null;
            if (!Modifier.isStatic(call.method.getModifiers())) {
                var manager = active.getInstance(GuiceCDIBeanManagerAdapterImpl.class);
                var bean = getDeclaringBean();
                if (manager.isNormalScope(bean.getScope())) {
                    var context = manager.getContexts(bean.getScope()).stream().filter(c -> c.isActive()).findFirst();
                    if (context.isEmpty()) return;
                    receiver = context.get().get(bean);
                }
                if (getReception() == Reception.IF_EXISTS && receiver == null) return;
            }
            call.invoke(active, event, receiver, true);
        }
    }
}
