// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi.implementations;

import com.google.inject.Provider;
import com.google.inject.gee.ProviderAdapter;

public final class JakartaProviderAdapter implements ProviderAdapter {
    private interface JakartaProvider<T> extends Provider<T>, jakarta.inject.Provider<T> {}

    @Override
    public Class<?> providerType() {
        return jakarta.inject.Provider.class;
    }

    @Override
    public <T> Provider<T> adapt(Provider<T> provider) {
        return (JakartaProvider<T>) provider::get;
    }
}
