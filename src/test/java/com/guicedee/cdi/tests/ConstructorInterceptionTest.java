// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.tests;

import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.Scopes;
import com.google.inject.name.Names;
import com.guicedee.cdi.GuiceCDIModule;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Scope;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.spi.BeanContainer;
import jakarta.enterprise.inject.spi.InterceptionType;
import java.lang.annotation.Repeatable;
import java.util.Set;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.interceptor.*;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

public class ConstructorInterceptionTest {
    @InterceptorBinding @Retention(RetentionPolicy.RUNTIME) @Repeatable(Labels.class)
    public @interface Label { String value(); }
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Labels { Label[] value(); }

    @InterceptorBinding @Retention(RetentionPolicy.RUNTIME) @Label("audit") @Label("count")
    public @interface Counted {}

    @Scope @Retention(RetentionPolicy.RUNTIME)
    public @interface BatchScope {}

    @Dependent
    public static class Ingredients {
        @Produces @Named("ingredients")
        List<String> ingredients(@Named("seed") String seed) { return List.of(seed); }

        @Produces @BatchScope @Named("batch-id")
        Object batchId() { return new Object(); }
    }

    @Dependent @Counted
    public static class Batch {
        private final List<String> ingredients;
        @Inject Batch(@Named("ingredients") List<String> ingredients) { this.ingredients = ingredients; }
        public String label() { return ingredients.getFirst(); }

        @AroundInvoke private Object labelCall(InvocationContext context) throws Exception {
            assertSame(this, context.getTarget());
            assertSame(this, context.getContextData().get("batch"));
            assertEquals("label", context.getMethod().getName());
            return context.proceed() + "-label";
        }
    }

    @Interceptor @Counted @Priority(5)
    public static class CountCalls {
        private int calls;

        @AroundConstruct void construct(InvocationContext context) throws Exception {
            calls++;
            context.proceed();
        }

        @AroundInvoke Object invoke(InvocationContext context) throws Exception {
            context.getContextData().put("batch", context.getTarget());
            return context.proceed() + "-" + ++calls;
        }
    }

    @Test void sharesOneInterceptorPerTargetAcrossConstructionAndBusinessCalls() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule(), binder -> {
                binder.bind(String.class).annotatedWith(Names.named("seed")).toInstance("rye");
                binder.bindScope(BatchScope.class, Scopes.SINGLETON);
            });
            var first = injector.getInstance(Batch.class);
            var second = injector.getInstance(Batch.class);
            assertEquals("rye-label-2", first.label());
            assertEquals("rye-label-2", second.label());
            assertEquals("rye-label-3", CompletableFuture.supplyAsync(first::label).join());
            var batchId = injector.getProvider(Key.get(Object.class, Names.named("batch-id")));
            assertSame(batchId.get(), batchId.get());
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    @Dependent
    public static class ManualInvocation {
        @Inject BeanContainer container;

        @AroundInvoke Object invoke(InvocationContext context) throws Exception {
            var binding = Batch.class.getAnnotation(Counted.class);
            var descriptor = container.resolveInterceptors(InterceptionType.AROUND_INVOKE, binding).getFirst();
            assertSame(descriptor, container.resolveInterceptors(InterceptionType.AROUND_CONSTRUCT, binding).getFirst());
            assertEquals(CountCalls.class, descriptor.getBeanClass());
            assertTrue(descriptor.getInterceptorBindings().containsAll(Set.of(Counted.class.getAnnotationsByType(Label.class))));
            assertFalse(descriptor.intercepts(InterceptionType.PRE_DESTROY));
            return invokeDescriptor(descriptor, context);
        }

        private <T> Object invokeDescriptor(jakarta.enterprise.inject.spi.Interceptor<T> descriptor,
                                            InvocationContext context) throws Exception {
            var creation = container.createCreationalContext(descriptor);
            var instance = descriptor.create(creation);
            try {
                return descriptor.intercept(InterceptionType.AROUND_INVOKE, instance, context);
            } finally {
                descriptor.destroy(instance, creation);
            }
        }

        public String echo(String input) { return input; }
    }

    @Test void resolvesAndInvokesTheDiscoveredInterceptorUsingTheCallersContext() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule());
            var target = injector.getInstance(ManualInvocation.class);
            assertEquals("hello-1", target.echo("hello"));
            var container = injector.getInstance(BeanContainer.class);
            var counted = Batch.class.getAnnotation(Counted.class);
            assertThrows(IllegalArgumentException.class, () -> container.resolveInterceptors(InterceptionType.AROUND_INVOKE));
            assertThrows(IllegalArgumentException.class, () -> container.resolveInterceptors(InterceptionType.AROUND_INVOKE, counted, counted));
            assertThrows(IllegalArgumentException.class, () -> container.resolveInterceptors(InterceptionType.AROUND_INVOKE,
                    Batch.class.getAnnotation(Dependent.class)));
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }

    @InterceptorBinding @Retention(RetentionPolicy.RUNTIME)
    public @interface Rewrite {}

    @Dependent
    public static final class Subject {
        final String argument;
        @Inject Integer member;
        @Inject @Rewrite Subject(String argument) { this.argument = argument; }
    }

    @Interceptor @Priority(5) @Rewrite
    public static class RewriteArgument {
        @AroundConstruct public void rewrite(InvocationContext context) throws Exception {
            assertNull(context.getTarget());
            assertArrayEquals(new Object[]{"original"}, context.getParameters());
            assertThrows(IllegalArgumentException.class, () -> context.setParameters(new Object[]{42}));
            context.setParameters(new Object[]{"replacement"});
            assertNull(context.proceed());
            assertNull(((Subject) context.getTarget()).member);
        }
    }

    @Test void spiOnlyInterceptorCanReplaceAnInjectedArgumentOnAFinalBean() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var injector = Guice.createInjector(new GuiceCDIModule(), binder -> {
                binder.bind(String.class).toInstance("original");
                binder.bind(Integer.class).toInstance(42);
            });
            var subject = injector.getInstance(BeanContainer.class).createInstance().select(Subject.class).get();
            assertEquals("replacement", subject.argument);
            assertEquals(42, subject.member);
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }
}
