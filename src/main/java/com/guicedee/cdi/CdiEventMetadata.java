// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.inject.spi.EventMetadata;
import jakarta.enterprise.inject.spi.InjectionPoint;

import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Set;

record CdiEventMetadata(Type getType, Set<Annotation> getQualifiers, InjectionPoint getInjectionPoint) implements EventMetadata {
    CdiEventMetadata {
        getQualifiers = Set.copyOf(getQualifiers);
    }
}
