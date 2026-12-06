package com.guicedee.cdi;

import com.google.inject.Key;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;

/** Drains the active CDI injector before Guiced releases its services. */
public final class CdiPreDestroy implements IGuicePreDestroy<CdiPreDestroy> {
    @Override public void onDestroy() {
        IGuiceContext.instance().existingInjector().ifPresent(injector -> {
            var application = injector.getExistingBinding(Key.get(CdiApplicationContext.class));
            var lifecycle = injector.getExistingBinding(Key.get(CdiLifecycle.class));
            try {
                // Managed pre-destroy callbacks may still call already-live application services.
                if (lifecycle != null) lifecycle.getProvider().get().destroyAll();
            } finally {
                if (application != null) application.getProvider().get().close();
            }
        });
    }
}
