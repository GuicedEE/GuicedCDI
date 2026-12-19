// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.implementations;

import com.google.inject.gee.BindScopeProvider;
import com.google.inject.Binder;

import static com.google.inject.Scopes.NO_SCOPE;
import static com.google.inject.Scopes.SINGLETON;

/**
 * Maps CDI scope annotations to the corresponding Guice scopes.
 */
public class BindScopeProvision implements BindScopeProvider {
    /**
     * Registers the built-in scope bindings.
     *
     * @param binder The Guice binder to configure
     */
    @Override
    public void bindScope(Binder binder) {
        com.guicedee.cdi.CdiRequestContext.configure(binder);
        binder.bindScope(jakarta.inject.Singleton.class, SINGLETON);
        com.guicedee.cdi.CdiApplicationContext.configure(binder);
        binder.bindScope(jakarta.enterprise.context.Dependent.class, NO_SCOPE);
    }
}
