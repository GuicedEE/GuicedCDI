package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Provider;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.utils.Discovery;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.*;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.EventContext;
import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.enterprise.inject.spi.ObserverMethod;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

/** Observers belonging to this injector's discovered bean archive. */
final class CdiObservers {
    private final List<Observer> methods;
    private final Provider<Injector> injector;
    private final ScopedValue<EventMetadata> metadata = ScopedValue.newInstance();

    private CdiObservers(List<Observer> methods, Provider<Injector> injector) {
        this.methods = List.copyOf(methods);
        this.injector = injector;
    }

    static void configure(Binder binder) {
        var declaring = new HashSet<>(Discovery.classesWithParameterAnnotation(Observes.class));
        declaring.addAll(Discovery.classesWithParameterAnnotation(ObservesAsync.class));
        var methods = new ArrayList<Observer>();
        var injector = binder.getProvider(Injector.class);
        if (!declaring.isEmpty()) {
            for (var owner : ManagedBean.discoverClasses()) {
                var stereotypes = ManagedBean.stereotypes(owner);
                if (ManagedBean.isAlternative(owner, stereotypes) && !owner.isAnnotationPresent(Priority.class)) continue;
                for (Class<?> base = owner; base != null; base = base.getSuperclass()) {
                    if (!declaring.contains(base)) continue;
                    for (Method method : base.getDeclaredMethods()) {
                        if (method.isBridge() || method.isSynthetic() || !inherited(owner, method)) continue;
                        var call = CdiCallbackMethod.find(owner, method, Observes.class);
                        if (call == null) call = CdiCallbackMethod.find(owner, method, ObservesAsync.class);
                        if (call == null) continue;
                        var observer = new Observer(call, injector);
                        if (observer.getReception() == Reception.IF_EXISTS && ManagedBean.scope(owner, stereotypes) == Dependent.class)
                            throw new DefinitionException("Conditional observer on dependent bean " + owner.getName());
                        methods.add(observer);
                    }
                }
            }
        }
        methods.sort(Comparator.comparingInt(ObserverMethod::getPriority));
        var observers = new CdiObservers(methods, injector);
        binder.bind(CdiObservers.class).toProvider(() -> {
            var active = injector.get();
            for (var observer : observers.methods) observer.call.validateObserverArguments(active);
            return observers;
        }).asEagerSingleton();
        binder.bind(EventMetadata.class).toProvider(observers::currentMetadata);
        binder.bind(EventMetadata.class).annotatedWith(Default.class).to(EventMetadata.class);
        binder.bind(EventMetadata.class).annotatedWith(Any.class).to(EventMetadata.class);
    }

    EventMetadata currentMetadata() {
        return metadata.orElseThrow(() -> new IllegalStateException("EventMetadata requires an observer notification"));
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
            if (method.matches(eventType, qualifiers)) matches.add(method);
        }
        return Collections.unmodifiableSet(matches);
    }

    void notifySync(Object event, EventMetadata current, Set<Annotation> qualifiers) {
        ScopedValue.where(metadata, current).run(() -> {
            for (var observer : methods) {
                if (!observer.isAsync() && observer.matches(current.getType(), qualifiers))
                    observer.notify(event, ObserverException::new);
            }
        });
    }

    <U> CompletableFuture<U> notifyAsync(U event, EventMetadata current, Set<Annotation> qualifiers, Executor executor) {
        var observers = methods.stream().filter(observer -> observer.isAsync() && observer.matches(current.getType(), qualifiers)).toList();
        if (observers.isEmpty()) return CompletableFuture.completedFuture(event);

        var loader = Thread.currentThread().getContextClassLoader();
        Supplier<U> notification = () -> {
            var active = injector.get();
            var context = ((ContextInternal) active.getInstance(Vertx.class).getOrCreateContext()).duplicate();
            var scope = active.getInstance(CallScoper.class);
            var thread = Thread.currentThread();
            var previousLoader = thread.getContextClassLoader();
            var previousContext = context.beginDispatch();
            try {
                thread.setContextClassLoader(loader);
                scope.enter();
                try {
                    ScopedValue.where(metadata, current).run(() -> notifyAsyncObservers(event, observers));
                    return event;
                } finally {
                    scope.exit();
                }
            } finally {
                context.endDispatch(previousContext);
                thread.setContextClassLoader(previousLoader);
            }
        };
        return executor == null ? CompletableFuture.supplyAsync(notification)
                : CompletableFuture.supplyAsync(notification, executor);
    }

    private static void notifyAsyncObservers(Object event, List<Observer> observers) {
        CompletionException failure = null;
        for (var observer : observers) {
            try {
                observer.notify(event, CheckedObserverFailure::new);
            } catch (RuntimeException | Error exception) {
                if (failure == null) failure = new CompletionException("Asynchronous CDI observer failed", null);
                failure.addSuppressed(exception instanceof CheckedObserverFailure ? exception.getCause() : exception);
            }
        }
        if (failure != null) throw failure;
    }

    private static final class CheckedObserverFailure extends RuntimeException {
        CheckedObserverFailure(Throwable cause) { super(cause); }
    }

    private record Observer(CdiCallbackMethod call, Provider<Injector> injector) implements ObserverMethod<Object> {
        private <A extends Annotation> A annotation(Class<A> type) {
            return call.method.getParameters()[call.position].getAnnotation(type);
        }
        private boolean matches(Type type, Set<Annotation> qualifiers) {
            return CdiEvent.matchesObservedType(type, getObservedType())
                    && CdiCallbackMethod.matchesQualifiers(qualifiers, getObservedQualifiers());
        }
        @Override public Class<?> getBeanClass() { return call.owner; }
        @Override public jakarta.enterprise.inject.spi.Bean<?> getDeclaringBean() {
            return injector.get().getInstance(GuiceCDIBeanManagerAdapterImpl.class).declaringBean(call.owner);
        }
        @Override public Type getObservedType() { return call.payloadType; }
        @Override public Set<Annotation> getObservedQualifiers() { return call.qualifiers; }
        @Override public boolean isAsync() { return annotation(ObservesAsync.class) != null; }
        @Override public Reception getReception() {
            return isAsync() ? annotation(ObservesAsync.class).notifyObserver() : annotation(Observes.class).notifyObserver();
        }
        @Override public TransactionPhase getTransactionPhase() {
            return isAsync() ? TransactionPhase.IN_PROGRESS : annotation(Observes.class).during();
        }
        @Override public int getPriority() {
            var priority = annotation(Priority.class);
            return priority == null ? DEFAULT_PRIORITY : priority.value();
        }
        @Override public void notify(Object event) {
            notify(event, new CdiEventMetadata(event.getClass(), Set.of(Any.Literal.INSTANCE), null));
        }
        @Override public void notify(EventContext<Object> context) {
            notify(context.getEvent(), context.getMetadata());
        }
        private void notify(Object event, EventMetadata current) {
            var observers = injector.get().getInstance(CdiObservers.class);
            ScopedValue.where(observers.metadata, current).run(() -> notify(event, ObserverException::new));
        }
        private void notify(Object event, Function<Throwable, ? extends RuntimeException> checkedFailure) {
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
            call.invoke(active, event, receiver, checkedFailure);
        }
    }
}
