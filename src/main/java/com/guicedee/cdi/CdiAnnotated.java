// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.common.reflect.TypeToken;
import com.google.inject.TypeLiteral;
import jakarta.enterprise.inject.spi.Annotated;
import jakarta.enterprise.inject.spi.AnnotatedCallable;
import jakarta.enterprise.inject.spi.AnnotatedConstructor;
import jakarta.enterprise.inject.spi.AnnotatedField;
import jakarta.enterprise.inject.spi.AnnotatedMember;
import jakarta.enterprise.inject.spi.AnnotatedMethod;
import jakarta.enterprise.inject.spi.AnnotatedParameter;
import jakarta.enterprise.inject.spi.AnnotatedType;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Reflection views of the CDI annotated elements exposed by injection-point metadata. */
abstract class CdiAnnotated implements Annotated {
    private final Type baseType;
    private final AnnotatedElement element;
    private final BceDeployment extensions;

    CdiAnnotated(Type baseType, AnnotatedElement element) {
        this.baseType = baseType;
        this.element = element;
        extensions = BceDeployment.current();
    }

    static Annotated injectionSite(TypeLiteral<?> owner, AnnotatedElement site, Type type) {
        if (site instanceof Field field)
            return new FieldView<>(field, declaringType(owner, field.getDeclaringClass()), type);
        var parameter = (Parameter) site;
        var executable = parameter.getDeclaringExecutable();
        var declaring = declaringType(owner, executable.getDeclaringClass());
        var callable = executable instanceof Method method ? new MethodView<>(method, declaring)
                : new ConstructorView<>((Constructor<?>) executable, declaring);
        return new ParameterView<>(parameter, callable, List.of(executable.getParameters()).indexOf(parameter), type);
    }

    private static TypeView<?> declaringType(TypeLiteral<?> owner, Class<?> declaring) {
        return new TypeView<>(owner.getSupertype(declaring));
    }

    @Override public Type getBaseType() { return baseType; }
    @Override public Set<Type> getTypeClosure() {
        return TypeToken.of(baseType).getTypes().stream().map(TypeToken::getType).collect(Collectors.toUnmodifiableSet());
    }
    @Override public <A extends Annotation> A getAnnotation(Class<A> type) {
        return BceDeployment.using(extensions, () -> BceDeployment.annotation(element, type));
    }
    @Override public <A extends Annotation> Set<A> getAnnotations(Class<A> type) {
        return BceDeployment.using(extensions, () -> {
            if (!BceDeployment.changed(element)) return Set.of(element.getAnnotationsByType(type));
            var result = new LinkedHashSet<A>();
            var repeatable = type.getAnnotation(java.lang.annotation.Repeatable.class);
            for (var annotation : BceDeployment.annotations(element)) {
                if (annotation.annotationType() == type) result.add(type.cast(annotation));
                else if (repeatable != null && annotation.annotationType() == repeatable.value()) {
                    Object members = BceAnnotations.value(annotation, "value");
                    for (int i = 0; i < java.lang.reflect.Array.getLength(members); i++)
                        result.add(type.cast(java.lang.reflect.Array.get(members, i)));
                }
            }
            return Set.copyOf(result);
        });
    }
    @Override public Set<Annotation> getAnnotations() {
        return BceDeployment.using(extensions, () -> Set.copyOf(BceDeployment.annotations(element)));
    }
    @Override public boolean isAnnotationPresent(Class<? extends Annotation> type) { return getAnnotation(type) != null; }

    private static final class TypeView<X> extends CdiAnnotated implements AnnotatedType<X> {
        private final TypeLiteral<X> literal;

        TypeView(TypeLiteral<X> literal) {
            super(literal.getType(), literal.getRawType());
            this.literal = literal;
        }

        @Override @SuppressWarnings("unchecked") public Class<X> getJavaClass() { return (Class<X>) literal.getRawType(); }
        @Override public Set<AnnotatedConstructor<X>> getConstructors() {
            Set<AnnotatedConstructor<X>> result = new LinkedHashSet<>();
            for (var constructor : getJavaClass().getDeclaredConstructors()) result.add(new ConstructorView<>(constructor, this));
            return Set.copyOf(result);
        }
        @Override public Set<AnnotatedMethod<? super X>> getMethods() {
            Set<AnnotatedMethod<? super X>> result = new LinkedHashSet<>();
            for (Class<? super X> type = getJavaClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                var declaring = supertype(type);
                for (var method : type.getDeclaredMethods()) result.add(new MethodView<>(method, declaring));
            }
            return Set.copyOf(result);
        }
        @Override public Set<AnnotatedField<? super X>> getFields() {
            Set<AnnotatedField<? super X>> result = new LinkedHashSet<>();
            for (Class<? super X> type = getJavaClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                var declaring = supertype(type);
                for (var field : type.getDeclaredFields()) result.add(new FieldView<>(field, declaring, literal.getFieldType(field).getType()));
            }
            return Set.copyOf(result);
        }

        @SuppressWarnings("unchecked")
        private TypeView<? super X> supertype(Class<? super X> type) {
            return new TypeView<>((TypeLiteral<? super X>) literal.getSupertype(type));
        }
    }

    private abstract static class MemberView<X, M extends Member & AnnotatedElement> extends CdiAnnotated implements AnnotatedMember<X> {
        private final M member;
        final TypeView<X> declaring;

        MemberView(M member, TypeView<X> declaring, Type baseType) {
            super(baseType, member);
            this.member = member;
            this.declaring = declaring;
        }

        @Override public M getJavaMember() { return member; }
        @Override public boolean isStatic() { return Modifier.isStatic(member.getModifiers()); }
        @Override public AnnotatedType<X> getDeclaringType() { return declaring; }
    }

    private static final class FieldView<X> extends MemberView<X, Field> implements AnnotatedField<X> {
        FieldView(Field field, TypeView<X> declaring, Type type) { super(field, declaring, type); }
    }

    private abstract static class CallableView<X, M extends Executable> extends MemberView<X, M> implements AnnotatedCallable<X> {
        CallableView(M member, TypeView<X> declaring, Type type) { super(member, declaring, type); }
        @Override public List<AnnotatedParameter<X>> getParameters() {
            var parameters = getJavaMember().getParameters();
            var types = declaring.literal.getParameterTypes(getJavaMember());
            List<AnnotatedParameter<X>> result = new ArrayList<>(parameters.length);
            for (int i = 0; i < parameters.length; i++) result.add(new ParameterView<>(parameters[i], this, i, types.get(i).getType()));
            return List.copyOf(result);
        }
    }

    private static final class MethodView<X> extends CallableView<X, Method> implements AnnotatedMethod<X> {
        MethodView(Method method, TypeView<X> declaring) { super(method, declaring, declaring.literal.getReturnType(method).getType()); }
    }

    private static final class ConstructorView<X> extends CallableView<X, Constructor<X>> implements AnnotatedConstructor<X> {
        @SuppressWarnings("unchecked") ConstructorView(Constructor<?> constructor, TypeView<X> declaring) {
            super((Constructor<X>) constructor, declaring, declaring.getBaseType());
        }
    }

    private static final class ParameterView<X> extends CdiAnnotated implements AnnotatedParameter<X> {
        private final AnnotatedCallable<X> declaring;
        private final int index;

        ParameterView(Parameter parameter, AnnotatedCallable<X> declaring, int index, Type type) {
            super(type, parameter);
            this.declaring = declaring;
            this.index = index;
        }

        @Override public int getPosition() { return index; }
        @Override public AnnotatedCallable<X> getDeclaringCallable() { return declaring; }
    }
}
