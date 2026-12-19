// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.tests;

import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.PrivateModule;
import com.google.inject.TypeLiteral;
import com.guicedee.cdi.GuiceCDIModule;
import com.guicedee.cdi.GuiceCDIBeanManager;
import com.guicedee.cdi.GuiceCDIBeanManagerAdapterImpl;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.services.IGuiceDiscovery;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.NotificationOptions;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.BeanContainer;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.enterprise.util.AnnotationLiteral;
import jakarta.inject.Inject;
import jakarta.enterprise.util.Nonbinding;
import jakarta.inject.Qualifier;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.SequencedCollection;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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

    public static class QualifiedClient {
        @Inject @Region(value = "east", comment = "caller") Service service;
    }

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

    @Dependent
    public static class LedgerList extends ArrayList<Ledger> {}

    @NormalScope
    @Retention(RetentionPolicy.RUNTIME)
    public @interface LocalScope {}

    @RequestScoped
    public abstract static class InheritedRequestScope {}

    @LocalScope
    public abstract static class ScopeOverride extends InheritedRequestScope {}

    public static class UnscopedChild extends ScopeOverride {}

    public static class LedgerClient {
        @Inject Instance<Repository<?>> repository;
    }

    record Notice<T>(T value) {}

    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Broadcast {}

    @Qualifier
    @Retention(RetentionPolicy.CLASS)
    public @interface ClassOnly {}

    private static final class ClassOnlyLiteral extends AnnotationLiteral<ClassOnly> implements ClassOnly {}

    static class GenericNotice<T> {}
    static class TextNotice extends GenericNotice<String> {}

    @Dependent
    public static class OpenNoticeSource<T extends CharSequence> {
        final Event<T> text;
        @Inject Event<GenericNotice<T>> generic;

        @Inject OpenNoticeSource(Event<T> text) { this.text = text; }
    }

    static class EventSource<T> {
        @Inject transient Event<Notice<T>> inherited;
    }

    @Dependent
    public static class NoticeSource extends EventSource<String> {
        final Event<Notice<Integer>> numbers;
        Event<Notice<String>> east;

        @Inject NoticeSource(@Any @Broadcast Event<Notice<Integer>> numbers) { this.numbers = numbers; }

        @Inject void initialize(@Broadcast @Region(value = "east", comment = "source") Event<Notice<String>> east) {
            this.east = east;
        }
    }

    @com.google.inject.Singleton
    public static class EventTrace {
        final List<String> received = new ArrayList<>();
    }

    @Dependent
    public static class NoticeObserver {
        @Inject EventTrace trace;

        void text(@Observes Notice<String> notice) { trace.received.add("text " + notice.value()); }
        void number(@Observes @Broadcast Notice<Integer> notice) { trace.received.add("number " + notice.value()); }
        void east(@Observes @Region(value = "east", comment = "observer") @Broadcast Notice<String> notice) {
            trace.received.add("east " + notice.value());
        }
    }

    record AsyncNotice(AtomicReference<RequestTarget> receiver, AtomicReference<EventMetadata> metadata) {
        AsyncNotice() { this(new AtomicReference<>(), new AtomicReference<>()); }
    }

    static class AsyncSource<T> {
        @Inject Event<T> event;
    }

    @Dependent
    public static class AsyncNoticeSource extends AsyncSource<AsyncNotice> {
        @Inject transient Event<AsyncNotice> transientEvent;
    }

    @RequestScoped
    public static class RequestTarget {
        boolean destroyed;

        public RequestTarget identity() { return this; }

        @PreDestroy void destroy() { destroyed = true; }
    }

    @Dependent
    public static class AsyncNoticeObserver {
        void notify(@ObservesAsync AsyncNotice notice, RequestTarget request, EventMetadata metadata) {
            notice.receiver().set(request.identity());
            notice.metadata().set(metadata);
        }
    }

    @Test
    void matchesRecursiveObserverBoundsAndRejectsTypesOutsideTheIntersection() throws Exception {
        var method = getClass().getDeclaredMethod("intersection", Number.class);
        var observed = method.getGenericParameterTypes()[0];
        var manager = new GuiceCDIBeanManagerAdapterImpl(new GuiceCDIBeanManager());
        var qualifiers = java.util.Set.<java.lang.annotation.Annotation>of();
        assertTrue(manager.isMatchingEvent(Integer.class, qualifiers, observed, qualifiers));
        assertFalse(manager.isMatchingEvent(Number.class, qualifiers, observed, qualifiers));
        assertFalse(manager.isMatchingEvent(String.class, qualifiers, observed, qualifiers));
    }

    private static <T extends Number & Comparable<T>> void intersection(T value) {}

    @Test
    void resolvesTheJava25GenericCollectionType() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule());
            var container = injector.getInstance(BeanContainer.class);
            var type = new jakarta.enterprise.util.TypeLiteral<SequencedCollection<Ledger>>() {};
            var selection = container.createInstance().select(type);
            assertTrue(selection.isResolvable());
            assertEquals(LedgerList.class, selection.getHandle().getBean().getBeanClass());
            assertInstanceOf(LedgerList.class, selection.get());
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    @Test
    void stopsScopeInheritanceAtAnIntermediateScopeDeclaration() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule());
            var container = injector.getInstance(BeanContainer.class);
            var child = container.createInstance().select(UnscopedChild.class);
            assertEquals(Dependent.class, child.getHandle().getBean().getScope());
            assertNotSame(child.get(), child.get());
            assertNotSame(injector.getInstance(UnscopedChild.class), injector.getInstance(UnscopedChild.class));
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    @Test
    void matchesCanonicalInjectionArrayTypesWithoutBoxingComponents() {
        var manager = new GuiceCDIBeanManagerAdapterImpl(new GuiceCDIBeanManager());
        var qualifiers = java.util.Set.<java.lang.annotation.Annotation>of(Default.Literal.INSTANCE);
        var strings = TypeLiteral.get(String[].class).getType();
        var boxed = TypeLiteral.get(Integer[].class).getType();
        assertTrue(manager.isMatchingBean(java.util.Set.of(String[].class), qualifiers, strings, qualifiers));
        assertFalse(manager.isMatchingBean(java.util.Set.of(int[].class), qualifiers, boxed, qualifiers));
    }

    @Test
    void keepsPrimitiveAndBoxedObserverArraysDistinct() {
        var manager = new GuiceCDIBeanManagerAdapterImpl(new GuiceCDIBeanManager());
        var qualifiers = java.util.Set.<java.lang.annotation.Annotation>of();
        var primitives = TypeLiteral.get(int[].class).getType();
        var boxed = TypeLiteral.get(Integer[].class).getType();
        assertFalse(manager.isMatchingEvent(Integer[].class, qualifiers, primitives, qualifiers));
        assertFalse(manager.isMatchingEvent(int[].class, qualifiers, boxed, qualifiers));
        assertTrue(manager.isMatchingEvent(int[].class, qualifiers, primitives, qualifiers));
    }

    @Test
    void asyncNotificationIsolatesAndClosesItsRequestOnAnInlineExecutor() throws Exception {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        var vertx = Vertx.vertx();
        try {
            var injector = Guice.createInjector(new GuiceCDIModule(), binder -> binder.bind(Vertx.class).toInstance(vertx));
            var scope = injector.getInstance(CallScoper.class);
            var request = injector.getInstance(RequestTarget.class);
            var source = injector.getInstance(AsyncNoticeSource.class);
            var event = injector.getInstance(BeanContainer.class).getEvent().select(AsyncNotice.class);
            vertx.executeBlocking(() -> {
                scope.enter();
                try {
                    var caller = request.identity();
                    var notice = new AsyncNotice();
                    assertSame(notice, event.fireAsync(notice, NotificationOptions.ofExecutor(Runnable::run))
                            .toCompletableFuture().join());
                    assertNull(notice.metadata().get().getInjectionPoint());
                    var observer = notice.receiver().get();
                    assertNotNull(observer);
                    assertNotSame(caller, observer);
                    assertTrue(observer.destroyed);
                    assertSame(caller, request.identity());
                    assertFalse(caller.destroyed);

                    var inherited = source.event.select().fireAsync(new AsyncNotice(), NotificationOptions.ofExecutor(Runnable::run))
                            .toCompletableFuture().join().metadata().get().getInjectionPoint();
                    var transientSite = source.transientEvent.fireAsync(new AsyncNotice(), NotificationOptions.ofExecutor(Runnable::run))
                            .toCompletableFuture().join().metadata().get().getInjectionPoint();
                    assertEquals(AsyncNoticeSource.class, inherited.getBean().getBeanClass());
                    assertEquals(AsyncSource.class, inherited.getMember().getDeclaringClass());
                    assertEquals("event", inherited.getMember().getName());
                    assertEquals(new jakarta.enterprise.util.TypeLiteral<Event<AsyncNotice>>() {}.getType(), inherited.getType());
                    assertEquals("transientEvent", transientSite.getMember().getName());
                    assertTrue(transientSite.isTransient());
                    return null;
                } finally {
                    scope.exit();
                }
            }).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            try {
                vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            } finally {
                if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
                else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
            }
        }
    }

    @Test
    void resolvesExactEventKeysForGenericInjectionPointsAndLookup() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule());
            var source = injector.getInstance(NoticeSource.class);
            source.inherited.fire(new Notice<>("inherited"));
            source.numbers.fire(new Notice<>(3));
            source.east.fire(new Notice<>("qualified"));

            var container = injector.getInstance(BeanContainer.class);
            var type = new jakarta.enterprise.util.TypeLiteral<Event<Notice<String>>>() {};
            var sourceBean = container.resolve(container.getBeans(NoticeSource.class));
            var points = sourceBean.getInjectionPoints();
            assertEquals(3, points.size());
            var inherited = points.stream().filter(point -> point.getMember().getName().equals("inherited")).findFirst().orElseThrow();
            assertEquals(type.getType(), inherited.getType());
            assertEquals(java.util.Set.of(Default.Literal.INSTANCE), inherited.getQualifiers());
            assertSame(sourceBean, inherited.getBean());
            assertTrue(inherited.isTransient());
            var initializer = points.stream().filter(point -> point.getMember().getName().equals("initialize")).findFirst().orElseThrow();
            assertEquals(type.getType(), initializer.getType());
            assertEquals(2, initializer.getQualifiers().size());
            assertTrue(initializer.getQualifiers().stream().anyMatch(Broadcast.class::isInstance));
            var bean = container.resolve(container.getBeans(type.getType()));
            assertEquals(Dependent.class, bean.getScope());
            assertNull(bean.getName());
            var qualified = container.resolve(container.getBeans(type.getType(),
                    initializer.getQualifiers().toArray(java.lang.annotation.Annotation[]::new)));
            assertTrue(qualified.getQualifiers().contains(Any.Literal.INSTANCE));
            assertTrue(qualified.getQualifiers().stream().anyMatch(Broadcast.class::isInstance));
            container.createInstance().select(type).get().fire(new Notice<>("lookup"));
            assertThrows(IllegalArgumentException.class, () -> container.getEvent().fire(new Notice<>("unresolved")));
            assertThrows(IllegalArgumentException.class, () -> container.getEvent().select(new ClassOnlyLiteral()));

            var received = injector.getInstance(EventTrace.class).received;
            assertEquals(5, received.size());
            assertEquals(List.of("text inherited", "number 3"), received.subList(0, 2));
            assertTrue(received.subList(2, 4).containsAll(List.of("text qualified", "east qualified")));
            assertEquals("text lookup", received.getLast());
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    @Test
    @SuppressWarnings("unchecked") // A lookup by the raw bean class leaves its type variable open.
    void preservesOpenEventDeclarationsAndChecksTheFiredType() throws Exception {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule());
            var source = injector.getInstance(OpenNoticeSource.class);
            source.text.fire("a concrete payload within the bound");
            source.generic.fire(new TextNotice());
            assertThrows(IllegalArgumentException.class, () -> source.generic.fire(new GenericNotice<>()));

            var container = injector.getInstance(BeanContainer.class);
            var type = new jakarta.enterprise.util.TypeLiteral<OpenNoticeSource<String>>() {};
            var bean = container.resolve(container.getBeans(type.getType()));
            var point = bean.getInjectionPoints().stream()
                    .filter(candidate -> candidate.getMember().getName().equals("generic")).findFirst().orElseThrow();
            assertEquals(OpenNoticeSource.class.getDeclaredField("generic").getGenericType(), point.getType());
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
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

    @Test
    void resolvesCdiInjectionWhilePreservingAnExactGuiceBinding() throws Exception {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var discovered = Guice.createInjector(new GuiceCDIModule());
            assertInstanceOf(East.class, discovered.getInstance(QualifiedClient.class).service);

            var field = QualifiedClient.class.getDeclaredField("service");
            var key = Key.get(Service.class, field.getAnnotation(Region.class));
            var exact = new Outside();
            var overridden = Guice.createInjector(new GuiceCDIModule(), binder -> binder.bind(key).toInstance(exact));
            assertSame(exact, overridden.getInstance(QualifiedClient.class).service);
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    public static class Index implements IGuiceDiscovery<Index> {
        public List<Class<?>> classes() { return List.of(East.class, DefaultService.class, Client.class, QualifiedClient.class, LedgerClient.class,
                NoticeSource.class, OpenNoticeSource.class, NoticeObserver.class, RequestTarget.class,
                AsyncNoticeSource.class, AsyncNoticeObserver.class, LedgerList.class, UnscopedChild.class,
                ConstructorInterceptionTest.Subject.class, ConstructorInterceptionTest.RewriteArgument.class,
                ConstructorInterceptionTest.Batch.class, ConstructorInterceptionTest.Ingredients.class,
                ConstructorInterceptionTest.CountCalls.class, ConstructorInterceptionTest.ManualInvocation.class,
                TargetClassInterceptionTest.Echo.class,
                BeanLifecycleTest.Resource.class, BeanLifecycleTest.RequestResource.class, BeanLifecycleTest.ApplicationResource.class,
                BeanLifecycleTest.ApplicationClient.class, BeanLifecycleTest.ResourceOwner.class, BeanLifecycleTest.Callbacks.class,
                BeanLifecycleTest.FailingDestroy.class,
                BeanLifecycleTest.TransientClient.class, BeanLifecycleTest.FailingInitializer.class,
                BeanLifecycleTest.ApplicationEvents.class, BeanLifecycleTest.ApplicationDestroyedObserver.class,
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
