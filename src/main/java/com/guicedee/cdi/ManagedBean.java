package com.guicedee.cdi;

import com.google.common.reflect.TypeToken;
import com.google.inject.TypeLiteral;
import com.google.inject.util.Types;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.*;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.*;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.inject.Named;
import jakarta.inject.Scope;

import java.lang.annotation.Annotation;
import java.lang.annotation.Inherited;
import java.lang.reflect.*;
import java.util.*;

/** Metadata for a discovered CDI managed class. Guice owns construction and scoping. */
class ManagedBean<T> implements Bean<T> {
    private final Class<T> type;
    private final GuiceCDIBeanManager manager;
    private final Set<Type> types;
    private final Set<Annotation> qualifiers;
    private final Set<Class<? extends Annotation>> stereotypes;
    private final Class<? extends Annotation> scope;
    private final String name;
    private final boolean alternative;
    private final Priority priority;
    private final BceDeployment extensions;
    private volatile Set<InjectionPoint> injectionPoints;

    static Set<Class<?>> discoverClasses() {
        Set<Class<? extends Annotation>> markers = new LinkedHashSet<>(List.of(
                Dependent.class, ApplicationScoped.class, RequestScoped.class,
                SessionScoped.class, ConversationScoped.class));
        for (Class<? extends Annotation> meta : List.of(NormalScope.class, Stereotype.class)) {
            for (Class<?> candidate : Discovery.annotatedClasses(meta)) {
                if (candidate.isAnnotation()) markers.add(candidate.asSubclass(Annotation.class));
            }
        }
        Set<Class<?>> candidates = new LinkedHashSet<>();
        // A registered bean can carry a stereotype or custom scope defined in another module.
        for (Class<?> registered : Discovery.registeredClasses()) {
            if (Arrays.stream(registered.getAnnotations()).map(Annotation::annotationType)
                    .anyMatch(a -> a == Dependent.class || a.isAnnotationPresent(NormalScope.class)
                            || a.isAnnotationPresent(Stereotype.class))) candidates.add(registered);
        }
        for (var marker : markers) candidates.addAll(Discovery.annotatedClasses(marker));
        for (var type : BceDeployment.additionalClasses())
            if (BceDeployment.explicitlyScanned(type) || hasBeanDefiningAnnotation(type)) candidates.add(type);
        candidates.removeIf(type -> BceDeployment.changed(type) && !BceDeployment.explicitlyScanned(type)
                && !hasBeanDefiningAnnotation(type));
        Set<Class<?>> classes = new LinkedHashSet<>();
        for (Class<?> candidate : candidates) {
            if (!BceDeployment.discovered(candidate) || !Discovery.isConcrete(candidate) || candidate.isEnum() || candidate.isAnonymousClass()
                    || candidate.isLocalClass() || candidate.isMemberClass() && !Modifier.isStatic(candidate.getModifiers())
                    || candidate.isAnnotationPresent(Vetoed.class) || candidate.getPackage().isAnnotationPresent(Vetoed.class)
                    || candidate.isAnnotationPresent(jakarta.interceptor.Interceptor.class)
                    || candidate.isAnnotationPresent(jakarta.decorator.Decorator.class)) continue;
            if (Arrays.stream(candidate.getDeclaredConstructors()).noneMatch(c ->
                    c.getParameterCount() == 0 || c.isAnnotationPresent(jakarta.inject.Inject.class))) continue;
            classes.add(candidate);
        }
        return classes;
    }

    private static boolean hasBeanDefiningAnnotation(Class<?> type) {
        return BceDeployment.annotations(type).stream().map(Annotation::annotationType)
                .anyMatch(annotation -> annotation == Dependent.class || BceDeployment.has(annotation, NormalScope.class)
                        || BceDeployment.has(annotation, Stereotype.class));
    }

    static Set<Bean<?>> discover(GuiceCDIBeanManager manager) {
        Set<Bean<?>> beans = new LinkedHashSet<>();
        for (Class<?> candidate : discoverClasses()) {
            var bean = new ManagedBean<>(candidate, manager);
            if (!bean.isAlternative() || bean.priority != null) beans.add(bean);
        }
        return Set.copyOf(beans);
    }

    static Set<Class<? extends Annotation>> stereotypes(AnnotatedElement type) {
        Set<Class<? extends Annotation>> stereotypes = new LinkedHashSet<>();
        collectStereotypes(type, stereotypes);
        return stereotypes;
    }

    private static void collectStereotypes(AnnotatedElement element, Set<Class<? extends Annotation>> stereotypes) {
        for (var annotation : BceDeployment.annotations(element)) {
            var marker = annotation.annotationType();
            if (BceDeployment.has(marker, Stereotype.class) && stereotypes.add(marker)) {
                var named = BceDeployment.annotation(marker, Named.class);
                if (named != null && !named.value().isEmpty())
                    throw new jakarta.enterprise.inject.spi.DefinitionException("A stereotype cannot specify a bean name: " + marker);
                collectStereotypes(marker, stereotypes);
            }
        }
    }

    static Priority priority(AnnotatedElement element, Set<Class<? extends Annotation>> stereotypes) {
        var explicit = BceDeployment.annotation(element, Priority.class);
        if (explicit != null) return explicit;
        Priority effective = null;
        for (var stereotype : stereotypes) {
            var priority = BceDeployment.annotation(stereotype, Priority.class);
            if (priority == null) continue;
            if (effective != null && effective.value() != priority.value())
                throw new jakarta.enterprise.inject.spi.DefinitionException("Conflicting stereotype priorities on " + element);
            effective = priority;
        }
        return effective;
    }

    static boolean enabled(Class<?> owner, Set<Class<? extends Annotation>> stereotypes) {
        return !isAlternative(owner, stereotypes) || priority(owner, stereotypes) != null;
    }

    Priority priority() { return priority; }

    static boolean isAlternative(AnnotatedElement type, Set<Class<? extends Annotation>> stereotypes) {
        return BceDeployment.has(type, Alternative.class)
                || stereotypes.stream().anyMatch(s -> BceDeployment.has(s, Alternative.class));
    }

    static Class<? extends Annotation> scope(AnnotatedElement type, Set<Class<? extends Annotation>> stereotypes) {
        Class<? extends Annotation> scope = declaredScope(type);
        if (scope == null && type instanceof Class<?> beanClass) {
            for (var parent = beanClass.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
                var inherited = declaredScope(parent);
                if (inherited == null) continue;
                if (BceDeployment.has(inherited, Inherited.class)) scope = inherited;
                break;
            }
        }
        if (scope == null) {
            for (var stereotype : stereotypes)
                for (var annotation : BceDeployment.annotations(stereotype))
                    if (isScope(annotation.annotationType())) scope = annotation.annotationType();
        }
        return scope == null ? Dependent.class : scope;
    }

    private static Class<? extends Annotation> declaredScope(AnnotatedElement element) {
        Class<? extends Annotation> scope = null;
        for (var annotation : BceDeployment.declarationAnnotations(element)) {
            if (isScope(annotation.annotationType())) scope = annotation.annotationType();
        }
        return scope;
    }

    ManagedBean(Class<T> type, GuiceCDIBeanManager manager) {
        this.type = type;
        this.manager = manager;
        extensions = BceDeployment.current();
        var bindings = new LinkedHashSet<>(CdiCallbackMethod.qualifiers(type));
        var declaredStereotypes = stereotypes(type);
        scope = scope(type, declaredStereotypes);
        stereotypes = Set.copyOf(declaredStereotypes);
        alternative = isAlternative(type, stereotypes);
        priority = priority(type, stereotypes);
        Named named = BceDeployment.annotation(type, Named.class);
        String simple = type.getSimpleName();
        boolean defaultName = named == null ? stereotypes.stream().anyMatch(s -> BceDeployment.has(s, Named.class))
                : named.value().isEmpty();
        name = defaultName ? Character.toLowerCase(simple.charAt(0)) + simple.substring(1)
                : named == null ? null : named.value();
        if (named != null && named.value().isEmpty()) {
            bindings.remove(named);
            bindings.add(NamedLiteral.of(name));
        }
        bindings.add(Any.Literal.INSTANCE);
        if (bindings.stream().allMatch(a -> a instanceof Any || a instanceof Named)) bindings.add(Default.Literal.INSTANCE);
        qualifiers = Set.copyOf(bindings);

        Type root = type.getTypeParameters().length == 0 ? type
                : Types.newParameterizedTypeWithOwner(type.getDeclaringClass(), type, type.getTypeParameters());
        types = typeClosure(root, BceDeployment.annotation(type, Typed.class));
    }

    static Set<Type> typeClosure(Type root, Typed typed) {
        Set<Type> closure = new LinkedHashSet<>();
        if (root instanceof GenericArrayType || root instanceof Class<?> raw && (raw.isPrimitive() || raw.isArray())) {
            closure.add(root);
        } else {
            for (var supertype : TypeToken.of(root).getTypes()) {
                Type type = root instanceof Class<?> raw && raw.getTypeParameters().length != 0
                        ? supertype.getRawType() : supertype.getType();
                if (GuiceCDIBeanManagerAdapter.legalBeanType(type)) closure.add(type);
            }
        }
        if (typed != null) {
            var allowed = Set.of(typed.value());
            closure.removeIf(type -> !allowed.contains(TypeToken.of(type).getRawType()));
        }
        closure.add(Object.class);
        return Set.copyOf(closure);
    }

    private static boolean isScope(Class<? extends Annotation> marker) {
        return BceDeployment.has(marker, Scope.class) || BceDeployment.has(marker, NormalScope.class)
                || BceDeployment.registeredContext(marker) != null;
    }

    @Override public Class<T> getBeanClass() { return type; }
    @Override public Set<Type> getTypes() { return types; }
    @Override public Class<? extends Annotation> getScope() { return scope; }
    @Override public Set<Annotation> getQualifiers() { return qualifiers; }
    @Override public Set<Class<? extends Annotation>> getStereotypes() { return stereotypes; }
    @Override public String getName() { return name; }
    @Override public boolean isAlternative() { return alternative; }
    @Override public T create(CreationalContext<T> context) {
        try {
            var normal = manager.normalContext(scope);
            T target = normal == null ? manager.getBean(type) : normal.target(com.google.inject.Key.get(type));
            if (context instanceof CdiCreationalContext<?> creation) creation.track(target, false);
            return target;
        } catch (com.google.inject.ProvisionException failure) {
            // CDI callers see unchecked application exceptions from construction and its callbacks.
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new CreationException("Could not create " + type.getName(), failure);
        }
    }
    @Override public void destroy(T instance, CreationalContext<T> context) {
        CdiLifecycle.destroyContextual(() -> manager.destroyInstance(this, instance), context);
    }
    @Override public Set<InjectionPoint> getInjectionPoints() {
        var points = injectionPoints;
        if (points == null) {
            var literal = TypeLiteral.get(type);
            var members = new LinkedHashSet<>(com.google.inject.gee.InjectionPoint.forInstanceMethodsAndFields(literal));
            members.add(com.google.inject.gee.InjectionPoint.forConstructorOf(literal));
            injectionPoints = points = BceDeployment.using(extensions, () -> {
                var discovered = new LinkedHashSet<InjectionPoint>();
                for (var member : members)
                    for (var dependency : member.getDependencies())
                        discovered.add(CdiInjectionPoint.from(dependency, this));
                return Set.copyOf(discovered);
            });
        }
        return points;
    }

}
