// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.event.Reception;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.build.compatible.spi.*;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.enterprise.inject.spi.InterceptionType;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.*;
import jakarta.enterprise.lang.model.types.Type;
import jakarta.inject.Named;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/** Registration-phase views over the same beans and observers used for resolution. */
final class BceMetadata {
    private BceMetadata() {}

    static BeanInfo bean(Bean<?> bean) { return new BeanView(bean); }

    private record Scope(Class<? extends Annotation> scope) implements ScopeInfo {
        @Override public ClassInfo annotation() { return BceModel.declaration(scope); }
        @Override public boolean isNormal() {
            var custom = BceDeployment.registeredContext(scope);
            return custom == null ? BceDeployment.has(scope, NormalScope.class) : custom.normal();
        }
    }

    private record Stereotype(Class<? extends Annotation> type) implements StereotypeInfo {
        @Override public ScopeInfo defaultScope() { return new Scope(ManagedBean.scope(type, Set.of())); }
        @Override public Collection<AnnotationInfo> interceptorBindings() {
            return BceModel.annotations(CdiInterceptors.bindings(type));
        }
        @Override public boolean isAlternative() { return BceDeployment.has(type, Alternative.class); }
        @Override public Integer priority() {
            var value = ManagedBean.priority(type, ManagedBean.stereotypes(type));
            return value == null ? null : value.value();
        }
        @Override public boolean isNamed() { return BceDeployment.has(type, Named.class); }
    }

    private record Point(InjectionPoint value) implements InjectionPointInfo {
        @Override public Type type() { return BceModel.type(value.getType()); }
        @Override public Collection<AnnotationInfo> qualifiers() { return BceModel.annotations(value.getQualifiers()); }
        @Override public DeclarationInfo declaration() {
            return value instanceof CdiInjectionPoint point ? BceModel.declaration(point.site()) : null;
        }
    }

    private static class BeanView implements BeanInfo {
        final Bean<?> bean;
        BeanView(Bean<?> bean) { this.bean = bean; }
        @Override public ScopeInfo scope() { return new Scope(bean.getScope()); }
        @Override public Collection<Type> types() { return bean.getTypes().stream().map(BceModel::type).toList(); }
        @Override public Collection<AnnotationInfo> qualifiers() { return BceModel.annotations(bean.getQualifiers()); }
        @Override public ClassInfo declaringClass() { return BceModel.declaration(bean.getBeanClass()); }
        @Override public boolean isClassBean() { return bean instanceof ManagedBean<?>; }
        @Override public boolean isProducerMethod() { return producerMethod() != null; }
        @Override public boolean isProducerField() { return producerField() != null; }
        @Override public boolean isSynthetic() { return bean instanceof BceSynthesis.SyntheticBean<?>; }
        @Override public MethodInfo producerMethod() {
            return bean instanceof ProducerBean<?> producer && producer.member() instanceof Method method
                    ? new BceModel.MethodDeclaration(method) : null;
        }
        @Override public FieldInfo producerField() {
            return bean instanceof ProducerBean<?> producer && producer.member() instanceof Field field
                    ? new BceModel.FieldDeclaration(field) : null;
        }
        @Override public boolean isAlternative() { return bean.isAlternative(); }
        @Override public Integer priority() {
            if (bean instanceof BceSynthesis.SyntheticBean<?> synthetic) return synthetic.priority();
            int priority = GuiceCDIBeanManagerAdapter.priority(bean);
            return priority == Integer.MIN_VALUE ? null : priority;
        }
        @Override public String name() { return bean.getName(); }
        @Override public DisposerInfo disposer() {
            if (!(bean instanceof ProducerBean<?> producer) || producer.disposer() == null) return null;
            var call = producer.disposer();
            return new DisposerInfo() {
                @Override public MethodInfo disposerMethod() { return new BceModel.MethodDeclaration(call.method); }
                @Override public ParameterInfo disposedParameter() { return disposerMethod().parameters().get(call.position); }
            };
        }
        @Override public Collection<StereotypeInfo> stereotypes() {
            return bean.getStereotypes().stream().<StereotypeInfo>map(Stereotype::new).toList();
        }
        @Override public Collection<InjectionPointInfo> injectionPoints() {
            return bean.getInjectionPoints().stream().<InjectionPointInfo>map(Point::new).toList();
        }
    }

    private static final class Intercepting extends BeanView implements InterceptorInfo {
        private final CdiInterceptors.InterceptorType interceptor;

        Intercepting(CdiInterceptors.InterceptorType interceptor) {
            super(new ManagedBean<>(interceptor.type(), null));
            this.interceptor = interceptor;
        }

        @Override public Collection<AnnotationInfo> interceptorBindings() {
            return BceModel.annotations(interceptor.required());
        }

        @Override public boolean intercepts(InterceptionType type) {
            return interceptor.callbacks().containsKey(switch (type) {
                case AROUND_INVOKE -> jakarta.interceptor.AroundInvoke.class;
                case AROUND_CONSTRUCT -> jakarta.interceptor.AroundConstruct.class;
                case AROUND_TIMEOUT -> jakarta.interceptor.AroundTimeout.class;
                case POST_CONSTRUCT -> jakarta.annotation.PostConstruct.class;
                case PRE_DESTROY -> jakarta.annotation.PreDestroy.class;
                case PRE_PASSIVATE, POST_ACTIVATE -> null;
            });
        }
    }

    static BeanInfo interceptor(CdiInterceptors.InterceptorType interceptor) { return new Intercepting(interceptor); }

    record Observed(CdiObservers.Notification observer, Collection<Bean<?>> beans) implements ObserverInfo {
        @Override public Type eventType() { return BceModel.type(observer.getObservedType()); }
        @Override public Collection<AnnotationInfo> qualifiers() { return BceModel.annotations(observer.getObservedQualifiers()); }
        @Override public ClassInfo declaringClass() { return BceModel.declaration(observer.getBeanClass()); }
        @Override public MethodInfo observerMethod() {
            return observer instanceof CdiObservers.Observer method ? new BceModel.MethodDeclaration(method.call().method) : null;
        }
        @Override public ParameterInfo eventParameter() {
            return observer instanceof CdiObservers.Observer method
                    ? observerMethod().parameters().get(method.call().position) : null;
        }
        @Override public BeanInfo bean() {
            if (isSynthetic()) return null;
            return beans.stream().filter(bean -> bean.getBeanClass() == observer.getBeanClass()
                    && bean instanceof ManagedBean).findFirst().map(BceMetadata::bean).orElse(null);
        }
        @Override public boolean isSynthetic() { return !(observer instanceof CdiObservers.Observer); }
        @Override public int priority() { return observer.getPriority(); }
        @Override public boolean isAsync() { return observer.isAsync(); }
        @Override public Reception reception() { return observer.getReception(); }
        @Override public TransactionPhase transactionPhase() { return observer.getTransactionPhase(); }
    }
}
