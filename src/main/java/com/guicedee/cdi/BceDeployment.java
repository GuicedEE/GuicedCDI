// SPDX-License-Identifier: Apache-2.0
package com.guicedee.cdi;

import com.guicedee.client.utils.ClassLoading;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.context.spi.AlterableContext;
import jakarta.enterprise.inject.Stereotype;
import jakarta.enterprise.inject.build.compatible.spi.*;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.AnnotationTarget;
import jakarta.enterprise.lang.model.declarations.*;
import jakarta.inject.Qualifier;
import jakarta.interceptor.InterceptorBinding;

import java.lang.annotation.Annotation;
import java.lang.annotation.Inherited;
import java.lang.reflect.*;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Build-compatible extension state owned by one Guice injector. */
final class BceDeployment {
    private record Callback(Object extension, Method method) {
        int priority() {
            var annotation = method.getAnnotation(Priority.class);
            return annotation == null ? jakarta.interceptor.Interceptor.Priority.APPLICATION + 500 : annotation.value();
        }
    }

    private record Archive(Module module, URL location) {
        static Archive of(Class<?> type) {
            var source = type.getProtectionDomain().getCodeSource();
            return new Archive(type.getModule(), source == null ? null : source.getLocation());
        }

        boolean beans() {
            if (module.isNamed()) {
                try (var descriptor = module.getResourceAsStream("META-INF/beans.xml")) {
                    return descriptor != null && annotatedArchive(descriptor);
                } catch (IOException failure) {
                    throw new DeploymentException("Cannot read the bean archive descriptor for " + module, failure);
                }
            }
            if (location == null || !location.getProtocol().equals("file")) return false;
            try {
                var path = Path.of(location.toURI());
                if (Files.isDirectory(path)) {
                    var descriptor = path.resolve("META-INF/beans.xml");
                    if (!Files.exists(descriptor)) return false;
                    try (var input = Files.newInputStream(descriptor)) { return annotatedArchive(input); }
                }
                try (var jar = new JarFile(path.toFile())) {
                    var entry = jar.getJarEntry("META-INF/beans.xml");
                    if (entry == null) return false;
                    try (var input = jar.getInputStream(entry)) { return annotatedArchive(input); }
                }
            } catch (IOException | java.net.URISyntaxException failure) {
                throw new DeploymentException("Cannot read the bean archive descriptor at " + location, failure);
            }
        }

        private static boolean annotatedArchive(InputStream stream) throws IOException {
            var input = new java.io.PushbackInputStream(stream);
            int first = input.read();
            if (first == -1) return true;
            input.unread(first);
            var factory = XMLInputFactory.newFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            try {
                var xml = factory.createXMLStreamReader(input);
                try {
                    while (xml.hasNext()) {
                        if (xml.next() == XMLStreamConstants.START_ELEMENT) {
                            String mode = xml.getAttributeValue(null, "bean-discovery-mode");
                            if (mode == null || mode.equals("annotated")) return true;
                            if (mode.equals("none")) return false;
                            throw new DeploymentException("Unsupported CDI Lite bean discovery mode " + mode);
                        }
                    }
                    return true;
                } finally {
                    xml.close();
                }
            } catch (javax.xml.stream.XMLStreamException failure) {
                throw new DeploymentException("Invalid CDI bean archive descriptor", failure);
            }
        }
    }

    record ContextRegistration(Class<? extends AlterableContext> implementation, boolean normal) {}
    private static final ScopedValue<BceDeployment> CURRENT = ScopedValue.newInstance();
    private static final List<Class<? extends Annotation>> PHASES = List.of(
            jakarta.enterprise.inject.build.compatible.spi.Discovery.class, Enhancement.class, Registration.class,
            Synthesis.class, Validation.class);
    private static final Set<Class<?>> ENHANCEMENT_MODELS = Set.of(ClassConfig.class, ClassInfo.class, MethodConfig.class,
            MethodInfo.class, FieldConfig.class, FieldInfo.class);
    private static final Set<Class<?>> REGISTRATION_MODELS = Set.of(BeanInfo.class, InterceptorInfo.class, ObserverInfo.class);
    private final Map<AnnotatedElement, List<Annotation>> changes = new LinkedHashMap<>();
    private final Set<Class<?>> additional = new LinkedHashSet<>();
    private final Set<Archive> extensionArchives = new LinkedHashSet<>();
    private final Set<Archive> nonBeanArchives = new LinkedHashSet<>();
    private final Map<Class<? extends Annotation>, ContextRegistration> contexts = new LinkedHashMap<>();
    private final Map<Class<? extends Annotation>, List<Callback>> callbacks = new LinkedHashMap<>();
    final BceSynthesis synthesis = new BceSynthesis();
    private final List<String> errors = new ArrayList<>();
    private final Types types;
    private final ClassLoader loader;

    BceDeployment() {
        var contextLoader = Thread.currentThread().getContextClassLoader();
        loader = contextLoader == null ? BceDeployment.class.getClassLoader() : contextLoader;
        types = new BceModel.TypeFactory(loader);
        PHASES.forEach(phase -> callbacks.put(phase, new ArrayList<>()));
        for (var provider : ServiceLoader.load(BuildCompatibleExtension.class, loader).stream().toList()) {
            extensionArchives.add(Archive.of(provider.type()));
            var instance = provider.get();
            for (var method : instance.getClass().getMethods()) register(instance, method);
        }
        callbacks.values().forEach(methods -> methods.sort(Comparator.comparingInt(Callback::priority)));
    }

    <T> T using(Supplier<T> action) {
        return active() && (!CURRENT.isBound() || CURRENT.get() != this)
                ? ScopedValue.where(CURRENT, this).call(action::get) : action.get();
    }

    boolean active() { return !extensionArchives.isEmpty(); }

    static BceDeployment current() { return CURRENT.isBound() ? CURRENT.get() : null; }

    static boolean inUse() { return CURRENT.isBound(); }

    static <T> T using(BceDeployment deployment, Supplier<T> action) {
        return deployment == null ? action.get() : deployment.using(action);
    }

    static boolean discovered(Class<?> type) {
        if (!CURRENT.isBound() || CURRENT.get().nonBeanArchives.isEmpty()) return true;
        return explicitlyScanned(type) || !CURRENT.get().nonBeanArchives.contains(Archive.of(type));
    }

    static boolean explicitlyScanned(Class<?> type) { return CURRENT.isBound() && CURRENT.get().additional.contains(type); }

    static Set<Class<?>> additionalClasses() {
        if (!CURRENT.isBound()) return Set.of();
        var deployment = CURRENT.get();
        var classes = new LinkedHashSet<>(deployment.additional);
        for (var element : deployment.changes.keySet()) {
            switch (element) {
                case Class<?> type -> classes.add(type);
                case Member member -> classes.add(member.getDeclaringClass());
                case Parameter parameter -> classes.add(parameter.getDeclaringExecutable().getDeclaringClass());
                default -> { }
            }
        }
        return classes;
    }

    static List<Annotation> annotations(AnnotatedElement element) {
        if (!changed(element)) return List.of(element.getAnnotations());
        if (!(element instanceof Class<?> type)) return declarationAnnotations(element);
        var annotations = new ArrayList<>(declarationAnnotations(type));
        var present = new HashSet<Class<? extends Annotation>>();
        annotations.forEach(annotation -> present.add(annotation.annotationType()));
        for (var parent = type.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            var nearer = Set.copyOf(present);
            for (var annotation : declarationAnnotations(parent)) {
                var marker = annotation.annotationType();
                if (marker.isAnnotationPresent(Inherited.class) && !nearer.contains(marker)) {
                    annotations.add(annotation);
                    present.add(marker);
                }
            }
        }
        return annotations;
    }

    static List<Annotation> declarationAnnotations(AnnotatedElement element) {
        if (CURRENT.isBound()) {
            var overridden = CURRENT.get().changes.get(element);
            if (overridden != null) return Collections.unmodifiableList(overridden);
        }
        return List.of(element.getDeclaredAnnotations());
    }

    static boolean changed(AnnotatedElement element) {
        return CURRENT.isBound() && CURRENT.get().changes.containsKey(element);
    }

    static <A extends Annotation> A annotation(AnnotatedElement element, Class<A> type) {
        if (!changed(element)) return element.getAnnotation(type);
        return annotations(element).stream().filter(a -> a.annotationType() == type).map(type::cast).findFirst().orElse(null);
    }

    static boolean has(AnnotatedElement element, Class<? extends Annotation> type) {
        return annotation(element, type) != null;
    }

    private void mutate(AnnotatedElement point, Predicate<Annotation> remove, Annotation add) {
        var list = changes.computeIfAbsent(point, element -> new ArrayList<>(List.of(element.getDeclaredAnnotations())));
        list.removeIf(remove);
        if (add != null) list.add(add);
    }

    private void register(Object instance, Method method) {
        if (method.isBridge() || method.isSynthetic()) return;
        var phases = PHASES.stream().filter(method::isAnnotationPresent).toList();
        if (phases.isEmpty()) return;
        if (phases.size() != 1 || Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class
                || method.getTypeParameters().length != 0 || !method.trySetAccessible())
            throw new DefinitionException("Invalid build-compatible extension method: " + method);
        var phase = phases.getFirst();
        int models = 0;
        for (var parameter : method.getParameterTypes()) {
            if (phase == Enhancement.class && ENHANCEMENT_MODELS.contains(parameter)
                    || phase == Registration.class && REGISTRATION_MODELS.contains(parameter)) {
                models++;
            } else if (parameter != Messages.class && !(parameter == Types.class && phase != PHASES.getFirst())
                    && !(phase == PHASES.getFirst() && (parameter == MetaAnnotations.class || parameter == ScannedClasses.class))
                    && !(phase == Synthesis.class && parameter == SyntheticComponents.class)) {
                throw new DefinitionException("Invalid build-compatible extension parameter " + parameter + " on " + method);
            }
        }
        if ((phase == Enhancement.class || phase == Registration.class) && models != 1)
            throw new DefinitionException("Expected exactly one model parameter on " + method);
        callbacks.get(phase).add(new Callback(instance, method));
    }

    void discoverAndEnhance() {
        for (var archive : extensionArchives)
            if (!archive.beans()) nonBeanArchives.add(archive);
        for (var callback : callbacks.get(PHASES.getFirst())) invoke(callback, null, null);
        verify();
        if (callbacks.get(Enhancement.class).isEmpty()) return;
        var found = new LinkedHashSet<>(additional);
        found.addAll(Discovery.registeredClasses());
        var scan = Discovery.scanResult();
        if (scan != null)
            scan.getAllClasses().forEach(info -> found.add(ClassLoading.loadClass(info)));
        for (var callback : callbacks.get(Enhancement.class)) {
            var enhancement = callback.method.getAnnotation(Enhancement.class);
            var model = modelParameter(callback.method, ENHANCEMENT_MODELS);
            for (Class<?> type : found) {
                if (!discovered(type)) continue;
                if (Arrays.stream(enhancement.types()).noneMatch(expected ->
                        type == expected || enhancement.withSubtypes() && expected.isAssignableFrom(type))) continue;
                if (enhancement.withAnnotations().length != 0 && Arrays.stream(enhancement.withAnnotations())
                        .noneMatch(annotation -> mentions(type, annotation))) continue;
                var config = classConfig(type);
                if (model == ClassInfo.class || model == ClassConfig.class) {
                    invoke(callback, model, model == ClassInfo.class ? config.info() : config);
                } else if (model == FieldInfo.class || model == FieldConfig.class) {
                    for (var field : config.fields())
                        invoke(callback, model, model == FieldInfo.class ? field.info() : field);
                } else {
                    var methods = new ArrayList<>(config.constructors());
                    methods.addAll(config.methods());
                    for (var method : methods)
                        invoke(callback, model, model == MethodInfo.class ? method.info() : method);
                }
            }
        }
        verify();
    }

    private static boolean mentions(Class<?> type, Class<? extends Annotation> annotation) {
        if (has(type, annotation)) return true;
        if (Arrays.stream(type.getDeclaredFields()).anyMatch(field -> has(field, annotation))) return true;
        return java.util.stream.Stream.concat(Arrays.stream(type.getDeclaredMethods()), Arrays.stream(type.getDeclaredConstructors()))
                .anyMatch(method -> has(method, annotation)
                        || Arrays.stream(method.getParameters()).anyMatch(parameter -> has(parameter, annotation)));
    }

    void registerComponents(Collection<Bean<?>> beans, Collection<? extends CdiObservers.Notification> observers,
                            List<CdiInterceptors.InterceptorType> interceptors) {
        for (var callback : callbacks.get(Registration.class)) {
            var expected = callback.method.getAnnotation(Registration.class).types();
            var model = modelParameter(callback.method, REGISTRATION_MODELS);
            if (model == ObserverInfo.class) {
                for (var observer : observers) {
                    if (Arrays.stream(expected).anyMatch(type -> com.google.common.reflect.TypeToken.of(type)
                            .isSupertypeOf(observer.getObservedType())))
                        invoke(callback, model, new BceMetadata.Observed(observer, beans));
                }
            } else {
                for (var interceptor : interceptors) {
                    var info = BceMetadata.interceptor(interceptor);
                    if (model.isInstance(info) && Arrays.stream(expected).anyMatch(type -> type.isAssignableFrom(interceptor.type())))
                        invoke(callback, model, info);
                }
                for (var bean : beans) {
                    var info = BceMetadata.bean(bean);
                    if (model.isInstance(info) && Arrays.stream(expected).anyMatch(type -> bean.getTypes().stream()
                            .anyMatch(candidate -> GuiceCDIBeanManagerAdapter.matchesType(candidate, type))))
                        invoke(callback, model, info);
                }
            }
        }
        verify();
    }

    private static Class<?> modelParameter(Method method, Set<Class<?>> supported) {
        return Arrays.stream(method.getParameterTypes()).filter(supported::contains).findFirst().orElseThrow();
    }

    void synthesize() {
        for (var callback : callbacks.get(Synthesis.class)) {
            synthesis.declaringExtension = callback.extension.getClass();
            invoke(callback, null, null);
        }
        verify();
    }

    void validate() {
        for (var callback : callbacks.get(Validation.class)) invoke(callback, null, null);
        verify();
    }

    private void verify() {
        if (!errors.isEmpty()) throw new DeploymentException(String.join(System.lineSeparator(), errors));
    }

    private void invoke(Callback callback, Class<?> model, Object value) {
        var arguments = Arrays.stream(callback.method.getParameterTypes()).map(parameter -> {
            if (parameter == model) return value;
            if (parameter == Types.class) return types;
            if (parameter == Messages.class) return messages;
            if (parameter == SyntheticComponents.class) return synthesis;
            if (parameter == MetaAnnotations.class) return meta;
            if (parameter == ScannedClasses.class) return (ScannedClasses) name -> {
                try { additional.add(Class.forName(name, false, callback.extension.getClass().getClassLoader())); }
                catch (ClassNotFoundException e) { throw new DefinitionException("Cannot scan class " + name, e); }
            };
            throw new IllegalStateException(parameter.getName());
        }).toArray();
        try {
            callback.method.invoke(callback.extension, arguments);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof DefinitionException invalid) throw invalid;
            throw new DeploymentException("Extension method failed: " + callback.method, failure.getCause());
        } catch (IllegalAccessException e) {
            throw new DefinitionException("Cannot invoke " + callback.method, e);
        }
    }

    private ClassConfig classConfig(Class<?> type) {
        return new ClassConfiguration(type);
    }

    private final MetaAnnotations meta = new MetaAnnotations() {
        @Override public ClassConfig addQualifier(Class<? extends Annotation> type) { return mark(type, Qualifier.class); }
        @Override public ClassConfig addInterceptorBinding(Class<? extends Annotation> type) { return mark(type, InterceptorBinding.class); }
        @Override public ClassConfig addStereotype(Class<? extends Annotation> type) { return mark(type, Stereotype.class); }
        @Override public void addContext(Class<? extends Annotation> scope, Class<? extends AlterableContext> implementation) {
            addContext(scope, scope.isAnnotationPresent(NormalScope.class), implementation);
        }
        @Override public void addContext(Class<? extends Annotation> scope, boolean normal, Class<? extends AlterableContext> implementation) {
            contexts.put(scope, new ContextRegistration(implementation, normal));
        }

        private ClassConfig mark(Class<? extends Annotation> type, Class<? extends Annotation> marker) {
            var config = classConfig(type);
            config.addAnnotation(marker);
            return config;
        }
    };

    ContextRegistration context(Class<? extends Annotation> scope) { return contexts.get(scope); }
    static ContextRegistration registeredContext(Class<? extends Annotation> scope) {
        return CURRENT.isBound() ? CURRENT.get().context(scope) : null;
    }

    private final Messages messages = new Messages() {
        private final System.Logger logger = System.getLogger(BceDeployment.class.getName());
        @Override public void info(String message) { logger.log(System.Logger.Level.INFO, message); }
        @Override public void warn(String message) { logger.log(System.Logger.Level.WARNING, message); }
        @Override public void error(String message) { errors.add(message); }
        @Override public void error(Exception failure) { errors.add(failure.toString()); }
        @Override public void info(String message, AnnotationTarget target) { info(message + " at " + target); }
        @Override public void info(String message, BeanInfo target) { info(message + " at " + target); }
        @Override public void info(String message, ObserverInfo target) { info(message + " at " + target); }
        @Override public void warn(String message, AnnotationTarget target) { warn(message + " at " + target); }
        @Override public void warn(String message, BeanInfo target) { warn(message + " at " + target); }
        @Override public void warn(String message, ObserverInfo target) { warn(message + " at " + target); }
        @Override public void error(String message, AnnotationTarget target) { error(message + " at " + target); }
        @Override public void error(String message, BeanInfo target) { error(message + " at " + target); }
        @Override public void error(String message, ObserverInfo target) { error(message + " at " + target); }
    };

    private abstract class Configuration<E extends AnnotatedElement, C extends DeclarationConfig> {
        final E element;
        Configuration(E element) { this.element = element; }
        abstract C self();
        public C addAnnotation(Class<? extends Annotation> type) { return addAnnotation(BceAnnotations.annotation(type)); }
        public C addAnnotation(AnnotationInfo annotation) { return addAnnotation(BceAnnotations.annotation(annotation)); }
        public C addAnnotation(Annotation annotation) {
            var type = annotation.annotationType();
            mutate(element, a -> a.annotationType() == type && !type.isAnnotationPresent(java.lang.annotation.Repeatable.class), annotation);
            return self();
        }
        public C removeAnnotation(Predicate<AnnotationInfo> predicate) {
            mutate(element, annotation -> predicate.test(new BceModel.AnnotationView(annotation)), null);
            return self();
        }
        public C removeAllAnnotations() {
            mutate(element, annotation -> true, null);
            return self();
        }
    }

    private final class ClassConfiguration extends Configuration<Class<?>, ClassConfig> implements ClassConfig {
        ClassConfiguration(Class<?> element) { super(element); }
        @Override ClassConfig self() { return this; }
        @Override public ClassInfo info() { return BceModel.declaration(element); }
        @Override public Collection<MethodConfig> constructors() { return executableConfigs(info().constructors()); }
        @Override public Collection<MethodConfig> methods() { return executableConfigs(info().methods()); }
        @Override public Collection<FieldConfig> fields() {
            return info().fields().stream().<FieldConfig>map(f -> new FieldConfiguration(((BceModel.FieldDeclaration) f).element)).toList();
        }
        private List<MethodConfig> executableConfigs(Collection<MethodInfo> items) {
            return items.stream().<MethodConfig>map(m -> new MethodConfiguration(((BceModel.MethodDeclaration) m).element)).toList();
        }
    }

    private final class MethodConfiguration extends Configuration<Executable, MethodConfig> implements MethodConfig {
        MethodConfiguration(Executable element) { super(element); }
        @Override MethodConfig self() { return this; }
        @Override public MethodInfo info() { return new BceModel.MethodDeclaration(element); }
        @Override public List<ParameterConfig> parameters() {
            return BceModel.sourceParameters(element).<ParameterConfig>map(ParameterConfiguration::new).toList();
        }
    }

    private final class FieldConfiguration extends Configuration<Field, FieldConfig> implements FieldConfig {
        FieldConfiguration(Field element) { super(element); }
        @Override FieldConfig self() { return this; }
        @Override public FieldInfo info() { return new BceModel.FieldDeclaration(element); }
    }

    private final class ParameterConfiguration extends Configuration<Parameter, ParameterConfig> implements ParameterConfig {
        ParameterConfiguration(Parameter element) { super(element); }
        @Override ParameterConfig self() { return this; }
        @Override public ParameterInfo info() { return new BceModel.ParameterDeclaration(element); }
    }
}
