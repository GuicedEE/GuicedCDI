// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.spi.Context;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import java.lang.annotation.Annotation;

/** CDI lookup for the Guice NO_SCOPE binding. A dependent context never retains an instance. */
enum DependentContext implements Context {
    INSTANCE;

    @Override public Class<? extends Annotation> getScope() { return Dependent.class; }
    @Override public boolean isActive() { return true; }
    @Override public <T> T get(Contextual<T> bean) { return null; }
    @Override public <T> T get(Contextual<T> bean, CreationalContext<T> creation) {
        return creation == null ? null : bean.create(creation);
    }
}
