package com.zifang.z.meta.core.openapi;

import com.zifang.z.meta.api.annotation.BizField;
import com.zifang.z.meta.api.annotation.BizModel;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 从 Spring 可解析类型生成 OpenAPI schema：解析泛型、DTO 字段与校验约束。
 */
public class SchemaBuilder {

    private static final int MAX_DEPTH = 6;

    private SchemaBuilder() {
    }

    public static Map<String, Object> schemaFor(org.springframework.core.ResolvableType type) {
        return build(type, new HashSet<>(), 0);
    }

    private static Map<String, Object> build(org.springframework.core.ResolvableType rt, Set<Class<?>> stack, int depth) {
        if (rt == null || rt == org.springframework.core.ResolvableType.NONE) {
            return objectSchema();
        }
        rt = unwrap(rt);
        Class<?> raw = rt.resolve();
        if (raw == null || raw == Object.class) {
            return objectSchema();
        }
        if (depth > MAX_DEPTH) {
            return objectSchema();
        }
        if (raw == void.class || raw == Void.class) {
            return objectSchema();
        }
        if (raw.isArray() || Collection.class.isAssignableFrom(raw)) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "array");
            org.springframework.core.ResolvableType item = raw.isArray()
                    ? org.springframework.core.ResolvableType.forClass(raw.getComponentType())
                    : rt.asCollection().getGeneric(0);
            schema.put("items", build(item, stack, depth + 1));
            return schema;
        }
        if (Map.class.isAssignableFrom(raw)) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            org.springframework.core.ResolvableType valueType = rt.asMap().getGeneric(1);
            if (valueType != org.springframework.core.ResolvableType.NONE) {
                schema.put("additionalProperties", build(valueType, stack, depth + 1));
            }
            return schema;
        }
        Map<String, Object> scalar = scalarSchema(raw);
        if (scalar != null) {
            return scalar;
        }
        if (raw.isEnum()) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "string");
            List<String> values = new ArrayList<>();
            Object[] constants = raw.getEnumConstants();
            if (constants != null) {
                for (Object c : constants) values.add(String.valueOf(c));
            }
            schema.put("enum", values);
            return schema;
        }
        if (raw.isAnnotationPresent(BizModel.class)) {
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("$ref", "#/components/schemas/" + raw.getSimpleName());
            return ref;
        }
        if (!stack.add(raw)) {
            return objectSchema();
        }
        try {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            for (Field field : fieldsOf(raw)) {
                if (Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers())
                        || field.isSynthetic()) {
                    continue;
                }
                if (hasAnnotation(field, "JsonIgnore")) {
                    continue;
                }
                String name = field.getName();
                Annotation jsonProp = findAnnotation(field, "JsonProperty");
                if (jsonProp != null) {
                    Object value = attr(jsonProp, "value");
                    if (value instanceof String && !((String) value).isEmpty()) {
                        name = (String) value;
                    }
                    Object access = attr(jsonProp, "access");
                    if (access != null && access.toString().contains("READ_ONLY")) {
                        // handled by readOnly metadata below if needed
                    }
                }
                org.springframework.core.ResolvableType fieldType =
                        org.springframework.core.ResolvableType.forField(field, rt);
                Map<String, Object> prop = build(fieldType, stack, depth + 1);
                applyFieldMetadata(field, prop);
                properties.put(name, prop);
                if (isRequired(field)) {
                    required.add(name);
                }
            }
            schema.put("properties", properties);
            if (!required.isEmpty()) {
                schema.put("required", required);
            }
            if (properties.isEmpty()) {
                schema.put("additionalProperties", true);
            }
            return schema;
        } finally {
            stack.remove(raw);
        }
    }

    private static org.springframework.core.ResolvableType unwrap(org.springframework.core.ResolvableType rt) {
        int guard = 0;
        while (guard++ < 4) {
            Class<?> raw = rt.resolve();
            if (raw == null) {
                return rt;
            }
            String name = raw.getName();
            boolean wrapper = raw == Optional.class
                    || name.equals("org.springframework.http.ResponseEntity")
                    || name.equals("org.springframework.http.HttpEntity")
                    || name.equals("reactor.core.publisher.Mono")
                    || name.equals("java.util.concurrent.CompletableFuture")
                    || name.equals("java.util.concurrent.Callable");
            if (!wrapper) {
                return rt;
            }
            org.springframework.core.ResolvableType generic = rt.getGeneric(0);
            if (generic == org.springframework.core.ResolvableType.NONE) {
                return rt;
            }
            rt = generic;
        }
        return rt;
    }

    private static Map<String, Object> scalarSchema(Class<?> raw) {
        Map<String, Object> schema = new LinkedHashMap<>();
        if (raw == String.class || raw == CharSequence.class || raw == Character.class || raw == char.class) {
            schema.put("type", "string");
            return schema;
        }
        if (raw == boolean.class || raw == Boolean.class) {
            schema.put("type", "boolean");
            return schema;
        }
        if (raw == int.class || raw == Integer.class || raw == short.class || raw == Short.class
                || raw == byte.class || raw == Byte.class) {
            schema.put("type", "integer");
            schema.put("format", "int32");
            return schema;
        }
        if (raw == long.class || raw == Long.class) {
            schema.put("type", "integer");
            schema.put("format", "int64");
            return schema;
        }
        if (raw == BigInteger.class) {
            schema.put("type", "integer");
            return schema;
        }
        if (raw == float.class || raw == Float.class) {
            schema.put("type", "number");
            schema.put("format", "float");
            return schema;
        }
        if (raw == double.class || raw == Double.class || raw == BigDecimal.class || raw == Number.class) {
            schema.put("type", "number");
            schema.put("format", "double");
            return schema;
        }
        if (raw == LocalDate.class) {
            schema.put("type", "string");
            schema.put("format", "date");
            return schema;
        }
        if (raw == LocalTime.class) {
            schema.put("type", "string");
            schema.put("format", "time");
            return schema;
        }
        if (raw == LocalDateTime.class || raw == OffsetDateTime.class || raw == ZonedDateTime.class
                || raw == Instant.class || Date.class.isAssignableFrom(raw)) {
            schema.put("type", "string");
            schema.put("format", "date-time");
            return schema;
        }
        if (raw == UUID.class) {
            schema.put("type", "string");
            schema.put("format", "uuid");
            return schema;
        }
        if (raw == URI.class || raw == URL.class) {
            schema.put("type", "string");
            schema.put("format", "uri");
            return schema;
        }
        if (raw == Class.class) {
            schema.put("type", "string");
            return schema;
        }
        String name = raw.getName();
        if (name.endsWith("MultipartFile") || name.endsWith(".Part") || name.equals("java.io.File")) {
            schema.put("type", "string");
            schema.put("format", "binary");
            return schema;
        }
        return null;
    }

    private static List<Field> fieldsOf(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        List<Class<?>> hierarchy = new ArrayList<>();
        Class<?> cur = clazz;
        while (cur != null && cur != Object.class) {
            hierarchy.add(cur);
            cur = cur.getSuperclass();
        }
        for (int i = hierarchy.size() - 1; i >= 0; i--) {
            for (Field f : hierarchy.get(i).getDeclaredFields()) {
                fields.add(f);
            }
        }
        return fields;
    }

    private static void applyFieldMetadata(Field field, Map<String, Object> prop) {
        BizField bizField = field.getAnnotation(BizField.class);
        if (bizField != null) {
            if (!bizField.description().isEmpty()) prop.put("description", bizField.description());
            if (!bizField.example().isEmpty()) prop.put("example", bizField.example());
        }
        Annotation descAnn = findAnnotation(field, "JsonPropertyDescription");
        if (descAnn != null) {
            Object value = attr(descAnn, "value");
            if (value instanceof String && !((String) value).isEmpty()) {
                prop.put("description", value);
            }
        }
        applyConstraints(field, prop);
    }

    public static boolean isRequired(AnnotatedElement element) {
        BizField bizField = element.getAnnotation(BizField.class);
        if (bizField != null && bizField.required()) {
            return true;
        }
        return hasAnnotation(element, "NotNull") || hasAnnotation(element, "NotBlank")
                || hasAnnotation(element, "NotEmpty");
    }

    /** 将 jakarta/javax 校验注解投影为 OpenAPI schema 约束（用简单名反射，避免强依赖校验实现）。 */
    public static void applyConstraints(AnnotatedElement element, Map<String, Object> schema) {
        Annotation pattern = findAnnotation(element, "Pattern");
        if (pattern != null) {
            Object regexp = attr(pattern, "regexp");
            if (regexp instanceof String) {
                schema.put("pattern", regexp);
            }
        }
        Annotation size = findAnnotation(element, "Size");
        if (size != null) {
            int min = intAttr(size, "min", 0);
            int max = intAttr(size, "max", Integer.MAX_VALUE);
            Object type = schema.get("type");
            if ("array".equals(type)) {
                if (min > 0) schema.put("minItems", min);
                if (max < Integer.MAX_VALUE) schema.put("maxItems", max);
            } else {
                if (min > 0) schema.put("minLength", min);
                if (max < Integer.MAX_VALUE) schema.put("maxLength", max);
            }
        }
        Annotation minAnn = findAnnotation(element, "Min");
        if (minAnn != null) {
            Object val = attr(minAnn, "value");
            if (val != null) schema.put("minimum", val);
        }
        Annotation maxAnn = findAnnotation(element, "Max");
        if (maxAnn != null) {
            Object val = attr(maxAnn, "value");
            if (val != null) schema.put("maximum", val);
        }
        Annotation email = findAnnotation(element, "Email");
        if (email != null && "string".equals(schema.get("type"))) {
            schema.put("format", "email");
        }
    }

    private static int intAttr(Annotation ann, String name, int fallback) {
        Object value = attr(ann, name);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static boolean hasAnnotation(AnnotatedElement element, String simpleName) {
        return findAnnotation(element, simpleName) != null;
    }

    private static Annotation findAnnotation(AnnotatedElement element, String simpleName) {
        if (element == null) return null;
        for (Annotation a : element.getAnnotations()) {
            if (a.annotationType().getSimpleName().equals(simpleName)) {
                return a;
            }
        }
        return null;
    }

    private static Object attr(Annotation ann, String name) {
        try {
            Method m = ann.annotationType().getMethod(name);
            m.setAccessible(true);
            return m.invoke(ann);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> objectSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("additionalProperties", true);
        return schema;
    }
}
