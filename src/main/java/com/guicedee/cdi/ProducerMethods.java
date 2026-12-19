// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.common.base.Suppliers;
import com.google.common.reflect.TypeToken;
import com.google.inject.Binder;
import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.Scopes;
import com.google.inject.TypeLiteral;
import com.google.inject.gee.InjectionPoint;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.*;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.inject.Named;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.*;
import java.util.*;

/** Contributes CDI producers to the same injector that owns their declaring beans. */
final class ProducerMethods {
    private final Set<Bean<?>> beans;

    private ProducerMethods(Set<Bean<?>> beans) { this.beans = Set.copyOf(beans); }

    Set<Bean<?>> beans() { return beans; }

    @BindingAnnotation
    @Retention(RetentionPolicy.RUNTIME)
    private @interface ProducerId { Class<?> owner(); String member(); }

    private record ProducerKey(Class<?> owner, String member) implements ProducerId {
        @Override public Class<? extends Annotation> annotationType() { return ProducerId.class; }
        @Override public boolean equals(Object other) {
            return other instanceof ProducerId id && owner == id.owner() && member.equals(id.member());
        }
        @Override public int hashCode() {
            return ((127 * "owner".hashCode()) ^ owner.hashCode()) + ((127 * "member".hashCode()) ^ member.hashCode());
        }
    }

    private record Producer(Member member) {
        AccessibleObject site() { return (AccessibleObject) member; }
        Type type() {
            return member instanceof Field field ? field.getGenericType() : ((Method) member).getGenericReturnType();
        }
        boolean alternative() {
            return ManagedBean.isAlternative(site(), ManagedBean.stereotypes(site()))
                    || ManagedBean.isAlternative(member.getDeclaringClass(), ManagedBean.stereotypes(member.getDeclaringClass()));
        }
        Priority priority() {
            var priority = ManagedBean.priority(site(), ManagedBean.stereotypes(site()));
            var owner = member.getDeclaringClass();
            return priority == null ? ManagedBean.priority(owner, ManagedBean.stereotypes(owner)) : priority;
        }
    }

    static Set<Bean<?>> configure(Binder binder) {
        var owners = new LinkedHashSet<>(Discovery.classesWithMethodAnnotation(Produces.class));
        owners.addAll(Discovery.classesWithFieldAnnotation(Produces.class));
        var managed = ManagedBean.discoverClasses();
        var disposers = new LinkedHashMap<Class<?>, List<CdiCallbackMethod>>();
        for (var owner : Discovery.classesWithParameterAnnotation(Disposes.class)) {
            if (!managed.contains(owner)) continue;
            for (var method : owner.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) continue;
                var disposer = CdiCallbackMethod.find(owner, method, Disposes.class);
                if (disposer != null) disposers.computeIfAbsent(owner, unused -> new ArrayList<>()).add(disposer);
            }
        }
        var producers = new LinkedHashMap<Key<?>, List<ProducerBean<?>>>();
        var beans = new LinkedHashSet<Bean<?>>();
        var unmatched = new LinkedHashSet<CdiCallbackMethod>();
        disposers.values().forEach(unmatched::addAll);
        var injector = binder.getProvider(Injector.class);
        for (var owner : owners) {
            if (!managed.contains(owner)) continue;
            for (var method : owner.getDeclaredMethods()) {
                if (method.isAnnotationPresent(Produces.class) && !method.isBridge() && !method.isSynthetic())
                    collect(binder, injector, new Producer(method), disposers, unmatched, producers, beans);
            }
            for (var field : owner.getDeclaredFields()) {
                if (field.isAnnotationPresent(Produces.class))
                    collect(binder, injector, new Producer(field), disposers, unmatched, producers, beans);
            }
        }
        if (!unmatched.isEmpty())
            throw new DefinitionException("No matching producer for disposer " + unmatched.getFirst().method);
        producers.forEach((key, candidates) -> bindAlias(binder, key, candidates));
        var registry = new ProducerMethods(beans);
        binder.bind(ProducerMethods.class).toInstance(registry);
        return registry.beans();
    }

    private static void collect(Binder binder, Provider<Injector> injector, Producer producer,
                                Map<Class<?>, List<CdiCallbackMethod>> disposers, Set<CdiCallbackMethod> unmatched,
                                Map<Key<?>, List<ProducerBean<?>>> producers, Set<Bean<?>> beans) {
        var type = producer.type();
        if (type == void.class || !GuiceCDIBeanManagerAdapter.legalBeanType(type))
            throw new DefinitionException("Illegal CDI producer type " + type + " on " + producer.member);
        if (producer.member instanceof Field field && field.isAnnotationPresent(jakarta.inject.Inject.class))
            throw new DefinitionException("A producer field cannot be an injected field: " + field);
        Class<?> raw = TypeToken.of(type).getRawType();
        boolean open = GuiceCDIBeanManager.hasTypeVariable(type);
        Type transport = open ? raw : type;
        var qualifiers = new LinkedHashSet<>(CdiCallbackMethod.qualifiers(producer.site()));
        var named = producer.site().getAnnotation(Named.class);
        var stereotypes = ManagedBean.stereotypes(producer.site());
        String defaultName = producer.member instanceof Field ? producer.member.getName()
                : propertyName((Method) producer.member);
        String name = stereotypes.stream().anyMatch(s -> s.isAnnotationPresent(Named.class)) ? defaultName : null;
        if (named != null) {
            name = named.value().isEmpty() ? defaultName : named.value();
            qualifiers.remove(named);
            qualifiers.add(NamedLiteral.of(name));
        }
        if (qualifiers.stream().allMatch(q -> q instanceof Named || q instanceof Any)) qualifiers.add(Default.Literal.INSTANCE);
        qualifiers.add(Any.Literal.INSTANCE);
        var scope = ManagedBean.scope(producer.site(), stereotypes);
        if (open && scope != Dependent.class)
            throw new DefinitionException("A producer with type variables must be dependent: " + producer.member);
        var types = ManagedBean.typeClosure(type, producer.site());
        var matches = disposers.getOrDefault(producer.member.getDeclaringClass(), List.of()).stream()
                .filter(disposer -> GuiceCDIBeanManagerAdapter.matchesBean(types, qualifiers, disposer.payloadType,
                        disposer.qualifiers.isEmpty() ? Set.of(Default.Literal.INSTANCE) : disposer.qualifiers))
                .toList();
        if (matches.size() > 1) throw new DefinitionException("Multiple disposers for " + producer.member);
        var disposer = matches.isEmpty() ? null : matches.getFirst();
        unmatched.remove(disposer);

        if (producer.member instanceof Method method) {
            var parameters = method.getParameters();
            var parameterTypes = TypeLiteral.get(method.getDeclaringClass()).getParameterTypes(method);
            for (int i = 0; i < parameters.length; i++)
                BuiltinBindings.validateBeanMetadata(parameterTypes.get(i), parameters[i], type, false);
        }
        if (producer.alternative() && producer.priority() == null) return;
        var key = Key.get(transport, new ProducerKey(producer.member.getDeclaringClass(), producer.member.toString()));
        var bean = bind(binder, injector, key, producer, disposer, types, qualifiers, name, scope, stereotypes);
        beans.add(bean);

        var bindings = qualifiers.stream().filter(a -> !(a instanceof Default || a instanceof Any)).toList();
        if (bindings.size() <= 1 && transport.equals(type)) {
            // Preserve the existing Guice alias for a bare @Named producer method.
            var alias = bindings.isEmpty() ? Key.get(type) : named != null && named.value().isEmpty()
                    ? Key.get(type, NamedLiteral.of(producer.member.getName())) : Key.get(type, bindings.getFirst());
            producers.computeIfAbsent(alias, ignored -> new ArrayList<>()).add(bean);
        }
    }

    private static String propertyName(Method method) {
        String name = method.getName();
        if (method.getParameterCount() != 0) return name;
        String property = name.startsWith("get") && name.length() > 3 ? name.substring(3)
                : name.startsWith("is") && name.length() > 2 && method.getReturnType() == boolean.class
                ? name.substring(2) : name;
        if (property.equals(name) || property.length() > 1
                && Character.isUpperCase(property.charAt(0)) && Character.isUpperCase(property.charAt(1))) return property;
        return Character.toLowerCase(property.charAt(0)) + property.substring(1);
    }

    @SuppressWarnings("unchecked") // The alias and its selected producer were grouped by the exact product type.
    private static <T> void bindAlias(Binder binder, Key<T> key, List<ProducerBean<?>> candidates) {
        var highest = candidates.stream().filter(ProducerBean::isAlternative).mapToInt(ProducerBean::priority).max();
        var selected = highest.isEmpty() ? candidates : candidates.stream()
                .filter(bean -> bean.isAlternative() && bean.priority() == highest.getAsInt()).toList();
        if (selected.size() > 1) {
            binder.bind(key).toProvider(() -> { throw new AmbiguousResolutionException("Multiple producers for " + key + ": " + selected); });
        } else {
            binder.bind(key).to((Key<T>) selected.getFirst().key);
        }
    }

    private static <T> ProducerBean<T> bind(Binder binder, Provider<Injector> injector, Key<T> key, Producer producer,
                                            CdiCallbackMethod disposer, Set<Type> types, Set<Annotation> qualifiers,
                                            String name, Class<? extends Annotation> scope,
                                            Set<Class<? extends Annotation>> stereotypes) {
        var member = producer.member;
        var owner = member.getDeclaringClass();
        var dependencies = member instanceof Method method
                ? InjectionPoint.forMethod(method, TypeLiteral.get(owner)).getDependencies() : List.<com.google.inject.spi.Dependency<?>>of();
        var transientParameters = new BitSet();
        if (member instanceof Method method) {
            var parameters = method.getParameters();
            for (int i = 0; i < parameters.length; i++) {
                var named = parameters[i].getAnnotation(Named.class);
                if (named != null && named.value().isEmpty())
                    throw new DefinitionException("@Named requires a value at " + parameters[i]);
                if (parameters[i].isAnnotationPresent(TransientReference.class)) transientParameters.set(i);
            }
        }
        if (!producer.site().trySetAccessible()) throw new DefinitionException("Inaccessible producer " + member);
        Provider<T> produce = () -> {
            var active = injector.get();
            Object receiver = Modifier.isStatic(member.getModifiers()) ? null : receiver(active, owner);
            try (var call = transientParameters.isEmpty() ? null : active.getInstance(CdiLifecycle.class).invocation()) {
                Object result;
                if (member instanceof Field field) {
                    result = field.get(receiver);
                } else {
                    Object[] arguments = new Object[dependencies.size()];
                    for (int i = 0; i < arguments.length; i++) {
                        var argument = dependencies.get(i).getKey();
                        if (argument.getTypeLiteral().getRawType() == jakarta.enterprise.inject.spi.InjectionPoint.class
                                && (argument.getAnnotationType() == null || argument.getAnnotationType() == Default.class)) {
                            arguments[i] = active.getInstance(CdiLifecycle.class).injectionPoint(
                                    active.getInstance(GuiceCDIBeanManagerAdapterImpl.class), false);
                            continue;
                        }
                        arguments[i] = transientParameters.get(i)
                                ? call.obtain(argument, () -> active.getInstance(argument))
                                : active.getInstance(argument);
                    }
                    result = ((Method) member).invoke(receiver, arguments);
                }
                if (result == null) {
                    if (scope != Dependent.class) throw new IllegalProductException("Null product from " + member);
                    var lifecycle = active.getInstance(CdiLifecycle.class);
                    var metadata = lifecycle.injectionPoint(active.getInstance(GuiceCDIBeanManagerAdapterImpl.class), false);
                    if (metadata != null && metadata.getType() instanceof Class<?> required && required.isPrimitive())
                        result = Array.get(Array.newInstance(required, 1), 0);
                }
                @SuppressWarnings("unchecked") T value = (T) result;
                if (disposer != null && value != null) {
                    active.getInstance(CdiLifecycle.class).produced(key, value, product ->
                            disposer.invoke(active, product, null,
                                    cause -> new CreationException("Disposer failed: " + disposer.method, cause)));
                }
                return value;
            } catch (InvocationTargetException ex) {
                if (ex.getCause() instanceof RuntimeException runtime) throw runtime;
                if (ex.getCause() instanceof Error error) throw error;
                throw new CreationException("Producer failed: " + member, ex.getCause());
            } catch (IllegalAccessException ex) {
                throw new CreationException("Cannot access " + member, ex);
            } finally {
                if (receiver != null) {
                    var binding = active.getInstance(GuiceCDIBeanManager.class).scopedBinding(active.getBinding(owner));
                    if (CdiLifecycle.dependent(binding)) active.getInstance(CdiLifecycle.class).destroy(receiver);
                }
            }
        };
        var binding = binder.withSource(member).bind(key);
        if (scope == Dependent.class) {
            binding.toProvider(produce);
        } else if (scope == ApplicationScoped.class || scope == RequestScoped.class || scope == jakarta.inject.Singleton.class) {
            binding.toProvider(produce).in(scope);
        } else {
            // A deployment can contain a producer for a context it never activates.
            var scoped = Suppliers.memoize(() -> {
                var registered = injector.get().getScopeBindings().get(scope);
                if (registered == null) throw new ContextNotActiveException("No Guice scope for " + scope.getName());
                return registered.scope(key, produce);
            });
            binding.toProvider(() -> scoped.get().get());
        }
        var priority = producer.priority();
        return new ProducerBean<>(member, key, scope, types, Set.copyOf(qualifiers), Set.copyOf(stereotypes), name, producer.alternative(),
                priority == null ? Integer.MIN_VALUE : priority.value(), injector, disposer);
    }

    void validateDisposers(Injector injector) {
        beans.stream().map(bean -> ((ProducerBean<?>) bean).disposer()).filter(Objects::nonNull).distinct()
                .forEach(disposer -> disposer.validateDisposerArguments(injector));
    }
    static Object receiver(Injector injector, Class<?> owner) {
        Object reference = injector.getInstance(owner);
        if (!CdiClientProxy.isProxy(reference)) return reference;
        var key = Key.get(owner);
        var application = injector.getInstance(CdiApplicationContext.class);
        if (Scopes.isScoped(injector.getBinding(key), application, ApplicationScoped.class))
            return application.target(key);
        return injector.getInstance(CdiRequestContext.class).target(key);
    }

}
