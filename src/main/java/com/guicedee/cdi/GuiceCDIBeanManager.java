// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Key;
import com.google.inject.Binding;
import com.google.inject.Injector;
import com.google.inject.Singleton;
import com.google.inject.name.Names;
import com.google.inject.spi.BindingScopingVisitor;
import com.google.inject.spi.DefaultBindingScopingVisitor;
import com.google.inject.spi.LinkedKeyBinding;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.RequestScoped;
import com.guicedee.client.IGuiceContext;
import jakarta.el.ELResolver;
import jakarta.el.ExpressionFactory;
import jakarta.enterprise.context.spi.Context;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.spi.*;
import jakarta.enterprise.util.TypeLiteral;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/**
 * A CDI bean manager implementation that uses Google Guice as the underlying dependency injection framework.
 * This class provides a bridge between CDI-style bean management and Guice's dependency injection.
 *
 * This implementation uses the IGuiceContext to get instances of beans, which is the recommended
 * approach in the Guiced framework.
 *
 * Usage:
 * 1. Inject this class into your components:
 *    {@code @Inject private GuiceCDIBeanManager beanManager;}
 *
 * 2. Use it to get instances of beans:
 *    {@code MyBean bean = beanManager.getBean(MyBean.class);}
 *
 * 3. Use it with qualifiers:
 *    {@code MyBean bean = beanManager.getBean(MyBean.class, "qualifier");}
 *    or
 *    {@code MyBean bean = beanManager.getBean(MyBean.class, qualifierAnnotation);}
 *
 * 4. Check if a bean exists:
 *    {@code boolean exists = beanManager.containsBean(MyBean.class);}
 *
 * This class is registered as a Guice singleton by the GuiceCDIModule.
 * The GuiceCDIBeanManagerAdapter class implements the Jakarta CDI BeanManager interface
 * and delegates to this class to provide compatibility with Jakarta CDI.
 */
@Singleton
public class GuiceCDIBeanManager {
    private final Injector injector;

    public GuiceCDIBeanManager() { this(null); }

    @com.google.inject.Inject
    public GuiceCDIBeanManager(Injector injector) { this.injector = injector; }

    <T> T withExtensions(java.util.function.Supplier<T> action) {
        var binding = injector == null ? null : injector.getExistingBinding(Key.get(BceDeployment.class));
        return binding == null ? action.get() : binding.getProvider().get().using(action);
    }

    Set<Bean<?>> syntheticBeans() {
        var binding = injector == null ? null : injector.getExistingBinding(Key.get(BceSynthesis.class));
        return binding == null ? Set.of() : new LinkedHashSet<>(binding.getProvider().get().beans());
    }

    Set<Bean<?>> producerBeans() {
        var binding = injector == null ? null : injector.getExistingBinding(Key.get(ProducerMethods.class));
        return binding == null ? Set.of() : binding.getProvider().get().beans();
    }

    CdiLifecycle lifecycle() {
        var binding = injector == null ? null : injector.getExistingBinding(Key.get(CdiLifecycle.class));
        return binding == null ? null : binding.getProvider().get();
    }

    CdiNormalContext normalContext(Class<? extends Annotation> scope) {
        if (scope == RequestScoped.class) return getBean(CdiRequestContext.class);
        if (scope == ApplicationScoped.class) return getBean(CdiApplicationContext.class);
        return null;
    }

    boolean isDependentArgument(Key<?> key) {
        var binding = injector.getExistingBinding(key);
        return binding == null || CdiLifecycle.dependent(scopedBinding(binding));
    }

    // Follow an unscoped Guice alias to the binding which actually owns the target.
    Binding<?> scopedBinding(Binding<?> binding) {
        while (binding instanceof LinkedKeyBinding<?> link
                && binding.acceptScopingVisitor(UNSCOPED))
            binding = injector.getBinding(link.getLinkedKey());
        return binding;
    }

    private static final BindingScopingVisitor<Boolean> UNSCOPED =
            new DefaultBindingScopingVisitor<>() {
                @Override public Boolean visitNoScoping() { return true; }
                @Override protected Boolean visitOther() { return false; }
            };

    void destroyInstance(Bean<?> bean, Object instance) {
        var context = normalContext(bean.getScope());
        if (context != null) {
            if (CdiClientProxy.isProxy(instance) && context.owns(bean, instance)) {
                context.destroy(bean);
                return;
            }
            context.forget(bean, instance);
        }
        var lifecycle = getBean(CdiLifecycle.class);
        lifecycle.destroy(lifecycle.target(CdiNormalContext.key(bean), instance));
    }

    Binding<?> explicitBinding(Type type, Set<Annotation> qualifiers) {
        if (injector == null || hasTypeVariable(type)) return null;
        var keys = qualifiers.stream().filter(q -> !(q instanceof jakarta.enterprise.inject.Any)
                && !(q instanceof jakarta.enterprise.inject.Default)).toList();
        if (keys.size() > 1) return null;
        Key<?> key = keys.isEmpty() ? Key.get(type) : Key.get(type, keys.getFirst());
        for (var owner = injector; owner != null; owner = owner.getParent()) {
            var binding = owner.getBindings().get(key);
            if (binding != null) return binding;
        }
        return null;
    }

    static boolean hasTypeVariable(Type type) {
        if (type instanceof GenericArrayType a) return hasTypeVariable(a.getGenericComponentType());
        if (type instanceof WildcardType w) return Arrays.stream(w.getUpperBounds()).anyMatch(GuiceCDIBeanManager::hasTypeVariable)
                || Arrays.stream(w.getLowerBounds()).anyMatch(GuiceCDIBeanManager::hasTypeVariable);
        if (type instanceof ParameterizedType p) return Arrays.stream(p.getActualTypeArguments()).anyMatch(GuiceCDIBeanManager::hasTypeVariable)
                || p.getOwnerType() != null && hasTypeVariable(p.getOwnerType());
        return type instanceof TypeVariable<?>;
    }

    /**
     * Gets an instance of the specified type.
     *
     * @param <T> The type of the bean
     * @param beanType The class of the bean
     * @return An instance of the bean
     */
    public <T> T getBean(Class<T> beanType) {
        return injector == null ? IGuiceContext.get(beanType) : injector.getInstance(beanType);
    }

    /**
     * Gets an instance of the specified type with the specified qualifier.
     *
     * @param <T> The type of the bean
     * @param beanType The class of the bean
     * @param qualifier The qualifier annotation
     * @return An instance of the bean
     */
    public <T> T getBean(Class<T> beanType, String qualifier) {
        return getBean(beanType, Names.named(qualifier));
    }

    /**
     * Gets an instance of the specified type with the specified qualifier annotation.
     *
     * @param <T> The type of the bean
     * @param beanType The class of the bean
     * @param qualifier The qualifier annotation
     * @return An instance of the bean
     */
    public <T> T getBean(Class<T> beanType, Annotation qualifier) {
        var key = Key.get(beanType, qualifier);
        return injector == null ? IGuiceContext.get(key) : injector.getInstance(key);
    }

    /**
     * Gets all instances of the specified type.
     *
     * @param <T> The type of the bean
     * @param beanType The class of the bean
     * @return A set of instances of the bean
     */
    public <T> Set<T> getBeans(Class<T> beanType) {
        Set<T> beans = new HashSet<>();
        beans.add(getBean(beanType));
        return beans;
    }

    /**
     * Checks if a bean of the specified type exists.
     *
     * @param <T> The type of the bean
     * @param beanType The class of the bean
     * @return true if a bean of the specified type exists, false otherwise
     *
     * Note: When using Guice as the CDI provider, this method always returns true
     * because Guice can create just-in-time bindings for classes with injectable
     * constructors, even if they're not explicitly bound in the injector.
     */
    public <T> boolean containsBean(Class<T> beanType) {
        return true;
    }
}
