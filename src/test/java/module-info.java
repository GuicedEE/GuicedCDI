// SPDX-License-Identifier: Apache-2.0
open module guiced.cdi.tests {
    requires com.guicedee.cdi;
    requires jakarta.cdi;
    requires org.junit.jupiter.api;
    provides com.guicedee.client.services.IGuiceDiscovery with com.guicedee.cdi.tests.ManagedBeanLookupTest.Index, com.guicedee.cdi.tests.ReinitializationTest.Index;
}
