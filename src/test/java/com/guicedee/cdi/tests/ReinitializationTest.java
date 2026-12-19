// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.tests;

import com.google.inject.name.Names;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.cdi.tests.ResetProbe.ResetMarker;
import com.guicedee.cdi.tests.ResetProbe.ResetService;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Shutdown;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Destroy and re-initialize CDI in one JVM. The scenarios run in child JVMs because the Guiced context, Vert.x and the
 * call scope are process-wide. The build-compatible extension is compiled at test time into an unnamed-module
 * directory, so only the child JVM that asks for it activates the extension pipeline.
 */
public class ReinitializationTest {
    /** Observes the application lifecycle of the active generation. */
    @ApplicationScoped
    public static class GenerationObserver {
        void started(@Observes Startup event) { ResetProbe.events.add("startup:" + ResetProbe.generation); }
        void stopped(@Observes Shutdown event) { ResetProbe.events.add("shutdown:" + ResetProbe.generation); }
    }

    /** Configured by the module the generation registers. */
    @ApplicationScoped
    public static class ConfiguredApplication {
        @Inject ResetService service;
        public String name() { return service.name(); }
        public ConfiguredApplication self() { return this; }
        @PreDestroy void stop() { ResetProbe.bump(ResetProbe.disposed, "application:" + service.name()); }
    }

    @RequestScoped
    public static class ConfiguredRequest {
        @Inject ResetService service;
        public String name() { return service.name(); }
        public ConfiguredRequest self() { return this; }
        @jakarta.annotation.PostConstruct void start() { ResetProbe.bump(ResetProbe.created, "request:" + service.name()); }
        @PreDestroy void stop() { ResetProbe.bump(ResetProbe.disposed, "request:" + service.name()); }
    }

    public static class Index implements IGuiceDiscovery<Index> {
        // Only the child JVMs of this class discover the reset fixtures; the other tests share the module.
        public List<Class<?>> classes() {
            return System.getProperty("guiced.cdi.reset.fixture") == null ? List.of()
                    : List.of(GenerationObserver.class, ConfiguredApplication.class, ConfiguredRequest.class);
        }
    }

    private static final String EXTENSION = """
            package reset.ext;

            import com.guicedee.cdi.tests.ResetProbe;
            import com.guicedee.cdi.tests.ResetProbe.ResetMarker;
            import jakarta.enterprise.context.ApplicationScoped;
            import jakarta.enterprise.inject.Instance;
            import jakarta.enterprise.inject.build.compatible.spi.*;
            import jakarta.enterprise.inject.build.compatible.spi.Parameters;

            public class ResetExtension implements BuildCompatibleExtension {
                public ResetExtension() { ResetProbe.extensions.incrementAndGet(); }

                @Synthesis
                public void synthesize(SyntheticComponents components) {
                    String generation = ResetProbe.generation;
                    ResetProbe.phases.add("synthesis:" + generation);
                    if (generation == null) return;
                    components.addBean(ResetMarker.class).type(ResetMarker.class).scope(ApplicationScoped.class)
                            .withParam("generation", generation).createWith(Creator.class).disposeWith(Disposer.class);
                }

                public static class Creator implements SyntheticBeanCreator<ResetMarker> {
                    public ResetMarker create(Instance<Object> lookup, Parameters parameters) {
                        String generation = parameters.get("generation", String.class);
                        ResetProbe.bump(ResetProbe.created, "marker:" + generation);
                        return () -> generation;
                    }
                }

                public static class Disposer implements SyntheticBeanDisposer<ResetMarker> {
                    public void dispose(ResetMarker instance, Instance<Object> lookup, Parameters parameters) {
                        ResetProbe.bump(ResetProbe.disposed, "marker:" + instance.generation());
                    }
                }
            }
            """;

    private Path compileExtension(Path directory) throws Exception {
        var sources = directory.resolve("src/reset/ext");
        Files.createDirectories(sources);
        Files.writeString(sources.resolve("ResetExtension.java"), EXTENSION);
        var classes = Files.createDirectories(directory.resolve("ext"));
        var services = Files.createDirectories(classes.resolve("META-INF/services"));
        Files.writeString(services.resolve("jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension"), "reset.ext.ResetExtension\n");
        run(directory, directory.resolve("javac.log"), Path.of(System.getProperty("java.home"), "bin", "javac").toString(),
                "--module-path", System.getProperty("jdk.module.path"), "--add-modules", "ALL-MODULE-PATH",
                "--add-exports", "guiced.cdi.tests/com.guicedee.cdi.tests=ALL-UNNAMED", "-proc:none",
                "-d", classes.toString(), sources.resolve("ResetExtension.java").toString());
        return classes;
    }

    private static void run(Path directory, Path log, String... command) throws Exception {
        var process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), () -> "timed out: " + read(log));
            assertEquals(0, process.exitValue(), () -> read(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void scenario(Path directory, String name, Path extension) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var command = new ArrayList<>(List.of(java, "--module-path", System.getProperty("jdk.module.path"),
                "--add-modules", "ALL-MODULE-PATH", "-DGUICEDEE_DISCOVERY_MODE=spi", "-Dguiced.cdi.reset.fixture=true"));
        if (extension != null) command.addAll(List.of("--class-path", extension.toString()));
        command.addAll(List.of("--module", "guiced.cdi.tests/" + getClass().getName(), name));
        run(directory, directory.resolve(name + ".log"), command.toArray(String[]::new));
    }

    @Test void extensionMetadataAndObserversAreFreshInEachCycle(@TempDir Path directory) throws Exception {
        scenario(directory, "extension", compileExtension(directory));
    }

    @Test void configurationApplicationAndRequestStateDoNotCrossCycles(@TempDir Path directory) throws Exception {
        scenario(directory, "configuration", null);
    }

    @Test void requestOpenAcrossFailedStartAndRestartIsNotSharedWithTheNewCycle(@TempDir Path directory) throws Exception {
        scenario(directory, "open-request", null);
    }

    private static String read(Path log) {
        try { return Files.readString(log); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    // ---- child JVM ----

    public static void main(String[] args) {
        try {
            switch (args[0]) {
                case "extension" -> extension();
                case "configuration" -> configuration();
                case "open-request" -> openRequest();
                default -> throw new IllegalArgumentException(args[0]);
            }
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    private static final AtomicBoolean FAIL = new AtomicBoolean();

    private static void register() {
        IGuiceContext.registerModule(binder -> {
            binder.bind(ResetService.class).to("B".equals(ResetProbe.generation) ? ResetProbe.ServiceB.class : ResetProbe.ServiceA.class);
            // The shared discovery index also lists the BeanLifecycleTest fixtures, which need these bindings.
            binder.bind(BeanLifecycleTest.LifecycleSetting.class).to("B".equals(ResetProbe.generation)
                    ? BeanLifecycleTest.SecondSetting.class : BeanLifecycleTest.FirstSetting.class);
            binder.bind(BeanLifecycleTest.Resource.class);
            binder.bind(BeanLifecycleTest.ResourceView.class).to(BeanLifecycleTest.Resource.class).in(com.google.inject.Scopes.SINGLETON);
            binder.bind(BeanLifecycleTest.ApplicationView.class).annotatedWith(Names.named("applicationAlias"))
                    .to(BeanLifecycleTest.ApplicationResource.class);
            if (FAIL.get()) binder.addError("fixture-reset-startup-failure");
        });
    }

    private static com.google.inject.Injector start(IGuiceContext context) throws Exception {
        var injector = context.inject();
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
        return injector;
    }

    private static void failedStart(IGuiceContext context) {
        FAIL.set(true);
        try {
            var failure = assertThrows(RuntimeException.class, context::inject);
            assertTrue(String.valueOf(failure.getCause()).contains("fixture-reset-startup-failure"), String.valueOf(failure));
            assertTrue(context.existingInjector().isEmpty());
        } finally {
            FAIL.set(false);
        }
    }

    private static void extension() throws Exception {
        var context = IGuiceContext.instance();
        register();
        ResetMarker held = null;
        int attempts = 0;
        // A, a failed B attempt, B, then a dormant extension: nothing contributed by A or B survives.
        for (var generation : new String[]{"A", "B", "dormant"}) {
            ResetProbe.generation = "dormant".equals(generation) ? null : generation;
            ResetProbe.events.clear();
            ResetProbe.created.clear();
            ResetProbe.disposed.clear();
            if (generation.equals("B")) {
                failedStart(context);
                attempts++;
                assertEquals(List.of(), ResetProbe.events, "a failed start publishes no observer events");
                assertEquals(0, ResetProbe.count(ResetProbe.created, "marker:B"), "a failed start creates no extension beans");
            }
            var injector = start(context);
            attempts++;
            assertEquals(attempts, ResetProbe.extensions.get(), "each deployment constructs its own extension instance");
            assertEquals("synthesis:" + ResetProbe.generation, ResetProbe.phases.getLast());
            assertEquals(List.of("startup:" + ResetProbe.generation), ResetProbe.events);
            var application = injector.getInstance(ConfiguredApplication.class);
            var applicationName = application.name();
            if (ResetProbe.generation == null) {
                assertTrue(CDI.current().select(ResetMarker.class).isUnsatisfied(), "dormant cycle still sees extension metadata");
                assertEquals("A", application.name());
                assertThrows(ContextNotActiveException.class, held::generation);
            } else {
                var marker = CDI.current().select(ResetMarker.class);
                assertFalse(marker.isUnsatisfied());
                assertEquals(generation, marker.get().generation());
                assertEquals(generation, application.name());
                assertEquals(1, ResetProbe.count(ResetProbe.created, "marker:" + generation));
                if (held != null) assertThrows(ContextNotActiveException.class, held::generation);
                held = marker.get();
                assertEquals(generation, held.generation());
            }
            context.destroy();
            context.destroy();
            assertEquals(ResetProbe.generation == null ? List.of("startup:null", "shutdown:null")
                    : List.of("startup:" + generation, "shutdown:" + generation), ResetProbe.events);
            assertEquals(1, ResetProbe.count(ResetProbe.disposed, "application:" + applicationName),
                    "application scope disposed exactly once");
            if (ResetProbe.generation != null) {
                assertEquals(1, ResetProbe.count(ResetProbe.disposed, "marker:" + generation), "synthetic bean disposed once");
            }
            assertTrue(context.existingInjector().isEmpty());
        }
    }

    private static void configuration() throws Exception {
        var context = IGuiceContext.instance();
        register();
        ConfiguredApplication held = null;
        for (var generation : new String[]{"A", "B", "A"}) {
            ResetProbe.generation = generation;
            ResetProbe.events.clear();
            var injector = start(context);
            var current = injector.getInstance(ConfiguredApplication.class);
            assertEquals(generation, current.name());
            assertEquals(generation, CDI.current().select(ConfiguredApplication.class).get().name());
            var target = current.self();
            assertSame(target, CDI.current().select(ConfiguredApplication.class).get().self());
            if (held != null) assertThrows(ContextNotActiveException.class, held::name);
            held = current;
            assertEquals(List.of("startup:" + generation), ResetProbe.events);
            context.destroy();
            assertEquals(List.of("startup:" + generation, "shutdown:" + generation), ResetProbe.events);
        }
        assertEquals(2, ResetProbe.count(ResetProbe.disposed, "application:A"));
        assertEquals(1, ResetProbe.count(ResetProbe.disposed, "application:B"));
    }

    private static <T> T on(Context context, Callable<T> task) throws Exception {
        var result = new CompletableFuture<T>();
        context.runOnContext(unused -> {
            try { result.complete(task.call()); }
            catch (Throwable failure) { result.completeExceptionally(failure); }
        });
        return result.get(30, TimeUnit.SECONDS);
    }

    private static void openRequest() throws Exception {
        var context = IGuiceContext.instance();
        register();
        var call = new CallScoper(); // Context locals must be registered before a Vert.x context exists.
        var vertx = Vertx.vertx();
        try {
            Context caller = vertx.getOrCreateContext();
            ResetProbe.generation = "A";
            var injectorA = start(context);
            var requestA = on(caller, () -> {
                call.enter();
                var proxy = injectorA.getInstance(ConfiguredRequest.class);
                assertEquals("A", proxy.name());
                return proxy;
            });
            assertEquals(1, ResetProbe.count(ResetProbe.created, "request:A"));
            // The application stops while the caller's request is still open, and the next start fails.
            context.destroy();
            assertEquals(1, ResetProbe.count(ResetProbe.disposed, "request:A"), "destroy tears down the open request of its own generation");
            ResetProbe.generation = "B";
            failedStart(context);
            assertEquals(1, ResetProbe.count(ResetProbe.disposed, "request:A"), "a failed start does not touch the open request again");
            on(caller, () -> { assertTrue(call.isStartedScope()); return null; });
            var injectorB = start(context);
            var seenByB = on(caller, () -> {
                var proxy = injectorB.getInstance(ConfiguredRequest.class);
                return proxy.name();
            });
            assertEquals("B", seenByB, "the new generation must not receive the old generation's request instance");
            on(caller, () -> { call.exit(); return null; });
            assertEquals(1, ResetProbe.count(ResetProbe.disposed, "request:A"), "the old request is disposed exactly once");
            assertEquals(1, ResetProbe.count(ResetProbe.disposed, "request:B"), "the new request is disposed exactly once");
            // A fresh call in B.
            var fresh = on(caller, () -> {
                call.enter();
                try { return injectorB.getInstance(ConfiguredRequest.class).name(); }
                finally { call.exit(); }
            });
            assertEquals("B", fresh);
            assertEquals(2, ResetProbe.count(ResetProbe.created, "request:B"));
            assertEquals(2, ResetProbe.count(ResetProbe.disposed, "request:B"));
            assertEquals(1, ResetProbe.count(ResetProbe.disposed, "request:A"));
            assertNotNull(requestA);
            context.destroy();
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().join();
        }
    }
}
