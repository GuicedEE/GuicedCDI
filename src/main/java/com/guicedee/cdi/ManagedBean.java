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
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.inject.Named;
import jakarta.inject.Qualifier;
import jakarta.inject.Scope;

import java.lang.annotation.Annotation;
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
        Set<Class<?>> classes = new LinkedHashSet<>();
        for (Class<?> candidate : candidates) {
            if (!Discovery.isConcrete(candidate) || candidate.isEnum() || candidate.isAnonymousClass()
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

    static Set<Bean<?>> discover(GuiceCDIBeanManager manager) {
        Set<Bean<?>> beans = new LinkedHashSet<>();
        for (Class<?> candidate : discoverClasses()) {
            var bean = new ManagedBean<>(candidate, manager);
            if (!bean.isAlternative() || candidate.isAnnotationPresent(Priority.class)) beans.add(bean);
        }
        return Set.copyOf(beans);
    }

    static Set<Class<? extends Annotation>> stereotypes(Class<?> type) {
        Set<Class<? extends Annotation>> stereotypes = new LinkedHashSet<>();
        for (var annotation : type.getAnnotations()) {
            var marker = annotation.annotationType();
            if (marker.isAnnotationPresent(Stereotype.class)) stereotypes.add(marker);
        }
        return stereotypes;
    }

    static boolean isAlternative(Class<?> type, Set<Class<? extends Annotation>> stereotypes) {
        return type.isAnnotationPresent(Alternative.class)
                || stereotypes.stream().anyMatch(s -> s.isAnnotationPresent(Alternative.class));
    }

    static Class<? extends Annotation> scope(Class<?> type, Set<Class<? extends Annotation>> stereotypes) {
        Class<? extends Annotation> scope = null;
        for (var annotation : type.getAnnotations()) {
            if (isScope(annotation.annotationType())) scope = annotation.annotationType();
        }
        if (scope == null) {
            for (var stereotype : stereotypes)
                for (var annotation : stereotype.getAnnotations())
                    if (isScope(annotation.annotationType())) scope = annotation.annotationType();
        }
        return scope == null ? Dependent.class : scope;
    }

    ManagedBean(Class<T> type, GuiceCDIBeanManager manager) {
        this.type = type;
        this.manager = manager;
        Set<Annotation> bindings = new LinkedHashSet<>();
        for (Annotation annotation : type.getAnnotations()) {
            if (annotation.annotationType().isAnnotationPresent(Qualifier.class)) bindings.add(annotation);
        }
        var declaredStereotypes = stereotypes(type);
        scope = scope(type, declaredStereotypes);
        stereotypes = Set.copyOf(declaredStereotypes);
        alternative = isAlternative(type, stereotypes);
        Named named = type.getAnnotation(Named.class);
        String simple = type.getSimpleName();
        boolean defaultName = named == null ? stereotypes.stream().anyMatch(s -> s.isAnnotationPresent(Named.class))
                : named.value().isEmpty();
        name = defaultName ? Character.toLowerCase(simple.charAt(0)) + simple.substring(1)
                : named == null ? null : named.value();
        bindings.add(Any.Literal.INSTANCE);
        if (bindings.stream().allMatch(a -> a instanceof Any || a instanceof Named)) bindings.add(Default.Literal.INSTANCE);
        qualifiers = Set.copyOf(bindings);

        Type root = type.getTypeParameters().length == 0 ? type
                : Types.newParameterizedTypeWithOwner(type.getDeclaringClass(), type, type.getTypeParameters());
        Typed typed = type.getAnnotation(Typed.class);
        Set<Type> closure = new LinkedHashSet<>();
        for (var supertype : TypeToken.of(root).getTypes())
            if (typed == null || Arrays.asList(typed.value()).contains(supertype.getRawType())) closure.add(supertype.getType());
        closure.add(Object.class);
        types = Set.copyOf(closure);
    }

    private static boolean isScope(Class<? extends Annotation> marker) {
        return marker.isAnnotationPresent(Scope.class) || marker.isAnnotationPresent(NormalScope.class);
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
        try {
            manager.destroyInstance(this, instance);
        } finally {
            context.release();
        }
    }
    @Override public Set<InjectionPoint> getInjectionPoints() {
        var points = injectionPoints;
        if (points == null) {
            var literal = TypeLiteral.get(type);
            var members = new LinkedHashSet<>(com.google.inject.gee.InjectionPoint.forInstanceMethodsAndFields(literal));
            members.add(com.google.inject.gee.InjectionPoint.forConstructorOf(literal));
            var discovered = new LinkedHashSet<InjectionPoint>();
            for (var member : members) {
                for (var dependency : member.getDependencies()) {
                    var target = member.getMember();
                    var site = target instanceof Field field ? field
                            : ((Executable) target).getParameters()[dependency.getParameterIndex()];
                    var required = CdiCallbackMethod.qualifiers(site);
                    if (required.isEmpty()) required = Set.of(Default.Literal.INSTANCE);
                    discovered.add(new ManagedInjectionPoint(this, dependency.getKey().getTypeLiteral().getType(),
                            required, target, dependency.getParameterIndex()));
                }
            }
            injectionPoints = points = Set.copyOf(discovered);
        }
        return points;
    }

    private record ManagedInjectionPoint(Bean<?> getBean, Type getType, Set<Annotation> getQualifiers,
                                         Member getMember, int parameterIndex) implements InjectionPoint {
        @Override public jakarta.enterprise.inject.spi.Annotated getAnnotated() { return null; }
        @Override public boolean isDelegate() { return false; }
        @Override public boolean isTransient() {
            return getMember instanceof Field field && Modifier.isTransient(field.getModifiers());
        }
    }
}
