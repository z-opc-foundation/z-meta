package com.zifang.z.meta.core.openapi;

import com.zifang.z.meta.core.collector.ApiContractCollector;
import com.zifang.util.core.lang.StringUtil;
import com.zifang.z.meta.core.collector.BizApiDTO;
import com.zifang.z.meta.core.collector.BizCauseDTO;
import com.zifang.z.meta.core.collector.BizMethodDTO;
import com.zifang.z.meta.core.collector.BizModelCollector;
import com.zifang.z.meta.core.collector.BizParamDTO;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自研 OpenAPI 文档生成器 —— 比 Swagger 多一层业务语义。
 *
 * <p>标准 OpenAPI 部分包含参数、requestBody、响应与模型 schema；
 * 业务扩展部分包含 components.schemas 模型口径、参数 x-refModel/x-dictCode、
 * 端点 x-operation/x-idempotent 与顶层 x-causes。</p>
 *
 * @author zifang
 * @since 1.1.0
 */
public class OpenApiDocumentGenerator {

    private final BizModelCollector modelCollector;
    private final ApiContractCollector apiCollector;
    private final String title;
    private final String version;
    private final String serverUrl;

    public OpenApiDocumentGenerator(BizModelCollector modelCollector, ApiContractCollector apiCollector) {
        this(modelCollector, apiCollector, "z-meta 元数据 API", "1.1.0", "");
    }

    public OpenApiDocumentGenerator(BizModelCollector modelCollector, ApiContractCollector apiCollector,
                                    String title, String version, String serverUrl) {
        this.modelCollector = modelCollector;
        this.apiCollector = apiCollector;
        this.title = title == null || title.trim().isEmpty() ? "API 文档" : title.trim();
        this.version = version == null || version.trim().isEmpty() ? "1.1.0" : version.trim();
        this.serverUrl = StringUtil.trimToEmpty(serverUrl);
    }

    /**
     * 生成 OpenAPI 3.1 文档。
     *
     * @return 可直接序列化为 JSON 的文档结构
     */
    public Map<String, Object> generate() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("openapi", "3.1.0");

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("title", title);
        info.put("version", version);
        info.put("description", "由 z-meta 注解体系采集生成：路径与 HTTP 方法取自 Spring 映射，"
                + "业务语义取自 @BizModel / @BizField / @BizMethod / @BizParam / @BizApi / @BizCause。");
        doc.put("info", info);

        List<Map<String, Object>> servers = new ArrayList<>();
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("url", serverUrl.isEmpty() ? "/" : serverUrl);
        servers.add(server);
        doc.put("servers", servers);

        Map<String, Object> paths = buildPaths();
        doc.put("paths", paths);
        doc.put("tags", buildTags(paths));
        doc.put("components", buildComponents());
        doc.put("x-causes", buildCauses());
        doc.put("x-models", modelCollector.getAllModels());
        doc.put("x-methods", modelCollector.getAllMethods());
        return doc;
    }

    private Map<String, Object> buildPaths() {
        Map<String, Object> paths = new LinkedHashMap<>();
        Set<String> usedOperationIds = new LinkedHashSet<>();
        for (BizApiDTO endpoint : apiCollector.getAllEndpoints()) {
            Map<String, Object> pathItem = mapAt(paths, endpoint.getPath());
            Map<String, Object> operation = new LinkedHashMap<>();
            String opId = uniqueOperationId(endpoint.getDeclaringClass() + "#" + endpoint.getMethodName(), usedOperationIds);
            operation.put("operationId", opId);
            operation.put("summary", endpoint.getSummary());
            if (endpoint.getDescription() != null && !endpoint.getDescription().isEmpty()) {
                operation.put("description", endpoint.getDescription());
            }
            List<String> tags = endpoint.getTags();
            if (tags == null || tags.isEmpty()) {
                String derived = deriveTag(endpoint.getDeclaringClass());
                operation.put("tags", Collections.singletonList(derived));
            } else {
                operation.put("tags", tags);
            }
            if (endpoint.getOperationType() != null && !endpoint.getOperationType().isEmpty()) {
                operation.put("x-operation", endpoint.getOperationType());
            }
            if (endpoint.getIdempotent() != null) {
                operation.put("x-idempotent", endpoint.getIdempotent());
            }
            if (endpoint.getReturnType() != null && !endpoint.getReturnType().isEmpty()) {
                operation.put("x-returnType", endpoint.getReturnType());
            }
            List<BizParamDTO> params = endpoint.getParams() == null ? Collections.emptyList() : endpoint.getParams();
            List<BizParamDTO> nonBody = new ArrayList<>();
            List<BizParamDTO> bodyParams = new ArrayList<>();
            for (BizParamDTO p : params) {
                if ("BODY".equalsIgnoreCase(p.getPosition())) bodyParams.add(p);
                else nonBody.add(p);
            }
            if (!nonBody.isEmpty()) {
                operation.put("parameters", buildParameters(nonBody));
            }
            if (!bodyParams.isEmpty()) {
                operation.put("requestBody", buildRequestBody(endpoint, bodyParams));
            }
            String contentType = endpoint.getProduces() == null || endpoint.getProduces().isEmpty()
                    ? "application/json" : endpoint.getProduces();
            Map<String, Object> responses = new LinkedHashMap<>();
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("description", "成功");
            Map<String, Object> content = new LinkedHashMap<>();
            Map<String, Object> media = new LinkedHashMap<>();
            Map<String, Object> respSchema;
            if (endpoint.getResponseSchema() != null && !endpoint.getResponseSchema().isEmpty()) {
                respSchema = new LinkedHashMap<>(endpoint.getResponseSchema());
            } else {
                respSchema = new LinkedHashMap<>();
                respSchema.put("type", "object");
                respSchema.put("additionalProperties", true);
            }
            media.put("schema", respSchema);
            content.put(contentType, media);
            ok.put("content", content);
            responses.put("200", ok);
            operation.put("responses", responses);
            if (endpoint.isDeprecated()) operation.put("deprecated", true);
            operation.put("x-contentType", contentType);
            pathItem.put(endpoint.getHttpMethod().toLowerCase(), operation);
        }
        return paths;
    }

    private String uniqueOperationId(String base, Set<String> used) {
        if (used.add(base)) return base;
        int i = 2;
        while (!used.add(base + "_" + i)) i++;
        return base + "_" + i;
    }

    private String deriveTag(String declaringClass) {
        if (declaringClass == null) return "default";
        String[] parts = declaringClass.split("\\.");
        if (parts.length >= 4 && "com".equals(parts[0]) && "zifang".equals(parts[1])) {
            if ("z".equals(parts[2])) return "z-" + parts[3].replace('_', '-');
            return "z-" + parts[2].replace('_', '-');
        }
        return "default";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mapAt(Map<String, Object> parent, String key) {
        Object v = parent.get(key);
        if (v instanceof Map) return (Map<String, Object>) v;
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);
        return created;
    }

    private List<Map<String, Object>> buildParameters(List<BizParamDTO> params) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (BizParamDTO param : params) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("name", param.getName());
            String in = param.getPosition() == null ? "query" : param.getPosition().toLowerCase();
            if (!"query".equals(in) && !"path".equals(in) && !"header".equals(in) && !"cookie".equals(in)) {
                in = "query";
            }
            p.put("in", in);
            p.put("required", "path".equals(in) || param.isRequired());
            if (param.getDescription() != null && !param.getDescription().isEmpty()) {
                p.put("description", param.getDescription());
            }
            Map<String, Object> schema = paramSchema(param);
            p.put("schema", schema);
            if (param.getRefModel() != null && !param.getRefModel().isEmpty()) {
                p.put("x-refModel", param.getRefModel());
            }
            if (param.getRefModule() != null && !param.getRefModule().isEmpty()) {
                p.put("x-refModule", param.getRefModule());
            }
            if (param.getDictCode() != null && !param.getDictCode().isEmpty()) {
                p.put("x-dictCode", param.getDictCode());
            }
            p.put("x-businessType", param.getType());
            list.add(p);
        }
        return list;
    }

    private Map<String, Object> buildRequestBody(BizApiDTO endpoint, List<BizParamDTO> bodyParams) {
        boolean multipart = false;
        for (BizParamDTO bp : bodyParams) {
            String jt = bp.getJavaType() == null ? "" : bp.getJavaType();
            if (jt.contains("MultipartFile") || jt.contains("Part") || jt.contains("File")) multipart = true;
        }
        String contentType = multipart ? "multipart/form-data" : (endpoint.getProduces() == null || endpoint.getProduces().isEmpty()
                ? "application/json" : endpoint.getProduces());
        Map<String, Object> rb = new LinkedHashMap<>();
        boolean required = false;
        for (BizParamDTO bp : bodyParams) if (bp.isRequired()) required = true;
        rb.put("required", required);
        Map<String, Object> content = new LinkedHashMap<>();
        Map<String, Object> media = new LinkedHashMap<>();
        if (bodyParams.size() == 1) {
            BizParamDTO bp = bodyParams.get(0);
            Map<String, Object> schema = paramSchema(bp);
            if (bp.getDescription() != null && !bp.getDescription().isEmpty()) {
                schema.put("description", bp.getDescription());
            }
            if (bp.getRefModel() != null && !bp.getRefModel().isEmpty()) schema.put("x-refModel", bp.getRefModel());
            if (bp.getDictCode() != null && !bp.getDictCode().isEmpty()) schema.put("x-dictCode", bp.getDictCode());
            media.put("schema", schema);
            if (bp.getDescription() != null && !bp.getDescription().isEmpty()) rb.put("description", bp.getDescription());
        } else {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            Map<String, Object> props = new LinkedHashMap<>();
            List<String> requiredProps = new ArrayList<>();
            for (BizParamDTO bp : bodyParams) {
                Map<String, Object> prop = paramSchema(bp);
                if (bp.getDescription() != null && !bp.getDescription().isEmpty()) prop.put("description", bp.getDescription());
                if (bp.getRefModel() != null && !bp.getRefModel().isEmpty()) prop.put("x-refModel", bp.getRefModel());
                if (bp.getDictCode() != null && !bp.getDictCode().isEmpty()) prop.put("x-dictCode", bp.getDictCode());
                props.put(bp.getName(), prop);
                if (bp.isRequired()) requiredProps.add(bp.getName());
            }
            schema.put("properties", props);
            if (!requiredProps.isEmpty()) schema.put("required", requiredProps);
            media.put("schema", schema);
        }
        content.put(contentType, media);
        rb.put("content", content);
        return rb;
    }

    private Map<String, Object> paramSchema(BizParamDTO param) {
        Map<String, Object> schema;
        if (param.getSchema() != null && !param.getSchema().isEmpty()) {
            schema = new LinkedHashMap<>(param.getSchema());
            schema.putIfAbsent("x-businessType", param.getType());
            return schema;
        }
        schema = new LinkedHashMap<>();
        String jt = param.getJavaType() == null ? "" : param.getJavaType();
        if (jt.contains("MultipartFile") || jt.contains("Part")) {
            schema.put("type", "string");
            schema.put("format", "binary");
            schema.put("x-businessType", param.getType());
            return schema;
        }
        if (jt.startsWith("java.util.List") || jt.startsWith("java.util.Set") || jt.startsWith("java.util.Collection")
                || jt.endsWith("[]")) {
            schema.put("type", "array");
            Map<String, Object> items = new LinkedHashMap<>();
            items.put("type", "string");
            schema.put("items", items);
        } else if (jt.startsWith("java.util.Map") || "JSON".equalsIgnoreCase(param.getType())) {
            schema.put("type", "object");
        } else {
            schema.put("type", openApiType(param.getType()));
        }
        String format = openApiFormat(param.getType());
        if (!format.isEmpty()) schema.put("format", format);
        schema.put("x-businessType", param.getType());
        return schema;
    }

    private List<Map<String, Object>> buildTags(Map<String, Object> paths) {
        Map<String, String> descriptions = new LinkedHashMap<>();
        for (Object pathItem : paths.values()) {
            if (!(pathItem instanceof Map)) continue;
            for (Object op : ((Map<?, ?>) pathItem).values()) {
                if (!(op instanceof Map)) continue;
                Object tags = ((Map<?, ?>) op).get("tags");
                if (tags instanceof List) {
                    for (Object t : (List<?>) tags) {
                        String name = String.valueOf(t);
                        descriptions.putIfAbsent(name, "由 z-meta 注解自动聚合");
                    }
                }
            }
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (String name : descriptions.keySet()) {
            Map<String, Object> tag = new LinkedHashMap<>();
            tag.put("name", name);
            tag.put("description", descriptions.get(name));
            list.add(tag);
        }
        return list;
    }

    private Map<String, Object> buildComponents() {
        Map<String, Object> components = new LinkedHashMap<>();
        Map<String, Object> schemas = new LinkedHashMap<>();
        for (BizModelCollector.BizModelDTO model : modelCollector.getAllModels()) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("title", model.getName());
            if (model.getDescription() != null && !model.getDescription().isEmpty()) {
                schema.put("description", model.getDescription());
            }
            schema.put("x-module", model.getModule());
            schema.put("x-className", model.getClassName());
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            if (model.getFields() != null) {
                for (BizModelCollector.BizFieldDTO field : model.getFields()) {
                    Map<String, Object> prop = new LinkedHashMap<>();
                    prop.put("type", openApiType(field.getType()));
                    String format = openApiFormat(field.getType());
                    if (!format.isEmpty()) prop.put("format", format);
                    prop.put("x-businessType", field.getType());
                    if (field.getDescription() != null && !field.getDescription().isEmpty()) {
                        prop.put("description", field.getDescription());
                    }
                    if (field.getExample() != null && !field.getExample().isEmpty()) {
                        prop.put("example", field.getExample());
                    }
                    if (field.isRequired()) required.add(field.getFieldName());
                    if (field.getRefModel() != null && !field.getRefModel().isEmpty()) {
                        prop.put("x-refModel", field.getRefModel());
                    }
                    if (field.getRefModule() != null && !field.getRefModule().isEmpty()) {
                        prop.put("x-refModule", field.getRefModule());
                    }
                    if (field.getDictCode() != null && !field.getDictCode().isEmpty()) {
                        prop.put("x-dictCode", field.getDictCode());
                    }
                    properties.put(field.getFieldName(), prop);
                }
            }
            schema.put("properties", properties);
            if (!required.isEmpty()) schema.put("required", required);
            schemas.put(model.getCode(), schema);
        }
        components.put("schemas", schemas);
        return components;
    }

    private List<Map<String, Object>> buildCauses() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (BizCauseDTO cause : allCauses()) {
            Map<String, Object> edge = new LinkedHashMap<>();
            edge.put("subject", cause.getSubject());
            edge.put("predicate", "causes");
            edge.put("object", cause.getEffect());
            edge.put("because", cause.getBecause());
            edge.put("condition", cause.getCondition());
            edge.put("weight", cause.getWeight());
            edge.put("source", cause.getSource());
            list.add(edge);
        }
        return list;
    }

    public List<BizCauseDTO> allCauses() {
        List<BizCauseDTO> all = new ArrayList<>(modelCollector.getAllCauses());
        all.addAll(apiCollector.getAllCauses());
        Map<String, BizCauseDTO> unique = new LinkedHashMap<>();
        for (BizCauseDTO cause : all) {
            String key = cause.getSubject() + "|" + cause.getEffect() + "|" + cause.getSource();
            unique.putIfAbsent(key, cause);
        }
        return new ArrayList<>(unique.values());
    }

    private String openApiType(String businessType) {
        if (businessType == null) return "string";
        switch (businessType) {
            case "INTEGER":
                return "integer";
            case "DECIMAL":
                return "number";
            case "BOOLEAN":
                return "boolean";
            case "JSON":
                return "object";
            case "ENUM":
            case "DATE":
            case "DATETIME":
            case "TEXT":
            case "REF":
            default:
                return "string";
        }
    }

    private String openApiFormat(String businessType) {
        if (businessType == null) return "";
        switch (businessType) {
            case "DATE":
                return "date";
            case "DATETIME":
                return "date-time";
            default:
                return "";
        }
    }
}
