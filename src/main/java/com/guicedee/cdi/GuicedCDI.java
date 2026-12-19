// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.guicedee.client.IGuiceContext;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.enterprise.util.TypeLiteral;

import java.lang.annotation.Annotation;
import java.util.Iterator;

/**
 * A minimal implementation of Jakarta CDI that delegates to Guiced's CDI implementation.
 * This class is used to bridge between Jakarta CDI and Guiced's CDI implementation.
 */
public class GuicedCDI extends CDI<Object> {

    private static final GuicedCDI INSTANCE = new GuicedCDI();

    /**
     * Gets the singleton instance of GuicedCDI.
     *
     * @return The singleton instance
     */
    public static GuicedCDI getInstance() {
        return INSTANCE;
    }

    /**
     * Private constructor to enforce singleton pattern.
     */
    private GuicedCDI() {
        // Private constructor to enforce singleton pattern
    }

    @Override
    public BeanManager getBeanManager() {
        // Return the concrete implementation of GuiceCDIBeanManagerAdapter
        return IGuiceContext.get(GuiceCDIBeanManagerAdapterImpl.class);
    }

    @Override public <U> Instance<U> select(Class<U> subtype, Annotation... qualifiers) {
        return root().select(subtype, qualifiers);
    }
    @Override public <U> Instance<U> select(TypeLiteral<U> subtype, Annotation... qualifiers) {
        return root().select(subtype, qualifiers);
    }
    @Override public Instance<Object> select(Annotation... qualifiers) {
        return root().select(qualifiers);
    }
    @Override public boolean isUnsatisfied() { return root().isUnsatisfied(); }
    @Override public boolean isAmbiguous() { return root().isAmbiguous(); }
    @Override public void destroy(Object instance) { root().destroy(instance); }
    @Override public Handle<Object> getHandle() { return root().getHandle(); }
    @Override public Iterable<? extends Handle<Object>> handles() { return root().handles(); }
    @Override public Object get() { return root().get(); }
    @Override public Iterator<Object> iterator() { return root().iterator(); }

    private Instance<Object> root() {
        return ((GuiceCDIBeanManagerAdapter) getBeanManager()).cdiRoot;
    }
}
