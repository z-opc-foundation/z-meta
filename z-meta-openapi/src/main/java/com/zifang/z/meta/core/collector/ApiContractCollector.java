package com.zifang.z.meta.core.collector;

import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.api.annotation.BizCause;
import com.zifang.z.meta.api.annotation.BizMethod;
import com.zifang.z.meta.api.annotation.BizParam;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.PostConstruct;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
public class ApiContractCollector {

    private final Map<String, BizApiDTO> endpoints = new ConcurrentHashMap<>();

    /** 端点级声明的因果边。 */
    private final List<BizCauseDTO> causes = new ArrayList<>();

    @PostConstruct
    public void collect() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));

        for (BeanDefinition bd : scanner.findCandidateComponents("com.zifang")) {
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
        String basePath = "";
        RequestMapping classMapping = clazz.getAnnotation(RequestMapping.class);
        if (classMapping != null && classMapping.value().length > 0) {
            basePath = classMapping.value()[0];
        }
        BizApi classApiAnn = clazz.getAnnotation(BizApi.class);

        for (Method method : clazz.getDeclaredMethods()) {
            String[] paths = null;
            String httpMethod = null;

            GetMapping get = method.getAnnotation(GetMapping.class);
            PostMapping post = method.getAnnotation(PostMapping.class);
            PutMapping put = method.getAnnotation(PutMapping.class);
            DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
            PatchMapping patch = method.getAnnotation(PatchMapping.class);

            if (get != null) {
                paths = get.value();
                httpMethod = "GET";
            } else if (post != null) {
                paths = post.value();
                httpMethod = "POST";
            } else if (put != null) {
                paths = put.value();
                httpMethod = "PUT";
            } else if (delete != null) {
                paths = delete.value();
                httpMethod = "DELETE";
            } else if (patch != null) {
                paths = patch.value();
                httpMethod = "PATCH";
            } else {
                RequestMapping generic = method.getAnnotation(RequestMapping.class);
                if (generic == null) continue;
                paths = generic.value();
                httpMethod = generic.method().length > 0 ? generic.method()[0].name() : "";
            }
            if (paths == null || paths.length == 0) paths = new String[] {""};

            BizApi apiAnn = method.getAnnotation(BizApi.class);
            BizMethod methodAnn = method.getAnnotation(BizMethod.class);
            BizCause causeAnn = method.getAnnotation(BizCause.class);

            for (String path : paths) {
                String fullPath = normalize(basePath + path);
                BizApiDTO dto = new BizApiDTO();
                dto.setPath(fullPath);
                dto.setHttpMethod(apiAnn != null && !apiAnn.httpMethod().isEmpty()
                        ? apiAnn.httpMethod() : httpMethod);
                dto.setDeclaringClass(clazz.getName());
                dto.setMethodName(method.getName());
                dto.setProduces(apiAnn != null ? apiAnn.produces() : "application/json");
                dto.setDeprecated(apiAnn != null && apiAnn.deprecated());
                dto.setSummary(apiAnn != null ? apiAnn.summary()
                        : (methodAnn != null ? methodAnn.name() : method.getName()));
                dto.setDescription(apiAnn != null ? apiAnn.description()
                        : (methodAnn != null ? methodAnn.description() : ""));
                if (apiAnn != null && apiAnn.tags().length > 0) {
                    dto.setTags(new ArrayList<>(Arrays.asList(apiAnn.tags())));
                } else if (classApiAnn != null && classApiAnn.tags().length > 0) {
                    dto.setTags(new ArrayList<>(Arrays.asList(classApiAnn.tags())));
                } else {
                    dto.setTags(new ArrayList<>());
                }

                List<BizParamDTO> params = collectParams(method, fullPath);
                dto.setParams(params);

                endpoints.put(dto.getHttpMethod() + " " + fullPath, dto);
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

    /** 采集方法入参的业务语义；业务注解优先，其次从 Spring 映射注解补全调用契约。 */
    private List<BizParamDTO> collectParams(Method method, String fullPath) {
        List<BizParamDTO> params = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            BizParam paramAnn = parameter.getAnnotation(BizParam.class);
            RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
            PathVariable pathVariable = parameter.getAnnotation(PathVariable.class);
            RequestHeader requestHeader = parameter.getAnnotation(RequestHeader.class);
            RequestBody requestBody = parameter.getAnnotation(RequestBody.class);
            if (paramAnn == null && requestParam == null && pathVariable == null
                    && requestHeader == null && requestBody == null) {
                continue;
            }
            BizParamDTO pd = new BizParamDTO();
            pd.setFieldName(parameter.getName());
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
                pd.setName(springParamName(parameter, requestParam, pathVariable, requestHeader));
                pd.setType(inferFieldType(parameter.getType()));
                pd.setRequired(springRequired(requestParam, pathVariable, requestHeader, requestBody));
                pd.setDescription("");
                pd.setRefModel("");
                pd.setRefModule("");
                pd.setDictCode("");
                pd.setPosition(springPosition(parameter, requestParam, pathVariable, requestHeader,
                        requestBody, fullPath));
            }
            params.add(pd);
        }
        return params;
    }

    private String springParamName(Parameter parameter, RequestParam requestParam,
                                   PathVariable pathVariable, RequestHeader requestHeader) {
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
        return parameter.getName();
    }

    private boolean springRequired(RequestParam requestParam, PathVariable pathVariable,
                                   RequestHeader requestHeader, RequestBody requestBody) {
        if (requestParam != null) return requestParam.required();
        if (pathVariable != null) return pathVariable.required();
        if (requestHeader != null) return requestHeader.required();
        return requestBody == null || requestBody.required();
    }

    private String springPosition(Parameter parameter, RequestParam requestParam,
                                  PathVariable pathVariable, RequestHeader requestHeader,
                                  RequestBody requestBody, String fullPath) {
        if (requestBody != null) return BizParam.Position.BODY.name();
        if (pathVariable != null) return BizParam.Position.PATH.name();
        if (requestHeader != null) return BizParam.Position.HEADER.name();
        if (requestParam != null) return BizParam.Position.QUERY.name();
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
