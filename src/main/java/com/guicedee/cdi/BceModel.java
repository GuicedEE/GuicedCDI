// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.google.inject.util.Types;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.AnnotationMember;
import jakarta.enterprise.lang.model.AnnotationTarget;
import jakarta.enterprise.lang.model.declarations.*;
import jakarta.enterprise.lang.model.types.*;

import java.lang.annotation.Annotation;
import java.lang.annotation.Inherited;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.AnnotatedArrayType;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.AnnotatedWildcardType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Reflective language model used by the build-compatible extension SPI. */
final class BceModel {
    private BceModel() {}

    static ClassDeclaration declaration(Class<?> type) { return new ClassDeclaration(type); }
    static Class<?> javaClass(ClassInfo type) { return ((ClassDeclaration) type).javaClass(); }
    static java.lang.reflect.Type javaType(Type type) { return ((TypeView) type).javaType; }

    static DeclarationInfo declaration(AnnotatedElement element) {
        return switch (element) {
            case Class<?> type -> declaration(type);
            case Executable method -> new MethodDeclaration(method);
            case Field field -> new FieldDeclaration(field);
            case Parameter parameter -> new ParameterDeclaration(parameter);
            case Package pkg -> new PackageDeclaration(pkg);
            case RecordComponent component -> new RecordDeclaration(component);
            default -> throw new IllegalArgumentException("Not a Java declaration: " + element);
        };
    }

    static Collection<AnnotationInfo> annotations(Collection<Annotation> annotations) {
        return annotations.stream().<AnnotationInfo>map(AnnotationView::new).toList();
    }

    private abstract static class Target implements AnnotationTarget {
        abstract Collection<Annotation> javaAnnotations();

        @Override public boolean hasAnnotation(Class<? extends Annotation> type) { return annotation(type) != null; }
        @Override public boolean hasAnnotation(Predicate<AnnotationInfo> predicate) { return annotations().stream().anyMatch(predicate); }
        @Override public <T extends Annotation> AnnotationInfo annotation(Class<T> type) {
            return javaAnnotations().stream().filter(annotation -> annotation.annotationType() == type)
                    .findFirst().map(AnnotationView::new).orElse(null);
        }
        @Override public <T extends Annotation> Collection<AnnotationInfo> repeatableAnnotation(Class<T> type) {
            return expandRepeatable(type, javaAnnotations());
        }
        static Collection<AnnotationInfo> expandRepeatable(Class<? extends Annotation> type,
                                                            Collection<Annotation> annotations) {
            var result = new ArrayList<Annotation>();
            var repeatable = type.getAnnotation(java.lang.annotation.Repeatable.class);
            for (var annotation : annotations) {
                if (annotation.annotationType() == type) result.add(annotation);
                else if (repeatable != null && annotation.annotationType() == repeatable.value())
                    Collections.addAll(result, (Annotation[]) BceAnnotations.value(annotation, "value"));
            }
            return BceModel.annotations(result);
        }
        @Override public Collection<AnnotationInfo> annotations(Predicate<AnnotationInfo> predicate) {
            return annotations().stream().filter(predicate).toList();
        }
        @Override public Collection<AnnotationInfo> annotations() { return BceModel.annotations(javaAnnotations()); }
    }

    abstract static class Declaration<E extends AnnotatedElement> extends Target implements DeclarationInfo {
        final E element;
        Declaration(E element) { this.element = element; }
        @Override Collection<Annotation> javaAnnotations() { return BceDeployment.declarationAnnotations(element); }
        @Override public final boolean equals(Object other) {
            return other instanceof Declaration<?> d && element.equals(d.element);
        }
        @Override public final int hashCode() { return element.hashCode(); }
        @Override public String toString() { return element.toString(); }
    }

    static final class ClassDeclaration extends Declaration<Class<?>> implements ClassInfo {
        ClassDeclaration(Class<?> element) { super(element); }
        Class<?> javaClass() { return element; }
        @Override Collection<Annotation> javaAnnotations() { return BceDeployment.annotations(element); }
        @Override public <T extends Annotation> Collection<AnnotationInfo> repeatableAnnotation(Class<T> type) {
            for (var owner = element; owner != null; owner = owner.getSuperclass()) {
                var annotations = expandRepeatable(type, BceDeployment.declarationAnnotations(owner));
                if (!annotations.isEmpty() || !BceDeployment.has(type, Inherited.class)) return annotations;
            }
            return List.of();
        }
        @Override public String name() { return element.getName(); }
        @Override public String simpleName() { return element.getSimpleName(); }
        @Override public PackageInfo packageInfo() { return new PackageDeclaration(element.getPackage()); }
        @Override public List<TypeVariable> typeParameters() { return variables(element.getTypeParameters()); }
        @Override public Type superClass() { return type(element.getAnnotatedSuperclass()); }
        @Override public ClassInfo superClassDeclaration() {
            return element.getSuperclass() == null ? null : declaration(element.getSuperclass());
        }
        @Override public List<Type> superInterfaces() { return annotatedTypes(element.getAnnotatedInterfaces()); }
        @Override public List<ClassInfo> superInterfacesDeclarations() {
            return Arrays.stream(element.getInterfaces()).<ClassInfo>map(BceModel::declaration).toList();
        }
        @Override public boolean isPlainClass() { return !isInterface() && !isEnum() && !isAnnotation() && !isRecord(); }
        @Override public boolean isInterface() { return element.isInterface() && !element.isAnnotation(); }
        @Override public boolean isEnum() { return element.isEnum(); }
        @Override public boolean isAnnotation() { return element.isAnnotation(); }
        @Override public boolean isRecord() { return element.isRecord(); }
        @Override public boolean isAbstract() { return Modifier.isAbstract(modifiers()); }
        @Override public boolean isFinal() { return Modifier.isFinal(modifiers()); }
        @Override public int modifiers() { return element.getModifiers(); }
        @Override public Collection<MethodInfo> constructors() {
            return Arrays.stream(element.getDeclaredConstructors()).filter(c -> !c.isSynthetic())
                    .<MethodInfo>map(MethodDeclaration::new).toList();
        }
        @Override public Collection<MethodInfo> methods() {
            return memberOwners().stream().flatMap(owner -> Arrays.stream(owner.getDeclaredMethods()))
                    .filter(m -> !m.isSynthetic())
                    .<MethodInfo>map(MethodDeclaration::new).toList();
        }
        @Override public Collection<FieldInfo> fields() {
            return memberOwners().stream().flatMap(owner -> Arrays.stream(owner.getDeclaredFields()))
                    .filter(f -> !f.isSynthetic())
                    .<FieldInfo>map(FieldDeclaration::new).toList();
        }
        private Set<Class<?>> memberOwners() {
            var owners = new LinkedHashSet<Class<?>>();
            var pending = new ArrayDeque<Class<?>>();
            pending.add(element);
            while (!pending.isEmpty()) {
                var owner = pending.removeFirst();
                if (!owners.add(owner)) continue;
                var superclass = owner.getSuperclass();
                if (superclass != null && superclass != Object.class) pending.addLast(superclass);
                Collections.addAll(pending, owner.getInterfaces());
            }
            return owners;
        }
        @Override public Collection<RecordComponentInfo> recordComponents() {
            return isRecord() ? Arrays.stream(element.getRecordComponents())
                    .<RecordComponentInfo>map(RecordDeclaration::new).toList() : List.of();
        }
    }

    private static final class PackageDeclaration extends Declaration<Package> implements PackageInfo {
        PackageDeclaration(Package element) { super(element); }
        @Override public String name() { return element.getName(); }
    }

    private static final class RecordDeclaration extends Declaration<RecordComponent> implements RecordComponentInfo {
        RecordDeclaration(RecordComponent element) { super(element); }
        @Override public String name() { return element.getName(); }
        @Override public Type type() { return BceModel.type(element.getAnnotatedType()); }
        @Override public ClassInfo declaringRecord() { return declaration(element.getDeclaringRecord()); }
        @Override public FieldInfo field() {
            try { return new FieldDeclaration(element.getDeclaringRecord().getDeclaredField(element.getName())); }
            catch (NoSuchFieldException failure) { throw new IllegalStateException(failure); }
        }
        @Override public MethodInfo accessor() { return new MethodDeclaration(element.getAccessor()); }
    }

    static final class MethodDeclaration extends Declaration<Executable> implements MethodInfo {
        MethodDeclaration(Executable element) { super(element); }
        @Override public String name() { return element.getName(); }
        @Override public List<ParameterInfo> parameters() {
            return sourceParameters(element).<ParameterInfo>map(ParameterDeclaration::new).toList();
        }
        @Override public Type returnType() { return type(element.getAnnotatedReturnType()); }
        @Override public Type receiverType() { return type(element.getAnnotatedReceiverType()); }
        @Override public List<Type> throwsTypes() { return annotatedTypes(element.getAnnotatedExceptionTypes()); }
        @Override public List<TypeVariable> typeParameters() { return variables(element.getTypeParameters()); }
        @Override public boolean isConstructor() { return element instanceof Constructor<?>; }
        @Override public boolean isStatic() { return Modifier.isStatic(modifiers()); }
        @Override public boolean isAbstract() { return Modifier.isAbstract(modifiers()); }
        @Override public boolean isFinal() { return Modifier.isFinal(modifiers()); }
        @Override public int modifiers() { return element.getModifiers(); }
        @Override public ClassInfo declaringClass() { return declaration(element.getDeclaringClass()); }
    }

    static final class FieldDeclaration extends Declaration<Field> implements FieldInfo {
        FieldDeclaration(Field element) { super(element); }
        @Override public String name() { return element.getName(); }
        @Override public Type type() { return BceModel.type(element.getAnnotatedType()); }
        @Override public boolean isStatic() { return Modifier.isStatic(modifiers()); }
        @Override public boolean isFinal() { return Modifier.isFinal(modifiers()); }
        @Override public int modifiers() { return element.getModifiers(); }
        @Override public ClassInfo declaringClass() { return declaration(element.getDeclaringClass()); }
    }

    static final class ParameterDeclaration extends Declaration<Parameter> implements ParameterInfo {
        ParameterDeclaration(Parameter element) { super(element); }
        @Override public String name() {
            return element.isNamePresent() || !enumConstructor(element.getDeclaringExecutable())
                    ? element.getName() : "arg" + enumParameterPosition();
        }
        @Override public Type type() {
            var executable = element.getDeclaringExecutable();
            if (!enumConstructor(executable)) return BceModel.type(element.getAnnotatedType());

            // Enum constructor descriptors include a name and ordinal. Class files index type
            // annotations by source parameter, so reflection attaches them two slots too early.
            int position = enumParameterPosition();
            var genericTypes = executable.getGenericParameterTypes();
            var javaType = genericTypes.length == executable.getParameterCount() - 2
                    ? genericTypes[position] : element.getParameterizedType();
            return BceModel.type(javaType, executable.getAnnotatedParameterTypes()[position]);
        }
        private int enumParameterPosition() {
            return Arrays.asList(element.getDeclaringExecutable().getParameters()).indexOf(element) - 2;
        }
        @Override public MethodInfo declaringMethod() { return new MethodDeclaration(element.getDeclaringExecutable()); }
    }

    private static boolean enumConstructor(Executable executable) {
        return executable instanceof Constructor<?> && executable.getDeclaringClass().isEnum();
    }

    static Stream<Parameter> sourceParameters(Executable executable) {
        return Arrays.stream(executable.getParameters()).skip(enumConstructor(executable) ? 2 : 0)
                .filter(parameter -> !parameter.isSynthetic());
    }

    private static List<TypeVariable> variables(java.lang.reflect.TypeVariable<?>[] variables) {
        return Arrays.stream(variables).map(v -> type(v).asTypeVariable()).toList();
    }

    private static List<Type> annotatedTypes(AnnotatedType[] types) {
        return Arrays.stream(types).map(BceModel::type).toList();
    }

    static Type type(AnnotatedType type) { return type == null ? null : type(type.getType(), type); }
    static Type type(java.lang.reflect.Type type) { return type(type, null); }

    private static Type type(java.lang.reflect.Type type, AnnotatedType annotated) {
        return switch (type) {
            case Class<?> c when c == void.class -> new VoidView(annotated);
            case Class<?> c when c.isPrimitive() -> new PrimitiveView(c, annotated);
            case Class<?> c when c.isArray() -> new ArrayView(c, c.getComponentType(), annotated);
            case Class<?> c -> new ClassView(c, annotated);
            case java.lang.reflect.ParameterizedType parameterized -> new ParameterizedView(parameterized, annotated);
            case java.lang.reflect.GenericArrayType array -> new ArrayView(array, array.getGenericComponentType(), annotated);
            case java.lang.reflect.TypeVariable<?> variable -> new VariableView(variable, annotated);
            case java.lang.reflect.WildcardType wildcard -> new WildcardView(wildcard, annotated);
            default -> throw new IllegalArgumentException("Unsupported Java type: " + type);
        };
    }

    private abstract static class TypeView extends Target implements Type {
        final java.lang.reflect.Type javaType;
        final AnnotatedType annotated;
        TypeView(java.lang.reflect.Type javaType, AnnotatedType annotated) {
            this.javaType = javaType;
            this.annotated = annotated;
        }
        @Override Collection<Annotation> javaAnnotations() {
            return annotated == null ? List.of() : List.of(annotated.getAnnotations());
        }
        @Override public boolean equals(Object other) {
            return other instanceof TypeView t && javaType.equals(t.javaType) && javaAnnotations().equals(t.javaAnnotations());
        }
        @Override public int hashCode() { return Objects.hash(javaType, javaAnnotations()); }
        @Override public String toString() { return javaType.getTypeName(); }
    }

    private static final class ClassView extends TypeView implements ClassType {
        ClassView(Class<?> type, AnnotatedType annotated) { super(type, annotated); }
        @Override public ClassInfo declaration() { return BceModel.declaration((Class<?>) javaType); }
    }

    private static final class ParameterizedView extends TypeView implements ParameterizedType {
        private final java.lang.reflect.ParameterizedType type;
        ParameterizedView(java.lang.reflect.ParameterizedType type, AnnotatedType annotated) {
            super(type, annotated);
            this.type = type;
        }
        @Override public ClassType genericClass() { return BceModel.type(type.getRawType()).asClass(); }
        @Override public List<Type> typeArguments() {
            if (annotated instanceof AnnotatedParameterizedType p) return annotatedTypes(p.getAnnotatedActualTypeArguments());
            return Arrays.stream(type.getActualTypeArguments()).map(BceModel::type).toList();
        }
    }

    private static final class ArrayView extends TypeView implements ArrayType {
        private final java.lang.reflect.Type component;
        ArrayView(java.lang.reflect.Type type, java.lang.reflect.Type component, AnnotatedType annotated) {
            super(type, annotated);
            this.component = component;
        }
        @Override public Type componentType() {
            return annotated instanceof AnnotatedArrayType a ? type(a.getAnnotatedGenericComponentType()) : type(component);
        }
    }

    private static final class VariableView extends TypeView implements TypeVariable {
        private final java.lang.reflect.TypeVariable<?> variable;
        VariableView(java.lang.reflect.TypeVariable<?> variable, AnnotatedType annotated) {
            super(variable, annotated);
            this.variable = variable;
        }
        @Override Collection<Annotation> javaAnnotations() {
            return annotated == null ? List.of(variable.getDeclaredAnnotations()) : super.javaAnnotations();
        }
        @Override public String name() { return variable.getName(); }
        @Override public List<Type> bounds() { return annotatedTypes(variable.getAnnotatedBounds()); }
    }

    private static final class WildcardView extends TypeView implements WildcardType {
        private final java.lang.reflect.WildcardType wildcard;
        WildcardView(java.lang.reflect.WildcardType wildcard, AnnotatedType annotated) {
            super(wildcard, annotated);
            this.wildcard = wildcard;
        }
        @Override public Type upperBound() {
            if (lowerBound() != null) return null;
            if (annotated instanceof AnnotatedWildcardType type)
                return BceModel.type(type.getAnnotatedUpperBounds()[0]);
            var bounds = wildcard.getUpperBounds();
            return bounds.length == 0 ? null : type(bounds[0]);
        }
        @Override public Type lowerBound() {
            if (annotated instanceof AnnotatedWildcardType type) {
                var bounds = type.getAnnotatedLowerBounds();
                return bounds.length == 0 ? null : BceModel.type(bounds[0]);
            }
            var bounds = wildcard.getLowerBounds();
            return bounds.length == 0 ? null : type(bounds[0]);
        }
    }

    private static final class PrimitiveView extends TypeView implements PrimitiveType {
        PrimitiveView(Class<?> type, AnnotatedType annotated) { super(type, annotated); }
        @Override public String name() { return javaType.getTypeName(); }
        @Override public PrimitiveKind primitiveKind() { return PrimitiveKind.valueOf(name().toUpperCase(Locale.ROOT)); }
    }

    private static final class VoidView extends TypeView implements VoidType {
        VoidView(AnnotatedType annotated) { super(void.class, annotated); }
        @Override public String name() { return "void"; }
    }

    static final class TypeFactory implements jakarta.enterprise.inject.build.compatible.spi.Types {
        private final ClassLoader loader;
        TypeFactory(ClassLoader loader) { this.loader = loader; }
        @Override public Type of(Class<?> type) { return BceModel.type(type); }
        @Override public VoidType ofVoid() { return of(void.class).asVoid(); }
        @Override public PrimitiveType ofPrimitive(PrimitiveType.PrimitiveKind kind) {
            return of(switch (kind) {
                case BOOLEAN -> boolean.class;
                case BYTE -> byte.class;
                case SHORT -> short.class;
                case INT -> int.class;
                case LONG -> long.class;
                case FLOAT -> float.class;
                case DOUBLE -> double.class;
                case CHAR -> char.class;
            }).asPrimitive();
        }
        @Override public ClassType ofClass(String name) {
            try { return of(Class.forName(name, false, loader)).asClass(); }
            catch (ClassNotFoundException failure) { throw new IllegalArgumentException("Unknown class " + name, failure); }
        }
        @Override public ClassType ofClass(ClassInfo type) { return of(javaClass(type)).asClass(); }
        @Override public ArrayType ofArray(Type component, int dimensions) {
            if (dimensions <= 0) throw new IllegalArgumentException("Array dimensions must be positive");
            var java = javaType(component);
            if (java instanceof Class<?> type) return of(Array.newInstance(type, new int[dimensions]).getClass()).asArray();
            for (int i = 0; i < dimensions; i++) java = Types.arrayOf(java);
            return type(java).asArray();
        }
        @Override public ParameterizedType parameterized(Class<?> generic, Class<?>... arguments) {
            return parameterized(generic, Arrays.stream(arguments).map(this::of).toArray(Type[]::new));
        }
        @Override public ParameterizedType parameterized(Class<?> generic, Type... arguments) {
            var java = Arrays.stream(arguments).map(BceModel::javaType).toArray(java.lang.reflect.Type[]::new);
            return type(Types.newParameterizedTypeWithOwner(generic.getDeclaringClass(), generic, java)).asParameterizedType();
        }
        @Override public ParameterizedType parameterized(ClassType generic, Type... arguments) {
            return parameterized(javaClass(generic.declaration()), arguments);
        }
        @Override public WildcardType wildcardWithUpperBound(Type upper) { return type(Types.subtypeOf(javaType(upper))).asWildcardType(); }
        @Override public WildcardType wildcardWithLowerBound(Type lower) { return type(Types.supertypeOf(javaType(lower))).asWildcardType(); }
        @Override public WildcardType wildcardUnbounded() { return wildcardWithUpperBound(of(Object.class)); }
    }

    record AnnotationView(Annotation annotation) implements AnnotationInfo {
        @Override public ClassInfo declaration() { return BceModel.declaration(annotation.annotationType()); }
        @Override public boolean hasMember(String name) {
            return Arrays.stream(annotation.annotationType().getDeclaredMethods()).anyMatch(method -> method.getName().equals(name));
        }
        @Override public AnnotationMember member(String name) {
            return hasMember(name) ? new MemberView(BceAnnotations.value(annotation, name)) : null;
        }
        @Override public Map<String, AnnotationMember> members() {
            var result = new LinkedHashMap<String, AnnotationMember>();
            for (var method : annotation.annotationType().getDeclaredMethods())
                result.put(method.getName(), member(method.getName()));
            return Map.copyOf(result);
        }
    }

    record MemberView(Object value) implements AnnotationMember {
        @Override public Kind kind() {
            return switch (value) {
                case Boolean ignored -> Kind.BOOLEAN;
                case Byte ignored -> Kind.BYTE;
                case Short ignored -> Kind.SHORT;
                case Integer ignored -> Kind.INT;
                case Long ignored -> Kind.LONG;
                case Float ignored -> Kind.FLOAT;
                case Double ignored -> Kind.DOUBLE;
                case Character ignored -> Kind.CHAR;
                case String ignored -> Kind.STRING;
                case Enum<?> ignored -> Kind.ENUM;
                case Class<?> ignored -> Kind.CLASS;
                case Annotation ignored -> Kind.NESTED_ANNOTATION;
                default -> Kind.ARRAY;
            };
        }
        @Override public boolean asBoolean() { return (Boolean) value; }
        @Override public byte asByte() { return (Byte) value; }
        @Override public short asShort() { return (Short) value; }
        @Override public int asInt() { return (Integer) value; }
        @Override public long asLong() { return (Long) value; }
        @Override public float asFloat() { return (Float) value; }
        @Override public double asDouble() { return (Double) value; }
        @Override public char asChar() { return (Character) value; }
        @Override public String asString() { return (String) value; }
        @Override public <E extends Enum<E>> E asEnum(Class<E> type) { return type.cast(value); }
        @Override public ClassInfo asEnumClass() { return declaration(((Enum<?>) value).getDeclaringClass()); }
        @Override public String asEnumConstant() { return ((Enum<?>) value).name(); }
        @Override public Type asType() { return type((Class<?>) value); }
        @Override public AnnotationInfo asNestedAnnotation() { return new AnnotationView((Annotation) value); }
        @Override public List<AnnotationMember> asArray() {
            var result = new ArrayList<AnnotationMember>();
            for (int i = 0; i < Array.getLength(value); i++) result.add(new MemberView(Array.get(value, i)));
            return List.copyOf(result);
        }
    }
}
