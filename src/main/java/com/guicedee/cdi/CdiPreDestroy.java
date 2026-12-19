// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Key;
import com.google.inject.Injector;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;

/** Drains the active CDI injector before Guiced releases its services. */
public final class CdiPreDestroy implements IGuicePreDestroy<CdiPreDestroy> {
    @Override public void onDestroy() {
        IGuiceContext.instance().existingInjector().ifPresent(injector -> {
            var application = existing(injector, CdiApplicationContext.class);
            var lifecycle = existing(injector, CdiLifecycle.class);
            if (application != null) application.shutdown(existing(injector, CdiObservers.class), lifecycle);
            else if (lifecycle != null) lifecycle.destroyAll(() -> {});
        });
    }

    private static <T> T existing(Injector injector, Class<T> type) {
        var binding = injector.getExistingBinding(Key.get(type));
        return binding == null ? null : binding.getProvider().get();
    }
}
