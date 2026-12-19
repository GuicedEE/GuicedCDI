// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Singleton;
import com.guicedee.client.IGuiceContext;
import jakarta.enterprise.inject.spi.ObserverMethod;

import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Set;

/**
 * Concrete implementation of the GuiceCDIBeanManagerAdapter.
 * This class provides a complete implementation of the Jakarta CDI BeanManager interface.
 */
@Singleton
public class GuiceCDIBeanManagerAdapterImpl extends GuiceCDIBeanManagerAdapter {

    /**
     * Constructs a new GuiceCDIBeanManagerAdapterImpl.
     */
    public GuiceCDIBeanManagerAdapterImpl() {
        this(IGuiceContext.get(GuiceCDIBeanManager.class));
    }

    @com.google.inject.Inject
    public GuiceCDIBeanManagerAdapterImpl(GuiceCDIBeanManager manager) {
        super(manager);
    }

    @Override
    public <T> Set<ObserverMethod<? super T>> resolveObserverMethods(T event, Annotation... qualifiers) {
        return super.resolveObserverMethods(event, qualifiers);
    }

    /**
     * Checks if an event matches the required type and qualifiers.
     *
     * @param eventType The event type
     * @param eventQualifiers The event qualifiers
     * @param observedEventType The observed event type
     * @param observedEventQualifiers The observed event qualifiers
     * @return true if the event matches, false otherwise
     */
    @Override
    public boolean isMatchingEvent(
            Type eventType,
            Set<Annotation> eventQualifiers,
            Type observedEventType,
            Set<Annotation> observedEventQualifiers) {
        return CdiEvent.matchesObservedType(eventType, observedEventType)
                && withExtensions(() -> CdiCallbackMethod.matchesQualifiers(eventQualifiers, observedEventQualifiers));
    }
}
