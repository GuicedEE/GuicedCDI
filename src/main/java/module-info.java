// SPDX-License-Identifier: Apache-2.0
import com.google.inject.gee.BindScopeProvider;
import com.google.inject.gee.InjectionPointProvider;
import com.guicedee.cdi.GuiceCDIModule;
import com.guicedee.cdi.GuiceCDIProviderImpl;
import com.guicedee.cdi.ICDIProvider;
import com.guicedee.cdi.implementations.*;
import com.guicedee.client.services.lifecycle.IGuiceModule;

module com.guicedee.cdi {
    exports com.guicedee.cdi;

    requires transitive com.guicedee.client;
    requires io.smallrye.mutiny;
    requires jakarta.cdi;
    requires jakarta.el;
    requires java.xml;

    provides com.guicedee.client.services.lifecycle.IOnCallScopeExit with com.guicedee.cdi.CdiRequestContext.OnExit;
    provides com.guicedee.client.services.lifecycle.IGuicePostStartup with com.guicedee.cdi.CdiPostStartup;
    provides ICDIProvider with
            GuiceCDIProviderImpl;
    provides com.guicedee.client.services.lifecycle.IGuiceConfigurator with GuiceCDIModule;
    provides com.guicedee.client.services.lifecycle.IGuicePreDestroy with com.guicedee.cdi.CdiPreDestroy;
    provides IGuiceModule with
            GuiceCDIModule;
    provides com.google.inject.gee.ProviderAdapter with
            JakartaProviderAdapter;
    provides BindScopeProvider with
            BindScopeProvision;
    provides InjectionPointProvider with
            InjectionPointProvision;
    provides com.google.inject.gee.BindingAnnotationProvider with
            BindingAnnotationsProvision;
    provides com.google.inject.gee.NamedAnnotationProvider with
            NamedAnnotationProvision;
    provides com.google.inject.gee.InjectorAnnotationsProvider with
            InjectorAnnotationsProvision;
    provides com.google.inject.gee.ScopeAnnotationProvider with
            ScopeAnnotationProvision;

    uses ICDIProvider;
    uses jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
    provides jakarta.enterprise.inject.build.compatible.spi.BuildServices with com.guicedee.cdi.BceAnnotations;
}
