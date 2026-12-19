// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.event.ObserverException;
import jakarta.enterprise.event.Reception;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.IllegalProductException;
import jakarta.enterprise.inject.build.compatible.spi.*;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.EventContext;
import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.inject.Named;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Type;
import java.util.*;
import java.util.function.Function;

/** Contributions collected during synthesis, with Guice owning their contextual instances. */
final class BceSynthesis implements SyntheticComponents {
    private record Lookup(InjectionPoint point) {}
    private static final ScopedValue<Lookup> LOOKUP = ScopedValue.newInstance();

    static boolean syntheticLookup() { return LOOKUP.isBound(); }
    static InjectionPoint injectionPoint() { return LOOKUP.get().point(); }

    private final List<SyntheticBean<?>> beans = new ArrayList<>();
    private final List<SyntheticNotification<?>> observers = new ArrayList<>();
    Class<?> declaringExtension;

    @Override public <T> SyntheticBeanBuilder<T> addBean(Class<T> beanClass) {
        var bean = new SyntheticBean<>(beanClass, beans.size());
        beans.add(bean);
        return bean;
    }

    @Override public <T> SyntheticObserverBuilder<T> addObserver(Class<T> eventType) {
        return observer(eventType);
    }

    @Override public <T> SyntheticObserverBuilder<T> addObserver(jakarta.enterprise.lang.model.types.Type eventType) {
        return observer(BceModel.javaType(eventType));
    }

    private <T> SyntheticObserverBuilder<T> observer(Type eventType) {
        var observer = new SyntheticNotification<T>(declaringExtension, eventType);
        observers.add(observer);
        return observer;
    }

    List<Bean<?>> beans() { return List.copyOf(beans); }

    List<Bean<?>> bindBeans(Binder binder) {
        var provider = binder.getProvider(Injector.class);
        for (var bean : beans) bean.bind(binder, provider);
        return List.copyOf(beans);
    }

    List<CdiObservers.Notification> bindObservers(Provider<Injector> injector) {
        for (var observer : observers) observer.bind(injector);
        return List.copyOf(observers);
    }

    @BindingAnnotation
    @Retention(RetentionPolicy.RUNTIME)
    private @interface ComponentKey { int value(); }

    private record BeanId(int value) implements ComponentKey {
        @Override public Class<? extends Annotation> annotationType() { return ComponentKey.class; }
        @Override public boolean equals(Object other) { return other instanceof ComponentKey key && value == key.value(); }
        @Override public int hashCode() { return (127 * "value".hashCode()) ^ Integer.hashCode(value); }
    }

    private abstract static class Component implements Parameters {
        final Set<Annotation> qualifiers = new LinkedHashSet<>();
        final Map<String, Object> parameters = new LinkedHashMap<>();
        Provider<Injector> injector;

        void parameter(String name, Object value) {
            parameters.put(Objects.requireNonNull(name), BceAnnotations.copyArray(Objects.requireNonNull(value)));
        }
        @Override public <T> T get(String name, Class<T> type) { return get(name, type, null); }
        @Override @SuppressWarnings("unchecked")
        public <T> T get(String name, Class<T> type, T defaultValue) {
            var value = parameters.get(name);
            return value == null ? defaultValue : (T) BceAnnotations.copyArray(BceAnnotations.asJavaValue(value, type));
        }
    }

    static final class SyntheticBean<T> extends Component implements SyntheticBeanBuilder<T>, Bean<T> {
        private final Class<T> beanClass;
        final Key<T> key;
        private final Set<Type> types = new LinkedHashSet<>(Set.of(Object.class));
        private final Set<Class<? extends Annotation>> stereotypes = new LinkedHashSet<>();
        private Class<? extends Annotation> scope = Dependent.class;
        private Integer priority;
        private boolean alternative;
        private String name;
        private Class<? extends SyntheticBeanCreator<T>> creator;
        private Class<? extends SyntheticBeanDisposer<T>> disposer;

        SyntheticBean(Class<T> beanClass, int id) {
            this.beanClass = beanClass;
            key = Key.get(beanClass, new BeanId(id));
        }

        @Override public SyntheticBeanBuilder<T> type(Class<?> value) { types.add(value); return this; }
        @Override public SyntheticBeanBuilder<T> type(ClassInfo value) { return type(BceModel.javaClass(value)); }
        @Override public SyntheticBeanBuilder<T> type(jakarta.enterprise.lang.model.types.Type value) {
            types.add(BceModel.javaType(value));
            return this;
        }
        @Override public SyntheticBeanBuilder<T> qualifier(Class<? extends Annotation> value) {
            return qualifier(BceAnnotations.annotation(value));
        }
        @Override public SyntheticBeanBuilder<T> qualifier(AnnotationInfo value) { return qualifier(BceAnnotations.annotation(value)); }
        @Override public SyntheticBeanBuilder<T> qualifier(Annotation value) { qualifiers.add(value); return this; }
        @Override public SyntheticBeanBuilder<T> scope(Class<? extends Annotation> value) { scope = value; return this; }
        @Override public SyntheticBeanBuilder<T> alternative(boolean value) { alternative = value; return this; }
        @Override public SyntheticBeanBuilder<T> priority(int value) { priority = value; return this; }
        @Override public SyntheticBeanBuilder<T> name(String value) { name = value; return this; }
        @Override public SyntheticBeanBuilder<T> stereotype(Class<? extends Annotation> value) { stereotypes.add(value); return this; }
        @Override public SyntheticBeanBuilder<T> stereotype(ClassInfo value) {
            return stereotype(BceModel.javaClass(value).asSubclass(Annotation.class));
        }
        @Override public SyntheticBeanBuilder<T> createWith(Class<? extends SyntheticBeanCreator<T>> value) { creator = value; return this; }
        @Override public SyntheticBeanBuilder<T> disposeWith(Class<? extends SyntheticBeanDisposer<T>> value) { disposer = value; return this; }

        @Override public SyntheticBeanBuilder<T> withParam(String name, boolean value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, boolean[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, int value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, int[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, long value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, long[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, double value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, double[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, String value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, String[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, Enum<?> value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, Enum<?>[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, Class<?> value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, Class<?>[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, ClassInfo value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, ClassInfo[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, AnnotationInfo value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, AnnotationInfo[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, Annotation value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, Annotation[] value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, InvokerInfo value) { parameter(name, value); return this; }
        @Override public SyntheticBeanBuilder<T> withParam(String name, InvokerInfo[] value) { parameter(name, value); return this; }

        void bind(Binder binder, Provider<Injector> injector) {
            if (creator == null) throw new DefinitionException("No creation function for synthetic bean " + beanClass);
            this.injector = injector;
            if (name != null && qualifiers.stream().noneMatch(Named.class::isInstance))
                qualifiers.add(jakarta.enterprise.inject.literal.NamedLiteral.of(name));
            if (qualifiers.stream().allMatch(a -> a instanceof Any || a instanceof Named)) qualifiers.add(Default.Literal.INSTANCE);
            qualifiers.add(Any.Literal.INSTANCE);
            var binding = binder.bind(key).toProvider(this::produce);
            if (scope == ApplicationScoped.class || scope == RequestScoped.class || scope == jakarta.inject.Singleton.class)
                binding.in(scope);
        }

        private T produce() {
            var active = injector.get();
            var manager = active.getInstance(GuiceCDIBeanManagerAdapterImpl.class);
            var lifecycle = active.getInstance(CdiLifecycle.class);
            InjectionPoint site = scope == Dependent.class ? lifecycle.injectionPoint(manager, false) : null;
            if (scope == Dependent.class && site == null) site = new ProgrammaticPoint(this);
            var value = ScopedValue.where(LOOKUP, new Lookup(site)).call(() ->
                    active.getInstance(creator).create(manager.createInstance(), this));
            if (value == null && scope != Dependent.class)
                throw new IllegalProductException("Null product for synthetic bean " + beanClass);
            if (disposer != null && value != null) lifecycle.produced(key, value, item -> dispose(active, manager, value));
            return value;
        }

        private void dispose(Injector active, GuiceCDIBeanManagerAdapterImpl manager, T value) {
            var lifecycle = active.getInstance(CdiLifecycle.class);
            try (var call = lifecycle.invocation()) {
                call.obtain(null, () -> {
                    ScopedValue.where(LOOKUP, new Lookup(null)).run(() ->
                            active.getInstance(disposer).dispose(value, manager.createInstance(), this));
                    return null;
                });
            }
        }

        Integer priority() { return priority; }
        @Override public Class<?> getBeanClass() { return beanClass; }
        @Override public Set<Type> getTypes() { return Set.copyOf(types); }
        @Override public Set<Annotation> getQualifiers() { return Set.copyOf(qualifiers); }
        @Override public Class<? extends Annotation> getScope() { return scope; }
        @Override public String getName() { return name; }
        @Override public Set<Class<? extends Annotation>> getStereotypes() { return Set.copyOf(stereotypes); }
        @Override public boolean isAlternative() { return alternative; }
        @Override public Set<InjectionPoint> getInjectionPoints() { return Set.of(); }

        @Override public T create(CreationalContext<T> ctx) {
            var active = injector.get();
            var manager = active.getInstance(GuiceCDIBeanManager.class);
            var normal = manager.normalContext(scope);
            java.util.function.Supplier<T> factory = () -> normal == null ? active.getInstance(key) : normal.target(key);
            return ctx instanceof CdiCreationalContext<?> creation ? creation.create(this, factory, false) : factory.get();
        }

        @Override public void destroy(T instance, CreationalContext<T> ctx) {
            CdiLifecycle.destroyContextual(() -> {
                var manager = injector.get().getInstance(GuiceCDIBeanManager.class);
                var product = ctx instanceof CdiCreationalContext<?> owned ? owned.product(this, instance) : null;
                if (product == null) manager.destroyInstance(this, instance);
                else manager.lifecycle().destroy(product);
            }, ctx);
        }
    }

    private record ProgrammaticPoint(Bean<?> bean) implements InjectionPoint {
        @Override public Type getType() { return bean.getBeanClass(); }
        @Override public Set<Annotation> getQualifiers() { return Set.of(Default.Literal.INSTANCE); }
        @Override public Bean<?> getBean() { return null; }
        @Override public java.lang.reflect.Member getMember() { return null; }
        @Override public jakarta.enterprise.inject.spi.Annotated getAnnotated() { return null; }
        @Override public boolean isDelegate() { return false; }
        @Override public boolean isTransient() { return false; }
    }

    private static final class SyntheticNotification<T> extends Component
            implements SyntheticObserverBuilder<T>, CdiObservers.Notification {
        private Class<?> declaringClass;
        private final Type type;
        private int priority = DEFAULT_PRIORITY;
        private boolean async;
        private TransactionPhase transaction = TransactionPhase.IN_PROGRESS;
        private Class<? extends SyntheticObserver<T>> callback;

        SyntheticNotification(Class<?> declaringClass, Type type) {
            this.declaringClass = declaringClass;
            this.type = type;
        }

        @Override public SyntheticObserverBuilder<T> declaringClass(Class<?> value) { declaringClass = value; return this; }
        @Override public SyntheticObserverBuilder<T> declaringClass(ClassInfo value) { return declaringClass(BceModel.javaClass(value)); }
        @Override public SyntheticObserverBuilder<T> qualifier(Class<? extends Annotation> value) {
            return qualifier(BceAnnotations.annotation(value));
        }
        @Override public SyntheticObserverBuilder<T> qualifier(AnnotationInfo value) { return qualifier(BceAnnotations.annotation(value)); }
        @Override public SyntheticObserverBuilder<T> qualifier(Annotation value) { qualifiers.add(value); return this; }
        @Override public SyntheticObserverBuilder<T> priority(int value) { priority = value; return this; }
        @Override public SyntheticObserverBuilder<T> async(boolean value) { async = value; return this; }
        @Override public SyntheticObserverBuilder<T> transactionPhase(TransactionPhase value) { transaction = value; return this; }
        @Override public SyntheticObserverBuilder<T> observeWith(Class<? extends SyntheticObserver<T>> value) { callback = value; return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, boolean value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, boolean[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, int value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, int[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, long value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, long[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, double value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, double[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, String value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, String[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, Enum<?> value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, Enum<?>[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, Class<?> value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, Class<?>[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, ClassInfo value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, ClassInfo[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, AnnotationInfo value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, AnnotationInfo[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, Annotation value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, Annotation[] value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, InvokerInfo value) { parameter(name, value); return this; }
        @Override public SyntheticObserverBuilder<T> withParam(String name, InvokerInfo[] value) { parameter(name, value); return this; }

        void bind(Provider<Injector> provider) {
            if (callback == null) throw new DefinitionException("No notification function for synthetic observer of " + type);
            injector = provider;
        }
        @Override public Class<?> getBeanClass() { return declaringClass; }
        @Override public Type getObservedType() { return type; }
        @Override public Set<Annotation> getObservedQualifiers() { return Set.copyOf(qualifiers); }
        @Override public Reception getReception() { return Reception.ALWAYS; }
        @Override public TransactionPhase getTransactionPhase() { return transaction; }
        @Override public int getPriority() { return priority; }
        @Override public boolean isAsync() { return async; }
        @Override public void notify(Object event) {
            notify(event, new CdiEventMetadata(event.getClass(), Set.of(Any.Literal.INSTANCE), null), ObserverException::new);
        }
        @Override public void notify(EventContext<Object> context) {
            notify(context.getEvent(), context.getMetadata(), ObserverException::new);
        }

        @Override @SuppressWarnings("unchecked") // Observer resolution checked the event type.
        public void notify(Object event, EventMetadata metadata, Function<Throwable, ? extends RuntimeException> checkedFailure) {
            var active = injector.get();
            var context = new EventContext<T>() {
                @Override public T getEvent() { return (T) event; }
                @Override public EventMetadata getMetadata() { return metadata; }
            };
            try (var call = active.getInstance(CdiLifecycle.class).invocation()) {
                var observer = call.obtain(Key.get(callback), () -> active.getInstance(callback));
                observer.observe(context, this);
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception failure) {
                throw checkedFailure.apply(failure);
            }
        }
    }
}
