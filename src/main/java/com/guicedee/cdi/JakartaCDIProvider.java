// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.inject.spi.CDI;
import jakarta.enterprise.inject.spi.CDIProvider;

/**
 * Implementation of Jakarta CDIProvider that provides access to the Guiced CDI implementation.
 * This class is used to bridge between Jakarta CDI and Guiced's CDI implementation.
 */
public class JakartaCDIProvider implements CDIProvider {

    /**
     * Gets the CDI instance.
     *
     * @return The CDI instance
     */
    @Override
    public CDI<Object> getCDI() {
        return GuicedCDI.getInstance();
    }
}
