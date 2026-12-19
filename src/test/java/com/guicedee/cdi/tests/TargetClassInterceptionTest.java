// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.tests;

import com.google.inject.Guice;
import com.guicedee.cdi.GuiceCDIModule;
import jakarta.enterprise.context.Dependent;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.InvocationContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class TargetClassInterceptionTest {
    static class Parent {
        @AroundInvoke protected Object replaced(InvocationContext context) {
            throw new AssertionError("Overridden callback was invoked");
        }
    }

    static class Retrying extends Parent {
        @Override protected Object replaced(InvocationContext context) {
            throw new AssertionError("Unannotated override was invoked as a callback");
        }

        @AroundInvoke private Object intercept(InvocationContext context) throws Exception {
            try {
                return context.proceed();
            } catch (IllegalStateException firstAttempt) {
                return context.proceed();
            }
        }
    }

    @Dependent
    public static class Echo extends Retrying {
        @AroundInvoke private Object intercept(InvocationContext context) throws Exception {
            if (context.getContextData().put("retried", true) == null) throw new IllegalStateException();
            context.setParameters(new Object[]{"retried " + context.getParameters()[0]});
            return context.proceed();
        }

        public String echo(String value) { return value; }
    }

    @Test void inheritedTargetCallbackRetriesTheRemainingChainWithoutABinding() {
        String previous = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        try {
            var target = Guice.createInjector(new GuiceCDIModule()).getInstance(Echo.class);
            assertEquals("retried hello", target.echo("hello"));
            assertEquals("retried again", target.echo("again"));
        } finally {
            if (previous == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", previous);
        }
    }
}
