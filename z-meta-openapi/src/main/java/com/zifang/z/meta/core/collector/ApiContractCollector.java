package com.zifang.z.meta.core.collector;

import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.api.annotation.BizCause;
import com.zifang.z.meta.api.annotation.BizMethod;
import com.zifang.z.meta.api.annotation.BizParam;
import com.zifang.z.meta.core.openapi.SchemaBuilder;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.MatrixVariable;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.PostConstruct;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 接口契约采集器：读 Spring 的真实路由，叠上业务注解，产出端点契约。
 *
 * <p>与 {@link BizModelCollector} 的分工：那边管「数据是什么」，这边管「对外怎么调」。
 * 路径与 HTTP 方法一律以 Spring 映射注解为准（{@link BizApi} 可显式覆盖），
 * 业务语义（摘要、操作类型、参数含义、废弃标记）一律以 {@code @Biz*} 注解为准。</p>
 *
 * @author zifang
 * @since 1.1.0
 */
public class ApiContractCollector implements ApplicationContextAware, SmartInitializingSingleton {

    /** 默认扫描包前缀（与历史行为一致）。 */
    public static final String DEFAULT_SCAN_PACKAGE = "com.zifang";

    /** classpath 扫描 / Spring 路由过滤的包前缀，可在自动装配层按 {@code z.repo.package} 覆盖。 */
    private String scanPackage = DEFAULT_SCAN_PACKAGE;

    private ApplicationContext applicationContext;

    private final Map<String, BizApiDTO> endpoints = new ConcurrentHashMap<>();

    /** 端点级声明的因果边。 */
    private final List<BizCauseDTO> causes = new ArrayList<>();

    public ApiContractCollector() {
    }

    /**
     * @param scanPackage classpath 扫描包前缀（空则退回 {@link #DEFAULT_SCAN_PACKAGE}）
     */
    public ApiContractCollector(String scanPackage) {
        setScanPackage(scanPackage);
    }

    public String getScanPackage() {
        return scanPackage;
    }

    public void setScanPackage(String scanPackage) {
        this.scanPackage = scanPackage == null || scanPackage.trim().isEmpty()
                ? DEFAULT_SCAN_PACKAGE : scanPackage.trim();
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (applicationContext == null) return;
        try {
            RequestMappingHandlerMapping mapping = null;
            if (applicationContext.containsBean("requestMappingHandlerMapping")) {
                mapping = applicationContext.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            }
            if (mapping == null) {
                mapping = applicationContext.getBeanProvider(RequestMappingHandlerMapping.class)
                        .orderedStream().findFirst().orElse(null);
            }
            if (mapping != null) {
                collectFromSpring(mapping);
            }
        } catch (Exception ignored) {
            // 保留反射采集结果；Spring 映射模型不可用时不影响基本能力
        }
    }

    @PostConstruct
    public void collect() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));

        for (BeanDefinition bd : scanner.findCandidateComponents(scanPackage)) {
            Class<?> clazz;
            try {
                clazz = Class.forName(bd.getBeanClassName());
            } catch (ClassNotFoundException e) {
                continue;
            }
            collectClass(clazz);
        }
    }

    private void collectClass(Class<?> clazz) {
        List<String> basePaths = classBasePaths(clazz);
        BizApi classApiAnn = clazz.getAnnotation(BizApi.class);

        for (Method method : collectMethods(clazz)) {
            List<String[]> mappings = methodMappings(method);
            if (mappings.isEmpty()) continue;

            BizApi apiAnn = method.getAnnotation(BizApi.class);
            BizMethod methodAnn = method.getAnnotation(BizMethod.class);
            BizCause causeAnn = method.getAnnotation(BizCause.class);

            for (String[] mapping : mappings) {
                String baseMethod = mapping[1] == null || mapping[1].isEmpty() ? "GET" : mapping[1];
                List<String> paths;
                if (apiAnn != null && !apiAnn.path().isEmpty()) {
                    paths = java.util.Collections.singletonList(apiAnn.path());
                } else {
                    paths = java.util.Collections.singletonList(mapping[0]);
                }
                if (paths.isEmpty()) paths = java.util.Collections.singletonList("");
                for (String basePath : basePaths) {
                    for (String path : paths) {
                        String fullPath = normalize(joinPath(basePath, path));
                        BizApiDTO dto = new BizApiDTO();
                        dto.setPath(fullPath);
                        dto.setHttpMethod(apiAnn != null && !apiAnn.httpMethod().isEmpty()
                                ? apiAnn.httpMethod() : baseMethod);
                        dto.setDeclaringClass(clazz.getName());
                        dto.setMethodName(method.getName());
                        dto.setReturnType(method.getGenericReturnType().getTypeName());
                        dto.setProduces(apiAnn != null ? apiAnn.produces() : "application/json");
                        dto.setDeprecated(apiAnn != null && apiAnn.deprecated());
                        if (methodAnn != null) {
                            dto.setOperationType(methodAnn.operation().name());
                            dto.setIdempotent(methodAnn.idempotent());
                        }
                        dto.setSummary(apiAnn != null && !apiAnn.summary().isEmpty() ? apiAnn.summary()
                                : (methodAnn != null ? methodAnn.name() : method.getName()));
                        dto.setDescription(apiAnn != null && !apiAnn.description().isEmpty() ? apiAnn.description()
                                : (methodAnn != null ? methodAnn.description() : ""));
                        if (apiAnn != null && apiAnn.tags().length > 0) {
                            dto.setTags(new ArrayList<>(Arrays.asList(apiAnn.tags())));
                        } else if (classApiAnn != null && classApiAnn.tags().length > 0) {
                            dto.setTags(new ArrayList<>(Arrays.asList(classApiAnn.tags())));
                        } else {
                            dto.setTags(new ArrayList<>());
                        }
                        dto.setParams(collectParams(method, fullPath));
                        endpoints.put(dto.getHttpMethod() + " " + fullPath, dto);
                    }
                }
            }

            if (causeAnn != null) {
                BizCauseDTO cd = new BizCauseDTO();
                cd.setSubject(causeAnn.subject().isEmpty() ? clazz.getSimpleName() : causeAnn.subject());
                cd.setEffect(causeAnn.effect());
                cd.setBecause(causeAnn.because());
                cd.setCondition(causeAnn.condition());
                cd.setWeight(causeAnn.weight());
                cd.setSource(clazz.getSimpleName() + "#" + method.getName());
                causes.add(cd);
            }
        }
    }

    private List<String> classBasePaths(Class<?> clazz) {
        List<String> out = new ArrayList<>();
        RequestMapping mapping = clazz.getAnnotation(RequestMapping.class);
        if (mapping != null) {
            for (String p : mapping.value()) if (p != null && !p.isEmpty()) out.add(p);
            for (String p : mapping.path()) if (p != null && !p.isEmpty()) out.add(p);
        }
        if (out.isEmpty()) out.add("");
        return out;
    }

    private String joinPath(String a, String b) {
        String x = a == null ? "" : a;
        String y = b == null ? "" : b;
        if (x.endsWith("/") && y.startsWith("/")) return x + y.substring(1);
        return x + y;
    }

    private List<Method> collectMethods(Class<?> clazz) {
        Map<String, Method> bySig = new LinkedHashMap<>();
        List<Class<?>> queue = new ArrayList<>();
        Class<?> cur = clazz;
        while (cur != null && cur != Object.class) {
            queue.add(cur);
            cur = cur.getSuperclass();
        }
        List<Class<?>> interfaces = new ArrayList<>();
        for (Class<?> c : new ArrayList<>(queue)) collectInterfaces(c, interfaces);
        queue.addAll(interfaces);
        for (Class<?> c : queue) {
            for (Method m : c.getDeclaredMethods()) {
                String sig = m.getName() + Arrays.toString(m.getParameterTypes());
                bySig.putIfAbsent(sig, m);
            }
        }
        return new ArrayList<>(bySig.values());
    }

    private void collectInterfaces(Class<?> c, List<Class<?>> out) {
        if (c == null) return;
        for (Class<?> i : c.getInterfaces()) {
            if (!out.contains(i)) {
                out.add(i);
                collectInterfaces(i, out);
            }
        }
    }

    private List<String[]> methodMappings(Method method) {
        List<String[]> out = new ArrayList<>();
        GetMapping get = method.getAnnotation(GetMapping.class);
        PostMapping post = method.getAnnotation(PostMapping.class);
        PutMapping put = method.getAnnotation(PutMapping.class);
        DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
        PatchMapping patch = method.getAnnotation(PatchMapping.class);
        if (get != null) return mappingEntries(get.value(), get.path(), "GET");
        if (post != null) return mappingEntries(post.value(), post.path(), "POST");
        if (put != null) return mappingEntries(put.value(), put.path(), "PUT");
        if (delete != null) return mappingEntries(delete.value(), delete.path(), "DELETE");
        if (patch != null) return mappingEntries(patch.value(), patch.path(), "PATCH");
        RequestMapping generic = method.getAnnotation(RequestMapping.class);
        if (generic == null) return out;
        List<String> paths = new ArrayList<>();
        for (String p : generic.value()) if (p != null && !p.isEmpty()) paths.add(p);
        for (String p : generic.path()) if (p != null && !p.isEmpty()) paths.add(p);
        if (paths.isEmpty()) paths.add("");
        if (generic.method().length == 0) {
            for (String p : paths) out.add(new String[]{p, ""});
        } else {
            for (RequestMethod rm : generic.method()) {
                for (String p : paths) out.add(new String[]{p, rm.name()});
            }
        }
        return out;
    }

    private List<String[]> mappingEntries(String[] values, String[] paths, String httpMethod) {
        List<String[]> out = new ArrayList<>();
        List<String> merged = new ArrayList<>();
        for (String p : values) if (p != null && !p.isEmpty()) merged.add(p);
        for (String p : paths) if (p != null && !p.isEmpty()) merged.add(p);
        if (merged.isEmpty()) merged.add("");
        for (String p : merged) out.add(new String[]{p, httpMethod});
        return out;
    }

    /** 采集方法入参的业务语义；业务注解优先，其次从 Spring 映射注解补全调用契约。 */
    private List<BizParamDTO> collectParams(Method method, String fullPath) {
        List<BizParamDTO> params = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            BizParam paramAnn = parameter.getAnnotation(BizParam.class);
            RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
            PathVariable pathVariable = parameter.getAnnotation(PathVariable.class);
            RequestHeader requestHeader = parameter.getAnnotation(RequestHeader.class);
            RequestBody requestBody = parameter.getAnnotation(RequestBody.class);
            RequestPart requestPart = parameter.getAnnotation(RequestPart.class);
            CookieValue cookieValue = parameter.getAnnotation(CookieValue.class);
            ModelAttribute modelAttribute = parameter.getAnnotation(ModelAttribute.class);
            MatrixVariable matrixVariable = parameter.getAnnotation(MatrixVariable.class);
            if (paramAnn == null && requestParam == null && pathVariable == null
                    && requestHeader == null && requestBody == null && requestPart == null
                    && cookieValue == null && modelAttribute == null && matrixVariable == null) {
                continue;
            }
            BizParamDTO pd = new BizParamDTO();
            pd.setFieldName(parameter.getName());
            pd.setJavaType(parameter.getParameterizedType().getTypeName());
            if (paramAnn != null) {
                pd.setName(paramAnn.name());
                pd.setType(paramAnn.type().name());
                pd.setRequired(paramAnn.required());
                pd.setDescription(paramAnn.description());
                pd.setRefModel(paramAnn.refModel());
                pd.setRefModule(paramAnn.refModule());
                pd.setDictCode(paramAnn.dictCode());
                pd.setPosition(inferPosition(paramAnn, parameter, fullPath));
            } else {
                pd.setName(springParamName(parameter, requestParam, pathVariable, requestHeader,
                        requestPart, cookieValue, matrixVariable));
                pd.setType(inferFieldType(parameter.getType()));
                pd.setRequired(springRequired(requestParam, pathVariable, requestHeader, requestBody,
                        requestPart, cookieValue, matrixVariable));
                pd.setDescription("");
                pd.setRefModel("");
                pd.setRefModule("");
                pd.setDictCode("");
                pd.setPosition(springPosition(parameter, requestParam, pathVariable, requestHeader,
                        requestBody, requestPart, cookieValue, modelAttribute, matrixVariable, fullPath));
            }
            params.add(pd);
        }
        return params;
    }

    private String springParamName(Parameter parameter, RequestParam requestParam,
                                   PathVariable pathVariable, RequestHeader requestHeader,
                                   RequestPart requestPart, CookieValue cookieValue,
                                   MatrixVariable matrixVariable) {
        if (requestParam != null) {
            if (!requestParam.name().isEmpty()) return requestParam.name();
            if (!requestParam.value().isEmpty()) return requestParam.value();
        }
        if (pathVariable != null) {
            if (!pathVariable.name().isEmpty()) return pathVariable.name();
            if (!pathVariable.value().isEmpty()) return pathVariable.value();
        }
        if (requestHeader != null) {
            if (!requestHeader.name().isEmpty()) return requestHeader.name();
            if (!requestHeader.value().isEmpty()) return requestHeader.value();
        }
        if (requestPart != null) {
            if (!requestPart.name().isEmpty()) return requestPart.name();
            if (!requestPart.value().isEmpty()) return requestPart.value();
        }
        if (cookieValue != null) {
            if (!cookieValue.name().isEmpty()) return cookieValue.name();
            if (!cookieValue.value().isEmpty()) return cookieValue.value();
        }
        if (matrixVariable != null) {
            if (!matrixVariable.name().isEmpty()) return matrixVariable.name();
            if (!matrixVariable.value().isEmpty()) return matrixVariable.value();
        }
        return parameter.getName();
    }

    private boolean springRequired(RequestParam requestParam, PathVariable pathVariable,
                                   RequestHeader requestHeader, RequestBody requestBody,
                                   RequestPart requestPart, CookieValue cookieValue,
                                   MatrixVariable matrixVariable) {
        if (requestParam != null) return requestParam.required();
        if (pathVariable != null) return pathVariable.required();
        if (requestHeader != null) return requestHeader.required();
        if (requestPart != null) return requestPart.required();
        if (cookieValue != null) return cookieValue.required();
        if (matrixVariable != null) return matrixVariable.required();
        return requestBody == null || requestBody.required();
    }

    private String springPosition(Parameter parameter, RequestParam requestParam,
                                  PathVariable pathVariable, RequestHeader requestHeader,
                                  RequestBody requestBody, RequestPart requestPart,
                                  CookieValue cookieValue, ModelAttribute modelAttribute,
                                  MatrixVariable matrixVariable, String fullPath) {
        if (requestBody != null || requestPart != null) return BizParam.Position.BODY.name();
        if (pathVariable != null || matrixVariable != null) return BizParam.Position.PATH.name();
        if (requestHeader != null) return BizParam.Position.HEADER.name();
        if (cookieValue != null) return BizParam.Position.COOKIE.name();
        if (requestParam != null || modelAttribute != null) return BizParam.Position.QUERY.name();
        String name = parameter.getName();
        if (name != null && fullPath.contains("{" + name + "}")) {
            return BizParam.Position.PATH.name();
        }
        return BizParam.Position.QUERY.name();
    }

    private String inferFieldType(Class<?> javaType) {
        if (javaType == boolean.class || javaType == Boolean.class) return "BOOLEAN";
        if (javaType == int.class || javaType == Integer.class || javaType == long.class
                || javaType == Long.class || javaType == short.class || javaType == Short.class
                || javaType == byte.class || javaType == Byte.class) return "INTEGER";
        if (javaType == double.class || javaType == Double.class || javaType == float.class
                || javaType == Float.class || javaType == java.math.BigDecimal.class) return "DECIMAL";
        if (java.time.temporal.Temporal.class.isAssignableFrom(javaType)
                || java.util.Date.class.isAssignableFrom(javaType)) return "DATETIME";
        if (java.util.Collection.class.isAssignableFrom(javaType)
                || java.util.Map.class.isAssignableFrom(javaType) || javaType.isArray()) return "JSON";
        return "STRING";
    }

    /** 注解没写位置时，按路径模板与参数名推断。 */
    private String inferPosition(BizParam paramAnn, Parameter parameter, String fullPath) {
        if (!paramAnn.position().name().equals("QUERY")) return paramAnn.position().name();
        String name = parameter.getName();
        if (name != null && fullPath.contains("{" + name + "}")) return BizParam.Position.PATH.name();
        return BizParam.Position.QUERY.name();
    }

    private String normalize(String path) {
        if (path == null || path.isEmpty()) return "/";
        String p = path.startsWith("/") ? path : "/" + path;
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    /**
     * 以 Spring 运行时 RequestMappingHandlerMapping 为准重新采集端点（支持组合注解、接口映射、真实泛型）。
     */
    public void collectFromSpring(RequestMappingHandlerMapping mapping) {
        if (mapping == null) return;
        Map<RequestMappingInfo, HandlerMethod> handlers = mapping.getHandlerMethods();
        Map<String, BizApiDTO> springEndpoints = new LinkedHashMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlers.entrySet()) {
            RequestMappingInfo info = entry.getKey();
            HandlerMethod hm = entry.getValue();
            Class<?> beanType = hm.getBeanType();
            if (beanType == null || !beanType.getName().startsWith(scanPackage)) continue;
            Method method = hm.getMethod();
            try {
            BizApi apiAnn = AnnotatedElementUtils.findMergedAnnotation(method, BizApi.class);
            BizApi classApiAnn = AnnotatedElementUtils.findMergedAnnotation(beanType, BizApi.class);
            BizMethod methodAnn = AnnotatedElementUtils.findMergedAnnotation(method, BizMethod.class);

            Set<String> patterns = new LinkedHashSet<>();
            if (apiAnn != null && !apiAnn.path().isEmpty()) {
                patterns.add(apiAnn.path());
            } else {
                patterns.addAll(info.getPatternValues());
            }
            if (patterns.isEmpty()) patterns.add("");
            List<RequestMethod> requestMethods = new ArrayList<>(info.getMethodsCondition().getMethods());
            if (requestMethods.isEmpty()) requestMethods.add(RequestMethod.GET);

            String produces = info.getProducesCondition().getProducibleMediaTypes().stream()
                    .map(MediaType::toString).findFirst()
                    .orElse(apiAnn != null ? apiAnn.produces() : "application/json");

            ResolvableType returnType = ResolvableType.forMethodParameter(hm.getReturnType());
            String returnTypeName = typeName(returnType);
            for (String pattern : patterns) {
                String fullPath = normalize(pattern);
                for (RequestMethod rm : requestMethods) {
                    BizApiDTO dto = new BizApiDTO();
                    dto.setPath(fullPath);
                    dto.setHttpMethod(apiAnn != null && !apiAnn.httpMethod().isEmpty()
                            ? apiAnn.httpMethod() : rm.name());
                    dto.setDeclaringClass(beanType.getName());
                    dto.setMethodName(method.getName());
                    dto.setReturnType(returnTypeName);
                    dto.setResponseSchema(SchemaBuilder.schemaFor(returnType));
                    dto.setProduces(produces);
                    dto.setDeprecated((apiAnn != null && apiAnn.deprecated())
                            || AnnotatedElementUtils.hasAnnotation(method, Deprecated.class));
                    if (methodAnn != null) {
                        dto.setOperationType(methodAnn.operation().name());
                        dto.setIdempotent(methodAnn.idempotent());
                    }
                    String summary = apiAnn != null && !apiAnn.summary().isEmpty() ? apiAnn.summary()
                            : (methodAnn != null ? methodAnn.name() : method.getName());
                    dto.setSummary(summary);
                    String desc = apiAnn != null && !apiAnn.description().isEmpty() ? apiAnn.description()
                            : (methodAnn != null ? methodAnn.description() : "");
                    dto.setDescription(desc);
                    if (apiAnn != null && apiAnn.tags().length > 0) {
                        dto.setTags(new ArrayList<>(Arrays.asList(apiAnn.tags())));
                    } else if (classApiAnn != null && classApiAnn.tags().length > 0) {
                        dto.setTags(new ArrayList<>(Arrays.asList(classApiAnn.tags())));
                    } else {
                        dto.setTags(new ArrayList<>());
                    }
                    dto.setParams(collectSpringParams(hm, fullPath));
                    springEndpoints.put(dto.getHttpMethod() + " " + fullPath, dto);
                }
            }
            } catch (Exception ignored) {
                // 单个端点解析失败时跳过，避免拖垮整份文档
            }
        }
        if (!springEndpoints.isEmpty()) {
            endpoints.clear();
            endpoints.putAll(springEndpoints);
        }
    }

    private List<BizParamDTO> collectSpringParams(HandlerMethod hm, String fullPath) {
        List<BizParamDTO> params = new ArrayList<>();
        for (MethodParameter mp : hm.getMethodParameters()) {
            java.lang.reflect.Parameter parameter = mp.getParameter();
            BizParam paramAnn = findParamAnnotation(mp, parameter, BizParam.class);
            RequestParam requestParam = findParamAnnotation(mp, parameter, RequestParam.class);
            PathVariable pathVariable = findParamAnnotation(mp, parameter, PathVariable.class);
            RequestHeader requestHeader = findParamAnnotation(mp, parameter, RequestHeader.class);
            RequestBody requestBody = findParamAnnotation(mp, parameter, RequestBody.class);
            RequestPart requestPart = findParamAnnotation(mp, parameter, RequestPart.class);
            CookieValue cookieValue = findParamAnnotation(mp, parameter, CookieValue.class);
            ModelAttribute modelAttribute = findParamAnnotation(mp, parameter, ModelAttribute.class);
            MatrixVariable matrixVariable = findParamAnnotation(mp, parameter, MatrixVariable.class);
            if (paramAnn == null && requestParam == null && pathVariable == null
                    && requestHeader == null && requestBody == null && requestPart == null
                    && cookieValue == null && modelAttribute == null && matrixVariable == null) {
                continue;
            }
            ResolvableType prt = ResolvableType.forMethodParameter(mp);
            String javaType = typeName(prt);
            Map<String, Object> schema = SchemaBuilder.schemaFor(prt);
            SchemaBuilder.applyConstraints(parameter, schema);

            BizParamDTO pd = new BizParamDTO();
            pd.setFieldName(parameter.getName());
            pd.setJavaType(javaType);
            if (paramAnn != null) {
                pd.setName(paramAnn.name());
                pd.setType(paramAnn.type().name());
                pd.setRequired(paramAnn.required() || SchemaBuilder.isRequired(parameter));
                pd.setDescription(paramAnn.description());
                pd.setRefModel(paramAnn.refModel());
                pd.setRefModule(paramAnn.refModule());
                pd.setDictCode(paramAnn.dictCode());
                pd.setPosition(inferPosition(paramAnn, parameter, fullPath));
            } else {
                pd.setName(springParamName(parameter, requestParam, pathVariable, requestHeader,
                        requestPart, cookieValue, matrixVariable));
                pd.setType(inferFieldType(prt.resolve() == null ? Object.class : prt.resolve()));
                pd.setRequired(springRequired(requestParam, pathVariable, requestHeader, requestBody,
                        requestPart, cookieValue, matrixVariable) || SchemaBuilder.isRequired(parameter));
                pd.setDescription("");
                pd.setRefModel("");
                pd.setRefModule("");
                pd.setDictCode("");
                pd.setPosition(springPosition(parameter, requestParam, pathVariable, requestHeader,
                        requestBody, requestPart, cookieValue, modelAttribute, matrixVariable, fullPath));
            }
            if (pd.getPosition() == null || pd.getPosition().isEmpty()) {
                pd.setPosition(BizParam.Position.QUERY.name());
            }
            String doc = pd.getDescription();
            if (doc != null && !doc.isEmpty()) schema.put("description", doc);
            pd.setSchema(schema);
            params.add(pd);
        }
        return params;
    }

    private <A extends java.lang.annotation.Annotation> A findParamAnnotation(MethodParameter mp,
                                                                              java.lang.reflect.Parameter parameter,
                                                                              Class<A> type) {
        A ann = mp.getParameterAnnotation(type);
        if (ann != null) return ann;
        return AnnotatedElementUtils.findMergedAnnotation(parameter, type);
    }

    private String typeName(ResolvableType rt) {
        if (rt == null || rt == ResolvableType.NONE) return "java.lang.Object";
        try {
            java.lang.reflect.Type type = rt.getType();
            return type == null ? rt.toString() : type.getTypeName();
        } catch (Exception e) {
            return rt.toString();
        }
    }

    public List<BizApiDTO> getAllEndpoints() {
        return new ArrayList<>(endpoints.values());
    }

    public BizApiDTO getEndpoint(String httpMethod, String path) {
        return endpoints.get(httpMethod + " " + path);
    }

    public List<BizCauseDTO> getAllCauses() {
        return new ArrayList<>(causes);
    }
}
