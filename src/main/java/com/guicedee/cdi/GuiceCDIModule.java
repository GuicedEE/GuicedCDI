// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.AbstractModule;
import com.google.inject.Singleton;
import com.guicedee.client.services.lifecycle.IGuiceModule;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.spi.BeanContainer;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.CDI;
import com.guicedee.client.services.IGuiceConfig;
import com.guicedee.client.services.lifecycle.IGuiceConfigurator;
import com.guicedee.client.utils.Discovery;

/**
 * Binds CDI container services, typed built-in injection points and discovered producer methods and fields.
 * Priority-enabled Jakarta interceptors use Guice constructor interception and method AOP.
 * This module is responsible for making the GuiceCDIBeanManager available for injection.
 *
 * This module is automatically loaded by the Guiced framework through the ServiceLoader mechanism,
 * as it is registered as a provider of IGuiceModule in the module-info.java file.
 *
 * The GuiceCDIBeanManager is registered as a singleton, so the same instance will be injected
 * everywhere it is requested.
 *
 * This module also sets the Jakarta CDI provider to use our Guice implementation.
 *
 * Usage:
 * You don't need to explicitly install this module, as it's automatically loaded.
 * Just inject the GuiceCDIBeanManager where you need it:
 *
 * {@code @Inject private GuiceCDIBeanManager beanManager;}
 */
public class GuiceCDIModule extends AbstractModule implements IGuiceModule<GuiceCDIModule>, IGuiceConfigurator<GuiceCDIModule> {

    @Override
    public IGuiceConfig<?> configure(IGuiceConfig<?> config) {
        if (!Discovery.isSpiOnly()) {
            config.setAnnotationScanning(true).setFieldInfo(true).setMethodInfo(true)
                    .setIgnoreClassVisibility(true).setIgnoreFieldVisibility(true).setIgnoreMethodVisibility(true);
        }
        return config;
    }

    @Override
    protected void configure() {
        bind(GuiceCDIBeanManager.class).in(Singleton.class);
        bind(ICDIProvider.class).to(GuiceCDIProvider.class).in(Singleton.class);

        // Bind the concrete implementation of GuiceCDIBeanManagerAdapter
        bind(GuiceCDIBeanManagerAdapterImpl.class).in(Singleton.class);
        bindContainerApi(BeanManager.class);
        bindContainerApi(BeanContainer.class);
        var lifecycle = getProvider(CdiLifecycle.class);
        var manager = getProvider(GuiceCDIBeanManagerAdapterImpl.class);
        com.google.inject.Provider<jakarta.enterprise.inject.spi.InjectionPoint> metadata =
                () -> lifecycle.get().injectionPoint(manager.get(), true);
        bind(jakarta.enterprise.inject.spi.InjectionPoint.class).toProvider(metadata);
        bind(jakarta.enterprise.inject.spi.InjectionPoint.class).annotatedWith(Default.class).toProvider(metadata);
        var extensions = new BceDeployment();
        bind(BceDeployment.class).toInstance(extensions);
        extensions.using(() -> {
            extensions.discoverAndEnhance();
            new BuiltinBindings(binder()).configure();
            var interceptors = CdiInterceptors.configure(binder(), extensions);
            var producers = ProducerMethods.configure(binder());
            var injector = getProvider(com.google.inject.Injector.class);
            var observers = CdiObservers.discover(injector);
            if (extensions.active()) {
                var beans = new java.util.LinkedHashSet<>(ManagedBean.discover(null));
                beans.addAll(producers);
                beans.addAll(GuiceCDIBeanManagerAdapter.builtinMetadata());
                extensions.registerComponents(beans, observers, interceptors.types());
                extensions.synthesize();
                var syntheticBeans = extensions.synthesis.bindBeans(binder());
                var syntheticObservers = extensions.synthesis.bindObservers(injector);
                bind(BceSynthesis.class).toInstance(extensions.synthesis);
                extensions.registerComponents(syntheticBeans, syntheticObservers, java.util.List.of());
                bindEnhancedScopes(beans);
                producers = new java.util.LinkedHashSet<>(producers);
                producers.addAll(syntheticBeans);
                observers.addAll(syntheticObservers);
            }
            CdiDependencyBindings.configure(binder(), producers, interceptors);
            CdiObservers.configure(binder(), injector, observers, extensions);
            extensions.validate();
            return null;
        });

        bind(JakartaCDIProvider.class).in(Singleton.class);
        // Set the Jakarta CDI provider to use our Guice implementation
        try {
            CDI.setCDIProvider(new JakartaCDIProvider());
        } catch (IllegalStateException e) {
            // Provider already set, ignore
        }
    }

    private void bindEnhancedScopes(java.util.Set<jakarta.enterprise.inject.spi.Bean<?>> beans) {
        for (var bean : beans) {
            if (!(bean instanceof ManagedBean<?>)) continue;
            var scope = bean.getScope();
            if (scope == jakarta.enterprise.context.Dependent.class) continue;
            var type = bean.getBeanClass();
            if (!type.isAnnotationPresent(scope)
                    && (scope == jakarta.enterprise.context.ApplicationScoped.class
                    || scope == jakarta.enterprise.context.RequestScoped.class || scope == jakarta.inject.Singleton.class))
                bind(type).in(scope);
        }
    }

    private void bindContainerApi(Class<? super BeanManager> api) {
        bind(api).to(GuiceCDIBeanManagerAdapterImpl.class);
        bind(api).annotatedWith(Default.class).to(GuiceCDIBeanManagerAdapterImpl.class);
        bind(api).annotatedWith(Any.class).to(GuiceCDIBeanManagerAdapterImpl.class);
    }

    @Override
    public Integer sortOrder() {
        return Integer.MAX_VALUE - 200; // Load after most modules but before some
    }
}
