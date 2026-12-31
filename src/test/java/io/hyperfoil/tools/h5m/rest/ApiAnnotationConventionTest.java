package io.hyperfoil.tools.h5m.rest;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqField;
import io.hyperfoil.tools.jjq.mapper.JqIgnore;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.mapper.JqNaming;

/**
 * Guards the OpenAPI contract against spec-invisible jjq annotations.
 *
 * <p>SmallRye OpenAPI reads MicroProfile {@code @Schema} and JSON-B
 * annotations, but none of jjq's wire-shape annotations. A rename,
 * exclusion, or custom binding path expressed only in jjq would bind
 * correctly at runtime while the served spec (and the generated webui
 * client) silently described the old shape. Every violation below names
 * its JSON-B equivalent or the hand-maintained {@code @Schema} it needs.
 */
public class ApiAnnotationConventionTest {

    private static final String API_PACKAGE = "io.hyperfoil.tools.h5m.api";

    @Test
    public void noSpecInvisibleWireAnnotations() throws Exception {
        Set<Class<?>> types = apiTypes();
        List<String> violations = new ArrayList<>();
        for (Class<?> type : types) {
            JqNaming naming = type.getAnnotation(JqNaming.class);
            if (naming != null) {
                violations.add(type.getName() + ": @JqNaming renames every property"
                        + " invisibly to SmallRye OpenAPI — use per-property @JsonbProperty instead");
            }
            JqName typeName = type.getAnnotation(JqName.class);
            if (typeName != null) {
                violations.add(type.getName() + ": @JqName(\"" + typeName.value() + "\") on a type"
                        + " is invisible to SmallRye OpenAPI — mirror the wire value"
                        + " in @Schema(discriminatorMapping) by hand");
            }
            RecordComponent[] components = type.getRecordComponents();
            if (components != null) {
                for (RecordComponent component : components) {
                    checkMember(violations, type.getName() + "." + component.getName(),
                            component.getAnnotation(JqName.class),
                            component.getAnnotation(JqIgnore.class),
                            component.getAnnotation(JqField.class));
                }
            } else {
                for (Field field : type.getDeclaredFields()) {
                    if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    checkMember(violations, type.getName() + "." + field.getName(),
                            field.getAnnotation(JqName.class),
                            field.getAnnotation(JqIgnore.class),
                            field.getAnnotation(JqField.class));
                }
            }
        }
        assertTrue(types.size() > 20,
                "expected to enumerate the api model (found " + types.size() + " types) — scan is broken");
        assertTrue(violations.isEmpty(),
                "spec-invisible jjq annotations on API types:\n" + String.join("\n", violations));
    }

    private static void checkMember(List<String> violations, String location,
            JqName rename, JqIgnore ignore, JqField projection) {
        if (rename != null) {
            violations.add(location + ": @JqName(\"" + rename.value() + "\") renames the wire property"
                    + " invisibly to SmallRye OpenAPI — use @JsonbProperty(\"" + rename.value() + "\")"
                    + " so the spec and the runtime agree");
        }
        if (ignore != null) {
            violations.add(location + ": @JqIgnore omits the wire property"
                    + " invisibly to SmallRye OpenAPI — use @JsonbTransient"
                    + " so the spec and the runtime agree");
        }
        if (projection != null) {
            violations.add(location + ": @JqField(\"" + projection.value() + "\") changes the binding path"
                    + " invisibly to SmallRye OpenAPI — the spec will show a plain property;"
                    + " hand-maintain @Schema if the wire shape differs");
        }
    }

    /**
     * Every loadable class under the {@code api} tree, nested types included.
     * File-based walk: the annotation processor and the Quarkus extension
     * both run against these same sources, so this sees what they see.
     */
    private static Set<Class<?>> apiTypes() throws Exception {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        String base = API_PACKAGE.replace('.', '/');
        Set<String> names = new LinkedHashSet<>();
        Enumeration<URL> roots = loader.getResources(base);
        boolean scanned = false;
        while (roots.hasMoreElements()) {
            URL root = roots.nextElement();
            if (!"file".equals(root.getProtocol())) {
                continue;
            }
            scanned = true;
            Path rootPath = Path.of(root.toURI());
            try (var paths = Files.walk(rootPath)) {
                for (Path path : (Iterable<Path>) paths::iterator) {
                    String file = path.getFileName().toString();
                    if (!file.endsWith(".class") || file.contains("package-info") || file.contains("module-info")) {
                        continue;
                    }
                    String relative = rootPath.relativize(path).toString();
                    names.add(relative.substring(0, relative.length() - ".class".length()).replace('/', '.'));
                }
            }
        }
        if (!scanned) {
            throw new IllegalStateException("could not enumerate " + API_PACKAGE
                    + " from the classpath (no file-based root) — convention unchecked");
        }
        Set<Class<?>> types = new LinkedHashSet<>();
        for (String name : names) {
            try {
                types.add(Class.forName(API_PACKAGE + "." + name, false, loader));
            } catch (LinkageError e) {
                throw new IllegalStateException("could not load API type " + name, e);
            }
        }
        return types;
    }
}
