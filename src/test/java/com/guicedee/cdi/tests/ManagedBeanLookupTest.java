package com.guicedee.cdi.tests;

import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.PrivateModule;
import com.google.inject.TypeLiteral;
import com.guicedee.cdi.GuiceCDIModule;
import com.guicedee.cdi.GuiceCDIBeanManager;
import com.guicedee.cdi.GuiceCDIBeanManagerAdapterImpl;
import com.guicedee.client.services.IGuiceDiscovery;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.BeanContainer;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import jakarta.enterprise.util.Nonbinding;
import jakarta.inject.Qualifier;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class ManagedBeanLookupTest {
    public interface Service {}

    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Region {
        String value();
        @Nonbinding String comment() default "";
    }

    @Dependent @Region(value = "east", comment = "implementation")
    public static class East implements Service {}

    @Dependent
    public static class DefaultService implements Service {}

    @Dependent
    public static class Outside implements Service {}

    static class GenericClient<T> {
        @Inject Instance<T> defaults;
    }

    public static class Client extends GenericClient<Service> {
        @com.google.inject.Inject @Any BeanContainer container;
        final Instance<Outside> missing;
        Instance<Service> all;

        @Inject Client(Instance<Outside> missing) { this.missing = missing; }

        @Inject void initialize(@Any Instance<Service> all) { this.all = all; }
    }

    interface Repository<J extends Repository<J>> {}
    public static class Ledger implements Repository<Ledger> {}

    public static class LedgerClient {
        @Inject Instance<Repository<?>> repository;
    }

    @Test
    void resolvesActivityMasterStyleAliasesFromAPrivateModule() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var wildcard = Key.get(new TypeLiteral<Repository<?>>() {});
            var concrete = Key.get(new TypeLiteral<Repository<Ledger>>() {});
            var injector = Guice.createInjector(new GuiceCDIModule(), new PrivateModule() {
                @Override protected void configure() {
                    bind(concrete).to(Ledger.class).in(com.google.inject.Singleton.class);
                    bind(wildcard).to(concrete);
                    bind(Repository.class).to(wildcard);
                    expose(concrete);
                    expose(wildcard);
                    expose(Repository.class);
                }
            });
            var expected = injector.getInstance(concrete);
            var root = injector.getInstance(BeanContainer.class).createInstance();
            assertSame(expected, root.select(Repository.class).get());
            assertSame(expected, root.select(new jakarta.enterprise.util.TypeLiteral<Repository<Ledger>>() {}).get());
            assertSame(expected, injector.getInstance(LedgerClient.class).repository.get());
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    public static class Index implements IGuiceDiscovery<Index> {
        public List<Class<?>> classes() { return List.of(East.class, DefaultService.class, Client.class, LedgerClient.class,
                ConstructorInterceptionTest.Subject.class, ConstructorInterceptionTest.RewriteArgument.class,
                ConstructorInterceptionTest.Batch.class, ConstructorInterceptionTest.Ingredients.class,
                ConstructorInterceptionTest.CountCalls.class, ConstructorInterceptionTest.ManualInvocation.class,
                TargetClassInterceptionTest.Echo.class,
                BeanLifecycleTest.Resource.class, BeanLifecycleTest.RequestResource.class, BeanLifecycleTest.ApplicationResource.class,
                BeanLifecycleTest.ApplicationClient.class, BeanLifecycleTest.ResourceOwner.class, BeanLifecycleTest.Callbacks.class,
                BeanLifecycleTest.TransientClient.class, BeanLifecycleTest.FailingInitializer.class,
                BeanLifecycleTest.InterceptorArgument.class, BeanLifecycleTest.Listener.class); }
    }

    @Test
    void suppliesLazyInstancesAtRegisteredInjectionPoints() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule());
            assertSame(injector.getInstance(BeanManager.class), injector.getInstance(BeanContainer.class));
            Client client = injector.getInstance(Client.class);
            assertSame(injector.getInstance(BeanContainer.class), client.container);
            assertTrue(client.missing.isUnsatisfied());
            assertThrows(jakarta.enterprise.inject.UnsatisfiedResolutionException.class, client.missing::get);
            assertTrue(client.all.isAmbiguous());
            assertEquals(2, client.all.handlesStream().count());
            var handle = client.defaults.getHandle();
            handle.close(); // A handle that has not created a reference can still be used.
            assertEquals(DefaultService.class, handle.getBean().getBeanClass());
            assertSame(handle.get(), handle.get());
            assertNotSame(handle.get(), client.defaults.get());
            handle.destroy();
            assertThrows(IllegalStateException.class, handle::get);
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    @Test
    @Region(value = "east", comment = "caller")
    void resolvesSpiContributionsByQualifierAndUsesSelectedImplementation() throws Exception {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector();
            var manager = new GuiceCDIBeanManagerAdapterImpl(new GuiceCDIBeanManager() {
                @Override public <T> T getBean(Class<T> type) { return injector.getInstance(type); }
            });
            var qualifier = getClass().getDeclaredMethod("resolvesSpiContributionsByQualifierAndUsesSelectedImplementation")
                    .getAnnotation(Region.class);
            var selected = manager.resolve(manager.getBeans(Service.class, qualifier));
            assertEquals(East.class, selected.getBeanClass());
            assertEquals(manager.getQualifierHashCode(qualifier), manager.getQualifierHashCode(East.class.getAnnotation(Region.class)));
            assertInstanceOf(East.class, manager.getReference(selected, Service.class, manager.createCreationalContext(selected)));
            assertEquals(DefaultService.class, manager.resolve(manager.getBeans(Service.class)).getBeanClass());
            assertEquals(2, manager.getBeans(Service.class, Any.Literal.INSTANCE).size());
            assertTrue(manager.getBeans(Outside.class).isEmpty());
            assertThrows(IllegalArgumentException.class,
                    () -> manager.getReference(selected, Outside.class, manager.createCreationalContext(selected)));
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }
}
