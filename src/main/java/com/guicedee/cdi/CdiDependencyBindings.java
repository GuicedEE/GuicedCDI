// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.google.inject.gee.InjectionPoint;
import com.google.inject.gee.InjectionPointBindingOverrides;
import com.google.inject.spi.Dependency;
import com.google.inject.internal.MoreTypes;
import com.guicedee.cdi.implementations.BindingAnnotationsProvision;
import com.guicedee.client.utils.Discovery;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Vetoed;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Inject;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Supplies typesafe links for CDI injection sites that do not have an exact Guice binding. */
final class CdiDependencyBindings implements InjectionPointBindingOverrides {
    private record Unresolved(Key<?> key, String detail, boolean enhanced) {}
    private final List<Unresolved> unresolved;

    private final Set<Key<?>> replacements;

    private CdiDependencyBindings(List<Unresolved> unresolved, Set<Key<?>> replacements) {
        this.unresolved = List.copyOf(unresolved);
        this.replacements = Set.copyOf(replacements);
    }

    @Override public Key<?> key(Dependency<?> dependency) {
        var site = new BindingAnnotationsProvision().fallbackKeyAtInjectionPoint(dependency);
        return site != null && replacements.contains(site) ? site : null;
    }

    static void configure(Binder binder, Set<Bean<?>> producers, CdiInterceptors interceptors) {
        var discovered = ManagedBean.discoverClasses();
        var catalog = new ArrayList<Bean<?>>(ManagedBean.discover(null));
        catalog.addAll(producers);
        validateNames(catalog);

        var owners = new LinkedHashSet<>(discovered);
        for (var interceptor : interceptors.types()) owners.add(interceptor.type());
        owners.addAll(Discovery.classesWithFieldAnnotation(Inject.class));
        owners.addAll(Discovery.classesWithMethodAnnotation(Inject.class));

        var unresolved = new ArrayList<Unresolved>();
        var replacements = new LinkedHashSet<Key<?>>();
        for (var owner : owners) {
            if (!Discovery.isConcrete(owner) || owner.isAnnotationPresent(Vetoed.class)
                    || owner.getPackage().isAnnotationPresent(Vetoed.class)) continue;
            var literal = TypeLiteral.get(owner);
            var managed = discovered.contains(owner) && enabled(owner);
            var interceptor = owner.isAnnotationPresent(jakarta.interceptor.Interceptor.class);
            if (discovered.contains(owner) && !managed) continue;
            if (managed) {
                for (Class<?> type = owner; type != null; type = type.getSuperclass())
                    for (var method : type.getDeclaredMethods())
                        if (method.isAnnotationPresent(Inject.class) && method.getTypeParameters().length != 0)
                            throw new DefinitionException("An initializer cannot declare type parameters: " + method);
            }
            var points = new LinkedHashSet<>(InjectionPoint.forInstanceMethodsAndFields(literal));
            for (var constructor : owner.getDeclaredConstructors()) {
                if (constructor.isAnnotationPresent(Inject.class)) {
                    points.add(InjectionPoint.forConstructorOf(literal));
                    break;
                }
            }
            for (var point : points) {
                if (!(point.getMember() instanceof AnnotatedElement member) || !member.isAnnotationPresent(Inject.class)) continue;
                for (var dependency : point.getDependencies()) {
                    int index = dependency.getParameterIndex();
                    var site = member instanceof Field field ? field : ((Executable) member).getParameters()[index];
                    var type = member instanceof Field field ? literal.getFieldType(field) : literal.getParameterTypes(point.getMember()).get(index);
                    if (managed || interceptor)
                        BuiltinBindings.validateBeanMetadata(type, site, point.getMember().getDeclaringClass(), interceptor);
                    bind(binder, catalog, interceptors, literal, type, site, dependency.getKey(), managed, unresolved, replacements);
                }
            }
        }
        var bindings = new CdiDependencyBindings(unresolved, replacements);
        binder.bind(CdiDependencyBindings.class).toInstance(bindings);
        if (!replacements.isEmpty()) binder.bind(InjectionPointBindingOverrides.class).toInstance(bindings);
    }

    private static boolean enabled(Class<?> owner) {
        return ManagedBean.enabled(owner, ManagedBean.stereotypes(owner));
    }

    private static void validateNames(List<Bean<?>> catalog) {
        var names = new LinkedHashMap<String, Set<Bean<?>>>();
        for (var bean : catalog) {
            if (bean.getName() != null)
                names.computeIfAbsent(bean.getName(), unused -> new LinkedHashSet<>()).add(bean);
        }
        for (var entry : names.entrySet()) {
            String name = entry.getKey();
            if (GuiceCDIBeanManagerAdapter.eligibleBeans(entry.getValue()).size() > 1)
                throw new DeploymentException("Ambiguous CDI bean name: " + name);
            for (int dot = name.indexOf('.'); dot >= 0; dot = name.indexOf('.', dot + 1))
                if (names.containsKey(name.substring(0, dot)))
                    throw new DeploymentException("CDI bean name conflicts with a prefix of " + name);
        }
    }

    private static void bind(Binder binder, List<Bean<?>> catalog, CdiInterceptors interceptors,
                             TypeLiteral<?> owner, TypeLiteral<?> type,
                             AnnotatedElement point, Key<?> exact, boolean managed, List<Unresolved> unresolved,
                             Set<Key<?>> replacements) {
        var raw = type.getRawType();
        var qualifiers = CdiCallbackMethod.requiredQualifiers(point);
        if (raw == jakarta.enterprise.inject.spi.InjectionPoint.class && qualifiers.equals(Set.of(Default.Literal.INSTANCE))) {
            if (managed && ManagedBean.scope(owner.getRawType(), ManagedBean.stereotypes(owner.getRawType())) != Dependent.class)
                throw new DefinitionException("Only dependent beans can inject InjectionPoint metadata: " + point);
            return;
        }
        if (raw == Instance.class && BceDeployment.changed(point) && MoreTypes.isFullySpecified(type.getType()))
            replacements.add(BindingAnnotationsProvision.dependencyKey(owner, type, point));
        if (raw == Instance.class || raw == Event.class || raw == jakarta.inject.Provider.class
                || raw == jakarta.enterprise.inject.spi.BeanManager.class || raw == jakarta.enterprise.inject.spi.BeanContainer.class
                || raw == jakarta.enterprise.inject.spi.EventMetadata.class) return;

        var candidates = catalog.stream().filter(bean ->
                GuiceCDIBeanManagerAdapter.matchesBean(bean.getTypes(), bean.getQualifiers(), type.getType(), qualifiers)).toList();
        var eligible = GuiceCDIBeanManagerAdapter.eligibleBeans(new LinkedHashSet<>(candidates));
        var alias = BindingAnnotationsProvision.dependencyKey(owner, type, point);
        if (eligible.size() == 1) {
            var bean = eligible.iterator().next();
            var registration = BceDeployment.registeredContext(bean.getScope());
            if (managed && (BceDeployment.has(bean.getScope(), jakarta.enterprise.context.NormalScope.class)
                    || registration != null && registration.normal()
                    || bean instanceof ManagedBean<?> && interceptors.hasBoundInterceptor(bean.getBeanClass()))) {
                var required = type.getType() instanceof Class<?> concrete ? concrete : raw;
                CdiClientProxy.validateInjectionType(required, point);
            }
            Key<?> target = (Key<?>) CdiNormalContext.key(bean);
            if (BceDeployment.changed(point)) replacements.add(alias);
            if (!exact.equals(target) || replacements.contains(alias)) bindLink(binder, alias, target);
        } else if (managed) {
            // Guiced modules can supply dependencies outside the CDI bean catalogue.
            boolean guiceJit = qualifiers.equals(Set.of(Default.Literal.INSTANCE)) && !Modifier.isAbstract(raw.getModifiers())
                    && enabled(raw) && !raw.isAnnotationPresent(jakarta.interceptor.Interceptor.class)
                    && !raw.isAnnotationPresent(Vetoed.class)
                    && MoreTypes.isFullySpecified(type.getType()) && !raw.isPrimitive() && !raw.isArray();
            if (!eligible.isEmpty() || !guiceJit) {
                unresolved.add(new Unresolved(exact, (eligible.isEmpty() ? "Unsatisfied" : "Ambiguous")
                        + " CDI dependency " + type + " " + qualifiers + " at " + point, BceDeployment.changed(point)));
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"}) // CDI checked the selected target against the site's full required type.
    private static void bindLink(Binder binder, Key<?> alias, Key<?> target) {
        binder.bind((Key) alias).to((Key) target);
    }

    void validate(Injector injector) {
        var problems = new ArrayList<String>();
        for (var problem : unresolved) {
            boolean supplied = false;
            for (var owner = injector; !problem.enhanced() && owner != null; owner = owner.getParent()) {
                if (owner.getBindings().containsKey(problem.key())) {
                    supplied = true;
                    break;
                }
            }
            if (!supplied) problems.add(problem.detail());
        }
        if (!problems.isEmpty()) throw new DeploymentException(String.join(System.lineSeparator(), problems));
    }
}
