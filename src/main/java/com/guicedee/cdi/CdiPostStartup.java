// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Key;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.lifecycle.IGuicePostStartup;
import io.smallrye.mutiny.Uni;

import java.util.List;

/** Publishes application initialization before the Guiced runtime starts accepting work. */
public final class CdiPostStartup implements IGuicePostStartup<CdiPostStartup> {
    @Override public List<Uni<Boolean>> postLoad() {
        var injector = IGuiceContext.instance().existingInjector().orElseThrow();
        var observers = injector.getExistingBinding(Key.get(CdiObservers.class));
        if (observers == null) return List.of();
        var dependencies = injector.getExistingBinding(Key.get(CdiDependencyBindings.class));
        if (dependencies != null) dependencies.getProvider().get().validate(injector);
        var producers = injector.getExistingBinding(Key.get(ProducerMethods.class));
        if (producers != null) producers.getProvider().get().validateDisposers(injector);
        var application = injector.getInstance(CdiApplicationContext.class);
        var vertx = getVertx();
        return List.of(Uni.createFrom().completionStage(() -> vertx.executeBlocking(() -> {
            application.start(observers.getProvider().get());
            return true;
        }, false).toCompletionStage()));
    }

    @Override public Integer sortOrder() { return Integer.MIN_VALUE; }
}
