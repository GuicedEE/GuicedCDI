package com.guicedee.cdi;

import com.google.common.base.Suppliers;
import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.Scopes;
import com.google.inject.TypeLiteral;
import com.google.inject.gee.InjectionPoint;
import com.google.inject.name.Names;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.*;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.inject.Named;
import jakarta.inject.Qualifier;
import jakarta.inject.Scope;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/** Contributes CDI producers to the same injector that owns their declaring beans. */
final class ProducerMethods {
    private record Producer(Member member) {
        AccessibleObject site() { return (AccessibleObject) member; }
        Type type() {
            return member instanceof Field field ? field.getGenericType() : ((Method) member).getGenericReturnType();
        }
        boolean alternative() {
            return site().isAnnotationPresent(Alternative.class) || member.getDeclaringClass().isAnnotationPresent(Alternative.class);
        }
        Priority priority() {
            var priority = site().getAnnotation(Priority.class);
            return priority == null ? member.getDeclaringClass().getAnnotation(Priority.class) : priority;
        }
    }

    static void configure(Binder binder) {
        var owners = new LinkedHashSet<>(Discovery.classesWithMethodAnnotation(Produces.class));
        owners.addAll(Discovery.classesWithFieldAnnotation(Produces.class));
        if (owners.isEmpty()) return;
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
        var producers = new LinkedHashMap<Key<?>, List<Producer>>();
        for (var owner : owners) {
            if (!managed.contains(owner)) continue;
            for (var method : owner.getDeclaredMethods()) {
                if (method.isAnnotationPresent(Produces.class) && !method.isBridge() && !method.isSynthetic())
                    collect(new Producer(method), producers);
            }
            for (var field : owner.getDeclaredFields()) {
                if (field.isAnnotationPresent(Produces.class)) collect(new Producer(field), producers);
            }
        }
        var injector = binder.getProvider(Injector.class);
        producers.forEach((key, candidates) -> bind(binder, injector, key, candidates, disposers));
    }

    private static void collect(Producer producer, Map<Key<?>, List<Producer>> producers) {
        if (producer.alternative() && producer.priority() == null) return;
        var type = producer.type();
        if (type == void.class) throw new DefinitionException("A producer must return a value: " + producer.member);
        if (GuiceCDIBeanManager.hasTypeVariable(type)) return;
        var qualifiers = Arrays.stream(producer.site().getAnnotations())
                .filter(a -> a.annotationType().isAnnotationPresent(Qualifier.class))
                .filter(a -> !(a instanceof Default || a instanceof Any)).toList();
        if (qualifiers.size() > 1) return; // Guice keys support one binding annotation.
        Annotation qualifier = qualifiers.isEmpty() ? null : qualifiers.getFirst();
        if (qualifier instanceof Named named && named.value().isEmpty()) qualifier = Names.named(producer.member.getName());
        var key = qualifier == null ? Key.get(type) : Key.get(type, qualifier);
        producers.computeIfAbsent(key, ignored -> new ArrayList<>()).add(producer);
    }

    private static <T> void bind(Binder binder, Provider<Injector> injector, Key<T> key, List<Producer> candidates,
                                 Map<Class<?>, List<CdiCallbackMethod>> disposers) {
        var highest = candidates.stream().filter(Producer::alternative).mapToInt(m -> m.priority().value()).max();
        var selected = highest.isEmpty() ? candidates : candidates.stream()
                .filter(m -> m.alternative() && m.priority().value() == highest.getAsInt()).toList();
        if (selected.size() > 1) {
            binder.bind(key).toProvider(() -> { throw new AmbiguousResolutionException("Multiple producers for " + key + ": " + selected); });
            return;
        }
        var producer = selected.getFirst();
        var member = producer.member;
        var owner = member.getDeclaringClass();
        var qualifiers = new HashSet<>(CdiCallbackMethod.qualifiers(producer.site()));
        if (qualifiers.stream().allMatch(q -> q instanceof Named || q instanceof Any)) qualifiers.add(Default.Literal.INSTANCE);
        var matches = disposers.getOrDefault(owner, List.of()).stream()
                .filter(d -> CdiCallbackMethod.matches(producer.type(), qualifiers, d.payloadType,
                        d.qualifiers.isEmpty() ? Set.of(Default.Literal.INSTANCE) : d.qualifiers))
                .toList();
        if (matches.size() > 1) throw new DefinitionException("Multiple disposers for " + member);
        var dependencies = member instanceof Method method
                ? InjectionPoint.forMethod(method, TypeLiteral.get(owner)).getDependencies() : List.<com.google.inject.spi.Dependency<?>>of();
        var transientParameters = new BitSet();
        if (member instanceof Method method) {
            var parameters = method.getParameters();
            for (int i = 0; i < parameters.length; i++)
                if (parameters[i].isAnnotationPresent(TransientReference.class)) transientParameters.set(i);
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
                        arguments[i] = transientParameters.get(i)
                                ? call.obtain(argument, () -> active.getInstance(argument))
                                : active.getInstance(argument);
                    }
                    result = ((Method) member).invoke(receiver, arguments);
                }
                @SuppressWarnings("unchecked") T value = (T) result;
                if (!matches.isEmpty() && value != null) {
                    var disposer = matches.getFirst();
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
        var scope = Arrays.stream(producer.site().getAnnotations()).map(Annotation::annotationType)
                .filter(a -> a.isAnnotationPresent(Scope.class) || a.isAnnotationPresent(NormalScope.class))
                .findFirst().orElse(Dependent.class);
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
