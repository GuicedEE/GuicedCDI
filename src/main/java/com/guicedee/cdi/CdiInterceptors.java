// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.common.collect.MapMaker;
import com.google.inject.Binder;
import com.google.inject.Provider;
import com.google.inject.TypeLiteral;
import com.google.inject.spi.InterceptedConstruction;
import com.google.inject.spi.TypeEncounter;
import com.google.inject.spi.TypeListener;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.inject.Vetoed;
import jakarta.enterprise.inject.Stereotype;
import jakarta.enterprise.inject.spi.InterceptionType;
import java.lang.annotation.Repeatable;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.interceptor.AroundConstruct;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import org.aopalliance.intercept.ConstructorInvocation;
import org.aopalliance.intercept.Invocation;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/** Registers CDI construction and business-method chains on Guice construction points and AOP proxies. */
final class CdiInterceptors implements TypeListener {
    record InterceptorType(Class<?> type, Set<Annotation> required, Map<Class<? extends Annotation>, List<Method>> callbacks) {}
    private record Plan(Set<Annotation> bindings, List<InterceptorType> chain) {}
    record Callback(Object instance, Method method) {}
    private final List<InterceptorType> interceptors;
    private final CdiLifecycle lifecycle;
    private final BceDeployment extensions;
    private final Map<Class<?>, Set<Annotation>> classBindings;

    private CdiInterceptors(List<InterceptorType> interceptors, CdiLifecycle lifecycle, Set<Class<?>> beans, BceDeployment extensions) {
        this.interceptors = interceptors;
        this.lifecycle = lifecycle;
        this.extensions = extensions;
        classBindings = new HashMap<>();
        for (var bean : beans) classBindings.put(bean, bindings(bean));
    }

    List<InterceptorType> types() { return interceptors; }

    static CdiInterceptors configure(Binder binder, BceDeployment extensions) {
        List<InterceptorType> enabled = new ArrayList<>();
        for (Class<?> type : Discovery.annotatedClasses(Interceptor.class)) {
            if (!BceDeployment.discovered(type) || vetoed(type)) continue;
            validateDefinition(type);
            if (!BceDeployment.has(type, Priority.class)) continue;
            Map<Class<? extends Annotation>, List<Method>> phases = new HashMap<>();
            for (var phase : List.of(AroundConstruct.class, AroundInvoke.class, PostConstruct.class, PreDestroy.class)) {
                var methods = callbacks(type, phase, false);
                if (!methods.isEmpty()) phases.put(phase, methods);
            }
            var required = bindings(type);
            if (!phases.isEmpty() && !required.isEmpty()) enabled.add(new InterceptorType(type, required, phases));
        }
        enabled.sort(Comparator.comparingInt((InterceptorType i) -> BceDeployment.annotation(i.type, Priority.class).value())
                .thenComparing(i -> i.type.getName()));
        var beans = ManagedBean.discoverClasses();
        var lifecycle = new CdiLifecycle(binder.getProvider(GuiceCDIBeanManager.class));
        binder.bind(CdiLifecycle.class).toInstance(lifecycle);
        binder.bindListener(com.google.inject.matcher.Matchers.any(), lifecycle);
        var registry = new CdiInterceptors(List.copyOf(enabled), lifecycle, beans, extensions);
        for (var bean : beans) {
            if (ManagedBean.enabled(bean, ManagedBean.stereotypes(bean))) registry.validateInterceptedMethods(bean);
        }
        for (var interceptor : enabled) beans.add(interceptor.type);
        binder.bind(CdiInterceptors.class).toInstance(registry);
        binder.bindListener(type -> beans.contains(type.getRawType()), registry);
        return registry;
    }

    private static void validateDefinition(Class<?> type) {
        if (ManagedBean.scope(type, ManagedBean.stereotypes(type)) != jakarta.enterprise.context.Dependent.class)
            throw new DefinitionException("An interceptor must be dependent: " + type);
        ManagedBean.validateConstructors(type);
        for (var field : type.getDeclaredFields())
            if (BceDeployment.has(field, jakarta.enterprise.inject.Produces.class))
                throw new DefinitionException("An interceptor cannot declare a producer field: " + field);
        for (Class<?> owner = type; owner != Object.class && owner != null; owner = owner.getSuperclass()) {
            for (var method : owner.getDeclaredMethods()) {
                if (owner == type && BceDeployment.has(method, jakarta.enterprise.inject.Produces.class))
                    throw new DefinitionException("An interceptor cannot declare a producer method: " + method);
                if (method.isSynthetic() || !CdiObservers.inherited(type, method)) continue;
                for (var parameter : method.getParameters()) {
                    if (owner == type && BceDeployment.has(parameter, jakarta.enterprise.inject.Disposes.class)
                            || BceDeployment.has(parameter, jakarta.enterprise.event.Observes.class)
                            || BceDeployment.has(parameter, jakarta.enterprise.event.ObservesAsync.class))
                        throw new DefinitionException("An interceptor cannot declare a CDI callback: " + method);
                }
            }
        }
    }

    private static boolean vetoed(Class<?> type) {
        return type.isAnnotationPresent(Vetoed.class) || type.getPackage().isAnnotationPresent(Vetoed.class);
    }

    private void validateInterceptedMethods(Class<?> bean) {
        boolean classBinding = !classBindings.get(bean).isEmpty();
        boolean finalClass = Modifier.isFinal(bean.getModifiers());
        if (classBinding && finalClass)
            throw invalidBinding("A final bean class cannot have a class-level interceptor binding: " + bean);
        for (var owner = bean; owner != Object.class; owner = owner.getSuperclass()) {
            for (var method : owner.getDeclaredMethods()) {
                int modifiers = method.getModifiers();
                if (Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers) || method.isSynthetic()
                        || !CdiObservers.inherited(bean, method)) continue;
                if (Modifier.isFinal(modifiers) && classBinding)
                    throw invalidBinding("A class-level interceptor binding cannot apply to a final method: " + method);
                if ((finalClass || Modifier.isFinal(modifiers)) && !bindings(method).isEmpty())
                    throw invalidBinding("A method-level interceptor binding requires an overridable method: " + method);
            }
        }
    }

    private static DeploymentException invalidBinding(String message) {
        return new DeploymentException(message, new DefinitionException(message));
    }

    static Set<Annotation> bindings(AnnotatedElement element) {
        var result = new LinkedHashSet<Annotation>();
        var fromStereotypes = new LinkedHashSet<Annotation>();
        var declaredTypes = new HashSet<Class<? extends Annotation>>();
        var expandedBindings = new HashSet<Class<? extends Annotation>>();
        var expandedStereotypes = new HashSet<Class<? extends Annotation>>();
        for (var annotation : bindingAnnotations(element)) {
            var type = annotation.annotationType();
            if (BceDeployment.has(type, InterceptorBinding.class)) {
                declaredTypes.add(type);
                collectBinding(annotation, result, expandedBindings);
            } else {
                collectBinding(annotation, fromStereotypes, expandedStereotypes);
            }
        }
        fromStereotypes.removeIf(a -> declaredTypes.contains(a.annotationType()));
        result.addAll(fromStereotypes);
        Map<Class<? extends Annotation>, Annotation> unique = new HashMap<>();
        for (var binding : result) {
            var marker = binding.annotationType();
            if (marker.isAnnotationPresent(Repeatable.class)) continue;
            var previous = unique.putIfAbsent(marker, binding);
            if (previous != null && !CdiAroundInvoke.equivalent(previous, binding))
                throw new DefinitionException("Conflicting interceptor binding " + marker.getName() + " on " + element);
        }
        return Set.copyOf(result);
    }

    private static List<Annotation> bindingAnnotations(AnnotatedElement element) {
        var result = new ArrayList<Annotation>();
        for (var annotation : BceDeployment.annotations(element)) {
            var type = annotation.annotationType();
            if (BceDeployment.has(type, InterceptorBinding.class) || BceDeployment.has(type, Stereotype.class)) {
                result.add(annotation);
                continue;
            }
            // Java reflection exposes repeated bindings on a declaration through their container.
            for (var member : type.getDeclaredMethods()) {
                Class<?> component = member.getReturnType().getComponentType();
                if (!member.getName().equals("value") || component == null || !component.isAnnotation()
                        || !BceDeployment.has(component, InterceptorBinding.class)) continue;
                var repeatable = component.getAnnotation(Repeatable.class);
                if (repeatable != null && repeatable.value() == type)
                    Collections.addAll(result, element.getAnnotationsByType(component.asSubclass(Annotation.class)));
            }
        }
        return result;
    }

    private static void collectBinding(Annotation annotation, Set<Annotation> result,
                                       Set<Class<? extends Annotation>> expanded) {
        var type = annotation.annotationType();
        if (BceDeployment.has(type, InterceptorBinding.class)) result.add(annotation);
        if (expanded.add(type))
            for (var parent : bindingAnnotations(type)) collectBinding(parent, result, expanded);
    }

    List<InterceptorType> resolve(InterceptionType type, Annotation[] requested) {
        return extensions.using(() -> resolveBindings(type, requested));
    }

    private List<InterceptorType> resolveBindings(InterceptionType type, Annotation[] requested) {
        if (requested == null || requested.length == 0)
            throw new IllegalArgumentException("At least one interceptor binding is required");
        var seen = new HashSet<Class<? extends Annotation>>();
        for (var annotation : requested) {
            if (annotation == null || !BceDeployment.has(annotation.annotationType(), InterceptorBinding.class))
                throw new IllegalArgumentException("Expected an interceptor binding: " + annotation);
            var marker = annotation.annotationType();
            if (!seen.add(marker) && !marker.isAnnotationPresent(Repeatable.class))
                throw new IllegalArgumentException("Duplicate interceptor binding: " + marker.getName());
        }
        var effective = new LinkedHashSet<Annotation>();
        var expanded = new HashSet<Class<? extends Annotation>>();
        for (var binding : requested) collectBinding(binding, effective, expanded);
        return matching(phase(type), effective);
    }

    static Class<? extends Annotation> phase(InterceptionType type) {
        return switch (type) {
            case AROUND_INVOKE -> AroundInvoke.class;
            case AROUND_CONSTRUCT -> AroundConstruct.class;
            case POST_CONSTRUCT -> PostConstruct.class;
            case PRE_DESTROY -> PreDestroy.class;
            default -> null;
        };
    }

    private static List<Method> callbacks(Class<?> beanOrInterceptor, Class<? extends Annotation> kind, boolean targetLifecycle) {
        List<Method> callbacks = new ArrayList<>();
        List<Method> descendants = new ArrayList<>();
        for (Class<?> type = beanOrInterceptor; type != Object.class; type = type.getSuperclass()) {
            Method callback = null;
            var declaredMethods = type.getDeclaredMethods();
            for (Method method : declaredMethods) {
                if (!method.isAnnotationPresent(kind) || method.isBridge()) continue;
                int modifiers = method.getModifiers();
                boolean lifecycle = kind == PostConstruct.class || kind == PreDestroy.class;
                if (lifecycle && (method.getParameterCount() == 0) != targetLifecycle) continue;
                boolean validSignature = targetLifecycle ? method.getReturnType() == void.class
                        : Arrays.equals(method.getParameterTypes(), new Class<?>[]{InvocationContext.class})
                        && (method.getReturnType() == Object.class || kind != AroundInvoke.class && method.getReturnType() == void.class);
                if (callback != null || Modifier.isStatic(modifiers) || !targetLifecycle && Modifier.isFinal(modifiers) || !validSignature)
                    throw new DefinitionException("Invalid @" + kind.getSimpleName() + " callback on " + type);
                callback = method;
            }
            if (callback != null) {
                Method declared = callback;
                boolean overridden = !Modifier.isPrivate(declared.getModifiers()) && descendants.stream().anyMatch(m ->
                        !Modifier.isPrivate(m.getModifiers()) && m.getName().equals(declared.getName())
                                && Arrays.equals(m.getParameterTypes(), declared.getParameterTypes())
                                && (Modifier.isPublic(declared.getModifiers()) || Modifier.isProtected(declared.getModifiers())
                                || m.getDeclaringClass().getPackage().equals(declared.getDeclaringClass().getPackage())));
                if (!overridden) {
                    if (!declared.trySetAccessible()) throw new DefinitionException("Inaccessible callback " + declared);
                    callbacks.addFirst(declared);
                }
            }
            Collections.addAll(descendants, declaredMethods);
        }
        return callbacks;
    }

    private Plan plan(Class<?> bean, Executable member, Class<? extends Annotation> phase) {
        return extensions.using(() -> planWithBindings(bean, member, phase));
    }

    private Plan planWithBindings(Class<?> bean, Executable member, Class<? extends Annotation> phase) {
        var effective = new LinkedHashSet<>(classBindings.get(bean));
        var local = member == null ? Set.<Annotation>of() : bindings(member);
        effective.removeIf(a -> local.stream().anyMatch(b -> b.annotationType() == a.annotationType()));
        effective.addAll(local);
        return new Plan(Set.copyOf(effective), matching(phase, effective));
    }

    private List<InterceptorType> matching(Class<? extends Annotation> phase, Set<Annotation> effective) {
        if (phase == null) return List.of();
        return interceptors.stream()
                .filter(i -> i.callbacks.containsKey(phase))
                .filter(i -> i.required.stream().allMatch(a -> effective.stream().anyMatch(b -> CdiAroundInvoke.equivalent(a, b))))
                .toList();
    }

    boolean hasBoundInterceptor(Class<?> bean) {
        if (interceptors.isEmpty()) return false;
        if (!plan(bean, null, PostConstruct.class).chain.isEmpty() || !plan(bean, null, PreDestroy.class).chain.isEmpty())
            return true;
        for (var constructor : bean.getDeclaredConstructors())
            if (!plan(bean, constructor, AroundConstruct.class).chain.isEmpty()) return true;
        return !businessMethods(bean, false).isEmpty();
    }

    private Map<Method, Plan> businessMethods(Class<?> bean, boolean hasTargetCallbacks) {
        if (!hasTargetCallbacks && interceptors.stream().allMatch(i -> !i.callbacks.containsKey(AroundInvoke.class))) return Map.of();
        Set<Method> methods = new LinkedHashSet<>(Arrays.asList(bean.getMethods()));
        for (Class<?> type = bean; type != Object.class; type = type.getSuperclass())
            Collections.addAll(methods, type.getDeclaredMethods());
        Map<Method, Plan> plans = new HashMap<>();
        for (var method : methods) {
            int modifiers = method.getModifiers();
            if (method.getDeclaringClass() == Object.class || Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers)
                    || Modifier.isFinal(modifiers) || method.isSynthetic() || method.isAnnotationPresent(jakarta.inject.Inject.class)
                    || method.isAnnotationPresent(AroundInvoke.class) || method.isAnnotationPresent(com.google.inject.Inject.class)
                    || method.isAnnotationPresent(jakarta.annotation.PostConstruct.class)
                    || method.isAnnotationPresent(jakarta.annotation.PreDestroy.class)) continue;
            var plan = plan(bean, method, AroundInvoke.class);
            if (hasTargetCallbacks || !plan.chain.isEmpty()) plans.put(method, plan);
        }
        return plans;
    }

    @Override public <I> void hear(TypeLiteral<I> literal, TypeEncounter<I> encounter) {
        encounter.bindArgumentScope(jakarta.enterprise.inject.TransientReference.class, lifecycle::invocation);
        Class<?> bean = literal.getRawType();
        if (bean.isAnnotationPresent(Interceptor.class)) return; // Its callback chain belongs to the intercepted bean.
        var targetCallbacks = callbacks(bean, AroundInvoke.class, false);
        var methods = businessMethods(bean, !targetCallbacks.isEmpty());
        MethodInterceptor dispatch = methodInterceptor(methods, Map.of(), targetCallbacks);
        if (!methods.isEmpty()) encounter.bindInterceptor(methods::containsKey, dispatch);
        boolean hasExternalMethodCallbacks = methods.values().stream().anyMatch(plan -> !plan.chain.isEmpty());
        var post = plan(bean, null, PostConstruct.class);
        var pre = plan(bean, null, PreDestroy.class);
        var initializers = callbacks(bean, PostConstruct.class, true);
        var finalizers = callbacks(bean, PreDestroy.class, true);
        Map<InterceptorType, Provider<?>> lifecycleProviders = new LinkedHashMap<>();
        for (var type : interceptors) {
            if (post.chain.contains(type) || pre.chain.contains(type))
                lifecycleProviders.put(type, encounter.getProvider(type.type));
        }
        // Weak identity keys allow failed member injection to discard an unfinished target.
        Map<Object, Map<InterceptorType, Object>> pending = lifecycleProviders.isEmpty() ? Map.of()
                : new MapMaker().weakKeys().makeMap();
        if (!initializers.isEmpty() || !finalizers.isEmpty() || !lifecycleProviders.isEmpty()) {
            encounter.register(target -> {
                var instances = lifecycleProviders.isEmpty() ? Map.<InterceptorType, Object>of() : pending.remove(target);
                if (instances == null) instances = provision(lifecycleProviders); // injectMembers on an existing object
                runLifecycle(target, post.bindings, chain(post, instances, PostConstruct.class), initializers);
                if (!pre.chain.isEmpty() || !finalizers.isEmpty()) {
                    var destruction = chain(pre, instances, PreDestroy.class);
                    lifecycle.register(target, beanToDestroy -> runLifecycle(beanToDestroy, pre.bindings, destruction, finalizers));
                }
            }, Set.copyOf(initializers));
        }
        for (Constructor<?> constructor : bean.getDeclaredConstructors()) {
            var construction = plan(bean, constructor, AroundConstruct.class);
            if (construction.chain.isEmpty() && !hasExternalMethodCallbacks && lifecycleProviders.isEmpty()) continue;
            Map<InterceptorType, Provider<?>> providers = new LinkedHashMap<>(lifecycleProviders);
            for (var type : interceptors)
                if (construction.chain.contains(type) || methods.values().stream().anyMatch(p -> p.chain.contains(type)))
                    providers.put(type, encounter.getProvider(type.type));
            encounter.bindConstructorInterceptor(constructor, invocation -> {
                var instances = provision(providers);
                if (hasExternalMethodCallbacks) {
                    Map<Method, List<Callback>> chains = new HashMap<>();
                    methods.forEach((method, plan) -> chains.put(method, chain(plan, instances, AroundInvoke.class)));
                    ((InterceptedConstruction) invocation).setMethodInterceptor(dispatch,
                            methodInterceptor(methods, chains, targetCallbacks));
                }
                new Context(invocation, construction.bindings, chain(construction, instances, AroundConstruct.class), List.of()).proceed();
                if (!lifecycleProviders.isEmpty() && invocation.getThis() != null) pending.put(invocation.getThis(), instances);
                return invocation.getThis();
            });
        }
    }

    private static MethodInterceptor methodInterceptor(Map<Method, Plan> methods, Map<Method, List<Callback>> external,
                                                       List<Method> targetCallbacks) {
        return invocation -> {
            var method = invocation.getMethod();
            return new Context(invocation, methods.get(method).bindings, external.getOrDefault(method, List.of()),
                    targetCallbacks).proceed();
        };
    }

    private static List<Callback> chain(Plan plan, Map<InterceptorType, Object> instances, Class<? extends Annotation> phase) {
        List<Callback> result = new ArrayList<>();
        for (var type : plan.chain)
            for (var method : type.callbacks.get(phase))
                result.add(new Callback(instances.get(type), method));
        return result;
    }

    private static Map<InterceptorType, Object> provision(Map<InterceptorType, Provider<?>> providers) {
        Map<InterceptorType, Object> instances = new HashMap<>();
        providers.forEach((type, provider) -> instances.put(type, provider.get()));
        return instances;
    }

    private static void runLifecycle(Object target, Set<Annotation> bindings, List<Callback> external, List<Method> methods) {
        var invocation = new LifecycleInvocation(target, methods);
        try {
            new Context(invocation, bindings, external, List.of()).proceed();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception failure) {
            throw new jakarta.enterprise.inject.CreationException("Lifecycle callback failed on " + target.getClass(), failure);
        }
    }

    private record LifecycleInvocation(Object target, List<Method> methods) implements Invocation {
        public Object getThis() { return target; }
        public AccessibleObject getStaticPart() { return null; }
        public Object[] getArguments() { throw new IllegalStateException("Lifecycle callbacks have no parameters"); }
        public Object proceed() throws Throwable {
            for (var method : methods) {
                try {
                    method.invoke(target);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            }
            return null;
        }
    }

    private static final class Context extends CallbackChain {
        private final Invocation invocation;
        private final Set<Annotation> bindings;
        private final Map<String, Object> data = new HashMap<>();
        Context(Invocation invocation, Set<Annotation> bindings, List<Callback> callbacks, List<Method> targetCallbacks) {
            super(callbacks, targetCallbacks, invocation instanceof MethodInvocation);
            this.invocation = invocation;
            this.bindings = bindings;
        }

        @Override Object invokeTarget() throws Throwable { return invocation.proceed(); }
        @Override public Object getTarget() { return invocation.getThis(); }
        @Override public Constructor<?> getConstructor() {
            return invocation instanceof ConstructorInvocation construction ? construction.getConstructor() : null;
        }
        @Override public Method getMethod() {
            return invocation instanceof MethodInvocation method ? method.getMethod() : null;
        }
        @Override public Object getTimer() { return null; }
        @Override public Map<String, Object> getContextData() { return data; }
        @Override public Set<Annotation> getInterceptorBindings() { return bindings; }
        @Override public Object[] getParameters() { return invocation.getArguments().clone(); }
        @Override public void setParameters(Object[] parameters) {
            CdiAroundInvoke.replaceParameters((Executable) invocation.getStaticPart(), invocation.getArguments(), parameters);
        }

    }

    abstract static class CallbackChain implements InvocationContext {
        private final List<Callback> callbacks;
        private final List<Method> targetCallbacks;
        private final boolean business;
        private int next;

        CallbackChain(List<Callback> callbacks, List<Method> targetCallbacks, boolean business) {
            this.callbacks = callbacks;
            this.targetCallbacks = targetCallbacks;
            this.business = business;
        }

        abstract Object invokeTarget() throws Throwable;

        @Override public Object proceed() throws Exception {
            try {
                Object result;
                if (next < callbacks.size() + targetCallbacks.size()) {
                    var callback = next < callbacks.size() ? callbacks.get(next)
                            : new Callback(getTarget(), targetCallbacks.get(next - callbacks.size()));
                    next++;
                    try {
                        result = callback.method.invoke(callback.instance, this);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    } finally {
                        // A business interceptor may catch a failure and proceed down the same chain again.
                        if (business) next--;
                    }
                } else result = invokeTarget();
                return business ? result : null;
            } catch (Exception | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }
    }
}
