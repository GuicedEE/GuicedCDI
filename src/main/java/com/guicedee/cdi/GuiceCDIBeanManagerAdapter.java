// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.Singleton;
import com.google.inject.internal.MoreTypes;
import jakarta.el.ELResolver;
import jakarta.el.ExpressionFactory;
import jakarta.enterprise.context.spi.Context;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import com.google.inject.Scopes;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.*;
import jakarta.enterprise.util.TypeLiteral;

import java.lang.annotation.Annotation;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import com.google.common.reflect.TypeToken;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.AmbiguousResolutionException;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Stereotype;
import jakarta.enterprise.util.Nonbinding;
import jakarta.inject.Qualifier;
import java.util.*;

/**
 * An adapter that implements the Jakarta CDI BeanManager interface and delegates to GuiceCDIBeanManager.
 * This class is used to bridge between Jakarta CDI and Guiced's CDI implementation.
 *
 * This is an abstract class that implements only the key methods of the BeanManager interface.
 * The remaining methods are left as abstract or throw UnsupportedOperationException.
 */
@Singleton
public abstract class GuiceCDIBeanManagerAdapter implements BeanManager {

    final Instance<Object> cdiRoot = new CdiInstance<>(this, Object.class, Set.of());
    private final GuiceCDIBeanManager beanManager;
    private Set<Bean<?>> managedBeans;
    private final Map<CdiInterceptors.InterceptorType, Interceptor<?>> interceptorBeans = new HashMap<>();
    private final Bean<?> containerBean = new ProvidedBean<>(new Object(), BeanManager.class, Dependent.class,
            Set.of(BeanContainer.class, BeanManager.class, Object.class), Set.of(Default.Literal.INSTANCE, Any.Literal.INSTANCE),
            (type, bindings) -> this, (bean, unused) -> {});
    private final ProvidedBean<Instance<?>> instanceBean = new ProvidedBean<>(new Object(), Instance.class, Dependent.class,
            Set.of(com.google.inject.util.Types.newParameterizedType(Instance.class, Instance.class.getTypeParameters()[0]),
                    com.google.inject.util.Types.newParameterizedType(jakarta.inject.Provider.class, Instance.class.getTypeParameters()[0]),
                    Object.class), Set.of(Default.Literal.INSTANCE, Any.Literal.INSTANCE),
            (type, bindings) -> new CdiInstance<>(this,
                    type instanceof ParameterizedType p ? p.getActualTypeArguments()[0] : Object.class, bindings), (bean, unused) -> {});
    private final Object eventBeanIdentity = new Object();
    private final Bean<?> eventMetadataBean = new ProvidedBean<>(new Object(), EventMetadata.class, Dependent.class,
            Set.of(EventMetadata.class), Set.of(Default.Literal.INSTANCE, Any.Literal.INSTANCE),
            (type, bindings) -> observers().currentMetadata(), (bean, unused) -> {});

    private final Bean<?> injectionPointBean = new ProvidedBean<>(new Object(), InjectionPoint.class, Dependent.class,
            Set.of(InjectionPoint.class, Object.class), Set.of(Default.Literal.INSTANCE, Any.Literal.INSTANCE),
            (type, bindings) -> currentInjectionPoint(), (bean, unused) -> {});

    <T> T withExtensions(java.util.function.Supplier<T> action) { return beanManager.withExtensions(action); }

    private InjectionPoint currentInjectionPoint() {
        if (BceSynthesis.syntheticLookup()) return BceSynthesis.injectionPoint();
        var lifecycle = beanManager.lifecycle();
        return lifecycle == null ? null : lifecycle.injectionPoint(this, false);
    }

    private synchronized Set<Bean<?>> managedBeans() {
        if (managedBeans == null) managedBeans = beanManager.withExtensions(() -> ManagedBean.discover(beanManager));
        return managedBeans;
    }

    /**
     * Constructs a new GuiceCDIBeanManagerAdapter with the specified bean manager.
     *
     * @param beanManager The bean manager to delegate to
     */
    public GuiceCDIBeanManagerAdapter(GuiceCDIBeanManager beanManager) {
        this.beanManager = beanManager;
    }

    /**
     * Creates a creational context.
     *
     * @param <T> The type of the contextual
     * @param contextual The contextual
     * @return The creational context
     */
    @Override
    public <T> CreationalContext<T> createCreationalContext(Contextual<T> contextual) {
        return new CdiCreationalContext<>(beanManager.lifecycle());
    }

    /**
     * Gets a reference to a bean.
     *
     * @param bean The bean
     * @param beanType The bean type
     * @param ctx The creational context
     * @return A reference to the bean
     */
    @Override
    public Object getReference(Bean<?> bean, Type beanType, CreationalContext<?> ctx) {
        if (bean.getTypes().stream().noneMatch(type -> matchesType(type, beanType)))
            throw new IllegalArgumentException("Not a bean type of " + bean.getBeanClass() + ": " + beanType);
        var normal = beanManager.normalContext(bean.getScope());
        if (normal != null) {
            Class<?> view = beanType == Object.class && bean instanceof ProducerBean<?> producer
                    ? producer.key.getTypeLiteral().getRawType()
                    : beanType == Object.class ? bean.getBeanClass() : TypeToken.of(beanType).getRawType();
            return normal.reference(bean, view, () -> normalTarget(normal, bean));
        }
        java.util.function.Supplier<Object> factory = () -> bean instanceof ProvidedBean<?> builtin
                ? builtin.reference(beanType) : contextualReference(bean, ctx);
        if (bean.getScope() == Dependent.class && ctx instanceof CdiCreationalContext<?> creation)
            return creation.create(bean, factory, true);
        return factory.get();
    }

    Object getReference(Bean<?> bean, Type type, CreationalContext<?> ctx, CdiInjectionPoint site) {
        var lifecycle = beanManager.lifecycle();
        if (site == null || lifecycle == null || bean.getScope() != Dependent.class) return getReference(bean, type, ctx);
        return lifecycle.atInjectionPoint(CdiNormalContext.key(bean), site, () -> getReference(bean, type, ctx));
    }

    private <T> T normalTarget(CdiNormalContext context, Bean<T> bean) {
        T existing = context.get(bean);
        return existing == null ? context.get(bean, createCreationalContext(bean)) : existing;
    }

    @SuppressWarnings("unchecked")
    private <T> T contextualReference(Bean<T> bean, CreationalContext<?> ctx) {
        var context = (CreationalContext<T>) ctx;
        if (bean.getScope() == Dependent.class || bean instanceof ManagedBean<?>)
            return bean.create(context);
        return getContext(bean.getScope()).get(bean, context);
    }

    /**
     * Gets an injectable reference to a bean.
     *
     * @param injectionPoint The injection point
     * @param ctx The creational context
     * @return An injectable reference to the bean
     */
    @Override
    public Object getInjectableReference(InjectionPoint injectionPoint, CreationalContext<?> ctx) {
        Type type = injectionPoint.getType();
        if (type instanceof ParameterizedType p && p.getRawType() == Instance.class) {
            return instanceBean.withQualifiers(injectionPoint.getQualifiers()).reference(type);
        }
        if (type instanceof ParameterizedType p && p.getRawType() == Event.class) {
            return new CdiEvent<>(this, p.getActualTypeArguments()[0], injectionPoint.getQualifiers(), injectionPoint);
        }
        var bean = resolve(getBeans(type, injectionPoint.getQualifiers().toArray(Annotation[]::new)));
        if (bean == null) throw new jakarta.enterprise.inject.UnsatisfiedResolutionException("No bean for " + injectionPoint);
        return getReference(bean, type, ctx, injectionPoint instanceof CdiInjectionPoint point ? point : null);
    }

    /**
     * Gets a bean with the specified type and qualifiers.
     *
     * @param <T> The type of the bean
     * @param beanType The class of the bean
     * @param qualifiers The qualifiers
     * @return The bean
     */
    public <T> Bean<T> getBean(Class<T> beanType, Annotation... qualifiers) {
        @SuppressWarnings("unchecked")
        Bean<T> selected = (Bean<T>) resolve(getBeans(beanType, qualifiers));
        return selected;
    }

    /**
     * Gets a bean with the specified type and qualifiers.
     *
     * @param <T> The type of the bean
     * @param beanType The type literal of the bean
     * @param qualifiers The qualifiers
     * @return The bean
     */
    public <T> Bean<T> getBean(TypeLiteral<T> beanType, Annotation... qualifiers) {
        @SuppressWarnings("unchecked")
        Bean<T> selected = (Bean<T>) resolve(getBeans(beanType.getType(), qualifiers));
        return selected;
    }

    /**
     * Gets beans with the specified type and qualifiers.
     *
     * @param beanType The bean type
     * @param qualifiers The qualifiers
     * @return The beans
     */
    @Override
    public Set<Bean<?>> getBeans(Type beanType, Annotation... qualifiers) {
        if (beanType instanceof TypeVariable<?>) throw new IllegalArgumentException("Type variable in lookup: " + beanType);
        validateQualifiers(qualifiers);
        Set<Annotation> required = qualifiers.length == 0 ? Set.of(Default.Literal.INSTANCE)
                : new LinkedHashSet<>(Arrays.asList(qualifiers));
        if (beanType instanceof ParameterizedType p && p.getRawType() == Event.class && !GuiceCDIBeanManager.hasTypeVariable(p))
            return Set.of(eventBean(Set.copyOf(required)));
        Set<Bean<?>> matches = new LinkedHashSet<>();
        if (beanType instanceof ParameterizedType p && (p.getRawType() == Instance.class || p.getRawType() == jakarta.inject.Provider.class))
            matches.add(instanceBean.withQualifiers(Set.copyOf(required)));
        else if (beanType == Object.class && isMatchingBean(instanceBean.getTypes(), instanceBean.getQualifiers(), beanType, required))
            matches.add(instanceBean);
        if (isMatchingBean(containerBean.getTypes(), containerBean.getQualifiers(), beanType, required))
            matches.add(containerBean);
        if (isMatchingBean(eventMetadataBean.getTypes(), eventMetadataBean.getQualifiers(), beanType, required))
            matches.add(eventMetadataBean);
        if (isMatchingBean(injectionPointBean.getTypes(), injectionPointBean.getQualifiers(), beanType, required))
            matches.add(injectionPointBean);
        for (var catalog : List.of(managedBeans(), beanManager.producerBeans(), beanManager.syntheticBeans()))
            for (Bean<?> bean : catalog)
                if (isMatchingBean(bean.getTypes(), bean.getQualifiers(), beanType, required)) matches.add(bean);
        // A Guiced module may supply a qualified provider for the selected type (e.g. Config mappings).
        // Keep Guice JIT construction out of CDI discovery.
        if (matches.isEmpty() || matches.size() == 1 && matches.iterator().next() instanceof ManagedBean<?> managed
                && managed.getBeanClass().equals(beanType)) {
            var binding = beanManager.explicitBinding(beanType, required);
            if (binding != null) {
                var owner = beanManager.scopedBinding(binding);
                // Producer aliases are visible through the producer's CDI bean types.
                if (beanManager.producerBeans().stream().anyMatch(bean -> CdiNormalContext.key(bean).equals(owner.getKey())))
                    return matches;
                Class<?> raw = binding.getKey().getTypeLiteral().getRawType();
                var scope = Scopes.isSingleton(binding) ? jakarta.inject.Singleton.class
                        : matches.isEmpty() ? Dependent.class : matches.iterator().next().getScope();
                if (Scopes.isScoped(binding, beanManager.getBean(CdiRequestContext.class),
                        RequestScoped.class)) scope = RequestScoped.class;
                else if (Scopes.isScoped(binding, beanManager.getBean(CdiApplicationContext.class),
                        ApplicationScoped.class)) scope = ApplicationScoped.class;
                Set<Type> types = matches.isEmpty() ? Set.of(beanType) : matches.iterator().next().getTypes();
                var normal = beanManager.normalContext(scope);
                java.util.function.Supplier<?> provider = normal != null
                        ? () -> normal.target(owner.getKey())
                        : binding.getProvider()::get;
                return Set.of(new ProvidedBean<>(owner, raw, scope, types, Set.copyOf(required),
                        (type, bindings) -> provider.get(), beanManager::destroyInstance));
            }
        }
        return matches;
    }

    Set<Bean<?>> builtinBeans() {
        return Set.of(containerBean, instanceBean, eventMetadataBean, injectionPointBean,
                eventBean(Set.of(Default.Literal.INSTANCE)));
    }

    static Set<Bean<?>> builtinMetadata() {
        return new GuiceCDIBeanManagerAdapterImpl(new GuiceCDIBeanManager()).builtinBeans();
    }

    private Bean<?> eventBean(Set<Annotation> selection) {
        return new ProvidedBean<>(eventBeanIdentity, Event.class, Dependent.class,
                Set.of(com.google.inject.util.Types.newParameterizedType(Event.class, Event.class.getTypeParameters()[0])),
                CdiEvent.eventQualifiers(selection),
                (type, qualifiers) -> new CdiEvent<>(this,
                        type instanceof ParameterizedType event ? event.getActualTypeArguments()[0] : Object.class,
                        selection), (bean, unused) -> {});
    }

    void validateQualifiers(Annotation[] qualifiers) {
        Set<Class<? extends Annotation>> seen = new HashSet<>();
        for (Annotation qualifier : qualifiers) {
            var type = qualifier.annotationType();
            if (!isQualifier(type) || !seen.add(type) && !type.isAnnotationPresent(Repeatable.class))
                throw new IllegalArgumentException("Invalid or repeated qualifier: " + type.getName());
        }
    }

    @Override
    public boolean isMatchingBean(Set<Type> types, Set<Annotation> qualifiers, Type required, Set<Annotation> bindings) {
        if (types == null || qualifiers == null || required == null || bindings == null)
            throw new IllegalArgumentException("Bean types, qualifiers and required type must be supplied");
        for (var annotations : List.of(qualifiers, bindings))
            for (Annotation annotation : annotations)
                if (annotation == null || !isQualifier(annotation.annotationType()))
                    throw new IllegalArgumentException("Invalid qualifier: " + annotation);

        return beanManager.withExtensions(() -> matchesBean(types, qualifiers, required, bindings));
    }

    static boolean matchesBean(Set<Type> types, Set<Annotation> qualifiers, Type required, Set<Annotation> bindings) {
        if (required != Object.class && types.stream().filter(GuiceCDIBeanManagerAdapter::legalBeanType)
                .noneMatch(type -> matchesType(type, required))) return false;
        var requested = bindings.isEmpty() ? Set.<Annotation>of(Default.Literal.INSTANCE) : bindings;
        for (Annotation binding : requested) {
            if (binding instanceof Any) continue;
            if (binding instanceof Default && qualifiers.stream().allMatch(q -> q instanceof Any || q instanceof jakarta.inject.Named))
                continue;
            if (qualifiers.stream().noneMatch(q -> CdiAroundInvoke.equivalent(q, binding))) return false;
        }
        return true;
    }

    static boolean legalBeanType(Type type) {
        if (type instanceof ParameterizedType parameterized)
            return (parameterized.getOwnerType() == null || legalBeanType(parameterized.getOwnerType()))
                    && Arrays.stream(parameterized.getActualTypeArguments())
                    .allMatch(argument -> argument instanceof TypeVariable<?> || legalBeanType(argument));
        if (type instanceof java.lang.reflect.GenericArrayType array) return legalBeanType(array.getGenericComponentType());
        return type instanceof Class<?>;
    }

    static boolean matchesType(Type bean, Type required) {
        if (bean.equals(required)) return true;
        var candidate = TypeToken.of(bean).wrap();
        var target = TypeToken.of(required).wrap();
        if (!candidate.getRawType().equals(target.getRawType())) return false;
        if (candidate.getRawType().isArray()) return MoreTypes.canonicalize(bean).equals(MoreTypes.canonicalize(required));
        if (candidate.equals(target)) return true;
        if (bean instanceof ParameterizedType actual && required instanceof ParameterizedType wanted) {
            var args = actual.getActualTypeArguments();
            var expected = wanted.getActualTypeArguments();
            for (int i = 0; i < args.length; i++)
                if (!matchesArgument(args[i], expected[i])) return false;
            return true;
        }
        Type parameterized = bean instanceof ParameterizedType ? bean : required;
        return parameterized instanceof ParameterizedType p && Arrays.stream(p.getActualTypeArguments())
                .allMatch(t -> t == Object.class || t instanceof TypeVariable<?> v && Arrays.equals(v.getBounds(), new Type[]{Object.class}));
    }

    private static boolean matchesArgument(Type bean, Type required) {
        if (bean.equals(required)) return true;
        if (required instanceof WildcardType wildcard) {
            var upper = wildcard.getUpperBounds();
            var lower = wildcard.getLowerBounds();
            if (bean instanceof TypeVariable<?> variable) {
                var bounds = variable.getBounds();
                return (boundsFit(upper, bounds) || boundsFit(bounds, upper)) && (lower.length == 0 || boundsFit(bounds, lower));
            }
            return boundsFit(upper, new Type[]{bean}) && (lower.length == 0 || boundsFit(new Type[]{bean}, lower));
        }
        if (bean instanceof TypeVariable<?> variable) return boundsFit(variable.getBounds(), new Type[]{required});
        if (required instanceof TypeVariable<?>) return false;
        return matchesType(bean, required);
    }

    // Each upper bound must be implied by at least one of the candidate's intersection bounds.
    private static boolean boundsFit(Type[] upper, Type[] candidate) {
        return Arrays.stream(upper).allMatch(bound -> Arrays.stream(candidate).anyMatch(type ->
                type.equals(bound) || (type instanceof TypeVariable<?> variable
                        ? boundsFit(new Type[]{bound}, variable.getBounds())
                        : TypeToken.of(bound).isSupertypeOf(type))));
    }

    /**
     * Gets beans with the specified name.
     *
     * @param name The name
     * @return The beans
     */
    @Override
    public Set<Bean<?>> getBeans(String name) {
        Objects.requireNonNull(name, "name");
        Set<Bean<?>> matches = new LinkedHashSet<>();
        for (var catalog : List.of(managedBeans(), beanManager.producerBeans(), beanManager.syntheticBeans()))
            for (Bean<?> bean : catalog)
                if (name.equals(bean.getName())) matches.add(bean);
        return matches;
    }

    /**
     * Resolves a bean from a set of beans.
     *
     * @param <X> The type of the bean
     * @param beans The beans
     * @return The resolved bean
     */
    @Override
    public <X> Bean<? extends X> resolve(Set<Bean<? extends X>> beans) {
        if (beans == null || beans.isEmpty()) return null;
        var eligible = eligibleBeans(beans);
        if (eligible.size() == 1) return eligible.iterator().next();
        throw new AmbiguousResolutionException("Multiple beans match: " + eligible);
    }

    static <B extends Bean<?>> Set<B> eligibleBeans(Set<B> beans) {
        var alternatives = beans.stream().filter(Bean::isAlternative).toList();
        if (alternatives.isEmpty()) return beans;
        int highest = alternatives.stream().mapToInt(GuiceCDIBeanManagerAdapter::priority).max().orElseThrow();
        Set<B> eligible = new LinkedHashSet<>();
        for (var alternative : alternatives) if (priority(alternative) == highest) eligible.add(alternative);
        return eligible;
    }

    static int priority(Bean<?> bean) {
        if (bean instanceof BceSynthesis.SyntheticBean<?> synthetic)
            return synthetic.priority() == null ? Integer.MIN_VALUE : synthetic.priority();
        if (bean instanceof ProducerBean<?> producer) return producer.priority();
        var priority = bean instanceof ManagedBean<?> managed ? managed.priority()
                : bean.getBeanClass().getAnnotation(Priority.class);
        return priority == null ? Integer.MIN_VALUE : priority.value();
    }

    /**
     * Validates an injection point.
     *
     * @param injectionPoint The injection point
     */
    @Override
    public void validate(InjectionPoint injectionPoint) {
        // No-op
    }

    /**
     * Fires an event.
     *
     * @param event The event
     * @param qualifiers The qualifiers
     */
    public void fireEvent(Object event, Annotation... qualifiers) {
        getEvent().select(qualifiers).fire(event);
    }

    /**
     * Gets a passivation capable bean by id.
     *
     * @param id The bean id
     * @return The bean
     */
    @Override
    public Bean<?> getPassivationCapableBean(String id) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Resolves observer methods for an event.
     *
     * @param <T> The type of the event
     * @param event The event
     * @param qualifiers The qualifiers
     * @return The observer methods
     */
    @Override
    public <T> Set<ObserverMethod<? super T>> resolveObserverMethods(T event, Annotation... qualifiers) {
        validateQualifiers(qualifiers);
        var type = CdiEvent.eventType(Object.class, event.getClass());
        return new LinkedHashSet<>(observers().resolve(type, CdiEvent.eventQualifiers(Set.of(qualifiers))));
    }

    Bean<?> declaringBean(Class<?> owner) {
        var bean = managedBean(owner);
        if (bean == null) throw new IllegalStateException("Undiscovered observer owner " + owner.getName());
        return bean;
    }

    Bean<?> managedBean(Class<?> owner) {
        return managedBeans().stream().filter(bean -> bean.getBeanClass() == owner).findFirst().orElse(null);
    }

    CdiObservers observers() { return beanManager.getBean(CdiObservers.class); }

    /**
     * Resolves decorators for a set of types.
     *
     * @param types The types
     * @param qualifiers The qualifiers
     * @return The decorators
     */
    @Override
    public List<Decorator<?>> resolveDecorators(Set<Type> types, Annotation... qualifiers) {
        return Collections.emptyList();
    }

    /**
     * Resolves interceptors for an interception type.
     *
     * @param type The interception type
     * @param interceptorBindings The interceptor bindings
     * @return The interceptors
     */
    @Override
    public synchronized List<Interceptor<?>> resolveInterceptors(InterceptionType type, Annotation... interceptorBindings) {
        var registry = beanManager.getBean(CdiInterceptors.class);
        return registry.resolve(type, interceptorBindings).stream()
                .<Interceptor<?>>map(i -> interceptorBeans.computeIfAbsent(i, key -> new CdiInterceptorBean<>(key.type(), key, beanManager)))
                .toList();
    }

    /**
     * Checks if an annotation type is a scope.
     *
     * @param annotationType The annotation type
     * @return true if the annotation type is a scope, false otherwise
     */
    @Override
    public boolean isScope(Class<? extends Annotation> annotationType) {
        return isNormalScope(annotationType) || annotationType.isAnnotationPresent(jakarta.inject.Scope.class);
    }

    /**
     * Checks if an annotation type is a normal scope.
     *
     * @param annotationType The annotation type
     * @return true if the annotation type is a normal scope, false otherwise
     */
    @Override
    public boolean isNormalScope(Class<? extends Annotation> annotationType) {
        return annotationType.isAnnotationPresent(jakarta.enterprise.context.NormalScope.class);
    }

    /**
     * Checks if an annotation type is a passivating scope.
     *
     * @param annotationType The annotation type
     * @return true if the annotation type is a passivating scope, false otherwise
     */
    @Override
    public boolean isPassivatingScope(Class<? extends Annotation> annotationType) {
        return false;
    }

    /**
     * Checks if an annotation type is a qualifier.
     *
     * @param annotationType The annotation type
     * @return true if the annotation type is a qualifier, false otherwise
     */
    @Override
    public boolean isQualifier(Class<? extends Annotation> annotationType) {
        var retention = annotationType.getAnnotation(Retention.class);
        return retention != null && retention.value() == RetentionPolicy.RUNTIME
                && beanManager.withExtensions(() -> BceDeployment.has(annotationType, Qualifier.class));
    }

    /**
     * Checks if two qualifiers are equivalent.
     *
     * @param qualifier1 The first qualifier
     * @param qualifier2 The second qualifier
     * @return true if the qualifiers are equivalent, false otherwise
     */
    @Override
    public boolean areQualifiersEquivalent(Annotation qualifier1, Annotation qualifier2) {
        if (qualifier1.annotationType() != qualifier2.annotationType()) return false;
        for (Method member : qualifier1.annotationType().getDeclaredMethods()) {
            if (!beanManager.withExtensions(() -> BceDeployment.has(member, Nonbinding.class))
                    && !Objects.deepEquals(memberValue(member, qualifier1), memberValue(member, qualifier2))) return false;
        }
        return true;
    }

    /**
     * Gets the hash code for a qualifier.
     *
     * @param qualifier The qualifier
     * @return The hash code
     */
    @Override
    public int getQualifierHashCode(Annotation qualifier) {
        int hash = 0;
        for (Method member : qualifier.annotationType().getDeclaredMethods()) {
            if (beanManager.withExtensions(() -> BceDeployment.has(member, Nonbinding.class))) continue;
            Object value = memberValue(member, qualifier);
            int valueHash = value.hashCode();
            if (value.getClass().isArray()) {
                valueHash = 1;
                for (int i = 0; i < java.lang.reflect.Array.getLength(value); i++)
                    valueHash = 31 * valueHash + java.lang.reflect.Array.get(value, i).hashCode();
            }
            hash += (127 * member.getName().hashCode()) ^ valueHash;
        }
        return hash;
    }

    private static Object memberValue(Method member, Annotation qualifier) {
        try {
            if (!member.canAccess(qualifier)) member.setAccessible(true);
            return member.invoke(qualifier);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalArgumentException("Cannot read qualifier member " + member, failure);
        }
    }

    /**
     * Checks if an annotation type is a stereotype.
     *
     * @param annotationType The annotation type
     * @return true if the annotation type is a stereotype, false otherwise
     */
    @Override
    public boolean isStereotype(Class<? extends Annotation> annotationType) {
        return withExtensions(() -> BceDeployment.has(annotationType, Stereotype.class));
    }

    /**
     * Gets the stereotype definition for an annotation type.
     *
     * @param stereotype The annotation type
     * @return The stereotype definition
     */
    @Override
    public Set<Annotation> getStereotypeDefinition(Class<? extends Annotation> stereotype) {
        if (!isStereotype(stereotype)) throw new IllegalArgumentException("Not a stereotype: " + stereotype);
        return withExtensions(() -> Set.copyOf(BceDeployment.annotations(stereotype)));
    }

    /**
     * Checks if an annotation type is an interceptor binding.
     *
     * @param annotationType The annotation type
     * @return true if the annotation type is an interceptor binding, false otherwise
     */
    @Override
    public boolean isInterceptorBinding(Class<? extends Annotation> annotationType) {
        return withExtensions(() -> BceDeployment.has(annotationType, jakarta.interceptor.InterceptorBinding.class));
    }

    /**
     * Gets the interceptor binding definition for an annotation type.
     *
     * @param bindingType The annotation type
     * @return The interceptor binding definition
     */
    @Override
    public Set<Annotation> getInterceptorBindingDefinition(Class<? extends Annotation> bindingType) {
        if (!isInterceptorBinding(bindingType)) throw new IllegalArgumentException("Not an interceptor binding: " + bindingType);
        return withExtensions(() -> Set.copyOf(BceDeployment.annotations(bindingType)));
    }

    /**
     * Checks if two interceptor bindings are equivalent.
     *
     * @param binding1 The first interceptor binding
     * @param binding2 The second interceptor binding
     * @return true if the interceptor bindings are equivalent, false otherwise
     */
    @Override
    public boolean areInterceptorBindingsEquivalent(Annotation binding1, Annotation binding2) {
        return binding1.equals(binding2);
    }

    /**
     * Gets the hash code for an interceptor binding.
     *
     * @param binding The interceptor binding
     * @return The hash code
     */
    @Override
    public int getInterceptorBindingHashCode(Annotation binding) {
        return binding.hashCode();
    }

    /**
     * Gets the context for a scope type.
     *
     * @param scopeType The scope type
     * @return The context
     */
    @Override
    public Context getContext(Class<? extends Annotation> scopeType) {
        if (scopeType == Dependent.class) return DependentContext.INSTANCE;
        var normal = beanManager.normalContext(scopeType);
        if (normal != null) {
            if (!normal.isActive()) throw new ContextNotActiveException("Inactive Guiced context for " + scopeType);
            return normal;
        }
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates an interception factory.
     *
     * @param <T> The type of the bean
     * @param ctx The creational context
     * @param clazz The class of the bean
     * @return The interception factory
     */
    @Override
    public <T> InterceptionFactory<T> createInterceptionFactory(CreationalContext<T> ctx, Class<T> clazz) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates an annotated type.
     *
     * @param <T> The type of the bean
     * @param type The class of the bean
     * @return The annotated type
     */
    @Override
    public <T> AnnotatedType<T> createAnnotatedType(Class<T> type) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates bean attributes.
     *
     * @param <T> The type of the bean
     * @param annotatedType The annotated type
     * @return The bean attributes
     */
    @Override
    public <T> BeanAttributes<T> createBeanAttributes(AnnotatedType<T> annotatedType) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates bean attributes.
     *
     * @param annotatedMember The annotated member
     * @return The bean attributes
     */
    @Override
    public BeanAttributes<?> createBeanAttributes(AnnotatedMember<?> annotatedMember) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Gets an injection target factory.
     *
     * @param <T> The type of the bean
     * @param annotatedType The annotated type
     * @return The injection target factory
     */
    @Override
    public <T> InjectionTargetFactory<T> getInjectionTargetFactory(AnnotatedType<T> annotatedType) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates a bean.
     *
     * @param <T> The type of the bean
     * @param attributes The bean attributes
     * @param beanClass The bean class
     * @param injectionTargetFactory The injection target factory
     * @return The bean
     */
    @Override
    public <T> Bean<T> createBean(
            BeanAttributes<T> attributes, Class<T> beanClass, InjectionTargetFactory<T> injectionTargetFactory) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates a bean.
     *
     * @param <T> The type of the bean
     * @param <X> The type of the producer
     * @param attributes The bean attributes
     * @param beanClass The bean class
     * @param producerFactory The producer factory
     * @return The bean
     */
    @Override
    public <T, X> Bean<T> createBean(
            BeanAttributes<T> attributes, Class<X> beanClass, ProducerFactory<X> producerFactory) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Gets a producer factory for a field.
     *
     * @param <X> The type of the bean containing the producer field
     * @param field The field
     * @param declaringBean The bean declaring the producer field
     * @return The producer factory
     */
    @Override
    public <X> ProducerFactory<X> getProducerFactory(AnnotatedField<? super X> field, Bean<X> declaringBean) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates an injection point.
     *
     * @param field The field
     * @return The injection point
     */
    @Override
    public InjectionPoint createInjectionPoint(AnnotatedField<?> field) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Creates an injection point.
     *
     * @param parameter The parameter
     * @return The injection point
     */
    @Override
    public InjectionPoint createInjectionPoint(AnnotatedParameter<?> parameter) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Gets a producer factory for a method.
     *
     * @param <X> The type of the bean containing the producer method
     * @param method The method
     * @param declaringBean The bean declaring the producer method
     * @return The producer factory
     */
    @Override
    public <X> ProducerFactory<X> getProducerFactory(AnnotatedMethod<? super X> method, Bean<X> declaringBean) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Gets an extension.
     *
     * @param <T> The type of the extension
     * @param extensionClass The extension class
     * @return The extension
     */
    @Override
    public <T extends Extension> T getExtension(Class<T> extensionClass) {
        throw new UnsupportedOperationException("Not implemented");
    }

    /**
     * Gets the contexts for a scope type.
     *
     * @param scopeType The scope type
     * @return The contexts
     */
    @Override
    public Collection<Context> getContexts(Class<? extends Annotation> scopeType) {
        if (scopeType == Dependent.class) return List.of(DependentContext.INSTANCE);
        var normal = beanManager.normalContext(scopeType);
        if (normal != null) return List.of(normal);
        return Collections.emptyList();
    }

    /**
     * Gets the event object.
     *
     * @return The event object
     */
    @Override
    public Event<Object> getEvent() {
        return new CdiEvent<>(this, Object.class, Set.of());
    }

    /**
     * Creates an instance.
     *
     * @return The instance
     */
    @Override
    public Instance<Object> createInstance() {
        return new CdiInstance<>(this, Object.class, Set.of());
    }

    /**
     * Gets the EL resolver.
     *
     * @return The EL resolver
     * @deprecated This method is deprecated in Jakarta CDI 4.0
     */
    @Override
    @Deprecated(forRemoval = true)
    @SuppressWarnings("removal")
    public ELResolver getELResolver() {
        // Create a simple ELResolver that doesn't resolve anything
        return new ELResolver() {
            @Override
            public Object getValue(jakarta.el.ELContext context, Object base, Object property) {
                return null;
            }

            @Override
            public Class<?> getType(jakarta.el.ELContext context, Object base, Object property) {
                return null;
            }

            @Override
            public void setValue(jakarta.el.ELContext context, Object base, Object property, Object value) {
                // No-op
            }

            @Override
            public boolean isReadOnly(jakarta.el.ELContext context, Object base, Object property) {
                return true;
            }

            @Override
            public Class<?> getCommonPropertyType(jakarta.el.ELContext context, Object base) {
                return null;
            }
        };
    }

    /**
     * Wraps an expression factory.
     *
     * @param expressionFactory The expression factory
     * @return The wrapped expression factory
     * @deprecated This method is deprecated in Jakarta CDI 4.0
     */
    @Override
    @Deprecated(forRemoval = true)
    @SuppressWarnings("removal")
    public ExpressionFactory wrapExpressionFactory(ExpressionFactory expressionFactory) {
        // Simply return the provided expression factory without wrapping it
        return expressionFactory;
    }
}
