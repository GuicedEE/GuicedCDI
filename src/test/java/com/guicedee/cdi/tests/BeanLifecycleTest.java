// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.tests;

import com.google.inject.Guice;
import com.guicedee.client.IGuiceContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.BeforeDestroyed;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.Destroyed;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.spi.AlterableContext;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import com.guicedee.client.scopes.CallScoper;
import io.vertx.core.Vertx;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Shutdown;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.BeanContainer;
import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.enterprise.inject.TransientReference;
import jakarta.inject.Inject;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

public class BeanLifecycleTest {
    @ApplicationScoped
    public static class ApplicationEvents {
        static final List<String> events = new ArrayList<>();

        void initialized(@Observes @Initialized(ApplicationScoped.class) Object event) {
            events.add("initialized");
        }

        void startFirst(@Observes @Priority(10) Startup event, EventMetadata metadata) {
            assertEquals(Startup.class, metadata.getType());
            assertEquals(java.util.Set.of(Any.Literal.INSTANCE), metadata.getQualifiers());
            assertNull(metadata.getInjectionPoint());
            events.add("startup first");
        }

        void startSecond(@Observes @Priority(20) Startup event) { events.add("startup second"); }

        void stopFirst(@Observes @Priority(10) Shutdown event, BeanContainer container) {
            assertTrue(container.getContext(ApplicationScoped.class).isActive());
            events.add("shutdown first");
        }

        void stopSecond(@Observes @Priority(20) Shutdown event) { events.add("shutdown second"); }

        void beforeDestroyed(@Observes @BeforeDestroyed(ApplicationScoped.class) Object event, BeanContainer container) {
            assertTrue(container.getContext(ApplicationScoped.class).isActive());
            events.add("before destroyed");
        }

        @PreDestroy void destroy() { events.add("application bean destroyed"); }
    }

    @Dependent
    public static class ApplicationDestroyedObserver {
        void destroyed(@Observes @Destroyed(ApplicationScoped.class) Object event, BeanContainer container) {
            assertThrows(ContextNotActiveException.class, () -> container.getContext(ApplicationScoped.class));
            ApplicationEvents.events.add("destroyed");
        }

        @PreDestroy void destroy() { ApplicationEvents.events.add("dependent observer destroyed"); }
    }

    @InterceptorBinding @Retention(RetentionPolicy.RUNTIME)
    public @interface Tracked {}

    @Dependent
    public static class InterceptorArgument {
        int stops;
        @PreDestroy void stop() { stops++; }
    }

    @Tracked @jakarta.interceptor.Interceptor @jakarta.annotation.Priority(3)
    public static class Listener {
        private final InterceptorArgument constructionArgument;
        private Object initialized;

        @Inject Listener(@TransientReference InterceptorArgument constructionArgument) {
            this.constructionArgument = constructionArgument;
            assertEquals(0, constructionArgument.stops);
        }
        @PostConstruct void start(InvocationContext call) throws Exception {
            assertEquals(1, constructionArgument.stops);
            initialized = call.getTarget();
            assertNull(call.getMethod());
            assertNull(call.getConstructor());
            assertThrows(IllegalStateException.class, call::getParameters);
            call.proceed();
        }
        @jakarta.interceptor.AroundInvoke Object invoke(InvocationContext call) throws Exception {
            assertSame(initialized, call.getTarget());
            return call.proceed();
        }
        @PreDestroy void stop(InvocationContext call) throws Exception {
            assertSame(initialized, call.getTarget());
            call.proceed();
        }
    }

    @Dependent @Tracked
    public static class Resource implements ResourceView {
        private boolean injected;
        private int starts;
        private int stops;
        @Inject void zInject() { injected = true; }
        @PostConstruct private void aStart() { assertTrue(injected); starts++; }
        @PreDestroy private void stop() { stops++; }
    }

    public interface ResourceView {}

    public interface Ticket { Object identity(); }
    public record IssuedTicket() implements Ticket {
        @Override public Object identity() { return this; }
    }

    @RequestScoped @Tracked
    public static class RequestResource {
        int stops;
        public RequestResource identity() { return this; }
        @PreDestroy void stop() { stops++; }
        @jakarta.enterprise.inject.Produces @RequestScoped @jakarta.inject.Named("ticket")
        Ticket ticket() { return new IssuedTicket(); }
    }

    @jakarta.inject.Singleton
    public static class RequestClient {
        @Inject RequestResource resource;
    }

    public interface ApplicationView { ApplicationResource identity(); }

    public interface LifecycleSetting { String value(); }
    public static final class FirstSetting implements LifecycleSetting {
        @Override public String value() { return "A"; }
    }
    public static final class SecondSetting implements LifecycleSetting {
        @Override public String value() { return "B"; }
    }

    @ApplicationScoped @Tracked
    public static class ApplicationResource implements ApplicationView {
        int stops;
        @Inject private Resource dependency;
        @Inject private LifecycleSetting setting;
        @Override public ApplicationResource identity() { return this; }
        public String generation() { return setting.value(); }
        @PreDestroy private void stop() { stops++; }

        @jakarta.enterprise.inject.Produces @ApplicationScoped @jakarta.inject.Named("applicationTicket")
        private Ticket ticket() {
            assertNotNull(dependency);
            return new IssuedTicket();
        }
    }

    @Dependent
    public static class ApplicationClient {
        @Inject ApplicationResource service;
        ApplicationResource seenOnShutdown;
        @PreDestroy void stop() { seenOnShutdown = service.identity(); }
    }

    @Dependent
    public static class ResourceOwner {
        final Resource direct;
        @Inject jakarta.enterprise.inject.Instance<Resource> lookup;
        int stops;

        @Inject ResourceOwner(Resource direct) { this.direct = direct; }

        @PreDestroy void stop() {
            assertEquals(0, direct.stops);
            stops++;
        }
    }

    @Dependent
    public static class FailingDestroy {
        @Inject Resource resource;
        int stops;

        @PreDestroy void stop() {
            assertEquals(0, resource.stops);
            stops++;
            throw new IllegalStateException("PreDestroy failed");
        }
    }

    @Test
    void contextualDestroyReleasesDependentsWhenPreDestroyThrows() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new com.guicedee.cdi.GuiceCDIModule());
            var container = injector.getInstance(BeanContainer.class);
            var bean = container.createInstance().select(FailingDestroy.class).getHandle().getBean();
            var creation = container.createCreationalContext(bean);
            var owner = bean.create(creation);
            bean.destroy(owner, creation);
            bean.destroy(owner, creation);
            assertEquals(1, owner.stops);
            assertEquals(1, owner.resource.stops);
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    public record StopEvent() {}
    public record SharedProduct() {}
    public record PreparedProduct() {}

    @Dependent
    public static class Callbacks {
        static final SharedProduct same = new SharedProduct();
        static final java.util.List<Resource> producerArguments = new java.util.ArrayList<>();
        static final java.util.List<Resource> disposerArguments = new java.util.ArrayList<>();
        static Resource observerArgument;
        static Callbacks observer, disposer;
        static int deliveries;
        int stops;

        @jakarta.enterprise.inject.Produces SharedProduct produce(Resource resource) {
            producerArguments.add(resource);
            return same;
        }
        @jakarta.enterprise.inject.Produces PreparedProduct prepare(SharedProduct retained, @TransientReference SharedProduct temporary) {
            assertSame(retained, temporary);
            assertEquals(0, producerArguments.getFirst().stops);
            assertEquals(0, producerArguments.getLast().stops);
            return new PreparedProduct();
        }

        void dispose(Resource resource, @jakarta.enterprise.inject.Disposes SharedProduct product) {
            assertSame(same, product);
            disposerArguments.add(resource);
            disposer = this;
        }
        private void notify(Resource resource, @jakarta.enterprise.event.Observes StopEvent event) {
            deliveries++;
            observerArgument = resource;
            observer = this;
            throw new IllegalStateException("Observer stopped");
        }
        @PreDestroy void stop() { stops++; }
    }

    private static void callbackLifecycle(BeanContainer container) {
        Callbacks.producerArguments.clear();
        Callbacks.disposerArguments.clear();
        // The same Java value can represent two distinct dependent producer invocations.
        var prepared = container.createInstance().select(PreparedProduct.class).getHandle();
        prepared.get();
        assertEquals(0, Callbacks.producerArguments.getFirst().stops);
        assertEquals(1, Callbacks.producerArguments.getLast().stops);
        assertEquals(1, Callbacks.disposerArguments.size());
        prepared.destroy();
        assertEquals(1, Callbacks.producerArguments.getFirst().stops);
        assertEquals(2, Callbacks.disposerArguments.size());
        Callbacks.producerArguments.clear();
        Callbacks.disposerArguments.clear();

        var event = container.getEvent().select(StopEvent.class);
        assertEquals("Observer stopped", assertThrows(IllegalStateException.class, () -> event.fire(new StopEvent())).getMessage());
        assertEquals(1, Callbacks.observer.stops);
        assertEquals(1, Callbacks.observerArgument.stops);

        var selection = container.createInstance().select(SharedProduct.class);
        var first = selection.getHandle();
        var second = selection.getHandle();
        assertSame(first.get(), second.get());
        first.destroy();
        first.destroy();
        assertEquals(1, Callbacks.disposerArguments.size());
        assertEquals(1, Callbacks.disposerArguments.getFirst().stops);
        assertEquals(1, Callbacks.disposer.stops);
        assertEquals(1, Callbacks.producerArguments.getFirst().stops);
        assertEquals(0, Callbacks.producerArguments.getLast().stops);
        // The second occurrence lives until injector shutdown.
    }

    @Dependent
    public static final class TransientClient {
        final Resource fromConstructor;
        final Resource retained;
        Resource fromInitializer;
        ApplicationResource shared;
        Resource singleton;

        @Inject TransientClient(@TransientReference Resource temporary, Resource retained) {
            assertEquals(0, temporary.stops);
            this.fromConstructor = temporary;
            this.retained = retained;
        }

        @Inject private void initialize(@TransientReference Resource temporary,
                                        @TransientReference ApplicationResource application,
                                        @TransientReference ResourceView scopedAlias) {
            assertEquals(1, fromConstructor.stops);
            assertEquals(0, temporary.stops);
            fromInitializer = temporary;
            shared = application.identity();
            singleton = (Resource) scopedAlias;
        }

        @PostConstruct private void ready() {
            assertEquals(1, fromInitializer.stops);
            assertEquals(0, retained.stops);
            assertEquals(0, shared.stops);
            assertEquals(0, singleton.stops);
        }
    }

    @Dependent
    public static class FailingInitializer {
        Resource child;
        @Inject private void fail(@TransientReference Resource child) {
            this.child = child;
            assertEquals(0, child.stops);
            throw new IllegalArgumentException("initializer failed");
        }
    }

    public static class FailingOwner {
        static Resource lastChild;
        @Inject FailingOwner(Resource child) {
            lastChild = child;
            throw new IllegalStateException("Cannot finish construction");
        }
    }

    public static class Plain {
        int starts;
        @PostConstruct private void start() { starts++; }
    }

    @Test void ordinaryPostConstructStillWorksWithJustTheAnnotationSpi() {
        assertEquals(1, Guice.createInjector().getInstance(Plain.class).starts);
    }

    @Test void failedApplicationCreationCanRetryWithANewCreationalContext() {
        var context = Guice.createInjector().getInstance(com.guicedee.cdi.CdiApplicationContext.class);
        class Creation implements CreationalContext<Object> {
            public void push(Object incomplete) {}
            public void release() {}
        }
        var bean = new Contextual<Object>() {
            int attempts;
            int destructions;
            CreationalContext<Object> released;
            public Object create(CreationalContext<Object> creation) {
                if (++attempts == 1) throw new IllegalStateException("first attempt");
                return new Object();
            }
            public void destroy(Object value, CreationalContext<Object> creation) {
                destructions++;
                released = creation;
            }
        };
        assertThrows(IllegalStateException.class, () -> context.get(bean, new Creation()));
        assertNull(context.get(bean));
        var creation = new Creation();
        var result = context.get(bean, creation);
        assertSame(result, context.get(bean));
        context.destroy(bean);
        context.destroy(bean);
        assertEquals(1, bean.destructions);
        assertSame(creation, bean.released);
        assertNull(context.get(bean));
    }

    @Test void explicitDestructionAndGuicedShutdownShareOneRegistration(@TempDir Path directory) throws Exception {
        Path log = directory.resolve("lifecycle.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--module-path", System.getProperty("jdk.module.path"), "--add-modules", "ALL-MODULE-PATH",
                "-DGUICEDEE_DISCOVERY_MODE=spi", "--module", "guiced.cdi.tests/" + getClass().getName())
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), () -> "timed out: " + readLog(log));
            assertEquals(0, process.exitValue(), () -> readLog(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String readLog(Path log) {
        try { return Files.readString(log); }
        catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    private static void requestLifecycle(com.google.inject.Injector injector) {
        var container = injector.getInstance(BeanContainer.class);
        var call = injector.getInstance(CallScoper.class);
        var instances = container.createInstance().select(RequestResource.class);
        assertThrows(ContextNotActiveException.class, () -> container.getContext(RequestScoped.class));
        var held = injector.getInstance(RequestClient.class).resource;
        assertSame(held, injector.getInstance(RequestResource.class));
        assertTrue(com.guicedee.cdi.CdiClientProxy.isProxy(held));
        assertThrows(ContextNotActiveException.class, held::identity);
        var vertx = Vertx.vertx();
        try {
            vertx.executeBlocking(() -> {
                call.enter();
                RequestResource recreated;
                try {
                    var tickets = container.createInstance().select(Ticket.class,
                            jakarta.enterprise.inject.literal.NamedLiteral.of("ticket"));
                    assertEquals(RequestScoped.class, tickets.getHandle().getBean().getScope());
                    var ticket = tickets.get();
                    assertSame(ticket, injector.getInstance(com.google.inject.Key.get(Ticket.class,
                            com.google.inject.name.Names.named("ticket"))));
                    var issued = ticket.identity();
                    tickets.destroy(ticket);
                    assertNotSame(issued, ticket.identity());
                    assertSame(ticket, tickets.get());

                    var bean = instances.getHandle().getBean();
                    var creation = container.createCreationalContext(bean);
                    var first = container.getContext(RequestScoped.class).get(bean, creation);
                    assertFalse(com.guicedee.cdi.CdiClientProxy.isProxy(first));
                    assertSame(first, held.identity());
                    call.enter();
                    try { assertSame(held, instances.get()); }
                    finally { call.exit(); }
                    assertEquals(0, first.stops);
                    bean.destroy(first, creation);
                    assertEquals(1, first.stops);
                    var staleHandle = instances.getHandle();
                    var second = staleHandle.get();
                    var secondTarget = second.identity();
                    instances.destroy(second);
                    assertEquals(1, secondTarget.stops);
                    recreated = held.identity();
                    staleHandle.destroy();
                    assertEquals(0, recreated.stops);
                    assertNotSame(first, recreated);
                } finally { call.exit(); }
                assertEquals(1, recreated.stops);
                assertThrows(ContextNotActiveException.class, held::identity);
                call.enter();
                try {
                    assertNotSame(recreated, held.identity());
                    var target = held.identity();
                    var bean = instances.getHandle().getBean();
                    bean.destroy(held, container.createCreationalContext(bean));
                    assertEquals(1, target.stops);
                    assertNotSame(target, held.identity());
                }
                finally { call.exit(); }
                return null;
            }).toCompletionStage().toCompletableFuture().join();
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().join();
        }
    }

    private static ApplicationResource applicationLifecycle(com.google.inject.Injector injector) {
        var container = injector.getInstance(BeanContainer.class);
        var instances = container.createInstance().select(ApplicationResource.class);
        var bean = instances.getHandle().getBean();
        var context = (AlterableContext) container.getContext(ApplicationScoped.class);
        var held = instances.get();
        assertSame(held, injector.getInstance(ApplicationResource.class));
        assertNull(context.get(bean));
        var original = held.identity();
        assertSame(original, context.get(bean));
        var alias = container.createInstance().select(ApplicationView.class,
                jakarta.enterprise.inject.literal.NamedLiteral.of("applicationAlias"));
        assertSame(original, alias.get().identity());
        alias.destroy(alias.get());
        assertEquals(1, original.stops);
        context.destroy(bean);
        assertNull(context.get(bean));

        var concurrent = java.util.stream.IntStream.range(0, 32).parallel()
                .mapToObj(i -> held.identity()).toList();
        var fresh = concurrent.getFirst();
        concurrent.forEach(target -> assertSame(fresh, target));
        assertNotSame(original, fresh);
        assertSame(fresh, alias.get().identity());
        var tickets = container.createInstance().select(Ticket.class,
                jakarta.enterprise.inject.literal.NamedLiteral.of("applicationTicket"));
        var ticket = tickets.get();
        var product = ticket.identity();
        tickets.destroy(ticket);
        assertNotSame(product, ticket.identity());
        return held;
    }

    public static void main(String[] args) throws Exception {
        try { run(); }
        catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
        System.exit(0);
    }

    private static void run() throws Exception {
        var context = IGuiceContext.instance();
        Resource previous = null;
        ApplicationResource previousReference = null;
        var settings = new java.util.concurrent.atomic.AtomicReference<Class<? extends LifecycleSetting>>();
        var failStartup = new java.util.concurrent.atomic.AtomicBoolean();
        ApplicationEvents.events.clear();
            IGuiceContext.registerModule(binder -> {
            binder.bind(LifecycleSetting.class).to(settings.get());
            binder.bind(Resource.class);
            binder.bind(ResourceView.class).to(Resource.class).in(com.google.inject.Scopes.SINGLETON);
            binder.bind(ApplicationView.class).annotatedWith(com.google.inject.name.Names.named("applicationAlias"))
                    .to(ApplicationResource.class);
            if (failStartup.get()) binder.addError("fixture-cdi-startup-failure");
        });
        for (int cycle = 0; cycle < 2; cycle++) {
            String generation = cycle == 0 ? "A" : "B";
            settings.set(cycle == 0 ? FirstSetting.class : SecondSetting.class);
            ApplicationEvents.events.clear();
            if (cycle == 1) {
                failStartup.set(true);
                try {
                    var failure = assertThrows(RuntimeException.class, context::inject);
                    assertTrue(failure.getCause().getMessage().contains("fixture-cdi-startup-failure"));
                    assertTrue(context.existingInjector().isEmpty());
                    assertEquals(List.of(), ApplicationEvents.events, "a failed start must not publish lifecycle events");
                } finally {
                    failStartup.set(false);
                }
            }
            var injector = context.inject();
            context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertEquals(List.of("initialized", "startup first", "startup second"), ApplicationEvents.events);
            var container = injector.getInstance(BeanContainer.class);
            assertThrows(com.google.inject.ProvisionException.class, () -> injector.getInstance(FailingOwner.class));
            var childOfFailedOwner = FailingOwner.lastChild;
            assertEquals(1, childOfFailedOwner.stops);
            var ownerHandle = container.createInstance().select(ResourceOwner.class).getHandle();
            var owner = ownerHandle.get();
            var acquired = owner.lookup.select(Resource.class).get();
            var early = owner.lookup.get();
            owner.lookup.destroy(early);
            ownerHandle.destroy();
            ownerHandle.destroy();
            assertEquals(1, owner.stops);
            assertEquals(1, owner.direct.stops);
            assertEquals(1, acquired.stops);
            assertEquals(1, early.stops);

            callbackLifecycle(container);
            assertEquals(cycle + 1, Callbacks.deliveries);
            var appReference = applicationLifecycle(injector);
            var appTarget = appReference.identity();
            assertEquals(generation, appReference.generation());
            if (previousReference != null) {
                assertThrows(ContextNotActiveException.class, previousReference::identity);
            }
            var transientHandle = container.createInstance().select(TransientClient.class).getHandle();
            var client = transientHandle.get();
            assertSame(appTarget, client.shared);
            transientHandle.destroy();
            assertEquals(1, client.retained.stops);
            assertEquals(1, client.fromConstructor.stops);
            assertEquals(1, client.fromInitializer.stops);
            assertEquals(0, appTarget.stops);
            assertEquals(0, client.singleton.stops);

            var failure = new FailingInitializer();
            assertThrows(com.google.inject.ProvisionException.class, () -> injector.injectMembers(failure));
            assertEquals(1, failure.child.stops);

            var appClient = injector.getInstance(ApplicationClient.class);
            requestLifecycle(injector);
            var instances = injector.getInstance(BeanContainer.class).createInstance().select(Resource.class);
            var released = instances.get();
            var live = instances.get();
            assertNotSame(previous, live);
            assertEquals(1, live.starts);
            assertEquals(1, released.starts);
            instances.destroy(released);
            assertEquals(1, released.stops);
            assertEquals(0, live.stops);
            context.destroy();
            context.destroy();
            assertEquals(List.of("initialized", "startup first", "startup second", "shutdown first", "shutdown second",
                    "before destroyed", "application bean destroyed", "destroyed", "dependent observer destroyed"),
                    ApplicationEvents.events);
            assertEquals(1, owner.direct.stops);
            assertEquals(1, acquired.stops);
            assertEquals(1, early.stops);
            assertEquals(1, childOfFailedOwner.stops);
            assertEquals(1, failure.child.stops);
            assertEquals(1, client.fromConstructor.stops);
            assertEquals(1, client.fromInitializer.stops);
            assertEquals(2, Callbacks.disposerArguments.size());
            assertEquals(1, Callbacks.disposerArguments.getLast().stops);
            assertEquals(1, Callbacks.disposer.stops);
            assertEquals(1, Callbacks.producerArguments.getLast().stops);
            assertSame(appTarget, appClient.seenOnShutdown);
            assertEquals(1, appTarget.stops);
            assertThrows(ContextNotActiveException.class, appReference::identity);
            assertEquals(1, live.stops);
            assertEquals(1, released.stops);
            if (previous != null) assertEquals(1, previous.stops);
            previous = live;
            previousReference = appReference;
        }
    }
}
