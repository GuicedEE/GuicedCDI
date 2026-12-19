// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilder;
import jakarta.enterprise.inject.build.compatible.spi.AnnotationBuilderFactory;
import jakarta.enterprise.inject.build.compatible.spi.BuildServices;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.AnnotationMember;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.enterprise.lang.model.types.Type;

import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;

/** Creates runtime annotation values for extension configuration and synthetic parameters. */
public final class BceAnnotations implements BuildServices, AnnotationBuilderFactory {
    @Override public int getPriority() { return 0; }
    @Override public AnnotationBuilderFactory annotationBuilderFactory() { return this; }
    @Override public AnnotationBuilder create(Class<? extends Annotation> type) { return new Builder(type); }
    @Override public AnnotationBuilder create(ClassInfo type) {
        return create(BceModel.javaClass(type).asSubclass(Annotation.class));
    }

    static Annotation annotation(Class<? extends Annotation> type) {
        return annotation(type, Map.of());
    }

    static Annotation annotation(AnnotationInfo info) {
        if (info instanceof BceModel.AnnotationView view) return view.annotation();
        var members = new LinkedHashMap<String, Object>();
        info.members().forEach((name, member) -> members.put(name, member));
        return annotation(BceModel.javaClass(info.declaration()).asSubclass(Annotation.class), members);
    }

    private static Annotation annotation(Class<? extends Annotation> type, Map<String, Object> values) {
        var members = new LinkedHashMap<String, Object>();
        for (var method : type.getDeclaredMethods()) {
            var value = values.getOrDefault(method.getName(), method.getDefaultValue());
            if (value == null)
                throw new IllegalArgumentException("Missing " + type.getName() + "." + method.getName());
            members.put(method.getName(), asJavaValue(value, method.getReturnType()));
        }
        if (!members.keySet().containsAll(values.keySet()))
            throw new IllegalArgumentException("Unknown annotation member on " + type.getName() + ": " + values.keySet());
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
                switch (method.getName()) {
                    case "annotationType" -> type;
                    case "equals" -> args[0] instanceof Annotation other && other.annotationType() == type
                            && members.entrySet().stream().allMatch(e -> Objects.deepEquals(e.getValue(), value(other, e.getKey())));
                    case "hashCode" -> members.entrySet().stream().mapToInt(e ->
                            (127 * e.getKey().hashCode()) ^ (Arrays.deepHashCode(new Object[]{e.getValue()}) - 31)).sum();
                    case "toString" -> "@" + type.getName() + members;
                    default -> copyArray(members.get(method.getName()));
                }));
    }

    static Object value(Annotation annotation, String name) {
        try { return value(annotation.annotationType().getDeclaredMethod(name), annotation); }
        catch (NoSuchMethodException e) { throw new IllegalArgumentException("Unknown annotation member " + name, e); }
    }

    static Object value(Method member, Annotation annotation) {
        try {
            if (!member.canAccess(annotation)) member.trySetAccessible();
            return member.invoke(annotation);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Cannot read " + member, e);
        }
    }

    static Object copyArray(Object value) {
        if (value == null || !value.getClass().isArray()) return value;
        int length = Array.getLength(value);
        Object copy = Array.newInstance(value.getClass().getComponentType(), length);
        System.arraycopy(value, 0, copy, 0, length);
        return copy;
    }

    static Object asJavaValue(Object value, Class<?> type) {
        return switch (value) {
            case BceModel.MemberView member -> asJavaValue(member.value(), type);
            case AnnotationMember member -> switch (member.kind()) {
                case BOOLEAN -> member.asBoolean();
                case BYTE -> member.asByte();
                case SHORT -> member.asShort();
                case INT -> member.asInt();
                case LONG -> member.asLong();
                case FLOAT -> member.asFloat();
                case DOUBLE -> member.asDouble();
                case CHAR -> member.asChar();
                case STRING -> member.asString();
                case ENUM -> enumValue(BceModel.javaClass(member.asEnumClass()), member.asEnumConstant());
                case CLASS -> asJavaValue(member.asType(), type);
                case NESTED_ANNOTATION -> annotation(member.asNestedAnnotation());
                case ARRAY -> asJavaValue(member.asArray().toArray(), type);
            };
            case AnnotationInfo info -> annotation(info);
            case ClassInfo info -> BceModel.javaClass(info);
            case Type info -> {
                var java = BceModel.javaType(info);
                if (!(java instanceof Class<?>)) throw new IllegalArgumentException("Not a class literal: " + java);
                yield java;
            }
            default -> {
                if (type.isArray() && value.getClass().isArray()) {
                    var component = type.getComponentType();
                    int size = Array.getLength(value);
                    var array = Array.newInstance(component, size);
                    for (int i = 0; i < size; i++) Array.set(array, i, asJavaValue(Array.get(value, i), component));
                    yield array;
                }
                if (!com.google.common.primitives.Primitives.wrap(type).isInstance(value))
                    throw new IllegalArgumentException(value + " is not a value of " + type.getName());
                yield value;
            }
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // The builder supplies the enum class and the constant name.
    private static Enum<?> enumValue(Class<?> type, String name) {
        return Enum.valueOf((Class) type.asSubclass(Enum.class), name);
    }

    private static Object enumValues(Class<?> type, String[] names) {
        var result = Array.newInstance(type, names.length);
        for (int i = 0; i < names.length; i++) Array.set(result, i, enumValue(type, names[i]));
        return result;
    }

    private static final class Builder implements AnnotationBuilder {
        private final Class<? extends Annotation> type;
        private final Map<String, Object> members = new LinkedHashMap<>();

        Builder(Class<? extends Annotation> type) { this.type = type; }
        private AnnotationBuilder put(String name, Object value) {
            members.put(Objects.requireNonNull(name), copyArray(Objects.requireNonNull(value)));
            return this;
        }
        @Override public AnnotationInfo build() { return new BceModel.AnnotationView(annotation(type, members)); }

        @Override public AnnotationBuilder member(String name, boolean value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, boolean[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, byte value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, byte[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, short value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, short[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, int value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, int[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, long value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, long[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, float value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, float[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, double value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, double[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, char value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, char[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, String value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, String[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Enum<?> value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Enum<?>[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Class<?> value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Class<?>[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, ClassInfo value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, ClassInfo[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Type value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Type[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, AnnotationInfo value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, AnnotationInfo[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Annotation value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Annotation[] value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, AnnotationMember value) { return put(name, value); }
        @Override public AnnotationBuilder member(String name, Class<? extends Enum<?>> type, String constant) {
            return put(name, enumValue(type, constant));
        }
        @Override public AnnotationBuilder member(String name, Class<? extends Enum<?>> type, String[] constants) {
            return put(name, enumValues(type, constants));
        }
        @Override public AnnotationBuilder member(String name, ClassInfo type, String constant) {
            return put(name, enumValue(BceModel.javaClass(type), constant));
        }
        @Override public AnnotationBuilder member(String name, ClassInfo type, String[] constants) {
            return put(name, enumValues(BceModel.javaClass(type), constants));
        }
    }
}
